package app.schoolflow.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.text
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SessionKind
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.SchoolViewModel
import app.schoolflow.domain.*

@Composable
internal fun ScheduleWelcome(start: () -> Unit, later: () -> Unit) {
    Column(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        FlowPage(Modifier.weight(1f)) {
            item {
                Column(Modifier.padding(top = FlowSpace.block), verticalArrangement = Arrangement.spacedBy(FlowSpace.gutter)) {
                    FlowIcon(Glyph.CALENDAR, LocalFlow.current.accent, Modifier.size(FlowSpace.section))
                    FlowTitle(copyText(R.string.setup_welcome))
                    Quiet(copyText(R.string.setup_welcome_description))
                }
            }
        }
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(FlowSpace.gutter)) {
            MainButton(copyText(R.string.setup_start), onClick = start)
            TextButton(later, Modifier.fillMaxWidth()) { Text(copyText(R.string.setup_later)) }
        }
    }
}

private val stepTitles = mapOf(
    SetupStep.KIND to R.string.setup_kind,
    SetupStep.DAYS to R.string.copy_uchebnye_dni,
    SetupStep.COUNTS to R.string.setup_counts,
    SetupStep.TIMES to R.string.setup_times,
    SetupStep.BREAKS to R.string.setup_breaks,
    SetupStep.SUBJECTS to R.string.copy_predmety,
    SetupStep.REVIEW to R.string.setup_review
)

internal fun sessionKindLabel(kind: SessionKind) =
    copyText(if (kind == SessionKind.LESSONS) R.string.setup_lessons else R.string.setup_pairs)

