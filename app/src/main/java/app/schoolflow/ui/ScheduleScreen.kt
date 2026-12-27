package app.schoolflow.ui

import app.schoolflow.copyText
import app.schoolflow.sessionText
import app.schoolflow.R

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.schoolflow.SchoolViewModel
import app.schoolflow.data.*
import app.schoolflow.domain.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZonedDateTime

private const val SCHEDULE_PAGER_HALF_RANGE = 365
private const val SCHEDULE_PAGER_COUNT = SCHEDULE_PAGER_HALF_RANGE * 2 + 1

val weekdays get() = listOf(copyText(R.string.copy_ponedel_nik), copyText(R.string.copy_vtornik), copyText(R.string.copy_sreda), copyText(R.string.copy_chetverg), copyText(R.string.copy_pyatnitsa), copyText(R.string.copy_subbota), copyText(R.string.copy_voskresen_e))
private val shortWeekdays get() = listOf(copyText(R.string.copy_pn), copyText(R.string.copy_vt), copyText(R.string.copy_sr), copyText(R.string.copy_cht), copyText(R.string.copy_pt), copyText(R.string.copy_sb), copyText(R.string.copy_vs))

internal data class EditDay(val weekday: Int, val date: LocalDate? = null)

private val editDaySaver = listSaver<EditDay?, Long>(
    save = { target -> target?.let { listOf(it.weekday.toLong(), it.date?.toEpochDay() ?: Long.MIN_VALUE) }.orEmpty() },
    restore = { saved -> if (saved.isEmpty()) null else EditDay(saved[0].toInt(), saved[1].dateOrNull()) }
)

private enum class ScheduleMode { DAY, WEEK }

@Composable
fun ScheduleScreen(
    data: SchoolData,
    time: ZonedDateTime? = null,
    vm: SchoolViewModel,
    requestedDate: Long?,
    consumeDate: () -> Unit,
    openLesson: (String, LocalDate) -> Unit,
    offerSetup: Boolean = false,
    resumeSetup: Boolean = false,
    openSetup: () -> Unit = {},
    openGrades: () -> Unit = {},
    openTasks: () -> Unit = {},
    showAccountUpgradePrompt: Boolean = false,
    onOpenAccountUpgrade: () -> Unit = {},
    onDismissAccountUpgrade: () -> Unit = {}
) {
    var editing by rememberSaveable(stateSaver = editDaySaver) { mutableStateOf<EditDay?>(null) }
    ScheduleScreenBody(
        data = data,
        time = time,
        requestedDate = requestedDate,
        consumeDate = consumeDate,
        openLesson = openLesson,
        onEditDay = { editing = it },
        offerSetup = offerSetup,
        resumeSetup = resumeSetup,
        openSetup = openSetup,
        openGrades = openGrades,
        openTasks = openTasks,
        showAccountUpgradePrompt = showAccountUpgradePrompt,
        onOpenAccountUpgrade = onOpenAccountUpgrade,
        onDismissAccountUpgrade = onDismissAccountUpgrade
    )
    editing?.let { edit ->
        DayScheduleEditor(data, vm, edit, { editing = null })
    }
}

