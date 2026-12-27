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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.SchoolViewModel
import app.schoolflow.ai.AiViewModel
import app.schoolflow.data.AttachmentStore
import app.schoolflow.data.SchoolData
import app.schoolflow.domain.parseMinute
import app.schoolflow.ocr.ImportParsers
import app.schoolflow.ocr.ImportedLesson
import app.schoolflow.ocr.ImportedScheduleDay
import app.schoolflow.ocr.ImportedScheduleSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun ScheduleImportScreen(
    data: SchoolData,
    vm: SchoolViewModel,
    aiVm: AiViewModel,
    back: () -> Unit,
    onSaved: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val aiSettings by aiVm.settings.collectAsStateWithLifecycle()

    var imagePaths by remember { mutableStateOf<List<String>>(emptyList()) }
    var pendingCameraPath by remember { mutableStateOf<String?>(null) }
    var croppingIndex by remember { mutableStateOf<Int?>(null) }
    var useCloud by rememberSaveable { mutableStateOf(false) }
    var cloudConsentChecked by rememberSaveable { mutableStateOf(aiSettings.cloudPrivacyConsentGiven) }
    var recognizing by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<ImportedScheduleSchema?>(null) }
    var editingTarget by remember { mutableStateOf<Pair<Int, Int>?>(null) } // weekday to lessonIndex
    var previousBackup by remember { mutableStateOf<SchoolData?>(null) }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) {
            val imported = uris.mapNotNull { AttachmentStore.importImage(context, it, "ai_attachments") }
            imagePaths = imagePaths + imported
            errorMsg = null
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val path = pendingCameraPath
        pendingCameraPath = null
        if (ok && path != null) {
            val f = File(path)
            if (f.isFile) {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                AttachmentStore.importImage(context, uri, "ai_attachments")?.let {
                    imagePaths = imagePaths + it
                    errorMsg = null
                }
            }
        }
    }

    val hasCloudAccount = aiSettings.usesAccountQuota
    val directCloudReady = remember { aiVm.isDirectCloudConfigured() }
    val cloudReady = directCloudReady || aiSettings.cloudEnabled

    FlowPage {
        item("header") {
            FlowTitle(
                "Импорт расписания",
                "Загрузите скриншоты или фото расписания — предметы, время и кабинеты распознаются автоматически",
                back = back
            )
        }

        item("images") {
            Panel {
                Section("1. Выберите скриншоты или фото", "Можно загрузить несколько изображений — система объединит их и уберёт дубликаты.")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    TextButton({ galleryLauncher.launch("image/*") }, Modifier.weight(1f)) {
                        Text("Из галереи")
                    }
                    TextButton({
                        runCatching {
                            val (uri, file) = AttachmentStore.createCameraCaptureUri(context)
                            pendingCameraPath = file.absolutePath
                            cameraLauncher.launch(uri)
                        }
                    }, Modifier.weight(1f)) {
                        Text("Сделать фото")
                    }
                }
                if (imagePaths.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        imagePaths.forEachIndexed { idx, path ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box {
                                    AttachmentThumb(path, sizeDp = 88) { croppingIndex = idx }
                                    Box(
                                        Modifier
                                            .align(Alignment.TopEnd)
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .background(c.background.copy(alpha = 0.85f))
                                            .clickable { imagePaths = imagePaths.filterIndexed { i, _ -> i != idx } },
                                        contentAlignment = Alignment.Center
                                    ) { FlowIcon(Glyph.CLOSE, c.text, Modifier.size(12.dp)) }
                                }
                                Caption("Обрезать", color = c.accent, modifier = Modifier.clickable { croppingIndex = idx })
                            }
                        }
                    }
                    Caption("Нажмите «Обрезать» на любом фото, чтобы скрыть лишние области и персональные данные.")
                }
            }
        }

        item("engine-choice") {
            Panel {
                Section("2. Способ распознавания")
                Choices(
                    listOf(false, true),
                    useCloud,
                    { cloud -> if (cloud) "Облачный ИИ" else "На устройстве (офлайн)" }
                ) { useCloud = it }

                if (!useCloud) {
                    Quiet("Распознавание выполняется прямо на устройстве без интернета и не расходует дневной лимит.")
                } else {
                    Quiet("Облачный ИИ точнее распознаёт сложные таблицы и кабинеты. Изображения используются только для анализа и не сохраняются.")
                    if (!hasCloudAccount) {
                        Text(
                            "Для облачного распознавания войдите в аккаунт SchoolFlow.",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.amber
                        )
                    }
                    if (!cloudReady) {
                        Text(
                            "Облачное распознавание сейчас недоступно. Включите облачный режим в настройках ИИ или выберите офлайн-режим.",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.amber
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().clickable { cloudConsentChecked = !cloudConsentChecked },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        Checkbox(cloudConsentChecked, {
                            cloudConsentChecked = it
                            aiVm.setCloudPrivacyConsent(it)
                        })
                        Caption("Я даю согласие на временную облачную обработку выбранных изображений.")
                    }
                }

                if (useCloud) AiQuotaCaption(aiSettings, aiVm)
                val canRecognize = imagePaths.isNotEmpty() && !recognizing &&
                    (!useCloud || (hasCloudAccount && cloudReady && cloudConsentChecked))
                MainButton(if (recognizing) "Распознавание…" else "Запустить распознавание", enabled = canRecognize) {
                    recognizing = true
                    errorMsg = null
                    aiVm.recognizeSchedule(
                        imagePaths = imagePaths,
                        useCloud = useCloud,
                        existingSubjects = data.subjects.map { it.name }
                    ) { schema, err ->
                        recognizing = false
                        if (err != null) {
                            errorMsg = err
                        } else if (schema != null) {
                            preview = schema
                        }
                    }
                }
                if (recognizing) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.line)
                }
                errorMsg?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodyMedium, color = c.red)
                }
            }
        }

        val currentPreview = preview
        if (currentPreview != null) {
            item("preview-header") {
                Section(
                    "3. Предпросмотр расписания",
                    "Текущее расписание не изменится до вашего подтверждения. Нажмите на любой урок для редактирования."
                )
            }
            if (currentPreview.warnings.isNotEmpty()) {
                item("warnings") {
                    Panel {
                        currentPreview.warnings.forEach { w ->
                            Caption("• $w", color = c.amber)
                        }
                    }
                }
            }
            if (currentPreview.days.isEmpty()) {
                item("empty-preview") {
                    Panel {
                        Quiet("Уроки не обнаружены автоматически. Вы можете добавить день вручную или выбрать другие изображения.")
                        TextButton({
                            preview = currentPreview.copy(
                                days = listOf(ImportedScheduleDay(1, listOf(ImportedLesson(1, null, "08:30", "09:15", 45, null, null, true))))
                            )
                        }) { Text("Добавить день вручную") }
                    }
                }
            }
            currentPreview.days.forEach { day ->
                item("day-hdr-${day.weekday}") {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Section(weekdays.getOrElse(day.weekday - 1) { "День ${day.weekday}" }, "${day.lessons.size} ур.")
                        TextButton({
                            val nextPos = day.lessons.size + 1
                            val updatedDays = currentPreview.days.map { d ->
                                if (d.weekday == day.weekday) {
                                    d.copy(lessons = d.lessons + ImportedLesson(nextPos, null, null, null, null, null, null, true))
                                } else d
                            }
                            preview = ImportParsers.validateAndNormalizeSchedule(currentPreview.copy(days = updatedDays))
                        }) { Text("+ Урок") }
                    }
                }
                items(day.lessons.withIndex().toList(), key = { "imp-${day.weekday}-${it.index}" }) { (idx, lesson) ->
                    Panel(
                        Modifier
                            .border(1.dp, if (lesson.needsFill) c.amber else Color.Transparent, FlowShape.card)
                            .clickable { editingTarget = day.weekday to idx }
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                            Caption("${lesson.position}.")
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    lesson.subject?.ifBlank { null } ?: "Предмет не распознан (требует заполнения)",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (lesson.subject.isNullOrBlank()) c.amber else c.text
                                )
                                val timeText = if (lesson.startTime != null && lesson.endTime != null) {
                                    "${lesson.startTime}–${lesson.endTime}" + (lesson.durationMinutes?.let { " ($it мин)" } ?: "")
                                } else "Время требует заполнения"
                                val meta = listOfNotNull(
                                    timeText,
                                    app.schoolflow.domain.RoomFormat.formatRoomShort(lesson.room).takeIf { it.isNotBlank() },
                                    lesson.breakAfterMinutes?.let { "перемена $it мин" }
                                ).joinToString(" · ")
                                Caption(meta, color = if (lesson.startTime == null || lesson.endTime == null) c.amber else c.secondary)
                            }
                            ActionIcon(Glyph.EDIT, "Редактировать") { editingTarget = day.weekday to idx }
                            ActionIcon(Glyph.TRASH, "Удалить") {
                                val updatedDays = currentPreview.days.mapNotNull { d ->
                                    if (d.weekday != day.weekday) d
                                    else {
                                        val nextLessons = d.lessons.filterIndexed { i, _ -> i != idx }
                                        if (nextLessons.isEmpty()) null else d.copy(lessons = nextLessons)
                                    }
                                }
                                preview = ImportParsers.validateAndNormalizeSchedule(currentPreview.copy(days = updatedDays))
                            }
                        }
                    }
                }
            }

            item("confirm-actions") {
                val hasUnfilled = currentPreview.days.any { d -> d.lessons.any { it.needsFill } }
                val hasValidLessons = currentPreview.days.any { d -> d.lessons.any { !it.needsFill } }
                Panel {
                    if (hasUnfilled) {
                        Text(
                            "Некоторые поля помечены как «требует заполнения». Заполните их перед сохранением (незаполненные строки не будут добавлены).",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.amber
                        )
                    }
                    MainButton("Подтвердить и сохранить расписание", enabled = hasValidLessons) {
                        val snapshotBefore = data
                        previousBackup = snapshotBefore
                        vm.edit(
                            success = "Расписание импортировано.",
                            undo = {
                                vm.edit(success = "Предыдущее расписание восстановлено.") { snapshotBefore }
                            },
                            complete = onSaved
                        ) { state ->
                            ImportParsers.applyScheduleToSchoolData(state, currentPreview)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                        TextButton({ preview = null }, Modifier.weight(1f)) { Text("Отменить импорт") }
                        previousBackup?.let { snap ->
                            TextButton({
                                vm.edit(success = "Предыдущая конфигурация восстановлена.") { snap }
                            }, Modifier.weight(1f)) { Text("Восстановить прежнее") }
                        }
                    }
                }
            }
        }
    }

    editingTarget?.let { (weekday, idx) ->
        val currentSchema = preview ?: return@let
        val lesson = currentSchema.days.firstOrNull { it.weekday == weekday }?.lessons?.getOrNull(idx) ?: return@let
        ImportedLessonEditorSheet(
            weekday = weekday,
            lesson = lesson,
            close = { editingTarget = null },
            save = { newDay, updated ->
                val daysMap = currentSchema.days.associateBy { it.weekday }.toMutableMap()
                if (newDay == weekday) {
                    val d = daysMap[weekday] ?: ImportedScheduleDay(weekday)
                    daysMap[weekday] = d.copy(lessons = d.lessons.mapIndexed { i, l -> if (i == idx) updated else l })
                } else {
                    daysMap[weekday]?.let { oldD ->
                        val rem = oldD.lessons.filterIndexed { i, _ -> i != idx }
                        if (rem.isEmpty()) daysMap.remove(weekday) else daysMap[weekday] = oldD.copy(lessons = rem)
                    }
                    val target = daysMap[newDay] ?: ImportedScheduleDay(newDay)
                    daysMap[newDay] = target.copy(lessons = target.lessons + updated)
                }
                preview = ImportParsers.validateAndNormalizeSchedule(currentSchema.copy(days = daysMap.values.toList()))
                editingTarget = null
            }
        )
    }

    croppingIndex?.let { idx ->
        val path = imagePaths.getOrNull(idx) ?: return@let
        ImageCropSheet(path, close = { croppingIndex = null }) { croppedPath ->
            imagePaths = imagePaths.mapIndexed { i, p -> if (i == idx) croppedPath else p }
            croppingIndex = null
        }
    }
}

