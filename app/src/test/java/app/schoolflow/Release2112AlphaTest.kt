package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryDateRange
import app.schoolflow.diary.DiaryFetchResult
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.LessonTopicResult
import app.schoolflow.diary.MeshOAuthAuthenticator
import app.schoolflow.diary.MeshProvider
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.curriculumSubjectLink
import app.schoolflow.diary.meshSubjectContinuation
import app.schoolflow.diary.parseMeshLessonTopic
import app.schoolflow.domain.BackupFormat
import app.schoolflow.domain.average
import app.schoolflow.domain.day
import app.schoolflow.domain.isKnownDiarySubjectName
import app.schoolflow.domain.journalSubjectGroups
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList

class Release2112AlphaTest {
    private val date = LocalDate.of(2026, 12, 21)
    private val account = DiaryAccountEntity(id = "mesh", providerId = "mesh", externalStudentId = "600", displayName = "Ученик")

    @Test
    fun loadsPagedCurriculumWithoutManufacturingGrades() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls += request.url.encodedPath
            val body = when (request.url.encodedPath) {
                "/api/family/mobile/v1/profile" ->
                    """{"profile":{"id":"55"},"children":[{"id":"600","contingent_guid":"fixture"}]}"""
                "/api/family/mobile/v1/subjects/list" -> {
                    assertEquals("600", request.url.queryParameter("student_id"))
                    if (request.url.queryParameter("page") == "2") """
                        {"data":{"items":[{"subject_id":11,"subject_name":"НетУ"},{"subject_id":42,"subject_name":"Информатика"},
                        {"subject_id":77,"subject_name":"Чужой предмет","student_id":601}]}}
                    """ else """
                        {"payload":[{"subject_id":5,"subject_name":"Алгебра"},{"subject_id":6,"subject_name":"Астрономия"}],
                         "pagination":{"next":"?page=2","total":5}}
                    """
                }
                "/api/eventcalendar/v1/api/events" -> """{"response":[]}"""
                "/api/family/mobile/v1/marks" -> """
                    {"payload":[{"id":"101","subject_id":5,"value":"3","weight":2,"date":"$date"},
                                {"id":"102","subject_id":5,"value":"5","weight":1,"date":"$date"}]}
                """
                "/api/family/mobile/v1/subject_marks/short" -> """{"data":{"items":[{"subject_id":5,"subject_name":"Алгебра","count":2}]}}"""
                else -> """{"payload":[]}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(body.trimIndent().toResponseBody()).build()
        }.build()
        val provider = provider(client)
        val fetched = provider.fetchBundle(account, DiaryDateRange(date, date.plusDays(6), includeCurriculum = true))
        assertTrue(fetched is DiaryFetchResult.Success)
        val bundle = (fetched as DiaryFetchResult.Success).bundle
        assertEquals(setOf("Алгебра", "Астрономия", "Информатика"), bundle.subjects.map { it.name }.toSet())
        assertEquals(2, calls.count { it.endsWith("/subjects/list") })
        assertEquals(2, bundle.grades.size)
        val merged = merge(bundle)
        assertEquals(3, merged.links.count { it.entityType == curriculumSubjectLink })
        assertEquals(2, merged.nextData.grades.size)
        assertEquals(11.0 / 3.0, average(merged.nextData.grades, weighted = true)!!, 0.0001)
        assertNull(average(merged.nextData.grades.filter { it.subjectId == merged.nextData.subjects.single { s -> s.name == "Астрономия" }.id }, true))
        assertNull(meshSubjectContinuation("https://school.mos.ru/api/family/mobile/v1/subjects/list?student_id=600".toHttpUrl(),
            "?student_id=601&page=2"))
    }

    @Test
    fun lateCurriculumNameRepairsPlaceholderWithoutDroppingMarks() {
        val partial = parse("""{"marks":[{"id":"700","subject_id":11,"subject_name":"нету","value":"5","date":"$date"}]}""")
        val initial = merge(partial)
        assertFalse(isKnownDiarySubjectName(initial.nextData.subjects.single().name))
        val roster = parse("""{"subjects":{"payload":[{"subject_id":11,"subject_name":"Проектирование"}]}}""")
        val recovered = DiaryBundleMerger.merge(account, roster, initial.nextData, initial.links, emptyList(), emptyList(), emptyList())
        val subject = recovered.nextData.subjects.single()
        assertTrue(isKnownDiarySubjectName(subject.name))
        assertEquals("Проектирование", subject.name)
        assertEquals(initial.nextData.grades.single().id, recovered.nextData.grades.single().id)
        assertEquals(subject.id, recovered.nextData.grades.single().subjectId)
        assertEquals(1, journalSubjectGroups(recovered.nextData.subjects, recovered.nextData.grades, emptyList()).size)
    }

    @Test
    fun usesActualTeacherAndReplacementIdsWithoutCopyingAnotherGroup() {
        val feed = parse("""
            {"events":[
              {"id":"one","schedule_item_id":901,"group_id":15,"subject_id":5,"subject_name":"Алгебра",
               "start_at":"${date}T06:00:00Z","finish_at":"${date}T06:45:00Z","teacher_id":11},
              {"id":"other","group_id":20,"subject_id":5,"subject_name":"Алгебра","start_at":"${date.plusDays(1)}T09:00:00+03:00",
               "finish_at":"${date.plusDays(1)}T09:45:00+03:00","teacher_id":22},
              {"id":"replaced","group_id":15,"subject_id":5,"subject_name":"Алгебра",
               "start_at":"${date.plusDays(2)}T09:00:00+03:00","finish_at":"${date.plusDays(2)}T09:45:00+03:00",
               "teacher":{"user_id":11,"first_name":"Анна","last_name":"Иванова"},"replaced_teacher_id":33}
            ],"schedule":[
              {"lesson":{"id":901,"subject_id":5,"group_id":15,"teacher":{"user_id":11,"first_name":"Анна","last_name":"Иванова"}}},
              {"lesson":{"id":902,"subject_id":5,"group_id":15,"start_at":"${date.plusDays(1)}T09:00:00+03:00",
               "teacher":{"user_id":11,"first_name":"Анна","last_name":"Иванова"}}},
              {"lesson":{"id":903,"subject_id":9,"teacher":{"user_id":33,"first_name":"Виктор","last_name":"Петров"}}}
            ]}
        """)
        assertEquals("Иванова Анна", feed.lessons.single { it.externalId == "one" }.teacher)
        assertEquals("", feed.lessons.single { it.externalId == "other" }.teacher)
        assertEquals("Петров Виктор", feed.lessons.single { it.externalId == "replaced" }.teacher)
        assertTrue(feed.lessons.single { it.externalId == "replaced" }.replaced)
    }

    @Test
    fun enrichesAllRequiredDatesBeyondOneWeek() = runBlocking {
        val requested = CopyOnWriteArrayList<LocalDate>()
        val dates = (0L..9L).map(date::plusDays)
        val events = dates.joinToString(",", "[", "]") { day ->
            """{"id":"e-$day","schedule_item_id":${day.dayOfMonth},"subject_id":10,"subject_name":"Физика",
               "start_at":"${day}T08:30:00+03:00","finish_at":"${day}T09:15:00+03:00","teacher_id":87}"""
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/api/family/mobile/v1/profile" -> """{"profile":{"id":"55"},"children":[{"id":"600","contingent_guid":"fixture"}]}"""
                "/api/eventcalendar/v1/api/events" -> """{"response":$events}"""
                "/api/family/mobile/v1/schedule" -> {
                    val day = LocalDate.parse(request.url.queryParameter("date"))
                    requested += day
                    """{"activities":[{"lesson":{"id":${day.dayOfMonth},"date":"$day","subject_id":10,
                       "teacher":{"user_id":87,"first_name":"Вера","last_name":"Иванова"}}}]}"""
                }
                else -> """{"payload":[]}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()
        val result = provider(client).fetchBundle(account, DiaryDateRange(dates.first(), dates.last()))
        assertEquals(dates.toSet(), requested.toSet())
        assertEquals(10, (result as DiaryFetchResult.Success).bundle.lessons.count { it.teacher == "Иванова Вера" })
    }

