package app.schoolflow.ui

import app.schoolflow.copyText
import app.schoolflow.sessionText
import app.schoolflow.R

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Color
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.domain.*
import java.time.LocalDate
import java.time.ZonedDateTime

@Composable
fun TodayScreen(data: SchoolData, now: ZonedDateTime, offerSetup: Boolean, resumeSetup: Boolean, openSetup: () -> Unit,
                openSchedule: (LocalDate) -> Unit, openLesson: (String, LocalDate) -> Unit) {
    val c = LocalFlow.current
    val today = now.toLocalDate()
    var pickedDay by rememberSaveable { mutableLongStateOf(Long.MIN_VALUE) }
    val date = if (pickedDay == Long.MIN_VALUE) today else LocalDate.ofEpochDay(pickedDay)
    val todaySelected = date == today
    val showSchedule = { openSchedule(date) }
    val state = remember(data, now) { data.status(now) }
    val dayRows = remember(data, date) { data.day(date) }
    val todayGrades = remember(data, date) { data.grades.filter { it.epochDay == date.toEpochDay() } }
    val pending = remember(data.homework) { data.homework.count { !it.done && !it.archived } }
    FlowPage {
        item("header") {
            FlowTitle(if (todaySelected) copyText(R.string.copy_segodnya) else weekdays[date.dayOfWeek.value - 1],
                dateLabel(date)) {
                ActionIcon(Glyph.CALENDAR, copyText(R.string.copy_otkryt_raspisanie), onClick = showSchedule)
            }
        }
        item("week-strip") {
            val days = (0L..6L).map(date.monday()::plusDays)
            WeekStrip(days, date) { pickedDay = if (it == today) Long.MIN_VALUE else it.toEpochDay() }
        }
        if (todaySelected) item("live") {
            if (data.config.animations) {
                AnimatedContent(state.phase, transitionSpec = { fadeIn(tween(FlowMotion.enterMillis)) togetherWith fadeOut(tween(FlowMotion.exitMillis)) },
                    label = "lesson phase") { phase -> DayHero(data, now, state, phase, showSchedule) }
            } else DayHero(data, now, state, state.phase, showSchedule)
        }
        if (offerSetup && todaySelected) item("setup") {
            Panel {
                Text(copyText(R.string.setup_edit_schedule), style = MaterialTheme.typography.titleLarge)
                Quiet(copyText(if (resumeSetup) R.string.setup_resume_description else R.string.setup_welcome_description))
                TextButton(openSetup, contentPadding = PaddingValues(0.dp)) {
                    Text(copyText(if (resumeSetup) R.string.setup_resume else R.string.setup_start))
                }
            }
        }
        val next = state.next
        if (next != null && todaySelected) item("next") {
            Panel(Modifier.clickable { openLesson(next.lesson.id, date) }) {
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
        if (todaySelected) item("overview") {
            Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                Section(copyText(R.string.copy_den_v_tsifrah))
                Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    DayMetric(sessionText(R.string.copy_ostalos_urokov), state.remainingLessons.toString(), Modifier.weight(1f))
                    val remaining = secondsLeft(now, state.lastEnd)
                    DayMetric(sessionText(R.string.copy_do_kontsa_zanyatiy), if (remaining > 0) durationLabel(remaining) else "—", Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    DayMetric(copyText(R.string.copy_sredniy_ball_2), score(data.average(todayGrades), data.config.decimals), Modifier.weight(1f),
                        if (todayGrades.isEmpty()) copyText(R.string.copy_net_otsenok) else null)
                    DayMetric(copyText(R.string.copy_otkrytye_zadaniya), pending.toString(), Modifier.weight(1f))
                }
            }
        }
        item("timeline-title") {
            Section(if (todaySelected) copyText(R.string.copy_raspisanie_na_segodnya) else sessionText(R.string.schedule_on_day)) {
                TextButton(if (todaySelected) showSchedule else ({ pickedDay = Long.MIN_VALUE })) {
                    Text(copyText(if (todaySelected) R.string.copy_k_nedele else R.string.copy_segodnya))
                }
            }
        }
        if (dayRows.isEmpty()) item("timeline-empty") {
            Empty(Glyph.CALENDAR, copyText(R.string.copy_svobodnyy_den), copyText(R.string.copy_raspisanie_i_razovye_izmeneniya_dostupny_v_kalendare))
        }
        itemsIndexed(dayRows, key = { _, row -> row.lesson.id }) { _, row ->
            val past = date < today || todaySelected && now >= row.endAt(now)
            val active = todaySelected && state.current?.lesson?.id == row.lesson.id
            val grades = data.gradesForLesson(row, date, dayRows)
            Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                LessonRow(data, row, active, past, grades) { openLesson(row.lesson.id, date) }
                row.breakAfter?.let { BreakRow(it, todaySelected && state.activeBreak == it) }
            }
        }
    }
}

