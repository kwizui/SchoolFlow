package app.schoolflow.domain

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate

enum class RangeKind { TODAY, WEEK, MONTH, QUARTER, TRIMESTER, HALF, YEAR, CUSTOM }
data class DateSpan(val start: LocalDate, val end: LocalDate) {
    init { require(start <= end) }
    operator fun contains(day: Long) = day in start.toEpochDay()..end.toEpochDay()
    fun previous(): DateSpan {
        val width = end.toEpochDay() - start.toEpochDay() + 1
        return DateSpan(start.minusDays(width), start.minusDays(1))
    }
}
fun LocalDate.weekSpan(): DateSpan {
    val monday = monday()
    return DateSpan(monday, monday.plusDays(6))
}

data class RangePair(val current: DateSpan?, val previous: DateSpan?)
fun GradeEntity.effectiveWeight(weighted: Boolean) = if (weighted) weight else 1.0

private data class GradeTotals(val sum: BigDecimal = BigDecimal.ZERO, val weight: BigDecimal = BigDecimal.ZERO) {
    fun plus(value: Int, weight: Double): GradeTotals {
        val w = BigDecimal.valueOf(weight)
        return GradeTotals(sum + w * value.toBigDecimal(), this.weight + w)
    }
    fun mean(): Double? = if (weight.signum() == 0) null else sum.divide(weight, MathContext.DECIMAL128).toDouble()
}

private fun totals(grades: Iterable<GradeEntity>, weighted: Boolean) = grades.fold(GradeTotals()) { acc, grade ->
    val value = grade.numericValue
    val weight = grade.effectiveWeight(weighted)
    if (value != null && weight.isFinite() && weight > 0) acc.plus(value, weight) else acc
}

fun average(grades: List<GradeEntity>, weighted: Boolean, perSubject: Boolean = false): Double? {
    if (grades.isEmpty()) return null
    return if (perSubject) grades.groupBy { it.subjectId }.values
        .mapNotNull { totals(it, weighted).mean() }.average().takeIf { it.isFinite() }
    else totals(grades, weighted).mean()
}

fun SchoolData.average(grades: List<GradeEntity>) = average(grades, config.weighted, config.subjectMean)
fun List<GradeEntity>.during(span: DateSpan?): List<GradeEntity> =
    if (span == null) emptyList() else filter { it.hasKnownDate && it.epochDay in span }

fun SchoolData.ranges(kind: RangeKind, today: LocalDate, custom: DateSpan? = null): RangePair {
    fun span(start: Long, end: Long) = DateSpan(LocalDate.ofEpochDay(start), LocalDate.ofEpochDay(end))
    fun configured(spans: List<DateSpan>): RangePair {
        val ordered = spans.sortedBy { it.start }
        val index = ordered.indexOfLast { it.start <= today }
        return RangePair(ordered.getOrNull(index), ordered.getOrNull(index - 1))
    }
    fun calendar(current: DateSpan, previous: DateSpan = current.previous()) = RangePair(current, previous)
    return when (kind) {
        RangeKind.TODAY -> calendar(DateSpan(today, today))
        RangeKind.WEEK -> calendar(today.weekSpan())
        RangeKind.MONTH -> {
            val start = today.withDayOfMonth(1)
            calendar(DateSpan(start, start.plusMonths(1).minusDays(1)), DateSpan(start.minusMonths(1), start.minusDays(1)))
        }
        RangeKind.YEAR -> configured(years.map { span(it.startDay, it.endDay) })
        RangeKind.QUARTER, RangeKind.TRIMESTER, RangeKind.HALF -> {
            val period = when (kind) {
                RangeKind.QUARTER -> PeriodKind.QUARTER
                RangeKind.TRIMESTER -> PeriodKind.TRIMESTER
                else -> PeriodKind.HALF
            }
            configured(periods.filter { it.kind == period }.map { span(it.startDay, it.endDay) })
        }
        RangeKind.CUSTOM -> RangePair(custom, custom?.previous())
    }
}

