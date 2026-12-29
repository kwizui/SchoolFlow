package app.schoolflow.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.copyText
import app.schoolflow.data.*
import app.schoolflow.diary.CachedMeshAttachment
import app.schoolflow.diary.isMeshHomeworkAttachment
import app.schoolflow.diary.isMeshHomeworkResource
import app.schoolflow.digital.DigitalAssignmentModeSheet
import app.schoolflow.digital.DigitalAssignmentSummary
import app.schoolflow.digital.DigitalExecutionMode
import app.schoolflow.digital.DigitalQuestionAvailability
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.domain.CalendarDayKind
import app.schoolflow.domain.classifyCalendarDay
import app.schoolflow.domain.homeworkEmptyCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import app.schoolflow.domain.meshHomeworkBody
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@Serializable
data class HomeworkRequest(
    val subjectId: String? = null,
    val editing: HomeworkEntity? = null,
    val defaultDueDay: Long? = null
)

/**
 * Completion-independent deterministic homework order.
 * Toggling `done` / `status` must never move a task in the list.
 */
internal val stableHomeworkOrder: Comparator<HomeworkEntity> =
    compareBy<HomeworkEntity> { it.createdAt }.thenBy { it.id }

internal val stableHomeworkSearchOrder: Comparator<HomeworkEntity> =
    compareBy<HomeworkEntity> { it.dueDay }.thenBy { it.createdAt }.thenBy { it.id }

private const val HOMEWORK_PAGER_HALF_RANGE = 365
private const val HOMEWORK_PAGER_COUNT = HOMEWORK_PAGER_HALF_RANGE * 2 + 1
private val homeworkDayMonthFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM", ru)
private val homeworkDayMonthYearFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", ru)
private val homeworkWeekdayFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE", ru)

private fun homeworkDayHeaderTitle(date: LocalDate, today: LocalDate): String {
    val delta = date.toEpochDay() - today.toEpochDay()
    return when (delta) {
        0L -> copyText(R.string.copy_segodnya)
        1L -> copyText(R.string.copy_zavtra)
        2L -> "Послезавтра"
        -1L -> "Вчера"
        -2L -> "Позавчера"
        else -> {
            val fmt = if (date.year == today.year) homeworkDayMonthFmt else homeworkDayMonthYearFmt
            date.format(fmt)
        }
    }
}

