package app.schoolflow.domain

import java.time.Duration
import java.time.ZonedDateTime

internal enum class StudyTimeTone(val dark: Int, val light: Int) {
    ACTIVE(0xFF52DD88.toInt(), 0xFF087541.toInt()),
    UPCOMING(0xFF69B5FF.toInt(), 0xFF095AB0.toInt()),
    WARNING(0xFFFFD467.toInt(), 0xFF795009.toInt()),
    URGENT(0xFFFF7B80.toInt(), 0xFFB22432.toInt());

    fun color(onLight: Boolean = false) = if (onLight) light else dark
}

internal fun Phase.studyTone() = when (this) {
    Phase.LESSON -> StudyTimeTone.ACTIVE
    Phase.BREAK -> StudyTimeTone.WARNING
    Phase.BEFORE, Phase.WAITING -> StudyTimeTone.UPCOMING
    else -> null
}

internal data class StudyTimeThresholds(val warning: Long?, val urgent: Long)

internal fun studyTimeThresholds(phase: Phase, durationSeconds: Long?): StudyTimeThresholds? {
    if (phase.studyTone() == null) return null
    if (phase == Phase.BEFORE || phase == Phase.WAITING) return StudyTimeThresholds(120L, 30L)
    val total = (durationSeconds ?: return null).coerceAtLeast(1)
    val urgent = (total * 8 / 100).coerceIn(10, 120).coerceAtMost(total / 3)
    val warning = (total * 18 / 100).coerceIn(30, 300).coerceAtMost(total / 2)
    return StudyTimeThresholds(warning.takeUnless { phase == Phase.BREAK || it <= urgent }, urgent)
}

internal fun studyTimeTone(phase: Phase, remaining: Long, durationSeconds: Long?): StudyTimeTone? {
    val thresholds = studyTimeThresholds(phase, durationSeconds) ?: return phase.studyTone()
    return when {
        remaining <= thresholds.urgent -> StudyTimeTone.URGENT
        thresholds.warning?.let { remaining <= it } == true -> StudyTimeTone.WARNING
        else -> phase.studyTone()
    }
}

internal fun DayStatus.eventDurationSeconds(): Long? =
    (current?.duration ?: activeBreak?.duration)?.toLong()?.times(60)

internal fun DayStatus.nextToneChange(): ZonedDateTime? {
    val end = countdownEnd ?: return null
    val thresholds = studyTimeThresholds(phase, eventDurationSeconds()) ?: return null
    return listOfNotNull(thresholds.warning, thresholds.urgent).map(end::minusSeconds)
        .filter { it > now && it < nextRefresh && Duration.between(it, end).seconds > 0 }.minOrNull()
}
