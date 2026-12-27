package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.copyText
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.SubjectEntity

private data class SubjectChoice(val name: String, val color: Int, val icon: String, val preset: SubjectCatalog.Preset?) {
    fun matches(query: String) = SubjectCatalog.matchesName(SubjectCatalog.normalize(name), query) ||
        preset?.let { SubjectCatalog.matches(it, query) } == true
}

private fun SubjectEntity.choice() = SubjectChoice(name, color, icon, SubjectCatalog.byId(catalogId))
private fun SubjectCatalog.Preset.choice(saved: SubjectEntity?) =
    saved?.let { SubjectChoice(it.name, it.color, it.icon, this) } ?: SubjectChoice(name, color, icon, this)

@Composable
internal fun SubjectPickerSheet(
    data: SchoolData, vm: SchoolViewModel, close: () -> Unit,
    current: String? = null, onPick: (String) -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var selecting by remember { mutableStateOf(false) }
    val name = query.trim()
    val key = SubjectCatalog.normalize(name)
    val choices = remember(data.subjects) {
        val byPreset = data.subjects.filter { it.catalogId != null }.groupBy { it.catalogId }
        val catalog = SubjectCatalog.builtIn.map { preset ->
            val candidates = byPreset[preset.id].orEmpty()
            preset.choice(data.subjects.firstOrNull { SubjectCatalog.nameKey(it.name) == SubjectCatalog.nameKey(preset.name) }
                ?: candidates.firstOrNull())
        }
        val shownNames = catalog.mapTo(mutableSetOf()) { it.name }
        catalog + data.subjects.filterNot { it.name in shownNames }.map(SubjectEntity::choice)
    }
    val recent = remember(data.subjects, data.config.recentSubjectIds) {
        data.config.recentSubjectIds.mapNotNull { data.subject(it)?.choice() }
    }
    val popular = remember(choices, recent) {
        val recentPresets = recent.mapNotNull { it.preset?.id }.toSet()
        choices.filter { it.preset?.popular == true && it.preset.id !in recentPresets }.distinctBy { it.preset?.id }
    }
    val groups = remember(choices, key) {
        choices.filter { key.isEmpty() || it.matches(key) }
            .groupBy { it.preset?.category ?: SubjectCatalog.Category.CUSTOM }
    }
    val exact = name.isNotEmpty() && (SubjectCatalog.existing(data.subjects, name) != null || SubjectCatalog.presetFor(name) != null)
    val list = rememberLazyListState()
    val searchFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(query) { list.scrollToItem(0) }

    fun pick(value: String) {
        if (selecting) return
        selecting = true
        vm.chooseSubject(value, chosen = {
            onPick(it)
            close()
        }, failed = { selecting = false })
    }

    FlowSheet(copyText(R.string.subject_picker_title), close, scrollContent = false) {
        Field(copyText(R.string.subjects_search_or_create), query, { query = it.take(200) },
            modifier = Modifier.focusRequester(searchFocus))
        if (name.isEmpty()) {
            TextButton(onClick = { searchFocus.requestFocus(); keyboard?.show() }) {
                Text(copyText(R.string.subjects_type_custom))
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().heightIn(max = 510.dp).weight(1f, fill = false),
            state = list,
            verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
        ) {
            if (name.isEmpty()) {
                choiceSection("recent", copyText(R.string.subjects_recent), recent, current, !selecting, ::pick)
                choiceSection("popular", copyText(R.string.subjects_popular), popular, current, !selecting, ::pick)
                item("catalog") { Section(copyText(R.string.subjects_catalog)) }
            }
            SubjectCatalog.Category.entries.forEach { category ->
                choiceSection(category.name, categoryTitle(category), groups[category].orEmpty(), current, !selecting, ::pick)
            }
            if (name.isNotEmpty() && groups.isEmpty()) {
                item("empty") { Quiet(copyText(R.string.copy_nichego_ne_naydeno)) }
            }
            item("custom") {
                if (name.isNotEmpty() && !exact) {
                    MainButton(copyText(R.string.subjects_create_named, name), enabled = !selecting) { pick(name) }
                }
            }
        }
    }
}

private fun categoryTitle(category: SubjectCatalog.Category) = copyText(when (category) {
    SubjectCatalog.Category.MATH -> R.string.subjects_math
    SubjectCatalog.Category.LANGUAGES -> R.string.subjects_languages
    SubjectCatalog.Category.SCIENCES -> R.string.subjects_sciences
    SubjectCatalog.Category.SOCIETY -> R.string.subjects_society
    SubjectCatalog.Category.ARTS -> R.string.subjects_arts
    SubjectCatalog.Category.CUSTOM -> R.string.subjects_mine
})

private fun LazyListScope.choiceSection(
    key: String, title: String, choices: List<SubjectChoice>, current: String?, enabled: Boolean, pick: (String) -> Unit
) {
    if (choices.isEmpty()) return
    item("$key-title") { Section(title) }
    items(choices, key = { "$key:${it.name}" }) { entry ->
        val c = LocalFlow.current
        val selected = entry.name == current
        Row(
            Modifier.fillMaxWidth().heightIn(min = FlowSpace.row)
                .clip(FlowShape.control).background(if (selected) c.surface else c.recessed)
                .selectable(selected, enabled = enabled, role = Role.RadioButton) { pick(entry.name) }
                .padding(horizontal = FlowSpace.compact, vertical = FlowSpace.small),
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SubjectMark(entry.color, entry.icon, 32.dp)
            Column(Modifier.weight(1f)) {
                Text(entry.name, style = MaterialTheme.typography.titleMedium)
                entry.preset?.name?.takeIf { it != entry.name }?.let { Caption(it) }
            }
            if (selected) FlowIcon(Glyph.CHECK, c.accent)
        }
    }
}

@Composable
internal fun SubjectSlot(label: String, name: String, data: SchoolData, modifier: Modifier = Modifier, open: () -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = FlowSpace.row).clip(FlowShape.control)
            .background(LocalFlow.current.recessed).clickable(role = Role.Button, onClick = open)
            .padding(horizontal = FlowSpace.compact, vertical = FlowSpace.small),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
    ) {
        if (name.isNotBlank()) {
            val subject = SubjectCatalog.existing(data.subjects, name)
            if (subject != null) SubjectMark(subject, 28.dp)
            else SubjectCatalog.styleFor(name).let { SubjectMark(it.color, it.icon, 28.dp) }
        }
        Column(Modifier.weight(1f)) {
            Caption(label)
            Text(name.ifBlank { copyText(R.string.copy_vybrat_predmet) }, style = MaterialTheme.typography.bodyLarge)
        }
        FlowIcon(Glyph.NEXT, LocalFlow.current.secondary)
    }
}