@Composable
private fun ImportedLessonEditorSheet(
    weekday: Int,
    lesson: ImportedLesson,
    close: () -> Unit,
    save: (Int, ImportedLesson) -> Unit
) {
    var selectedDay by rememberSaveable { mutableIntStateOf(weekday) }
    var subject by rememberSaveable { mutableStateOf(lesson.subject.orEmpty()) }
    var start by rememberSaveable { mutableStateOf(lesson.startTime.orEmpty()) }
    var end by rememberSaveable { mutableStateOf(lesson.endTime.orEmpty()) }
    var room by rememberSaveable { mutableStateOf(lesson.room.orEmpty()) }

    val startMin = parseMinute(start)
    val endMin = parseMinute(end)
    val validTime = startMin != null && endMin != null && endMin > startMin

    FlowSheet("Редактировать урок", close) {
        SelectField("День недели", (1..7).toList(), selectedDay, { weekdays[it - 1] }) { selectedDay = it }
        Field("Предмет", subject, { subject = it }, error = subject.isBlank())
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
            Field("Начало (ЧЧ:ММ)", start, { start = it.take(5) }, modifier = Modifier.weight(1f), error = startMin == null)
            Field("Окончание (ЧЧ:ММ)", end, { end = it.take(5) }, modifier = Modifier.weight(1f), error = endMin == null || !validTime)
        }
        Field("Кабинет (необязательно)", room, { room = it.take(app.schoolflow.domain.RoomFormat.MAX_ROOM_LENGTH) })
        MainButton("Применить", enabled = subject.isNotBlank() && validTime) {
            if (startMin != null && endMin != null && endMin > startMin) {
                save(
                    selectedDay,
                    lesson.copy(
                        subject = subject.trim(),
                        startTime = start.trim(),
                        endTime = end.trim(),
                        durationMinutes = endMin - startMin,
                        room = app.schoolflow.domain.RoomFormat.sanitizeRoom(room).ifBlank { null },
                        needsFill = false
                    )
                )
            }
        }
    }
}

