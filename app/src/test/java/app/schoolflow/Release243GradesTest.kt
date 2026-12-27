package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryDateRange
import app.schoolflow.diary.DiaryFetchResult
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.MeshOAuthAuthenticator
import app.schoolflow.diary.MeshProvider
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.PeriodGradeKind
import app.schoolflow.diary.meshMarkDay
import app.schoolflow.diary.readMeshGradePage
import app.schoolflow.domain.average
import app.schoolflow.domain.detectedAcademicSystem
import app.schoolflow.domain.extractPeriodOrdinal
import app.schoolflow.domain.findFinalGradeForPeriod
import app.schoolflow.domain.gradesForPeriod
import app.schoolflow.domain.orderedAcademicPeriods
import app.schoolflow.domain.presentationData
import app.schoolflow.domain.validate
import app.schoolflow.ui.journalPeriod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.Base64

class Release243GradesTest {
    private val now = LocalDate.now()
    private val year = if (now.monthValue >= 8) now.year else now.year - 1
    private val account = DiaryAccountEntity(id = "grades-243", providerId = "mesh", externalStudentId = "600", displayName = "Тест")
    private val student = DiaryStudentProfile("600", "Тест")

    private fun array(body: String) = Json.parseToJsonElement(body).jsonArray

    private fun mark(id: String, date: String, value: Int = 5, subject: Int = 7) =
        """{"id":"$id","date":"$date","value":$value,"subject_id":$subject,"subject_name":"Предмет $subject"}"""

