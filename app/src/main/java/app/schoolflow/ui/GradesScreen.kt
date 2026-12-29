package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.copyText
import app.schoolflow.data.*
import app.schoolflow.domain.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter

enum class SubjectSortOrder(val wireKey: String, val label: String) {
    DEFAULT("default", "По умолчанию"),
    AVG_DESC("avg_desc", "Средний балл ↓"),
    AVG_ASC("avg_asc", "Средний балл ↑");

    companion object {
        fun fromWire(raw: String?): SubjectSortOrder =
            entries.firstOrNull { it.wireKey == raw } ?: DEFAULT
    }
}

private data class SubjectListEntry(
    val group: JournalSubjectGroup,
    val marks: List<GradeEntity>,
    val official: PeriodFinalGradeEntity?,
    val stats: JournalStats
)

@Composable
internal fun GradesScreen(
    data: SchoolData,
    today: LocalDate,
    weighted: Boolean,
    periodFinalGrades: List<PeriodFinalGradeEntity>,
    openSubjectDetail: (String, String?) -> Unit,
    openGrade: (String) -> Unit,
    openFinalGrades: () -> Unit,
    openClassRating: () -> Unit = {},
    showClassRating: Boolean = false,
    openWorkbooks: () -> Unit = {},
    showWorkbooks: Boolean = false,
    openOlympiads: () -> Unit = {},
    showOlympiads: Boolean = false,
    profiles: List<DiaryAccountEntity>,
    profileId: String?,
    selectProfile: (String) -> Unit,
    refresh: (() -> Unit)?
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("schoolflow_journal", 0) }
    var byDate by rememberSaveable { mutableStateOf(prefs.getBoolean("by_date", true)) }
    var sortOrderWire by rememberSaveable { mutableStateOf(prefs.getString("subject_sort", SubjectSortOrder.DEFAULT.wireKey) ?: SubjectSortOrder.DEFAULT.wireKey) }
    val sortOrder = SubjectSortOrder.fromWire(sortOrderWire)
    var mondayDay by rememberSaveable { mutableStateOf<Long?>(null) }
    val periodPreferenceKey = "period_${profileId.orEmpty()}"
    var selectedPeriodId by remember(prefs, periodPreferenceKey) {
        mutableStateOf(prefs.getString(periodPreferenceKey, null))
    }
    var showActions by remember { mutableStateOf(false) }
    var showPeriods by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    val dateScroll = rememberLazyListState()
    val subjectScroll = rememberLazyListState()
    val c = LocalFlow.current
    val haptics = LocalHaptics.current

    val currentWeek = today.weekSpan().start
    val monday = mondayDay?.dateOrNull() ?: currentWeek
    val isDiaryBacked = data.journalLinks.isNotEmpty() || data.config.academicSystem != null || profileId != null
    val periods = remember(data.periods, data.years, data.config.academicSystem, today) {
        data.orderedAcademicPeriods(today).filter { it.startDay <= it.endDay && it.startDay in schoolDateRange && it.endDay in schoolDateRange }
    }
    val period = remember(periods, selectedPeriodId, data.years, data.config.academicSystem, today) {
        periods.firstOrNull { it.id == selectedPeriodId }
            ?: data.currentAcademicPeriod(today)?.takeIf { it in periods }
    }
    LaunchedEffect(periods, selectedPeriodId, period?.id, periodPreferenceKey) {
        if (periods.isNotEmpty() && selectedPeriodId != null && periods.none { it.id == selectedPeriodId }) {
            val fallbackId = period?.id
            selectedPeriodId = fallbackId
            val editor = prefs.edit()
            if (fallbackId != null) editor.putString(periodPreferenceKey, fallbackId)
            else editor.remove(periodPreferenceKey)
            editor.apply()
        }
    }
    val periodsLoading = (periods.isEmpty() && isDiaryBacked && data.grades.isNotEmpty()) ||
        (periods.isNotEmpty() && period == null)
    val periodRows = remember(data.grades, data.periods, period, isDiaryBacked) {
        val scoped = when {
            period != null -> data.gradesForPeriod(period)
            isDiaryBacked -> emptyList()
            else -> data.grades
        }
        scoped.groupBy { it.subjectId }
    }
    val finals = remember(periodFinalGrades) { periodFinalGrades.groupBy { it.subjectId } }
    val subjects = remember(data.subjects, data.grades, periodFinalGrades, data.journalLinks, profileId) {
        journalSubjectGroups(data.subjects, data.grades, periodFinalGrades, data.journalLinks, profileId)
    }
    val sortedSubjects = remember(subjects, periodRows, finals, period, periods, data.config.thresholds, weighted, sortOrder) {
        val entries = subjects.map { subject ->
            val marks = subject.memberIds.flatMap { periodRows[it].orEmpty() }
            val official = period?.let { p ->
                val matches = subject.memberIds.mapNotNull { sid ->
                    findFinalGradeForPeriod(finals[sid].orEmpty(), sid, p, periods.indexOf(p))
                }
                matches.singleOrNull() ?: matches.filter { it.weightedAverage != null }.distinctBy { it.weightedAverage }.singleOrNull()
            }
            val stats = journalStats(marks, official, data.config.thresholds, weighted)
            SubjectListEntry(subject, marks, official, stats)
        }
        when (sortOrder) {
            SubjectSortOrder.DEFAULT -> entries
            SubjectSortOrder.AVG_DESC -> entries.sortedWith(
                compareBy<SubjectListEntry> { it.stats.mean == null }
                    .thenByDescending { it.stats.mean ?: Double.NEGATIVE_INFINITY }
                    .thenBy { it.group.displayName.trim().lowercase(ru).replace('ё', 'е') }
            )
            SubjectSortOrder.AVG_ASC -> entries.sortedWith(
                compareBy<SubjectListEntry> { it.stats.mean == null }
                    .thenBy { it.stats.mean ?: Double.POSITIVE_INFINITY }
                    .thenBy { it.group.displayName.trim().lowercase(ru).replace('ё', 'е') }
            )
        }
    }
    val dateRows = remember(data.grades, monday) {
        data.grades.filter { it.hasKnownDate && it.epochDay in monday.toEpochDay()..monday.plusDays(6).toEpochDay() }
            .sortedWith(journalGradeOrder).groupBy { it.epochDay }
    }
    val undated = remember(data.grades) { data.grades.filterNot { it.hasKnownDate } }

    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        FlowPage(
            modifier = Modifier.weight(1f),
            listState = if (byDate) dateScroll else subjectScroll,
            topPadding = FlowSpace.small, itemSpacing = FlowSpace.small
        ) {
            item("journal-header") {
                FlowTitle(copyText(R.string.copy_otsenki)) {
                    Box {
                        if (refresh != null || profiles.size > 1) {
                            ActionIcon(Glyph.MORE_VERT, "Действия") { showActions = true }
                        }
                        DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                            if (refresh != null) {
                                DropdownMenuItem(text = { Text("Обновить оценки") }, onClick = {
                                    showActions = false
                                    refresh()
                                })
                            }
                            if (profiles.size > 1) profiles.forEach { profile ->
                                DropdownMenuItem(
                                    text = { Text(profile.displayName, color = if (profile.id == profileId) c.accent else c.text) },
                                    onClick = { showActions = false; selectProfile(profile.id) }
                                )
                            }
                        }
                    }
                }
            }
            item("final-grades") { JournalLink("Итоговые оценки", Glyph.CHECK, openFinalGrades) }
            if (showClassRating) {
                item("class-rating") { JournalLink("Рейтинг класса", Glyph.CHART, openClassRating) }
            }
            if (showWorkbooks) {
                item("workbooks") { JournalLink("Электронные тетради", Glyph.NOTEBOOK, openWorkbooks) }
            }
            if (showOlympiads) {
                item("olympiads") { JournalLink("Олимпиады", Glyph.FLAG, openOlympiads) }
            }
            if (byDate) {
                item("week") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ActionIcon(Glyph.BACK, "Предыдущая неделя") { mondayDay = monday.minusWeeks(1).toEpochDay() }
                            val year = if (monday.year != currentWeek.year) " ${monday.year}" else ""
                            Text(
                                "${dateShort(monday)} – ${dateShort(monday.plusDays(6))}$year",
                                Modifier.weight(1f), color = JournalText,
                                style = MaterialTheme.typography.labelLarge,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                            ActionIcon(Glyph.NEXT, "Следующая неделя") { mondayDay = monday.plusWeeks(1).toEpochDay() }
                        }
                        JournalPill("Сегодня") { mondayDay = null }
                    }
                }
                if (dateRows.isEmpty()) item("week-empty") {
                    Text(
                        "Оценок нет",
                        Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        color = JournalMuted,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
                dateRows.forEach { (day, rows) ->
                    val date = LocalDate.ofEpochDay(day)
                    item("date-$day") {
                        JournalDayCard(
                            date.format(DateTimeFormatter.ofPattern("d MMMM", ru)),
                            date.format(DateTimeFormatter.ofPattern("EEEE", ru)), data, rows
                        ) { openGrade(it.id) }
                    }
                }
                if (undated.isNotEmpty() && monday == currentWeek) {
                    item("undated") { JournalDayCard(copyText(R.string.journal_no_date), null, data, undated) { openGrade(it.id) } }
                }
            } else {
                item("period-filter") {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                        if (period != null) {
                            if (periods.size > 1) {
                                Box {
                                    JournalPill(period.name) { showPeriods = true }
                                    DropdownMenu(expanded = showPeriods, onDismissRequest = { showPeriods = false }) {
                                        periods.forEach { entry ->
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        entry.name,
                                                        color = if (entry.id == period.id) c.accent else c.text
                                                    )
                                                },
                                                onClick = {
                                                    if (selectedPeriodId != entry.id) {
                                                        selectedPeriodId = entry.id
                                                        prefs.edit().putString(periodPreferenceKey, entry.id).apply()
                                                    }
                                                    showPeriods = false
                                                }
                                            )
                                        }
                                    }
                                }
                            } else {
                                JournalPill(period.name) {}
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Box {
                            val sortChipLabel = when (sortOrder) {
                                SubjectSortOrder.DEFAULT -> "Сортировка"
                                SubjectSortOrder.AVG_DESC -> "Балл ↓"
                                SubjectSortOrder.AVG_ASC -> "Балл ↑"
                            }
                            JournalPill(sortChipLabel) { showSortMenu = true }
                            DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                                SubjectSortOrder.entries.forEach { order ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                order.label,
                                                color = if (order == sortOrder) c.accent else c.text
                                            )
                                        },
                                        onClick = {
                                            haptics.select()
                                            sortOrderWire = order.wireKey
                                            prefs.edit().putString("subject_sort", order.wireKey).apply()
                                            showSortMenu = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                        period?.let { active ->
                            val start = active.startDay.dateOrNull()
                            val end = active.endDay.dateOrNull()
                            if (start != null && end != null) {
                                Caption("${dateShort(start)} – ${dateShort(end)}", Modifier.padding(top = 6.dp, start = 4.dp))
                            }
                        }
                    }
                }
                if (periodsLoading) {
                    item("periods-loading") {
                        Box(
                            Modifier.fillMaxWidth().padding(vertical = 32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp, color = c.accent)
                        }
                    }
                } else {
                    if (sortedSubjects.isEmpty()) item("subject-empty") { JournalMessage("Предметы появятся после синхронизации дневника") }
                    items(sortedSubjects, key = { "subject-${period?.id.orEmpty()}-${it.group.primaryId}" }) { entry ->
                        JournalSubjectRow(data.subject(entry.group.primaryId), entry.group.displayName, entry.stats) {
                            openSubjectDetail(entry.group.primaryId, period?.id)
                        }
                    }
                }
            }
        }
        JournalSegments(
            if (byDate) 0 else 1, copyText(R.string.journal_by_date), copyText(R.string.journal_by_subject),
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            haptics.tap()
            byDate = it == 0
            prefs.edit().putBoolean("by_date", byDate).apply()
        }
    }
}

