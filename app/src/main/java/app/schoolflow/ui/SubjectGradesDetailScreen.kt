package app.schoolflow.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToLong
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.schoolDateRange
import app.schoolflow.domain.DynamicsChartModel
import app.schoolflow.domain.DynamicsPeriodSeries
import app.schoolflow.domain.DynamicsPoint
import app.schoolflow.domain.DynamicsRange
import app.schoolflow.domain.computePerformanceDynamics
import app.schoolflow.domain.currentAcademicPeriod
import app.schoolflow.domain.dateOrNull
import app.schoolflow.domain.findFinalGradeForPeriod
import app.schoolflow.domain.gradesForPeriod
import app.schoolflow.domain.journalSubjectGroups
import app.schoolflow.domain.orderedAcademicPeriods
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate

@Composable
internal fun SubjectGradesDetailScreen(
    subjectId: String,
    initialPeriodId: String?,
    profileId: String?,
    data: SchoolData,
    periodFinalGrades: List<PeriodFinalGradeEntity>,
    today: LocalDate,
    weighted: Boolean,
    openGrade: (String) -> Unit,
    back: () -> Unit
) {
    val group = remember(subjectId, data.subjects, data.grades, periodFinalGrades, data.journalLinks, profileId) {
        journalSubjectGroups(data.subjects, data.grades, periodFinalGrades, data.journalLinks, profileId).firstOrNull { subjectId in it.memberIds }
    }
    val subject = data.subject(group?.primaryId ?: subjectId)
    val memberIds = group?.memberIds ?: setOf(subjectId)
    val isDiaryBacked = data.journalLinks.isNotEmpty() || data.config.academicSystem != null || profileId != null
    val st = rememberLazyListState()
    var chartRange by rememberSaveable { mutableStateOf(DynamicsRange.MONTH) }
    val periods = remember(data.periods, data.years, today, data.config.academicSystem) {
        data.orderedAcademicPeriods(today).filter { it.startDay in schoolDateRange && it.endDay in schoolDateRange && it.startDay <= it.endDay }
    }
    val current = data.currentAcademicPeriod(today)?.takeIf { it in periods }
    val requestedPeriod = remember(periods, initialPeriodId) {
        initialPeriodId?.let { id -> periods.firstOrNull { it.id == id } }
    }
    val focusedPeriod = if (initialPeriodId != null) requestedPeriod else current
    val subjectMarks = remember(data.grades, memberIds) {
        data.grades.filter { it.subjectId in memberIds }.sortedWith(journalGradeOrder)
    }
    val periodsLoading = periods.isEmpty() && isDiaryBacked && subjectMarks.isNotEmpty()
    val requestedMissing = initialPeriodId != null && periods.isNotEmpty() && requestedPeriod == null
    val gradesByPeriod = remember(subjectMarks, periods, data.periods) {
        val subjectData = data.copy(grades = subjectMarks)
        periods.associate { it.id to subjectData.gradesForPeriod(it) }
    }
    val showFocused = !periodsLoading && !requestedMissing && (focusedPeriod != null || periods.isEmpty())
    val focusedMarks = remember(focusedPeriod, gradesByPeriod, subjectMarks, periods.size) {
        when {
            focusedPeriod != null -> gradesByPeriod[focusedPeriod.id].orEmpty()
            periods.isEmpty() -> subjectMarks
            else -> emptyList()
        }
    }
    val focusedAverage = remember(periodFinalGrades, focusedPeriod, periods, memberIds) {
        focusedPeriod?.let { p ->
            val matches = memberIds.mapNotNull { sid ->
                findFinalGradeForPeriod(periodFinalGrades, sid, p, periods.indexOf(p))
            }
            matches.singleOrNull() ?: matches.filter { it.weightedAverage != null }.distinctBy { it.weightedAverage }.singleOrNull()
        }
    }
    val todayEpoch = today.toEpochDay()
    val previous = remember(periods, focusedPeriod, todayEpoch) {
        val upperBound = focusedPeriod?.startDay ?: todayEpoch
        periods.filter { it.id != focusedPeriod?.id && it.endDay < upperBound }
            .sortedByDescending { it.endDay }
    }
    val remaining = remember(subjectMarks, gradesByPeriod, periods, todayEpoch) {
        val assigned = gradesByPeriod.values.flatten().mapTo(hashSetOf()) { it.id }
        subjectMarks.filterNot { it.id in assigned }
    }
    val dynamicsState by produceState<Pair<Boolean, DynamicsChartModel?>>(
        initialValue = false to null,
        subjectMarks, periods, today, chartRange, weighted, data.years, data.periods
    ) {
        val computed = withContext(Dispatchers.Default) {
            data.computePerformanceDynamics(
                subjectGrades = subjectMarks,
                orderedPeriods = periods,
                today = today,
                range = chartRange,
                weighted = weighted
            )
        }
        value = true to computed
    }
    val dynamicsReady = dynamicsState.first
    val dynamicsModel = dynamicsState.second

    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        JournalTopBar(copyText(R.string.copy_predmet), back)
        if (subject == null && subjectMarks.isEmpty()) {
            JournalMessage("Предмет недоступен")
        } else if (periodsLoading) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator(
                    Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = LocalFlow.current.accent
                )
            }
        } else if (requestedMissing) {
            JournalMessage("Учебный период недоступен")
        } else {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val width = minOf(maxWidth, 960.dp) - (FlowSpace.gutter + 16.dp) * 2
                val columns = if (width < 490.dp) (width / 54.dp).toInt().coerceIn(3, 5)
                    else (width / 68.dp).toInt().coerceIn(5, 9)
                FlowPage(listState = st, topPadding = 0.dp, itemSpacing = FlowSpace.compact, bottomPadding = 20.dp) {
                    item("subject-title") {
                        Text(
                            group?.displayName ?: subject?.name ?: copyText(R.string.copy_predmet),
                            Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            color = JournalText, style = MaterialTheme.typography.headlineMedium,
                            textAlign = TextAlign.Center
                        )
                    }
                    if (showFocused) item("focused-${focusedPeriod?.id ?: "all"}") {
                        val stats = remember(focusedMarks, focusedAverage, data.config.thresholds, weighted) {
                            journalStats(focusedMarks, focusedAverage, data.config.thresholds, weighted)
                        }
                        val isPastFocused = focusedPeriod != null && focusedPeriod.endDay < todayEpoch
                        val closedFinal = if (isPastFocused) focusedAverage?.takeIf { it.displayValue != null } else null
                        JournalPanel {
                            PeriodHeading(focusedPeriod, subject) {
                                if (closedFinal != null) {
                                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        FinalGradeBadge(closedFinal, visualSize = 36.dp)
                                        Caption("Итог")
                                    }
                                } else {
                                    JournalAverage(stats)
                                }
                            }
                            if (closedFinal == null) {
                                JournalProgress(stats)
                                if (stats.forecast != null) Caption("Итоговую оценку выставляет учитель")
                            }
                            PeriodMarks(focusedMarks, columns) { openGrade(it) }
                        }
                    }
                    dynamicsModel?.let { model ->
                        item("dynamics") {
                            JournalDynamics(
                                subjectKey = group?.primaryId ?: subjectId,
                                model = model,
                                periods = periods,
                                selectedRange = chartRange,
                                weighted = weighted,
                                onSelectRange = { chartRange = it }
                            )
                        }
                    }
                    if (previous.isNotEmpty()) item("history-heading") {
                        Text(
                            "Предыдущие периоды",
                            Modifier.padding(top = 4.dp),
                            color = JournalText,
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    items(previous, key = { it.id }) { period ->
                        val marks = gradesByPeriod[period.id].orEmpty()
                        val final = remember(periodFinalGrades, period, memberIds, periods) {
                            memberIds.mapNotNull { member ->
                                findFinalGradeForPeriod(periodFinalGrades, member, period, periods.indexOf(period))
                                    ?.takeIf { it.displayValue != null }
                            }.singleOrNull()
                        }
                        JournalPanel {
                            PeriodHeading(period, subject) {
                                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    if (final != null) {
                                        FinalGradeBadge(final, visualSize = 36.dp)
                                    } else {
                                        Text("—", color = JournalMuted, style = MaterialTheme.typography.titleMedium)
                                    }
                                    Caption("Итог")
                                }
                            }
                            PeriodMarks(marks, columns) { openGrade(it) }
                        }
                    }
                    if (remaining.isNotEmpty() && periods.isNotEmpty()) item("unassigned") {
                        JournalPanel {
                            PeriodHeading(null, subject) {}
                            PeriodMarks(remaining, columns) { openGrade(it) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PeriodHeading(period: AcademicPeriodEntity?, subject: SubjectEntity?, summary: @Composable () -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        subject?.let { JournalSubjectMark(it, size = 30.dp) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                period?.name ?: "Оценки без учебного периода",
                color = JournalText,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            val start = period?.startDay?.dateOrNull()
            val end = period?.endDay?.dateOrNull()
            if (start != null && end != null) Caption("${dateShort(start)} – ${dateShort(end)}")
        }
        summary()
    }
}

@Composable
private fun PeriodMarks(marks: List<GradeEntity>, columns: Int, inspect: (String) -> Unit) {
    if (marks.isEmpty()) {
        Caption("Оценок за период пока нет")
        return
    }
    val rows = remember(marks, columns) { marks.chunked(columns) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { grade ->
                    key(grade.id) {
                        JournalGradeCell(grade, Modifier.weight(1f).aspectRatio(1f)) { inspect(grade.id) }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun JournalDynamics(
    subjectKey: String,
    model: DynamicsChartModel,
    periods: List<AcademicPeriodEntity>,
    selectedRange: DynamicsRange,
    weighted: Boolean,
    onSelectRange: (DynamicsRange) -> Unit
) {
    var selectedPointKey by rememberSaveable(subjectKey, weighted, model.range) { mutableStateOf<String?>(null) }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    val haptics = LocalHaptics.current
    val c = LocalFlow.current
    val animations = LocalSchoolConfig.current.animations

    JournalPanel {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            JournalIcon(Glyph.CHART)
            Text(
                "Динамика успеваемости",
                Modifier.weight(1f),
                color = JournalText,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            JournalPill(if (showInfo) "Скрыть" else "ⓘ") { showInfo = !showInfo }
        }
        if (showInfo) {
            val method = if (weighted) "Средневзвешенный" else "Средний"
            Text(
                "$method накопительный балл рассчитывается локально по датам оценок и сбрасывается на границе каждого аттестационного периода. Буквенные отметки не участвуют.",
                color = JournalMuted,
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (model.yearAvailable) {
            JournalSegments(
                selected = if (selectedRange == DynamicsRange.YEAR) 1 else 0,
                first = "Месяц",
                second = "Год",
                modifier = Modifier.padding(vertical = 2.dp)
            ) { index ->
                haptics.tap()
                selectedPointKey = null
                onSelectRange(if (index == 1) DynamicsRange.YEAR else DynamicsRange.MONTH)
            }
        }
        Crossfade(
            targetState = model,
            animationSpec = if (animations) tween(220, easing = FastOutSlowInEasing) else snap(),
            label = "dynamics_model_switch"
        ) { snapshot ->
            val allPoints = remember(snapshot) { snapshot.allPoints }
            if (allPoints.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(FlowShape.control)
                        .background(c.recessed)
                        .padding(vertical = 24.dp, horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (snapshot.range == DynamicsRange.MONTH) "За последний месяц числовых оценок нет"
                            else "За учебный год числовых оценок нет",
                            color = JournalMuted,
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center
                        )
                        if (snapshot.range == DynamicsRange.MONTH && snapshot.yearAvailable) {
                            JournalPill("Показать год") { onSelectRange(DynamicsRange.YEAR) }
                        }
                    }
                }
            } else {
                val periodBoundaries = remember(snapshot, periods) {
                    if (periods.size < 2) emptyList()
                    else periods.drop(1).mapNotNull { p ->
                        p.startDay.takeIf { it > snapshot.startDay && it < snapshot.endDay }
                            ?.let { it to p.name }
                    }
                }
                DynamicsChartCanvas(
                    model = snapshot,
                    periodBoundaries = periodBoundaries,
                    selectedKey = selectedPointKey,
                    onSelectPoint = { point ->
                        haptics.select()
                        selectedPointKey = "${point.periodId.orEmpty()}:${point.epochDay}"
                    }
                )
            }
        }
    }
}

internal fun orderedDynamicsPoints(model: DynamicsChartModel): List<DynamicsPoint> =
    model.allPoints.sortedWith(compareBy<DynamicsPoint> { it.epochDay }.thenBy { it.periodId.orEmpty() })

internal data class DynamicsLineBounds(
    val leftX: Float,
    val rightX: Float,
    val startY: Float,
    val endY: Float,
    val hasLeftExtension: Boolean,
    val hasRightExtension: Boolean
)

internal data class DynamicsCubicSegment(
    val p0: Offset,
    val c1: Offset,
    val c2: Offset,
    val p1: Offset,
    val isLinear: Boolean
)

internal fun computeDynamicsLineBounds(
    points: List<Offset>,
    leftX: Float,
    rightX: Float
): DynamicsLineBounds? {
    if (points.isEmpty()) return null
    val first = points.first()
    val last = points.last()
    return DynamicsLineBounds(
        leftX = leftX,
        rightX = rightX,
        startY = first.y,
        endY = last.y,
        hasLeftExtension = first.x > leftX + 0.001f,
        hasRightExtension = last.x < rightX - 0.001f
    )
}

internal fun computeMonotoneCubicControls(
    points: List<Offset>,
    minY: Float,
    maxY: Float,
    zeroStartTangent: Boolean = false,
    zeroEndTangent: Boolean = false
): List<DynamicsCubicSegment> {
    val n = points.size
    if (n < 2) return emptyList()
    if (n == 2) {
        val p0 = points[0]
        val p1 = points[1]
        val span = p1.x - p0.x
        if (span < 0.001f || (!zeroStartTangent && !zeroEndTangent)) {
            return listOf(DynamicsCubicSegment(p0, p0, p1, p1, isLinear = true))
        }
        val step = span / 3f
        return listOf(
            DynamicsCubicSegment(
                p0 = p0,
                c1 = Offset(p0.x + step, p0.y),
                c2 = Offset(p1.x - step, p1.y),
                p1 = p1,
                isLinear = false
            )
        )
    }
    val dx = FloatArray(n - 1)
    val dy = FloatArray(n - 1)
    val slope = FloatArray(n - 1)
    for (i in 0 until n - 1) {
        val span = points[i + 1].x - points[i].x
        dx[i] = span
        dy[i] = points[i + 1].y - points[i].y
        slope[i] = if (span < 0.001f) 0f else dy[i] / span
    }
    val tangent = FloatArray(n)
    tangent[0] = if (zeroStartTangent) 0f else slope[0]
    tangent[n - 1] = if (zeroEndTangent) 0f else slope[n - 2]
    for (i in 1 until n - 1) {
        val s0 = slope[i - 1]
        val s1 = slope[i]
        tangent[i] = if (dx[i - 1] < 0.001f || dx[i] < 0.001f || s0 * s1 <= 0f) 0f else (s0 + s1) * 0.5f
    }
    // Fritsch–Carlson monotonicity constraint
    for (i in 0 until n - 1) {
        if (dx[i] < 0.001f || kotlin.math.abs(slope[i]) < 1e-5f) {
            tangent[i] = 0f
            tangent[i + 1] = 0f
        } else {
            val a = tangent[i] / slope[i]
            val b = tangent[i + 1] / slope[i]
            val magSq = a * a + b * b
            if (magSq > 9f) {
                val tau = 3f / kotlin.math.sqrt(magSq)
                tangent[i] = tau * a * slope[i]
                tangent[i + 1] = tau * b * slope[i]
            }
        }
    }
    return List(n - 1) { i ->
        val p0 = points[i]
        val p1 = points[i + 1]
        if (dx[i] < 0.001f) {
            DynamicsCubicSegment(p0, p0, p1, p1, isLinear = true)
        } else {
            val step = dx[i] / 3f
            val segMinY = maxOf(minY, minOf(p0.y, p1.y))
            val segMaxY = minOf(maxY, maxOf(p0.y, p1.y))
            val c1y = (p0.y + tangent[i] * step).coerceIn(segMinY, segMaxY)
            val c2y = (p1.y - tangent[i + 1] * step).coerceIn(segMinY, segMaxY)
            DynamicsCubicSegment(
                p0 = p0,
                c1 = Offset(p0.x + step, c1y),
                c2 = Offset(p1.x - step, c2y),
                p1 = p1,
                isLinear = false
            )
        }
    }
}

internal const val DYNAMICS_MIN_GRADE = 2
internal const val DYNAMICS_MAX_GRADE = 5

/** Normalized Y fraction in [0f, 1f] on the fixed 2..5 scale (out-of-range grades clamped visually only). */
internal fun dynamicsYFraction(value: Double): Float {
    val amplitude = (DYNAMICS_MAX_GRADE - DYNAMICS_MIN_GRADE).toDouble()
    return ((DYNAMICS_MAX_GRADE.toDouble() - value.coerceIn(DYNAMICS_MIN_GRADE.toDouble(), DYNAMICS_MAX_GRADE.toDouble())) / amplitude).toFloat()
}

@Composable
private fun DynamicsChartCanvas(
    model: DynamicsChartModel,
    periodBoundaries: List<Pair<Long, String>>,
    selectedKey: String?,
    onSelectPoint: (DynamicsPoint) -> Unit
) {
    val c = LocalFlow.current
    val animations = LocalSchoolConfig.current.animations
    val points = remember(model) { orderedDynamicsPoints(model) }
    val selected = remember(points, selectedKey) {
        points.firstOrNull { "${it.periodId.orEmpty()}:${it.epochDay}" == selectedKey }
    }
    val lowerBound = DYNAMICS_MIN_GRADE
    val first = model.startDay
    val last = model.endDay
    val span = (last - first).coerceAtLeast(1L).toFloat()

    val reveal = remember { Animatable(if (animations) 0f else 1f) }
    LaunchedEffect(model.range, model.series.size, points.size, animations) {
        if (animations) {
            reveal.snapTo(0f)
            reveal.animateTo(1f, tween(340, easing = FastOutSlowInEasing))
        } else {
            reveal.snapTo(1f)
        }
    }

    val onSelectUpdated by rememberUpdatedState(onSelectPoint)
    val lineColor = c.accent
    val gridColor = c.line
    val boundaryColor = c.tertiary.copy(alpha = 0.45f)
    val dotOutline = c.surface

    fun xFraction(day: Long): Float = ((day - first).toFloat() / span).coerceIn(0f, 1f)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (selected != null) {
            val seriesLabel = model.series.firstOrNull { it.periodId == selected.periodId }?.label.orEmpty()
            val countWord = when {
                selected.gradeCount % 100 in 11..14 -> "оценок"
                selected.gradeCount % 10 == 1 -> "оценка"
                selected.gradeCount % 10 in 2..4 -> "оценки"
                else -> "оценок"
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(FlowShape.control)
                    .background(c.raised)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        dateFull(LocalDate.ofEpochDay(selected.epochDay)),
                        color = JournalText,
                        style = MaterialTheme.typography.labelLarge
                    )
                    val meta = buildString {
                        if (seriesLabel.isNotBlank()) append("$seriesLabel · ")
                        append("${selected.gradeCount} $countWord")
                    }
                    Caption(meta, color = JournalMuted)
                }
                AverageScoreBadge(selected.value)
            }
        } else if (points.size == 1) {
            val only = points.first()
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(FlowShape.control)
                    .background(c.raised)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    Text(dateFull(LocalDate.ofEpochDay(only.epochDay)), color = JournalText, style = MaterialTheme.typography.labelLarge)
                    Caption("Пока одна оценка за период", color = JournalMuted)
                }
                AverageScoreBadge(only.value)
            }
        }

        Row(
            Modifier.fillMaxWidth().height(164.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(
                Modifier.fillMaxHeight().padding(vertical = 10.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End
            ) {
                (5 downTo lowerBound).forEach { tick ->
                    Text(
                        tick.toString(),
                        color = JournalMuted,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
            Canvas(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics {
                        contentDescription = "График динамики успеваемости. Точек: ${points.size}"
                    }
                    .pointerInput(points, first, last) {
                        fun pickNearest(position: Offset) {
                            val padX = 12.dp.toPx()
                            val padY = 12.dp.toPx()
                            val drawW = (size.width - 2 * padX).coerceAtLeast(1f)
                            val drawH = (size.height - 2 * padY).coerceAtLeast(1f)
                            points.minByOrNull { pt ->
                                val px = padX + xFraction(pt.epochDay) * drawW
                                val py = padY + dynamicsYFraction(pt.value) * drawH
                                val dx = position.x - px
                                val dy = (position.y - py) * 0.45f
                                dx * dx + dy * dy
                            }?.let { onSelectUpdated(it) }
                        }
                        detectTapGestures { offset -> pickNearest(offset) }
                    }
                    .pointerInput(points, first, last) {
                        detectHorizontalDragGestures { change, _ ->
                            val padX = 12.dp.toPx()
                            val padY = 12.dp.toPx()
                            val drawW = (size.width - 2 * padX).coerceAtLeast(1f)
                            val drawH = (size.height - 2 * padY).coerceAtLeast(1f)
                            val targetDay = first + (((change.position.x - padX) / drawW).coerceIn(0f, 1f) * span).roundToLong()
                            points.minByOrNull { pt ->
                                val dayDiff = kotlin.math.abs(pt.epochDay - targetDay).toFloat()
                                val py = padY + dynamicsYFraction(pt.value) * drawH
                                val yPenalty = kotlin.math.abs(change.position.y - py) / drawH * 0.25f
                                dayDiff + yPenalty
                            }?.let { onSelectUpdated(it) }
                        }
                    }
            ) {
                val padX = 12.dp.toPx()
                val padY = 12.dp.toPx()
                val drawW = (size.width - 2 * padX).coerceAtLeast(1f)
                val drawH = (size.height - 2 * padY).coerceAtLeast(1f)

                fun toOffset(day: Long, value: Double) = Offset(
                    x = padX + xFraction(day) * drawW,
                    y = padY + dynamicsYFraction(value) * drawH
                )

                // Horizontal value guide lines
                val dashGrid = PathEffect.dashPathEffect(floatArrayOf(6f, 8f), 0f)
                for (n in lowerBound..5) {
                    val y = toOffset(first, n.toDouble()).y
                    drawLine(
                        color = gridColor,
                        start = Offset(padX, y),
                        end = Offset(size.width - padX, y),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = if (n == lowerBound || n == 5) null else dashGrid
                    )
                }

                // Vertical dashed period boundaries in Year mode
                if (periodBoundaries.isNotEmpty()) {
                    val dashPeriod = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
                    periodBoundaries.forEach { (boundaryDay, _) ->
                        val bx = toOffset(boundaryDay, 5.0).x
                        drawLine(
                            color = boundaryColor,
                            start = Offset(bx, padY),
                            end = Offset(bx, size.height - padY),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = dashPeriod
                        )
                    }
                }

                // Selected point vertical guide
                selected?.let { sel ->
                    val selPos = toOffset(sel.epochDay, sel.value)
                    drawLine(
                        color = lineColor.copy(alpha = 0.35f),
                        start = Offset(selPos.x, padY),
                        end = Offset(selPos.x, size.height - padY),
                        strokeWidth = 1.dp.toPx()
                    )
                }

                // Single continuous smooth monotone cubic Hermite spline across all periods,
                // visually extended horizontally to plot edges at the first/last known averages
                // without fabricating any data points.
                val leftX = padX
                val rightX = size.width - padX
                val clipRight = padX + drawW * reveal.value
                val bottomY = size.height - padY
                val strokeStyle = Stroke(
                    width = 2.6.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
                val pts = points.map { toOffset(it.epochDay, it.value) }
                val lineBounds = computeDynamicsLineBounds(pts, leftX, rightX)

                clipRect(left = 0f, top = 0f, right = clipRight + padX, bottom = size.height) {
                    if (lineBounds != null) {
                        val curvePath = buildExtendedDynamicsPath(pts, lineBounds, padY, bottomY)
                        val fillPath = Path().apply {
                            addPath(curvePath)
                            lineTo(lineBounds.rightX, bottomY)
                            lineTo(lineBounds.leftX, bottomY)
                            close()
                        }
                        drawPath(
                            path = fillPath,
                            brush = Brush.verticalGradient(
                                colors = listOf(lineColor.copy(alpha = 0.22f), lineColor.copy(alpha = 0.0f)),
                                startY = padY,
                                endY = bottomY
                            )
                        )
                        drawPath(
                            path = curvePath,
                            color = lineColor,
                            style = strokeStyle
                        )
                    }

                    // Permanent circular markers drawn on top of the line strictly for real points
                    points.forEachIndexed { index, pt ->
                        val pos = pts[index]
                        val isSelected = selected == pt
                        val isSingle = points.size == 1
                        val radius = when {
                            isSelected -> 6.dp.toPx()
                            isSingle -> 5.5.dp.toPx()
                            points.size <= 14 -> 3.8.dp.toPx()
                            else -> 2.6.dp.toPx()
                        }
                        if (isSelected || isSingle) {
                            drawCircle(lineColor.copy(alpha = 0.24f), radius = radius + 4.dp.toPx(), center = pos)
                        }
                        drawCircle(dotOutline, radius = radius + 1.5.dp.toPx(), center = pos)
                        drawCircle(lineColor, radius = radius, center = pos)
                    }
                }

                // Draw selected point marker outside reveal clip for instant tap/drag feedback
                selected?.let { sel ->
                    val pos = toOffset(sel.epochDay, sel.value)
                    val radius = 6.dp.toPx()
                    drawCircle(lineColor.copy(alpha = 0.24f), radius = radius + 4.dp.toPx(), center = pos)
                    drawCircle(dotOutline, radius = radius + 1.5.dp.toPx(), center = pos)
                    drawCircle(lineColor, radius = radius, center = pos)
                }
            }
        }

        // Clean time scale labels aligned with chart plot padding
        val labels = remember(first, last) {
            listOf(first, first + (last - first) / 2, last).distinct()
        }
        Row(Modifier.fillMaxWidth().padding(start = 26.dp, end = 10.dp)) {
            labels.forEachIndexed { index, day ->
                val alignment = when (index) {
                    0 -> TextAlign.Start
                    labels.lastIndex -> TextAlign.End
                    else -> TextAlign.Center
                }
                Text(
                    dateShort(LocalDate.ofEpochDay(day)),
                    Modifier.weight(1f),
                    color = JournalMuted,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = alignment
                )
            }
        }

        if (model.series.size > 1) {
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 26.dp, top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                model.series.filter { it.label.isNotBlank() }.forEach { s ->
                    val rangeHint = buildString {
                        append(s.label)
                        s.points.lastOrNull()?.let { lastPt ->
                            append(" · ")
                            append(score(lastPt.value, 2))
                        }
                    }
                    Caption(rangeHint, color = JournalMuted)
                }
            }
        }
    }
}

/**
 * Builds a single continuous Fritsch–Carlson monotone cubic Hermite spline path that never
 * overshoots local extrema or leaves `[minY, maxY]`, visually extended horizontally to
 * `[bounds.leftX, bounds.rightX]` at the first and last known values without adding fake points.
 */
private fun buildExtendedDynamicsPath(
    points: List<Offset>,
    bounds: DynamicsLineBounds,
    minY: Float,
    maxY: Float
): Path {
    val path = Path()
    if (points.isEmpty()) return path
    val first = points.first()
    val last = points.last()
    path.moveTo(bounds.leftX, bounds.startY)
    if (bounds.hasLeftExtension) {
        path.lineTo(first.x, first.y)
    }
    if (points.size >= 2) {
        val segments = computeMonotoneCubicControls(
            points = points,
            minY = minY,
            maxY = maxY,
            zeroStartTangent = bounds.hasLeftExtension,
            zeroEndTangent = bounds.hasRightExtension
        )
        segments.forEach { seg ->
            if (seg.isLinear) {
                path.lineTo(seg.p1.x, seg.p1.y)
            } else {
                path.cubicTo(seg.c1.x, seg.c1.y, seg.c2.x, seg.c2.y, seg.p1.x, seg.p1.y)
            }
        }
    }
    if (bounds.hasRightExtension) {
        path.lineTo(bounds.rightX, last.y)
    }
    return path
}

@Composable
internal fun JournalFinalGrades(finals: List<PeriodFinalGradeEntity>, back: () -> Unit) {
    val groups = remember(finals) {
        finals.filter { it.displayValue != null }.groupBy { it.subjectId }
            .values.sortedBy { it.first().subjectName.lowercase(ru) }
    }
    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding()) {
        JournalTopBar("Итоговые оценки", back)
        FlowPage(itemSpacing = FlowSpace.compact) {
            if (groups.isEmpty()) item("no-finals") { JournalMessage("Итоговые оценки из дневника пока недоступны") }
            items(groups, key = { it.first().subjectId }) { grades ->
                JournalCard {
                    Text(grades.first().subjectName, color = JournalText, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    grades.sortedWith(compareBy<PeriodFinalGradeEntity> { it.periodKind == "YEAR" }
                        .thenBy { it.startEpochDay }.thenBy { it.periodName }).forEach { grade ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                grade.periodName,
                                Modifier.weight(1f),
                                color = JournalMuted,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            FinalGradeBadge(grade, visualSize = 34.dp)
                        }
                    }
                }
            }
        }
    }
}

