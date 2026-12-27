package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryDateRange
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderError
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.LessonTopicResult
import app.schoolflow.diary.MeshOAuthAuthenticator
import app.schoolflow.diary.MeshProvider
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.decideConnectionNotice
import app.schoolflow.diary.lessonTopicSourceLink
import app.schoolflow.diary.meshLessonScheduleItemId
import app.schoolflow.diary.parseMeshLessonTopic
import app.schoolflow.domain.LessonHomeworkRelation
import app.schoolflow.domain.LessonTiming
import app.schoolflow.domain.TimedLesson
import app.schoolflow.domain.day
import app.schoolflow.domain.diaryActivityKind
import app.schoolflow.domain.journalSubjectIds
import app.schoolflow.domain.meshHomeworkForLessonPage
import app.schoolflow.domain.meshLessonRelation
import app.schoolflow.domain.presentationData
import app.schoolflow.domain.status
import app.schoolflow.domain.timingOn
import app.schoolflow.ui.dateStripAnchor
import app.schoolflow.ui.dateStripCount
import app.schoolflow.ui.dateStripIndex
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZonedDateTime

class Release2111AlphaTest {
    private val date = LocalDate.of(2026, 12, 21)
    private val account = DiaryAccountEntity(id = "mesh", providerId = "mesh", externalStudentId = "600", displayName = "Ученик")

    @Test
    fun newActivityTypesAreRecognized() {
        for (code in listOf("EXTRACURRICULAR_ACTIVITIES", "OUT_OF_COURSE", "Внеурочные занятия", "Дополнительные занятия")) {
            assertEquals("extra", diaryActivityKind("null", code))
        }
        assertEquals("regular", diaryActivityKind("null", "OO"))
        assertNull(diaryActivityKind("", "null"))
    }

    @Test
    fun mandatoryCourseWithoutAttestationLeavesSharedScheduleJournalAndHomework() {
        val mandatory = SubjectEntity("course", "7-Л Разговоры о важном")
        val regular = SubjectEntity("school", "Профориентационные технологии")
        val course = LessonEntity("course-slot", mandatory.id, 1, 1, startMinute = 540, endMinute = 585, diaryActivityKind = "regular")
        val normal = LessonEntity("school-slot", regular.id, 1, 2, startMinute = 600, endMinute = 645, diaryActivityKind = "regular")
        val task = HomeworkEntity("course-task", mandatory.id, "Тема встречи", date.toEpochDay(), diaryActivityKind = "regular")
        val raw = SchoolData(subjects = listOf(mandatory, regular), lessons = listOf(course, normal),
            homework = listOf(task), managedSubjectIds = setOf(mandatory.id, regular.id))
        val view = raw.presentationData()
        assertEquals(setOf(mandatory.id), view.hiddenDiarySubjectIds)
        assertEquals(listOf(normal.id), view.day(date).map { it.lesson.id })
        assertTrue(view.homework.isEmpty())
        val allowed = view.subjects.filterNot { it.id in view.hiddenDiarySubjectIds }
        assertEquals(setOf(regular.id), journalSubjectIds(allowed, view.grades, emptyList(), setOf(regular.id)))
        val now = ZonedDateTime.parse("2026-12-21T08:45:00+03:00[Europe/Moscow]")
        assertEquals(normal.id, view.status(now).next?.lesson?.id)
        val mark = GradeEntity("official", mandatory.id, 5, 1.0, "answer", date.toEpochDay())
        for (grade in listOf(mark, mark.copy(value = 0, textValue = "Зачёт"))) {
            assertEquals(2, raw.copy(grades = listOf(grade)).presentationData().day(date).size)
        }
        val assessed = raw.copy(grades = listOf(mark)).presentationData()
        assertEquals(listOf(task), assessed.homework)
        assertEquals(setOf(mandatory.id, regular.id), journalSubjectIds(assessed.subjects, assessed.grades, emptyList(), setOf(regular.id)))
        assertEquals(2, raw.presentationData(widgetAttestations = setOf(mandatory.id)).day(date).size)
    }

