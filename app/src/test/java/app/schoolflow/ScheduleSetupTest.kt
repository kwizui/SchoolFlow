package app.schoolflow

import app.schoolflow.data.*
import app.schoolflow.domain.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class ScheduleSetupTest {
    private val date = LocalDate.of(2026, 12, 6)
    private val sunday = SetupDay(
        countText = "3", start = "09:00", differentLengths = true,
        lengths = mapOf(0 to "45", 1 to "35", 2 to "50"),
        differentBreaks = true, breaks = mapOf(0 to "12", 1 to "0", 2 to "99"),
        subjects = mapOf(0 to "Алгебра", 1 to "История", 2 to "Алгебра")
    )

    @Test fun unequalLengthsAndBreaksProduceExactTimesAndNoTerminalBreak() {
        assertEquals(listOf(SetupMeeting(540, 585, 12), SetupMeeting(597, 632, 0), SetupMeeting(632, 682, 0)),
            sunday.timetable())
        val changed = sunday.copy(breaks = sunday.breaks + (0 to "5"))
        assertEquals(590, changed.timetable()!![1].start)
        assertEquals(625, changed.timetable()!![2].start)
        assertEquals(listOf(SetupMeeting(540, 585, 0)), sunday.copy(countText = "1").timetable())
    }

    @Test fun namesAndTimingRemainWhenCountChangesAndCopyIncludesAllFields() {
        assertEquals("Алгебра", sunday.copy(countText = "1").copy(countText = "3").subject(2))
        val original = ScheduleDraft(step = SetupStep.BREAKS, kind = SessionKind.PAIRS, selectedDays = setOf(1, 7),
            days = mapOf(7 to sunday), activeWeekday = 7)
        val copied = original.copyDay(7, setOf(1, 6))
        assertEquals(sunday, copied.day(1))
        assertFalse(6 in copied.days)
        assertEquals(copied, Json.decodeFromString<ScheduleDraft>(Json.encodeToString(copied)))
    }

    @Test fun validatesStepsIndependentlyAndRejectsCrossingMidnight() {
        val invalidDay = sunday.copy(start = "23:00")
        assertNull(invalidDay.timetable())
        assertNull(sunday.copy(start = "24:00").timetable())
        assertNull(sunday.copy(breaks = mapOf(0 to "-4")).timetable())
        val draft = ScheduleDraft(selectedDays = setOf(7), days = mapOf(7 to invalidDay))
        assertTrue(draft.validThrough(SetupStep.COUNTS))
        assertFalse(draft.validThrough(SetupStep.TIMES))
        assertFalse(draft.validThrough(SetupStep.REVIEW))
        val withNoName = draft.copy(days = mapOf(7 to sunday.copy(subjects = emptyMap())))
        assertTrue(withNoName.validThrough(SetupStep.BREAKS))
        assertFalse(withNoName.validThrough(SetupStep.SUBJECTS))
    }

    @Test fun savingCreatesDistinctDaysAndOneRepeatingWeekAndReusesSubjects() {
        val algebra = SubjectEntity("algebra", "Алгебра")
        val one = SetupDay(countText = "1", subjects = mapOf(0 to " алгебра "))
        val draft = ScheduleDraft(kind = SessionKind.PAIRS, selectedDays = setOf(2, 7), days = mapOf(2 to one, 7 to sunday))
        val result = draft.applyTo(SchoolData(subjects = listOf(algebra))).validate()
        assertEquals(1, result.template(2).size)
        assertEquals(3, result.template(7).size)
        assertEquals(listOf(algebra.id, result.subjects.last().id, algebra.id), result.template(7).map { it.subjectId })
        assertEquals(2, result.subjects.size)
        assertEquals(setOf(2, 7), result.config.studyDays)
        assertEquals(SessionKind.PAIRS, result.config.sessionKind)
        assertEquals(3, result.day(date).size)
        assertEquals(listOf(12, null, null), result.day(date).map { it.breakAfter?.duration })
        assertEquals(result, draft.applyTo(result).validate())
        assertEquals(result.day(date), result.day(date.plusWeeks(1)))
    }

    @Test fun replacingASchedulePreservesGradesAssignmentsAndExceptionDays() {
        val algebra = SubjectEntity("a", "Алгебра")
        val oldSubject = SubjectEntity("b", "Физика")
        val keep = LessonEntity("keep", algebra.id, 7, 1, startMinute = 480, endMinute = 520, room = "105")
        val remove = LessonEntity("remove", oldSubject.id, 7, 2, startMinute = 530, endMinute = 570)
        val otherDay = keep.copy(id = "other", weekday = 1)
        val exception = ScheduleOverrideEntity("special", date.toEpochDay())
        val special = keep.copy(id = "special-lesson", overrideId = exception.id)
        val grades = listOf(
            GradeEntity("a5", algebra.id, 5, 1.0, "test", date.toEpochDay(), "", keep.id, 1, 1),
            GradeEntity("b4", oldSubject.id, 4, 1.0, "test", date.toEpochDay(), "", remove.id, 1, 1)
        )
        val tasks = listOf(HomeworkEntity("task", oldSubject.id, "Страница 7", date.toEpochDay()))
        val data = SchoolData(subjects = listOf(algebra, oldSubject), lessons = listOf(keep, remove, otherDay, special),
            overrides = listOf(exception), grades = grades, homework = tasks).validate()
        val draft = ScheduleDraft(selectedDays = setOf(7), days = mapOf(7 to sunday.copy(subjects =
            mapOf(0 to "История", 1 to "Химия", 2 to "Алгебра"))))
        val result = draft.applyTo(data).validate()
        assertEquals(listOf(grades[0], grades[1].copy(lessonId = null)), result.grades)
        assertEquals(data.average(grades), result.average(result.grades))
        assertEquals(tasks, result.homework)
        assertEquals(listOf(special), result.day(date).map { it.lesson })
        assertTrue(otherDay in result.lessons)
        assertEquals("105", result.lessons.single { it.id == keep.id }.room)
    }
}
