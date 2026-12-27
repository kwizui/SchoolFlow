package app.schoolflow.ui

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.res.Configuration
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.copyText
import app.schoolflow.text
import app.schoolflow.data.SchoolData
import app.schoolflow.domain.status
import app.schoolflow.widget.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime
import kotlin.math.roundToInt

internal val WidgetKind.label: String get() = copyText(when (this) {
    WidgetKind.SMALL -> R.string.widget_small
    WidgetKind.STRIP -> R.string.widget_strip
    WidgetKind.WIDE -> R.string.widget_wide
    WidgetKind.DAY -> R.string.widget_day
    WidgetKind.GRADES -> R.string.widget_grades
})

private data class ActualWidget(val id: Int, val kind: WidgetKind, val size: WidgetPreviewSize, val ordinal: Int = 1)
private fun AppWidgetManager.actualWidgets(packageName: String, landscape: Boolean): List<ActualWidget> = WidgetKind.entries.flatMap { kind ->
    getAppWidgetIds(ComponentName(packageName, kind.provider.name)).mapIndexed { idx, id ->
        val viewport = WidgetViewport(kind, getAppWidgetOptions(id)).preferred(landscape)
        ActualWidget(
            id = id,
            kind = kind,
            size = WidgetPreviewSize(
                copyText(R.string.widget_preview_screen_size),
                viewport.width.roundToInt().coerceAtLeast(1),
                viewport.height.roundToInt().coerceAtLeast(1)
            ),
            ordinal = idx + 1
        )
    }
}

private data class EditorTarget(val key: String, val kind: WidgetKind, val size: WidgetPreviewSize, val style: WidgetStyle,
                                val title: String, val instance: Int? = null, val theme: SavedWidgetTheme? = null)