fun trend(grades: List<GradeEntity>, weighted: Boolean, perSubject: Boolean = false): List<Double> {
    val bySubject = mutableMapOf<String, GradeTotals>()
    var all = GradeTotals()
    return grades.filter { it.hasKnownDate && it.numericValue != null }
        .groupBy { it.epochDay }.toSortedMap().values.mapNotNull { group ->
            group.forEach { grade ->
                val value = grade.numericValue ?: return@forEach
                val weight = grade.effectiveWeight(weighted)
                if (!weight.isFinite() || weight <= 0) return@forEach
                if (perSubject) bySubject[grade.subjectId] = (bySubject[grade.subjectId] ?: GradeTotals()).plus(value, weight)
                else all = all.plus(value, weight)
            }
            if (perSubject) bySubject.values.mapNotNull { it.mean() }.average().takeIf { it.isFinite() } else all.mean()
        }
}

sealed interface Forecast {
    data object Reached : Forecast
    data object Impossible : Forecast
    data class Needed(val count: BigInteger) : Forecast
}

fun neededGrades(grades: List<GradeEntity>, weighted: Boolean, target: Double, value: Int, weight: Double): Forecast {
    require(target.isFinite() && target in 1.0..5.0 && value in 1..5 && weight.isFinite() && weight > 0)
    val totals = totals(grades, weighted)
    val goal = BigDecimal.valueOf(target)
    val difference = goal * totals.weight - totals.sum
    if (totals.weight.signum() > 0 && difference.signum() <= 0) return Forecast.Reached
    if (totals.weight.signum() == 0) {
        return if (value >= target) Forecast.Needed(BigInteger.ONE) else Forecast.Impossible
    }
    val gain = (value.toBigDecimal() - goal) * BigDecimal.valueOf(if (weighted) weight else 1.0)
    if (gain.signum() <= 0) return Forecast.Impossible
    return Forecast.Needed(difference.divide(gain, 0, RoundingMode.CEILING).toBigIntegerExact())
}

fun predictedGrade(mean: Double, thresholds: List<Double>) = 1 + thresholds.count { mean >= it }

/**
 * Returns the active academic year covering [today], falling back to the latest started year
 * or the first configured year if [today] falls outside all bounds.
 */
fun SchoolData.activeAcademicYear(today: LocalDate): AcademicYearEntity? {
    if (years.isEmpty()) return null
    val day = today.toEpochDay()
    val ordered = years.sortedBy { it.startDay }
    return ordered.firstOrNull { day in it.startDay..it.endDay }
        ?: ordered.lastOrNull { it.startDay <= day }
        ?: ordered.firstOrNull()
}

internal fun SchoolData.journalYearChartRange(
    periods: List<AcademicPeriodEntity>,
    today: LocalDate
): LongRange? {
    val day = today.toEpochDay()
    val year = activeAcademicYear(today) ?: return null
    if (periods.none { it.yearId == year.id && it.endDay < day }) return null
    val end = minOf(day, year.endDay)
    return (year.startDay..end).takeUnless { it.isEmpty() }
}

/**
 * Resolves the student's academic period system (QUARTER, TRIMESTER, or HALF) exclusively
 * from server-imported or user-configured academic periods — NEVER hardcoded dates.
 */
