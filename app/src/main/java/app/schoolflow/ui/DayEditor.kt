package app.schoolflow.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.copyText
import app.schoolflow.sessionText
import app.schoolflow.data.*
import app.schoolflow.domain.*
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs

@Serializable
internal data class TimeDraft(val start: String = "", val end: String = "", val pauseStart: String = "", val pauseEnd: String = "") {
    val interval: TimedBreak? get() = parseInterval(start, end)
    val pause: TimedBreak? get() = parseInterval(pauseStart, pauseEnd)
    val validPause: Boolean get() = pauseStart.isBlank() && pauseEnd.isBlank() || pause != null
}

private fun parseInterval(start: String, end: String): TimedBreak? {
    val from = parseMinute(start) ?: return null
    val to = parseMinute(end) ?: return null
    return if (from < to) TimedBreak(from, to) else null
}

internal fun <T> validTimes(rows: List<T>, time: (T) -> TimeDraft): Boolean {
    val times = rows.map(time)
    if (times.any { it.interval == null || !it.validPause } || times.lastOrNull()?.pause != null) return false
    return times.zipWithNext().all { (left, right) ->
        val end = checkNotNull(left.interval).end
        val start = checkNotNull(right.interval).start
        val pause = left.pause
        end <= start && (pause == null || pause.start >= end && pause.end <= start)
    }
}

@Serializable
private data class LessonDraft(val row: LessonEntity, val subject: String, val time: TimeDraft)

private val draftsSaver = Saver<List<LessonDraft>, String>(
    save = { BackupFormat.json.encodeToString(it) },
    restore = { BackupFormat.json.decodeFromString<List<LessonDraft>>(it) }
)

private fun TimedLesson.draft(subject: String) = LessonDraft(
    lesson,
    subject,
    TimeDraft(minuteText(start), minuteText(end),
        lesson.breakStartMinute?.let(::minuteText).orEmpty(), lesson.breakEndMinute?.let(::minuteText).orEmpty())
)

