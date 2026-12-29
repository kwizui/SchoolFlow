package app.schoolflow.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.ai.AiViewModel
import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.domain.GradeForecast
import app.schoolflow.domain.calculateGradeForecast
import app.schoolflow.diary.curriculumSubjectLink
import app.schoolflow.domain.isKnownDiarySubjectName
import app.schoolflow.domain.isGradesExcludedNonAttestedName
import app.schoolflow.domain.isMandatoryNonAttestedName
import app.schoolflow.domain.journalSubjectIds
import app.schoolflow.domain.average
import app.schoolflow.domain.dateOrNull
import app.schoolflow.domain.resolvePeriodForDate
import app.schoolflow.domain.trend
import java.math.BigInteger

internal val JournalBackground: Color @Composable get() = LocalFlow.current.background
internal val JournalText: Color @Composable get() = LocalFlow.current.text
internal val JournalMuted: Color @Composable get() = LocalFlow.current.secondary
internal val JournalBlue: Color @Composable get() = LocalFlow.current.accent
internal val journalGradeOrder = compareByDescending<GradeEntity> { it.hasKnownDate }
    .thenByDescending { it.epochDay }.thenByDescending { it.createdAt }.thenBy { it.id }

internal data class JournalStats(val mean: Double?, val target: Int?, val forecast: GradeForecast?, val change: Double? = null)

internal fun journalStats(
    grades: List<GradeEntity>,
    official: PeriodFinalGradeEntity?,
    thresholds: List<Double>,
    weighted: Boolean
): JournalStats {
    val serverMean = official?.weightedAverage?.takeIf { it.isFinite() && it in 1.0..5.0 }
    val localMean = average(grades, weighted)
    val mean = serverMean ?: localMean
    if (mean == null || mean !in 1.0..5.0) return JournalStats(null, null, null)
    val next = thresholds.withIndex().firstOrNull { (_, threshold) -> threshold in 1.0..5.0 && threshold > mean }
    val target = next?.index?.plus(2) ?: thresholds.size + 1
    val reliable = localMean != null && (serverMean == null || kotlin.math.abs(serverMean - localMean) < .02)
    val forecast = when {
        !reliable -> null
        next == null -> GradeForecast.Reached(thresholds.lastOrNull() ?: mean, mean)
        else -> {
            // Keep target achievement consistent with the displayed `mean` (e.g. never show "Цель достигнута" for 4.49).
            val computed = calculateGradeForecast(grades, weighted, next.value, thresholds)
            if (computed is GradeForecast.Reached && mean < next.value) null else computed
        }
    }
    val recent = if (reliable) trend(grades.filter { it.weight.isFinite() && it.weight > 0 }, weighted).takeLast(2) else emptyList()
    val change = if (recent.size == 2) (recent.last() - recent.first()).takeIf { kotlin.math.abs(it) >= .02 } else null
    return JournalStats(mean, target, forecast, change)
}

@Composable
internal fun Modifier.journalClick(onClick: () -> Unit): Modifier {
    val haptics = LocalHaptics.current
    return springClickable(role = Role.Button) {
        haptics.openElement()
        onClick()
    }
}

@Composable
internal fun JournalCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalFlow.current
    Column(
        modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .border(0.75.dp, c.line, FlowShape.card)
            .then(if (onClick == null) Modifier else Modifier.journalClick(onClick))
            .padding(horizontal = FlowSpace.gutter, vertical = FlowSpace.compact),
        verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny),
        content = content
    )
}

