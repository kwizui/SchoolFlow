package app.schoolflow.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.workbook.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Composable
internal fun WorkbookLessonSection(
    state: WorkbookLessonUiState,
    ownerKey: String,
    account: DiaryAccountEntity?,
    onAddFiles: (List<Uri>) -> Unit,
    onRemoveFile: (String) -> Unit,
    onSetVariant: (Int?) -> Unit,
    onSubmit: () -> Unit,
    onDownloadFile: suspend (WorkbookFile) -> Result<File>,
    onClearMessage: () -> Unit,
    onRetryLoad: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = LocalFlow.current
    val haptics = LocalHaptics.current

    var showPickerSheet by rememberSaveable { mutableStateOf(false) }
    var showConfirmSubmit by remember { mutableStateOf(false) }
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var localNotice by remember { mutableStateOf<String?>(null) }
    var previewBitmapPath by remember { mutableStateOf<String?>(null) }
    var downloadingUuid by remember { mutableStateOf<String?>(null) }

    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val path = pendingCameraPath
        pendingCameraPath = null
        if (saved && !path.isNullOrBlank()) {
            val file = File(path)
            if (file.isFile && file.length() > 0L) {
                val uri = runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
                if (uri != null) onAddFiles(listOf(uri))
                else localNotice = "Не удалось добавить снимок."
            }
        } else if (!path.isNullOrBlank()) {
            runCatching { File(path).delete() }
        }
    }

    val pickGallery = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(WorkbookLimits.MAX_FILES_PER_WORK)
    ) { uris ->
        if (uris.isNotEmpty()) onAddFiles(uris)
    }

    val pickDocuments = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            onAddFiles(uris)
        }
    }

    val isUploading = state.uploadPhase == WorkbookUploadPhase.PREPARING ||
        state.uploadPhase == WorkbookUploadPhase.UPLOADING
    val draft = state.draft
    val work = state.workDetail

    MeshCard {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Электронная тетрадь",
                Modifier.weight(1f),
                color = JournalText,
                style = MaterialTheme.typography.titleMedium
            )
            if (state.loading && work == null) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = c.accent
                )
            }
        }

        if (work != null && work.hasDisplayableContent) {
            WorkbookWorkSummaryBlock(
                work = work,
                downloadingUuid = downloadingUuid,
                onOpenFile = { file ->
                    downloadingUuid = file.fileUuid
                    scope.launch {
                        val res = onDownloadFile(file)
                        downloadingUuid = null
                        res.onSuccess { localFile ->
                            if (file.isImage) {
                                previewBitmapPath = localFile.absolutePath
                            } else {
                                openWorkbookLocalFile(context, localFile, file.extension) { err ->
                                    localNotice = err
                                }
                            }
                        }.onFailure { err ->
                            localNotice = err.message ?: "Не удалось открыть файл."
                        }
                    }
                }
            )
        } else if (work != null && work.isArchived) {
            Caption("Отправленные файлы перенесены в архив.", color = JournalMuted)
        } else if (!state.loading && state.loadPhase == WorkbookLoadPhase.ERROR && !state.loadError.isNullOrBlank()) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Caption(state.loadError, Modifier.weight(1f), color = c.red)
                if (onRetryLoad != null) {
                    TextButton(onClick = onRetryLoad, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                        Text("Повторить", color = c.accent)
                    }
                }
            }
        }

        if (state.canAttach && account != null) {
            if (work != null && work.hasDisplayableContent) {
                FlowDivider()
            }

            if (draft != null && draft.files.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Caption(
                        "Черновик · ${draft.files.size} из ${WorkbookLimits.MAX_FILES_PER_WORK}",
                        Modifier.weight(1f),
                        color = JournalMuted
                    )
                    if (!isUploading) {
                        Caption("Сохраняется автоматически", color = c.tertiary)
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    draft.files.forEach { file ->
                        key(file.localId) {
                            WorkbookDraftFileRow(
                                file = file,
                                enabled = !isUploading,
                                onPreview = {
                                    if (file.isImage) {
                                        previewBitmapPath = file.localPath
                                    } else {
                                        val localFile = File(file.localPath)
                                        if (localFile.isFile) {
                                            openWorkbookLocalFile(context, localFile, file.extension) { err ->
                                                localNotice = err
                                            }
                                        }
                                    }
                                },
                                onRemove = {
                                    haptics.delete()
                                    onRemoveFile(file.localId)
                                }
                            )
                        }
                    }
                }

                WorkbookVariantSelector(
                    selected = draft.variant,
                    enabled = !isUploading,
                    onSelect = onSetVariant
                )

                AnimatedVisibility(visible = isUploading, enter = fadeIn(), exit = fadeOut()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val progressText = when {
                            state.uploadPhase == WorkbookUploadPhase.PREPARING -> "Подготавливаем отправку…"
                            state.uploadProgressTotal > 0 ->
                                "Отправляем файл ${state.uploadProgressCurrent.coerceAtLeast(1)} из ${state.uploadProgressTotal}…"
                            else -> "Отправляем работу…"
                        }
                        Caption(progressText, color = c.accent)
                        if (state.uploadProgressTotal > 0 && state.uploadPhase == WorkbookUploadPhase.UPLOADING) {
                            LinearProgressIndicator(
                                progress = {
                                    (state.uploadProgressCurrent.toFloat() / state.uploadProgressTotal.toFloat()).coerceIn(0f, 1f)
                                },
                                modifier = Modifier.fillMaxWidth().clip(CircleShape),
                                color = c.accent,
                                trackColor = c.line
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().clip(CircleShape),
                                color = c.accent,
                                trackColor = c.line
                            )
                        }
                    }
                }
            }

            val feedback = localNotice ?: state.message
            if (!feedback.isNullOrBlank()) {
                val tone = when {
                    state.uploadPhase == WorkbookUploadPhase.SENT && localNotice == null -> c.green
                    state.uploadPhase == WorkbookUploadPhase.OFFLINE_SAVED && localNotice == null -> c.amber
                    localNotice != null || state.isError -> c.red
                    else -> JournalMuted
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Caption(feedback, Modifier.weight(1f), color = tone)
                    ActionIcon(Glyph.CLOSE, "Скрыть сообщение") {
                        localNotice = null
                        onClearMessage()
                    }
                }
            }

            // Mandatory primary blue button on every lesson card.
            Button(
                onClick = {
                    haptics.tap()
                    localNotice = null
                    showPickerSheet = true
                },
                enabled = !isUploading && (draft?.files?.size ?: 0) < WorkbookLimits.MAX_FILES_PER_WORK,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = FlowShape.control,
                elevation = null,
                colors = ButtonDefaults.buttonColors(
                    containerColor = c.accent,
                    contentColor = Color.White,
                    disabledContainerColor = c.raised,
                    disabledContentColor = c.secondary
                )
            ) {
                FlowIcon(Glyph.ATTACH, if (isUploading) c.secondary else Color.White, Modifier.size(20.dp))
                Spacer(Modifier.width(4.dp))
                Text("Прикрепить файл", fontWeight = FontWeight.Medium)
            }

            if (draft != null && draft.files.isNotEmpty() && !isUploading) {
                OutlinedButton(
                    onClick = {
                        haptics.tap()
                        showConfirmSubmit = true
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    shape = FlowShape.control,
                    border = androidx.compose.foundation.BorderStroke(1.dp, c.accent.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = c.accent)
                ) {
                    FlowIcon(Glyph.SEND, c.accent, Modifier.size(17.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Отправить работу", fontWeight = FontWeight.Medium)
                }
            }
        } else if (!state.loading) {
            Caption("Отправка работ недоступна для этого урока.", color = JournalMuted)
        }
    }

    if (showPickerSheet) {
        FlowSheet(
            title = "Прикрепить файл",
            close = { showPickerSheet = false }
        ) {
            WorkbookPickerOption(
                glyph = Glyph.CAMERA,
                title = "Сделать фото",
                subtitle = "Снимок с камеры"
            ) {
                showPickerSheet = false
                try {
                    val dir = File(context.cacheDir, "camera_captures").apply { mkdirs() }
                    val file = File(dir, "work_${System.currentTimeMillis()}.jpg")
                    pendingCameraPath = file.absolutePath
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    takePhoto.launch(uri)
                } catch (_: ActivityNotFoundException) {
                    pendingCameraPath = null
                    localNotice = "Камера недоступна на этом устройстве."
                } catch (_: Exception) {
                    pendingCameraPath = null
                    localNotice = "Не удалось открыть камеру."
                }
            }
            FlowDivider()
            WorkbookPickerOption(
                glyph = Glyph.IMAGE,
                title = "Выбрать из галереи",
                subtitle = "Фотографии и скриншоты"
            ) {
                showPickerSheet = false
                try {
                    pickGallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (_: Exception) {
                    localNotice = "Не удалось открыть галерею."
                }
            }
            FlowDivider()
            WorkbookPickerOption(
                glyph = Glyph.ATTACH,
                title = "Выбрать из хранилища",
                subtitle = "Документы и изображения"
            ) {
                showPickerSheet = false
                try {
                    pickDocuments.launch(WorkbookLimits.ALLOWED_DOCUMENT_MIME_TYPES)
                } catch (_: Exception) {
                    localNotice = "Не удалось открыть хранилище файлов."
                }
            }
        }
    }

    if (showConfirmSubmit && draft != null) {
        Confirm(
            title = "Отправить работу?",
            text = "К уроку будет прикреплено файлов: ${draft.files.size}. Работа станет видна учителю.",
            positive = "Отправить",
            dismiss = { showConfirmSubmit = false }
        ) {
            showConfirmSubmit = false
            onSubmit()
        }
    }

    previewBitmapPath?.let { path ->
        WorkbookImagePreviewDialog(path = path) { previewBitmapPath = null }
    }
}

@Composable
internal fun GradeWorkbookSection(
    work: WorkbookWorkDetail,
    onDownloadFile: suspend (WorkbookFile) -> Result<File>,
    onOpenLesson: (() -> Unit)? = null
) {
    if (!work.hasDisplayableContent) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = LocalFlow.current
    var downloadingUuid by remember { mutableStateOf<String?>(null) }
    var previewBitmapPath by remember { mutableStateOf<String?>(null) }
    var errorNotice by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .padding(horizontal = FlowSpace.gutter, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Caption("Электронная тетрадь", color = JournalMuted)
                Text(work.workType.displayTitle, color = JournalText, style = MaterialTheme.typography.titleMedium)
            }
            if (!work.statusLabel.isNullOrBlank()) {
                Tag(work.statusLabel, color = c.accent, dot = true)
            }
        }

        WorkbookWorkSummaryBlock(
            work = work,
            downloadingUuid = downloadingUuid,
            onOpenFile = { file ->
                downloadingUuid = file.fileUuid
                scope.launch {
                    val res = onDownloadFile(file)
                    downloadingUuid = null
                    res.onSuccess { localFile ->
                        if (file.isImage) {
                            previewBitmapPath = localFile.absolutePath
                        } else {
                            openWorkbookLocalFile(context, localFile, file.extension) { err ->
                                errorNotice = err
                            }
                        }
                    }.onFailure { err ->
                        errorNotice = err.message ?: "Не удалось открыть файл."
                    }
                }
            }
        )

        if (!errorNotice.isNullOrBlank()) {
            Caption(errorNotice.orEmpty(), color = c.red)
        }

        if (onOpenLesson != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .journalClick(onOpenLesson),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FlowIcon(Glyph.BOOK, c.accent, Modifier.size(18.dp))
                Text("Открыть работу в уроке", Modifier.weight(1f), color = JournalText, style = MaterialTheme.typography.labelLarge)
                FlowIcon(Glyph.NEXT, JournalMuted, Modifier.size(15.dp))
            }
        }
    }

    previewBitmapPath?.let { path ->
        WorkbookImagePreviewDialog(path = path) { previewBitmapPath = null }
    }
}