@Composable
internal fun ScheduleWizard(
    data: SchoolData,
    vm: SchoolViewModel,
    draft: ScheduleDraft,
    saving: Boolean,
    error: String?,
    update: ((ScheduleDraft) -> ScheduleDraft) -> Unit,
    openAiImport: () -> Unit = {},
    save: () -> Unit
) {
    val step = draft.step
    val days = draft.selectedDays.sorted()
    val perDay = step in listOf(SetupStep.TIMES, SetupStep.BREAKS, SetupStep.SUBJECTS)
    val weekday = draft.activeWeekday?.takeIf { it in days } ?: days.firstOrNull() ?: 1
    val current = draft.day(weekday)
    val nextDay = days.getOrNull(days.indexOf(weekday) + 1).takeIf { perDay }
    var copying by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val previousStep = SetupStep.entries.getOrNull(step.ordinal - 1)
    val pause = { update { it.copy(open = false) } }
    val back = {
        focus.clearFocus()
        if (previousStep == null) pause() else update { it.copy(step = previousStep) }
    }
    val ready = when {
        nextDay == null -> draft.canContinue()
        step == SetupStep.TIMES -> current.timetable(includeBreaks = false) != null
        step == SetupStep.BREAKS -> current.timetable() != null
        else -> (0 until (current.count ?: 0)).all { current.subject(it).trim().length in 1..200 }
    }

    BackHandler(enabled = !copying) { if (!saving) back() }
    Column(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        key(step, weekday.takeIf { perDay }) {
            FlowPage(Modifier.weight(1f)) {
                item("header") {
                    FlowGroup {
                        FlowTitle(draft.kind.text(stepTitles.getValue(step)), copyText(R.string.setup_progress, step.ordinal + 1, SetupStep.entries.size)) {
                            ActionIcon(Glyph.CLOSE, copyText(R.string.setup_pause), enabled = !saving, onClick = pause)
                        }
                        val progress = (step.ordinal + 1f) / SetupStep.entries.size
                        Progress(progress, modifier = Modifier.progressSemantics(progress))
                        if (step == SetupStep.KIND) Quiet(copyText(R.string.setup_kind_description))
                        if (step == SetupStep.DAYS) Quiet(draft.kind.text(R.string.setup_days_description))
                        if (step == SetupStep.COUNTS && days.size > 1)
                            TextButton({ copying = true }) { Text(copyText(R.string.setup_copy_day)) }
                    }
                }
                when (step) {
                    SetupStep.KIND -> item("kind") {
                        FlowGroup {
                            Section("Способ заполнения расписания", "Выберите ручную пошаговую настройку или импорт по скриншотам.")
                            Panel {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                                ) {
                                    SymbolTile(Glyph.SPARKLE)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("Автоматическое заполнение с помощью ИИ", style = MaterialTheme.typography.titleMedium)
                                        Caption("Загрузите скриншоты МЭШ, электронного дневника, таблицы или фото расписания.")
                                    }
                                }
                                TextButton(onClick = openAiImport, contentPadding = PaddingValues(0.dp)) {
                                    Text("Заполнить по скриншотам →")
                                }
                            }
                            Section("Ручная настройка", "Выберите формат занятий для пошагового заполнения.")
                            Choices(SessionKind.entries, draft.kind, { sessionKindLabel(it) }) { kind ->
                                update { it.copy(kind = kind) }
                            }
                        }
                    }
                    SetupStep.DAYS -> items((1..7).toList(), key = { it }) { day ->
                        SwitchLine(weekdays[day - 1], day in draft.selectedDays) { checked ->
                            update { state -> state.copy(selectedDays =
                                if (checked) state.selectedDays + day else state.selectedDays - day) }
                        }
                    }
                    SetupStep.COUNTS -> items(days, key = { it }) { day ->
                        val settings = draft.day(day)
                        FlowGroup {
                            Section(weekdays[day - 1])
                            Field(draft.kind.text(R.string.schedule_lesson_count), settings.countText,
                                { value -> update { it.editDay(day) { row -> row.copy(countText = value.take(2)) } } },
                                keyboard = KeyboardType.Number, error = settings.count == null)
                        }
                    }
                    SetupStep.TIMES, SetupStep.BREAKS, SetupStep.SUBJECTS -> {
                        item("days") {
                            FlowGroup {
                                SelectField(copyText(R.string.setup_day_choice), days, weekday, { weekdays[it - 1] }) {
                                    focus.clearFocus()
                                    update { state -> state.copy(activeWeekday = it) }
                                }
                                if (days.size > 1) TextButton({ copying = true }) { Text(copyText(R.string.setup_copy_day)) }
                            }
                        }
                        fun edit(change: (SetupDay) -> SetupDay) = update { it.editDay(weekday, change) }
                        when (step) {
                            SetupStep.TIMES -> item("times") { LessonTimes(draft.kind, current, ::edit) }
                            SetupStep.BREAKS -> item("breaks") { BreakTimes(draft.kind, current, ::edit) }
                            else -> item("subjects") {
                                SubjectFields(draft.kind, current, data, vm, ::edit)
                            }
                        }
                    }
                    SetupStep.REVIEW -> {
                        item("navigation") {
                            FlowGroup {
                                if (data.lessons.any { it.overrideId == null }) Quiet(copyText(R.string.setup_replace_existing))
                                SelectField(copyText(R.string.setup_edit_step), SetupStep.entries.dropLast(1), null,
                                    { copyText(stepTitles.getValue(it)) }) { chosen -> update { it.copy(step = chosen) } }
                                if (!ready) Text(copyText(R.string.setup_check_incomplete), color = LocalFlow.current.red)
                            }
                        }
                        items(days, key = { it }) { day ->
                            SetupDayPreview(weekday = day, kind = draft.kind, day = draft.day(day), data = data)
                        }
                    }
                }
                if (error != null) item("error") { Text(error, color = LocalFlow.current.red) }
                if (step == SetupStep.DAYS && days.isEmpty()) item("missing-days") {
                    Quiet(copyText(R.string.setup_choose_one_day))
                }
                if (perDay && nextDay == null && !ready) item("incomplete") {
                    Quiet(copyText(R.string.setup_check_all_days))
                }
            }
        }
        FlowDivider()
        Row(
            Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(FlowSpace.gutter),
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.small), verticalAlignment = Alignment.CenterVertically
        ) {
            if (previousStep != null) TextButton(onClick = back, enabled = !saving) { Text(copyText(R.string.copy_nazad)) }
            Box(Modifier.weight(1f)) {
                MainButton(
                    copyText(when {
                        step == SetupStep.REVIEW -> R.string.setup_save
                        nextDay != null -> R.string.setup_next_day
                        else -> R.string.setup_next
                    }),
                    enabled = ready && !saving
                ) {
                    focus.clearFocus()
                    when {
                        step == SetupStep.REVIEW -> save()
                        nextDay != null -> update { it.copy(activeWeekday = nextDay) }
                        else -> {
                            update { it.copy(step = SetupStep.entries[step.ordinal + 1], activeWeekday = days.firstOrNull()) }
                        }
                    }
                }
            }
        }
    }
    if (copying) SetupCopySheet(days, weekday, draft.kind, close = { copying = false }) { source, targets ->
        update { it.copyDay(source, targets) }
        copying = false
    }
}

@Composable
private fun LessonTimes(kind: SessionKind, day: SetupDay, edit: ((SetupDay) -> SetupDay) -> Unit) {
    FlowGroup {
        Field(kind.text(R.string.setup_first_lesson), day.start, { value -> edit { it.copy(start = value.take(8)) } },
            error = parseMinute(day.start)?.let { it < 1440 } != true)
        SwitchLine(kind.text(R.string.setup_varied_lessons), day.differentLengths) { enabled ->
            edit { it.copy(differentLengths = enabled) }
        }
        if (day.differentLengths) {
            repeat(day.count ?: 0) { index ->
                MinutesField(kind.text(R.string.copy_urok, index + 1), day.length(index)) { value ->
                    edit { it.copy(lengths = it.lengths + (index to value)) }
                }
            }
        } else MinutesField(kind.text(R.string.copy_prodolzhitel_nost_uroka_min), day.minutes) { value ->
            edit { it.copy(minutes = value) }
        }
        if (day.timetable(includeBreaks = false) == null)
            Quiet(kind.text(R.string.setup_time_error))
    }
}

