package app.schoolflow

import app.schoolflow.data.*
import app.schoolflow.domain.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleTest {
    private val zone = ZoneId.of("Europe/Moscow")
    private val date = LocalDate.of(2026, 12, 7)
    private val subject = SubjectEntity("math", "Математика")
    private val first = LessonEntity("first", subject.id, 1, 1, startMinute = 510, endMinute = 555)
    private val second = LessonEntity("second", subject.id, 1, 2, startMinute = 565, endMinute = 610)
    private val year = AcademicYearEntity("year", date.toEpochDay(), date.plusMonths(5).toEpochDay())
    private val data = SchoolData(subjects = listOf(subject), lessons = listOf(first, second), years = listOf(year))
    private fun at(hour: Int, minute: Int, second: Int = 0): ZonedDateTime = date.atTime(hour, minute, second).atZone(zone)

    @Test fun exactLessonAndBreakTransitions() {
        assertEquals(Phase.BEFORE, data.status(at(8, 29, 59)).phase)
        val start = data.status(at(8, 30))
        assertEquals(Phase.LESSON, start.phase)
        assertEquals(first.id, start.current?.lesson?.id)
        assertEquals(second.id, start.next?.lesson?.id)
        assertEquals(2, start.remainingLessons)
        assertEquals(first.id, data.status(at(9, 14, 59)).current?.lesson?.id)
        val pause = data.status(at(9, 15))
        assertEquals(Phase.BREAK, pause.phase)
        assertNull(pause.current)
        assertEquals(second.id, pause.next?.lesson?.id)
        assertEquals(600L, secondsLeft(at(9, 15), pause.boundary))
        assertEquals(second.id, data.status(at(9, 25)).current?.lesson?.id)
        assertEquals(Phase.AFTER, data.status(at(10, 10)).phase)
        assertNull(data.status(at(10, 10)).next)
    }

    @Test fun dayEndAndClockChange() {
        val now = at(8, 45)
        val state = data.status(now)
        assertEquals(85 * 60L, secondsLeft(now, state.lastEnd))
        assertEquals(1f / 3, elapsedFraction(now, checkNotNull(state.current)), .0001f)
        assertEquals(Phase.BEFORE, data.status(now.minusHours(1)).phase)
        val west = now.withZoneSameInstant(ZoneId.of("Europe/London"))
        assertEquals(Phase.BEFORE, data.status(west).phase)
        assertEquals(Phase.LESSON, data.status(west.withZoneSameInstant(zone)).phase)
        assertEquals(0L, secondsLeft(at(11, 0), state.lastEnd))
    }

    @Test fun elapsedTimeAcrossDaylightSavingGap() {
        val dstDate = LocalDate.of(2026, 3, 29)
        val dstZone = ZoneId.of("Europe/Berlin")
        val dst = TimedLesson(first, 90, 210)
        val start = ZonedDateTime.of(dstDate, LocalTime.of(1, 30), dstZone)
        assertEquals(3600L, secondsLeft(start, dst.endAt(start)))
        assertEquals(.5f, elapsedFraction(start.plusMinutes(30), dst), .0001f)
    }

    @Test fun weeklyScheduleRepeatsEveryWeekAndSupportsOverrides() {
        assertEquals(data.day(date), data.day(date.plusWeeks(1)))
        assertEquals(2, data.day(date.plusWeeks(3)).size)
        val holiday = HolidayEntity("vacation", "Каникулы", date.toEpochDay(), date.plusDays(7).toEpochDay(), HolidayKind.VACATION)
        val closed = data.copy(holidays = listOf(holiday))
        assertEquals(Phase.FREE, closed.status(at(8, 45)).phase)
        assertEquals(date.plusWeeks(2), closed.nextSchoolDay(date.minusDays(1)))
        val override = ScheduleOverrideEntity("extra", date.plusDays(5).toEpochDay())
        val exception = first.copy(id = "extra-lesson", overrideId = override.id, weekday = 6, startMinute = 600, endMinute = 660)
        val adjusted = closed.copy(overrides = listOf(override), lessons = data.lessons + exception)
        assertEquals(exception.id, adjusted.day(date.plusDays(5)).single().lesson.id)
        assertEquals(date.plusDays(5), adjusted.nextSchoolDay(date))
        assertTrue(data.copy(overrides = listOf(ScheduleOverrideEntity("closed", date.toEpochDay(), true))).day(date).isEmpty())
    }

    @Test fun overrideUsesOnlyItsOwnLessons() {
        val override = ScheduleOverrideEntity("special", date.toEpochDay())
        val special = first.copy(id = "special-lesson", overrideId = override.id, startMinute = 600, endMinute = 640)
        val changed = data.copy(overrides = listOf(override), lessons = data.lessons + special)
        assertEquals(listOf(special.id), changed.day(date).map { it.lesson.id })
    }

    @Test fun emptyDatabase() {
        val empty = SchoolData()
        assertEquals(Phase.FREE, empty.status(at(12, 0)).phase)
        assertEquals(0, empty.status(at(12, 0)).remainingLessons)
        assertNull(empty.nextSchoolDay(date))
    }
}