@Composable
internal fun SymbolTile(glyph: Glyph) {
    val c = LocalFlow.current
    FlowIcon(glyph, c.secondary)
}

@Composable
internal fun DayMetric(label: String, value: String, modifier: Modifier, note: String? = null) {
    Column(modifier.padding(vertical = FlowSpace.small), verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
        Caption(label)
        NumberText(value, 23)
        if (note != null) Caption(note)
    }
}

@Composable
internal fun DayHero(
    data: SchoolData,
    now: ZonedDateTime,
    state: DayStatus,
    phase: Phase,
    openSchedule: (() -> Unit)? = null,
    liveState: ScheduleLiveState? = null
) {
    val c = LocalFlow.current
    val effectiveLive = liveState ?: LocalScheduleState.current
    val accentColor = c.scheduleAccent(ScheduleStateCoordinator.accentRoleFor(phase))
    val row = if (phase == Phase.LESSON) state.current else state.next
    val subject = row?.lesson?.subjectId?.let(data::subject)
    Panel(hero = true) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
            Tag(when (phase) {
                Phase.LESSON -> sessionText(R.string.copy_seychas_idet_urok)
                Phase.BREAK -> copyText(R.string.copy_peremena)
                Phase.WAITING -> sessionText(R.string.schedule_until_lesson)
                Phase.BEFORE -> sessionText(R.string.copy_do_nachala_zanyatiy)
                Phase.AFTER -> copyText(R.string.copy_den_zavershen)
                Phase.FREE -> if (!state.configured) copyText(R.string.copy_raspisanie) else copyText(R.string.copy_svobodnyy_den)
            }, color = accentColor, dot = phase == Phase.LESSON || phase == Phase.BREAK)
            Spacer(Modifier.weight(1f))
            if (row != null) Caption(sessionText(R.string.copy_urok, row.lesson.position), color = accentColor)
            else FlowIcon(AppIconRegistry.glyphForPhase(phase), accentColor)
        }
        when (phase) {
            Phase.LESSON, Phase.BREAK, Phase.WAITING, Phase.BEFORE -> {
                if (subject != null) {
                    Text(subject.name, style = MaterialTheme.typography.titleLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact), verticalAlignment = Alignment.CenterVertically) {
                        Caption("${minuteText(row.start)}–${minuteText(row.end)}", color = accentColor)
                        val roomLabel = app.schoolflow.domain.RoomFormat.formatRoomFull(row.lesson.room)
                        if (roomLabel.isNotBlank()) Text(
                            text = roomLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = c.secondary,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                    if (row.lesson.teacher.isNotBlank()) {
                        Text(
                            text = row.lesson.teacher,
                            style = MaterialTheme.typography.bodySmall,
                            color = c.secondary,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    }
                    if (row.lesson.replaced || row.lesson.replacementNote.isNotBlank()) {
                        Caption(
                            text = row.lesson.replacementNote.ifBlank { "Замена в расписании" },
                            color = c.amber
                        )
                    }
                    val until = state.countdownEnd
                    Countdown(
                        initial = now,
                        boundary = until,
                        active = state.current.takeIf { phase == Phase.LESSON },
                        phase = phase,
                        duration = state.eventDurationSeconds(),
                        liveState = effectiveLive
                    )
                }
            }
            Phase.AFTER, Phase.FREE -> {
                Text(if (phase == Phase.AFTER) sessionText(R.string.copy_zanyatiya_zakonchilis) else sessionText(R.string.copy_segodnya_bez_urokov),
                    style = MaterialTheme.typography.headlineMedium)
                val nextDay = state.nextStudyDay
                Quiet(if (nextDay != null) copyText(R.string.copy_sleduyuschiy_uchebnyy_den, dateFull(nextDay.date), minuteText(nextDay.first.start))
                    else if (data.lessons.isEmpty()) copyText(R.string.copy_dobav_te_predmety_i_sostav_te_uchebnuyu_nedelyu)
                    else sessionText(R.string.copy_blizhayshie_zanyatiya_poka_ne_zaplanirovany))
                if (openSchedule != null) {
                    TextButton(openSchedule, contentPadding = PaddingValues(0.dp)) { Text(copyText(R.string.copy_otkryt_raspisanie)) }
                }
            }
        }
    }
}

