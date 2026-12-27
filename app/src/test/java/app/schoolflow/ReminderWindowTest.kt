package app.schoolflow

import app.schoolflow.domain.shouldDeliverReminder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ReminderWindowTest {
    private val scheduled = Instant.parse("2026-12-03T08:13:00Z")
    private val lessonStart = scheduled.plusSeconds(420)

    @Test fun lateWakeDeliversStillRelevantRemindersInItsWindow() {
        val lateWake = scheduled.plusSeconds(170)
        assertTrue(shouldDeliverReminder(scheduled, scheduled, lessonStart, lateWake))
        assertTrue(shouldDeliverReminder(scheduled, scheduled.plusSeconds(60), lessonStart, lateWake))
        assertFalse(shouldDeliverReminder(scheduled, scheduled.plusSeconds(180), lessonStart, lateWake))
    }

    @Test fun wakeAfterLessonAndAlreadyConsumedRemindersAreSkipped() {
        assertFalse(shouldDeliverReminder(scheduled, scheduled, lessonStart, lessonStart))
        assertFalse(shouldDeliverReminder(scheduled.plusSeconds(60), scheduled, lessonStart, scheduled.plusSeconds(120)))
        assertFalse(shouldDeliverReminder(null, scheduled, lessonStart, scheduled.plusSeconds(120)))
    }
}
