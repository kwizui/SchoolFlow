package app.schoolflow.domain

import app.schoolflow.data.GradeEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

const val MAX_LESSONS = 24

fun LocalDate.monday(): LocalDate = minusDays(dayOfWeek.value - 1L)

/** The single weekly template for a weekday. */
fun SchoolData.template(weekday: Int) = lessons
    .filter { it.overrideId == null && it.weekday == weekday }
    .sortedBy { it.position }

data class TimedBreak(val start: Int, val end: Int) {
    val duration get() = end - start
    fun startAt(time: ZonedDateTime) = time.onLocalDay(start)
    fun endAt(time: ZonedDateTime) = time.onLocalDay(end)
}

private fun ZonedDateTime.onLocalDay(minute: Int) =
    toLocalDate().atStartOfDay().plusMinutes(minute.toLong()).atZone(zone)

data class TimedLesson(val lesson: LessonEntity, val start: Int, val end: Int, val breakAfter: TimedBreak? = null) {
    fun startAt(time: ZonedDateTime) = time.onLocalDay(start)
    fun endAt(time: ZonedDateTime) = time.onLocalDay(end)
    val duration get() = end - start

    fun withOwnTimes() = lesson.copy(startMinute = start, endMinute = end,
        breakStartMinute = breakAfter?.start, breakEndMinute = breakAfter?.end)
}

internal fun explicitBreak(start: Int?, end: Int?): TimedBreak? =
    if (start != null && end != null) TimedBreak(start, end) else null

fun SchoolData.resolve(rows: List<LessonEntity>): List<TimedLesson> {
    val lessons = rows.mapNotNull { lesson ->
        val start = lesson.startMinute ?: return@mapNotNull null
        val end = lesson.endMinute ?: return@mapNotNull null
        TimedLesson(lesson, start, end)
    }.sortedBy { it.start }

    return lessons.mapIndexed { index, row ->
        val following = lessons.getOrNull(index + 1) ?: return@mapIndexed row
        val own = explicitBreak(row.lesson.breakStartMinute, row.lesson.breakEndMinute)
        val gap = if (row.end < following.start) TimedBreak(row.end, following.start) else null
        row.copy(breakAfter = own ?: gap)
    }
}

fun SchoolData.gradesForLesson(row: TimedLesson, date: LocalDate, rows: List<TimedLesson>): List<GradeEntity> {
    val subject = row.lesson.subjectId
    val onlyLessonForSubject = rows.count { it.lesson.subjectId == subject } == 1
    val visibleLessonIds = rows.mapTo(mutableSetOf()) { it.lesson.id }
    return grades.filter { grade ->
        grade.epochDay == date.toEpochDay() && (grade.lessonId == row.lesson.id ||
            onlyLessonForSubject && grade.subjectId == subject && grade.lessonId !in visibleLessonIds)
    }
}

fun SchoolData.replaceDay(weekday: Int, overrideId: String?, rows: List<LessonEntity>): SchoolData {
    val before = if (overrideId == null) template(weekday) else lessons.filter { it.overrideId == overrideId }
    val beforeIds = before.mapTo(mutableSetOf()) { it.id }
    val prepared = rows.mapIndexed { index, row ->
        row.copy(weekday = weekday, overrideId = overrideId, position = index + 1,
            breakStartMinute = row.breakStartMinute.takeIf { index < rows.lastIndex },
            breakEndMinute = row.breakEndMinute.takeIf { index < rows.lastIndex })
    }
    val currentSubjects = prepared.associate { it.id to it.subjectId }
    return copy(lessons = lessons.filterNot { it.id in beforeIds } + prepared,
        grades = grades.map { grade ->
            if (grade.lessonId in beforeIds && currentSubjects[grade.lessonId] != grade.subjectId)
                grade.copy(lessonId = null) else grade
        })
}

fun SchoolData.removeSubject(subjectId: String): SchoolData {
    val remaining = lessons.filterNot { it.subjectId == subjectId }
    val lastIds = remaining.groupBy { lesson -> lesson.overrideId ?: "day:${lesson.weekday}" }
        .values.mapNotNullTo(mutableSetOf()) { group -> group.maxByOrNull { it.position }?.id }
    return copy(
        subjects = subjects.filterNot { it.id == subjectId },
        lessons = remaining.map { if (it.id in lastIds) it.copy(breakStartMinute = null, breakEndMinute = null) else it },
        homework = homework.filterNot { it.subjectId == subjectId },
        grades = grades.filterNot { it.subjectId == subjectId },
        config = config.copy(
            recentSubjectIds = config.recentSubjectIds.filterNot { it == subjectId },
            scheduleArchive = config.scheduleArchive.filterNot { it.lesson.subjectId == subjectId }
        )
    )
}

fun SchoolData.day(date: LocalDate): List<TimedLesson> {
    val day = date.toEpochDay()
    val weekday = date.dayOfWeek.value
    val override = overrides.firstOrNull { it.epochDay == day }
    if (override != null) {
        if (override.dayOff) return emptyList()
        return resolve(lessons.filter { it.overrideId == override.id })
    }
    if (weekday !in config.studyDays || holidays.any { day in it.startDay..it.endDay }) return emptyList()
    if (years.isNotEmpty() && years.none { day in it.startDay..it.endDay }) return emptyList()
    return resolve(template(weekday))
}