    private suspend fun fetch(handler: (HttpUrl) -> Pair<Int, String>): DiaryFetchResult.Success {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val claims = """{"exp":${System.currentTimeMillis() / 1000 + 3600},"sub":"grades-243","rls":"1:{student}"}"""
        val jwt = encoder.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
            encoder.encodeToString(claims.toByteArray()) + ".test-signature"
        val tokens = object : DiaryTokenStorage {
            private var token: DiaryOAuthTokens? = DiaryOAuthTokens(
                DiaryProviderId.MESH, accessToken = jwt, expiresAtEpochMs = System.currentTimeMillis() + 3_600_000,
                profileId = "500", roleId = "1"
            )
            override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { token = tokens }
            override fun loadTokens(accountId: String) = token
            override fun removeTokens(accountId: String) { token = null }
            override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
            override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
            override fun clearAll() { token = null }
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val (code, body) = when (req.url.encodedPath) {
                "/api/family/mobile/v1/profile" ->
                    200 to """{"profile":{"id":500},"children":[{"id":600,"first_name":"Тест","contingent_guid":"11112222-3333-4444-5555-666677778888"}]}"""
                "/api/eventcalendar/v1/api/events" -> 200 to """{"response":[]}"""
                "/api/family/mobile/v1/homeworks/short", "/api/family/mobile/v1/periods_schedules" -> 200 to """{"payload":[]}"""
                else -> handler(req.url)
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("Stub")
                .body(body.toResponseBody()).build()
        }.build()
        val auth = MeshOAuthAuthenticator(client).apply {
            clientIdOverride = "test-client"
            authBaseUrl = "https://stub.local"
            schoolApiBaseUrl = "https://stub.local"
        }
        val provider = MeshProvider(auth, tokens, client).apply {
            apiBaseOverride = "https://stub.local/api"
            secondaryBaseOverride = "https://stub.local"
        }
        return provider.fetchBundle(account, DiaryDateRange(now, now.plusDays(6))) as DiaryFetchResult.Success
    }

    @Test
    fun slowFailedMobilePageRecoversFromWebAndLaterPageCanDeclareTotal() = runBlocking {
        val t1 = mark("t1", "$year-09-10")
        val t2 = mark("t2", "$year-12-01", value = 3)
        val t3 = mark("t3", "${year + 1}-04-01", subject = 8)
        val bundle = fetch { url ->
            val secondPage = url.queryParameter("page") == "2"
            when {
                url.encodedPath.endsWith("/mobile/v1/marks") && !secondPage ->
                    200 to """{"payload":[$t1],"next":"?page=2"}"""
                url.encodedPath.endsWith("/mobile/v1/marks") -> {
                    Thread.sleep(100)
                    503 to "{}"
                }
                url.encodedPath.endsWith("/web/v1/marks") && !secondPage ->
                    200 to """{"response":{"items":[$t1,$t2],"pagination":{"next":"?page=2"}}}"""
                url.encodedPath.endsWith("/web/v1/marks") ->
                    200 to """{"data":{"marks":[$t3],"total":3,"has_more":false}}"""
                url.encodedPath.endsWith("/subject_marks/short") -> 200 to """{"payload":[]}"""
                else -> 404 to "{}"
            }
        }.bundle
        assertEquals(setOf("t1", "t2", "t3"), bundle.grades.map { it.externalId }.toSet())
        assertEquals(3, bundle.grades.size)
        assertEquals(setOf("t1", "t2", "t3"), bundle.completeGradeFeed?.markIds)
    }

    @Test
    fun subjectPaginationWithoutContinuationCannotDeleteCachedMarks() = runBlocking {
        val bundle = fetch { url ->
            when {
                url.encodedPath.endsWith("/marks") -> 200 to """{"payload":[${mark("t1", "$year-09-10")}]}"""
                url.encodedPath.endsWith("/subject_marks/short") ->
                    200 to """{"payload":{"items":[],"pagination":{"total":2,"has_more":true}}}"""
                else -> 404 to "{}"
            }
        }.bundle
        assertEquals(listOf("t1"), bundle.grades.map { it.externalId })
        assertNull(bundle.completeGradeFeed)
    }

    @Test
    fun incompatiblePartialSourcesPreserveBothMarksWithoutAuthorizingPruning() = runBlocking {
        val bundle = fetch { url ->
            when {
                url.encodedPath.endsWith("/mobile/v1/marks") ->
                    200 to """{"marks":[${mark("mobile", "$year-09-10")}],"total_count":2}"""
                url.encodedPath.endsWith("/web/v1/marks") ->
                    200 to """{"marks":[${mark("web", "$year-12-10")}],"total_count":1}"""
                url.encodedPath.endsWith("/subject_marks/short") -> 200 to """{"payload":[]}"""
                else -> 404 to "{}"
            }
        }.bundle
        assertEquals(setOf("mobile", "web"), bundle.grades.map { it.externalId }.toSet())
        assertNull(bundle.completeGradeFeed)
    }

    @Test
    fun duplicateRowsCannotHideMissingMarksBehindAnExactTotal() = runBlocking {
        val first = mark("m1", "$year-09-10")
        val second = mark("m2", "$year-12-10")
        val bundle = fetch { url ->
            when {
                url.encodedPath.endsWith("/mobile/v1/marks") -> 200 to """{"marks":[$first,$first],"total":2}"""
                url.encodedPath.endsWith("/web/v1/marks") -> 200 to """{"marks":[$first,$second],"total":2}"""
                url.encodedPath.endsWith("/subject_marks/short") -> 200 to """{"payload":[]}"""
                else -> 404 to "{}"
            }
        }.bundle
        assertEquals(listOf("m1", "m2"), bundle.grades.map { it.externalId })
        assertEquals(setOf("m1", "m2"), bundle.completeGradeFeed?.markIds)
    }

    @Test
    fun serverCalendarAndExplicitOrdinalsSurvivePartialSubjectPeriodsAndResync() {
        val calendar = array("""
            [
              {"id":"p3","name":"3 триместр","start":"${year + 1}-03-01","end":"${year + 1}-05-31"},
              {"id":"p1","name":"1 триместр","start":"$year-09-01","end":"$year-11-20"},
              {"id":"p2","name":"2 триместр","start":"$year-11-21","end":"${year + 1}-02-28"}
            ]
        """)
        val subjectMarks = array("""
            [{"subject_id":7,"subject_name":"Алгебра","periods":[
              {"id":"alias-2","title":"II триместр","value":"3,5","fixed_value":"4",
               "start":"$year-11-22","end":"${year + 1}-02-28","marks":[{"id":"undated","value":"4"}]},
              {"id":"p1","title":"1 триместр","start_iso":"$year-09-03","end_iso":"$year-11-21",
               "marks":[{"id":"corrected","value":4,"date":"$year-12-03"}]}
            ]}]
        """)
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH, student = student, periodsSchedulesArray = calendar,
            marksArray = array("""[
                {"id":"first","value":5,"weight":2,"subject_id":7,"subject_name":"Алгебра","date":"$year-10-10"},
                {"id":"corrected","value":3,"subject_id":7,"subject_name":"Алгебра","date":"$year-12-03","period_id":"p1"},
                {"id":"third","value":4,"subject_id":8,"subject_name":"Физика","date":"${year + 1}-04-02"}
            ]"""),
            subjectMarksArray = subjectMarks
        ).copy(liveGradeFeed = true)
        val first = DiaryBundleMerger.merge(account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
        val next = DiaryBundleMerger.merge(account, bundle, first.nextData, first.links, emptyList(), first.periodFinalGrades, emptyList())
        val data = next.nextData.validate()
        val periods = data.orderedAcademicPeriods(LocalDate.of(year, 12, 4))
        assertEquals(listOf("p1", "p2", "p3"), periods.map { it.externalId })
        assertEquals("$year-09-01", LocalDate.ofEpochDay(periods[0].startDay).toString())
        assertEquals("$year-11-20", LocalDate.ofEpochDay(periods[0].endDay).toString())
        assertEquals(first.nextData.periods.map { it.id }.toSet(), periods.map { it.id }.toSet())
        val expected = listOf(listOf(5), listOf(3, 4), listOf(4))
        listOf(1, 0, 2, 0, 1, 2).forEach { index ->
            assertEquals(expected[index], data.gradesForPeriod(periods[index]).map { it.value }.sorted())
        }
        val algebra = data.gradesForPeriod(periods[0]).single().subjectId
        val trimester2 = data.gradesForPeriod(periods[1], algebra)
        assertEquals(3.5, average(trimester2, weighted = true)!!, 0.0001)
        assertEquals("4", findFinalGradeForPeriod(next.periodFinalGrades, algebra, periods[1], 1)?.displayValue)
        assertEquals(0, next.outcome.gradesAdded)
        assertEquals(4, data.grades.size)
    }

    @Test
    fun utcBoundaryTimestampUsesMoscowDateAndMetaPaginationBlocksPruning() {
        val boundaryMark = Json.parseToJsonElement(
            """{"id":"tz-1","value":5,"date":"$year-11-20T22:30:00Z","subject_id":7,"subject_name":"Алгебра"}"""
        ).jsonObject
        assertEquals(LocalDate.of(year, 11, 21).toEpochDay(), boundaryMark.meshMarkDay())

        val metaPage = readMeshGradePage(
            Json.parseToJsonElement("""{"payload":[$boundaryMark],"meta":{"total":2,"has_more":true}}""")
        )
        assertNotNull(metaPage)
        assertTrue(metaPage!!.validMetadata)
        assertEquals(2, metaPage.total)
        assertEquals(true, metaPage.hasMore)

        val calendar = array("""
            [
              {"id":"p1","name":"1 триместр","start":"$year-09-01","end":"$year-11-20"},
              {"id":"p2","name":"2 триместр","start":"$year-11-21","end":"${year + 1}-02-28"}
            ]
        """)
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            periodsSchedulesArray = calendar,
            marksArray = array("""[$boundaryMark]""")
        ).copy(liveGradeFeed = true)
        val merged = DiaryBundleMerger.merge(account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
        val data = merged.nextData.validate()
        val periods = data.orderedAcademicPeriods(LocalDate.of(year, 12, 1))
        assertTrue(data.gradesForPeriod(periods[0]).isEmpty())
        assertEquals(listOf(5), data.gradesForPeriod(periods[1]).map { it.value })
    }

    @Test
    fun silentMobileTruncationFallsBackToWebAndPreservesRicherMobileMetadata() = runBlocking {
        val m1Mobile = """{"id":"m1","date":"$year-09-10","value":5,"subject_id":7,"subject_name":"Алгебра","comment":"Отлично"}"""
        val m1Web = """{"id":"m1","date":"$year-09-10","value":5,"subject_id":7,"subject_name":"Алгебра"}"""
        val m2Web = """{"id":"m2","date":"$year-12-05","value":4,"subject_id":7,"subject_name":"Алгебра"}"""
        val bundle = fetch { url ->
            when {
                url.encodedPath.endsWith("/mobile/v1/marks") -> 200 to """{"payload":[$m1Mobile]}"""
                url.encodedPath.endsWith("/web/v1/marks") -> 200 to """{"payload":[$m1Web,$m2Web],"total":2}"""
                url.encodedPath.endsWith("/subject_marks/short") ->
                    200 to """{"payload":[{"subject_id":7,"subject_name":"Алгебра","count":2,"marks":[]}]}"""
                url.encodedPath.endsWith("/subject_marks/for_subject") ->
                    200 to """{"subject_id":7,"subject_name":"Алгебра","marks":[]}"""
                else -> 404 to "{}"
            }
        }.bundle
        assertEquals(setOf("m1", "m2"), bundle.grades.map { it.externalId }.toSet())
        assertEquals("Отлично", bundle.grades.first { it.externalId == "m1" }.comment)
        assertEquals(setOf("m1", "m2"), bundle.completeGradeFeed?.markIds)
    }

    @Test
    fun emptyMobileSubjectMarksFallsBackToWebAndMergesDuplicateSubjectsPreservingYearMark() = runBlocking {
        val m1 = mark("m1", "$year-10-05", value = 5)
        val recovered = fetch { url ->
            when {
                url.encodedPath.endsWith("/mobile/v1/marks") -> 200 to """{"payload":[$m1]}"""
                url.encodedPath.endsWith("/mobile/v1/subject_marks/short") -> 200 to """{"payload":[]}"""
                url.encodedPath.endsWith("/web/v1/subject_marks/short") ->
                    200 to """{"payload":[{"subject_id":7,"subject_name":"Алгебра","year_mark":"5","periods":[{"id":"p1","title":"1 триместр","start_iso":"$year-09-01","end_iso":"$year-11-20","value":"4,80","marks":[]}]}]}"""
                else -> 404 to "{}"
            }
        }.bundle
        assertEquals(1, recovered.academicPeriods.size)
        assertEquals(4.80, recovered.periodFinalGrades.first { it.periodExternalId == "p1" }.weightedAverage!!, 1e-6)

        val mergedPartial = fetch { url ->
            when {
                url.encodedPath.endsWith("/mobile/v1/marks") -> 200 to """{"payload":[$m1]}"""
                url.encodedPath.endsWith("/mobile/v1/subject_marks/short") ->
                    200 to """{"payload":{"items":[{"subject_id":7,"subject_name":"Алгебра","year_mark":"5","marks":[]}],"has_more":true}}"""
                url.encodedPath.endsWith("/web/v1/subject_marks/short") ->
                    200 to """{"payload":[{"subject_id":7,"subject_name":"Алгебра","average_by_all":"4,75","marks":[]}]}"""
                else -> 404 to "{}"
            }
        }.bundle
        val yearFinal = mergedPartial.periodFinalGrades.single { it.periodKind == PeriodGradeKind.YEAR }
        assertEquals(5, yearFinal.gradeValue)
        assertEquals(4.75, yearFinal.weightedAverage!!, 1e-6)
        assertNull(mergedPartial.completeGradeFeed)
    }

    @Test
    fun periodLevelTruncationInForSubjectTriggersWebFallbackAndBlocksPrematurePruning() = runBlocking {
        val m1 = mark("p1-m1", "$year-09-12", value = 5)
        val m2 = mark("p1-m2", "$year-09-19", value = 3)
        val recovered = fetch { url ->
            when {
                url.encodedPath.endsWith("/marks") -> 200 to """{"payload":[]}"""
                url.encodedPath.endsWith("/subject_marks/short") ->
                    200 to """{"payload":[{"subject_id":7,"subject_name":"Алгебра","periods":[{"id":"p1","title":"1 триместр","count":2,"marks":[$m1]}]}]}"""
                url.encodedPath.endsWith("/mobile/v1/subject_marks/for_subject") ->
                    200 to """{"subject_id":7,"periods":[{"id":"p1","title":"1 триместр","count":2,"marks":[$m1]}]}"""
                url.encodedPath.endsWith("/web/v1/subject_marks/for_subject") ->
                    200 to """{"subject_id":7,"periods":[{"id":"p1","title":"1 триместр","count":2,"marks":[$m1,$m2]}]}"""
                else -> 404 to "{}"
            }
        }.bundle
        assertEquals(setOf("p1-m1", "p1-m2"), recovered.grades.map { it.externalId }.toSet())

        val incomplete = fetch { url ->
            when {
                url.encodedPath.endsWith("/marks") -> 200 to """{"payload":[]}"""
                url.encodedPath.endsWith("/subject_marks/short") ->
                    200 to """{"payload":[{"subject_id":7,"subject_name":"Алгебра","periods":[{"id":"p1","title":"1 триместр","count":2,"marks":[$m1]}]}]}"""
                url.encodedPath.endsWith("/mobile/v1/subject_marks/for_subject") ->
                    200 to """{"subject_id":7,"periods":[{"id":"p1","title":"1 триместр","count":2,"marks":[$m1]}]}"""
                url.encodedPath.endsWith("/web/v1/subject_marks/for_subject") -> 503 to "{}"
                else -> 404 to "{}"
            }
        }.bundle
        assertNull("Incomplete period count must block pruning", incomplete.completeGradeFeed)
    }

    @Test
    fun periodsSchedulesUnwrapsAttestationPeriodsSkipsDatelessShellAndHandlesFlatTrimesters() = runBlocking {
        val fetched = fetch { url ->
            when {
                url.encodedPath.endsWith("/mobile/v1/marks") -> 200 to """{"payload":[]}"""
                url.encodedPath.endsWith("/subject_marks/short") -> 200 to """{"payload":[]}"""
                url.encodedPath.endsWith("/mobile/v1/periods_schedules") ->
                    200 to """{"payload":[{"id":1,"name":"1 триместр"}]}"""
                url.encodedPath.endsWith("/ej/core/family/v1/periods_schedules") ->
                    200 to """{"payload":{"attestation_periods":[
                        {"id":"t1","name":"Период 1","begin_date":"$year-09-01","end_date":"$year-11-20"},
                        {"id":"t2","name":"Период 2","begin_date":"$year-11-21","end_date":"${year + 1}-02-28"},
                        {"id":"t3","name":"Период 3","begin_date":"${year + 1}-03-01","end_date":"${year + 1}-05-31"},
                        {"id":"yr","name":"2026/2027","type":"year","begin_date":"$year-09-01","end_date":"${year + 1}-05-31"}
                    ]}}"""
                else -> 404 to "{}"
            }
        }.bundle
        assertEquals(3, fetched.academicPeriods.size)
        assertEquals(PeriodGradeKind.TRIMESTER, fetched.academicSystem)

        val flat = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            periodsSchedulesArray = array("""[
                {"id":"f1","name":"1","begin_date":"$year-09-01","end_date":"$year-11-20"},
                {"id":"f2","name":"2","begin_date":"$year-11-21","end_date":"${year + 1}-02-28"},
                {"id":"f3","name":"3","begin_date":"${year + 1}-03-01","end_date":"${year + 1}-05-31"}
            ]""")
        )
        assertEquals(PeriodGradeKind.TRIMESTER, flat.academicSystem)
        assertTrue(flat.academicPeriods.all { it.kind == PeriodGradeKind.TRIMESTER })
    }

