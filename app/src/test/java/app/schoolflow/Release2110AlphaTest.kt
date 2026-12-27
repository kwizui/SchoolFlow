package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.MeshHomeworkAttachmentCache
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.isMeshHomeworkResource
import app.schoolflow.diary.meshAttachmentUrl
import app.schoolflow.diary.meshHomeworkPlainText
import app.schoolflow.domain.LessonTiming
import app.schoolflow.domain.Phase
import app.schoolflow.domain.ScheduleStateCoordinator
import app.schoolflow.domain.TimedBreak
import app.schoolflow.domain.TimedLesson
import app.schoolflow.domain.day
import app.schoolflow.domain.journalSubjectIds
import app.schoolflow.domain.meshHomeworkForLesson
import app.schoolflow.domain.presentationData
import app.schoolflow.domain.removeSubject
import app.schoolflow.domain.scheduleTime
import app.schoolflow.domain.status
import app.schoolflow.domain.timingOn
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.LocalDate
import java.time.ZonedDateTime

class Release2110AlphaTest {
    private val date = LocalDate.of(2026, 12, 21)
    private val account = DiaryAccountEntity(id = "mesh", providerId = "mesh", externalStudentId = "600", displayName = "Ученик")

    @get:Rule val folder = TemporaryFolder()

    @Test
    fun scheduleStatusAtStartAndEndUsesDiaryZone() {
        val subject = SubjectEntity("math", "Алгебра")
        val lesson = LessonEntity("math-monday", subject.id, 1, 1, startMinute = 540, endMinute = 585)
        val data = SchoolData(subjects = listOf(subject), lessons = listOf(lesson), meshScheduleClock = true)
        val row = TimedLesson(lesson, 540, 585)
        val newYork = ZonedDateTime.parse("2026-12-21T01:00:00-05:00[America/New_York]")
        val now = data.scheduleTime(newYork)
        assertEquals(9, now.hour)
        assertEquals(LessonTiming.FINISHED, row.timingOn(date.minusDays(1), now))
        assertEquals(LessonTiming.UPCOMING, row.timingOn(date.plusDays(1), now))
        assertEquals(LessonTiming.UPCOMING, row.timingOn(date, now.minusNanos(1)))
        assertEquals(LessonTiming.CURRENT, row.timingOn(date, now))
        val end = now.plusMinutes(45)
        val active = ScheduleStateCoordinator.evaluate(data, end.minusSeconds(1), 0)
        assertEquals(Phase.LESSON, active.phase)
        assertEquals(end, active.status.nextRefresh)
        assertEquals(LessonTiming.CURRENT, row.timingOn(date, active.now))
        val after = ScheduleStateCoordinator.evaluate(data, end, 1000)
        assertEquals(Phase.AFTER, after.phase)
        assertEquals(LessonTiming.FINISHED, row.timingOn(date, after.now))
    }

    @Test
    fun extracurricularRowsStayStoredButDisappearFromSharedDataAndTimer() {
        val regular = SubjectEntity("math", "Математика")
        val optional = SubjectEntity("extra", "Командная работа")
        val ungraded = SubjectEntity("phys", "Профориентационные технологии")
        val first = LessonEntity("math", regular.id, 1, 1, startMinute = 540, endMinute = 585, breakStartMinute = 585, breakEndMinute = 595)
        val extra = LessonEntity("acting", optional.id, 1, 2, startMinute = 595, endMinute = 620, diaryActivityKind = "extra")
        val second = LessonEntity("physics", ungraded.id, 1, 3, startMinute = 630, endMinute = 675, diaryActivityKind = "regular")
        val hiddenTask = HomeworkEntity("hidden", optional.id, "Задание кружка", date.toEpochDay())
        val visibleTask = hiddenTask.copy(id = "visible", subjectId = regular.id)
        val mixedExtraTask = hiddenTask.copy(id = "mixed", subjectId = regular.id, diaryActivityKind = "extra")
        val hiddenMark = GradeEntity("hidden", optional.id, 2, 1.0, "test", date.toEpochDay(), lessonId = extra.id)
        val regularMark = hiddenMark.copy(id = "regular", subjectId = regular.id, lessonId = first.id, value = 5)
        val mixedGrade = regularMark.copy(id = "mixed-grade", lessonId = null, diaryActivityKind = "extra")
        val raw = SchoolData(subjects = listOf(regular, optional, ungraded), lessons = listOf(first, extra, second),
            grades = listOf(hiddenMark, regularMark, mixedGrade), homework = listOf(hiddenTask, visibleTask, mixedExtraTask),
            managedSubjectIds = setOf(regular.id, optional.id, ungraded.id))
        val view = raw.presentationData()
        assertEquals(3, raw.lessons.size)
        assertEquals(setOf(optional.id), view.hiddenDiarySubjectIds)
        assertEquals(listOf(regularMark), view.grades)
        assertEquals(listOf(visibleTask), view.homework)
        val slots = view.day(date)
        assertEquals(listOf(first.id, second.id), slots.map { it.lesson.id })
        assertEquals(listOf(1, 2), slots.map { it.lesson.position })
        assertEquals(TimedBreak(585, 630), slots.first().breakAfter)
        assertEquals(630, slots.last().start)
        assertTrue(ungraded.id in journalSubjectIds(view.subjects, view.grades, emptyList(), setOf(ungraded.id)))
        val now = ZonedDateTime.parse("2026-12-21T09:55:00+03:00[Europe/Moscow]")
        assertEquals(second.id, view.status(now).next?.lesson?.id)
        assertEquals(Phase.BREAK, view.status(now).phase)
    }