@Composable
private fun JournalDayCard(title: String, weekday: String?, data: SchoolData, grades: List<GradeEntity>, inspect: (GradeEntity) -> Unit) {
    JournalPanel {
        Text(title, color = JournalText, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
        weekday?.let { Text(it, color = JournalMuted, style = MaterialTheme.typography.bodySmall) }
        Spacer(Modifier.height(6.dp))
        grades.forEachIndexed { index, grade ->
            key(grade.id) {
                if (index > 0) FlowDivider()
                Row(
                    Modifier.fillMaxWidth().journalClick { inspect(grade) }.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    JournalMark(grade)
                    Column(Modifier.weight(1f)) {
                        Text(data.subject(grade.subjectId)?.name ?: copyText(R.string.copy_predmet), color = JournalText,
                            style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        journalWorkLabel(grade, data)?.let { Text(it, color = JournalMuted, style = MaterialTheme.typography.bodySmall) }
                    }
                    FlowIcon(Glyph.NEXT, JournalMuted, Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun JournalSubjectRow(subject: SubjectEntity?, name: String, stats: JournalStats, open: () -> Unit) {
    JournalPanel(open = open) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            subject?.let { JournalSubjectMark(it, size = 28.dp) }
            Text(name, Modifier.weight(1f), color = JournalText, style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            JournalAverage(stats, showChange = true)
        }
        JournalProgress(stats)
    }
}

internal fun rangeName(kind: RangeKind) = when (kind) {
    RangeKind.TODAY -> copyText(R.string.copy_segodnya)
    RangeKind.WEEK -> copyText(R.string.copy_nedelya_2)
    RangeKind.MONTH -> copyText(R.string.copy_mesyats)
    RangeKind.QUARTER -> copyText(R.string.copy_chetvert)
    RangeKind.TRIMESTER -> "Триместр"
    RangeKind.HALF -> copyText(R.string.copy_polugodie)
    RangeKind.YEAR -> copyText(R.string.copy_uchebnyy_god)
    RangeKind.CUSTOM -> copyText(R.string.copy_svoy_period)
}
