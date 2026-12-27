package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.DiaryAccountEntity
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
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.MeshOAuthAuthenticator
import app.schoolflow.diary.MeshProvider
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.PeriodGradeKind
import app.schoolflow.domain.average
import app.schoolflow.domain.extractPeriodOrdinal
import app.schoolflow.domain.findFinalGradeForPeriod
import app.schoolflow.domain.gradesForPeriod
import app.schoolflow.domain.orderedAcademicPeriods
import app.schoolflow.domain.validate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class Release244GradesTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val year = 2026
    private val student = DiaryStudentProfile("s-test", "У", "7А", "Ш", "Москва")
    private val account = DiaryAccountEntity(
        id = "acc-244", ownerKey = "u", providerId = "mesh",
        externalStudentId = "s-test", displayName = "У", regionLabel = "Москва"
    )

    private fun arr(raw: String): JsonArray = json.parseToJsonElement(raw).jsonArray

    private fun jwt(): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val exp = (System.currentTimeMillis() / 1000L) + 3600L
        return enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
            enc.encodeToString("""{"exp":$exp,"sub":"u-244","rls":"1:{student}"}""".toByteArray()) + ".sig"
    }

    private fun fetch(handler: (HttpUrl) -> Pair<Int, String>): Pair<DiaryFetchResult.Success, List<String>> = runBlocking {
        val seen = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            seen += url.encodedPath
            val (code, body) = when (url.encodedPath) {
                "/api/family/mobile/v1/profile" ->
                    200 to """{"profile":{"id":500},"children":[{"id":600,"first_name":"Тест","contingent_guid":"11112222-3333-4444-5555-666677778888"}]}"""
                else -> handler(url)
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("OK").body(body.toResponseBody()).build()
        }.build()
        val store = object : DiaryTokenStorage {
            private val map = mutableMapOf(
                account.id to DiaryOAuthTokens(
                    DiaryProviderId.MESH, jwt(), "r", "r",
                    System.currentTimeMillis() + 3_600_000L, profileId = "500", roleId = "1"
                )
            )
            override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { map[accountId] = tokens }
            override fun loadTokens(accountId: String): DiaryOAuthTokens? = map[accountId]
            override fun removeTokens(accountId: String) { map.remove(accountId) }
            override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
            override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
            override fun clearAll() = map.clear()
        }
        val auth = MeshOAuthAuthenticator(client).apply {
            clientIdOverride = "test-client"
            authBaseUrl = "https://stub.local"
            schoolApiBaseUrl = "https://stub.local"
        }
        val provider = MeshProvider(auth, store, client).apply {
            apiBaseOverride = "https://stub.local/api"
            secondaryBaseOverride = "https://stub.local"
        }
        val res = provider.fetchBundle(
            account.copy(externalStudentId = "600"),
            DiaryDateRange(LocalDate.of(year, 12, 14), LocalDate.of(year, 12, 20), includeCurriculum = false)
        )
        assertTrue("Expected Success, got $res", res is DiaryFetchResult.Success)
        (res as DiaryFetchResult.Success) to seen.toList()
    }

    private val fiveModulesJson = """
        [
          {"id":"mod-1","name":"Первый период","begin_date":"2026-09-01","end_date":"2026-10-23","number":1},
          {"id":"mod-2","name":"Второй период","begin_date":"2026-11-02","end_date":"2026-12-30","number":2,"is_current":true},
          {"id":"mod-3","name":"Третий период","begin_date":"2027-01-11","end_date":"2027-02-20","number":3},
          {"id":"mod-4","name":"Четвертый период","begin_date":"2027-03-01","end_date":"2027-04-02","number":4},
          {"id":"mod-5","name":"Пятый период","begin_date":"2027-04-12","end_date":"2027-05-31","number":5},
          {"id":"v-1","name":"Первые каникулы","begin_date":"2026-10-24","end_date":"2026-11-01","is_vacation":true},
          {"id":"v-2","name":"Вторые каникулы","begin_date":"2026-12-31","end_date":"2027-01-10","is_vacation":true},
          {"id":"v-3","name":"Третьи каникулы","begin_date":"2027-02-21","end_date":"2027-02-28","is_vacation":true},
          {"id":"v-4","name":"Четвертые каникулы","begin_date":"2027-04-03","end_date":"2027-04-11","is_vacation":true}
        ]
    """.trimIndent()

    @Test
    fun modularSchoolWithDatelessAttestationPeriodsDoesNotLeakPeriod1MarksIntoPeriod2() {
        val marks = arr("""[
            {"id":"g1","subject_id":10,"subject_name":"Предмет А","value":"4","weight":1,"date":"2026-10-13"},
            {"id":"g2","subject_id":10,"subject_name":"Предмет А","value":"5","weight":1,"date":"2026-11-03"},
            {"id":"g3","subject_id":10,"subject_name":"Предмет А","value":"5","weight":1,"date":"2026-11-17"},
            {"id":"g4","subject_id":10,"subject_name":"Предмет А","value":"4","weight":1,"date":"2026-12-08"},
            {"id":"g5","subject_id":20,"subject_name":"Предмет Б","value":"5","weight":1,"date":"2026-11-16"},
            {"id":"g6","subject_id":20,"subject_name":"Предмет Б","value":"2","weight":1,"date":"2026-11-30"}
        ]""")
        val subjectMarks = arr("""[
            {
              "subject_id": 10, "subject_name": "Предмет А",
              "periods": [
                {"id":"mod-1","title":"Аттестационный период 1","fixed_value":"5","value":"4.67","marks":[
                  {"id":"g1","value":"4","weight":1,"date":"2026-10-13"},
                  {"id":"g2","value":"5","weight":1,"date":"2026-11-03"},
                  {"id":"g3","value":"5","weight":1,"date":"2026-11-17"}
                ]},
                {"id":"mod-2","title":"Аттестационный период 2","value":"4.00","marks":[
                  {"id":"g4","value":"4","weight":1,"date":"2026-12-08"}
                ]}
              ]
            },
            {
              "subject_id": 20, "subject_name": "Предмет Б",
              "periods": [
                {"id":"mod-1","title":"Аттестационный период 1","fixed_value":"5","value":"5.00","marks":[
                  {"id":"g5","value":"5","weight":1,"date":"2026-11-16"}
                ]},
                {"id":"mod-2","title":"Аттестационный период 2","value":"2.00","marks":[
                  {"id":"g6","value":"2","weight":1,"date":"2026-11-30"}
                ]}
              ]
            }
        ]""")

        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            marksArray = marks,
            subjectMarksArray = subjectMarks,
            periodsSchedulesArray = arr(fiveModulesJson)
        ).copy(liveGradeFeed = true)

        assertEquals(PeriodGradeKind.TRIMESTER, bundle.academicSystem)
        assertEquals(2, bundle.academicPeriods.size)
        assertEquals(4, bundle.holidays.size)
        assertEquals("2026-09-01", bundle.academicPeriods[0].startDateIso)
        assertEquals("2026-11-17", bundle.academicPeriods[0].endDateIso)
        assertEquals("2026-11-30", bundle.academicPeriods[1].startDateIso)

        // Simulate legacy 2.4.3 state where 5 QUARTER modules and misbound grades/finals were already persisted.
        val legacyYear = AcademicYearEntity("y-old", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val legacyMod1 = AcademicPeriodEntity("m1", "y-old", PeriodKind.QUARTER, "Первый период",
            LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 10, 23).toEpochDay(), externalId = "mod-1", orderIndex = 1)
        val legacyMod2 = AcademicPeriodEntity("m2", "y-old", PeriodKind.QUARTER, "Второй период",
            LocalDate.of(2026, 11, 2).toEpochDay(), LocalDate.of(2026, 12, 30).toEpochDay(), externalId = "mod-2", isCurrent = true, orderIndex = 2)
        val legacySubj = app.schoolflow.data.SubjectEntity("sub-a", "Предмет А")
        val legacyGradeLeaked = GradeEntity("gr-leaked", "sub-a", 5, 1.0, "answer", LocalDate.of(2026, 11, 17).toEpochDay(), periodId = "m2")
        val legacyLinks = listOf(
            app.schoolflow.data.ExternalEntityLinkEntity(accountId = account.id, ownerKey = "u", providerId = "mesh",
                entityType = "academic_period", externalId = "mod-1", localEntityId = "m1", contentHash = "h1", updatedAt = 1L),
            app.schoolflow.data.ExternalEntityLinkEntity(accountId = account.id, ownerKey = "u", providerId = "mesh",
                entityType = "academic_period", externalId = "mod-2", localEntityId = "m2", contentHash = "h2", updatedAt = 1L),
            app.schoolflow.data.ExternalEntityLinkEntity(accountId = account.id, ownerKey = "u", providerId = "mesh",
                entityType = "subject", externalId = "10", localEntityId = "sub-a", contentHash = "hs", updatedAt = 1L),
            app.schoolflow.data.ExternalEntityLinkEntity(accountId = account.id, ownerKey = "u", providerId = "mesh",
                entityType = "grade", externalId = "g3", localEntityId = "gr-leaked", contentHash = "hg", updatedAt = 1L)
        )
        val legacyFinals = listOf(
            app.schoolflow.data.PeriodFinalGradeEntity(
                id = "fin-1", accountId = account.id, ownerKey = "u", externalId = "period-10-mod-1",
                subjectId = "sub-a", subjectName = "Предмет А", periodName = "Аттестационный период 1",
                periodKind = "QUARTER", gradeValue = 5, weightedAverage = 4.67,
                startEpochDay = legacyMod1.startDay, endEpochDay = legacyMod1.endDay, periodExternalId = "mod-1"
            ),
            app.schoolflow.data.PeriodFinalGradeEntity(
                id = "fin-2", accountId = account.id, ownerKey = "u", externalId = "period-10-mod-2",
                subjectId = "sub-a", subjectName = "Предмет А", periodName = "Аттестационный период 2",
                periodKind = "QUARTER", weightedAverage = 4.00,
                startEpochDay = legacyMod2.startDay, endEpochDay = legacyMod2.endDay, periodExternalId = "mod-2"
            )
        )
        val legacyData = SchoolData(
            subjects = listOf(legacySubj),
            grades = listOf(legacyGradeLeaked),
            years = listOf(legacyYear),
            periods = listOf(legacyMod1, legacyMod2),
            config = app.schoolflow.data.AppConfig(academicSystem = PeriodKind.QUARTER)
        )

        val merged = DiaryBundleMerger.merge(account, bundle, legacyData, legacyLinks, emptyList(), legacyFinals, emptyList())
        val data = merged.nextData.validate()
        val ordered = data.orderedAcademicPeriods(LocalDate.of(2026, 12, 23))
        assertEquals(listOf("Аттестационный период 1", "Аттестационный период 2"), ordered.map { it.name })
        assertTrue(ordered.all { it.kind == PeriodKind.TRIMESTER })

        val subjA = data.subjects.first { it.name == "Предмет А" }.id
        val p1Marks = data.gradesForPeriod(ordered[0], subjA)
        val p2Marks = data.gradesForPeriod(ordered[1], subjA)
        assertEquals(3, p1Marks.size)
        assertEquals(1, p2Marks.size)
        assertEquals(4.67, average(p1Marks, weighted = true)!!, 0.01)
        assertEquals(4.00, average(p2Marks, weighted = true)!!, 0.01)

        // Finals upgraded in place with zero duplicate rows for Предмет А
        val finalsA = merged.periodFinalGrades.filter { it.subjectId == subjA && it.periodKind != "YEAR" }
        assertEquals(2, finalsA.size)
        assertTrue(finalsA.all { it.periodKind == "TRIMESTER" })
        assertEquals(4.67, findFinalGradeForPeriod(merged.periodFinalGrades, subjA, ordered[0], 0)?.weightedAverage ?: 0.0, 0.001)
        assertEquals(4.00, findFinalGradeForPeriod(merged.periodFinalGrades, subjA, ordered[1], 1)?.weightedAverage ?: 0.0, 0.001)
    }

    @Test
    fun explicitAttestationDatesOverrideStudyModulesAndStaleMarkPeriodId() {
        val marks = arr("""[
            {"id":"a1","subject_id":10,"subject_name":"Предмет А","value":"5","weight":1,"date":"2026-11-24","period_id":"mod-2"},
            {"id":"a2","subject_id":10,"subject_name":"Предмет А","value":"3","weight":1,"date":"2026-12-03","period_id":"mod-2"}
        ]""")
        val subjectMarks = arr("""[
            {
              "subject_id": 10, "subject_name": "Предмет А",
              "periods": [
                {"id":"att-1","title":"Аттестационный период 1","start_iso":"2026-09-01","end_iso":"2026-11-29","value":"5.00","marks":[
                  {"id":"a1","value":"5","weight":1,"date":"2026-11-24"}
                ]},
                {"id":"att-2","title":"Аттестационный период 2","start_iso":"2026-11-30","end_iso":"2027-02-20","value":"3.00","marks":[
                  {"id":"a2","value":"3","weight":1,"date":"2026-12-03"}
                ]}
              ]
            }
        ]""")
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            marksArray = marks,
            subjectMarksArray = subjectMarks,
            periodsSchedulesArray = arr(fiveModulesJson)
        ).copy(liveGradeFeed = true)
        assertEquals(PeriodGradeKind.TRIMESTER, bundle.academicSystem)
        assertEquals(listOf("att-1", "att-2"), bundle.academicPeriods.map { it.externalId })
        assertEquals("2026-11-29", bundle.academicPeriods[0].endDateIso)
        assertEquals("2026-11-30", bundle.academicPeriods[1].startDateIso)
        assertEquals("att-1", bundle.grades.first { it.externalId == "a1" }.periodExternalId)
        assertEquals("att-2", bundle.grades.first { it.externalId == "a2" }.periodExternalId)
    }

    @Test
    fun providerChecksEjAttestationScheduleForFiveModuleCalendarAndSkipsItForNormalTrimesters() {
        val (modular, modularCalls) = fetch { url ->
            when {
                url.encodedPath.endsWith("/mobile/v1/periods_schedules") -> 200 to """{"payload":$fiveModulesJson}"""
                url.encodedPath.endsWith("/ej/core/family/v1/periods_schedules") ->
                    200 to """{"payload":{"attestation_periods":[
                        {"id":"tr1","name":"1 триместр","type":"trimester","begin_date":"2026-09-01","end_date":"2026-11-29"},
                        {"id":"tr2","name":"2 триместр","type":"trimester","begin_date":"2026-11-30","end_date":"2027-02-28"},
                        {"id":"tr3","name":"3 триместр","type":"trimester","begin_date":"2027-03-01","end_date":"2027-05-31"}
                    ]}}"""
                else -> 200 to """{"payload":[]}"""
            }
        }
        assertTrue("Expected ej periods_schedules call, saw: $modularCalls", modularCalls.any { it.endsWith("/ej/core/family/v1/periods_schedules") })
        assertEquals(PeriodGradeKind.TRIMESTER, modular.bundle.academicSystem)
        assertEquals(3, modular.bundle.academicPeriods.size)
        assertEquals(4, modular.bundle.holidays.size)

        val (normal, normalCalls) = fetch { url ->
            when {
                url.encodedPath.endsWith("/mobile/v1/periods_schedules") ->
                    200 to """{"payload":{"periods":[
                        {"id":"t1","name":"1 триместр","type":"trimester","begin_date":"2026-09-01","end_date":"2026-11-30"},
                        {"id":"t2","name":"2 триместр","type":"trimester","begin_date":"2026-12-01","end_date":"2027-02-28"},
                        {"id":"t3","name":"3 триместр","type":"trimester","begin_date":"2027-03-01","end_date":"2027-05-31"}
                    ]}}"""
                else -> 200 to """{"payload":[]}"""
            }
        }
        assertFalse(normalCalls.any { it.endsWith("/ej/core/family/v1/periods_schedules") })
        assertEquals(3, normal.bundle.academicPeriods.size)
    }

    @Test
    fun ordinalsSupportFiveAndSixAndHalfYearNotFilteredAsYear() {
        assertEquals(5, extractPeriodOrdinal("Пятый период"))
        assertEquals(6, extractPeriodOrdinal("Шестой период"))
        assertEquals(5, extractPeriodOrdinal("V период"))
        assertEquals(6, extractPeriodOrdinal("VI период"))

        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            subjectMarksArray = arr("""[
                {
                  "subject_id": 10, "subject_name": "Предмет А",
                  "periods": [
                    {"id":"h1","title":"1 полугодие","start_iso":"2026-09-01","end_iso":"2026-12-30","marks":[{"id":"hm1","value":"5","date":"2026-10-10"}]},
                    {"id":"h2","title":"2 полугодие","start_iso":"2027-01-11","end_iso":"2027-05-31","marks":[{"id":"hm2","value":"4","date":"2027-02-10"}]}
                  ]
                }
            ]""")
        )
        assertEquals(PeriodGradeKind.SEMESTER, bundle.academicSystem)
        assertEquals(2, bundle.academicPeriods.size)
        assertNotNull(bundle.grades.firstOrNull { it.externalId == "hm1" })
        assertNotNull(bundle.grades.firstOrNull { it.externalId == "hm2" })
    }

    @Test
    fun liveSyncDoesNotFallbackToStaleQuarterModuleOnGapDayBetweenTrimesterSpans() {
        val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val mod2 = AcademicPeriodEntity("m2", "y1", PeriodKind.QUARTER, "Второй период",
            LocalDate.of(2026, 11, 2).toEpochDay(), LocalDate.of(2026, 12, 30).toEpochDay(), externalId = "mod-2")
        val att1 = AcademicPeriodEntity("a1", "y1", PeriodKind.TRIMESTER, "Аттестационный период 1",
            LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 27).toEpochDay(), externalId = "att:mod-1", orderIndex = 1)
        val att2 = AcademicPeriodEntity("a2", "y1", PeriodKind.TRIMESTER, "Аттестационный период 2",
            LocalDate.of(2026, 11, 30).toEpochDay(), LocalDate.of(2026, 12, 23).toEpochDay(), externalId = "att:mod-2", isCurrent = true, orderIndex = 2)
        val data = SchoolData(
            years = listOf(y),
            periods = listOf(mod2, att1, att2),
            config = app.schoolflow.data.AppConfig(academicSystem = PeriodKind.TRIMESTER)
        )
        val bundle = app.schoolflow.diary.DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = student,
            academicSystem = PeriodGradeKind.TRIMESTER,
            liveGradeFeed = true,
            grades = listOf(
                app.schoolflow.diary.ExternalGrade(
                    externalId = "gap-1", subjectExternalId = "10", subjectName = "Предмет А",
                    value = 5, dateIso = "2026-11-28", periodExternalId = "att:mod-1"
                )
            )
        )
        val merged = DiaryBundleMerger.merge(account, bundle, data, emptyList(), emptyList(), emptyList(), emptyList())
        assertEquals("a1", merged.nextData.grades.single().periodId)
    }
}