@Composable
private fun WorkbookWorkSummaryBlock(
    work: WorkbookWorkDetail,
    downloadingUuid: String?,
    onOpenFile: (WorkbookFile) -> Unit
) {
    val c = LocalFlow.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!work.statusLabel.isNullOrBlank()) {
            Caption("Статус проверки: ${work.statusLabel}", color = c.accent)
        }
        val markValues = work.marks.flatMap { it.values }.map { it.gradeOrigin }.filter { it.isNotBlank() }
        if (markValues.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Caption("Оценка:", color = JournalMuted)
                markValues.forEach { origin ->
                    GradeBadge(
                        displayText = origin,
                        numericValue = origin.toIntOrNull(),
                        visualSize = 32.dp,
                        fontSizeSp = 15,
                        cornerRadius = 9.dp
                    )
                }
            }
        }
        if (!work.teacherComment.isNullOrBlank()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(FlowShape.control)
                    .background(c.raised)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Caption("Комментарий учителя", color = JournalMuted)
                Text(work.teacherComment, color = JournalText, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (work.workFiles.isNotEmpty()) {
            Caption("Отправленные файлы · ${work.workFiles.size}", color = JournalMuted)
            work.workFiles.forEach { file ->
                key(file.fileUuid.ifBlank { "${file.fileName}_${file.orderNumber}" }) {
                    WorkbookRemoteFileRow(
                        file = file,
                        downloading = downloadingUuid == file.fileUuid,
                        onOpen = { onOpenFile(file) }
                    )
                }
            }
        }
        if (work.taskFiles.isNotEmpty()) {
            Caption("Файлы задания · ${work.taskFiles.size}", color = JournalMuted)
            work.taskFiles.forEach { file ->
                key("task_${file.fileUuid.ifBlank { "${file.fileName}_${file.orderNumber}" }}") {
                    WorkbookRemoteFileRow(
                        file = file,
                        downloading = downloadingUuid == file.fileUuid,
                        onOpen = { onOpenFile(file) }
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkbookRemoteFileRow(
    file: WorkbookFile,
    downloading: Boolean,
    onOpen: () -> Unit
) {
    val c = LocalFlow.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.control)
            .background(c.raised)
            .journalClick(onOpen)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        FlowIcon(if (file.isImage) Glyph.IMAGE else Glyph.BOOK, c.accent, Modifier.size(20.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                file.fileName.ifBlank { "Файл" },
                color = JournalText,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val meta = listOfNotNull(
                file.extension.uppercase(Locale.ROOT).takeIf { it.isNotBlank() },
                file.size.takeIf { it > 0L }?.let(WorkbookLimits::formatSize)
            ).joinToString(" · ")
            if (meta.isNotBlank()) Caption(meta, color = JournalMuted)
        }
        if (downloading) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.accent)
        } else {
            FlowIcon(Glyph.DOWNLOAD, JournalMuted, Modifier.size(18.dp))
        }
    }
}

@Composable
private fun WorkbookDraftFileRow(
    file: WorkbookDraftFile,
    enabled: Boolean,
    onPreview: () -> Unit,
    onRemove: () -> Unit
) {
    val c = LocalFlow.current
    val thumb by produceState<Bitmap?>(null, file.localPath, file.isImage) {
        if (file.isImage) {
            value = withContext(Dispatchers.IO) { decodeSampledBitmap(file.localPath, 160) }
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.control)
            .background(c.raised)
            .clickable(enabled = enabled, role = Role.Button, onClick = onPreview)
            .padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (thumb != null) {
            Image(
                bitmap = thumb!!.asImageBitmap(),
                contentDescription = file.fileName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp))
            )
        } else {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(c.selectedSurface),
                contentAlignment = Alignment.Center
            ) {
                FlowIcon(if (file.isImage) Glyph.IMAGE else Glyph.ATTACH, c.accent, Modifier.size(20.dp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                file.fileName,
                color = JournalText,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Caption(
                "${file.extension.uppercase(Locale.ROOT)} · ${WorkbookLimits.formatSize(file.sizeBytes)}",
                color = JournalMuted
            )
        }
        ActionIcon(Glyph.CLOSE, "Удалить файл", enabled = enabled, onClick = onRemove)
    }
}

@Composable
private fun WorkbookVariantSelector(
    selected: Int?,
    enabled: Boolean,
    onSelect: (Int?) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Caption("Вариант (необязательно)", color = JournalMuted)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val options: List<Int?> = listOf(null) + (1..6).toList()
            options.forEach { variant ->
                val active = variant == selected
                Box(
                    Modifier
                        .clip(FlowShape.control)
                        .background(if (active) c.accent.copy(alpha = 0.2f) else c.raised)
                        .border(
                            1.dp,
                            if (active) c.accent.copy(alpha = 0.7f) else c.fieldOutline,
                            FlowShape.control
                        )
                        .clickable(enabled = enabled, role = Role.RadioButton) {
                            haptics.select()
                            onSelect(variant)
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(
                        variant?.toString() ?: "Без",
                        color = if (active) c.accent else JournalMuted,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkbookPickerOption(
    glyph: Glyph,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .springClickable(pressedScale = 0.98f) {
                haptics.tap()
                onClick()
            }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SymbolTile(glyph)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = c.text, style = MaterialTheme.typography.titleMedium)
            Caption(subtitle, color = c.secondary)
        }
        FlowIcon(Glyph.NEXT, c.secondary, Modifier.size(16.dp))
    }
}

@Composable
private fun WorkbookImagePreviewDialog(path: String, close: () -> Unit) {
    val c = LocalFlow.current
    val bitmap by produceState<Bitmap?>(null, path) {
        value = withContext(Dispatchers.IO) { decodeSampledBitmap(path, 1600) }
    }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier.fillMaxSize().background(c.background).clickable(onClick = close),
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = "Предпросмотр",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(16.dp)
                )
            } else {
                CircularProgressIndicator(color = c.accent)
            }
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(16.dp)
                    .clip(CircleShape)
                    .background(c.raised)
            ) {
                ActionIcon(Glyph.CLOSE, "Закрыть", onClick = close)
            }
        }
    }
}

private fun decodeSampledBitmap(path: String, maxDim: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
        sample *= 2
    }
    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

private fun openWorkbookLocalFile(
    context: Context,
    file: File,
    extension: String,
    onError: (String) -> Unit
) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val ext = extension.lowercase(Locale.ROOT).ifBlank { file.extension.lowercase(Locale.ROOT) }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "Открыть файл"))
    }.onFailure {
        onError("На устройстве нет приложения для открытия этого файла.")
    }
}