@Composable
internal fun DayScheduleEditor(
    data: SchoolData, vm: SchoolViewModel, edit: EditDay, close: () -> Unit
) = key(edit) {
    val date = edit.date
    val override = data.overrides.firstOrNull { it.epochDay == date?.toEpochDay() }
    val original = remember {
        val existing = when {
            date == null -> data.resolve(data.template(edit.weekday))
            override != null -> data.resolve(data.lessons.filter { it.overrideId == override.id })
            else -> data.day(date).map { it.copy(lesson = it.lesson.copy(id = newId())) }
        }
        existing.map { time -> time.draft(data.subject(time.lesson.subjectId)?.name.orEmpty()) }
    }
    var rows by rememberSaveable(stateSaver = draftsSaver) { mutableStateOf(original) }
    var countText by rememberSaveable { mutableStateOf(rows.size.toString()) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var picker by rememberSaveable { mutableIntStateOf(-1) }
    var dayOff by rememberSaveable { mutableStateOf(override?.dayOff == true) }
    var copying by rememberSaveable { mutableStateOf(false) }
    var confirmExit by rememberSaveable { mutableStateOf(false) }
    val changed = rows != original || dayOff != (override?.dayOff == true)
    val requestedCount = countText.toIntOrNull()?.takeIf { it in 0..MAX_LESSONS }

    fun update(index: Int, change: (LessonDraft) -> LessonDraft) {
        rows = rows.toMutableList().apply { set(index, change(get(index))) }
    }

    fun setCount(size: Int) {
        val edited = rows.take(size).toMutableList()
        while (edited.size < size) {
            val position = edited.size + 1
            val previousEnd = edited.lastOrNull()?.time?.interval?.end
            val start = previousEnd?.plus(10) ?: 480
            val canFill = start + 45 <= 1440
            edited += LessonDraft(LessonEntity(subjectId = "", weekday = edit.weekday, position = position),
                "", if (canFill) TimeDraft(minuteText(start), minuteText(start + 45)) else TimeDraft())
        }
        if (edited.isNotEmpty()) {
            val final = edited.last()
            edited[edited.lastIndex] = final.copy(time = final.time.copy(pauseStart = "", pauseEnd = ""))
        }
        rows = edited
        countText = size.toString()
    }

    fun move(from: Int, to: Int) {
        if (to !in rows.indices || from == to) return
        val order = rows.toMutableList().apply { add(to, removeAt(from)) }
        rows = order.mapIndexed { index, lesson -> lesson.copy(time = rows[index].time) }
    }

    val valid = rows.all { it.subject.isNotBlank() && it.subject.trim().length <= 200 } &&
        validTimes(rows) { it.time }

    fun save() {
        val drafts = rows
        vm.edit(copyText(R.string.schedule_day_saved), complete = close) { current ->
            val known = current.subjects.toMutableList()
            val dated = date?.let {
                val existing = current.overrides.firstOrNull { row -> row.epochDay == it.toEpochDay() }
                (existing ?: ScheduleOverrideEntity(epochDay = it.toEpochDay())).copy(dayOff = dayOff)
            }
            if (dated?.dayOff == true) return@edit current.copy(
                overrides = current.overrides.filterNot { it.id == dated.id } + dated,
                lessons = current.lessons.filterNot { it.overrideId == dated.id }
            )
            val converted = drafts.mapIndexed { index, draft ->
                val position = index + 1
                val name = draft.subject.trim()
                val subject = SubjectCatalog.existing(known, name) ?: styledSubject(name).also(known::add)
                val time = draft.time
                draft.row.copy(subjectId = subject.id,
                    room = app.schoolflow.domain.RoomFormat.sanitizeRoom(draft.row.room),
                    teacher = draft.row.teacher.trim(),
                    notes = draft.row.notes.trim(),
                    startMinute = checkNotNull(time.interval).start, endMinute = checkNotNull(time.interval).end,
                    breakStartMinute = time.pause?.start, breakEndMinute = time.pause?.end,
                    position = position)
            }
            val overrides = if (dated == null) current.overrides else current.overrides.filterNot { it.id == dated.id } + dated
            val study = if (date == null && converted.isNotEmpty()) current.config.studyDays + edit.weekday else current.config.studyDays
            current.copy(subjects = known, overrides = overrides,
                config = current.config.copy(studyDays = study)).replaceDay(edit.weekday, dated?.id, converted)
        }
    }

    if (copying) {
        CopyScheduleDay(data, vm, edit, { copying = false })
    } else {
        val heading = date?.let { dateFull(it) } ?: weekdays[edit.weekday - 1]
        FlowSheet(heading, close,
            if (date == null) copyText(R.string.copy_shablon_nedeli) else copyText(R.string.copy_isklyuchenie_dlya_vybrannoy_daty),
            confirmDismiss = { if (changed) confirmExit = true; !changed }) {
            if (date != null) SwitchLine(copyText(R.string.copy_vyhodnoy), dayOff) { dayOff = it }
            if (!dayOff) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    ActionIcon(Glyph.BACK, sessionText(R.string.schedule_fewer_lessons), enabled = rows.isNotEmpty()) {
                        setCount(rows.size - 1)
                    }
                    Field(sessionText(R.string.schedule_lesson_count), countText, { text ->
                        countText = text
                        if (text.isEmpty()) return@Field
                        text.toIntOrNull()?.takeIf { it in 0..MAX_LESSONS && it >= rows.size }?.let(::setCount)
                    }, keyboard = KeyboardType.Number, modifier = Modifier.weight(1f), error = requestedCount == null)
                    ActionIcon(Glyph.PLUS, sessionText(R.string.copy_dobavit_urok), enabled = rows.size < MAX_LESSONS) {
                        setCount(rows.size + 1)
                    }
                }
                if (requestedCount != null && requestedCount != rows.size) {
                    TextButton({ setCount(requestedCount) }) { Text(copyText(R.string.schedule_apply_count)) }
                }
                if (rows.isEmpty()) Quiet(sessionText(R.string.copy_na_etot_den_uroki_poka_ne_dobavleny))
                rows.forEachIndexed { index, row ->
                    key(row.row.id) {
                        val time = row.time
                        val open = expanded == row.row.id
                        FlowGroup {
                            FlowDivider()
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                                var drag by remember { mutableFloatStateOf(0f) }
                                val rearrange by rememberUpdatedState<(Int) -> Unit> { move(index, index + it) }
                                val dayHaptics = LocalHaptics.current
                                Box(Modifier.size(FlowSpace.touch).semanticsLabel(sessionText(R.string.copy_peretaschit_urok)).pointerInput(row.row.id) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { dayHaptics.longPress() },
                                        onDragEnd = {
                                            val threshold = 26.dp.toPx()
                                            if (abs(drag) >= threshold) {
                                                dayHaptics.select()
                                                rearrange(if (drag > 0) 1 else -1)
                                            }
                                            drag = 0f
                                        },
                                        onDragCancel = { drag = 0f }
                                    ) { change, amount ->
                                        change.consume()
                                        drag += amount.y
                                    }
                                }, contentAlignment = Alignment.Center) { FlowIcon(Glyph.DRAG, LocalFlow.current.secondary) }
                                SubjectSlot(copyText(R.string.schedule_subject_number, index + 1), row.subject,
                                    data, Modifier.weight(1f)) { picker = index }
                                ActionIcon(if (open) Glyph.CLOSE else Glyph.EDIT, sessionText(R.string.schedule_lesson_details, index + 1)) {
                                    expanded = if (open) null else row.row.id
                                }
                            }
                            val next = rows.getOrNull(index + 1)?.time
                            val roomShort = app.schoolflow.domain.RoomFormat.formatRoomShort(row.row.room)
                            if (time.interval != null) {
                                val meta = listOfNotNull(
                                    "${time.start}–${time.end}",
                                    copyText(R.string.copy_min_2, checkNotNull(time.interval).duration),
                                    roomShort.takeIf { it.isNotBlank() }
                                ).joinToString(" · ")
                                Caption(meta)
                            } else Caption(sessionText(R.string.schedule_time_required))
                            if (!open && next != null) {
                                visibleBreak(time, next.interval?.start)?.let { pause ->
                                    Caption(copyText(R.string.schedule_break_range, minuteText(pause.start), minuteText(pause.end), pause.duration))
                                }
                            }
                            if (open) {
                                IntervalFields(time.start, time.end) { start, end ->
                                    update(index) { it.copy(time = it.time.copy(start = start, end = end)) }
                                }
                                if (index < rows.lastIndex) {
                                    BreakFields(time, next?.interval?.start) { start, end ->
                                        update(index) { it.copy(time = it.time.copy(pauseStart = start, pauseEnd = end)) }
                                    }
                                }
                                Field(copyText(R.string.copy_kabinet), row.row.room, { value ->
                                    update(index) { it.copy(row = it.row.copy(room = value.take(app.schoolflow.domain.RoomFormat.MAX_ROOM_LENGTH))) }
                                })
                                Field(copyText(R.string.copy_uchitel), row.row.teacher, { value -> update(index) { it.copy(row = it.row.copy(teacher = value)) } })
                                Field(copyText(R.string.copy_zametki), row.row.notes, { value -> update(index) { it.copy(row = it.row.copy(notes = value)) } }, single = false)
                                TimeOrderActions(index, rows.lastIndex, move = ::move) {
                                    val old = rows
                                    rows = old.filterIndexed { i, _ -> i != index }.mapIndexed { i, value ->
                                        val previous = if (i < index) i else i + 1
                                        if (previous == i) value else value.copy(time = old[previous].time)
                                    }
                                    setCount(rows.size)
                                }
                            }
                        }
                    }
                }
                if (!valid && rows.isNotEmpty()) Quiet(sessionText(R.string.schedule_check_intervals))
            }
            MainButton(copyText(R.string.schedule_save_day), dayOff || valid && requestedCount == rows.size, ::save)
            if (date == null && original.isNotEmpty() && !changed) TextButton({ copying = true }) {
                Text(copyText(R.string.copy_kopirovat_v_drugoy_den))
            }
            if (override != null) TextButton({
                vm.edit(copyText(R.string.copy_vosstanovlen_shablon_nedeli), complete = close) {
                    it.replaceDay(edit.weekday, override.id, emptyList())
                        .copy(overrides = it.overrides.filterNot { row -> row.id == override.id })
                }
            }) { Text(copyText(R.string.copy_sbrosit_izmenenie)) }
        }
    }
    if (picker in rows.indices) {
        val index = picker
        SubjectPickerSheet(data, vm, close = { picker = -1 }, current = rows[index].subject) { name ->
            if (index in rows.indices) update(index) { it.copy(subject = name) }
        }
    }
    if (confirmExit) Confirm(copyText(R.string.schedule_discard_title), copyText(R.string.schedule_discard_detail),
        copyText(R.string.schedule_discard), { confirmExit = false }) { close() }
}

