package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.ExternalEntityLinkEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.diary.AuthorizedMesRestProvider
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryDateRange
import app.schoolflow.diary.DiaryFetchResult
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.DiarySyncBundle
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.ExternalAcademicPeriod
import app.schoolflow.diary.ExternalGrade
import app.schoolflow.diary.ExternalSubject
import app.schoolflow.diary.MeshOAuthAuthenticator
import app.schoolflow.diary.MeshProvider
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.PeriodGradeKind
import app.schoolflow.diary.meshMarkDay
import app.schoolflow.diary.meshMarkValue
import app.schoolflow.diary.meshStudentMatches
import app.schoolflow.diary.readMeshGradePage
import app.schoolflow.domain.gradesForPeriod
import app.schoolflow.domain.validate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class Release242AlphaHotfixTest {

    private fun makeJwt(sub: String = "hotfix-user-012345", expOffsetSec: Long = 3600L): String {
        val exp = (System.currentTimeMillis() / 1000L) + expOffsetSec
        val enc = Base64.getUrlEncoder().withoutPadding()
        return enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
            enc.encodeToString("""{"exp":$exp,"sub":"$sub","rls":"1:{student}"}""".toByteArray()) +
            ".sig123456789"
    }

    private fun tokenStoreFor(accountId: String, jwt: String): DiaryTokenStorage = object : DiaryTokenStorage {
        private val map = mutableMapOf(
            accountId to DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = jwt,
                refreshToken = "refresh-token-valid",
                meshRefreshToken = "refresh-token-valid",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                profileId = "500",
                roleId = "1"
            )
        )
        override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { map[accountId] = tokens }
        override fun loadTokens(accountId: String): DiaryOAuthTokens? = map[accountId]
        override fun removeTokens(accountId: String) { map.remove(accountId) }
        override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
        override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
        override fun clearAll() { map.clear() }
    }

    @Test
    fun versionIs243Alpha() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun forSubjectMergePreservesMarksAndPeriodsFromShortWithoutClobbering() {
        val shortObj = Json.parseToJsonElement(
            """
            {
              "subject_id": 10,
              "subject_name": "Алгебра",
              "count": 4,
              "year_mark": "5",
              "marks": [
                {"id": "m1", "value": "5", "date": "2026-09-10", "comment": "Отлично"},
                {"id": "m2", "value": "4", "date": "2026-09-15"}
              ],
              "periods": [
                {
                  "id": 101,
                  "title": "1 четверть",
                  "start_iso": "2026-09-01",
                  "end_iso": "2026-10-25",
                  "marks": [{"id": "m1", "value": "5", "date": "2026-09-10"}]
                }
              ]
            }
            """.trimIndent()
        ).jsonObject
        val forSubjectObj = Json.parseToJsonElement(
            """
            {
              "subject_id": 10,
              "marks": [
                {"id": "m1", "value": "5", "weight": 2.0, "date": "2026-09-10"},
                {"id": "m3", "value": "3", "date": "2026-11-12"}
              ],
              "periods": [
                {
                  "id": 101,
                  "title": "1 четверть",
                  "marks": [{"id": "m4", "value": "5", "date": "2026-10-02"}]
                },
                {
                  "id": 102,
                  "title": "2 четверть",
                  "start_iso": "2026-11-05",
                  "end_iso": "2026-12-28",
                  "marks": [{"id": "m3", "value": "3", "date": "2026-11-12"}]
                }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val merged = AuthorizedMesRestProvider.mergeSubjectMarksObject(shortObj, forSubjectObj)
        assertEquals("5", merged["year_mark"]?.toString()?.trim('"'))

        val marks = merged["marks"]!!.jsonArray.map { it.jsonObject }
        assertEquals(setOf("m1", "m2", "m3"), marks.map { it["id"]!!.toString().trim('"') }.toSet())
        val m1 = marks.first { it["id"]!!.toString().trim('"') == "m1" }
        assertEquals("2.0", m1["weight"]!!.toString())
        assertEquals("Отлично", m1["comment"]!!.toString().trim('"'))

        val periods = merged["periods"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, periods.size)
        val p1 = periods.first { it["id"]!!.toString() == "101" }
        assertEquals("2026-09-01", p1["start_iso"]!!.toString().trim('"'))
        val p1MarkIds = p1["marks"]!!.jsonArray.map { it.jsonObject["id"]!!.toString().trim('"') }.toSet()
        assertEquals(setOf("m1", "m4"), p1MarkIds)
    }

    @Test
    fun providerRecoversFromUnreadableOrEmptyMobileMarksAndBlocksPruningOnSubjectMarksFailure() = runBlocking {
        val year = LocalDate.now().let { if (it.monthValue >= 8) it.year else it.year - 1 }
        val account = DiaryAccountEntity(id = "acc-hf", providerId = "mesh", externalStudentId = "600", displayName = "Test")

        suspend fun runCase(
            mobileMarksBody: String,
            webMarksBody: String = """{"payload":[{"id":"w1","student_id":"600","subject_id":7,"subject_name":"Алгебра","value":"5","date":"$year-10-05"}]}""",
            subjectMarksCode: Int = 200,
            subjectMarksBody: String = """{"payload":[{"subject_id":7,"subject_name":"Алгебра","count":1,"marks":[{"id":"w1","value":"5","date":"$year-10-05"}]}]}""",
            forSubjectBody: String = """{"payload":{"periods":[{"id":1,"title":"1 четверть","marks":[{"id":"fs1","value":"4","date":"$year-10-06"}]}]}}"""
        ): DiarySyncBundle {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val (code, body) = when (path) {
                    "/api/family/mobile/v1/profile" ->
                        200 to """{"profile":{"id":500},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888","first_name":"А","last_name":"Б"}]}"""
                    "/api/eventcalendar/v1/api/events" -> 200 to """{"response":[]}"""
                    "/api/family/mobile/v1/marks" -> 200 to mobileMarksBody
                    "/api/family/web/v1/marks" -> 200 to webMarksBody
                    "/api/family/mobile/v1/subject_marks/short" -> subjectMarksCode to subjectMarksBody
                    "/api/family/web/v1/subject_marks/short" -> subjectMarksCode to subjectMarksBody
                    "/api/family/mobile/v1/subject_marks/for_subject" -> 200 to forSubjectBody
                    "/api/family/mobile/v1/homeworks/short" -> 200 to """{"payload":[]}"""
                    "/api/family/mobile/v1/periods_schedules" -> 200 to """{"payload":[]}"""
                    else -> 404 to "{}"
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            val auth = MeshOAuthAuthenticator(client).apply {
                clientIdOverride = "cid"; authBaseUrl = "https://stub.local"; schoolApiBaseUrl = "https://stub.local"
            }
            val provider = MeshProvider(auth, tokenStoreFor(account.id, makeJwt()), client).apply {
                apiBaseOverride = "https://stub.local/api"; secondaryBaseOverride = "https://stub.local"
            }
            val res = provider.fetchBundle(account, DiaryDateRange(LocalDate.now(), LocalDate.now().plusDays(6)))
            assertTrue("Expected success: $res", res is DiaryFetchResult.Success)
            return (res as DiaryFetchResult.Success).bundle
        }

        // 1. Alternate {"data":[...]} wrapper parses directly.
        val altBundle = runCase(
            mobileMarksBody = """{"data":[{"id":"d1","student_id":"600","subject_id":7,"subject_name":"Алгебра","value":"4","date":"$year-10-03"}]}""",
            subjectMarksBody = """{"payload":[]}"""
        )
        assertEquals(listOf("d1"), altBundle.grades.map { it.externalId })

        // 2. Unreadable mobile /marks schema falls back to web /marks.
        val unreadableBundle = runCase(mobileMarksBody = """{"unexpected":true}""")
        assertTrue("Expected web fallback grade w1: ${unreadableBundle.grades}", unreadableBundle.grades.any { it.externalId == "w1" })

        // 3. Empty mobile /marks while subject_marks declares count > 0 falls back to web /marks.
        val emptyMobileBundle = runCase(mobileMarksBody = """{"payload":[]}""")
        assertTrue("Expected web fallback grade w1: ${emptyMobileBundle.grades}", emptyMobileBundle.grades.any { it.externalId == "w1" })

        // 4. Failed subject_marks/short disables completeGradeFeed so cached grades can NEVER be wiped.
        val failedSubjectMarks = runCase(
            mobileMarksBody = """{"payload":[]}""",
            webMarksBody = """{"payload":[]}""",
            subjectMarksCode = 500,
            subjectMarksBody = """{"error":"down"}"""
        )
        assertNull("Must not claim completeness when subject_marks failed", failedSubjectMarks.completeGradeFeed)

        // 5. Payload-wrapped for_subject merges without losing /short marks.
        val mergedForSubject = runCase(
            mobileMarksBody = """{"payload":[]}""",
            webMarksBody = """{"payload":[]}""",
            subjectMarksBody = """{"payload":[{"subject_id":7,"subject_name":"Алгебра","count":2,"marks":[{"id":"short1","value":"5","date":"$year-10-05"}]}]}"""
        )
        assertEquals(setOf("short1", "fs1"), mergedForSubject.grades.map { it.externalId }.toSet())
    }

    @Test
    fun parallel401RefreshRetriesSubjectMarksAndPeriodsWithFreshToken() = runBlocking {
        val year = LocalDate.now().let { if (it.monthValue >= 8) it.year else it.year - 1 }
        val account = DiaryAccountEntity(id = "acc-401", providerId = "mesh", externalStudentId = "600", displayName = "Test")
        val staleJwt = makeJwt("stale-user-0123456")
        val freshJwt = makeJwt("fresh-user-0123456")
        val refreshed = AtomicBoolean(false)
        val calls = CopyOnWriteArrayList<String>()

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val authHeader = req.header("Authorization").orEmpty()
            calls += "$path|${if (authHeader.contains(freshJwt)) "fresh" else "stale"}"

            val (code, body) = when (path) {
                "/api/family/mobile/v1/profile" ->
                    200 to """{"profile":{"id":500},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888","first_name":"А","last_name":"Б"}]}"""
                "/v3/token/refresh",
                "/sps/oauth/te" -> {
                    refreshed.set(true)
                    200 to """{"access_token":"$freshJwt","refresh_token":"refresh-2","expires_in":3600}"""
                }
                "/api/ej/acl/v1/mod-acl/users/profile_info" ->
                    200 to """[{"id":500,"type":"StudentProfile"}]"""
                "/api/eventcalendar/v1/api/events" ->
                    if (authHeader.contains(staleJwt)) 401 to "{}" else 200 to """{"response":[]}"""
                "/api/family/mobile/v1/marks" ->
                    if (authHeader.contains(staleJwt)) 401 to "{}"
                    else 200 to """{"payload":[{"id":"m1","student_id":"600","subject_id":7,"subject_name":"Алгебра","value":"5","date":"$year-10-01"}]}"""
                "/api/family/mobile/v1/subject_marks/short",
                "/api/family/web/v1/subject_marks/short" ->
                    if (authHeader.contains(staleJwt)) 401 to "{}"
                    else 200 to """{"payload":[{"subject_id":7,"subject_name":"Алгебра","count":2,"marks":[{"id":"sm1","value":"4","date":"$year-10-02"}]}]}"""
                "/api/family/mobile/v1/subject_marks/for_subject" ->
                    200 to """{"subject_id":7,"periods":[{"id":1,"title":"1 четверть","marks":[{"id":"sm1","value":"4","date":"$year-10-02"}]}]}"""
                "/api/family/mobile/v1/periods_schedules" ->
                    if (authHeader.contains(staleJwt)) 401 to "{}"
                    else 200 to """{"payload":[{"periods":[{"id":"p1","name":"1 четверть","begin_date":"$year-09-01","end_date":"$year-10-25"}]}]}"""
                "/api/family/mobile/v1/homeworks/short" -> 200 to """{"payload":[]}"""
                else -> 404 to "{}"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

        val auth = MeshOAuthAuthenticator(client).apply {
            clientIdOverride = "cid"
            authBaseUrl = "https://stub.local"
            schoolApiBaseUrl = "https://stub.local"
        }
        val provider = MeshProvider(auth, tokenStoreFor(account.id, staleJwt), client).apply {
            apiBaseOverride = "https://stub.local/api"; secondaryBaseOverride = "https://stub.local"
        }
        val res = provider.fetchBundle(account, DiaryDateRange(LocalDate.now(), LocalDate.now().plusDays(6)))
        assertTrue("Expected success: $res", res is DiaryFetchResult.Success)
        assertTrue("Token must have been refreshed", refreshed.get())
        val bundle = (res as DiaryFetchResult.Success).bundle
        assertEquals(setOf("m1", "sm1"), bundle.grades.map { it.externalId }.toSet())
        assertTrue("Periods must be retried after parallel 401 refresh", bundle.academicPeriods.isNotEmpty())
        assertTrue("subject_marks/short must retry with fresh token: $calls", calls.any { it.contains("subject_marks/short|fresh") })
        assertTrue("periods_schedules must retry with fresh token: $calls", calls.any { it.contains("periods_schedules|fresh") })
    }

    @Test
    fun parserAcceptsNullStudentIdAlternateDatesPointCorrectedMarksAndNameOnlySubjects() {
        val marks = Json.parseToJsonElement(
            """
            [
              {"id":"n1","student_id":null,"subject_id":10,"subject_name":"Алгебра","value":"5*.","date":"15.10.2026","weight":2},
              {"id":"n2","subject_name":"Алгебра","value":"4","date":1792108800}
            ]
            """.trimIndent()
        ).jsonArray
        assertTrue(marks[0].jsonObject.meshStudentMatches("600"))
        assertEquals(5, JsonPrimitive("5*.").meshMarkValue()?.numeric)
        assertNotNull(marks[0].jsonObject.meshMarkDay())
        assertNotNull(marks[1].jsonObject.meshMarkDay())

        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("600", "Тест"),
            marksArray = marks
        )
        assertEquals(setOf("n1", "n2"), bundle.grades.map { it.externalId }.toSet())
        assertEquals(5, bundle.grades.first { it.externalId == "n1" }.value)
        assertTrue(bundle.grades.first { it.externalId == "n2" }.dateIso.isNotBlank())
        assertNotNull(readMeshGradePage(Json.parseToJsonElement("""{"payload":{"items":[{"id":"x"}]}}""")))
    }

    @Test
    fun mergerSavesGradesWhenOutOfYearPeriodExistsWithoutSliverPeriodsOrValidationCrash() {
        val yPrev = AcademicYearEntity("y-prev", LocalDate.of(2025, 9, 1).toEpochDay(), LocalDate.of(2026, 8, 31).toEpochDay())
        val yCurr = AcademicYearEntity("y-curr", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val existingP1 = AcademicPeriodEntity(
            id = "p1-local", yearId = "y-curr", kind = PeriodKind.QUARTER,
            name = "1 четверть",
            startDay = LocalDate.of(2026, 9, 1).toEpochDay(),
            endDay = LocalDate.of(2026, 10, 25).toEpochDay(),
            externalId = "old-101", orderIndex = 1
        )
        val account = DiaryAccountEntity(id = "acc-1", ownerKey = "local", providerId = "mesh", externalStudentId = "101", displayName = "Тест")
        val initialLinks = listOf(
            ExternalEntityLinkEntity(
                accountId = "acc-1", ownerKey = "local", providerId = "mesh",
                entityType = "academic_period", externalId = "old-101",
                localEntityId = "p1-local", contentHash = "h"
            )
        )
        val bundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("101", "Тест"),
            subjects = listOf(ExternalSubject("math", "Алгебра")),
            academicPeriods = listOf(
                // Different ID overlapping existing period by >1 day (must NOT slice into a 1-day sliver).
                ExternalAcademicPeriod("new-101", "1 четверть", PeriodGradeKind.QUARTER, "2026-09-01", "2026-10-26", orderIndex = 1),
                // Out-of-year period sitting outside y-curr while y-prev prevents y-curr backward expansion.
                ExternalAcademicPeriod("future-summer", "Летний модуль", PeriodGradeKind.QUARTER, "2027-07-01", "2027-07-20", orderIndex = 5),
                // Adjacent previous-year period colliding with y-prev's span.
                ExternalAcademicPeriod("hist-1", "4 четверть 25/26", PeriodGradeKind.QUARTER, "2026-04-01", "2026-05-31", orderIndex = 4)
            ),
            grades = listOf(
                ExternalGrade("g1", "math", "Алгебра", 5, 1.0, "2026-10-26", periodExternalId = "new-101"),
                ExternalGrade("g2", "math", "Алгебра", 4, 2.0, "2026-11-10")
            )
        )

        val merged = DiaryBundleMerger.merge(
            account = account,
            bundle = bundle,
            current = SchoolData(years = listOf(yPrev, yCurr), periods = listOf(existingP1)),
            initialLinks = initialLinks,
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        val validated = merged.nextData.validate()
        assertEquals(2, validated.grades.size)
        // Must NOT create a bogus 1-day sliver period (2026-10-26..2026-10-26).
        assertFalse(validated.periods.any { it.startDay == it.endDay })
    }

    @Test
    fun gradesForPeriodMatchesCrossKindByDateWithoutLeakingSameKindPeriods() {
        val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val q1 = AcademicPeriodEntity("q1", "y1", PeriodKind.QUARTER, "1 четверть", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 10, 25).toEpochDay(), orderIndex = 1)
        val q2 = AcademicPeriodEntity("q2", "y1", PeriodKind.QUARTER, "2 четверть", LocalDate.of(2026, 11, 5).toEpochDay(), LocalDate.of(2026, 12, 28).toEpochDay(), orderIndex = 2)
        val h1 = AcademicPeriodEntity("h1", "y1", PeriodKind.HALF, "1 полугодие", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 12, 28).toEpochDay(), orderIndex = 1)

        val crossKindGrade = GradeEntity("g-half", "alg", 5, 1.0, "answer", LocalDate.of(2026, 11, 15).toEpochDay(), periodId = "h1")
        val sameKindQ1Grade = GradeEntity("g-q1", "alg", 4, 1.0, "answer", LocalDate.of(2026, 11, 16).toEpochDay(), periodId = "q1")
        val data = SchoolData(years = listOf(y), periods = listOf(q1, q2, h1), grades = listOf(crossKindGrade, sameKindQ1Grade))

        val q2Grades = data.gradesForPeriod(q2)
        assertTrue("Cross-kind bound grade in q2 dates must remain visible", q2Grades.any { it.id == "g-half" })
        assertFalse("Same-kind grade bound to q1 must NEVER leak into q2", q2Grades.any { it.id == "g-q1" })
        assertTrue("Same-kind grade bound to q1 stays in q1", data.gradesForPeriod(q1).any { it.id == "g-q1" })
    }
}