private fun homeworkDayHeaderSubtitle(date: LocalDate, today: LocalDate): String {
    val delta = date.toEpochDay() - today.toEpochDay()
    val weekday = date.format(homeworkWeekdayFmt).replaceFirstChar { it.titlecase(ru) }
    return if (delta in -2L..2L) {
        val fmt = if (date.year == today.year) homeworkDayMonthFmt else homeworkDayMonthYearFmt
        "${date.format(fmt)} · $weekday"
    } else {
        weekday
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeworkScreen(
    data: SchoolData,
    today: LocalDate,
    vm: SchoolViewModel,
    openImportHomework: () -> Unit = {},
    studyMaterials: List<StudyMaterialEntity> = emptyList(),
    loadedDiaryDays: Set<Long>? = null,
    loadAttachment: suspend (String) -> CachedMeshAttachment = { throw java.io.IOException() },
    readOnlyIds: Set<String> = emptySet(),
    meshReadOnly: Boolean = false,
    digitalSummariesByTask: Map<String, List<DigitalAssignmentSummary>> = emptyMap(),
    minimizedDigitalSessions: List<app.schoolflow.digital.DigitalAssignmentSession> = emptyList(),
    allDigitalSessions: Map<String, app.schoolflow.digital.DigitalAssignmentSession> = emptyMap(),
    onClassifyMaterials: ((List<StudyMaterialEntity>) -> Unit)? = null,
    lastDelayDurationSeconds: Int = 0,
    onResumeMinimizedSession: ((app.schoolflow.digital.DigitalAssignmentSession) -> Unit)? = null,
    onOpenDigitalAssignmentWithDelay: ((HomeworkEntity, DigitalAssignmentSummary, DigitalExecutionMode, Int) -> Unit)? = null,
    onOpenDigitalAssignment: ((HomeworkEntity, DigitalAssignmentSummary, DigitalExecutionMode) -> Unit)? = null,
    edit: (HomeworkRequest) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val animate = LocalSchoolConfig.current.animations

    var query by rememberSaveable { mutableStateOf("") }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var showDatePicker by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<HomeworkEntity?>(null) }
    var inspecting by remember { mutableStateOf<HomeworkEntity?>(null) }
    var previewPhoto by remember { mutableStateOf<String?>(null) }
    var pendingDigitalPick by remember { mutableStateOf<Pair<HomeworkEntity, DigitalAssignmentSummary>?>(null) }

    val todayEpoch = today.toEpochDay()
    val pagerState = rememberPagerState(
        initialPage = HOMEWORK_PAGER_HALF_RANGE,
        pageCount = { HOMEWORK_PAGER_COUNT }
    )
    val currentDate = remember(todayEpoch, pagerState.currentPage) {
        LocalDate.ofEpochDay(todayEpoch + (pagerState.currentPage - HOMEWORK_PAGER_HALF_RANGE).toLong())
    }
    val currentEpochDay = currentDate.toEpochDay()

    // Tactile feedback on every settled horizontal day swipe
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .drop(1)
            .collect { haptics.daySwitch() }
    }

    // Pre-index homework strictly by due date (never publication date) for zero-flicker O(1) page lookup.
    // Completion state MUST NEVER affect list order — toggling a checkbox keeps the item in place.
    val homeworkByDay = remember(data.homework) {
        data.homework
            .filterNot { it.archived }
            .groupBy { it.dueDay }
            .mapValues { (_, list) ->
                list.sortedWith(stableHomeworkOrder)
            }
    }

    val resourcesByTask = remember(studyMaterials) {
        studyMaterials.filter { it.isMeshHomeworkResource() }.groupBy { it.homeworkId }
    }

    // Automatic silent background classification for potential CDZ materials on the visible day
    // (zero manual «Проверить» button, zero per-recomposition calls, honors coordinator cache).
    val visibleDayPotentialCdz = remember(homeworkByDay, resourcesByTask, currentEpochDay) {
        homeworkByDay[currentEpochDay].orEmpty()
            .flatMap { resourcesByTask[it.id].orEmpty() }
            .filter { app.schoolflow.digital.DigitalAssignmentMapper.isDigitalMaterial(it) }
            .distinctBy { app.schoolflow.digital.engine.CdzContentClassifier.canonicalKey(it) }
    }
    val visibleDayClassifyKey = remember(visibleDayPotentialCdz) {
        visibleDayPotentialCdz.map { app.schoolflow.digital.engine.CdzContentClassifier.fingerprint(it) }.sorted().joinToString(",")
    }
    LaunchedEffect(currentEpochDay, visibleDayClassifyKey, onClassifyMaterials != null) {
        if (onClassifyMaterials != null && visibleDayPotentialCdz.isNotEmpty()) {
            onClassifyMaterials(visibleDayPotentialCdz)
        }
    }

    val openConfirmedDigital: (HomeworkEntity, DigitalAssignmentSummary) -> Unit = { row, summary ->
        val existing = allDigitalSessions[summary.assignmentId]
        if (existing?.hasUnfinishedSession(summary.officialCompleted) == true) {
            // Reopen existing unfinished session immediately — skip mode selector sheet!
            if (onResumeMinimizedSession != null) {
                onResumeMinimizedSession(existing)
            } else {
                onOpenDigitalAssignment?.invoke(row, summary, existing.progress.mode)
            }
        } else if (summary.canLaunchPassage) {
            pendingDigitalPick = row to summary
        } else if (app.schoolflow.digital.DigitalAssignmentMapper.isHomeworkActionableDigital(summary)) {
            onOpenDigitalAssignment?.invoke(row, summary, app.schoolflow.digital.DigitalExecutionMode.SOLO)
        }
    }

    val isSearching = query.isNotBlank()
    val searchResults = remember(data.homework, data.subjects, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) emptyList()
        else data.homework
            .filterNot { it.archived }
            .filter { task ->
                val subj = data.subject(task.subjectId)?.name.orEmpty().lowercase()
                val hay = "${task.displayTitle} ${task.displayDescription} ${task.notes} $subj".lowercase()
                q in hay
            }
            .sortedWith(stableHomeworkSearchOrder)
    }
    val visibleSearchPotentialCdz = remember(isSearching, searchResults, resourcesByTask) {
        if (!isSearching) emptyList()
        else searchResults.take(30)
            .flatMap { resourcesByTask[it.id].orEmpty() }
            .filter { app.schoolflow.digital.DigitalAssignmentMapper.isDigitalMaterial(it) }
            .distinctBy { app.schoolflow.digital.engine.CdzContentClassifier.canonicalKey(it) }
    }
    val searchClassifyKey = remember(visibleSearchPotentialCdz) {
        visibleSearchPotentialCdz.map { app.schoolflow.digital.engine.CdzContentClassifier.fingerprint(it) }.sorted().joinToString(",")
    }
    LaunchedEffect(isSearching, searchClassifyKey, onClassifyMaterials != null) {
        if (isSearching && onClassifyMaterials != null && visibleSearchPotentialCdz.isNotEmpty()) {
            onClassifyMaterials(visibleSearchPotentialCdz)
        }
    }

    fun jumpToDate(target: LocalDate) {
        val offset = (target.toEpochDay() - todayEpoch)
            .coerceIn(-HOMEWORK_PAGER_HALF_RANGE.toLong(), HOMEWORK_PAGER_HALF_RANGE.toLong())
            .toInt()
        val targetPage = HOMEWORK_PAGER_HALF_RANGE + offset
        scope.launch {
            if (animate) pagerState.animateScrollToPage(targetPage)
            else pagerState.scrollToPage(targetPage)
        }
    }

    fun updateTask(updated: HomeworkEntity, notice: String? = null) {
        if (meshReadOnly || updated.id in readOnlyIds) return
        vm.editHomework(success = notice) { state ->
            state.copy(homework = state.homework.map { if (it.id == updated.id) updated else it })
        }
    }

    fun toggleDone(task: HomeworkEntity, checked: Boolean) {
        vm.toggleHomeworkDone(task.id, checked)
    }

    fun toggleSubtask(task: HomeworkEntity, subId: String) {
        val updatedSubs = task.decodedSubtasks().map { if (it.id == subId) it.copy(done = !it.done) else it }
        val allDone = updatedSubs.isNotEmpty() && updatedSubs.all { it.done }
        updateTask(
            task.copy(
                subtasksJson = Json.encodeToString(updatedSubs),
                status = if (allDone) TaskStatus.DONE else TaskStatus.NOT_STARTED,
                done = allDone,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
    ) {
        // Compact header with zero clutter (no "Все" tab, no active/overdue counter)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 720.dp)
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = FlowSpace.gutter)
                .padding(top = FlowSpace.compact, bottom = FlowSpace.small),
            verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
        ) {
            HomeworkHeaderBar(
                showSearch = showSearch,
                isSearching = isSearching,
                meshReadOnly = meshReadOnly,
                onToggleSearch = {
                    if (showSearch && query.isNotBlank()) {
                        query = ""
                    }
                    showSearch = !showSearch
                },
                onOpenImport = openImportHomework,
                onAddHomework = { edit(HomeworkRequest(defaultDueDay = currentEpochDay)) }
            )

            if (showSearch) {
                Field(
                    label = "Поиск заданий",
                    value = query,
                    onChange = { query = it }
                )
            }

            if (!isSearching) {
                // Day navigator showing exact date & weekday with prev/next arrows and tap-to-pick date
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
                ) {
                    ActionIcon(
                        glyph = Glyph.BACK,
                        label = "Предыдущий день",
                        enabled = pagerState.currentPage > 0
                    ) {
                        scope.launch {
                            val target = (pagerState.currentPage - 1).coerceAtLeast(0)
                            if (animate) pagerState.animateScrollToPage(target)
                            else pagerState.scrollToPage(target)
                        }
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(FlowShape.control)
                            .clickable(role = Role.Button) {
                                haptics.openElement()
                                showDatePicker = true
                            }
                            .padding(vertical = 4.dp, horizontal = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        Text(
                            text = homeworkDayHeaderTitle(currentDate, today),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = homeworkDayHeaderSubtitle(currentDate, today),
                            style = MaterialTheme.typography.bodySmall,
                            color = c.secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (pagerState.currentPage != HOMEWORK_PAGER_HALF_RANGE) {
                        TextButton(
                            onClick = {
                                haptics.select()
                                jumpToDate(today)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = copyText(R.string.copy_segodnya),
                                style = MaterialTheme.typography.labelLarge,
                                color = c.accent
                            )
                        }
                    }

                    ActionIcon(
                        glyph = Glyph.NEXT,
                        label = "Следующий день",
                        enabled = pagerState.currentPage < HOMEWORK_PAGER_COUNT - 1
                    ) {
                        scope.launch {
                            val target = (pagerState.currentPage + 1).coerceAtMost(HOMEWORK_PAGER_COUNT - 1)
                            if (animate) pagerState.animateScrollToPage(target)
                            else pagerState.scrollToPage(target)
                        }
                    }
                }
            }
        }

        if (isSearching) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .widthIn(max = 720.dp)
                    .align(Alignment.CenterHorizontally),
                contentPadding = PaddingValues(
                    start = FlowSpace.gutter,
                    end = FlowSpace.gutter,
                    top = FlowSpace.small,
                    bottom = 96.dp
                ),
                verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                if (searchResults.isEmpty()) {
                    item("search-empty") {
                        MinimalHomeworkEmptyState(
                            title = "Ничего не найдено",
                            subtitle = "Попробуйте изменить поисковый запрос."
                        )
                    }
                } else {
                    val grouped = searchResults.groupBy { it.dueDay }
                    grouped.forEach { (day, rows) ->
                        val d = LocalDate.ofEpochDay(day)
                        item("search-day-$day") {
                            val hdr = "${homeworkDayHeaderTitle(d, today)} · ${homeworkDayHeaderSubtitle(d, today)}"
                            Caption(hdr, modifier = Modifier.padding(top = 4.dp, bottom = 2.dp))
                        }
                        items(rows, key = { it.id }) { row ->
                            TaskCard(
                                task = row,
                                readOnly = meshReadOnly || row.id in readOnlyIds,
                                attachmentCount = resourcesByTask[row.id].orEmpty().count { it.isMeshHomeworkAttachment() },
                                subject = data.subject(row.subjectId),
                                digitalSummaries = digitalSummariesByTask[row.id].orEmpty(),
                                activeDigitalSessions = minimizedDigitalSessions.filter { s ->
                                    s.sessionActive && s.isMinimized && (
                                        s.cachedAssignment?.homeworkId == row.id ||
                                            digitalSummariesByTask[row.id].orEmpty().any { it.assignmentId == s.assignmentId }
                                        )
                                },
                                onOpenDigital = if (onOpenDigitalAssignment != null || onResumeMinimizedSession != null) {
                                    { summary -> openConfirmedDigital(row, summary) }
                                } else null,
                                onResumeDigitalSession = onResumeMinimizedSession,
                                onOpen = { inspecting = row },
                                onToggleDone = { toggleDone(row, it) },
                                onToggleSubtask = { toggleSubtask(row, it) },
                                onPreviewPhoto = { previewPhoto = it }
                            )
                        }
                    }
                }
            }
        } else {
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1,
                key = { page -> todayEpoch + (page - HOMEWORK_PAGER_HALF_RANGE).toLong() },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { page ->
                val pageEpoch = todayEpoch + (page - HOMEWORK_PAGER_HALF_RANGE).toLong()
                val pageDate = remember(pageEpoch) { LocalDate.ofEpochDay(pageEpoch) }
                val dayTasks = homeworkByDay[pageEpoch].orEmpty()
                val dayInfo = remember(data.holidays, data.overrides, data.config.studyDays, pageDate) {
                    data.classifyCalendarDay(pageDate)
                }

                if (dayTasks.isEmpty()) {
                    val emptyCopy = remember(dayInfo, today) { homeworkEmptyCopy(dayInfo, today) }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = FlowSpace.gutter)
                            .padding(bottom = 96.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        MinimalHomeworkEmptyState(
                            title = if (loadedDiaryDays != null && pageEpoch !in loadedDiaryDays)
                                "Данные о домашнем задании ещё не получены" else emptyCopy.title,
                            subtitle = emptyCopy.subtitle.takeIf { loadedDiaryDays == null || pageEpoch in loadedDiaryDays }
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 720.dp),
                        contentPadding = PaddingValues(
                            start = FlowSpace.gutter,
                            end = FlowSpace.gutter,
                            top = FlowSpace.tiny,
                            bottom = 96.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        // Subtle non-intrusive day-kind notice if homework IS assigned on a weekend/holiday/vacation
                        if (dayInfo.isNonStudyDay) {
                            item("day-kind-$pageEpoch") {
                                val notice = when (dayInfo.kind) {
                                    CalendarDayKind.VACATION ->
                                        dayInfo.label.ifBlank { "Каникулы" }
                                    CalendarDayKind.PUBLIC_HOLIDAY ->
                                        dayInfo.label.ifBlank { "Праздничный день" }
                                    CalendarDayKind.WEEKEND ->
                                        dayInfo.label.ifBlank { "Выходной день" }
                                    CalendarDayKind.STUDY_DAY -> ""
                                }
                                if (notice.isNotBlank()) {
                                    Caption(notice, color = c.secondary, modifier = Modifier.padding(horizontal = 2.dp))
                                }
                            }
                        }
                        items(dayTasks, key = { it.id }) { row ->
                            TaskCard(
                                task = row,
                                readOnly = meshReadOnly || row.id in readOnlyIds,
                                attachmentCount = resourcesByTask[row.id].orEmpty().count { it.isMeshHomeworkAttachment() },
                                subject = data.subject(row.subjectId),
                                digitalSummaries = digitalSummariesByTask[row.id].orEmpty(),
                                activeDigitalSessions = minimizedDigitalSessions.filter { s ->
                                    s.sessionActive && s.isMinimized && (
                                        s.cachedAssignment?.homeworkId == row.id ||
                                            digitalSummariesByTask[row.id].orEmpty().any { it.assignmentId == s.assignmentId }
                                        )
                                },
                                onOpenDigital = if (onOpenDigitalAssignment != null || onResumeMinimizedSession != null) {
                                    { summary -> openConfirmedDigital(row, summary) }
                                } else null,
                                onResumeDigitalSession = onResumeMinimizedSession,
                                onOpen = { inspecting = row },
                                onToggleDone = { toggleDone(row, it) },
                                onToggleSubtask = { toggleSubtask(row, it) },
                                onPreviewPhoto = { previewPhoto = it }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showDatePicker) {
        val colors = DatePickerDefaults.colors(containerColor = c.raised)
        val initialMillis = currentDate.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val state = rememberDatePickerState(initialSelectedDateMillis = initialMillis, yearRange = 1900..2200)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            colors = colors,
            shape = FlowShape.card,
            tonalElevation = 0.dp,
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { millis ->
                        val picked = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate()
                        jumpToDate(picked)
                    }
                    showDatePicker = false
                }) { Text(copyText(R.string.copy_vybrat)) }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text(copyText(R.string.copy_otmena)) }
            }
        ) {
            DatePicker(state, colors = colors)
        }
    }

    inspecting?.let { current ->
        val fresh = data.homework.firstOrNull { it.id == current.id } ?: current
        val itemReadOnly = meshReadOnly || fresh.id in readOnlyIds
        TaskDetailSheet(
            task = fresh,
            readOnly = itemReadOnly,
            resources = resourcesByTask[fresh.id].orEmpty(),
            loadAttachment = loadAttachment,
            subject = data.subject(fresh.subjectId),
            digitalSummaries = digitalSummariesByTask[fresh.id].orEmpty(),
            onOpenDigital = if (onOpenDigitalAssignment != null || onResumeMinimizedSession != null) {
                { summary ->
                    inspecting = null
                    openConfirmedDigital(fresh, summary)
                }
            } else null,
            close = { inspecting = null },
            onEdit = {
                if (!itemReadOnly) {
                    inspecting = null
                    edit(HomeworkRequest(fresh.subjectId, fresh))
                }
            },
            onToggleDone = { toggleDone(fresh, it) },
            onToggleSubtask = { toggleSubtask(fresh, it) },
            onArchiveToggle = {
                if (!itemReadOnly) {
                    val nextArchived = !fresh.archived
                    updateTask(fresh.copy(archived = nextArchived, updatedAt = System.currentTimeMillis()),
                        if (nextArchived) "Задание перенесено в архив." else "Задание возвращено из архива.")
                }
                inspecting = null
            },
            onDelete = {
                if (!itemReadOnly) {
                    inspecting = null
                    deleting = fresh
                }
            },
            onPreviewPhoto = { previewPhoto = it }
        )
    }

    deleting?.takeUnless { meshReadOnly || it.id in readOnlyIds }?.let { row ->
        Confirm(
            copyText(R.string.copy_udalit_zadanie_2),
            copyText(R.string.copy_zapis_budet_udalena_iz_spiska_zadaniy),
            copyText(R.string.copy_udalit),
            { deleting = null }
        ) {
            vm.editHomework(
                copyText(R.string.copy_zadanie_udaleno),
                undo = {
                    vm.editHomework(copyText(R.string.copy_zadanie_vosstanovleno)) { it.copy(homework = it.homework + row) }
                },
                complete = { deleting = null }
            ) { it.copy(homework = it.homework.filterNot { item -> item.id == row.id }) }
        }
    }

    previewPhoto?.let { path ->
        PhotoLightbox(path) { previewPhoto = null }
    }

    pendingDigitalPick?.takeIf { (_, summary) -> summary.canLaunchPassage }?.let { (task, summary) ->
        DigitalAssignmentModeSheet(
            summary = summary,
            dismiss = { pendingDigitalPick = null },
            lastDelayDurationSeconds = lastDelayDurationSeconds,
            onSelectModeWithDelay = { mode, delaySec ->
                pendingDigitalPick = null
                if (onOpenDigitalAssignmentWithDelay != null) {
                    onOpenDigitalAssignmentWithDelay.invoke(task, summary, mode, delaySec)
                } else {
                    onOpenDigitalAssignment?.invoke(task, summary, mode)
                }
            },
            onSelectMode = { mode ->
                pendingDigitalPick = null
                onOpenDigitalAssignment?.invoke(task, summary, mode)
            }
        )
    }
}