@Composable
private fun TimeOrderActions(index: Int, last: Int, move: (Int, Int) -> Unit, remove: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
        ActionIcon(Glyph.UP, copyText(R.string.copy_peremestit_vyshe), enabled = index > 0) { move(index, index - 1) }
        ActionIcon(Glyph.DOWN, copyText(R.string.copy_peremestit_nizhe), enabled = index < last) { move(index, index + 1) }
        Spacer(Modifier.weight(1f))
        ActionIcon(Glyph.TRASH, sessionText(R.string.copy_udalit_urok_2), onClick = remove)
    }
}

@Composable
internal fun IntervalFields(start: String, end: String, onChange: (String, String) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
        Field(copyText(R.string.copy_nachalo_chch_mm), start, { onChange(it, end) }, modifier = Modifier.weight(1f))
        Field(copyText(R.string.copy_okonchanie_chch_mm), end, { onChange(start, it) }, modifier = Modifier.weight(1f))
    }
}

private fun visibleBreak(time: TimeDraft, nextStart: Int?): TimedBreak? {
    val lessonEnd = time.interval?.end
    return time.pause ?: if (lessonEnd != null && nextStart != null && lessonEnd < nextStart)
        TimedBreak(lessonEnd, nextStart) else null
}

@Composable
internal fun BreakFields(time: TimeDraft, nextStart: Int?, onChange: (String, String) -> Unit) {
    val pause = visibleBreak(time, nextStart)
    Text(copyText(R.string.copy_peremena), style = MaterialTheme.typography.titleMedium)
    if (pause != null) Caption(copyText(R.string.schedule_break_range, minuteText(pause.start), minuteText(pause.end), pause.duration))
    IntervalFields(time.pauseStart, time.pauseEnd, onChange)
    var minutes by rememberSaveable { mutableStateOf("") }
    val start = time.pause?.start ?: pause?.start ?: time.interval?.end
    val duration = minutes.toIntOrNull()?.takeIf { it in 1..1440 }
    val end = if (start != null && duration != null) (start + duration).takeIf { it <= 1440 } else null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
        Field(copyText(R.string.copy_peremena_min), minutes, { minutes = it },
            keyboard = KeyboardType.Number, modifier = Modifier.weight(1f))
        TextButton({
            if (start != null && end != null) {
                onChange(minuteText(start), minuteText(end))
                minutes = ""
            }
        }, enabled = end != null) { Text(copyText(R.string.schedule_apply_duration)) }
    }
    Caption(sessionText(R.string.schedule_break_hint))
}

