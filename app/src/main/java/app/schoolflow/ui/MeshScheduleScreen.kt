package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.schoolflow.data.AttendanceRecordEntity
import app.schoolflow.data.JournalLinkRow
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.domain.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.temporal.ChronoUnit

// 2.1.11: strictly dark-green current-lesson palette (no glow, no shadow, no pulse).
internal val CurrentLessonLine = Color(0xFF24543A)
internal val CurrentLessonStatus = Color(0xFF4ADE80)
internal val CurrentLessonTint = Color(0xFF4ADE80).copy(alpha = 0.05f)
internal val CurrentLessonShape = RoundedCornerShape(14.dp)

@Composable
internal fun MeshCard(modifier: Modifier = Modifier, open: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalFlow.current
    Column(
        modifier.fillMaxWidth().clip(FlowShape.card).background(c.surface)
            .then(if (open == null) Modifier else Modifier.journalClick(open)).padding(FlowSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content
    )
}

@Composable
internal fun MeshScheduleScreen(
    data: SchoolData,
    homework: List<HomeworkEntity>,
    loadedDays: Set<Long>,
    accountId: String,
    fetchWeek: (suspend (LocalDate, Boolean) -> Boolean)?,
    today: LocalDate,
    requestedDate: Long?,
    consumeDate: () -> Unit,
    onToggleHomework: ((String, Boolean) -> Unit)? = null,
    attendance: List<AttendanceRecordEntity> = emptyList(),
    openLesson: (String, LocalDate, String?) -> Unit
) {
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val animate = data.config.animations
    val anchor = remember(today) { dateStripAnchor(today) }
    val pageCount = remember(today) { dateStripCount(today) }
    var selected by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    val selectedDate = remember(selected, today) { selected.dateOrNull() ?: today }
    val pagerState = rememberPagerState(
        initialPage = dateStripIndex(today, selectedDate),
        pageCount = { pageCount }
    )
    var syncingFromPager by remember { mutableStateOf(false) }

    fun jumpToDate(target: LocalDate, smooth: Boolean = animate) {
        val clampedIdx = dateStripIndex(today, target)
        val clampedDate = anchor.plusDays(clampedIdx.toLong())
        selected = clampedDate.toEpochDay()
        if (pagerState.currentPage != clampedIdx) {
            scope.launch {
                if (smooth) pagerState.animateScrollToPage(clampedIdx)
                else pagerState.scrollToPage(clampedIdx)
            }
        }
    }

    LaunchedEffect(requestedDate) {
        requestedDate?.dateOrNull()?.let { target ->
            jumpToDate(target, smooth = false)
            consumeDate()
        }
    }
    LaunchedEffect(pagerState, anchor) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .drop(1)
            .collect { page ->
                val settledEpoch = anchor.plusDays(page.toLong()).toEpochDay()
                if (settledEpoch != selected) {
                    syncingFromPager = true
                    selected = settledEpoch
                    syncingFromPager = false
                    haptics.daySwitch()
                }
            }
    }
    LaunchedEffect(pagerState.currentPage, pagerState.isScrollInProgress, anchor) {
        if (pagerState.isScrollInProgress) {
            val dragEpoch = anchor.plusDays(pagerState.currentPage.toLong()).toEpochDay()
            if (dragEpoch != selected) {
                syncingFromPager = true
                selected = dragEpoch
                syncingFromPager = false
            }
        }
    }
    LaunchedEffect(selected, anchor) {
        if (!syncingFromPager && !pagerState.isScrollInProgress) {
            val targetIdx = dateStripIndex(today, selected.dateOrNull() ?: today)
            if (pagerState.settledPage != targetIdx && pagerState.currentPage != targetIdx) {
                pagerState.scrollToPage(targetIdx)
            }
        }
    }

    val date = remember(selected, today) { selected.dateOrNull() ?: today }
    val now = LocalScheduleState.current?.now ?: data.scheduleTime()
    // Track per-week fetch state so swiping between days within a cached week makes ZERO network calls.
    val weekStates = remember(accountId) { mutableStateMapOf<LocalDate, HomeworkLoad>() }
    val settledMonday = remember(pagerState.settledPage, anchor) {
        anchor.plusDays(pagerState.settledPage.toLong()).monday()
    }
    var retryToken by remember(accountId, settledMonday) { mutableIntStateOf(0) }
    LaunchedEffect(accountId, settledMonday, retryToken, fetchWeek != null) {
        if (fetchWeek == null) return@LaunchedEffect
        val existing = weekStates[settledMonday]
        if (retryToken == 0 && (existing == HomeworkLoad.Ready || existing == HomeworkLoad.Loading)) {
            return@LaunchedEffect
        }
        weekStates[settledMonday] = HomeworkLoad.Loading
        val ok = fetchWeek(settledMonday, retryToken > 0)
        weekStates[settledMonday] = if (ok) HomeworkLoad.Ready else HomeworkLoad.Failed
    }

    Column(Modifier.fillMaxSize().background(JournalBackground)) {
        Column(
            Modifier
                .fillMaxWidth()
                .widthIn(max = 720.dp)
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = FlowSpace.gutter)
                .padding(top = 8.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FlowTitle("Расписание")
            JournalDateStrip(today, date) { jumpToDate(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ActionIcon(
                    Glyph.BACK,
                    "Предыдущий день",
                    enabled = pagerState.currentPage > 0
                ) {
                    jumpToDate(date.minusDays(1))
                }
                Text(
                    dateFull(date),
                    Modifier.weight(1f),
                    color = JournalText,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (date != today) {
                    JournalPill("Сегодня", outlined = false) { jumpToDate(today) }
                }
                ActionIcon(
                    Glyph.NEXT,
                    "Следующий день",
                    enabled = pagerState.currentPage < pageCount - 1
                ) {
                    jumpToDate(date.plusDays(1))
                }
            }
        }
        HorizontalPager(
            state = pagerState,
            beyondViewportPageCount = 1,
            key = { page -> anchor.toEpochDay() + page },
            modifier = Modifier.fillMaxWidth().weight(1f)
        ) { page ->
            val pageDate = remember(anchor, page) { anchor.plusDays(page.toLong()) }
            val pageMonday = remember(pageDate) { pageDate.monday() }
            val pageState = weekStates[pageMonday] ?: if (fetchWeek == null) HomeworkLoad.NotFetched else HomeworkLoad.Loading
            val emptyLabel = when (pageState) {
                HomeworkLoad.Loading -> "Загружаем домашнее задание…"
                HomeworkLoad.Failed -> "Не удалось обновить домашнее задание"
                else -> if (pageDate.toEpochDay() in loadedDays) "Домашнее задание не задано"
                    else if (pageState == HomeworkLoad.Ready) "Загружаем домашнее задание…"
                    else "Данные о домашнем задании ещё не получены"
            }
            val rows = remember(data.lessons, data.overrides, data.years, data.holidays, data.config.studyDays, pageDate) {
                data.day(pageDate)
            }
            FlowPage(Modifier.fillMaxSize().background(JournalBackground), topPadding = 4.dp, itemSpacing = 8.dp) {
                if (pageState == HomeworkLoad.Failed) item("retry") {
                    Text(
                        "Повторить загрузку",
                        Modifier.journalClick {
                            weekStates.remove(pageMonday)
                            if (pageMonday == settledMonday) retryToken++
                        }.padding(vertical = 8.dp),
                        color = JournalBlue
                    )
                }
                if (rows.isEmpty()) item("empty") {
                    Quiet(if (pageState == HomeworkLoad.Loading) "Обновляем расписание…" else "В расписании на эту дату нет уроков")
                }
                items(rows, key = { it.lesson.id }) { row ->
                    val tasks = remember(homework, row, pageDate, rows) { homework.meshHomeworkForLesson(row, pageDate, rows) }
                    val lessonAbsence = remember(attendance, data.journalLinks, row, pageDate, rows) {
                        findLessonAbsence(attendance, data.journalLinks, row, pageDate, rows)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MeshLessonCard(
                            data, row, row.timingOn(pageDate, now), tasks, emptyLabel,
                            hideUnconfirmedTeacher = pageDate != now.toLocalDate() && row.lesson.overrideId == null,
                            absence = lessonAbsence,
                            onToggleHomework = onToggleHomework,
                            openTask = { openLesson(row.lesson.id, pageDate, it) },
                            open = { openLesson(row.lesson.id, pageDate, null) }
                        )
                        row.breakAfter?.let { pause -> MeshBreak(pause) }
                    }
                }
            }
        }
    }
}

private val dateStripDayNames = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")

/** Number of lazily composed days in the strip: two years back, one year ahead of [today]. */
internal fun dateStripAnchor(today: LocalDate): LocalDate = today.minusYears(2)
internal fun dateStripCount(today: LocalDate): Int =
    ChronoUnit.DAYS.between(dateStripAnchor(today), today.plusYears(1)).toInt() + 1
internal fun dateStripIndex(today: LocalDate, date: LocalDate): Int =
    ChronoUnit.DAYS.between(dateStripAnchor(today), date).toInt().coerceIn(0, dateStripCount(today) - 1)

/**
 * Continuous horizontal date ribbon. Items are created lazily (the ribbon never materialises a list of dates),
 * the selected day is ringed with a thin blue circle and is smoothly scrolled toward the centre.
 */
@Composable
private fun JournalDateStrip(today: LocalDate, selected: LocalDate, choose: (LocalDate) -> Unit) {
    val anchor = remember(today) { dateStripAnchor(today) }
    val count = remember(today) { dateStripCount(today) }
    val index = dateStripIndex(today, selected)
    val state = rememberLazyListState(initialFirstVisibleItemIndex = index)
    val cell = 44.dp
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(index) {
        if (!placed) {
            state.scrollToItem(index)
            placed = true
        } else state.animateScrollToItem(index)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val edge = ((maxWidth - cell) / 2).coerceAtLeast(0.dp)
        LazyRow(state = state, contentPadding = PaddingValues(horizontal = edge)) {
            items(count, key = { anchor.toEpochDay() + it }) { position ->
                val day = anchor.plusDays(position.toLong())
                val active = day == selected
                val dayLabelColor by androidx.compose.animation.animateColorAsState(
                    targetValue = if (active) JournalBlue else JournalMuted,
                    animationSpec = androidx.compose.animation.core.tween(180),
                    label = "mesh_day_label"
                )
                val dayNumColor by androidx.compose.animation.animateColorAsState(
                    targetValue = if (active) JournalBlue else JournalText,
                    animationSpec = androidx.compose.animation.core.tween(180),
                    label = "mesh_day_num"
                )
                Column(
                    Modifier.width(cell).heightIn(min = 64.dp)
                        .journalClick { choose(day) }.semantics { this.selected = active }
                        .semanticsLabel(dateFull(day)).padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Caption(dateStripDayNames[day.dayOfWeek.value - 1], color = dayLabelColor)
                    Box(
                        Modifier.size(34.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(day.dayOfMonth.toString(), color = dayNumColor, style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
        }
    }
}

private enum class HomeworkLoad { NotFetched, Loading, Ready, Failed }

@Composable
private fun MeshLessonCard(
    data: SchoolData, row: TimedLesson, timing: LessonTiming, tasks: List<HomeworkEntity>, emptyLabel: String,
    hideUnconfirmedTeacher: Boolean, absence: AttendanceRecordEntity? = null,
    onToggleHomework: ((String, Boolean) -> Unit)?,
    openTask: (String) -> Unit, open: () -> Unit
) {
    val c = LocalFlow.current
    val lesson = row.lesson
    val subject = data.subject(lesson.subjectId)
    val finished = timing == LessonTiming.FINISHED
    val current = timing == LessonTiming.CURRENT
    val contentTint = if (finished) JournalMuted else JournalText
    Column(
        Modifier.fillMaxWidth()
            .clip(FlowShape.card)
            .background(if (current) CurrentLessonTint else c.surface)
            .then(if (current) Modifier.border(1.dp, CurrentLessonLine, FlowShape.card) else Modifier)
            .padding(horizontal = FlowSpace.gutter, vertical = 14.dp).alpha(if (finished) .80f else 1f),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.fillMaxWidth().journalClick(open), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Caption("${lesson.position} урок · ${minuteText(row.start)}–${minuteText(row.end)}")
                if (current) Caption("Идёт сейчас", color = CurrentLessonStatus)
                absence?.let { rec ->
                    val planned = rec.isPlanned || rec.status == app.schoolflow.diary.AttendanceStatus.PLANNED.name
                    val badgeColor = if (planned) c.amber else c.red
                    Text(
                        text = if (planned) "Н · План" else "Н",
                        color = badgeColor,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(badgeColor.copy(alpha = 0.16f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                Spacer(Modifier.weight(1f))
                RoomFormat.formatRoomFull(lesson.room).takeIf { it.isNotBlank() }?.let { Caption(it) }
                FlowIcon(Glyph.NEXT, JournalMuted, Modifier.size(14.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                subject?.let { JournalSubjectMark(it, 26.dp, muted = finished) }
                Text(subject?.name ?: "Урок", Modifier.weight(1f), color = contentTint,
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            if (!hideUnconfirmedTeacher && lesson.teacher.isNotBlank()) Caption(lesson.teacher)
            if (lesson.replaced || lesson.replacementNote.isNotBlank()) Caption(lesson.replacementNote.ifBlank { "Замена" })
            FlowDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FlowIcon(Glyph.TASKS, JournalMuted, Modifier.size(16.dp))
                Text(if (tasks.isEmpty()) emptyLabel else "Домашнее задание",
                    color = if (tasks.isEmpty()) JournalMuted else contentTint, style = MaterialTheme.typography.labelLarge)
            }
        }
        tasks.forEach { task ->
            val isDone = task.isCompleted
            Row(
                Modifier.fillMaxWidth().heightIn(min = FlowSpace.touch),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (onToggleHomework != null) {
                    FlowCheckmarkToggle(
                        checked = isDone,
                        label = if (isDone) "Снять отметку о выполнении" else "Отметить выполненным",
                        visualSize = 20.dp,
                        onToggle = { onToggleHomework(task.id, it) }
                    )
                }
                Row(
                    Modifier.weight(1f).heightIn(min = 40.dp).journalClick { openTask(task.id) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        task.meshHomeworkBody(),
                        Modifier.weight(1f),
                        color = if (isDone) JournalMuted else contentTint,
                        style = MaterialTheme.typography.bodyMedium,
                        textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    FlowIcon(Glyph.NEXT, JournalMuted, Modifier.size(14.dp))
                }
            }
        }
    }
}

@Composable
private fun MeshBreak(pause: TimedBreak) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FlowIcon(Glyph.CLOCK, JournalMuted, Modifier.size(15.dp))
        Caption("Перемена · ${pause.duration} мин", Modifier.weight(1f))
        Caption("${minuteText(pause.start)}–${minuteText(pause.end)}")
    }
}

internal fun findLessonAbsence(
    attendance: List<AttendanceRecordEntity>,
    links: List<JournalLinkRow>,
    row: TimedLesson,
    date: LocalDate,
    dayRows: List<TimedLesson>
): AttendanceRecordEntity? {
    val epochDay = date.toEpochDay()
    val dayAbsences = attendance.filter {
        it.epochDay == epochDay && (
            it.status == app.schoolflow.diary.AttendanceStatus.ABSENT.name ||
                it.status == app.schoolflow.diary.AttendanceStatus.PLANNED.name ||
                it.isPlanned
            )
    }
    if (dayAbsences.isEmpty()) return null
    val lessonExtIds = links
        .filter { it.entityType == "lesson" && it.localEntityId == row.lesson.id }
        .flatMap { listOf(it.externalId, it.externalId.substringAfterLast(':')) }
        .filter { it.isNotBlank() }
        .toSet()
    val exactMatches = dayAbsences.filter { rec ->
        val ref = rec.lessonExternalId?.takeIf { it.isNotBlank() } ?: return@filter false
        ref in lessonExtIds || ref == row.lesson.overrideId || ref == row.lesson.id
    }
    exactMatches.firstOrNull { !it.isPlanned && it.status == app.schoolflow.diary.AttendanceStatus.ABSENT.name }?.let { return it }
    exactMatches.firstOrNull()?.let { return it }
    val sameSubjectCount = dayRows.count { it.lesson.subjectId == row.lesson.subjectId }
    if (sameSubjectCount == 1) {
        val subjMatches = dayAbsences.filter { rec ->
            rec.lessonExternalId.isNullOrBlank() && (
                (rec.subjectId != null && rec.subjectId == row.lesson.subjectId) ||
                    (rec.subjectId == null && rec.subjectName.isBlank())
                )
        }
        subjMatches.firstOrNull { !it.isPlanned && it.status == app.schoolflow.diary.AttendanceStatus.ABSENT.name }?.let { return it }
        subjMatches.firstOrNull()?.let { return it }
    }
    return dayAbsences.firstOrNull { it.lessonExternalId.isNullOrBlank() && it.subjectId == null && it.subjectName.isBlank() }
}

@Composable
internal fun MeshEditingLocked(back: () -> Unit) {
    FlowPage {
        item { FlowTitle("Школьные данные", back = back) }
        item { Quiet("Данные МЭШ доступны только для просмотра") }
    }
}
