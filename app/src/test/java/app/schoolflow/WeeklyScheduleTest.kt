package app.schoolflow

import app.schoolflow.data.*
import app.schoolflow.domain.*
import app.schoolflow.ui.TimeDraft
import app.schoolflow.ui.validTimes
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class WeeklyScheduleTest {
    private val date = LocalDate.of(2026, 12, 7)
    private val zone = ZoneId.of("Europe/Moscow")
    private val math = SubjectEntity("math", "Математика")
    private val physics = SubjectEntity("physics", "Физика")
    private val year = AcademicYearEntity("year", date.toEpochDay(), date.plusMonths(5).toEpochDay())
    private val first = LessonEntity("first", math.id, 1, 1, startMinute = 480, endMinute = 525,
        breakStartMinute = 530, breakEndMinute = 535)
    private val second = LessonEntity("second", math.id, 1, 2, startMinute = 540, endMinute = 585)
    private val week = SchoolData(subjects = listOf(math, physics), lessons = listOf(first, second), years = listOf(year))
    private fun at(hour: Int, minute: Int) = date.atTime(hour, minute).atZone(zone)

    @Test fun explicitBreakHasItsOwnBoundaries() {
        week.validate()
        assertEquals(Phase.WAITING, week.status(at(8, 45)).phase)
        assertEquals(at(8, 50), week.status(at(8, 45)).boundary)
        assertEquals(Phase.BREAK, week.status(at(8, 50)).phase)
        assertEquals(at(8, 55), week.status(at(8, 50)).boundary)
        assertEquals(Phase.WAITING, week.status(at(8, 55)).phase)
        assertEquals(Phase.LESSON, week.status(at(9, 0)).phase)
    }

    @Test fun eachDayKeepsItsOwnLessonsAndRepeatsEveryWeek() {
        val thursday = second.copy(id = "thursday", weekday = 4, position = 1)
        val data = week.replaceDay(4, null, listOf(thursday)).validate()
        assertEquals(2, data.day(date).size)
        assertEquals(1, data.day(date.plusDays(3)).size)
        assertTrue(data.day(date.plusDays(1)).isEmpty())
        assertEquals(1, data.day(date.plusDays(3).plusWeeks(1)).size)
        assertEquals(data.day(date.plusDays(3)), data.day(date.plusDays(3).plusWeeks(5)))
    }

    @Test fun rejectsIncompleteOverlappingOrOutOfRangeBreaks() {
        for (invalid in listOf(first.copy(breakStartMinute = null), first.copy(breakStartMinute = 524),
            first.copy(breakEndMinute = 541), first.copy(breakEndMinute = 530))) {
            assertEquals(Issue.TIMES, assertThrows(InvalidData::class.java) {
                week.copy(lessons = listOf(invalid, second)).validate()
            }.issue)
        }
        assertFalse(validTimes(listOf(TimeDraft("08:00", "08:45", "08:40", "08:50"), TimeDraft("09:00", "09:45"))) { it })
    }

    @Test fun eachLessonKeepsItsIndividualBreak() {
        val rows = listOf(first.copy(breakStartMinute = 529, breakEndMinute = 534), second)
        val data = week.copy(lessons = rows).validate()
        assertEquals(TimedBreak(529, 534), data.day(date).first().breakAfter)
        assertNull(data.day(date).last().breakAfter)
    }

    @Test fun replacingTheDayPreservesGradesAndTheirCalendarDates() {
        val grades = listOf(5, 3).map { value ->
            GradeEntity(subjectId = math.id, value = value, weight = 1.0, typeId = "answer", epochDay = date.toEpochDay(), lessonId = first.id)
        }
        val rearranged = week.copy(grades = grades).replaceDay(1, null, listOf(first.copy(subjectId = physics.id)))
            .validate()
        assertEquals(grades.map { it.copy(lessonId = null) }, rearranged.grades)
        assertEquals(4.0, rearranged.average(rearranged.grades.during(rearranged.ranges(RangeKind.WEEK, date).current))!!, .0001)
        assertNull(average(rearranged.grades.filter { it.subjectId == physics.id }, false))
    }

    @Test fun replacementOnOneDateShowsGradesForTheOnlyMatchingSubject() {
        val once = ScheduleOverrideEntity("once", date.toEpochDay())
        val grade = GradeEntity(subjectId = math.id, value = 5, weight = 1.0, typeId = "answer",
            epochDay = date.toEpochDay(), lessonId = first.id)
        val state = week.copy(grades = listOf(grade), overrides = listOf(once),
            lessons = week.lessons + first.copy(id = "copy", overrideId = once.id, breakStartMinute = null, breakEndMinute = null))
        val displayed = state.day(date)
        assertEquals(listOf(grade), state.gradesForLesson(displayed.single(), date, displayed))
        assertTrue(state.gradesForLesson(displayed.single(), date.plusWeeks(2), displayed).isEmpty())
    }

    @Test fun removingSubjectClearsBreakThatBecameTerminal() {
        val data = week.copy(lessons = listOf(first, second.copy(subjectId = physics.id)))
        val remaining = data.removeSubject(physics.id).validate()
        assertNull(remaining.lessons.single().breakStartMinute)
        assertEquals(first.id, remaining.day(date).single().lesson.id)
    }

    @Test fun legacyBackupKeepsBothVariantsAndTheirGradeLinks() {
        val legacy = """
            {
              "version": 3,
              "data": {
                "subjects": [{"id":"math","name":"Математика"},{"id":"physics","name":"Физика"}],
                "lessons": [
                  {"id":"w1","subjectId":"math","weekday":1,"week":1,"position":1,"startMinute":480,"endMinute":525},
                  {"id":"w2","subjectId":"math","weekday":1,"week":2,"position":1},
                  {"id":"w3","subjectId":"physics","weekday":1,"week":2,"position":2}
                ],
                "bells": [{"id":"bell","name":"Основной"}],
                "slots": [
                  {"bellId":"bell","position":1,"startMinute":480,"endMinute":525},
                  {"bellId":"bell","position":2,"startMinute":540,"endMinute":585}
                ],
                "bellDays": [{"weekday":1,"week":0,"bellId":"bell"}],
                "grades": [
                  {"id":"g1","subjectId":"math","value":5,"weight":1.0,"typeId":"answer","epochDay":${date.toEpochDay()},"lessonId":"w2","createdAt":1,"updatedAt":1},
                  {"id":"g2","subjectId":"physics","value":4,"weight":1.0,"typeId":"answer","epochDay":${date.toEpochDay()},"lessonId":"w3","createdAt":1,"updatedAt":1}
                ],
                "config": {}
              }
            }
        """.trimIndent()
        val data = BackupFormat.decode(legacy).validate()
        assertEquals("w1", data.day(date).single().lesson.id)
        assertEquals(data.day(date), data.day(date.plusWeeks(1)))
        assertEquals(480, data.day(date).single().start)
        assertEquals("w1", data.grades.first { it.id == "g1" }.lessonId)
        assertNull(data.grades.first { it.id == "g2" }.lessonId)
        val archived = data.config.scheduleArchive.single()
        assertEquals("w3", archived.lesson.id)
        assertEquals(540, archived.lesson.startMinute)
        assertEquals(listOf("g2"), archived.gradeIds)
        assertEquals(data, BackupFormat.decode(BackupFormat.encode(data)))
        assertEquals(SubjectCatalog.styleFor("Математика").color, data.subject("math")!!.color)
        assertEquals("subject_math", data.subject("math")!!.icon)
        assertEquals("subject_physics", data.subject("physics")!!.icon)
    }

    @Test fun backupV1UsesTheFullGapWhenBreakFieldsWereAbsent() {
        val v1 = BackupFormat.encode(week).replace("\"version\": 5", "\"version\": 1")
            .replace(Regex(",\\s*\"breakStartMinute\": (?:null|\\d+),\\s*\"breakEndMinute\": (?:null|\\d+)"), "")
            .replace(Regex(",\\s*\"sessionKind\": \"LESSONS\""), "")
        val data = BackupFormat.decode(v1)
        assertEquals(TimedBreak(525, 540), data.day(date).first().breakAfter)
    }
}