fun SchoolData.detectedAcademicSystem(today: LocalDate): PeriodKind? {
    if (periods.isEmpty()) return config.academicSystem
    val year = activeAcademicYear(today)
    val scoped = if (year != null) periods.filter { it.yearId == year.id }.ifEmpty { periods } else periods
    val counts = scoped.groupingBy { it.kind }.eachCount()
    val validAttestationKinds = setOf(PeriodKind.TRIMESTER, PeriodKind.QUARTER, PeriodKind.HALF)
        .filter { (counts[it] ?: 0) in 2..4 }
    val configured = config.academicSystem
    if (configured != null && (counts[configured] ?: 0) > 0) {
        // Avoid locking onto a legacy 5+ module cache when valid attestation periods (2..4) exist.
        if ((counts[configured] ?: 0) <= 4 || validAttestationKinds.isEmpty()) return configured
    }

    // Prefer a valid 2..4 attestation kind (even during breaks between periods) before a legacy 5+ module set.
    val day = today.toEpochDay()
    scoped.firstOrNull { it.kind in validAttestationKinds && day in it.startDay..it.endDay }?.kind?.let { return it }
    if (validAttestationKinds.isNotEmpty()) {
        scoped.firstOrNull { it.kind in validAttestationKinds && it.isCurrent && it.startDay <= day }?.kind?.let { return it }
        return when {
            PeriodKind.TRIMESTER in validAttestationKinds -> PeriodKind.TRIMESTER
            PeriodKind.QUARTER in validAttestationKinds -> PeriodKind.QUARTER
            else -> validAttestationKinds.first()
        }
    }
    scoped.firstOrNull { day in it.startDay..it.endDay }?.kind?.let { return it }
    scoped.firstOrNull { it.isCurrent && it.startDay <= day }?.kind?.let { return it }
    scoped.firstOrNull { it.isCurrent }?.kind?.let { return it }

    // Otherwise prefer TRIMESTER / QUARTER over HALF when multiple kinds coexist
    return when {
        (counts[PeriodKind.TRIMESTER] ?: 0) > 0 -> PeriodKind.TRIMESTER
        (counts[PeriodKind.QUARTER] ?: 0) > 0 -> PeriodKind.QUARTER
        (counts[PeriodKind.HALF] ?: 0) > 0 -> PeriodKind.HALF
        else -> null
    }
}

/**
 * Returns all ordered, deduplicated academic periods for the active academic year and detected system
 * (e.g. 1..3 trimester, 1..4 quarter, or 1..2 half).
 */
fun SchoolData.orderedAcademicPeriods(
    today: LocalDate,
    systemKind: PeriodKind? = detectedAcademicSystem(today)
): List<AcademicPeriodEntity> {
    if (periods.isEmpty() || systemKind == null) return emptyList()
    val year = activeAcademicYear(today)
    val scoped = if (year != null) {
        periods.filter { it.yearId == year.id && it.kind == systemKind }
            .ifEmpty { periods.filter { it.kind == systemKind } }
    } else {
        periods.filter { it.kind == systemKind }
    }
    return scoped
        .groupBy { it.startDay to it.endDay }
        .values
        .map { group ->
            group.sortedWith(
                compareByDescending<AcademicPeriodEntity> { it.isCurrent }
                    .thenByDescending { it.externalId.isNotBlank() }
                    .thenByDescending { it.orderIndex > 0 }
                    .thenByDescending { it.name.trim().length }
                    .thenBy { it.id }
            ).first()
        }
        .distinctBy { it.id }
        .sortedWith(
            compareBy<AcademicPeriodEntity> { it.startDay }
                .thenBy { it.endDay }
                .thenBy { if (it.orderIndex > 0) it.orderIndex else Int.MAX_VALUE }
        )
}

/**
 * Resolves the current academic period for [today] without ever mixing previous periods
 * or prematurely selecting a future unstarted period.
 */
fun SchoolData.currentAcademicPeriod(
    today: LocalDate,
    systemKind: PeriodKind? = detectedAcademicSystem(today)
): AcademicPeriodEntity? {
    val ordered = orderedAcademicPeriods(today, systemKind)
    if (ordered.isEmpty()) return null
    val day = today.toEpochDay()
    return ordered.firstOrNull { day in it.startDay..it.endDay }
        ?: ordered.firstOrNull { it.isCurrent && it.startDay <= day }
        ?: ordered.lastOrNull { it.startDay <= day }
        ?: ordered.firstOrNull()
}

/**
 * Returns ONLY the grades belonging to [period].
 * Grades explicitly bound via [GradeEntity.periodId] are matched strictly by ID;
 * legacy or manual grades without [GradeEntity.periodId] are matched strictly by date bounds.
 * Grades from previous periods NEVER leak into [period].
 */