    @Test
    fun dateStripIsContinuousAcrossDecemberAndLeapFebruary() {
        val today = LocalDate.of(2028, 2, 29)
        val anchor = dateStripAnchor(today)
        assertEquals(LocalDate.of(2026, 2, 28), anchor)
        assertEquals(today.plusYears(1), anchor.plusDays(dateStripCount(today).toLong() - 1))
        val december = LocalDate.of(2027, 12, 31)
        assertEquals(1, dateStripIndex(today, december.plusDays(1)) - dateStripIndex(today, december))
        assertEquals(1, dateStripIndex(today, today) - dateStripIndex(today, today.minusDays(1)))
        assertEquals(0, dateStripIndex(today, anchor.minusWeeks(1)))
    }

    @Test
    fun onlyAStartedLessonWithinItsEndBoundaryIsCurrent() {
        val lesson = TimedLesson(LessonEntity("lesson", "math", 1, 1), 540, 585)
        val start = ZonedDateTime.parse("2026-12-21T09:00:00+03:00[Europe/Moscow]")
        assertEquals(LessonTiming.UPCOMING, lesson.timingOn(date, start.minusSeconds(1)))
        assertEquals(LessonTiming.CURRENT, lesson.timingOn(date, start))
        assertEquals(LessonTiming.FINISHED, lesson.timingOn(date, start.plusMinutes(45)))
        assertEquals(LessonTiming.UPCOMING, lesson.timingOn(date.plusDays(1), start))
    }

    @Test
    fun lessonPageShowsUnambiguouslyAssignedAndDueTasksSeparately() {
        val row = TimedLesson(LessonEntity("lesson", "math", 1, 1), 540, 585)
        val dedicated = HomeworkEntity("due", "math", "Algebra", date.toEpochDay(), diaryAssignedAt = date.minusDays(3).toString())
        val assigned = HomeworkEntity("assigned", "math", "Geometry", date.plusDays(2).toEpochDay(),
            diaryAssignedAt = "${date}T09:16:00")
        assertEquals(LessonHomeworkRelation.DUE_HERE, dedicated.meshLessonRelation(date))
        assertEquals(LessonHomeworkRelation.ASSIGNED_HERE, assigned.meshLessonRelation(date))
        assertNull(assigned.meshLessonRelation(date.plusDays(1)))
        assertEquals(listOf(dedicated, assigned), listOf(dedicated, assigned).meshHomeworkForLessonPage(row, date, listOf(row)))
        val otherRow = row.copy(lesson = row.lesson.copy(id = "same-subject"), start = 600, end = 645)
        assertTrue(listOf(assigned).meshHomeworkForLessonPage(row, date, listOf(row, otherRow)).isEmpty())
    }

    @Test
    fun topicAcceptsBothPublishedShapesAndDistinguishesAbsenceFromAnError() {
        fun parse(source: String) = parseMeshLessonTopic(Json.parseToJsonElement(source))
        assertEquals(LessonTopicResult.Loaded("Линии\nУглы"), parse("""{"lesson_topic":" Линии\nУглы "}"""))
        assertEquals(LessonTopicResult.Loaded("Геометрия"), parse("""{"lesson":{"lesson_topic":"Геометрия"},"lesson_topic":"Иное"}"""))
        assertEquals(LessonTopicResult.Loaded("Запасная тема"), parse("""{"lesson":{"lesson_topic":""},"lesson_topic":"Запасная тема"}"""))
        assertEquals(LessonTopicResult.NotPublished, parse("""{"lesson":{"lesson_topic":" "}}"""))
        assertEquals(LessonTopicResult.NotPublished, parse("""{"lesson_topic":null}"""))
        assertTrue(parse("""{"error":"unavailable"}""") is LessonTopicResult.Failed)
        assertTrue(parse("""{"lesson_topic":42}""") is LessonTopicResult.Failed)
        assertTrue(parse("[]") is LessonTopicResult.Failed)
    }