@Composable
internal fun MinimizedDigitalSessionBanner(
    session: app.schoolflow.digital.DigitalAssignmentSession,
    onResume: () -> Unit
) {
    val c = LocalFlow.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val readyAt = session.delayedSubmitReadyAtEpochMs
    var nowMs by remember(readyAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lifecycleOwner, readyAt) {
        val target = readyAt ?: return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                val current = System.currentTimeMillis()
                nowMs = current
                val left = target - current
                if (left <= 0L) break
                kotlinx.coroutines.delay((left % 1000L).let { if (it in 50L..1000L) it else 1000L })
            }
        }
    }
    val remainingMs = app.schoolflow.digital.DelayedSubmitTimer.remainingMillis(readyAt, nowMs)
    val title = session.cachedAssignment?.title?.takeIf { it.isNotBlank() } ?: "ЦДЗ"
    val total = session.activeRunQuestionCount.takeIf { it > 0 }
        ?: session.cachedAssignment?.questions?.size ?: 0
    val processed = session.activeRunProcessedCount.coerceAtLeast(
        if (session.cachedAssignment != null) {
            session.computeUnifiedSnapshot(session.cachedAssignment.questions).effectiveFilledCount
        } else {
            session.progress.answeredCount
        }
    )
    val status = session.sessionStatusText.ifBlank {
        when {
            session.activeRunRunning -> "Идёт обработка"
            remainingMs > 0L -> "Ожидает отправки"
            else -> "Черновик"
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.raised)
            .springClickable(pressedScale = 0.98f) { onResume() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val meta = buildString {
                append(status)
                if (total > 0) append(" · $processed из $total")
                if (remainingMs > 0L) {
                    append(" · ")
                    append(app.schoolflow.digital.DelayedSubmitTimer.formatRemainingMillis(remainingMs))
                }
            }
            Caption(meta, color = if (session.activeRunRunning || remainingMs > 0L) c.accent else c.secondary)
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(c.accent.copy(alpha = 0.16f))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Text(
                text = "Вернуться",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = c.accent,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun MinimalHomeworkEmptyState(title: String, subtitle: String?) {
    val c = LocalFlow.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = FlowSpace.gutter, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = 18.sp,
                lineHeight = 24.sp,
                fontWeight = FontWeight.Medium
            ),
            color = c.text,
            textAlign = TextAlign.Center
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = c.secondary,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
internal fun TaskCard(
    task: HomeworkEntity,
    readOnly: Boolean,
    attachmentCount: Int,
    subject: SubjectEntity?,
    digitalSummaries: List<DigitalAssignmentSummary> = emptyList(),
    activeDigitalSessions: List<app.schoolflow.digital.DigitalAssignmentSession> = emptyList(),
    onOpenDigital: ((DigitalAssignmentSummary) -> Unit)? = null,
    onResumeDigitalSession: ((app.schoolflow.digital.DigitalAssignmentSession) -> Unit)? = null,
    onOpen: () -> Unit,
    onToggleDone: (Boolean) -> Unit,
    onToggleSubtask: (String) -> Unit,
    onPreviewPhoto: (String) -> Unit
) {
    val c = LocalFlow.current
    val isDone = task.isCompleted
    val subtasks = remember(task.subtasksJson) { task.decodedSubtasks() }
    val attachments = remember(task.attachmentsJson) { task.decodedAttachments() }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .springClickable(pressedScale = 0.985f, onClick = onOpen)
            .padding(horizontal = FlowSpace.small, vertical = FlowSpace.compact),
        verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
        ) {
            FlowCheckmarkToggle(
                checked = isDone,
                label = if (isDone) "Снять отметку о выполнении" else "Отметить выполненным",
                onToggle = onToggleDone
            )
            Column(
                Modifier.weight(1f).padding(top = 6.dp, end = FlowSpace.small),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                ) {
                    if (subject != null) SubjectMark(subject, 22.dp)
                    Caption(subject?.name.orEmpty(), Modifier.weight(1f), color = if (isDone) c.tertiary else c.secondary)
                }
                Text(
                    if (readOnly) task.meshHomeworkBody() else task.displayTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (isDone) c.secondary else c.text,
                    textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None
                )
                if (attachmentCount > 0) Caption("Вложения · $attachmentCount", color = c.tertiary)
                if (!readOnly && task.displayDescription.isNotBlank()) {
                    Quiet(task.displayDescription, Modifier.fillMaxWidth())
                }
                if (!readOnly && task.notes.isNotBlank()) {
                    Caption("Заметка: ${task.notes}", color = c.tertiary)
                }
            }
        }

        if (subtasks.isNotEmpty()) {
            val doneCount = subtasks.count { it.done }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 52.dp, end = FlowSpace.small),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Caption("Подзадачи · $doneCount/${subtasks.size}", color = c.tertiary)
                subtasks.take(4).forEach { sub ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .then(if (readOnly) Modifier else Modifier.clickable { onToggleSubtask(sub.id) })
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        Box(
                            Modifier
                                .size(16.dp)
                                .clip(FlowShape.small)
                                .background(if (sub.done) c.green else c.selectedSurface),
                            contentAlignment = Alignment.Center
                        ) {
                            if (sub.done) FlowIcon(Glyph.CHECK, if (c.isLight) Color.White else Color.Black, Modifier.size(11.dp))
                        }
                        Text(
                            sub.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (sub.done) c.secondary else c.text,
                            textDecoration = if (sub.done) TextDecoration.LineThrough else TextDecoration.None,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (subtasks.size > 4) {
                    Caption("Ещё ${subtasks.size - 4}…")
                }
            }
        }

                if (attachments.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 52.dp, end = FlowSpace.small)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                attachments.forEach { path ->
                    AttachmentThumb(path, sizeDp = 56) { onPreviewPhoto(path) }
                }
            }
        }

        // Display confirmed interactive ЦДЗ plus actionable real MESH_LIVE references / loading / retry states
        // so ЦДЗ never silently vanish from Homework cards. ViewOnly lesson materials remain on the Lesson page.
        val confirmedDigital = digitalSummaries.filter {
            app.schoolflow.digital.DigitalAssignmentMapper.isHomeworkActionableDigital(it)
        }
        val activeSessionsForCard = activeDigitalSessions.filter { it.sessionActive && it.isMinimized }
        if (confirmedDigital.isNotEmpty() && (onOpenDigital != null || onResumeDigitalSession != null)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 52.dp, end = FlowSpace.small, top = 2.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                confirmedDigital.forEachIndexed { idx, digitalSummary ->
                    val activeSession = activeSessionsForCard.firstOrNull { s ->
                        s.assignmentId == digitalSummary.assignmentId
                    }
                    val cardLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
                    val readyAt = activeSession?.delayedSubmitReadyAtEpochMs
                    var nowMs by remember(readyAt) { mutableLongStateOf(System.currentTimeMillis()) }
                    LaunchedEffect(cardLifecycleOwner, readyAt) {
                        val target = readyAt ?: return@LaunchedEffect
                        cardLifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                            while (true) {
                                val current = System.currentTimeMillis()
                                nowMs = current
                                val left = target - current
                                if (left <= 0L) break
                                kotlinx.coroutines.delay((left % 1000L).let { if (it in 50L..1000L) it else 1000L })
                            }
                        }
                    }
                    val remainingMs = app.schoolflow.digital.DelayedSubmitTimer.remainingMillis(readyAt, nowMs)
                    val resumableSession = activeSession?.takeIf {
                        onResumeDigitalSession != null &&
                            (it.cachedAssignment?.hasSupportedInteractiveQuestions != false)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            val info = if (resumableSession != null) {
                                val cached = resumableSession.cachedAssignment
                                val total = resumableSession.activeRunQuestionCount.takeIf { it > 0 }
                                    ?: cached?.questions?.size
                                    ?: digitalSummary.totalQuestions
                                val processed = resumableSession.activeRunProcessedCount.coerceAtLeast(
                                    if (cached != null) {
                                        resumableSession.computeUnifiedSnapshot(cached.questions).effectiveFilledCount
                                    } else {
                                        resumableSession.progress.answeredCount
                                    }
                                )
                                buildList {
                                    add(
                                        resumableSession.sessionStatusText.ifBlank {
                                            when {
                                                resumableSession.activeRunRunning -> "Идёт обработка"
                                                remainingMs > 0L -> "Ожидает отправки"
                                                else -> "Активная сессия"
                                            }
                                        }
                                    )
                                    if (total != null && total > 0) add("$processed/$total")
                                    if (remainingMs > 0L) {
                                        add(app.schoolflow.digital.DelayedSubmitTimer.formatRemainingMillis(remainingMs))
                                    }
                                }.joinToString(" · ")
                            } else {
                                buildList {
                                    when {
                                        digitalSummary.classification is app.schoolflow.digital.engine.CdzContentClassification.Loading ->
                                            add("Проверяем ЦДЗ…")
                                        digitalSummary.classification is app.schoolflow.digital.engine.CdzContentClassification.Error -> {
                                            if (digitalSummary.classification.kind == app.schoolflow.digital.engine.CdzClassificationErrorKind.AUTH_EXPIRED) {
                                                add("Нужен вход в МЭШ")
                                            } else {
                                                add("Ошибка загрузки ЦДЗ")
                                            }
                                        }
                                        digitalSummary.isMixedMaterial -> add("Теория + ЦДЗ")
                                        else -> add("ЦДЗ")
                                    }
                                    digitalSummary.totalQuestions?.takeIf { it > 0 }?.let { q -> add("$q вопр.") }
                                    val hasScore = digitalSummary.officialScoreText != null || digitalSummary.officialResultPercent != null
                                    if (!hasScore && digitalSummary.answeredQuestions > 0 && (digitalSummary.totalQuestions ?: 0) > 0) {
                                        add("${digitalSummary.answeredQuestions}/${digitalSummary.totalQuestions}")
                                    }
                                    digitalSummary.officialScoreText?.let { score -> add(score) }
                                        ?: digitalSummary.officialResultPercent?.let { pct -> add("$pct%") }
                                }.joinToString(" · ")
                            }
                            val titleLine = if (confirmedDigital.size > 1) {
                                digitalSummary.title.ifBlank { "Задание ${idx + 1}" }
                            } else info
                            Text(
                                titleLine,
                                style = MaterialTheme.typography.labelLarge,
                                color = when {
                                    resumableSession != null -> c.accent
                                    digitalSummary.officialScoreText != null || digitalSummary.officialResultPercent != null -> c.green
                                    else -> c.secondary
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (confirmedDigital.size > 1) {
                                Caption(
                                    info,
                                    color = when {
                                        resumableSession != null -> c.accent
                                        digitalSummary.officialScoreText != null || digitalSummary.officialResultPercent != null -> c.green
                                        else -> c.tertiary
                                    }
                                )
                            }
                        }
                        val haptics = LocalHaptics.current
                        if (resumableSession != null && onResumeDigitalSession != null) {
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(c.accent)
                                    .springClickable(pressedScale = 0.96f) {
                                        haptics.tap()
                                        onResumeDigitalSession(resumableSession)
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "Продолжить",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = c.onAccent,
                                    maxLines = 1
                                )
                            }
                        } else if (onOpenDigital != null) {
                            Box(
                                Modifier
                                    .clip(FlowShape.control)
                                    .background(c.accent.copy(alpha = 0.14f))
                                    .springClickable(pressedScale = 0.96f) {
                                        haptics.tap()
                                        onOpenDigital(digitalSummary)
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    when {
                                        digitalSummary.canLaunchPassage -> "Пройти ЦДЗ"
                                        digitalSummary.classification is app.schoolflow.digital.engine.CdzContentClassification.Loading -> "Проверить"
                                        digitalSummary.classification is app.schoolflow.digital.engine.CdzContentClassification.Error -> "Повторить"
                                        else -> "Открыть ЦДЗ"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = c.accent,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeworkHeaderBar(
    showSearch: Boolean,
    isSearching: Boolean,
    meshReadOnly: Boolean,
    onToggleSearch: () -> Unit,
    onOpenImport: () -> Unit,
    onAddHomework: () -> Unit
) {
    val c = LocalFlow.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
    ) {
        Text(
            text = copyText(R.string.copy_zadaniya),
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp, lineHeight = 30.sp),
            color = c.text
        )
        ActionIcon(Glyph.SEARCH, "Поиск", primary = showSearch || isSearching, onClick = onToggleSearch)
        ActionIcon(Glyph.IMAGE, "Импорт из МЭШ", onClick = onOpenImport)
        if (!meshReadOnly) {
            ActionIcon(Glyph.PLUS, copyText(R.string.copy_novoe_zadanie), primary = true, onClick = onAddHomework)
        }
    }
}

@Composable
internal fun TaskDetailSheet(
    task: HomeworkEntity,
    readOnly: Boolean,
    resources: List<StudyMaterialEntity>,
    loadAttachment: suspend (String) -> CachedMeshAttachment,
    subject: SubjectEntity?,
    digitalSummaries: List<DigitalAssignmentSummary> = emptyList(),
    onOpenDigital: ((DigitalAssignmentSummary) -> Unit)? = null,
    close: () -> Unit,
    onEdit: () -> Unit,
    onToggleDone: (Boolean) -> Unit,
    onToggleSubtask: (String) -> Unit,
    onArchiveToggle: () -> Unit,
    onDelete: () -> Unit,
    onPreviewPhoto: (String) -> Unit
) {
    val c = LocalFlow.current
    val isDone = task.isCompleted
    val subtasks = remember(task.subtasksJson) { task.decodedSubtasks() }
    val attachments = remember(task.attachmentsJson) { task.decodedAttachments() }

    FlowSheet(task.displayTitle, close, subtitle = listOfNotNull(subject?.name, dateLabel(LocalDate.ofEpochDay(task.dueDay))).joinToString(" · ")) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(FlowShape.control)
                .background(c.surface)
                .padding(horizontal = FlowSpace.tiny, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
        ) {
            FlowCheckmarkToggle(
                checked = isDone,
                label = if (isDone) "Снять отметку о выполнении" else "Отметить выполненным",
                onToggle = onToggleDone
            )
            Text(
                if (readOnly) task.meshHomeworkBody() else task.displayTitle,
                Modifier.weight(1f).padding(end = FlowSpace.small),
                style = MaterialTheme.typography.bodyMedium,
                color = if (isDone) c.secondary else c.text,
                textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (readOnly) {
            val text = task.meshHomeworkBody()
            if (text != task.displayTitle) Text(text, style = MaterialTheme.typography.bodyLarge, color = c.text)
            val directFiles = resources.filter { it.isMeshHomeworkAttachment() }
            if (directFiles.isNotEmpty()) MeshHomeworkResources(directFiles, loadAttachment)
        }
        val confirmedDetailDigital = digitalSummaries.filter {
            app.schoolflow.digital.DigitalAssignmentMapper.isHomeworkActionableDigital(it)
        }
        if (confirmedDetailDigital.isNotEmpty() && onOpenDigital != null) {
            Section(if (confirmedDetailDigital.size > 1) "Цифровые задания (${confirmedDetailDigital.size})" else "Цифровое задание")
            confirmedDetailDigital.forEachIndexed { idx, summary ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(FlowShape.control)
                        .background(c.surface)
                        .springClickable(pressedScale = 0.98f) { onOpenDigital(summary) }
                        .padding(horizontal = FlowSpace.compact, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            summary.title.ifBlank { "Цифровое задание ${idx + 1}" },
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        val meta = buildList {
                            if (summary.isMixedMaterial) add("Теория + ЦДЗ")
                            summary.totalQuestions?.takeIf { it > 0 }?.let { add("$it вопр.") }
                            if (summary.answeredQuestions > 0 && (summary.totalQuestions ?: 0) > 0) {
                                add("${summary.answeredQuestions}/${summary.totalQuestions}")
                            }
                            summary.officialScoreText?.let { add(it) } ?: summary.officialResultPercent?.let { add("$it%") }
                        }.joinToString(" · ")
                        if (meta.isNotBlank()) Caption(
                            meta,
                            color = if (summary.officialScoreText != null || summary.officialResultPercent != null) c.green else c.secondary
                        )
                    }
                    Box(
                        Modifier
                            .clip(FlowShape.control)
                            .background(c.accent.copy(alpha = 0.14f))
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text(
                            when {
                                summary.canLaunchPassage -> "Пройти ЦДЗ"
                                summary.classification is app.schoolflow.digital.engine.CdzContentClassification.Loading -> "Проверить"
                                summary.classification is app.schoolflow.digital.engine.CdzContentClassification.Error -> "Повторить"
                                else -> "Открыть ЦДЗ"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = c.accent
                        )
                    }
                }
            }
        }

        if (!readOnly && task.displayDescription.isNotBlank()) {
            Section("Описание")
            Text(task.displayDescription, style = MaterialTheme.typography.bodyLarge, color = c.text)
        }
        if (!readOnly && task.notes.isNotBlank()) {
            Section("Дополнительные заметки")
            Quiet(task.notes)
        }
        if (subtasks.isNotEmpty()) {
            Section("Подзадачи (${subtasks.count { it.done }}/${subtasks.size})")
            subtasks.forEach { sub ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .then(if (readOnly) Modifier else Modifier.clickable { onToggleSubtask(sub.id) }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
                ) {
                    FlowCheckmarkToggle(
                        checked = sub.done,
                        label = sub.text,
                        visualSize = 20.dp,
                        enabled = !readOnly,
                        onToggle = { onToggleSubtask(sub.id) }
                    )
                    Text(
                        sub.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (sub.done) c.secondary else c.text,
                        textDecoration = if (sub.done) TextDecoration.LineThrough else TextDecoration.None
                    )
                }
            }
        }
        if (attachments.isNotEmpty()) {
            Section("Прикреплённые фото (${attachments.size})")
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                attachments.forEach { path ->
                    AttachmentThumb(path, sizeDp = 88) { onPreviewPhoto(path) }
                }
            }
        }
        if (!readOnly) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
            TextButton(onClick = onEdit, modifier = Modifier.weight(1.25f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
                Text("Редактировать", maxLines = 1, softWrap = false)
            }
            TextButton(onClick = onArchiveToggle, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
                Text(if (task.archived) "Из архива" else "В архив", maxLines = 1, softWrap = false)
            }
            TextButton(onClick = onDelete, modifier = Modifier.weight(0.95f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
                Text("Удалить", color = c.red, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
fun HomeworkEditor(
    data: SchoolData,
    today: LocalDate,
    request: HomeworkRequest,
    vm: SchoolViewModel,
    close: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val existing = request.editing
    val scheduleSubjectIds = remember(data.lessons) { data.lessons.map { it.subjectId }.toSet() }
    val orderedSubjects = remember(data.subjects, scheduleSubjectIds) {
        data.subjects.sortedWith(compareByDescending<SubjectEntity> { it.id in scheduleSubjectIds }.thenBy { it.name })
    }
    var subjectId by rememberSaveable { mutableStateOf(request.subjectId ?: orderedSubjects.firstOrNull()?.id.orEmpty()) }
    var creating by rememberSaveable { mutableStateOf(orderedSubjects.isEmpty()) }
    var subjectName by rememberSaveable { mutableStateOf("") }
    var title by rememberSaveable { mutableStateOf(existing?.title?.ifBlank { existing.text } ?: "") }
    var description by rememberSaveable { mutableStateOf(if (existing != null && existing.title.isNotBlank()) existing.text else "") }
    var notes by rememberSaveable { mutableStateOf(existing?.notes.orEmpty()) }
    var day by rememberSaveable { mutableLongStateOf(existing?.dueDay ?: request.defaultDueDay ?: today.toEpochDay()) }
    val doneState = existing?.isCompleted ?: false
    var subtasks by remember { mutableStateOf(existing?.decodedSubtasks().orEmpty()) }
    var newSubtask by rememberSaveable { mutableStateOf("") }
    var attachments by remember { mutableStateOf(existing?.decodedAttachments().orEmpty()) }
    var pendingCameraPath by remember { mutableStateOf<String?>(null) }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) {
            val imported = uris.mapNotNull { AttachmentStore.importImage(context, it, "task_attachments") }
            if (imported.isNotEmpty()) attachments = attachments + imported
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val path = pendingCameraPath
        pendingCameraPath = null
        if (ok && path != null) {
            val file = java.io.File(path)
            if (file.isFile) {
                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                AttachmentStore.importImage(context, uri, "task_attachments")?.let { attachments = attachments + it }
            }
        }
    }

    FlowSheet(
        if (existing == null) copyText(R.string.copy_novoe_zadanie) else copyText(R.string.copy_redaktirovat_zadanie),
        close
    ) {
        if (creating) {
            Field(copyText(R.string.copy_nazvanie_predmeta), subjectName, { subjectName = it })
        } else {
            SelectField(
                copyText(R.string.copy_predmet),
                orderedSubjects,
                data.subject(subjectId),
                { item -> if (item.id in scheduleSubjectIds) "${item.name} · в расписании" else item.name }
            ) { subjectId = it.id }
        }
        if (orderedSubjects.isNotEmpty()) {
            TextButton({ creating = !creating }) {
                Text(if (creating) copyText(R.string.copy_vybrat_predmet) else copyText(R.string.copy_sozdat_predmet))
            }
        }

        Field("Название задания", title, { title = it })
        Field("Описание", description, { description = it }, single = false)
        DayField(copyText(R.string.copy_srok_vypolneniya), LocalDate.ofEpochDay(day)) { day = it.toEpochDay() }

        Section("Подзадачи")
        subtasks.forEach { item ->
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                Checkbox(item.done, { checked ->
                    subtasks = subtasks.map { if (it.id == item.id) it.copy(done = checked) else it }
                })
                Text(item.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                ActionIcon(Glyph.CLOSE, "Удалить подзадачу") {
                    subtasks = subtasks.filterNot { it.id == item.id }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
        ) {
            Field("Новая подзадача", newSubtask, { newSubtask = it }, modifier = Modifier.weight(1f))
            ActionIcon(Glyph.PLUS, "Добавить подзадачу", primary = true, enabled = newSubtask.isNotBlank()) {
                val trimmed = newSubtask.trim()
                if (trimmed.isNotEmpty()) {
                    subtasks = subtasks + SubtaskItem(text = trimmed)
                    newSubtask = ""
                }
            }
        }

        Section("Фотографии")
        Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
            TextButton({ galleryLauncher.launch("image/*") }) { Text("Из галереи") }
            TextButton({
                runCatching {
                    val (uri, file) = AttachmentStore.createCameraCaptureUri(context)
                    pendingCameraPath = file.absolutePath
                    cameraLauncher.launch(uri)
                }
            }) { Text("Сделать фото") }
        }
        if (attachments.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                attachments.forEach { path ->
                    Box {
                        AttachmentThumb(path, sizeDp = 72) {}
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(c.background.copy(alpha = 0.85f))
                                .clickable { attachments = attachments.filterNot { it == path } },
                            contentAlignment = Alignment.Center
                        ) {
                            FlowIcon(Glyph.CLOSE, c.text, Modifier.size(12.dp))
                        }
                    }
                }
            }
        }

        Field("Дополнительные заметки", notes, { notes = it }, single = false)

        val valid = title.isNotBlank() && if (creating) subjectName.isNotBlank() else data.subject(subjectId) != null
        MainButton(copyText(R.string.copy_sohranit_zadanie), valid) {
            val knownSubject = SubjectCatalog.existing(data.subjects, subjectName).takeIf { creating }
            val subject = if (creating && knownSubject == null) styledSubject(subjectName.trim()) else null
            val now = System.currentTimeMillis()
            val cleanTitle = title.trim()
            val cleanDesc = description.trim()
            val row = HomeworkEntity(
                id = existing?.id ?: newId(),
                subjectId = knownSubject?.id ?: subject?.id ?: subjectId,
                text = cleanDesc.ifBlank { cleanTitle },
                dueDay = day,
                notes = notes.trim(),
                done = doneState,
                title = cleanTitle,
                status = if (doneState) TaskStatus.DONE else TaskStatus.NOT_STARTED,
                archived = existing?.archived ?: false,
                attachmentsJson = Json.encodeToString(attachments),
                subtasksJson = Json.encodeToString(subtasks),
                createdAt = existing?.createdAt?.takeIf { it > 0L } ?: now,
                updatedAt = now,
                sourceHash = existing?.sourceHash
            )
            vm.editHomework(copyText(R.string.copy_zadanie_sohraneno), complete = close) {
                it.copy(
                    subjects = if (subject == null) it.subjects else it.subjects + subject,
                    homework = it.homework.filterNot { h -> h.id == row.id } + row
                )
            }
        }
    }
}

@Composable
internal fun AttachmentThumb(path: String, sizeDp: Int = 64, onClick: () -> Unit) {
    val c = LocalFlow.current
    val bmp by produceState<Bitmap?>(null, path) {
        value = withContext(Dispatchers.IO) { AttachmentStore.decodeThumbnailBitmap(path, maxDim = 320) }
    }
    Box(
        Modifier
            .size(sizeDp.dp)
            .clip(FlowShape.small)
            .background(c.raised)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        val image = bmp
        if (image != null) {
            Image(
                bitmap = image.asImageBitmap(),
                contentDescription = "Прикреплённое фото",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            FlowIcon(Glyph.IMAGE, c.secondary, Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun PhotoLightbox(path: String, close: () -> Unit) {
    val c = LocalFlow.current
    val bmp by produceState<Bitmap?>(null, path) {
        value = withContext(Dispatchers.IO) { AttachmentStore.decodeThumbnailBitmap(path, maxDim = 1280) }
    }
    AlertDialog(
        onDismissRequest = close,
        containerColor = c.raised,
        shape = FlowShape.card,
        title = { Text("Просмотр изображения") },
        text = {
            val image = bmp
            if (image != null) {
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).clip(FlowShape.small)
                )
            } else {
                Quiet("Не удалось загрузить изображение.")
            }
        },
        confirmButton = { TextButton(close) { Text("Закрыть") } }
    )
}