    @Test
    fun blankRefreshPreservesExactTeacherAndReportedHomeworkStatus() {
        val firstFeed = parse("""
            {"events":[{"id":"event","subject_id":5,"subject_name":"Алгебра",
            "start_at":"${date}T09:00:00","finish_at":"${date}T09:45:00","teacher":{"user_id":17,"full_name":"Ирина Иванова"},
            "homework":[{"homework_id":"task","description":"Текст","is_done":true}]}]}
        """).copy(scheduleWindow = DiaryDateRange(date,date))
        val first = merge(firstFeed)
        val later = firstFeed.copy(lessons = firstFeed.lessons.map { it.copy(teacher = "") },
            homework = firstFeed.homework.map { it.copy(isDone = false, doneKnown = null) })
        val cached = DiaryBundleMerger.merge(account, later, first.nextData, first.links, emptyList(), emptyList(), emptyList())
        assertEquals("Ирина Иванова", cached.nextData.day(date).single().lesson.teacher)
        assertTrue(cached.nextData.homework.single().done)
        val changed = later.copy(lessons = later.lessons.map { it.copy(replaced = true, teacherRef = "replacement||99") },
            homework = later.homework.map { it.copy(doneKnown = true, isDone = false) })
        val updated = DiaryBundleMerger.merge(account, changed, cached.nextData, first.links, emptyList(), emptyList(), emptyList())
        assertEquals("", updated.nextData.day(date).single().lesson.teacher)
        assertFalse(updated.nextData.homework.single().done)
    }