    @Test
    fun movingPeriodBoundaryForwardUpdatesBothPeriodsAndRepairsStaleGradeWithoutCalendar() {
        val cal1 = array("""[
            {"id":"p1","name":"1 триместр","start":"$year-09-01","end":"$year-11-20","is_current":true},
            {"id":"p2","name":"2 триместр","start":"$year-11-21","end":"${year + 1}-02-28"},
            {"id":"p3","name":"3 триместр","start":"${year + 1}-03-01","end":"${year + 1}-05-31"}
        ]""")
        val b1 = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, periodsSchedulesArray = cal1,
            marksArray = array("""[{"id":"m-t2","value":4,"subject_id":7,"subject_name":"Алгебра","date":"$year-12-05","period_id":"p1"}]""")
        ).copy(liveGradeFeed = false) // simulate legacy bad periodId saved before hotfix
        val s1 = DiaryBundleMerger.merge(account, b1, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
        val d1 = s1.nextData.validate()
        val p1Id = d1.periods.first { it.externalId == "p1" }.id
        val p2Id = d1.periods.first { it.externalId == "p2" }.id
        assertEquals(p1Id, d1.grades.single().periodId)

        // Server shifts Trimester 1 end forward from Nov 20 to Nov 25 and Trimester 2 start to Nov 26.
        val cal2 = array("""[
            {"id":"p1","name":"1 триместр","start":"$year-09-01","end":"$year-11-25"},
            {"id":"p2","name":"2 триместр","start":"$year-11-26","end":"${year + 1}-02-28"},
            {"id":"p3","name":"3 триместр","start":"${year + 1}-03-01","end":"${year + 1}-05-31"}
        ]""")
        val b2 = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, periodsSchedulesArray = cal2
        ).copy(liveGradeFeed = true)
        val s2 = DiaryBundleMerger.merge(account, b2, d1, s1.links, emptyList(), emptyList(), emptyList())
        val d2 = s2.nextData.validate()
        val updatedPeriods = d2.orderedAcademicPeriods(LocalDate.of(year, 12, 10))
        assertEquals(LocalDate.of(year, 11, 25).toEpochDay(), updatedPeriods[0].endDay)
        assertEquals(LocalDate.of(year, 11, 26).toEpochDay(), updatedPeriods[1].startDay)
        assertEquals(p2Id, d2.grades.single().periodId)
        assertFalse("Stale isCurrent on p1 must be cleared", updatedPeriods[0].isCurrent)
        assertTrue("Active p2 covering today must be current", updatedPeriods[1].isCurrent)

