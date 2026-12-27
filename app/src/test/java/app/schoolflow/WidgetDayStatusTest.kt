package app.schoolflow

import app.schoolflow.data.AppConfig
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.ScheduleOverrideEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.Phase
import app.schoolflow.domain.elapsedFraction
import app.schoolflow.domain.secondsLeft
import app.schoolflow.domain.status
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class WidgetDayStatusTest {
    private val date = LocalDate.of(2026, 12, 7)
    private val zone = ZoneId.of("Europe/Moscow")
    private val first = lesson(1, 480, 525).copy(breakStartMinute = 525, breakEndMinute = 535)
    private val second = lesson(2, 535, 558)
    private val third = lesson(3, 558, 603)
    private val data = SchoolData(
        subjects = listOf(SubjectEntity("math", "Математика")),
        lessons = listOf(first, second, third)
    )

    @Test fun beforeDuringBreakAndFinishedFollowExactBoundaries() {
        val before = data.status(at(479))
        assertEquals(Phase.BEFORE, before.phase)
        assertEquals(first.id, before.next?.lesson?.id)
        assertEquals(60, secondsLeft(before.now, before.countdownEnd))

        val start = data.status(at(480))
        assertEquals(first.id, start.current?.lesson?.id)
        assertEquals(0, start.completedLessons)
        assertEquals(3, start.remainingLessons)
        assertEquals(0f, elapsedFraction(start.now, start.current!!), .001f)

        val midway = data.status(at(502))
        assertEquals(22 / 45f, elapsedFraction(midway.now, midway.current!!), .001f)
        assertEquals(at(603), midway.lastEnd)
        assertEquals(60, secondsLeft(at(524), data.status(at(524)).countdownEnd))

        val pause = data.status(at(525))
        assertEquals(Phase.BREAK, pause.phase)
        assertNull(pause.current)
        assertEquals(10, pause.activeBreak?.duration)
        assertEquals(second.id, pause.next?.lesson?.id)
        assertEquals(at(535), pause.nextRefresh)
        assertEquals(5 * 60L, secondsLeft(at(530), data.status(at(530)).countdownEnd))

        assertEquals(second.id, data.status(at(535)).current?.lesson?.id)
        assertEquals(third.id, data.status(at(558)).current?.lesson?.id)
        val finished = data.status(at(603))
        assertEquals(Phase.AFTER, finished.phase)
        assertNull(finished.current)
        assertNull(finished.next)
        assertNull(finished.countdownEnd)
        assertEquals(3, finished.completedLessons)
        assertEquals(date.plusWeeks(1), finished.nextStudyDay?.date)
        assertEquals(480, finished.nextStudyDay?.first?.start)
    }

    @Test fun anExplicitBreakCanBeShorterThanTheGap() {
        val changed = data.copy(lessons = listOf(first.copy(breakStartMinute = 530, breakEndMinute = 533), second))
        val before = changed.status(at(525))
        assertEquals(Phase.WAITING, before.phase)
        assertEquals(at(530), before.nextRefresh)
        assertEquals(at(535), before.countdownEnd)
        assertEquals(Phase.BREAK, changed.status(at(530)).phase)
        assertEquals(at(533), changed.status(at(531)).nextRefresh)
        assertEquals(Phase.WAITING, changed.status(at(533)).phase)
        assertEquals(Phase.LESSON, changed.status(at(535)).phase)
    }

    @Test fun midnightAndWeekendUseTheLocalDateAndDatedOverrides() {
        val saturday = date.plusDays(5)
        val sunday = saturday.plusDays(1)
        val override = ScheduleOverrideEntity("once", sunday.toEpochDay())
        val weekend = data.copy(config = AppConfig(studyDays = setOf(6)), overrides = listOf(override),
            lessons = listOf(first.copy(weekday = 6), second.copy(weekday = 7, overrideId = override.id)))
        val friday = weekend.status(at(1439).plusDays(4))
        assertEquals(Phase.FREE, friday.phase)
        assertEquals(saturday.atStartOfDay(zone), friday.nextRefresh)
        assertEquals(saturday, friday.nextStudyDay?.date)
        assertEquals(Phase.BEFORE, weekend.status(friday.nextRefresh).phase)
        assertEquals(first.id, weekend.status(at(480).plusDays(5)).current?.lesson?.id)
        assertEquals(second.id, weekend.status(at(535).plusDays(6)).current?.lesson?.id)
        assertEquals(saturday.plusWeeks(1), weekend.status(at(0).plusWeeks(1)).nextStudyDay?.date)
    }

    @Test fun clockAndZoneChangesRecomputeWithoutStateFromThePreviousSnapshot() {
        val instant = at(490).toInstant()
        assertEquals(Phase.LESSON, data.status(instant.atZone(zone)).phase)
        assertEquals(Phase.BEFORE, data.status(instant.atZone(ZoneOffset.UTC)).phase)
        assertEquals(Phase.AFTER, data.status(instant.atZone(ZoneOffset.ofHours(8))).phase)
        assertEquals(Phase.LESSON, data.status(at(550)).phase)
        assertEquals(Phase.BEFORE, data.status(at(475)).phase)
        val moved = data.copy(lessons = listOf(first.copy(startMinute = 700, endMinute = 725)))
        assertEquals(Phase.BEFORE, moved.status(at(490)).phase)
        assertEquals(Phase.LESSON, moved.status(at(700)).phase)
        assertFalse(moved.copy(lessons = emptyList()).status(at(700)).configured)
    }

    @Test fun supportsEmptySingleAndMaximumSizedDays() {
        assertFalse(SchoolData().status(at(490)).configured)
        val single = data.copy(lessons = listOf(first))
        assertEquals(1, single.status(at(490)).today.size)
        assertEquals(Phase.AFTER, single.status(at(525)).phase)
        val full = data.copy(lessons = (1..24).map { lesson(it, (it - 1) * 60, it * 60) })
        val lastMinute = full.status(at(1439))
        assertEquals(24, lastMinute.today.size)
        assertEquals(24, lastMinute.current?.lesson?.position)
        assertEquals(23, lastMinute.completedLessons)
        assertEquals(at(1440), lastMinute.nextRefresh)
        assertEquals(Phase.FREE, full.status(at(1440)).phase)
    }

    private fun lesson(position: Int, start: Int, end: Int) =
        LessonEntity("lesson-$position", "math", 1, position, startMinute = start, endMinute = end)

    private fun at(minute: Int) = date.atStartOfDay(zone).plusMinutes(minute.toLong())
}
