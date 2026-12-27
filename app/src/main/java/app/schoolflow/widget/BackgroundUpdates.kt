package app.schoolflow.widget

import app.schoolflow.copyText
import app.schoolflow.text

import android.app.AlarmManager
import android.appwidget.AppWidgetManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import app.schoolflow.MainActivity
import app.schoolflow.R
import app.schoolflow.SchoolApp
import app.schoolflow.data.ReminderDeliveryState
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SchoolRepository
import app.schoolflow.domain.minuteText
import app.schoolflow.domain.nextToneChange
import app.schoolflow.domain.day
import app.schoolflow.domain.nextSchoolDay
import app.schoolflow.domain.status
import app.schoolflow.domain.weekSpan
import app.schoolflow.domain.shouldDeliverReminder
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import app.schoolflow.domain.scheduleTime
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

@EntryPoint
@InstallIn(SingletonComponent::class)
interface BackgroundEntry {
    fun updates(): BackgroundUpdates
}

class SchoolWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = goAsync()
        val appContext = context.applicationContext
        val updates = EntryPointAccessors.fromApplication(appContext, BackgroundEntry::class.java).updates()
        val scope = (appContext as? SchoolApp)?.appScope ?: CoroutineScope(Dispatchers.IO)
        val action = intent.action
        val widgetsOnly = action in setOf(WIDGET_WAKE, WIDGET_TICK, ACTION_REFRESH_WIDGET)
        val force = action == ACTION_REFRESH_WIDGET || action == WIDGET_WAKE
        val cosmeticTick = action == WIDGET_TICK
        scope.launch {
            try { updates.refresh(widgetsOnly = widgetsOnly, force = force, cosmeticTick = cosmeticTick) }
            catch (e: Exception) { Log.w("SchoolWakeReceiver", "Could not refresh the schedule: ${e.javaClass.simpleName}") }
            finally { token.finish() }
        }
    }
}

internal const val ACTION_REFRESH_WIDGET = "app.schoolflow.WIDGET_REFRESH"
private const val WIDGET_WAKE = "app.schoolflow.WIDGET_WAKE"
private const val WIDGET_TICK = "app.schoolflow.WIDGET_TICK"

private data class Reminder(val at: ZonedDateTime, val expires: ZonedDateTime, val title: String, val body: String, val key: String)