    @Test
    fun deletesLocalSubjectAndDependenciesWithoutResurrectingAtDiarySync() {
        val local = SubjectEntity("local-subject", "Мастерская")
        val server = SubjectEntity("math", "Математика")
        val localLesson = LessonEntity("local-lesson", local.id, 1, 1, startMinute = 540, endMinute = 585)
        val raw = SchoolData(subjects = listOf(local, server), lessons = listOf(localLesson),
            grades = listOf(GradeEntity("local-grade", local.id, 5, 1.0, "test", date.toEpochDay(), lessonId = localLesson.id)),
            homework = listOf(HomeworkEntity("local-homework", local.id, "Текст", date.toEpochDay())))
        val deleted = raw.removeSubject(local.id)
        assertEquals(listOf(server), deleted.subjects)
        assertTrue(deleted.lessons.isEmpty())
        assertTrue(deleted.grades.isEmpty())
        assertTrue(deleted.homework.isEmpty())
        val feed = parse("""{"events":[{"id":"11","subject_name":"Математика","subject_id":"math",
            "start_at":"${date}T10:00:00","finish_at":"${date}T10:45:00","lesson_education_type":"OO"}]}""")
        val synced = DiaryBundleMerger.merge(account, feed, deleted, emptyList(), emptyList(), emptyList(), emptyList()).nextData
        assertEquals(listOf(server.id), synced.subjects.map { it.id })
        assertEquals(server.id, synced.day(date).single().lesson.subjectId)
    }