fun SchoolData.gradesForPeriod(period: AcademicPeriodEntity, subjectId: String? = null): List<GradeEntity> {
    val periodById = periods.associateBy { it.id }
    return grades.filter { grade ->
        (subjectId == null || grade.subjectId == subjectId) && grade.belongsToPeriod(period, periodById)
    }
}

private fun GradeEntity.belongsToPeriod(
    period: AcademicPeriodEntity,
    periodsById: Map<String, AcademicPeriodEntity>
): Boolean {
    val bound = periodId?.let(periodsById::get)
    if (bound != null && bound.kind == period.kind) return bound.id == period.id
    return hasKnownDate && epochDay in period.startDay..period.endDay
}

/**
 * Resolves the academic period covering a specific [epochDay] for automatic period binding on manual entry.
 */
fun SchoolData.resolvePeriodForDate(epochDay: Long, today: LocalDate = LocalDate.now()): AcademicPeriodEntity? {
    if (epochDay == app.schoolflow.data.UNKNOWN_GRADE_EPOCH_DAY) return null
    val ordered = orderedAcademicPeriods(today)
    return ordered.firstOrNull { epochDay in it.startDay..it.endDay }
        ?: periods.firstOrNull { epochDay in it.startDay..it.endDay }
}

/**
 * Matches a server-synced final grade ([PeriodFinalGradeEntity]) for [subjectId] and [period].
 */
fun findFinalGradeForPeriod(
    finals: List<PeriodFinalGradeEntity>,
    subjectId: String,
    period: AcademicPeriodEntity,
    displayIndex: Int
): PeriodFinalGradeEntity? {
    val expectedKind = when (period.kind) {
        PeriodKind.QUARTER -> "QUARTER"
        PeriodKind.TRIMESTER -> "TRIMESTER"
        PeriodKind.HALF -> "SEMESTER"
    }
    val candidates = finals.filter {
        it.subjectId == subjectId && it.periodKind.equals(expectedKind, ignoreCase = true) &&
            (it.startEpochDay == null || it.startEpochDay <= period.endDay) &&
            (it.endEpochDay == null || it.endEpochDay >= period.startDay)
    }.sortedByDescending { it.updatedAt }
    if (candidates.isEmpty()) return null
    if (period.externalId.isNotBlank()) {
        candidates.firstOrNull { it.periodExternalId == period.externalId }?.let { return it }
    }
    candidates.firstOrNull { fin ->
        fin.startEpochDay != null && fin.endEpochDay != null &&
            fin.startEpochDay == period.startDay && fin.endEpochDay == period.endDay
    }?.let { return it }
    candidates.firstOrNull { fin ->
        fin.startEpochDay != null && fin.endEpochDay != null &&
            kotlin.math.abs(fin.startEpochDay - period.startDay) <= 1L &&
            kotlin.math.abs(fin.endEpochDay - period.endDay) <= 1L
    }?.let { return it }
    // 2. Exact name match
    val normName = period.name.trim().lowercase()
    val undated = candidates.filter {
        it.startEpochDay == null && it.endEpochDay == null && it.periodExternalId.isNullOrBlank()
    }
    undated.singleOrNull { it.periodName.trim().lowercase() == normName }?.let { return it }
    // 3. Kind + ordinal index match (e.g. "2 триместр" <-> "II триместр" / "2")
    val ordinal = if (period.orderIndex > 0) period.orderIndex else displayIndex + 1
    return undated.singleOrNull { extractPeriodOrdinal(it.periodName) == ordinal }
}