@Singleton
class BackgroundUpdates @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: SchoolRepository,
    private val reminderState: ReminderDeliveryState,
    private val widgetPreferences: WidgetPreferences,
    styledWidgetRenderer: StyledWidgetRenderer
) {
    private val mutex = Mutex()
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val widgets = WidgetRenderer(context, styledWidgetRenderer)

    internal fun clearRendererCaches() {
        widgets.clearCaches()
    }

    internal suspend fun removeStyles(ids: IntArray) {
        widgetPreferences.edit { it.copy(instances = it.instances - ids.toSet()) }
    }

    internal suspend fun restoreStyles(old: IntArray, new: IntArray) {
        widgetPreferences.edit { it.remap(old, new) }
    }

    suspend fun refresh(widgetsOnly: Boolean = false, force: Boolean = false, cosmeticTick: Boolean = false) {
        refreshAndReportWidgets(widgetsOnly = widgetsOnly, force = force, cosmeticTick = cosmeticTick)
    }

    /**
     * Persists/renders all installed Android AppWidgets via [AppWidgetManager.updateAppWidget]
     * and returns the exact list of updated `appWidgetId`s for real-time confirmation.
     */
    suspend fun refreshAndReportWidgets(
        widgetsOnly: Boolean = true,
        force: Boolean = false,
        cosmeticTick: Boolean = false
    ): List<Int> = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Skip purely cosmetic widget ticks (e.g. progress bar steps) when screen is off
            // to conserve battery; cancel the repeating cosmetic tick so phase boundaries (WIDGET_WAKE)
            // and MainActivity.onResume resume visual updates with zero idle CPU wakeups.
            if (widgetsOnly && cosmeticTick && !force && !power.isInteractive) {
                schedule(null, WIDGET_TICK, 43, isWidget = true)
                return@withLock emptyList()
            }
            val installed = widgets.installed()
            if (widgetsOnly && installed.isEmpty()) {
                schedule(null, WIDGET_WAKE, 42, isWidget = true)
                schedule(null, WIDGET_TICK, 43, isWidget = true)
                return@withLock emptyList()
            }
            val saved = widgetPreferences.snapshot()
            val library = if (saved.legacyRead) saved else widgetPreferences.migrate(repository.config(), saved)
            val active = installed.flatMap { (kind, ids) -> ids.map { id -> id to kind } }
            val activeStyles = active.mapNotNull { (id, kind) -> library.style(id, kind) }.distinct()
            val hasSchedule = installed.keys.any { it != WidgetKind.GRADES } ||
                activeStyles.any { style ->
                    (WidgetField.entries - setOf(WidgetField.AVERAGE, WidgetField.GRADES, WidgetField.HOMEWORK, WidgetField.LABELS, WidgetField.ADD_GRADE, WidgetField.SETTINGS, WidgetField.WEEKDAY, WidgetField.DATE))
                        .any { it in style.fields }
                }
            val grades = activeStyles.any { WidgetField.GRADES in it.fields }
            val tasks = activeStyles.any { WidgetField.HOMEWORK in it.fields }
            val week = ZonedDateTime.now().toLocalDate().weekSpan().takeIf {
                WidgetKind.GRADES in installed || activeStyles.any { WidgetField.AVERAGE in it.fields }
            }
            var data = if (widgetsOnly) repository.widgetSnapshot(hasSchedule, week, grades, tasks) else repository.displaySnapshot()
            var now = data.scheduleTime()
            if (widgetsOnly && week != null && now.toLocalDate().weekSpan() != week) {
                data = repository.widgetSnapshot(hasSchedule, now.toLocalDate().weekSpan(), grades, tasks)
                now = data.scheduleTime()
            }
            if (!widgetsOnly) refreshReminders(data, now)
            val canBeExact = ReminderSystem.canScheduleExact(context)
            val conserve = power.isPowerSaveMode
            val fontScale = context.resources.configuration.fontScale.coerceAtLeast(.85f)
            val widgetManager = AppWidgetManager.getInstance(context)
            val updatedIds = mutableListOf<Int>()
            val widgetTick = if (installed.isNotEmpty()) {
                now = data.scheduleTime()
                val status = data.status(now, includeNextDay = hasSchedule)
                val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
                val nextBoundary = if (hasSchedule) status.nextRefresh else nextMidnight
                // Keep the phase alarm independent of optional progress and minute updates.
                schedule(nextBoundary.toInstant(), WIDGET_WAKE, 42, isWidget = true, canBeExact = canBeExact, conserve = conserve)
                // Android's Chronometer cannot clamp below zero if delivery of the phase change is deferred.
                updatedIds += widgets.render(installed, WidgetSnapshot(data, status), library, allowLive = canBeExact, force = force)

                val configuredTicks = active.mapNotNull { (id, kind) ->
                    val style = library.style(id, kind) ?: WidgetStyle.forKind(kind)
                    if (conserve) status.countdownEnd?.let { style.dynamic.next(status.phase, now, it) }
                    else {
                        val opts = widgetManager.getAppWidgetOptions(id)
                        val liveAllowed = canBeExact && WidgetViewport(kind, opts).hostSizes.all { viewport ->
                            style.supportsLiveAt(viewport.width, viewport.height, fontScale)
                        }
                        style.nextTick(now, status.countdownEnd, status.phase, liveAllowed)
                    }
                }
                val toneTick = status.nextToneChange().takeIf {
                    active.any { (id, kind) ->
                        val style = library.style(id, kind) ?: WidgetStyle.forKind(kind)
                        (WidgetField.TIMER in style.fields && WidgetInk.TIMER !in style.colors) ||
                            (WidgetField.PROGRESS in style.fields && WidgetInk.PROGRESS !in style.colors)
                    }
                }
                (configuredTicks + listOfNotNull(toneTick)).minOrNull()?.takeIf { it < nextBoundary }?.toInstant()
            } else {
                schedule(null, WIDGET_WAKE, 42, isWidget = true)
                null
            }
            schedule(widgetTick, WIDGET_TICK, 43, isWidget = true, canBeExact = canBeExact)
            updatedIds.toList()
        }
    }

    private suspend fun refreshReminders(data: SchoolData, now: ZonedDateTime) {
        val instant = now.toInstant()
        val reminders = if (ReminderSystem.canPost(context)) reminders(data, now) else emptyList()
        val scheduled = reminderState.scheduledAt()
        reminders.filter {
            shouldDeliverReminder(scheduled?.let(Instant::ofEpochMilli), it.at.toInstant(), it.expires.toInstant(), instant)
        }.forEach(::notify)
        val nextReminder = reminders.map { it.at.toInstant() }.filter { it > instant }.minOrNull()
        if (nextReminder?.toEpochMilli() != scheduled) reminderState.update(nextReminder?.toEpochMilli())
        schedule(nextReminder, REMINDER_WAKE, 41, isWidget = false)
    }

    private fun schedule(
        next: Instant?, action: String, requestCode: Int, isWidget: Boolean,
        canBeExact: Boolean = ReminderSystem.canScheduleExact(context), conserve: Boolean = false
    ) {
        val intent = Intent(context, SchoolWakeReceiver::class.java).setAction(action)
        if (next == null) {
            PendingIntent.getBroadcast(context, requestCode, intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.let {
                alarms.cancel(it)
                it.cancel()
            }
            return
        }
        val time = next.toEpochMilli()
        val operation = PendingIntent.getBroadcast(context, requestCode, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (canBeExact) {
            try {
                when {
                    !isWidget -> alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, operation)
                    action == WIDGET_WAKE && !conserve -> alarms.setExact(AlarmManager.RTC, time, operation)
                    else -> alarms.set(AlarmManager.RTC, time, operation)
                }
                return
            } catch (_: SecurityException) {
                // Special app access can change between the check and scheduling.
            }
        }
        when {
            !isWidget -> alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, operation)
            else -> alarms.set(AlarmManager.RTC, time, operation)
        }
    }

    private fun notify(reminder: Reminder) {
        ReminderSystem.ensureChannel(context)
        val open = PendingIntent.getActivity(context, 51, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = NotificationCompat.Builder(context, ReminderSystem.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notice).setContentTitle(reminder.title).setContentText(reminder.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reminder.body)).setAutoCancel(true).setContentIntent(open).build()
        runCatching { notifications.notify(reminder.key.hashCode(), notice) }
    }

    private companion object {
        const val REMINDER_WAKE = "app.schoolflow.WAKE"
    }
}

