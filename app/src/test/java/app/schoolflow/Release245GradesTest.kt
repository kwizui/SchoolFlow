package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.AppConfig
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.ExternalEntityLinkEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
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
import app.schoolflow.domain.currentAcademicPeriod
import app.schoolflow.domain.detectedAcademicSystem
import app.schoolflow.domain.orderedAcademicPeriods
import app.schoolflow.domain.resolveGradeTeacher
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class Release245GradesTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val student = DiaryStudentProfile("600", "Т", "7А", "Ш", "Москва")
    private val account = DiaryAccountEntity(
        id = "acc-245", ownerKey = "u", providerId = "mesh",
        externalStudentId = "600", displayName = "Т", regionLabel = "Москва"
    )

    private fun arr(raw: String): JsonArray = json.parseToJsonElement(raw).jsonArray

    private fun jwt(): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val exp = (System.currentTimeMillis() / 1000L) + 3600L
        return enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
            enc.encodeToString("""{"exp":$exp,"sub":"u-245","rls":"1:{student}"}""".toByteArray()) + ".sig"
    }

    private fun fetch(handler: (HttpUrl) -> Pair<Int, String>): Pair<DiaryFetchResult.Success, List<String>> = runBlocking {
        val seen = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            seen += url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
            val (code, body) = when (url.encodedPath) {
                "/api/family/mobile/v1/profile" ->
                    200 to """{"profile":{"id":500},"children":[{"id":600,"first_name":"Т","contingent_guid":"11112222-3333-4444-5555-666677778888"}]}"""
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
            account,
            DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20), includeCurriculum = false)
        )
        assertTrue("Expected Success, got $res", res is DiaryFetchResult.Success)
        (res as DiaryFetchResult.Success) to seen.toList()
    }

    @Test
    fun pastGradeTeachersEnrichedByLessonIdWithoutExtraScheduleCallsOrConflictGuessing() {
        val (result, calls) = fetch { url ->
            when {
                url.encodedPath.endsWith("/marks") -> 200 to """{"payload":[
                    {"id":"m-id","subject_id":10,"subject_name":"Предмет А","value":"5","date":"2026-10-12","lesson_schedule_item_id":9001},
                    {"id":"m-unlinked","subject_id":20,"subject_name":"Предмет Б","value":"4","date":"2026-11-18"}
                ]}"""
                url.encodedPath.endsWith("/lesson_schedule_items/9001") -> 200 to """{
                    "id": 9001,
                    "subject_id": 10,
                    "date": "2026-10-12",
                    "teacher": {"last_name": "Петрова", "first_name": "Анна", "middle_name": "Игоревна"}
                }"""
                else -> 200 to """{"payload":[]}"""
            }
        }
        assertTrue(calls.any { it.contains("/lesson_schedule_items/9001") })
        assertTrue("Unlinked past grades must not spam /schedule during bulk sync", calls.none { it.contains("/family/mobile/v1/schedule") })

        val byId = result.bundle.grades.associateBy { it.externalId }
        assertEquals("Петрова Анна Игоревна", byId["m-id"]?.teacherName)
        assertTrue("Unlinked grade without lesson/schedule metadata must stay blank", byId["m-unlinked"]?.teacherName.isNullOrBlank())

        val merged = DiaryBundleMerger.merge(account, result.bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
        val data = merged.nextData.validate()
        val mId = data.grades.first { it.value == 5 }
        val mUnlinked = data.grades.first { it.value == 4 }
        assertEquals("Петрова Анна Игоревна", resolveGradeTeacher(data, mId, readOnly = true))
        assertNull(resolveGradeTeacher(data, mUnlinked, readOnly = true))

        // When exact schedule day is loaded (lazily on GradeDetailScreen), unambiguous teacher resolves while conflict stays blank.
        val lazyParsed = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            marksArray = arr("""[
                {"id":"m-date","subject_id":20,"subject_name":"Предмет Б","value":"4","date":"2026-11-18"},
                {"id":"m-conflict","subject_id":30,"subject_name":"Предмет В","value":"3","date":"2026-11-18"}
            ]"""),
            scheduleItemsArray = arr("""[
                {"lesson":{"id":9010,"subject_id":20,"date":"2026-11-18","begin_time":"09:00","teacher":{"last_name":"Смирнов","first_name":"Олег","middle_name":"Петрович"}}},
                {"lesson":{"id":9011,"subject_id":30,"date":"2026-11-18","begin_time":"10:00","teacher":{"last_name":"Иванова","first_name":"Мария","middle_name":"Сергеевна"}}},
                {"lesson":{"id":9012,"subject_id":30,"date":"2026-11-18","begin_time":"11:00","teacher":{"last_name":"Козлов","first_name":"Дмитрий","middle_name":"Ильич"}}}
            ]""")
        )
        val lazyById = lazyParsed.grades.associateBy { it.externalId }
        assertEquals("Смирнов Олег Петрович", lazyById["m-date"]?.teacherName)
        assertTrue("Conflicting same-day teachers must stay blank", lazyById["m-conflict"]?.teacherName.isNullOrBlank())
    }

    @Test
    fun collectMarkResolvesScheduleLessonIdAndEnrichmentDirectoryWithoutAmbiguity() {
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            marksArray = arr("""[
                {"id":"mk1","subject_id":10,"subject_name":"Предмет А","value":"5","date":"2026-11-10","schedule_lesson_id":"777"},
                {"id":"mk2","subject_id":10,"subject_name":"Предмет А","value":"4","date":"2026-11-11","teacher_id":"42"},
                {"id":"mk3","subject_id":20,"subject_name":"Предмет Б","value":"3","date":"2026-11-12"}
            ]"""),
            scheduleItemsArray = arr("""[
                {"lesson":{"schedule_item_id":"777","subject_id":10,"date":"2026-11-10","begin_time":"08:30","teacher":{"id":"42","last_name":"Волкова","first_name":"Елена","middle_name":"Юрьевна"}}},
                {"lesson":{"schedule_item_id":"778","subject_id":20,"date":"2026-11-12","begin_time":"09:30","teacher":{"last_name":"Соколов","first_name":"Илья","middle_name":"Андреевич"}}},
                {"lesson":{"schedule_item_id":"779","subject_id":20,"date":"2026-11-12","begin_time":"10:30"}}
            ]""")
        )
        val byId = bundle.grades.associateBy { it.externalId }
        assertEquals("Волкова Елена Юрьевна", byId["mk1"]?.teacherName)
        assertEquals("Волкова Елена Юрьевна", byId["mk2"]?.teacherName)
        assertTrue("Partial unknown lesson on same day must not guess teacher", byId["mk3"]?.teacherName.isNullOrBlank())
    }

    @Test
    fun periodSystemDeduplicatesDuplicatesPrefersValidAttestationOverFiveModulesAndIgnoresFutureCurrent() {
        val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val mods = (1..5).map { idx ->
            AcademicPeriodEntity(
                id = "m$idx", yearId = "y1", kind = PeriodKind.QUARTER, name = "Период $idx",
                startDay = LocalDate.of(2026, 9, 1).plusDays((idx - 1) * 50L).toEpochDay(),
                endDay = LocalDate.of(2026, 9, 1).plusDays(idx * 50L - 10L).toEpochDay(),
                externalId = "mod-$idx", orderIndex = idx
            )
        }
        val t1 = AcademicPeriodEntity("t1", "y1", PeriodKind.TRIMESTER, "Аттестационный период 1",
            LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 29).toEpochDay(), externalId = "att-1", orderIndex = 1)
        val t1Dup = AcademicPeriodEntity("t1-dup", "y1", PeriodKind.TRIMESTER, "1 триместр",
            LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 29).toEpochDay(), externalId = "", orderIndex = 0)
        val t2 = AcademicPeriodEntity("t2", "y1", PeriodKind.TRIMESTER, "Аттестационный период 2",
            LocalDate.of(2026, 11, 30).toEpochDay(), LocalDate.of(2027, 2, 20).toEpochDay(), externalId = "att-2", orderIndex = 2)
        val t3FutureFlag = AcademicPeriodEntity("t3", "y1", PeriodKind.TRIMESTER, "Аттестационный период 3",
            LocalDate.of(2027, 3, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay(), externalId = "att-3", isCurrent = true, orderIndex = 3)

        val data = SchoolData(
            years = listOf(y),
            periods = mods + listOf(t1, t1Dup, t2, t3FutureFlag),
            config = AppConfig(academicSystem = PeriodKind.QUARTER)
        )
        val today = LocalDate.of(2026, 12, 23)
        assertEquals(PeriodKind.TRIMESTER, data.detectedAcademicSystem(today))
        val ordered = data.orderedAcademicPeriods(today)
        assertEquals(listOf("t1", "t2", "t3"), ordered.map { it.id })
        assertEquals("t2", data.currentAcademicPeriod(today)?.id)

        // When today is in winter break before t3 starts, stale isCurrent on future t3 must NOT select t3.
        val breakDay = LocalDate.of(2027, 2, 24)
        assertEquals("t2", data.currentAcademicPeriod(breakDay)?.id)
    }

    @Test
    fun mergerPrunesUnreferencedStaleWrongKindModulePeriodsAfterSwitchingToTrimesters() {
        val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val m1 = AcademicPeriodEntity("m1", "y1", PeriodKind.QUARTER, "Первый период",
            LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 10, 23).toEpochDay(), externalId = "mod-1", orderIndex = 1)
        val m2 = AcademicPeriodEntity("m2", "y1", PeriodKind.QUARTER, "Второй период",
            LocalDate.of(2026, 11, 2).toEpochDay(), LocalDate.of(2026, 12, 30).toEpochDay(), externalId = "mod-2", orderIndex = 2)
        val legacyGrade = GradeEntity("gr-1", "s1", 5, 1.0, "answer", LocalDate.of(2026, 11, 17).toEpochDay(), periodId = "m2")
        val legacyLinks = listOf(
            ExternalEntityLinkEntity(accountId = account.id, ownerKey = "u", providerId = "mesh",
                entityType = "academic_period", externalId = "mod-1", localEntityId = "m1", contentHash = "h1", updatedAt = 1L),
            ExternalEntityLinkEntity(accountId = account.id, ownerKey = "u", providerId = "mesh",
                entityType = "academic_period", externalId = "mod-2", localEntityId = "m2", contentHash = "h2", updatedAt = 1L),
            ExternalEntityLinkEntity(accountId = account.id, ownerKey = "u", providerId = "mesh",
                entityType = "subject", externalId = "10", localEntityId = "s1", contentHash = "hs", updatedAt = 1L),
            ExternalEntityLinkEntity(accountId = account.id, ownerKey = "u", providerId = "mesh",
                entityType = "grade", externalId = "g1", localEntityId = "gr-1", contentHash = "hg", updatedAt = 1L)
        )
        val current = SchoolData(
            subjects = listOf(app.schoolflow.data.SubjectEntity("s1", "Предмет А")),
            grades = listOf(legacyGrade),
            years = listOf(y),
            periods = listOf(m1, m2),
            config = AppConfig(academicSystem = PeriodKind.QUARTER)
        )
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            marksArray = arr("""[{"id":"g1","subject_id":10,"subject_name":"Предмет А","value":"5","date":"2026-11-17"}]"""),
            subjectMarksArray = arr("""[{
                "subject_id":10,"subject_name":"Предмет А",
                "periods":[
                    {"id":"att-1","title":"Аттестационный период 1","start_iso":"2026-09-01","end_iso":"2026-11-29","marks":[{"id":"g1","value":"5","date":"2026-11-17"}]},
                    {"id":"att-2","title":"Аттестационный период 2","start_iso":"2026-11-30","end_iso":"2027-02-20","marks":[]}
                ]
            }]""")
        ).copy(liveGradeFeed = true)
        val merged = DiaryBundleMerger.merge(account, bundle, current, legacyLinks, emptyList(), emptyList(), emptyList())
        val next = merged.nextData.validate()
        assertTrue(next.periods.none { it.kind == PeriodKind.QUARTER })
        assertEquals(setOf("att-1", "att-2"), next.periods.map { it.externalId }.toSet())
        assertTrue(merged.removedLinks.any { it.entityType == "academic_period" && it.externalId == "mod-1" })
        assertTrue(merged.removedLinks.any { it.entityType == "academic_period" && it.externalId == "mod-2" })
    }
}