    @Test
    fun nestedCalendarHomeworkCarriesItsOwnAttachmentsAndExactText() {
        val body = "<p>Прочитать &laquo;Главу&raquo;.<br>Повторить правило.</p><ol start='3'><li>Упр. 9</li><li>Упр. 10</li></ol>"
        val bundle = parse("""
            {"events":[
              {"id":"event","schedule_item_id":"11","subject_id":11,"subject_name":"Алгебра",
               "start_at":"${date}T06:00:00Z","finish_at":"${date}T06:45:00Z","lesson_education_type":"OO",
               "materials":[{"id":"image","title":"Материал учителя","url":"https://school.mos.ru/file/image.png"}],
               "homework":{"total_count":2,"entries":[
                 {"homework_entry_id":"one","date_assigned_on":"2026-12-18","description":"$body",
                  "attachments":[{"id":"image","file_id":"611","name":"Схема.png","link":"https://school.mos.ru/file/image.png"},
                    {"id":"712","name":"Условие.pdf","url":"https://school.mos.ru/file/task.pdf"}],"attachment_ids":["image","611","712"],
                  "materials":[{"type":"test","for_lesson":true,"title":"Материал к уроку"}]},
                 {"homework_entry_id":"two","attachments":[{"id":"pic","file_name":"Фото.png","link":"/file/photo.png"}]}
               ]}},
              {"id":"optional","subject_id":12,"subject_name":"Проект","start_at":"${date}T09:30:00+03:00",
               "finish_at":"${date}T10:05:00+03:00","lesson_education_type":"EC","marks":[{"id":"884","value":"5"}]}
            ],"homeworks":[{"homework_entry_student_id":"101","homework_entry_id":"one","lesson_id":11,
                 "date":"2026-12-18","date_prepared_for":"$date","materials":[{"type":"file","for_lesson":true,"title":"Лишний.pdf"}]},
               {"homework_entry_student_id":"99","subject_name":"Алгебра","subject_id":11,"date":"$date",
                "additional_materials":[{"type":"test","title":"Рекомендация"}]}]}
        """)
        assertEquals(listOf("regular", "extra"), bundle.lessons.map { it.activityKind })
        assertEquals("extra", bundle.grades.single().activityKind)
        val first = bundle.homework.single { it.externalId == "one" }
        assertEquals("Прочитать «Главу».\nПовторить правило.\n\n3. Упр. 9\n4. Упр. 10", first.body)
        assertEquals("2026-12-18", first.assignedAt)
        assertEquals(date.toString(), first.dueDateIso)
        assertEquals(540, first.lessonStartMinute)
        assertEquals(listOf("Схема.png", "Условие.pdf"), first.materials.map { it.title })
        assertTrue(bundle.homework.single { it.externalId == "two" }.body.isEmpty())
        assertEquals(2, bundle.homework.size)
        assertEquals("Материал учителя", bundle.materials.single { it.homeworkExternalId == null }.title)
        val saved = DiaryBundleMerger.merge(account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
        val day = saved.nextData.presentationData().day(date)
        assertEquals(540, day.single().start)
        assertEquals(2, saved.nextData.homework.meshHomeworkForLesson(day.single(), date).size)
        assertEquals(3, saved.studyMaterials.count { it.isMeshHomeworkResource() })
        assertEquals(2, saved.studyMaterials.mapNotNull { it.homeworkId }.distinct().size)
        assertTrue(saved.nextData.homework.single { it.title == "Задание" }.text.isEmpty())
    }

    @Test
    fun htmlPreservesPlainNumberingAndDoesNotIncludeHiddenMarkup() {
        assertEquals("1. Один\n\n2. Два", meshHomeworkPlainText("1. Один\r\n\r\n2. Два"))
        assertEquals("Дано: x < 2\nРешить", meshHomeworkPlainText("<div>Дано: x &lt; 2<script>ignore</script><br>Решить</div>"))
    }

    @Test
    fun signedDownloadStripsHeadersOnRedirectAndOpensOfflineOnlyWithinAccount() = runBlocking {
        var requests = 0
        val tokens = DiaryOAuthTokens(DiaryProviderId.MESH, accessToken = "fixture-secret", profileId = "123")
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            requests++
            val reply = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
            when (request.url.host) {
                "school.mos.ru" -> {
                    assertEquals("Bearer fixture-secret", request.header("Authorization"))
                    assertEquals("123", request.header("Profile-Id"))
                    reply.code(302).header("Location", "https://cdn.mos.ru/files/test.pdf?signature=fixture")
                        .body("".toResponseBody()).build()
                }
                "cdn.mos.ru" -> {
                    assertNull(request.header("Authorization"))
                    assertNull(request.header("Auth-Token"))
                    assertNull(request.header("Profile-Id"))
                    reply.code(200).body("document".toResponseBody("application/pdf".toMediaType())).build()
                }
                else -> throw AssertionError(request.url.host)
            }
        }.build()
        val material = StudyMaterialEntity(accountId = account.id, ownerKey = "owner-a", externalId = "attachment:one:1",
            homeworkId = "one", title = "Чертёж.pdf", materialType = "ATTACHMENT", url = "https://school.mos.ru/task/1")
        val cache = MeshHomeworkAttachmentCache(folder.newFolder())
        val result = cache.load(material, client) { tokens }
        assertEquals("document", result.file.readText())
        assertEquals("application/pdf", result.mimeType)
        val offline = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        assertEquals(result, cache.load(material.copy(url = material.url + "?signature=new"), offline) { null })
        try {
            cache.load(material.copy(ownerKey = "owner-b"), offline) { null }
            fail("Cross-account cache hit")
        } catch (_: IOException) {
            assertEquals(2, requests)
        }
        assertNull(meshAttachmentUrl("https://school.mos.ru.example.org/file"))
        assertNull(meshAttachmentUrl("https://school.mos.ru@external.example/file"))
        assertNull(meshAttachmentUrl("http://school.mos.ru/file"))
        assertNull(meshAttachmentUrl("https://127.0.0.1/file"))
    }

    private fun parse(json: String) = OctoDiaryCompatibleParser.parseImportedText(json, providerId = DiaryProviderId.MESH).getOrThrow()
}