    @Test
    fun lessonDetailsKeepStudyResourcesSeparateFromAssignments() {
        val payload = Json.parseToJsonElement("""
            {"details":{"lesson_topic":"Графики\nПрименение",
             "additional_materials":[{"type":"presentation","title":"Презентация урока","urls":[{"url":"https://school.mos.ru/p"}]},
                {"type":"file","title":"Документ.pdf","link":"/file/1"}]},
             "lesson_homeworks":[{"homework_id":"task-a","homework":"Текст ДЗ","is_done":false,
               "attachments":[{"id":99,"name":"Задание.pdf","url":"https://school.mos.ru/a"}]}]}
        """.trimIndent()) as JsonObject
        assertEquals(LessonTopicResult.Loaded("Графики\nПрименение"), parseMeshLessonTopic(payload))
        val seeded = merge(parse("""{"events":[{"id":"event","subject_id":5,"subject_name":"Алгебра",
            "start_at":"${date}T09:00:00","finish_at":"${date}T09:45:00"}]}""").copy(scheduleWindow = DiaryDateRange(date,date)))
        val bundle = OctoDiaryCompatibleParser.meshLessonDetailBundle(payload, DiaryStudentProfile("600","Ученик"),
            "event","5","Алгебра",date,540,585)
        val merged = DiaryBundleMerger.merge(account, bundle, seeded.nextData, seeded.links, emptyList(), emptyList(), emptyList())
        assertEquals(3, merged.studyMaterials.size)
        val lessonId = seeded.nextData.day(date).single().lesson.id
        assertEquals(setOf("Презентация урока", "Документ.pdf"), merged.studyMaterials.filter { it.lessonId == lessonId }.map { it.title }.toSet())
        val attachment = merged.studyMaterials.single { it.homeworkId != null }
        assertEquals("Задание.pdf", attachment.title)
        assertNull(attachment.lessonId)
        assertEquals(true, merged.nextData.homework.single().diaryDoneKnown)
        assertFalse(merged.nextData.homework.single().done)
    }

    @Test
    fun oldBackupPriorityIsIgnoredWithoutLosingTaskFields() {
        val restored = BackupFormat.tolerant.decodeFromString<HomeworkEntity>(
            """{"id":"task","subjectId":"math","text":"Работа","dueDay":100,"priority":"HIGH","done":true,"notes":"Файл"}"""
        )
        assertEquals("Работа", restored.text)
        assertEquals("Файл", restored.notes)
        assertTrue(restored.done)
        assertFalse("priority" in BackupFormat.tolerant.encodeToString(restored))
    }

    private fun merge(bundle: app.schoolflow.diary.DiarySyncBundle) =
        DiaryBundleMerger.merge(account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())

    private fun parse(json: String) = OctoDiaryCompatibleParser.parseImportedText(json, providerId = DiaryProviderId.MESH).getOrThrow()

    private fun provider(client: OkHttpClient): MeshProvider {
        val store = object : DiaryTokenStorage {
            override fun loadTokens(accountId: String) = DiaryOAuthTokens(DiaryProviderId.MESH, "fixture", profileId = "55")
            override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) = Unit
            override fun removeTokens(accountId: String) = Unit
            override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
            override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
            override fun clearAll() = Unit
        }
        return MeshProvider(MeshOAuthAuthenticator(client).apply { clientIdOverride = "fixture-client" }, store, client)
    }
}