@Composable
internal fun ScheduleScreenBody(
    data: SchoolData,
    time: ZonedDateTime? = null,
    requestedDate: Long?,
    consumeDate: () -> Unit,
    openLesson: (String, LocalDate) -> Unit,
    onEditDay: (EditDay) -> Unit = {},
    offerSetup: Boolean = false,
    resumeSetup: Boolean = false,
    openSetup: () -> Unit = {},
    openGrades: () -> Unit = {},
    openTasks: () -> Unit = {},
    showAccountUpgradePrompt: Boolean = false,
    onOpenAccountUpgrade: () -> Unit = {},
    onDismissAccountUpgrade: () -> Unit = {}
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val sharedState = LocalScheduleState.current
    val liveState = sharedState ?: remember(data, time) {
        ScheduleStateCoordinator.evaluate(data, data.scheduleTime(time ?: ZonedDateTime.now()))
    }
    val effectiveTime = liveState.now
    val today = liveState.date
    val todayEpoch = today.toEpochDay()
    fun pageForEpoch(epoch: Long): Int =
        SCHEDULE_PAGER_HALF_RANGE + (epoch - todayEpoch)
            .coerceIn(-SCHEDULE_PAGER_HALF_RANGE.toLong(), SCHEDULE_PAGER_HALF_RANGE.toLong())
            .toInt()
    fun epochForPage(page: Int): Long = todayEpoch + (page - SCHEDULE_PAGER_HALF_RANGE).toLong()

    var selected by rememberSaveable { mutableLongStateOf(todayEpoch) }
    var mode by rememberSaveable { mutableStateOf(ScheduleMode.DAY) }
    val pagerState = rememberPagerState(
        initialPage = pageForEpoch(selected),
        pageCount = { SCHEDULE_PAGER_COUNT }
    )
    var syncingFromPager by remember { mutableStateOf(false) }

    fun navigateToDate(targetEpoch: Long, switchToDay: Boolean = false, animate: Boolean = data.config.animations) {
        val clamped = targetEpoch.coerceIn(todayEpoch - SCHEDULE_PAGER_HALF_RANGE, todayEpoch + SCHEDULE_PAGER_HALF_RANGE)
        selected = clamped
        val targetMode = if (switchToDay) ScheduleMode.DAY else mode
        if (switchToDay) mode = ScheduleMode.DAY
        val targetPage = pageForEpoch(clamped)
        if (targetMode == ScheduleMode.DAY && pagerState.currentPage != targetPage) {
            scope.launch {
                if (animate) pagerState.animateScrollToPage(targetPage)
                else pagerState.scrollToPage(targetPage)
            }
        }
    }

    LaunchedEffect(requestedDate) {
        if (requestedDate != null) {
            navigateToDate(requestedDate, switchToDay = true, animate = false)
            consumeDate()
        }
    }
    // Sync pager swipes -> selected date & WeekStrip/range header without triggering network calls.
    LaunchedEffect(pagerState, todayEpoch) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .drop(1)
            .collect { page ->
                if (mode == ScheduleMode.DAY) {
                    val settledEpoch = epochForPage(page)
                    if (settledEpoch != selected) {
                        syncingFromPager = true
                        selected = settledEpoch
                        syncingFromPager = false
                        haptics.daySwitch()
                    }
                }
            }
    }
    LaunchedEffect(pagerState.currentPage, pagerState.isScrollInProgress, todayEpoch) {
        if (mode == ScheduleMode.DAY && pagerState.isScrollInProgress) {
            val dragEpoch = epochForPage(pagerState.currentPage)
            if (dragEpoch != selected) {
                syncingFromPager = true
                selected = dragEpoch
                syncingFromPager = false
            }
        }
    }
    LaunchedEffect(mode, selected, todayEpoch) {
        if (mode == ScheduleMode.DAY && !syncingFromPager && !pagerState.isScrollInProgress) {
            val targetPage = pageForEpoch(selected)
            if (pagerState.settledPage != targetPage && pagerState.currentPage != targetPage) {
                pagerState.scrollToPage(targetPage)
            }
        }
    }

    var jump by rememberSaveable { mutableStateOf(false) }
    val date = remember(selected) { LocalDate.ofEpochDay(selected) }
    val monday = remember(date) { date.monday() }
    val days = remember(monday) { (0L..6L).map(monday::plusDays) }
    val dayState = liveState.status
    val todayGrades = remember(data.grades, today) { data.grades.filter { it.epochDay == todayEpoch } }
    val pendingTasks = remember(data.homework) { data.homework.count { !it.done && !it.archived } }

    Column(Modifier.fillMaxSize().background(c.background)) {
        Column(
            Modifier
                .fillMaxWidth()
                .widthIn(max = 720.dp)
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = FlowSpace.gutter)
                .padding(top = FlowSpace.small, bottom = FlowSpace.tiny)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ActionIcon(Glyph.BACK, copyText(R.string.copy_predyduschaya_nedelya)) {
                    navigateToDate(date.minusWeeks(1).toEpochDay())
                }
                TextButton({ haptics.openElement(); jump = true }, Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                    Text("${dateShort(monday)} — ${dateShort(monday.plusDays(6))}")
                }
                ActionIcon(Glyph.NEXT, copyText(R.string.copy_sleduyuschaya_nedelya)) {
                    navigateToDate(date.plusWeeks(1).toEpochDay())
                }
                TextButton({
                    haptics.select()
                    mode = if (mode == ScheduleMode.DAY) ScheduleMode.WEEK else ScheduleMode.DAY
                }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text(copyText(if (mode == ScheduleMode.DAY) R.string.copy_nedelya_2 else R.string.copy_den))
                }
            }
            WeekStrip(days, date) {
                navigateToDate(it.toEpochDay(), switchToDay = true)
            }
        }
        if (mode == ScheduleMode.DAY) {
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1,
                key = { page -> epochForPage(page) },
                modifier = Modifier.fillMaxWidth().weight(1f)
            ) { page ->
                val pageEpoch = epochForPage(page)
                val pageDate = remember(pageEpoch) { LocalDate.ofEpochDay(pageEpoch) }
                val isTodayPage = pageDate == today
                val exception = remember(data.overrides, pageEpoch) { data.overrides.firstOrNull { it.epochDay == pageEpoch } }
                val rows = remember(data, pageDate) { data.day(pageDate) }
                val gradesByLesson = remember(data, pageDate, rows) {
                    rows.associate { it.lesson.id to data.gradesForLesson(it, pageDate, rows) }
                }
                FlowPage(topPadding = FlowSpace.tiny, itemSpacing = FlowSpace.small) {
                    if (isTodayPage) {
                        if (dayState.phase in setOf(Phase.BEFORE, Phase.LESSON, Phase.BREAK, Phase.WAITING, Phase.AFTER)) item("live-hero") {
                            if (data.config.animations) {
                                AnimatedContent(
                                    dayState.phase,
                                    transitionSpec = { fadeIn(tween(FlowMotion.enterMillis)) togetherWith fadeOut(tween(FlowMotion.exitMillis)) },
                                    label = "lesson phase"
                                ) { phase -> DayHero(data, effectiveTime, dayState, phase, openSchedule = null, liveState = liveState) }
                            } else {
                                DayHero(data, effectiveTime, dayState, dayState.phase, openSchedule = null, liveState = liveState)
                            }
                        }
                        val next = dayState.next
                        if (next != null && dayState.phase == Phase.LESSON) item("next-lesson") {
                            Panel(Modifier.clickable { haptics.openElement(); openLesson(next.lesson.id, pageDate) }) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)) {
                                    data.subject(next.lesson.subjectId)?.let { SubjectMark(it, 36.dp) } ?: SymbolTile(Glyph.CLOCK)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Caption(sessionText(R.string.copy_sleduyuschiy_urok))
                                        Text(data.subject(next.lesson.subjectId)?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                                        Caption(listOfNotNull(
                                            app.schoolflow.domain.RoomFormat.formatRoomShort(next.lesson.room).takeIf { it.isNotBlank() },
                                            next.lesson.teacher.takeIf { it.isNotBlank() },
                                            copyText(R.string.copy_min_2, next.duration)
                                        ).joinToString(" · "))
                                    }
                                    NumberText(minuteText(next.start), 20, color = c.accent)
                                }
                            }
                        }
                    }
                    item("day-label") {
                        Section(dateFull(pageDate), listOfNotNull(
                            if (rows.isEmpty()) sessionText(R.string.copy_uroki_ne_zaplanirovany)
                            else sessionText(R.string.schedule_day_summary, rows.size),
                            copyText(R.string.copy_razovoe_izmenenie).takeIf { exception != null }
                        ).joinToString(" · ")) {
                            ActionIcon(Glyph.EDIT, copyText(R.string.copy_redaktirovat_den)) { onEditDay(EditDay(pageDate.dayOfWeek.value)) }
                        }
                    }
                    if (rows.isEmpty()) item("empty") {
                        Empty(Glyph.CALENDAR, copyText(R.string.copy_svobodnyy_den), sessionText(R.string.copy_dobav_te_uroki_v_shablon_nedeli_ili_izmenite_etu_datu),
                            sessionText(R.string.copy_nastroit_uroki)) { onEditDay(EditDay(pageDate.dayOfWeek.value)) }
                    }
                    items(rows, key = { it.lesson.id }) { row ->
                        Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                            LessonRow(data, row, isTodayPage && effectiveTime >= row.startAt(effectiveTime) && effectiveTime < row.endAt(effectiveTime),
                                pageDate < today || isTodayPage && effectiveTime >= row.endAt(effectiveTime), gradesByLesson[row.lesson.id].orEmpty()) {
                                haptics.openElement()
                                openLesson(row.lesson.id, pageDate)
                            }
                            row.breakAfter?.let { BreakRow(it, isTodayPage && effectiveTime >= it.startAt(effectiveTime) && effectiveTime < it.endAt(effectiveTime)) }
                        }
                    }
                    if (isTodayPage && showAccountUpgradePrompt && !offerSetup) item("sf-account-upgrade-prompt") {
                        Panel {
                            Section("SchoolFlow Account 1.0", "Появились друзья, мессенджер и совместное расписание")
                            Quiet("Создайте аккаунт по @логину и паролю, чтобы общаться с друзьями и синхронизировать данные. Или продолжайте пользоваться локально.")
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                                TextButton(onOpenAccountUpgrade, contentPadding = PaddingValues(0.dp)) {
                                    Text("Создать аккаунт")
                                }
                                TextButton(onDismissAccountUpgrade, contentPadding = PaddingValues(0.dp)) {
                                    Text("Позже", color = c.secondary)
                                }
                            }
                        }
                    }
                    if (isTodayPage && offerSetup) item("setup-offer") {
                        Panel {
                            Text(copyText(R.string.setup_edit_schedule), style = MaterialTheme.typography.titleLarge)
                            Quiet(copyText(if (resumeSetup) R.string.setup_resume_description else R.string.setup_welcome_description))
                            TextButton(openSetup, contentPadding = PaddingValues(0.dp)) {
                                Text(copyText(if (resumeSetup) R.string.setup_resume else R.string.setup_start))
                            }
                        }
                    }
                    item("edit-override") {
                        TextButton({ haptics.tap(); onEditDay(EditDay(pageDate.dayOfWeek.value, pageDate)) }, Modifier.fillMaxWidth()) {
                            Text(copyText(R.string.copy_izmenit_tol_ko_etu_datu))
                        }
                    }
                    if (isTodayPage) {
                        item("day-overview") {
                            Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                                Section(copyText(R.string.copy_den_v_tsifrah))
                                Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                                    DayMetric(sessionText(R.string.copy_ostalos_urokov), dayState.remainingLessons.toString(), Modifier.weight(1f))
                                    val remaining = secondsLeft(effectiveTime, dayState.lastEnd)
                                    DayMetric(sessionText(R.string.copy_do_kontsa_zanyatiy), if (remaining > 0) durationLabel(remaining) else "—", Modifier.weight(1f))
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                                    DayMetric(
                                        copyText(R.string.copy_sredniy_ball_2),
                                        score(data.average(todayGrades), data.config.decimals),
                                        Modifier.weight(1f).clip(FlowShape.small).clickable(onClick = openGrades),
                                        if (todayGrades.isEmpty()) copyText(R.string.copy_net_otsenok) else null
                                    )
                                    DayMetric(
                                        copyText(R.string.copy_otkrytye_zadaniya),
                                        pendingTasks.toString(),
                                        Modifier.weight(1f).clip(FlowShape.small).clickable(onClick = openTasks)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            FlowPage(topPadding = FlowSpace.tiny, itemSpacing = FlowSpace.small) {
                item("week-overview") {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        if (maxWidth >= 660.dp) Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.gutter)) {
                            days.chunked(4).forEach { group ->
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FlowSpace.gutter)) {
                                    group.forEach { day -> WeekDay(data, day, today, effectiveTime) { haptics.daySwitch(); navigateToDate(day.toEpochDay(), switchToDay = true, animate = false) } }
                                }
                            }
                        } else Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.compact)) {
                            days.forEach { day -> WeekDay(data, day, today, effectiveTime) { haptics.daySwitch(); navigateToDate(day.toEpochDay(), switchToDay = true, animate = false) } }
                        }
                    }
                }
            }
        }
    }
    if (jump) FlowSheet(copyText(R.string.copy_pereyti_k_date), { jump = false }) {
        DayField(copyText(R.string.copy_data), date) { navigateToDate(it.toEpochDay()); jump = false }
        TextButton({ navigateToDate(todayEpoch, switchToDay = true); jump = false }) {
            Text(copyText(R.string.copy_segodnya))
        }
    }
}

