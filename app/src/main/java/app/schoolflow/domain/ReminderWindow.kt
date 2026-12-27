package app.schoolflow.domain

import java.time.Instant

/**
 * A delayed alarm or a foreground refresh can consume several due reminders.
 * The last scheduled wake is the lower bound. Expired notices are skipped.
 */
internal fun shouldDeliverReminder(scheduledWake: Instant?, due: Instant, expires: Instant, now: Instant): Boolean =
    scheduledWake != null && due >= scheduledWake && due <= now && now < expires
