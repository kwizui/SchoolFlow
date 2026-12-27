package app.schoolflow.domain

import app.schoolflow.data.SchoolData
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Canonical 5-state schedule taxonomy shared by all UI surfaces
 * (Main schedule card, lesson timeline, shared study status, and desktop widgets).
 */
enum class ScheduleStateKind {
    BEFORE_CLASSES,   // До начала занятий — нейтральный
    IN_LESSON,        // Идёт урок — зелёный
    IN_BREAK,         // Идёт перемена — жёлтый
    CLASSES_FINISHED, // Занятия завершены — приглушённый серый
    DAY_OFF           // Выходной / нет занятий — нейтральный
}

/** Semantic color role for centralized schedule states. */
enum class ScheduleAccentRole {
    LESSON_GREEN,
    BREAK_YELLOW,
    WAITING_NEUTRAL,
    FINISHED_GRAY,
    DAY_OFF_NEUTRAL
}

/**
 * Anchors Android wall-clock time ([wallEpochMs], [zoneId]) to the monotonic hardware clock
 * ([elapsedRealtimeMs] from `SystemClock.elapsedRealtime()`).
 *
 * Between re-sync events (resume, screen-on, time/timezone change, schedule edits),
 * current time advances strictly monotonically so countdowns never drift, jump backwards,
 * or rely on subtracting `-1` from a counter variable.
 */
data class PrecisionClockAnchor(
    val wallEpochMs: Long,
    val elapsedRealtimeMs: Long,
    val zoneId: ZoneId
) {
    fun nowAt(currentElapsedRealtimeMs: Long): ZonedDateTime {
        val elapsedDeltaMs = (currentElapsedRealtimeMs - elapsedRealtimeMs).coerceAtLeast(0L)
        return Instant.ofEpochMilli(wallEpochMs + elapsedDeltaMs).atZone(zoneId)
    }

    companion object {
        fun capture(
            wallNow: ZonedDateTime = ZonedDateTime.now(),
            elapsedRealtimeMs: Long
        ): PrecisionClockAnchor = PrecisionClockAnchor(
            wallEpochMs = wallNow.toInstant().toEpochMilli(),
            elapsedRealtimeMs = elapsedRealtimeMs,
            zoneId = wallNow.zone
        )
    }
}

/**
 * Single authoritative live snapshot of the user's school day and high-precision countdown.
 * Computed once per tick and broadcast across the entire UI tree via `LocalScheduleState`.
 */
data class ScheduleLiveState(
    val now: ZonedDateTime,
    val status: DayStatus,
    val stateKind: ScheduleStateKind,
    val accentRole: ScheduleAccentRole,
    val remainingMillis: Long,
    val remainingSeconds: Long,
    val formattedCountdown: String,
    val progressFraction: Float?,
    val targetElapsedRealtimeMs: Long?
) {
    val phase: Phase get() = status.phase
    val date: LocalDate get() = status.date

    val hasActiveCountdown: Boolean
        get() = status.countdownEnd != null && remainingMillis > 0L &&
            phase in setOf(Phase.LESSON, Phase.BREAK, Phase.BEFORE, Phase.WAITING)
}

object ScheduleStateCoordinator {

    fun stateKindFor(phase: Phase): ScheduleStateKind = when (phase) {
        Phase.BEFORE, Phase.WAITING -> ScheduleStateKind.BEFORE_CLASSES
        Phase.LESSON -> ScheduleStateKind.IN_LESSON
        Phase.BREAK -> ScheduleStateKind.IN_BREAK
        Phase.AFTER -> ScheduleStateKind.CLASSES_FINISHED
        Phase.FREE -> ScheduleStateKind.DAY_OFF
    }

    fun accentRoleFor(phase: Phase): ScheduleAccentRole = when (phase) {
        Phase.LESSON -> ScheduleAccentRole.LESSON_GREEN
        Phase.BREAK -> ScheduleAccentRole.BREAK_YELLOW
        Phase.BEFORE, Phase.WAITING -> ScheduleAccentRole.WAITING_NEUTRAL
        Phase.AFTER -> ScheduleAccentRole.FINISHED_GRAY
        Phase.FREE -> ScheduleAccentRole.DAY_OFF_NEUTRAL
    }