private fun reminders(data: SchoolData, now: ZonedDateTime): List<Reminder> = buildList {
    val today = now.toLocalDate()
    val zone = now.zone
    if (data.config.lessonNotice > 0 || data.config.breakNotice > 0) {
        val next = data.nextSchoolDay(today)
        listOfNotNull(today, next).distinct().forEach { day ->
            val startOfDay = day.atStartOfDay(zone)
            val rows = data.day(day)
            rows.forEachIndexed { index, row ->
                val starts = row.startAt(startOfDay)
                val subject = data.subject(row.lesson.subjectId)?.name.orEmpty()
                val roomShort = app.schoolflow.domain.RoomFormat.formatRoomShort(row.lesson.room)
                val summary = listOfNotNull(
                    subject.takeIf { it.isNotBlank() },
                    roomShort.takeIf { it.isNotBlank() },
                    minuteText(row.start)
                ).joinToString(" · ")
                fun addLesson(title: String, at: ZonedDateTime, kind: String) {
                    if (at < starts) add(Reminder(at, starts, title, summary, "$kind-$day-${row.lesson.id}"))
                }
                if (data.config.lessonNotice > 0) {
                    addLesson(data.config.sessionKind.text(R.string.copy_skoro_urok), starts.minusMinutes(data.config.lessonNotice.toLong()), "lesson")
                }
                val pause = rows.getOrNull(index - 1)?.breakAfter
                if (pause != null && data.config.breakNotice > 0) {
                    val pauseEnd = pause.endAt(startOfDay)
                    val at = maxOf(pause.startAt(startOfDay), pauseEnd.minusMinutes(data.config.breakNotice.toLong()))
                    if (at < pauseEnd) add(Reminder(at, pauseEnd, copyText(R.string.copy_peremena_zakanchivaetsya),
                        summary, "break-$day-${row.lesson.id}"))
                }
            }
        }
    }
    if (data.config.homeworkNotice) data.homework.filter { !it.done && it.dueDay >= today.toEpochDay() }
        .groupBy { it.dueDay }.forEach { (day, rows) ->
            val date = LocalDate.ofEpochDay(day)
            val at = date.atTime(LocalTime.of(18, 0)).atZone(zone)
            add(Reminder(at, date.plusDays(1).atStartOfDay(zone), copyText(R.string.copy_srok_domashnih_zadaniy),
                rows.joinToString("\n") { "${data.subject(it.subjectId)?.name.orEmpty()} · ${it.text}" }, "homework-$day"))
        }
}