@Composable
private fun Countdown(
    initial: ZonedDateTime,
    boundary: ZonedDateTime?,
    active: TimedLesson?,
    phase: Phase,
    duration: Long?,
    liveState: ScheduleLiveState? = null
) {
    val c = LocalFlow.current
    val synchronized = liveState?.takeIf { it.phase == phase }
    val remaining = synchronized?.remainingSeconds
        ?: ScheduleStateCoordinator.displaySeconds(ScheduleStateCoordinator.remainingMillis(initial, boundary))
    val time = synchronized?.formattedCountdown
        ?: ScheduleStateCoordinator.formatCountdownMmSs(remaining)
    val progress = synchronized?.progressFraction ?: active?.let { elapsedFraction(initial, it) }
    val color = animateColorAsState(
        targetValue = c.scheduleAccent(ScheduleStateCoordinator.accentRoleFor(phase)),
        animationSpec = tween(if (LocalSchoolConfig.current.animations) 220 else 0),
        label = "countdown tone"
    ).value
    val label = sessionText(when (phase) {
        Phase.LESSON -> R.string.copy_do_kontsa_uroka
        Phase.BREAK -> R.string.schedule_break_countdown
        else -> R.string.copy_do_sleduyuschego_uroka
    })
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale
        if (maxWidth < 290.dp || scale > 1.25f) {
            Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
                NumberText(time, if (scale > 1.5f) 34 else 44, color = color)
                Caption(label)
            }
        } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
            NumberText(time, 48, Modifier.weight(1f), color = color)
            Caption(label, Modifier.widthIn(max = 112.dp))
        }
    }
    if (progress != null) {
        Progress(progress, color = color)
        if (phase == Phase.LESSON) {
            Caption(sessionText(R.string.copy_proshlo_uroka, (progress * 100).toInt()))
        }
    }
}

@Composable
fun LessonRow(data: SchoolData, row: TimedLesson, active: Boolean, past: Boolean,
              grades: List<GradeEntity> = emptyList(), open: () -> Unit) {
    val c = LocalFlow.current
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = FlowSpace.row)
                .clip(FlowShape.control)
                .background(if (active) c.surface else c.background)
                .springClickable(pressedScale = 0.98f, onClick = open)
                .padding(vertical = FlowSpace.compact),
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(min = 52.dp)) {
                NumberText(minuteText(row.start), 15, color = if (active) Color(StudyTimeTone.ACTIVE.color(onLight = c.isLight)) else if (past) c.secondary else c.text)
                Caption(minuteText(row.end))
                Caption(copyText(R.string.copy_min_2, row.duration))
            }
            Box(Modifier.size(FlowSpace.tiny).background(if (active) Color(StudyTimeTone.ACTIVE.color(onLight = c.isLight)) else c.line, CircleShape))
            val subject = data.subject(row.lesson.subjectId)
            if (subject != null) {
                if (past) SubjectIcon(subject.icon, c.secondary, Modifier.size(28.dp))
                else SubjectMark(subject, 28.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
                Text("${row.lesson.position}. ${subject?.name.orEmpty()}",
                    color = if (past) c.secondary else c.text, style = MaterialTheme.typography.titleMedium)
                val info = listOfNotNull(
                    app.schoolflow.domain.RoomFormat.formatRoomShort(row.lesson.room).takeIf { it.isNotBlank() },
                    if (active) copyText(R.string.copy_seychas) else if (past) sessionText(R.string.copy_zavershen) else copyText(R.string.schedule_upcoming)
                )
                if (info.isNotEmpty()) Caption(info.joinToString(" · "), color = if (active) c.accent else c.secondary)
                if (row.lesson.teacher.isNotBlank()) {
                    Text(
                        text = row.lesson.teacher,
                        style = MaterialTheme.typography.bodySmall,
                        color = c.secondary,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
                if (row.lesson.replaced || row.lesson.replacementNote.isNotBlank()) {
                    Caption(
                        text = row.lesson.replacementNote.ifBlank { "Замена" },
                        color = if (past) c.secondary else c.amber
                    )
                }
                if (grades.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    grades.take(5).forEach { grade ->
                        GradeBadge(
                            grade = grade,
                            visualSize = 30.dp,
                            fontSizeSp = 14,
                            cornerRadius = 8.dp,
                            showWeight = false
                        )
                    }
                    if (grades.size > 5) Caption("+${grades.size - 5}")
                }
            }
            FlowIcon(Glyph.NEXT, c.secondary)
        }
        FlowDivider()
    }
}