@Composable
internal fun WidgetManagerScreen(
    data: SchoolData,
    now: ZonedDateTime,
    vm: SchoolViewModel,
    initialId: Int,
    openAiCustomizer: () -> Unit = {},
    back: () -> Unit
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val sharedRenderer = vm.styledWidgetRenderer
    DisposableEffect(sharedRenderer) {
        onDispose { sharedRenderer.clearCaches() }
    }
    val scope = rememberCoroutineScope()
    val manager = remember(context) { AppWidgetManager.getInstance(context) }
    val loaded by vm.widgets.collectAsStateWithLifecycle()
    val library = loaded?.migrate(data.config)
    if (library == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    var actual by remember(manager, landscape) { mutableStateOf(manager.actualWidgets(context.packageName, landscape)) }
    LifecycleResumeEffect(manager, landscape) {
        actual = manager.actualWidgets(context.packageName, landscape)
        onPauseOrDispose { }
    }
    var editor by rememberSaveable(initialId) { mutableStateOf(initialId.takeIf { it > 0 }?.let { "id:$it" }) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf<SavedWidgetTheme?>(null) }
    var removing by remember { mutableStateOf<SavedWidgetTheme?>(null) }
    var exportData by rememberSaveable { mutableStateOf<String?>(null) }
    val resolver = context.contentResolver
    val exporting = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val content = exportData
        if (uri != null && content != null) scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { resolver.openOutputStream(uri, "wt")?.use { it.write(content.toByteArray(Charsets.UTF_8)) } ?: error("No stream") }
            }
            notice = copyText(if (result.isSuccess) R.string.widget_theme_exported else R.string.widget_theme_export_failed)
        }
    }
    val importing = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { resolver.openInputStream(uri)?.use(WidgetStyleFormat::import) ?: error("No stream") }
            }
            val theme = result.getOrNull()
            if (theme != null && library.themes.size < 50) {
                vm.changeWidgets { it.saveTheme(theme.name, theme.style) }
                notice = copyText(R.string.widget_theme_imported)
            } else notice = copyText(R.string.widget_theme_import_failed)
        }
    }
    fun open(value: String) { editor = value }
    fun closeEditor() { editor = null }
    val defaultKind = WidgetKind.WIDE
    val targetKey = editor
    val target = when {
        targetKey == "global" -> EditorTarget(targetKey, defaultKind, defaultKind.size(), library.default ?: WidgetStyle.forKind(defaultKind),
            copyText(R.string.widget_global_settings))
        targetKey?.startsWith("id:") == true -> actual.firstOrNull { it.id.toString() == targetKey.substringAfter(':') }?.let {
            EditorTarget(targetKey, it.kind, it.size, library.style(it.id, it.kind) ?: WidgetStyle.forKind(it.kind),
                copyText(R.string.widget_instance_title, it.kind.label, it.ordinal), instance = it.id)
        }
        targetKey?.startsWith("kind:") == true -> WidgetKind.entries.firstOrNull { it.name == targetKey.substringAfter(':') }?.let {
            EditorTarget(targetKey, it, it.size(), library.byKind[it] ?: library.default ?: WidgetStyle.forKind(it), it.label)
        }
        targetKey?.startsWith("theme:") == true -> library.themes.firstOrNull { it.id == targetKey.substringAfter(':') }?.let {
            EditorTarget(targetKey, defaultKind, defaultKind.size(), it.style, it.name, theme = it)
        }
        else -> null
    }
    if (target != null) {
        key(target.key) {
            WidgetVisualEditor(data, now, target, library, actual, vm, sharedRenderer, close = ::closeEditor)
        }
        return
    }
    val themePreview = remember(data.config, now.toLocalDate()) {
        previewSnapshot(data, now, PreviewMoment.LEFT_7, copyText(R.string.widget_preview_sample_math), false, 5)
    }
    FlowPage {
        item("title") { FlowTitle(copyText(R.string.copy_vidzhety), back = back) }
        item("ai-customizer") {
            Panel {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(onClick = openAiCustomizer),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                ) {
                    SymbolTile(Glyph.BRAND_AUTO)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Настроить виджеты с помощью ИИ", style = MaterialTheme.typography.titleMedium, color = LocalFlow.current.accent)
                        Caption("Опишите желаемый стиль, прозрачность или макет — ИИ соберёт предпросмотр")
                    }
                    FlowIcon(Glyph.NEXT, LocalFlow.current.accent)
                }
            }
        }
        item("guide") {
            FlowGroup {
                Section(copyText(R.string.widget_desktop_section))
                Caption(copyText(R.string.widget_desktop_hint))
                if (actual.any { it.kind != WidgetKind.GRADES }) WidgetTimerAccess()
                if (targetKey?.startsWith("id:") == true) {
                    Caption(copyText(R.string.widget_missing_instance), color = LocalFlow.current.red)
                }
                TextButton({ actual = manager.actualWidgets(context.packageName, landscape) }) { Text(copyText(R.string.widget_refresh_list)) }
            }
        }
        item("installed") {
            Section(copyText(R.string.widget_installed_section))
            if (actual.isEmpty()) Caption(copyText(R.string.widget_installed_empty))
        }
        items(actual.size, key = { "installed:${actual[it].id}" }) { index ->
            val item = actual[index]
            val style = library.style(item.id, item.kind) ?: WidgetStyle.forKind(item.kind)
            val cardBackdrop = if (style.alpha(WidgetInk.BACKGROUND) == 0 && !style.gradient.enabled) PreviewBackdrop.COLOR else PreviewBackdrop.DARK
            FlowGroup {
                ManageLink(
                    copyText(R.string.widget_instance_title, item.kind.label, item.ordinal),
                    copyText(if (item.id in library.instances) R.string.widget_instance_custom else R.string.widget_instance_inherited)
                ) { open("id:${item.id}") }
                WidgetCardPreview(remember(data, now) { WidgetSnapshot(data, data.status(now)) }, style, item.size,
                    cardBackdrop, PreviewNight.SYSTEM, null, maximum = 92.dp, sharedRenderer = sharedRenderer)
            }
        }
        item("global") {
            ManageLink(copyText(R.string.widget_global_settings), copyText(R.string.widget_global_settings_desc)) { open("global") }
        }
        item("types") { Section(copyText(R.string.widget_types_section)) }
        items(WidgetKind.entries.size, key = { WidgetKind.entries[it].name }) { index ->
            val kind = WidgetKind.entries[index]
            val kindStyle = library.byKind[kind] ?: library.default ?: WidgetStyle.forKind(kind)
            val kindBackdrop = if (kindStyle.alpha(WidgetInk.BACKGROUND) == 0 && !kindStyle.gradient.enabled) PreviewBackdrop.COLOR else PreviewBackdrop.DARK
            FlowGroup {
                ManageLink(kind.label, copyText(R.string.widget_type_settings)) { open("kind:${kind.name}") }
                WidgetCardPreview(themePreview, kindStyle,
                    kind.size(), kindBackdrop, PreviewNight.SYSTEM, null, maximum = 82.dp, sharedRenderer = sharedRenderer)
                if (manager.isRequestPinAppWidgetSupported) {
                    TextButton({
                        val callbackIntent = android.content.Intent(context, kind.provider).apply {
                            action = android.appwidget.AppWidgetManager.ACTION_APPWIDGET_UPDATE
                        }
                        val successCallback = android.app.PendingIntent.getBroadcast(
                            context,
                            kind.ordinal + 9100,
                            callbackIntent,
                            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                        )
                        if (!manager.requestPinAppWidget(ComponentName(context, kind.provider), null, successCallback)) {
                            notice = copyText(R.string.widget_pin_rejected)
                        }
                    }) { Text(copyText(R.string.widget_pin_add)) }
                }
            }
        }
        item("themes") {
            Section(copyText(R.string.widget_presets_section))
            ThemeStrip(themePreview, WidgetStyle.forKind(defaultKind), sharedRenderer) { preset ->
                open("global")
                vm.seedWidgetEditor(preset)
            }
        }
        item("my-themes") {
            Section(copyText(R.string.widget_my_themes_section))
            val canAdd = library.themes.size < 50
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ open("global") }) { Text(copyText(R.string.widget_theme_create)) }
                TextButton(enabled = canAdd, onClick = { importing.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) {
                    Text(copyText(R.string.copy_import_json))
                }
            }
            if (!canAdd) Caption(copyText(R.string.widget_theme_limit))
            notice?.let { Caption(it) }
        }
        val ordered = library.themes.sortedByDescending { it.favorite }
        items(ordered.size, key = { "theme:${ordered[it].id}" }) { index ->
            val theme = ordered[index]
            FlowGroup {
                ManageLink(theme.name, if (theme.favorite) copyText(R.string.widget_favorite) else null) { open("theme:${theme.id}") }
                WidgetCardPreview(themePreview, theme.style, defaultKind.size(), PreviewBackdrop.DARK, PreviewNight.SYSTEM, null, maximum = 80.dp, sharedRenderer = sharedRenderer)
                Row {
                    TextButton({ applying = theme }) { Text(copyText(R.string.widget_apply)) }
                    TextButton({
                        vm.changeWidgets { value -> value.copy(themes = value.themes.map { if (it.id == theme.id) it.copy(favorite = !it.favorite) else it }) }
                    }) { Text(copyText(if (theme.favorite) R.string.widget_favorite_remove else R.string.widget_favorite_add)) }
                }
                Row {
                    TextButton(enabled = library.themes.size < 50, onClick = { vm.changeWidgets { it.copyTheme(theme) } }) {
                        Text(copyText(R.string.widget_copy))
                    }
                    TextButton({
                        exportData = WidgetStyleFormat.export(theme)
                        exporting.launch(copyText(R.string.widget_theme_export_filename))
                    }) { Text(copyText(R.string.widget_export)) }
                    TextButton({ removing = theme }) { Text(copyText(R.string.copy_udalit)) }
                }
            }
        }
    }
    applying?.let { theme ->
        FlowSheet(copyText(R.string.widget_apply_theme_title), { applying = null }, theme.name) {
            val chosen = rememberSaveable { mutableStateOf<Int?>(null) }
            var keepLayout by rememberSaveable { mutableStateOf(true) }
            SwitchLine(copyText(R.string.widget_apply_keep_layout), keepLayout, { keepLayout = it },
                copyText(R.string.widget_apply_keep_layout_desc))
            actual.forEach { widget ->
                ManageLink(copyText(R.string.widget_instance_title, widget.kind.label, widget.ordinal), null) { chosen.value = widget.id }
            }
            ManageLink(copyText(R.string.widget_apply_all_title), copyText(R.string.widget_apply_all_desc)) { chosen.value = 0 }
            chosen.value?.let { id ->
                val chosenOrdinal = actual.firstOrNull { it.id == id }?.ordinal ?: 1
                MainButton(if (id == 0) copyText(R.string.widget_apply_all_button) else copyText(R.string.widget_apply_instance_button, chosenOrdinal)) {
                    vm.changeWidgets { book ->
                        if (id > 0) {
                            val widget = actual.firstOrNull { it.id == id }
                            val current = widget?.let { book.style(it.id, it.kind) ?: WidgetStyle.forKind(it.kind) }
                            val next = if (keepLayout && current != null) current.withVisualsFrom(theme.style) else theme.style
                            book.apply(id, next)
                        } else {
                            val nextDefault = if (keepLayout) (book.default ?: WidgetStyle()).withVisualsFrom(theme.style) else theme.style
                            val nextKinds = if (keepLayout) WidgetKind.entries.associateWith { kind ->
                                (book.byKind[kind] ?: WidgetStyle.forKind(kind)).withVisualsFrom(theme.style)
                            } else emptyMap()
                            val nextInstances = actual.associate { widget ->
                                val current = book.style(widget.id, widget.kind) ?: WidgetStyle.forKind(widget.kind)
                                widget.id to if (keepLayout) current.withVisualsFrom(theme.style) else theme.style
                            }
                            book.copy(default = nextDefault, legacyRead = true,
                                instances = book.instances.mapValues { (wid, oldStyle) ->
                                    if (keepLayout) oldStyle.withVisualsFrom(theme.style) else theme.style
                                } + nextInstances,
                                byKind = nextKinds)
                        }
                    }
                    applying = null
                }
            }
        }
    }
    removing?.let { theme ->
        Confirm(copyText(R.string.widget_delete_theme_title), theme.name, copyText(R.string.copy_udalit), { removing = null }) {
            vm.changeWidgets { it.copy(themes = it.themes.filterNot { value -> value.id == theme.id }) }
            removing = null
        }
    }
}