@Composable
internal fun ImageCropSheet(path: String, close: () -> Unit, onCropped: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var top by remember { mutableFloatStateOf(0f) }
    var bottom by remember { mutableFloatStateOf(1f) }
    var left by remember { mutableFloatStateOf(0f) }
    var right by remember { mutableFloatStateOf(1f) }
    var saving by remember { mutableStateOf(false) }
    val sourceBmp by produceState<Bitmap?>(null, path) {
        value = withContext(Dispatchers.IO) { AttachmentStore.decodeThumbnailBitmap(path, maxDim = 1024) }
    }
    val previewBmp by produceState<Bitmap?>(null, sourceBmp, left, top, right, bottom) {
        val src = sourceBmp
        value = if (src == null) null else withContext(Dispatchers.Default) {
            runCatching { AttachmentStore.cropBitmap(src, left, top, right, bottom) }.getOrNull()
        }
    }

    FlowSheet("Обрезка изображения", close, subtitle = "Обрежьте лишние области и личные данные (ФИО, шапку дневника) перед распознаванием.") {
        previewBmp?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "Предпросмотр обрезки",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).clip(FlowShape.small)
            )
        }
        Caption("Сверху: ${(top * 100).toInt()}%")
        Slider(value = top, onValueChange = { top = it.coerceAtMost(bottom - 0.15f) }, valueRange = 0f..0.8f)
        Caption("Снизу: ${(bottom * 100).toInt()}%")
        Slider(value = bottom, onValueChange = { bottom = it.coerceAtLeast(top + 0.15f) }, valueRange = 0.2f..1f)
        Caption("Слева: ${(left * 100).toInt()}%")
        Slider(value = left, onValueChange = { left = it.coerceAtMost(right - 0.15f) }, valueRange = 0f..0.8f)
        Caption("Справа: ${(right * 100).toInt()}%")
        Slider(value = right, onValueChange = { right = it.coerceAtLeast(left + 0.15f) }, valueRange = 0.2f..1f)
        MainButton("Сохранить обрезку", enabled = previewBmp != null && !saving) {
            val bmp = previewBmp ?: return@MainButton
            saving = true
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    AttachmentStore.saveBitmap(context, bmp, "ai_attachments")
                }
                saving = false
                if (saved != null) onCropped(saved) else close()
            }
        }
    }
}