    /**
     * Exact milliseconds remaining until [boundary], clamped to `>= 0L`.
     */
    fun remainingMillis(now: ZonedDateTime, boundary: ZonedDateTime?): Long {
        if (boundary == null) return 0L
        return Duration.between(now.toInstant(), boundary.toInstant()).toMillis().coerceAtLeast(0L)
    }

    /**
     * Exact display seconds remaining so per-second ticks cleanly step
     * `15:04 → 15:03 → 15:02 → 15:01 → 15:00 → 14:59 → ... → 00:01` without jitter skips or negative numbers.
     */
    fun displaySeconds(remainingMs: Long): Long {
        if (remainingMs <= 0L) return 0L
        return (remainingMs + 999L) / 1000L
    }

    /**
     * Formats countdown in exact `MM:SS` (or `H:MM:SS` if >= 1 hour).
     */
    fun formatCountdownMmSs(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val hours = safe / 3600L
        val minutes = (safe % 3600L) / 60L
        val secs = safe % 60L
        return if (hours > 0L) {
            "$hours:${minutes.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}"
        } else {
            "${minutes.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}"
        }
    }

    /**
     * Computes progress fraction (0f..1f) for both active lessons and active breaks.
     */
    fun activeProgress(now: ZonedDateTime, status: DayStatus): Float? = when (status.phase) {
        Phase.LESSON -> status.current?.let { elapsedFraction(now, it) }
        Phase.BREAK -> status.activeBreak?.let { br ->
            val start = br.startAt(now).toInstant()
            val end = br.endAt(now).toInstant()
            val total = Duration.between(start, end).toMillis()
            if (total <= 0L) 1f
            else (Duration.between(start, now.toInstant()).toMillis().toDouble() / total).toFloat().coerceIn(0f, 1f)
        }
        else -> null
    }

    /**
     * Computes the single authoritative [ScheduleLiveState] from [data], wall clock [now],
     * and optional monotonic [elapsedRealtimeMs] for Chronometer synchronization.
     */
    fun evaluate(
        data: SchoolData,
        now: ZonedDateTime,
        elapsedRealtimeMs: Long? = null,
        includeNextDay: Boolean = true
    ): ScheduleLiveState {
        val status = data.status(now, includeNextDay = includeNextDay)
        val remMs = remainingMillis(now, status.countdownEnd)
        val remSec = displaySeconds(remMs)
        val targetElapsed = if (elapsedRealtimeMs != null && remMs > 0L) elapsedRealtimeMs + remMs else null
        return ScheduleLiveState(
            now = now,
            status = status,
            stateKind = stateKindFor(status.phase),
            accentRole = accentRoleFor(status.phase),
            remainingMillis = remMs,
            remainingSeconds = remSec,
            formattedCountdown = formatCountdownMmSs(remSec),
            progressFraction = activeProgress(now, status),
            targetElapsedRealtimeMs = targetElapsed
        )
    }

    /**
     * Computes exact delay until the next 1-second tick or phase boundary (whichever comes first),
     * keeping all UI timers crisp without busy-waiting.
     */
    fun millisUntilNextTick(state: ScheduleLiveState): Long {
        val nowMs = state.now.toInstant().toEpochMilli()
        val nextSecondMs = (1000L - (nowMs % 1000L)).let { if (it <= 0L) 1000L else it }
        val boundaryMs = remainingMillis(state.now, state.status.nextRefresh)
        return when {
            state.hasActiveCountdown -> minOf(nextSecondMs, boundaryMs.coerceAtLeast(25L)).coerceIn(25L, 1005L)
            boundaryMs in 1L..60_000L -> minOf(nextSecondMs, boundaryMs).coerceIn(25L, 1005L)
            else -> {
                // When idle (AFTER/FREE with >1 min to next event), align cleanly to next minute boundary for low battery usage.
                val nextMinuteMs = (60_000L - (nowMs % 60_000L)).coerceIn(1_000L, 60_000L)
                minOf(nextMinuteMs, boundaryMs.coerceAtLeast(1_000L))
            }
        }
    }
}