internal fun extractPeriodOrdinal(name: String): Int? {
    val trimmed = name.trim()
    // Prefer a digit directly attached to the period noun (e.g. "Модуль 2, 1 полугодие" -> 1, not 2).
    Regex("""\b([1-6])\s*(?:-\s*[йяе]|й|я|е)?\s*(?:четверт|триместр|полугод|семестр)""", RegexOption.IGNORE_CASE)
        .find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    Regex("""\b([1-6])\b""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    val lower = trimmed.lowercase()
    when {
        Regex("""(?<![\p{L}\p{N}])шест(?:ой|ая|ое|ого|ому|ым|ом)(?![\p{L}\p{N}])""").containsMatchIn(lower) -> return 6
        Regex("""(?<![\p{L}\p{N}])пят(?:ый|ая|ое|ого|ому|ым|ом)(?![\p{L}\p{N}])""").containsMatchIn(lower) -> return 5
        Regex("""(?<![\p{L}\p{N}])четв[её]рт(?:ый|ая|ое|ого|ому|ым|ом)(?![\p{L}\p{N}])""").containsMatchIn(lower) -> return 4
        Regex("""(?<![\p{L}\p{N}])трет(?:ий|ья|ье|ьего|ьему|ьим|ьем)(?![\p{L}\p{N}])""").containsMatchIn(lower) -> return 3
        Regex("""(?<![\p{L}\p{N}])втор(?:ой|ая|ое|ого|ому|ым|ом)(?![\p{L}\p{N}])""").containsMatchIn(lower) -> return 2
        Regex("""(?<![\p{L}\p{N}])перв(?:ый|ая|ое|ого|ому|ым|ом)(?![\p{L}\p{N}])""").containsMatchIn(lower) -> return 1
    }
    val upper = trimmed.uppercase()
    return when {
        Regex("""\bVI\b""").containsMatchIn(upper) -> 6
        Regex("""\bV\b""").containsMatchIn(upper) -> 5
        Regex("""\bIV\b""").containsMatchIn(upper) -> 4
        Regex("""\bIII\b""").containsMatchIn(upper) -> 3
        Regex("""\bII\b""").containsMatchIn(upper) -> 2
        Regex("""\bI\b""").containsMatchIn(upper) -> 1
        else -> null
    }
}

/**
 * Formats a clean switcher label such as "1 триместр", "2 четверть", "1 полугодие".
 */
fun AcademicPeriodEntity.switcherLabel(index: Int): String {
    val ordinal = (if (orderIndex > 0) orderIndex else extractPeriodOrdinal(name) ?: (index + 1)).coerceAtLeast(1)
    val unit = when (kind) {
        PeriodKind.QUARTER -> "четверть"
        PeriodKind.TRIMESTER -> "триместр"
        PeriodKind.HALF -> "полугодие"
    }
    val clean = name.trim()
    return if (clean.contains(unit, ignoreCase = true) && clean.length <= 20) clean else "$ordinal $unit"
}

fun PeriodKind.russianSingular(): String = when (this) {
    PeriodKind.QUARTER -> "Четверть"
    PeriodKind.TRIMESTER -> "Триместр"
    PeriodKind.HALF -> "Полугодие"
}

enum class DynamicsRange { MONTH, YEAR }

data class DynamicsPoint(
    val epochDay: Long,
    val value: Double,
    val gradeCount: Int,
    val periodId: String?
)

data class DynamicsPeriodSeries(
    val periodId: String?,
    val label: String,
    val startDay: Long,
    val endDay: Long,
    val points: List<DynamicsPoint>
)

data class DynamicsChartModel(
    val range: DynamicsRange,
    val startDay: Long,
    val endDay: Long,
    val series: List<DynamicsPeriodSeries>,
    val yearAvailable: Boolean
) {
    val allPoints: List<DynamicsPoint> get() = series.flatMap { it.points }
}

/**
 * Computes on-device chronological cumulative weighted (or unweighted) average dynamics
 * directly from already-synced grades, strictly excluding non-numeric/letter marks,
 * invalid dates/weights, and duplicate IDs, and resetting cleanly across attestation period boundaries.
 *
 * In [DynamicsRange.MONTH], points are filtered to the last 30 days while preserving each point's
 * cumulative average calculated from the start of its attestation period (no artificial reset at day -29).
 * In [DynamicsRange.YEAR], all periods/grades within the current academic year are included —
 * even during the first attestation period.
 * No fake or interpolated points are ever generated.
 */
fun SchoolData.computePerformanceDynamics(
    subjectGrades: List<GradeEntity>,
    orderedPeriods: List<AcademicPeriodEntity>,
    today: LocalDate,
    range: DynamicsRange,
    weighted: Boolean
): DynamicsChartModel {
    val numeric = subjectGrades
        .distinctBy { it.id }
        .filter { it.hasKnownDate && it.numericValue != null && it.weight.isFinite() && it.weight > 0 }
        .sortedWith(compareBy<GradeEntity> { it.epochDay }.thenBy { it.createdAt }.thenBy { it.id })

    val todayEpoch = today.toEpochDay()
    val monthStart = today.minusDays(29).toEpochDay()
    val periodsById = periods.associateBy { it.id }

    val year = activeAcademicYear(today)
    val yearRange: LongRange = when {
        year != null -> {
            val end = if (todayEpoch >= year.startDay) minOf(todayEpoch, year.endDay) else year.endDay
            year.startDay..maxOf(year.startDay, end)
        }
        orderedPeriods.isNotEmpty() -> {
            val minStart = orderedPeriods.minOf { it.startDay }
            val maxEnd = orderedPeriods.maxOf { it.endDay }
            val end = if (todayEpoch >= minStart) minOf(todayEpoch, maxEnd) else maxEnd
            minStart..maxOf(minStart, end)
        }
        numeric.isNotEmpty() -> {
            val earliest = numeric.minOf { it.epochDay }
            val end = maxOf(todayEpoch, numeric.maxOf { it.epochDay })
            minOf(earliest, monthStart)..end
        }
        else -> monthStart..todayEpoch
    }

    val yearAvailable = year != null || orderedPeriods.size >= 2 ||
        (numeric.isNotEmpty() && (todayEpoch - numeric.minOf { it.epochDay }) >= 30L)

    val effectiveRange = if (range == DynamicsRange.YEAR && yearAvailable) DynamicsRange.YEAR else DynamicsRange.MONTH
    val windowStart = if (effectiveRange == DynamicsRange.YEAR) yearRange.first else monthStart
    val windowEnd = if (effectiveRange == DynamicsRange.YEAR) yearRange.last else todayEpoch

    fun buildSeries(
        periodId: String?,
        label: String,
        startBound: Long,
        endBound: Long,
        marks: List<GradeEntity>
    ): DynamicsPeriodSeries? {
        if (marks.isEmpty()) return null
        var running = GradeTotals()
        val computed = mutableListOf<DynamicsPoint>()
        marks.groupBy { it.epochDay }.toSortedMap().forEach { (day, dayMarks) ->
            var dayAdded = 0
            dayMarks.forEach { grade ->
                val v = grade.numericValue ?: return@forEach
                val w = grade.effectiveWeight(weighted)
                if (w.isFinite() && w > 0) {
                    running = running.plus(v, w)
                    dayAdded++
                }
            }
            val avg = running.mean()
            if (avg != null && avg.isFinite() && dayAdded > 0) {
                computed += DynamicsPoint(
                    epochDay = day,
                    value = avg,
                    gradeCount = dayAdded,
                    periodId = periodId
                )
            }
        }
        val visible = computed.filter { it.epochDay in windowStart..windowEnd }
        if (visible.isEmpty()) return null
        return DynamicsPeriodSeries(
            periodId = periodId,
            label = label,
            startDay = startBound,
            endDay = endBound,
            points = visible
        )
    }

    val seriesList = mutableListOf<DynamicsPeriodSeries>()
    if (orderedPeriods.isEmpty()) {
        buildSeries(null, "", windowStart, windowEnd, numeric)?.let(seriesList::add)
    } else {
        val usedIds = mutableSetOf<String>()
        orderedPeriods.forEachIndexed { idx, period ->
            val periodMarks = numeric.filter { it.belongsToPeriod(period, periodsById) }
            periodMarks.forEach { usedIds += it.id }
            buildSeries(
                periodId = period.id,
                label = period.switcherLabel(idx),
                startBound = period.startDay,
                endBound = period.endDay,
                marks = periodMarks
            )?.let(seriesList::add)
        }
        val unassigned = numeric.filterNot { it.id in usedIds }
        if (unassigned.isNotEmpty()) {
            buildSeries(
                periodId = null,
                label = "Без периода",
                startBound = unassigned.minOf { it.epochDay },
                endBound = unassigned.maxOf { it.epochDay },
                marks = unassigned
            )?.let(seriesList::add)
        }
    }

    return DynamicsChartModel(
        range = effectiveRange,
        startDay = windowStart,
        endDay = maxOf(windowStart, windowEnd),
        series = seriesList,
        yearAvailable = yearAvailable
    )
}

const val UNKNOWN_GRADE_TEACHER_LABEL = "Учитель не указан"

/**
 * Resolves the reliable teacher name for a single grade without ever guessing a random subject teacher.
 * Priority:
 * 1. Direct teacher name attached to the grade object itself.
 * 2. Teacher of the grade's linked lesson (on dated override / current day / editable local schedule).
 * 3. Unique teacher across confirmed lessons of the same subject on the grade's exact date (no conflict).
 * Returns null if the teacher cannot be reliably determined (UI renders [UNKNOWN_GRADE_TEACHER_LABEL]).
 */
fun resolveGradeTeacher(data: SchoolData, grade: GradeEntity, readOnly: Boolean): String? {
    fun clean(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        if (trimmed.equals("Преподаватель не указан", ignoreCase = true) ||
            trimmed.equals(UNKNOWN_GRADE_TEACHER_LABEL, ignoreCase = true)
        ) return null
        if (!trimmed.any(Char::isLetter)) return null
        return trimmed
    }

    clean(grade.teacherName)?.let { return it }

    val date = grade.knownDate() ?: return null
    val today = data.scheduleTime().toLocalDate()
    val dayLessons = data.day(date).filter { it.lesson.subjectId == grade.subjectId }
    if (dayLessons.isEmpty()) return null

    if (!grade.lessonId.isNullOrBlank()) {
        val exact = dayLessons.firstOrNull { it.lesson.id == grade.lessonId }
            ?: data.lessons.firstOrNull {
                it.id == grade.lessonId && it.subjectId == grade.subjectId && it.overrideId != null
            }?.let { TimedLesson(it, it.startMinute ?: 0, it.endMinute ?: 0) }
        if (exact != null) {
            clean(exact.lesson.teacher)?.let { return it }
        }
    }

    val confirmedOnDate = dayLessons.filter { it.lesson.overrideId != null || !readOnly || date == today }
    val distinctTeachers = confirmedOnDate.mapNotNull { clean(it.lesson.teacher) }.distinct()
    return distinctTeachers.singleOrNull()
}

/** UI label for every grade card: verified teacher name, or [UNKNOWN_GRADE_TEACHER_LABEL] when unavailable. */
fun gradeTeacherLabel(data: SchoolData, grade: GradeEntity, readOnly: Boolean): String =
    resolveGradeTeacher(data, grade, readOnly) ?: UNKNOWN_GRADE_TEACHER_LABEL

/**
 * Safely fills missing `teacherName` on previously saved grades using already-verified lesson data
 * (never overwrites an existing valid author name and never guesses across conflicting teachers).
 */
internal fun backfillMissingGradeTeachers(data: SchoolData, readOnly: Boolean = true): Pair<SchoolData, Int> {
    var updated = 0
    val nextGrades = data.grades.map { g ->
        val existing = g.teacherName?.trim().orEmpty()
        val isMissing = existing.isBlank() ||
            existing.equals("Преподаватель не указан", ignoreCase = true) ||
            existing.equals(UNKNOWN_GRADE_TEACHER_LABEL, ignoreCase = true)
        if (!isMissing) return@map g
        val resolved = resolveGradeTeacher(data, g.copy(teacherName = null), readOnly)?.take(160)
            ?: return@map g
        updated++
        g.copy(teacherName = resolved)
    }
    return if (updated == 0) data to 0 else data.copy(grades = nextGrades) to updated
}