    @Test
    fun topicRequestUsesTheLinkedScheduleItemAndHandlesStatusAndIoWithoutRetry() = runBlocking {
        var requests = 0
        var status = 200
        var offline = false
        var fixture = """{"lesson":{"lesson_topic":"Тема из МЭШ"}}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests++
            assertEquals("/api/family/mobile/v1/student/600/lesson_schedule_item/991", request.url.encodedPath)
            assertEquals("Bearer test-token", request.header("Authorization"))
            assertEquals("test-token", request.header("Auth-Token"))
            assertEquals("familymp", request.header("X-Mes-Subsystem"))
            assertEquals("50", request.header("Profile-Id"))
            if (offline) throw IOException("offline")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                .body(fixture.toResponseBody()).build()
        }.build()
        val tokenStore = object : DiaryTokenStorage {
            override fun loadTokens(accountId: String): DiaryOAuthTokens? =
                DiaryOAuthTokens(DiaryProviderId.MESH, "test-token", profileId = "50").takeIf { accountId == account.id }
            override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) = Unit
            override fun removeTokens(accountId: String) = Unit
            override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
            override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
            override fun clearAll() = Unit
        }
        val provider = MeshProvider(MeshOAuthAuthenticator(client), tokenStore, client)
        val id = meshLessonScheduleItemId("ovr:$date:991")
        assertEquals(LessonTopicResult.Loaded("Тема из МЭШ"), provider.fetchLessonTopic(account, id))
        fixture = "{}"
        assertEquals(LessonTopicResult.NotPublished, provider.fetchLessonTopic(account, id))
        status = 401
        assertEquals(LessonTopicResult.Failed("Войдите в МЭШ повторно"), provider.fetchLessonTopic(account, id))
        status = 503
        assertTrue(provider.fetchLessonTopic(account, id) is LessonTopicResult.Failed)
        offline = true
        assertTrue(provider.fetchLessonTopic(account, id) is LessonTopicResult.Failed)
        assertTrue(provider.fetchLessonTopic(account.copy(id = "other"), id) is LessonTopicResult.Failed)
        assertEquals(5, requests)
    }

    @Test
    fun calendarLinkKeepsActualScheduleItemAndDatedTopicSurvivesSync() {
        val source = """{"events":[{"id":"calendar-event","source_id":991,"subject_id":11,"subject_name":"Алгебра",
            "start_at":"${date}T09:00:00+03:00","finish_at":"${date}T09:45:00+03:00"}]}"""
        val bundle = OctoDiaryCompatibleParser.parseImportedText(source, providerId = DiaryProviderId.MESH).getOrThrow()
        val first = DiaryBundleMerger.merge(account, bundle.copy(scheduleWindow = DiaryDateRange(date, date)),
            SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
        val row = first.nextData.day(date).single()
        val exactLink = first.links.single { it.entityType == lessonTopicSourceLink && it.localEntityId == row.lesson.id }
        assertEquals("991", meshLessonScheduleItemId(exactLink.externalId))
        val cached = first.nextData.copy(lessons = first.nextData.lessons.map {
            if (it.id == row.lesson.id) it.copy(notes = "Загруженная тема") else it
        })
        val refreshed = DiaryBundleMerger.merge(account, bundle, cached, first.links, emptyList(), emptyList(), emptyList())
        assertEquals("Загруженная тема", refreshed.nextData.day(date).single().lesson.notes)
        assertTrue(refreshed.nextData.lessons.filter { it.overrideId == null }.all { it.notes.isEmpty() })
    }

    @Test
    fun dismissAndCooldownApplyOnlyToOnlineNetworkFailures() {
        val now = 1_800_000L
        val network = DiaryProviderError.NetworkUnavailable("network")
        val service = DiaryProviderError.ServiceUnavailable("service")
        assertTrue(decideConnectionNotice(network, true, true, 0, now)!!.vpnRelated)
        assertFalse(decideConnectionNotice(service, false, true, 0, now)!!.vpnRelated)
        assertNull(decideConnectionNotice(network, true, false, 0, now))
        assertNull(decideConnectionNotice(network, false, true, now - 899_999L, now))
        assertNotNull(decideConnectionNotice(network, false, true, now - 900_000L, now))
        assertNull(decideConnectionNotice(network, false, true, 0, now, dismissedMs = now - 10L))
        for (error in listOf(null, DiaryProviderError.Unauthorized("login"), DiaryProviderError.RateLimited("limit"),
            DiaryProviderError.InvalidFormat("response"), DiaryProviderError.AuthNotRegistered(DiaryProviderId.MESH, "auth", ""))) {
            assertNull(decideConnectionNotice(error, true, true, 0, now))
        }
    }
}
