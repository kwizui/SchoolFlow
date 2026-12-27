package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.JournalLinkRow
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryDateRange
import app.schoolflow.diary.DiaryFetchResult
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.MeshOAuthAuthenticator
import app.schoolflow.diary.MeshProvider
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.meshListPayload
import app.schoolflow.domain.TimedLesson
import app.schoolflow.domain.day
import app.schoolflow.domain.journalSubjectGroups
import app.schoolflow.domain.meshHomeworkForLesson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList

class Release219AlphaTest {
    private val date = LocalDate.of(2026, 12, 21)
    private val account = DiaryAccountEntity(id = "mesh", providerId = "mesh", externalStudentId = "600", displayName = "Ученик")

    @Test
    fun scheduleRequestsSelectedWeekWithoutTouchingMarkEndpoints() {
        val requested = CopyOnWriteArrayList<HttpUrl>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requested += request.url
            val body = when (request.url.encodedPath) {
                "/api/family/mobile/v1/profile" ->
                    """{"profile":{"id":500},"children":[{"id":600,"contingent_guid":"fixture-person","first_name":"Тест"}]}"""
                "/api/eventcalendar/v1/api/events" -> """{"response":[]}"""
                "/api/family/mobile/v1/homeworks/short" -> """{"data":{"items":[]}}"""
                "/api/family/web/v1/homeworks" ->
                    """{"payload":[{"homework_id":92,"subject_id":11,"subject_name":"Алгебра","homework":"№ 12","date_prepared_for":"$date"}]}"""
                else -> throw AssertionError(request.url.encodedPath)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val store = object : DiaryTokenStorage {
            override fun loadTokens(accountId: String) = DiaryOAuthTokens(DiaryProviderId.MESH, accessToken = "fixture",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L, profileId = "500", roleId = "1")
            override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) = Unit
            override fun removeTokens(accountId: String) = Unit
            override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
            override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
            override fun clearAll() = Unit
        }
        val auth = MeshOAuthAuthenticator(client).apply { clientIdOverride = "fixture-client" }
        val provider = MeshProvider(auth, store, client).apply {
            apiBaseOverride = "https://fixture.invalid/api"
            secondaryBaseOverride = "https://fixture.invalid"
        }
        val range = DiaryDateRange(date, date.plusDays(6), scheduleOnly = true)
        val response = runBlocking { provider.fetchBundle(account, range) }
        assertTrue("Unexpected fixture response: $response", response is DiaryFetchResult.Success)
        val result = response as DiaryFetchResult.Success
        assertEquals(range, result.bundle.homeworkWindow)
        assertEquals("№ 12", result.bundle.homework.single().body)
        assertNull(result.bundle.completeGradeFeed)
        assertTrue(result.bundle.grades.isEmpty())
        val homeworkRequests = requested.filter { "homeworks" in it.encodedPath }
        assertEquals(2, homeworkRequests.size)
        assertTrue(homeworkRequests.all { it.queryParameter("from") == date.toString() && it.queryParameter("to") == date.plusDays(6).toString() })
        assertEquals(date.toString(), requested.single { "/events" in it.encodedPath }.queryParameter("begin_date"))
    }

    @Test
    fun envelopeCannotProveAbsenceFromAnErrorOrAContinuation() {
        fun read(value: String) = meshListPayload(Json.parseToJsonElement(value), requireComplete = true)
        assertEquals(0, read("""{"data":{"items":[]}}""")?.size)
        assertNull(read("""{"error":"unavailable"}"""))
        assertNull(read("""{"payload":[],"next":"page2"}"""))
        assertNull(read("""{"response":[],"total":3}"""))
    }

    @Test
    fun assignmentDateDiffersFromDueDateAndLessonReferenceWins() {
        val raw = """
            {"events":[
              {"id":"issued","subject_id":11,"subject_name":"Алгебра","start_at":"2026-12-18T09:00:00","finish_at":"2026-12-18T09:45:00",
               "homework":[{"homework_id":"a","text":"Первое задание","date_prepared_for":"$date"}]},
              {"id":"due","schedule_item_id":"exact","subject_id":11,"subject_name":"Алгебра","start_at":"${date}T10:00:00","finish_at":"${date}T10:45:00"}],
             "homeworks":[{"homework_id":"a","lesson_id":"exact","subject_id":99,"date":"2026-12-18"},
                 {"homework_id":"b","subject_id":11,"subject_name":"Алгебра","text":"Второе задание","date_prepared_for":"$date"}]}
        """.trimIndent()
        val bundle = OctoDiaryCompatibleParser.parseImportedText(raw, providerId = DiaryProviderId.MESH).getOrThrow()
        val merged = DiaryBundleMerger.merge(account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
        val tasks = merged.nextData.homework
        val first = tasks.single { it.text == "Первое задание" }
        assertEquals("2026-12-18", first.diaryAssignedAt)
        assertEquals(date.toEpochDay(), first.dueDay)
        assertEquals(600, first.diaryLessonStartMinute)
        val row = TimedLesson(LessonEntity("lesson", first.subjectId, 1, 1), 600, 645)
        assertEquals(2, tasks.meshHomeworkForLesson(row, date).size)
        assertTrue(tasks.meshHomeworkForLesson(row, date.minusDays(3)).isEmpty())
    }

    @Test
    fun historicalScheduleLeavesWeeklyTemplateIntact() {
        val raw = """{"events":[{"id":"old","subject_id":11,"subject_name":"Алгебра","start_at":"${date}T10:00:00","finish_at":"${date}T10:45:00"}]}"""
        val bundle = OctoDiaryCompatibleParser.parseImportedText(raw, providerId = DiaryProviderId.MESH).getOrThrow()
        val subject = SubjectEntity(id = "math", name = "Алгебра")
        val weekly = LessonEntity(id = "weekly", subjectId = "math", weekday = 1, position = 1, startMinute = 540, endMinute = 585)
        val current = SchoolData(subjects = listOf(subject), lessons = listOf(weekly))
        val window = DiaryDateRange(date, date.plusDays(6), scheduleOnly = true)
        val result = DiaryBundleMerger.merge(account, bundle.copy(scheduleWindow = window), current,
            emptyList(), emptyList(), emptyList(), emptyList()).nextData
        assertEquals(weekly, result.day(date.plusWeeks(1)).single().lesson)
        assertEquals(600, result.day(date).single().start)
    }

    @Test
    fun englishAliasesRequireOneAttestingSubjectAndSameDiary() {
        val subjects = listOf(SubjectEntity(id = "eng", name = "Английский язык"),
            SubjectEntity(id = "alias", name = "Иностранный (английский) язык"),
            SubjectEntity(id = "extra", name = "Деловой английский язык"))
        val links = subjects.map { JournalLinkRow("mesh", "local", "subject", it.id) }
        fun final(subject: SubjectEntity) = PeriodFinalGradeEntity(accountId = account.id, externalId = subject.id,
            subjectId = subject.id, subjectName = subject.name, periodName = "2 триместр", periodKind = "TRIMESTER", gradeValue = 5)
        fun groups(finals: List<PeriodFinalGradeEntity>, source: String = "mesh") =
            journalSubjectGroups(subjects, emptyList(), finals, links, source)
        assertEquals(setOf("eng", "alias"), groups(listOf(final(subjects[1]))).first { it.primaryId == "alias" }.memberIds)
        assertEquals(3, groups(emptyList()).size)
        assertEquals(3, groups(subjects.take(2).map(::final)).size)
        assertEquals(3, groups(listOf(final(subjects[1])), "other").size)
    }
}