@Composable
internal fun JournalMessage(message: String) {
    JournalCard { Text(message, color = JournalMuted, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
internal fun JournalLink(label: String, icon: Glyph, open: () -> Unit) {
    JournalCard(onClick = open) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            JournalIcon(icon)
            Text(label, Modifier.weight(1f), color = JournalText, style = MaterialTheme.typography.titleSmall)
            FlowIcon(Glyph.NEXT, JournalMuted, Modifier.size(16.dp))
        }
    }
}

@Composable
internal fun JournalIcon(icon: Glyph) {
    FlowIcon(icon, JournalBlue, Modifier.size(22.dp))
}

@Composable
internal fun JournalPill(label: String, outlined: Boolean = false, onClick: () -> Unit) {
    val c = LocalFlow.current
    Box(
        Modifier
            .heightIn(min = 38.dp)
            .clip(FlowShape.control)
            .background(if (outlined) c.raised else c.surface)
            .journalClick(onClick)
            .padding(horizontal = FlowSpace.compact, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = JournalBlue, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun JournalSegments(
    selected: Int,
    first: String,
    second: String,
    modifier: Modifier = Modifier,
    onSelect: (Int) -> Unit
) {
    UnifiedSlidingSegmentedControl(
        segments = listOf(0, 1),
        selected = selected,
        onSelect = onSelect,
        modifier = modifier,
        hapticFeedback = false
    ) { index, _ ->
        SegmentLabel(if (index == 0) first else second)
    }
}

@Composable
internal fun JournalPeriodLabel(period: AcademicPeriodEntity?) {
    Text(period?.name ?: "Учебный период недоступен", color = JournalMuted, style = MaterialTheme.typography.bodySmall)
    val start = period?.startDay?.dateOrNull()
    val end = period?.endDay?.dateOrNull()
    if (start != null && end != null) {
        Text("${dateShort(start)} – ${dateShort(end)}", color = JournalMuted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun JournalAverage(stats: JournalStats, showChange: Boolean = false) {
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (stats.mean != null) {
            AverageScoreBadge(stats.mean)
            if (showChange) stats.change?.let { change ->
                val c = LocalFlow.current
                val deltaColor = if (change > 0) c.green else c.red
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    FlowIcon(if (change > 0) Glyph.UP else Glyph.DOWN, deltaColor, Modifier.size(11.dp))
                    Caption((if (change > 0) "+" else "−") + score(kotlin.math.abs(change)), color = deltaColor)
                }
            }
        } else {
            AverageScoreBadge(null)
        }
    }
}

private fun gradeCount(count: BigInteger, forms: List<String>): String {
    val last100 = count.mod(100.toBigInteger()).toInt()
    val word = when {
        last100 in 11..14 -> forms[2]
        last100 % 10 == 1 -> forms[0]
        last100 % 10 in 2..4 -> forms[1]
        else -> forms[2]
    }
    return "$count $word"
}

private fun fives(count: BigInteger) = gradeCount(count, listOf("пятёрку", "пятёрки", "пятёрок"))
private fun compactJournalForecast(stats: JournalStats): String? =
    when (val forecast = stats.forecast) {
        is GradeForecast.Reached -> "Цель достигнута"
        is GradeForecast.Achievable -> forecast.plans.firstOrNull { it.fours.signum() == 0 }?.let {
            "До ${stats.target} нужно получить ещё ${fives(it.fives)}"
        }
        is GradeForecast.Impossible -> "Цель ${stats.target} недостижима за счёт новых оценок"
        null -> null
    }

@Composable
internal fun JournalProgress(stats: JournalStats) {
    val mean = stats.mean ?: return
    val goal = stats.forecast?.target ?: 5.0
    val fraction = ((mean - 1) / (goal - 1).coerceAtLeast(1.0)).toFloat().coerceIn(0f, 1f)
    val progress by animateFloatAsState(fraction, if (LocalSchoolConfig.current.animations) tween(180) else snap(),
        label = "Прогресс среднего балла")
    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(2.dp),
        color = LocalFlow.current.text, trackColor = LocalFlow.current.line, gapSize = 0.dp, drawStopIndicator = {})
    compactJournalForecast(stats)?.let { Text(it, color = JournalMuted, style = MaterialTheme.typography.bodySmall) }
}

@Composable
internal fun JournalMark(grade: GradeEntity) {
    GradeBadge(
        grade = grade,
        visualSize = 44.dp,
        fontSizeSp = 19,
        cornerRadius = 8.dp,
        showWeight = true
    )
}

@Composable
internal fun JournalGradeCell(grade: GradeEntity, modifier: Modifier, onClick: () -> Unit) {
    GradeBadge(
        grade = grade,
        modifier = modifier,
        visualSize = 48.dp,
        fontSizeSp = 20,
        cornerRadius = 12.dp,
        showWeight = true,
        fillMaxParent = true,
        onClick = onClick
    )
}

internal fun journalWorkLabel(grade: GradeEntity, data: SchoolData): String? =
    grade.workLabel?.takeIf { it.isNotBlank() } ?: data.gradeTypes.firstOrNull { it.id == grade.typeId }
        ?.let { typeName(it, data.config.sessionKind) }

@Composable
internal fun JournalPanel(open: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalFlow.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .border(0.75.dp, c.line, FlowShape.card)
            .then(if (open == null) Modifier else Modifier.journalClick(open))
            .padding(FlowSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(FlowSpace.small),
        content = content
    )
}

@Composable
internal fun JournalTopBar(title: String, back: () -> Unit, actions: @Composable () -> Unit = {}) {
    Box(Modifier.fillMaxWidth().heightIn(min = FlowSpace.row), contentAlignment = Alignment.Center) {
        Box(Modifier.align(Alignment.CenterStart)) { ActionIcon(Glyph.BACK, copyText(R.string.copy_nazad), onClick = back) }
        Text(title, Modifier.padding(horizontal = 64.dp), style = MaterialTheme.typography.titleMedium, color = JournalText)
        Box(Modifier.align(Alignment.CenterEnd)) { actions() }
    }
}

internal fun GradeEntity.journalPeriod(data: SchoolData): AcademicPeriodEntity? =
    periodId?.let(data::period) ?: knownDate()?.let { date ->
        data.resolvePeriodForDate(date.toEpochDay())
    }

@Composable
internal fun JournalScope(
    data: SchoolData,
    aiVm: AiViewModel,
    ownerKey: String,
    requestedProfileId: String?,
    content: @Composable (SchoolData, List<PeriodFinalGradeEntity>, List<DiaryAccountEntity>, String?) -> Unit
) {
    val diary by aiVm.diaryState.collectAsStateWithLifecycle()
    SchoolTheme(data.config, applySystemBars = false) {
        val currentLinks = data.journalLinks
        if (diary.ownerKey != ownerKey) {
            Box(Modifier.fillMaxSize().background(JournalBackground), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp))
            }
        } else {
            val profiles = remember(diary.accounts) {
                diary.accounts.filter { it.active }.sortedWith(compareBy({ it.createdAt }, { it.id }))
            }
            val profileId = profiles.firstOrNull { it.id == requestedProfileId }?.id ?: profiles.firstOrNull()?.id
            val profileFinals = remember(data.journalFinalGrades, profileId, ownerKey) {
                data.journalFinalGrades.filter { it.ownerKey == ownerKey && it.accountId == profileId }
            }
            val visibleData = remember(data, currentLinks, profileId, ownerKey, profileFinals) {
                val visible = currentLinks.filter { it.ownerKey == ownerKey && it.accountId == profileId }
                    .groupBy { it.entityType }.mapValues { (_, rows) -> rows.mapTo(hashSetOf()) { it.localEntityId } }
                val all = currentLinks.groupBy { it.entityType }.mapValues { (_, rows) -> rows.mapTo(hashSetOf()) { it.localEntityId } }
                fun allows(type: String, id: String): Boolean =
                    id !in all[type].orEmpty() || id in visible[type].orEmpty()
                val grades = data.grades.filter { allows("grade", it.id) }
                val profileSubjects = grades.mapTo(hashSetOf()) { it.subjectId }
                profileFinals.mapTo(profileSubjects) { it.subjectId }
                val allowedSubjects = data.subjects.filter {
                    it.id !in data.hiddenDiarySubjectIds && (it.id in profileSubjects || allows("subject", it.id))
                }
                val mandatoryCourseIds = allowedSubjects.filter {
                    isMandatoryNonAttestedName(it.name) || isGradesExcludedNonAttestedName(it.name)
                }.mapTo(hashSetOf()) { it.id }
                val confirmedRegular = data.lessons.filter {
                    it.diaryActivityKind == "regular" && it.subjectId !in mandatoryCourseIds && allows("lesson", it.id)
                }.mapTo(hashSetOf()) { it.subjectId }
                confirmedRegular += visible[curriculumSubjectLink].orEmpty() - mandatoryCourseIds
                val namedSubjects = allowedSubjects.filter { isKnownDiarySubjectName(it.name) }
                val included = journalSubjectIds(namedSubjects, grades, profileFinals, confirmedRegular)
                val unnamed = allowedSubjects.filterNot { isKnownDiarySubjectName(it.name) }.mapTo(hashSetOf()) { it.id }
                data.copy(
                    grades = grades.filter { it.diaryActivityKind != "extra" && (it.subjectId in included || it.subjectId in unnamed) },
                    periods = data.periods.filter { allows("academic_period", it.id) },
                    subjects = allowedSubjects.filter { it.id in included }
                )
            }
            val finals = remember(profileFinals, visibleData.subjects) {
                val visibleIds = visibleData.subjects.mapTo(hashSetOf()) { it.id }
                profileFinals.filter { it.subjectId in visibleIds }
            }
            content(visibleData, finals, profiles, profileId)
        }
    }
}