@Composable
internal fun BreakRow(pause: TimedBreak, active: Boolean) {
    val c = LocalFlow.current
    val tint = if (active) c.scheduleAccent(ScheduleAccentRole.BREAK_YELLOW) else c.secondary
    Row(
        Modifier.fillMaxWidth().padding(horizontal = FlowSpace.compact, vertical = FlowSpace.tiny),
        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FlowIcon(if (active) Glyph.BREAK_TIMER else Glyph.CLOCK, tint, Modifier.size(FlowSpace.icon))
        Caption(
            copyText(R.string.schedule_break_range, minuteText(pause.start), minuteText(pause.end), pause.duration),
            color = tint
        )
    }
}

@Composable
fun LessonDetail(data: SchoolData, id: String, date: LocalDate, back: () -> Unit,
                 task: (HomeworkRequest) -> Unit, openGrade: (String) -> Unit) {
    val row = data.day(date).firstOrNull { it.lesson.id == id }
    val lesson = row?.lesson ?: data.lessons.firstOrNull { it.id == id }
    FlowPage {
        item {
            FlowTitle(lesson?.let { data.subject(it.subjectId)?.name } ?: sessionText(R.string.copy_urok_2),
                dateFull(date), back)
        }
        if (lesson == null) item { Empty(Glyph.BOOK, sessionText(R.string.copy_urok_nedostupen), copyText(R.string.copy_zapis_mogla_izmenit_sya_posle_redaktirovaniya_raspisaniya)) }
        if (lesson != null) {
            item {
                Panel(hero = true) {
                    Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small), verticalAlignment = Alignment.CenterVertically) {
                        Tag(sessionText(R.string.copy_urok, lesson.position))
                        if (lesson.replaced || lesson.replacementNote.isNotBlank()) {
                            Tag(lesson.replacementNote.ifBlank { "Замена" }, color = LocalFlow.current.amber, dot = true)
                        }
                    }
                    if (row != null) Text("${minuteText(row.start)}–${minuteText(row.end)}", style = MaterialTheme.typography.titleLarge)
                    val detailRoom = app.schoolflow.domain.RoomFormat.formatRoomFull(lesson.room)
                    if (detailRoom.isNotBlank()) Quiet(detailRoom)
                    if (lesson.teacher.isNotBlank()) Quiet(copyText(R.string.copy_uchitel_2, lesson.teacher))
                    if (lesson.notes.isNotBlank()) Text(lesson.notes)
                }
            }
            item {
                TextButton({ task(HomeworkRequest(lesson.subjectId)) }, Modifier.fillMaxWidth()) { Text(copyText(R.string.copy_dobavit_zadanie)) }
            }
            val entries = if (row == null) emptyList() else data.gradesForLesson(row, date, data.day(date))
            if (entries.isNotEmpty()) item {
                Section(sessionText(R.string.copy_otsenki_na_uroke))
                Panel {
                    entries.forEach { grade ->
                        Row(Modifier.fillMaxWidth().heightIn(min = FlowSpace.touch).journalClick { openGrade(grade.id) },
                            horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact), verticalAlignment = Alignment.CenterVertically) {
                            GradeBadge(
                                grade = grade,
                                visualSize = 36.dp,
                                fontSizeSp = 16,
                                cornerRadius = 9.dp,
                                showWeight = true
                            )
                            Quiet(data.gradeTypes.firstOrNull { it.id == grade.typeId }?.let { typeName(it, data.config.sessionKind) }.orEmpty())
                        }
                    }
                }
            }
        }
    }
}

internal fun durationLabel(seconds: Long): String {
    val hours = seconds / 3600
    val mins = (seconds % 3600 / 60).coerceAtLeast(if (hours == 0L) 1 else 0)
    return if (hours > 0) copyText(R.string.copy_ch_min, hours, mins) else copyText(R.string.copy_min_2, mins)
}