@Composable
private fun BreakTimes(kind: SessionKind, day: SetupDay, edit: ((SetupDay) -> SetupDay) -> Unit) {
    FlowGroup {
        val count = (day.count ?: 1) - 1
        if (count == 0) {
            Quiet(kind.text(R.string.setup_no_breaks))
        } else {
            SwitchLine(copyText(R.string.setup_varied_breaks), day.differentBreaks) { enabled ->
                edit { it.copy(differentBreaks = enabled) }
            }
            if (day.differentBreaks) {
                repeat(count) { index ->
                    MinutesField(copyText(R.string.setup_between, index + 1, index + 2), day.pause(index), allowZero = true) { value ->
                        edit { it.copy(breaks = it.breaks + (index to value)) }
                    }
                }
            } else MinutesField(copyText(R.string.copy_prodolzhitel_nost_peremeny_min), day.breakMinutes, allowZero = true) { value ->
                edit { it.copy(breakMinutes = value) }
            }
            val plan = day.timetable()
            if (plan == null) Quiet(kind.text(R.string.setup_time_error))
            else Caption(kind.text(R.string.setup_finishes, minuteText(plan.last().end)))
        }
    }
}

@Composable
private fun MinutesField(label: String, value: String, allowZero: Boolean = false, change: (String) -> Unit) {
    val minimum = if (allowZero) 0 else 1
    Field(label, value, { change(it.take(4)) }, keyboard = KeyboardType.Number,
        error = value.toIntOrNull()?.let { it in minimum..1440 } != true)
}

@Composable
private fun SubjectFields(kind: SessionKind, day: SetupDay, data: SchoolData, vm: SchoolViewModel, edit: ((SetupDay) -> SetupDay) -> Unit) {
    var picker by rememberSaveable { mutableIntStateOf(-1) }
    val count = day.count ?: 0
    fun rename(index: Int, value: String) = edit { it.copy(subjects = it.subjects + (index to value.take(200))) }
    FlowGroup {
        repeat(count) { index ->
            SubjectSlot(kind.text(R.string.setup_subject_label, index + 1), day.subject(index), data) { picker = index }
        }
        if (count > 0 && data.subjects.isEmpty()) Quiet(copyText(R.string.subjects_quick_hint))
    }
    if (picker in 0 until count) {
        val index = picker
        SubjectPickerSheet(data, vm, close = { picker = -1 }, current = day.subject(index)) { name -> rename(index, name) }
    }
}

@Composable
private fun SetupDayPreview(weekday: Int, kind: SessionKind, day: SetupDay, data: SchoolData) {
    FlowGroup {
        Section(weekdays[weekday - 1], copyText(R.string.setup_count_summary,
            kind.text(R.string.schedule_lesson_count), day.count ?: 0))
        val timetable = day.timetable()
        if (timetable == null) Quiet(kind.text(R.string.setup_time_error))
        timetable?.forEachIndexed { index, meeting ->
            val name = day.subject(index).ifBlank { kind.text(R.string.setup_subject_label, index + 1) }
            val style = SubjectCatalog.styleFor(name)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact), verticalAlignment = Alignment.CenterVertically) {
                Caption("${minuteText(meeting.start)}–${minuteText(meeting.end)}")
                val subject = SubjectCatalog.existing(data.subjects, name)
                if (subject != null) SubjectMark(subject, 24.dp) else SubjectMark(style.color, style.icon, 24.dp)
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            }
            if (index < timetable.lastIndex) Caption(copyText(R.string.setup_break_summary, meeting.breakMinutes))
            FlowDivider()
        }
    }
}

@Composable
private fun SetupCopySheet(days: List<Int>, initial: Int, kind: SessionKind, close: () -> Unit, copy: (Int, Set<Int>) -> Unit) {
    var source by rememberSaveable { mutableIntStateOf(initial) }
    var targets by rememberSaveable { mutableIntStateOf(0) }
    FlowSheet(copyText(R.string.setup_copy_day), close, kind.text(R.string.setup_copy_description)) {
        SelectField(copyText(R.string.setup_copy_source), days, source, { weekdays[it - 1] }) {
            source = it
            targets = targets and (1 shl it).inv()
        }
        days.filter { it != source }.forEach { day ->
            val bit = 1 shl day
            SwitchLine(weekdays[day - 1], targets and bit != 0) { selected ->
                targets = if (selected) targets or bit else targets and bit.inv()
            }
        }
        MainButton(copyText(R.string.copy_kopirovat), targets != 0) {
            copy(source, days.filter { it != source && targets and (1 shl it) != 0 }.toSet())
        }
    }
}