@Composable
private fun CopyScheduleDay(data: SchoolData, vm: SchoolViewModel, edit: EditDay, close: () -> Unit) {
    var targetDay by rememberSaveable { mutableIntStateOf(edit.weekday % 7 + 1) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    fun save() {
        vm.edit(copyText(R.string.copy_raspisanie_skopirovano), complete = close) { current ->
            val source = current.resolve(current.template(edit.weekday))
            val target = current.template(targetDay).associateBy { it.position }
            val rows = source.mapIndexed { index, lesson ->
                val previous = target[index + 1]?.takeIf { it.subjectId == lesson.lesson.subjectId }
                lesson.withOwnTimes().copy(id = previous?.id ?: newId())
            }
            current.copy(config = current.config.copy(studyDays = current.config.studyDays + targetDay))
                .replaceDay(targetDay, null, rows)
        }
    }
    FlowSheet(copyText(R.string.copy_kopirovat_raspisanie), close) {
        SelectField(copyText(R.string.copy_den_naznacheniya), (1..7).toList(), targetDay, { weekdays[it - 1] }) { targetDay = it }
        MainButton(copyText(R.string.copy_kopirovat), targetDay != edit.weekday) {
            if (data.template(targetDay).isNotEmpty()) confirm = true else save()
        }
    }
    if (confirm) Confirm(sessionText(R.string.copy_zamenit_uroki), copyText(R.string.copy_raspisanie_vybrannogo_dnya_budet_zameneno),
        copyText(R.string.copy_zamenit), { confirm = false }) { confirm = false; save() }
}