@Composable
private fun WeekDay(data: SchoolData, date: LocalDate, today: LocalDate, now: ZonedDateTime, open: () -> Unit) {
    val rows = remember(data, date) { data.day(date) }
    val accent = LocalFlow.current.accent
    Panel(Modifier.clickable(onClick = open), hero = date == today) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(weekdays[date.dayOfWeek.value - 1], style = MaterialTheme.typography.titleMedium)
                Caption(dateShort(date))
            }
            FlowIcon(Glyph.NEXT, LocalFlow.current.secondary)
        }
        if (rows.isEmpty()) Quiet(copyText(R.string.copy_vyhodnoy))
        rows.forEach { row ->
            val timing = row.timingOn(date, now)
            val current = timing == LessonTiming.CURRENT
            val finished = timing == LessonTiming.FINISHED
            val subject = data.subject(row.lesson.subjectId)
            val roomShort = app.schoolflow.domain.RoomFormat.formatRoomShort(row.lesson.room)
            Row(
                Modifier.fillMaxWidth().alpha(if (finished) .78f else 1f),
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Caption(minuteText(row.start), Modifier.widthIn(min = 40.dp), if (current) accent else LocalFlow.current.secondary)
                if (subject != null) {
                    if (finished) SubjectIcon(subject.icon, LocalFlow.current.secondary, Modifier.size(22.dp))
                    else SubjectMark(subject, 22.dp)
                }
                Text(
                    subject?.name.orEmpty(),
                    modifier = Modifier.weight(1f),
                    color = if (current) accent else if (finished) LocalFlow.current.secondary else LocalFlow.current.text,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                if (row.lesson.replaced) {
                    Caption("Замена", color = LocalFlow.current.amber)
                }
                if (roomShort.isNotBlank()) {
                    Caption(roomShort, color = LocalFlow.current.secondary)
                }
            }
        }
    }
}