private fun WidgetKind.size() = WidgetPreviewSize(label, width, height)

@Composable
private fun ManageLink(title: String, subtitle: String?, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 45.dp).clickable(onClick = action),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) Caption(subtitle)
        }
        FlowIcon(Glyph.NEXT, LocalFlow.current.secondary)
    }
}

private val widgetStyleSaver = Saver<WidgetStyle, String>(
    save = { WidgetStyleFormat.encodeStyle(it) }, restore = { runCatching { WidgetStyleFormat.style(it) }.getOrNull() }
)

@Composable
private fun WidgetVisualEditor(data: SchoolData, now: ZonedDateTime, target: EditorTarget, library: WidgetLibrary,
                               actual: List<ActualWidget>, vm: SchoolViewModel, sharedRenderer: StyledWidgetRenderer, close: () -> Unit) {
    val haptics = LocalHaptics.current
    val starter = remember { vm.takeWidgetEditorSeed() }
    val initialDraft = remember { starter?.let(target.style::theme) ?: target.style }
    val defaultStyle = remember(target.kind) { WidgetStyle.forKind(target.kind) }
    var draft by rememberSaveable(stateSaver = widgetStyleSaver) { mutableStateOf(initialDraft) }
    val undoStack = remember { mutableStateListOf<WidgetStyle>() }
    val redoStack = remember { mutableStateListOf<WidgetStyle>() }

    fun pushDraft(next: WidgetStyle) {
        if (next == draft) return
        if (undoStack.size >= 30) undoStack.removeAt(0)
        undoStack.add(draft)
        redoStack.clear()
        draft = next
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        haptics.widgetInteract()
        redoStack.add(draft)
        draft = prev
    }

    fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        haptics.widgetInteract()
        undoStack.add(draft)
        draft = next
    }

    var studioTab by rememberSaveable { mutableStateOf(StudioTab.BACKGROUND) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var controls by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var section by rememberSaveable { mutableStateOf<EditorGroup?>(EditorGroup.APPEARANCE) }
    var revealGroup by remember { mutableStateOf<EditorGroup?>(null) }
    val editorList = rememberLazyListState()
    var moment by rememberSaveable { mutableStateOf(PreviewMoment.LEFT_7) }
    var sizeIndex by rememberSaveable { mutableIntStateOf(-1) }
    var backdrop by rememberSaveable {
        mutableStateOf(
            if (initialDraft.alpha(WidgetInk.BACKGROUND) == 0 && !initialDraft.gradient.enabled) PreviewBackdrop.COLOR
            else PreviewBackdrop.DARK
        )
    }
    var night by rememberSaveable { mutableStateOf(PreviewNight.SYSTEM) }
    var subject by rememberSaveable { mutableStateOf(copyText(R.string.widget_preview_sample_math)) }
    var longName by rememberSaveable { mutableStateOf(false) }
    var sampleRows by rememberSaveable { mutableIntStateOf(6) }
    var imageUri by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf<String?>(null) }
    var copying by rememberSaveable { mutableStateOf(false) }
    var reset by rememberSaveable { mutableStateOf(false) }
    val images = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { imageUri = uri.toString(); backdrop = PreviewBackdrop.PHOTO }
    }
    val sample = remember(data, now.toLocalDate(), moment, subject, longName, sampleRows) {
        previewSnapshot(data, now, moment, subject, longName, sampleRows)
    }
    val actualSample = if (moment == PreviewMoment.ACTUAL) WidgetSnapshot(data, data.status(now)) else sample
    val size = previewSizes.getOrNull(sizeIndex) ?: target.size
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = FlowSpace.gutter)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
                ActionIcon(Glyph.BACK, copyText(R.string.copy_nazad), onClick = close)
                Column(Modifier.weight(1f)) {
                    Text(copyText(R.string.widget_editor_title), style = MaterialTheme.typography.titleLarge)
                    Caption(target.title)
                }
                TextButton(enabled = undoStack.isNotEmpty(), onClick = ::undo, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text("↶", style = MaterialTheme.typography.titleLarge)
                }
                TextButton(enabled = redoStack.isNotEmpty(), onClick = ::redo, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text("↷", style = MaterialTheme.typography.titleLarge)
                }
            }
            WidgetCardPreview(actualSample, draft, size, backdrop, night, imageUri?.let(Uri::parse), maximum = 166.dp, sharedRenderer = sharedRenderer)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton({ haptics.select(); controls = true }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                    Text(copyText(R.string.widget_editor_preview), maxLines = 1, softWrap = false)
                }
                TextButton(
                    onClick = {
                        haptics.select()
                        backdrop = when (backdrop) {
                            PreviewBackdrop.DARK -> PreviewBackdrop.COLOR
                            PreviewBackdrop.COLOR -> PreviewBackdrop.LIGHT
                            else -> PreviewBackdrop.DARK
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Фон: ${backdrop.label}", maxLines = 1, softWrap = false) }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = {
                        haptics.select()
                        advanced = !advanced
                        revealGroup = null
                        if (!advanced) search = ""
                        editorList.requestScrollToItem(0)
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("widget_editor_mode")
                ) {
                    Text(
                        copyText(if (advanced) R.string.widget_editor_simple_mode else R.string.widget_editor_advanced_mode),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            if (!advanced) {
                StudioTabBar(selected = studioTab) { tab ->
                    studioTab = tab
                    editorList.requestScrollToItem(0)
                }
            } else {
                Field(
                    copyText(R.string.widget_editor_search),
                    search,
                    { search = it },
                    modifier = Modifier
                        .padding(bottom = FlowSpace.tiny)
                        .semantics { testTagsAsResourceId = true }
                        .testTag("widget_editor_search_input")
                )
            }
        }
        FlowPage(Modifier.weight(1f), listState = editorList) {
            if (!advanced) {
                item("studio-${studioTab.name}") {
                    when (studioTab) {
                        StudioTab.BACKGROUND -> StudioBackgroundTab(
                            style = draft,
                            defaultStyle = defaultStyle,
                            library = library,
                            vm = vm,
                            onTransparentPicked = { if (backdrop == PreviewBackdrop.DARK) backdrop = PreviewBackdrop.COLOR },
                            update = ::pushDraft
                        )
                        StudioTab.TYPOGRAPHY -> StudioTypographyTab(
                            style = draft,
                            defaultStyle = defaultStyle,
                            snapshot = actualSample,
                            library = library,
                            vm = vm,
                            update = ::pushDraft
                        )
                        StudioTab.CONTENT -> StudioContentTab(
                            style = draft,
                            defaultStyle = defaultStyle,
                            snapshot = actualSample,
                            update = ::pushDraft
                        )
                        StudioTab.COMPONENTS -> StudioComponentsTab(
                            style = draft,
                            defaultStyle = defaultStyle,
                            snapshot = actualSample,
                            library = library,
                            vm = vm,
                            update = ::pushDraft
                        )
                        StudioTab.EFFECTS -> StudioEffectsTab(
                            style = draft,
                            library = library,
                            vm = vm,
                            update = ::pushDraft
                        )
                        StudioTab.PRESETS -> StudioPresetsTab(
                            style = draft,
                            snapshot = actualSample,
                            library = library,
                            sharedRenderer = sharedRenderer,
                            onSavePreset = { name = target.theme?.name.orEmpty() },
                            onDuplicatePreset = { saved -> vm.changeWidgets { it.copyTheme(saved) } },
                            onCopyFromOther = { copying = true },
                            onResetDraft = { pushDraft(defaultStyle) },
                            onResetSaved = if (target.theme == null) ({ reset = true }) else null,
                            hasOtherWidgets = actual.isNotEmpty() || library.themes.isNotEmpty(),
                            update = ::pushDraft
                        )
                    }
                }
            } else {
                val groups = EditorGroup.entries.filter { it != EditorGroup.EXTRA }
                val found = groups.filter { search.isBlank() || it.matches(search) }
                if (found.isEmpty()) item("missing") { Quiet(copyText(R.string.widget_editor_not_found)) }
                items(found.size, key = { found[it].name }) { index ->
                    val group = found[index]
                    FlowGroup {
                        val expanded = section == group || search.isNotBlank()
                        ManageLink(group.label, null) {
                            haptics.select()
                            section = group.takeUnless { section == it }
                            revealGroup = section
                        }
                        WidgetDisclosure(expanded, reveal = revealGroup == group && search.isBlank()) {
                            WidgetEditorControls(group, draft, advanced, library, vm, update = ::pushDraft, openAdvanced = { advanced = true })
                        }
                    }
                }
                item("tools") {
                    FlowGroup {
                        ManageLink(copyText(R.string.widget_editor_save_as_theme), null) { name = target.theme?.name.orEmpty() }
                        if (actual.isNotEmpty()) ManageLink(copyText(R.string.widget_editor_copy_settings), null) { copying = true }
                        ManageLink(copyText(R.string.widget_editor_reset_draft), copyText(R.string.widget_editor_reset_draft_desc)) {
                            pushDraft(defaultStyle)
                        }
                        if (target.theme == null) ManageLink(copyText(R.string.widget_editor_reset_saved), null) { reset = true }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = FlowSpace.gutter, vertical = FlowSpace.small),
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.small), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { haptics.tap(); close() }) { Text(copyText(R.string.copy_otmena)) }
            Box(Modifier.weight(1f)) {
                MainButton(copyText(if (target.theme != null) R.string.widget_editor_save_theme_btn else R.string.widget_apply)) {
                    haptics.success()
                    vm.changeWidgets { book ->
                        when {
                            target.theme != null -> book.saveTheme(target.theme.name, draft, target.theme.id)
                            target.instance != null -> book.apply(target.instance, draft)
                            target.key == "global" -> book.apply(null, draft)
                            else -> book.kind(target.kind, draft)
                        }
                    }
                    close()
                }
            }
        }
    }
    if (controls) FlowSheet(copyText(R.string.widget_editor_preview), { controls = false }) {
        MenuChoice(copyText(R.string.widget_preview_moment_label), PreviewMoment.entries, moment, { data.config.sessionKind.text(it.labelRes) }) { moment = it }
        MenuChoice(copyText(R.string.widget_preview_size_label), listOf(-1) + previewSizes.indices, sizeIndex, { index ->
            previewSizes.getOrNull(index)?.label ?: copyText(R.string.widget_preview_size_default)
        }) { sizeIndex = it }
        MenuChoice(copyText(R.string.widget_preview_backdrop_label), PreviewBackdrop.entries, backdrop, { it.label }) { selected ->
            if (selected == PreviewBackdrop.PHOTO) images.launch(arrayOf("image/*")) else backdrop = selected
        }
        MenuChoice(copyText(R.string.widget_preview_night_label), PreviewNight.entries, night, { it.label }) { night = it }
        MenuChoice(
            copyText(R.string.widget_preview_subject_label),
            listOf(
                R.string.widget_preview_sample_math,
                R.string.widget_preview_sample_social,
                R.string.widget_preview_sample_bio,
                R.string.widget_preview_sample_history,
                R.string.widget_preview_sample_english
            ).map { copyText(it) },
            subject,
            { it }
        ) { subject = it }
        SwitchLine(copyText(R.string.widget_preview_long_name), longName) { longName = it }
        WidgetNumber(copyText(R.string.widget_preview_rows), sampleRows, 2..16) { sampleRows = it }
    }
    if (copying) FlowSheet(copyText(R.string.widget_editor_copy_settings), { copying = false }) {
        actual.forEach { other ->
            if (other.id != target.instance) ManageLink(copyText(R.string.widget_instance_title, other.kind.label, other.ordinal), null) {
                pushDraft(library.style(other.id, other.kind) ?: WidgetStyle.forKind(other.kind))
                copying = false
            }
        }
        library.themes.forEach { theme ->
            ManageLink(theme.name, copyText(R.string.widget_saved_theme)) { pushDraft(theme.style); copying = false }
        }
    }
    name?.let { proposed ->
        val atLimit = library.themes.size >= 50 && target.theme == null
        FlowSheet(copyText(R.string.widget_editor_save_theme_btn), { name = null }) {
            Field(copyText(R.string.copy_nazvanie), proposed, { name = it.take(60) })
            if (atLimit) Caption(copyText(R.string.widget_theme_limit_save), color = LocalFlow.current.red)
            MainButton(copyText(R.string.copy_sohranit), proposed.isNotBlank() && !atLimit) {
                vm.changeWidgets { it.saveTheme(proposed, draft, target.theme?.id) }
                name = null
            }
        }
    }
    if (reset) Confirm(copyText(R.string.widget_reset_confirm_title), copyText(R.string.widget_reset_confirm_body),
        copyText(R.string.widget_editor_reset_draft), { reset = false }) {
        vm.changeWidgets {
            when {
                target.instance != null -> it.apply(target.instance, null)
                target.key == "global" -> it.apply(null, null)
                else -> it.kind(target.kind, null)
            }
        }
        close()
    }
}