        // Subsequent live sync with EMPTY periods_schedules still repairs an existing misbound grade against cached calendar.
        val corruptedGrade = d2.grades.single().copy(periodId = p1Id)
        val mergedLinks = (s1.links + s2.links).associateBy { it.entityType to it.externalId }.values.toList()
        val b3 = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student,
            marksArray = array("""[{"id":"m-t2-new","value":5,"subject_id":7,"subject_name":"Алгебра","date":"$year-12-03","period_id":"p1"}]""")
        ).copy(liveGradeFeed = true)
        val s3 = DiaryBundleMerger.merge(account, b3, d2.copy(grades = listOf(corruptedGrade)), mergedLinks, emptyList(), emptyList(), emptyList())
        val d3 = s3.nextData.validate()
        assertEquals(2, d3.gradesForPeriod(updatedPeriods[1]).size)
        assertTrue(d3.gradesForPeriod(updatedPeriods[0]).isEmpty())
    }

    @Test
    fun chronologicalOrderStaleIsCurrentRussianOrdinalsAndExtraHomeworkVisibility() {
        val y = AcademicYearEntity("y1", LocalDate.of(year, 9, 1).toEpochDay(), LocalDate.of(year + 1, 5, 31).toEpochDay())
        val t1 = AcademicPeriodEntity("t1", "y1", PeriodKind.TRIMESTER, "Первый триместр", LocalDate.of(year, 9, 1).toEpochDay(), LocalDate.of(year, 11, 20).toEpochDay(), orderIndex = 1)
        val t2 = AcademicPeriodEntity("t2", "y1", PeriodKind.TRIMESTER, "Второй триместр", LocalDate.of(year, 11, 21).toEpochDay(), LocalDate.of(year + 1, 2, 28).toEpochDay(), orderIndex = 0)
        val t3 = AcademicPeriodEntity("t3", "y1", PeriodKind.TRIMESTER, "Третий триместр", LocalDate.of(year + 1, 3, 1).toEpochDay(), LocalDate.of(year + 1, 5, 31).toEpochDay(), orderIndex = 3)
        val staleHalf = AcademicPeriodEntity("h1", "y1", PeriodKind.HALF, "1 полугодие", LocalDate.of(year, 9, 1).toEpochDay(), LocalDate.of(year, 12, 30).toEpochDay(), isCurrent = true)
        val data = SchoolData(years = listOf(y), periods = listOf(t1, t2, t3, staleHalf))
        val today = LocalDate.of(year + 1, 1, 15)
        assertEquals(PeriodKind.TRIMESTER, data.detectedAcademicSystem(today))
        assertEquals(listOf("t1", "t2", "t3"), data.orderedAcademicPeriods(today).map { it.id })

        val sampleGrade = GradeEntity("g-dec", "alg", 5, 1.0, "answer", LocalDate.of(year, 12, 10).toEpochDay())
        assertEquals("t2", sampleGrade.journalPeriod(data.copy(config = data.config.copy(academicSystem = PeriodKind.TRIMESTER)))?.id)

        assertEquals(1, extractPeriodOrdinal("Первый триместр"))
        assertEquals(2, extractPeriodOrdinal("Вторая четверть"))
        assertEquals(3, extractPeriodOrdinal("Третий триместр"))
        assertEquals(4, extractPeriodOrdinal("Четвертая четверть"))
        assertEquals(1, extractPeriodOrdinal("1 четверть"))

        // Regular subject with real grade and an extra homework during a schedule-less week stays visible.
        val eng = SubjectEntity("eng", "Английский язык")
        val realGrade = GradeEntity("g-eng", eng.id, 5, 1.0, "answer", LocalDate.of(year, 10, 10).toEpochDay())
        val extraHw = HomeworkEntity("hw-club", eng.id, "Speaking club", LocalDate.of(year, 12, 24).toEpochDay(), diaryActivityKind = "extra")
        val view = SchoolData(subjects = listOf(eng), grades = listOf(realGrade), homework = listOf(extraHw), managedSubjectIds = setOf(eng.id)).presentationData()
        assertFalse(eng.id in view.hiddenDiarySubjectIds)
        assertEquals(listOf(realGrade), view.grades)
        assertTrue(view.homework.isEmpty())
    }
}
