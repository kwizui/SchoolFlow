package app.schoolflow.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.schoolflow.data.SchoolData
import app.schoolflow.domain.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

val LocalScheduleState = compositionLocalOf<ScheduleLiveState?> { null }

/**
 * Unified color mapping for all 5 centralized schedule states:
 * - Lesson: Green
 * - Break: Yellow
 * - Waiting / Before classes: Neutral
 * - Finished classes: Muted gray
 * - Day off: Neutral / Muted gray
 */
fun FlowColors.scheduleAccent(role: ScheduleAccentRole): Color = when (role) {
    ScheduleAccentRole.LESSON_GREEN -> green
    ScheduleAccentRole.BREAK_YELLOW -> amber
    ScheduleAccentRole.WAITING_NEUTRAL -> if (isLight) text.copy(alpha = 0.78f) else Color(0xFFD0D4DC)
    ScheduleAccentRole.FINISHED_GRAY -> secondary
    ScheduleAccentRole.DAY_OFF_NEUTRAL -> secondary
}

/**
 * Single centralized live schedule clock & state coordinator for the entire app.
 * Uses Android wall-clock time anchored to monotonic `SystemClock.elapsedRealtime()`,
 * re-synchronizing automatically on:
 * - Foreground resume / returning to app
 * - Screen wake (`ACTION_SCREEN_ON`, `ACTION_USER_PRESENT`)
 * - System time / timezone / date changes (`ACTION_TIME_CHANGED`, `ACTION_TIMEZONE_CHANGED`, `ACTION_DATE_CHANGED`)
 * - Schedule edits (`data` updates)
 * - Automatic phase transitions (lesson <-> break)
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun rememberLiveScheduleState(
    data: SchoolData,
    onResyncRequired: () -> Unit = {}
): ScheduleLiveState {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestData by rememberUpdatedState(data)
    val latestOnResync by rememberUpdatedState(onResyncRequired)

    val initialState = remember {
        ScheduleStateCoordinator.evaluate(data, data.scheduleTime(), SystemClock.elapsedRealtime())
    }
    val wakeSignal = remember(lifecycleOwner) { Channel<Boolean>(Channel.CONFLATED) }

    LaunchedEffect(data) {
        wakeSignal.trySend(false)
    }

    val state by produceState(initialValue = initialState, key1 = lifecycleOwner) {
        var anchor = PrecisionClockAnchor.capture(latestData.scheduleTime(), SystemClock.elapsedRealtime())
        var previousPhase: Phase? = null

        fun reanchorAndEvaluate(notifyWidgets: Boolean): ScheduleLiveState {
            val elapsed = SystemClock.elapsedRealtime()
            anchor = PrecisionClockAnchor.capture(latestData.scheduleTime(), elapsed)
            val evaluated = ScheduleStateCoordinator.evaluate(latestData, anchor.nowAt(elapsed), elapsed)
            value = evaluated
            if (notifyWidgets || (previousPhase != null && previousPhase != evaluated.phase)) {
                latestOnResync()
            }
            previousPhase = evaluated.phase
            return evaluated
        }

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                wakeSignal.trySend(true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        try {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context, intent: Intent) {
                        val isTimeChange = intent.action in setOf(
                            Intent.ACTION_TIME_CHANGED,
                            Intent.ACTION_TIMEZONE_CHANGED,
                            Intent.ACTION_DATE_CHANGED
                        )
                        wakeSignal.trySend(isTimeChange)
                    }
                }
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                    addAction(Intent.ACTION_DATE_CHANGED)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                val registered = runCatching {
                    ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                    true
                }.getOrDefault(false)
                try {
                    var current = reanchorAndEvaluate(notifyWidgets = false)
                    while (true) {
                        val waitMs = ScheduleStateCoordinator.millisUntilNextTick(current)
                        var forceResyncWidgets = false
                        var triggeredByEvent = false
                        select<Unit> {
                            wakeSignal.onReceive { notifyWidgets ->
                                triggeredByEvent = true
                                forceResyncWidgets = notifyWidgets
                            }
                            onTimeout(waitMs) {}
                        }
                        current = if (triggeredByEvent) {
                            reanchorAndEvaluate(notifyWidgets = forceResyncWidgets)
                        } else {
                            val elapsed = SystemClock.elapsedRealtime()
                            val monotonicNow = anchor.nowAt(elapsed)
                            // Re-anchor cleanly whenever a phase boundary is crossed or drift > 1.5s occurs.
                            val wallNow = latestData.scheduleTime()
                            val driftMs = kotlin.math.abs(
                                wallNow.toInstant().toEpochMilli() - monotonicNow.toInstant().toEpochMilli()
                            )
                            val evalNow = if (driftMs > 1_500L || wallNow.zone != anchor.zoneId) {
                                anchor = PrecisionClockAnchor.capture(wallNow, elapsed)
                                wallNow
                            } else {
                                monotonicNow
                            }
                            val evaluated = ScheduleStateCoordinator.evaluate(latestData, evalNow, elapsed)
                            value = evaluated
                            if (previousPhase != null && previousPhase != evaluated.phase) {
                                anchor = PrecisionClockAnchor.capture(latestData.scheduleTime(), elapsed)
                                latestOnResync()
                            }
                            previousPhase = evaluated.phase
                            evaluated
                        }
                    }
                } finally {
                    if (registered) runCatching { context.unregisterReceiver(receiver) }
                }
            }
        } finally {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            wakeSignal.close()
        }
    }
    return state
}
