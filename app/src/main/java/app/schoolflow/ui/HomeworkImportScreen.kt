package app.schoolflow.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.SchoolViewModel
import app.schoolflow.ai.AiViewModel
import app.schoolflow.data.AttachmentStore
import app.schoolflow.data.SchoolData
import app.schoolflow.ocr.ImportParsers
import app.schoolflow.ocr.ImportedHomeworkItem
import app.schoolflow.ocr.ImportedHomeworkSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

@Composable
internal fun HomeworkImportScreen(
    data: SchoolData,
    today: LocalDate,
    vm: SchoolViewModel,
    aiVm: AiViewModel,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val aiSettings by aiVm.settings.collectAsStateWithLifecycle()

    val scope = rememberCoroutineScope()
    val maxImages = aiSettings.quota.maxImagesPerRequest.coerceIn(1, 8)
    var imagePaths by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var openedImage by rememberSaveable { mutableStateOf<String?>(null) }
    var requestId by rememberSaveable { mutableStateOf(java.util.UUID.randomUUID().toString()) }
    var importing by remember { mutableStateOf(false) }
    var recognizing by remember { mutableStateOf(false) }
    var recognitionJob by remember { mutableStateOf<Job?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<ImportedHomeworkSchema?>(null) }
    var editingItem by remember { mutableStateOf<ImportedHomeworkItem?>(null) }
    var canUseCloud by remember { mutableStateOf(false) }
    var showConsent by remember { mutableStateOf(false) }
    var lastWasCloud by rememberSaveable { mutableStateOf(false) }

    fun setImages(paths: List<String>) {
        imagePaths = ArrayList(paths)
        requestId = java.util.UUID.randomUUID().toString()
        preview = null
        canUseCloud = false
        lastWasCloud = false
        errorMsg = null
    }

    val leave: () -> Unit = {
        recognitionJob?.cancel()
        imagePaths.forEach { File(it).delete() }
        back()
    }
    BackHandler(openedImage == null && editingItem == null && !showConsent, onBack = leave)

    fun recognize(useCloud: Boolean) {
        recognizing = true
        lastWasCloud = useCloud
        canUseCloud = false
        errorMsg = null
        recognitionJob = aiVm.recognizeHomework(
            imagePaths = imagePaths, requestId = requestId, useCloud = useCloud, today = today,
            existingSubjects = data.subjects.map { it.name },
            existingHomework = data.homework,
            subjectNameById = data.subjects.associate { it.id to it.name }
        ) { schema, error, offerCloud ->
            recognizing = false
            preview = schema
            errorMsg = error
            canUseCloud = offerCloud
        }
    }

    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) {
            val available = (maxImages - imagePaths.size).coerceAtLeast(0)
            importing = true
            scope.launch {
                val imported = withContext(Dispatchers.IO) {
                    uris.take(available).mapNotNull { AttachmentStore.importImage(context, it, "mesh_import", temporary = true) }
                }
                setImages(imagePaths + imported)
                importing = false
                if (uris.size > available) errorMsg = "За один раз можно выбрать до $maxImages изображений."
                else if (imported.size < uris.size) errorMsg = "Некоторые изображения не удалось открыть."
            }
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val path = pendingCameraPath
        pendingCameraPath = null
        if (path != null) {
            importing = true
            scope.launch {
                val imported = withContext(Dispatchers.IO) {
                    val file = File(path)
                    try {
                        if (!success || !file.isFile) null else {
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                            AttachmentStore.importImage(context, uri, "mesh_import", temporary = true)
                        }
                    } finally {
                        file.delete()
                    }
                }
                if (imported != null) setImages(imagePaths + imported)
                else if (success) errorMsg = "Не удалось открыть снимок."
                importing = false
            }
        }
    }

    val busy = importing || recognizing
    val canAdd = !busy && imagePaths.size < maxImages
    FlowPage(itemSpacing = FlowSpace.small) {
        item("header") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                ActionIcon(Glyph.BACK, "Назад", onClick = leave)
                Text(
                    "Импорт из МЭШ", Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall
                )
            }
        }
        item("picker") {
            FlowGroup {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    TextButton({ gallery.launch("image/*") }, Modifier.weight(1f), enabled = canAdd) {
                        Text(if (imagePaths.isEmpty()) "Из галереи" else "Добавить фото")
                    }
                    TextButton({
                        runCatching {
                            val (uri, file) = AttachmentStore.createCameraCaptureUri(context)
                            pendingCameraPath = file.absolutePath
                            camera.launch(uri)
                        }.onFailure {
                            pendingCameraPath?.let { File(it).delete() }
                            pendingCameraPath = null
                            errorMsg = "Камера недоступна."
                        }
                    }, Modifier.weight(1f), enabled = canAdd) { Text("Камера") }
                }
                if (imagePaths.isNotEmpty()) {
                    Caption("Выбрано фото: ${imagePaths.size} из $maxImages")
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                        imagePaths.forEach { path ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                AttachmentThumb(path, sizeDp = 76) { openedImage = path }
                                ActionIcon(Glyph.CLOSE, "Удалить фото") {
                                    if (!busy) {
                                        setImages(imagePaths.filterNot { it == path })
                                        File(path).delete()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        item("recognition") {
            FlowGroup {
                Section("Распознавание")
                if (lastWasCloud || aiSettings.usesAccountQuota) AiQuotaCaption(aiSettings, aiVm)
                MainButton(
                    if (recognizing) "Распознаём задания…" else "Распознать задания",
                    enabled = !busy && imagePaths.isNotEmpty() && preview == null
                ) {
                    if (lastWasCloud) showConsent = true else recognize(false)
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.line)
                errorMsg?.let { Text(it, color = c.red, style = MaterialTheme.typography.bodyMedium) }
                if (canUseCloud && !busy) TextButton({ showConsent = true }) { Text("Повторить с помощью облака") }
            }
        }

        val current = preview
        if (current != null) {
            item("found-header") {
                Section("Найденные задания (${current.tasks.size})")
            }
            if (current.warnings.isNotEmpty()) {
                item("hw-warnings") {
                    Panel {
                        current.warnings.forEach { w -> Caption("• $w", color = c.amber) }
                    }
                }
            }
            items(current.tasks, key = { it.id }) { item ->
                Panel(
                    Modifier
                        .border(
                            1.dp,
                            when {
                                item.duplicateOfId != null -> c.secondary
                                item.needsFill -> c.amber
                                else -> c.line
                            },
                            FlowShape.card
                        )
                        .clickable { editingItem = item }
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                        Checkbox(
                            checked = item.selected,
                            onCheckedChange = { checked ->
                                preview = current.copy(tasks = current.tasks.map { if (it.id == item.id) it.copy(selected = checked) else it })
                            }
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(FlowSpace.small), verticalAlignment = Alignment.CenterVertically) {
                                Caption(
                                    item.subject?.ifBlank { null } ?: "Предмет не определён",
                                    color = if (item.subject.isNullOrBlank()) c.amber else c.accent
                                )
                                if (item.duplicateOfId != null) {
                                    Caption("· Дубликат", color = c.amber)
                                }
                            }
                            Text(item.title.ifBlank { "Без названия" }, style = MaterialTheme.typography.titleMedium)
                            if (item.description.isNotBlank() && item.description != item.title) {
                                Quiet(item.description)
                            }
                            val chips = listOfNotNull(
                                item.exercises?.let { "Упр.: $it" },
                                item.pages?.let { "Стр.: $it" },
                                item.dueDateIso?.let { "Срок: $it" }
                            ).joinToString(" · ")
                            if (chips.isNotBlank()) Caption(chips)
                            if (item.dueDateIso == null) Caption("Укажите срок", color = c.amber)
                            if (!item.teacherNotes.isNullOrBlank()) {
                                Caption("Требования учителя: ${item.teacherNotes}", color = c.tertiary)
                            }
                        }
                        ActionIcon(Glyph.EDIT, "Редактировать") { editingItem = item }
                    }
                }
            }

            item("save-selected") {
                val chosenCount = current.tasks.count { it.selected }
                val missing = current.tasks.any { it.selected && it.needsFill }
                if (missing) Caption("Заполните недостающие данные выбранных заданий.", color = c.amber)
                MainButton("Сохранить выбранные ($chosenCount)", enabled = chosenCount > 0 && !missing) {
                    vm.edit(
                        success = "Импортировано заданий: $chosenCount.",
                        complete = leave
                    ) { state ->
                        ImportParsers.buildHomeworkEntities(current.tasks, state, today).first
                    }
                }
            }
        }
    }

    editingItem?.let { item ->
        val currentSchema = preview ?: return@let
        ImportedHomeworkEditorSheet(
            item = item,
            subjects = data.subjects.map { it.name },
            close = { editingItem = null },
            save = { updated ->
                preview = currentSchema.copy(tasks = currentSchema.tasks.map { if (it.id == updated.id) updated else it })
                editingItem = null
            }
        )
    }

    openedImage?.let { path -> PhotoLightbox(path) { openedImage = null } }
    if (showConsent) Confirm(
        "Облачное распознавание",
        "Выбранные изображения будут временно обработаны в облаке для распознавания заданий и сразу удалены после ответа. Убедитесь, что на снимках нет лишних личных данных.",
        "Отправить изображения",
        dismiss = { showConsent = false }
    ) {
        showConsent = false
        recognize(true)
    }

}

@Composable
private fun ImportedHomeworkEditorSheet(
    item: ImportedHomeworkItem,
    subjects: List<String>,
    close: () -> Unit,
    save: (ImportedHomeworkItem) -> Unit
) {
    var subject by rememberSaveable { mutableStateOf(item.subject.orEmpty()) }
    var title by rememberSaveable { mutableStateOf(item.title) }
    var description by rememberSaveable { mutableStateOf(item.description) }
    var exercises by rememberSaveable { mutableStateOf(item.exercises.orEmpty()) }
    var pages by rememberSaveable { mutableStateOf(item.pages.orEmpty()) }
    var teacherNotes by rememberSaveable { mutableStateOf(item.teacherNotes.orEmpty()) }
    var dueDate by remember { mutableStateOf(item.dueDateIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }) }

    FlowSheet("Редактировать найденное ДЗ", close) {
        if (subjects.isNotEmpty()) {
            SelectField("Выбрать из расписания", subjects, subjects.firstOrNull { it.equals(subject, ignoreCase = true) }, { it }) {
                subject = it
            }
        }
        Field("Предмет", subject, { subject = it }, error = subject.isBlank())
        Field("Название", title, { title = it }, error = title.isBlank())
        Field("Текст домашнего задания", description, { description = it }, single = false)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
            Field("Упражнения", exercises, { exercises = it }, modifier = Modifier.weight(1f))
            Field("Страницы", pages, { pages = it }, modifier = Modifier.weight(1f))
        }
        DayField("Указать срок выполнения", dueDate) { dueDate = it }
        Field("Требования учителя", teacherNotes, { teacherNotes = it }, single = false)
        MainButton("Применить", enabled = subject.isNotBlank() && dueDate != null && (title.isNotBlank() || description.isNotBlank())) {
            save(
                item.copy(
                    subject = subject.trim(),
                    title = title.trim().ifBlank { description.trim().take(80) },
                    description = description.trim(),
                    exercises = exercises.trim().ifBlank { null },
                    pages = pages.trim().ifBlank { null },
                    dueDateIso = dueDate?.toString(),
                    teacherNotes = teacherNotes.trim().ifBlank { null },
                    needsFill = false
                )
            )
        }
    }
}