@Composable
internal fun WeekStrip(days: List<LocalDate>, selected: LocalDate, onSelect: (LocalDate) -> Unit) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val labels = shortWeekdays
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth < 252.dp) 4 else 7
        Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
            days.chunked(columns).forEach { group ->
                Row {
                    group.forEach { day ->
                        val active = day == selected
                        Box(
                            Modifier.weight(1f).heightIn(min = FlowSpace.row).clip(FlowShape.small)
                                .selectable(active, role = Role.Tab) {
                                    if (!active) haptics.daySwitch() else haptics.select()
                                    onSelect(day)
                                }
                                .semanticsLabel(dateFull(day)).padding(vertical = FlowSpace.tiny),
                            contentAlignment = Alignment.Center
                        ) {
                            val dayLabelColor by androidx.compose.animation.animateColorAsState(
                                targetValue = if (active) c.accent else c.secondary,
                                animationSpec = androidx.compose.animation.core.tween(180),
                                label = "week_day_label"
                            )
                            val dayNumColor by androidx.compose.animation.animateColorAsState(
                                targetValue = if (active) c.accent else c.text,
                                animationSpec = androidx.compose.animation.core.tween(180),
                                label = "week_day_num"
                            )
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Caption(labels[day.dayOfWeek.value - 1], color = dayLabelColor)
                                Text(day.dayOfMonth.toString(), style = MaterialTheme.typography.titleMedium,
                                    color = dayNumColor)
                            }
                        }
                    }
                    repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}
