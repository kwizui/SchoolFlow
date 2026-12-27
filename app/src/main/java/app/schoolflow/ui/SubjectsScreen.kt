package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.copyText
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.BackupFormat

private val subjectColorLabels = listOf(
    R.string.subject_color_blue, R.string.subject_color_coral, R.string.subject_color_purple,
    R.string.subject_color_cyan, R.string.subject_color_yellow, R.string.subject_color_orange,
    R.string.subject_color_green, R.string.subject_color_pink
)

private val subjectSaver = Saver<SubjectEntity?, String>(
    save = { it?.let { subject -> BackupFormat.json.encodeToString(subject) } },
    restore = { source -> runCatching { BackupFormat.json.decodeFromString<SubjectEntity>(source) }.getOrNull() }
)

@Composable
fun SubjectsScreen(data: SchoolData, vm: SchoolViewModel, readOnlyIds: Set<String> = emptySet(), back: () -> Unit) {
    var editing by rememberSaveable(stateSaver = subjectSaver) { mutableStateOf<SubjectEntity?>(null) }
    var deleting by remember { mutableStateOf<SubjectEntity?>(null) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val managedIds = data.managedSubjectIds
    FlowPage {
        item("title") {
            FlowTitle(copyText(R.string.copy_predmety), back = back)
        }
        item("add") {
            MainButton(copyText(R.string.copy_dobavit_predmet)) { picking = true }
        }
        if (data.subjects.isEmpty()) item("empty") {
            Quiet(copyText(R.string.subjects_empty_title))
        }
        items(data.subjects.size, key = { data.subjects[it].id }) { index ->
            val subject = data.subjects[index]
            val lessons = data.lessons.count { it.subjectId == subject.id }
            val grades = data.grades.count { it.subjectId == subject.id }
            Column {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 64.dp)
                        .then(if (subject.id in readOnlyIds) Modifier else Modifier.springClickable { editing = subject })
                        .padding(horizontal = FlowSpace.tiny, vertical = FlowSpace.small),
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SubjectMark(subject, 38.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
                        Text(subject.name, style = MaterialTheme.typography.titleMedium)
                        Caption(copyText(R.string.subjects_counts, lessons, grades))
                    }
                    if (subject.id !in managedIds) ActionIcon(Glyph.TRASH, copyText(R.string.copy_udalit_predmet)) { deleting = subject }
                }
                FlowDivider()
            }
        }
    }
    if (picking) SubjectPickerSheet(data, vm, close = { picking = false }) {}
    editing?.takeUnless { it.id in readOnlyIds }?.let { subject ->
        SubjectEditor(
            subject, data,
            save = { saved ->
                vm.edit(copyText(R.string.copy_predmet_sohranen), complete = { editing = null }) { state ->
                    val name = saved.name.trim()
                    val rows = state.subjects.filterNot { it.id == saved.id }
                    state.copy(subjects = rows + saved.copy(name = name, catalogId = SubjectCatalog.presetFor(name)?.id))
                }
            },
            close = { editing = null }
        )
    }
    deleting?.takeUnless { it.id in managedIds }?.let { subject ->
        val gradeCount = data.grades.count { it.subjectId == subject.id }
        val lessonCount = data.lessons.count { it.subjectId == subject.id }
        val taskCount = data.homework.count { it.subjectId == subject.id }
        val message = if (gradeCount + lessonCount + taskCount > 0) {
            "Вместе с предметом «${subject.name}» будут удалены связанные локальные записи. Оценки · $gradeCount, уроки · $lessonCount, задания · $taskCount."
        } else "Предмет «${subject.name}» будет удалён."
        Confirm(copyText(R.string.copy_udalit_predmet_2), message,
            copyText(R.string.copy_udalit), { deleting = null }) {
            vm.deleteLocalSubject(subject.id) { deleting = null }
        }
    }
}

@Composable
private fun SubjectEditor(subject: SubjectEntity, data: SchoolData, save: (SubjectEntity) -> Unit, close: () -> Unit) {
    var draft by rememberSaveable(stateSaver = subjectSaver) { mutableStateOf(subject) }
    val current = draft ?: subject
    val name = current.name.trim()
    val duplicate = data.subjects.any {
        it.id != current.id && SubjectCatalog.nameKey(it.name) == SubjectCatalog.nameKey(name)
    }
    val valid = name.isNotEmpty() && name.length <= 200 && !duplicate
    FlowSheet(
        if (subject.name.isBlank()) copyText(R.string.subjects_new) else copyText(R.string.subjects_edit),
        close
    ) {
        Field(copyText(R.string.copy_nazvanie), current.name, { draft = current.copy(name = it.take(200)) })
        if (duplicate) Text(copyText(R.string.subjects_duplicate), color = LocalFlow.current.red)
        Section(copyText(R.string.subjects_color))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
            val options = (listOf(current.color) + (0 until SubjectCatalog.LEGACY_COLOR_COUNT)).distinct()
            options.forEach { index ->
                val color = subjectColor(index)
                val selected = current.color == index
                Box(
                    Modifier.size(FlowSpace.touch).clip(CircleShape)
                        .background(color.copy(alpha = .18f))
                        .then(if (selected) Modifier.border(2.dp, LocalFlow.current.text, CircleShape) else Modifier)
                        .selectable(selected, role = Role.RadioButton) { draft = current.copy(color = index) }
                        .semanticsLabel(copyText(subjectColorLabels.getOrNull(index) ?: R.string.subjects_catalog_color)),
                    contentAlignment = Alignment.Center
                ) {
                    Box(Modifier.size(24.dp).background(color, CircleShape))
                    if (selected) FlowIcon(Glyph.CHECK, LocalFlow.current.text, Modifier.size(16.dp))
                }
            }
        }
        Section(copyText(R.string.subjects_icon))
        subjectIcons.chunked(5).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                row.forEach { icon ->
                    val selected = current.icon == icon
                    Box(
                        Modifier.weight(1f).heightIn(min = FlowSpace.touch)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) LocalFlow.current.accent.copy(alpha = .16f) else LocalFlow.current.recessed)
                            .selectable(selected, role = Role.RadioButton) { draft = current.copy(icon = icon) }
                            .semanticsLabel(subjectIconLabel(icon)),
                        contentAlignment = Alignment.Center
                    ) {
                        SubjectIcon(icon, if (selected) LocalFlow.current.accent else LocalFlow.current.secondary, Modifier.size(24.dp))
                    }
                }
                repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        MainButton(copyText(R.string.copy_sohranit), valid) {
            save(current.copy(name = name))
        }
    }
}