enum class Phase { BEFORE, LESSON, BREAK, WAITING, AFTER, FREE }

data class NextStudyDay(val date: LocalDate, val first: TimedLesson)

data class DayStatus(
    val now: ZonedDateTime, val configured: Boolean, val phase: Phase,
    val today: List<TimedLesson>, val current: TimedLesson?, val next: TimedLesson?,
    val boundary: ZonedDateTime?, val lastEnd: ZonedDateTime?, val remainingLessons: Int,
    val activeBreak: TimedBreak?, val nextStudyDay: NextStudyDay?
) {
    val date: LocalDate get() = now.toLocalDate()
    val completedLessons: Int get() = today.size - remainingLessons
    val countdownEnd: ZonedDateTime? get() = if (phase == Phase.WAITING) next?.startAt(now) else boundary
    val nextRefresh: ZonedDateTime
        get() = minOf(boundary ?: nextMidnight, nextMidnight)
    private val nextMidnight get() = date.plusDays(1).atStartOfDay(now.zone)
}

fun SchoolData.status(now: ZonedDateTime, includeNextDay: Boolean = true): DayStatus {
    val date = now.toLocalDate()
    val timed = day(date)
    val current = timed.firstOrNull { now >= it.startAt(now) && now < it.endAt(now) }
    val future = timed.filter { now < it.startAt(now) }
    val next = future.firstOrNull()
    val breaks = timed.mapNotNull { it.breakAfter }
    val activeBreak = breaks.firstOrNull { now >= it.startAt(now) && now < it.endAt(now) }
    val upcomingBreak = breaks.firstOrNull { now < it.startAt(now) }
    val phase = when {
        current != null -> Phase.LESSON
        timed.isEmpty() -> Phase.FREE
        next == timed.first() -> Phase.BEFORE
        activeBreak != null -> Phase.BREAK
        next != null -> Phase.WAITING
        else -> Phase.AFTER
    }
    val boundary = when (phase) {
        Phase.LESSON -> current?.endAt(now)
        Phase.BREAK -> activeBreak?.endAt(now)
        Phase.WAITING -> listOfNotNull(next?.startAt(now), upcomingBreak?.startAt(now)).minOrNull()
        else -> next?.startAt(now)
    }
    val configured = timed.isNotEmpty() || lessons.any { it.startMinute != null && it.endMinute != null }
    val following = if (includeNextDay && configured && (phase == Phase.FREE || phase == Phase.AFTER)) {
        nextSchoolDay(date)?.let { nextDate -> NextStudyDay(nextDate, day(nextDate).first()) }
    } else null
    return DayStatus(now, configured, phase, timed, current, next, boundary, timed.lastOrNull()?.endAt(now),
        future.size + if (current == null) 0 else 1, activeBreak, following)
}

fun SchoolData.nextSchoolDay(after: LocalDate): LocalDate? {
    val immediate = overrides.asSequence().filter { it.epochDay > after.toEpochDay() && !it.dayOff }
        .map { LocalDate.ofEpochDay(it.epochDay) }.filter { day(it).isNotEmpty() }.minOrNull()
    if (config.studyDays.isEmpty() || lessons.none { it.overrideId == null && it.weekday in config.studyDays }) return immediate
    val start = after.plusDays(1)
    val windows = if (years.isEmpty()) listOf(start..start.plusYears(20)) else years
        .filter { it.endDay >= start.toEpochDay() }.sortedBy { it.startDay }
        .map { maxOf(start, LocalDate.ofEpochDay(it.startDay))..LocalDate.ofEpochDay(it.endDay) }
    for (window in windows) {
        var date = window.start
        while (date <= window.endInclusive && (immediate == null || date < immediate)) {
            val holiday = holidays.filter { date.toEpochDay() in it.startDay..it.endDay }.maxOfOrNull { it.endDay }
            if (holiday != null) {
                date = LocalDate.ofEpochDay(holiday).plusDays(1)
            } else {
                if (day(date).isNotEmpty()) return date
                date = date.plusDays(1)
            }
        }
    }
    return immediate
}

fun secondsLeft(now: ZonedDateTime, boundary: ZonedDateTime?): Long =
    boundary?.let { Duration.between(now.toInstant(), it.toInstant()).seconds.coerceAtLeast(0) } ?: 0

fun elapsedFraction(now: ZonedDateTime, lesson: TimedLesson): Float {
    val start = lesson.startAt(now).toInstant()
    val end = lesson.endAt(now).toInstant()
    val duration = Duration.between(start, end).toMillis()
    if (duration <= 0) return 1f
    return (Duration.between(start, now.toInstant()).toMillis().toDouble() / duration).toFloat().coerceIn(0f, 1f)
}

fun parseMinute(value: String): Int? {
    if (value.trim() == "24:00") return 1440
    val parts = value.trim().split(':')
    if (parts.size != 2 || parts[0].length !in 1..2 || parts[1].length != 2) return null
    val hour = parts[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
    val minute = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
    return LocalTime.of(hour, minute).toSecondOfDay() / 60
}

fun minuteText(minutes: Int) = "${(minutes / 60).toString().padStart(2, '0')}:${(minutes % 60).toString().padStart(2, '0')}"

fun Long.dateOrNull(): LocalDate? = runCatching { LocalDate.ofEpochDay(this) }.getOrNull()
