package app.schoolflow.ui

import android.content.Intent
import android.graphics.Bitmap
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import app.schoolflow.data.AttachmentStore
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.CachedMeshAttachment
import app.schoolflow.diary.isMeshHomeworkAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

@Composable
internal fun MeshHomeworkResources(
    rows: List<StudyMaterialEntity>,
    load: suspend (String) -> CachedMeshAttachment
) {
    val files = rows.filter { it.isMeshHomeworkAttachment() }
    if (files.isNotEmpty()) Caption("Вложения · ${files.size}")
    rows.forEach { row ->
        key(row.id) {
            if (row.isMeshHomeworkAttachment()) MeshHomeworkAttachmentRow(row, load)
            else MeshMaterialRow(row)
        }
    }
}

@Composable
internal fun MeshHomeworkAttachmentRow(row: StudyMaterialEntity, load: suspend (String) -> CachedMeshAttachment) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val extension = row.title.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val guessedMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    val expectsImage = guessedMime?.startsWith("image/") == true
    var cached by remember(row.id, row.url) { mutableStateOf<CachedMeshAttachment?>(null) }
    var busy by remember(row.id, row.url) { mutableStateOf(false) }
    var error by remember(row.id, row.url) { mutableStateOf<String?>(null) }
    var preview by remember(row.id, row.url) { mutableStateOf(false) }
    var saving by remember(row.id, row.url) { mutableStateOf<CachedMeshAttachment?>(null) }

    fun mime(file: CachedMeshAttachment?): String =
        file?.mimeType?.takeIf { it != "application/octet-stream" } ?: guessedMime ?: "application/octet-stream"

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime(cached))) { uri ->
        val file = saving
        saving = null
        if (uri != null && file != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri) ?: throw IOException()
                    output.use { dest -> file.file.inputStream().use { it.copyTo(dest) } }
                }
            } catch (_: IOException) {
                error = "Не удалось сохранить файл"
            } catch (_: SecurityException) {
                error = "Не удалось сохранить файл"
            }
        }
    }
    suspend fun getFile(): CachedMeshAttachment {
        cached?.takeIf { it.file.isFile }?.let { return it }
        return load(row.id).also { cached = it }
    }

    fun runAction(action: (CachedMeshAttachment) -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            try {
                action(getFile())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Не удалось открыть файл. Повторите попытку."
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(row.id, row.url, expectsImage) {
        if (expectsImage && row.url.isNotBlank()) {
            busy = true
            try {
                getFile()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Не удалось загрузить превью"
            } finally {
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(row.title, color = LocalFlow.current.text, style = MaterialTheme.typography.bodyMedium)
        val isImage = mime(cached).startsWith("image/")
        Caption(if (isImage) "Изображение" else extension.uppercase(Locale.ROOT).ifBlank { "Файл" })
        val file = cached
        if (isImage && file != null) {
            MeshAttachmentImage(file.file.absolutePath, 192, Modifier.size(72.dp).journalClick { preview = true }, ContentScale.Crop)
            if (preview) Dialog(onDismissRequest = { preview = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                val c = LocalFlow.current
                Column(Modifier.fillMaxSize().background(c.background).systemBarsPadding()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        ActionIcon(Glyph.BACK, "Закрыть изображение") { preview = false }
                        Text(row.title, color = c.text, style = MaterialTheme.typography.titleSmall)
                    }
                    MeshAttachmentImage(file.file.absolutePath, 1600, Modifier.weight(1f).fillMaxWidth(), ContentScale.Fit)
                }
            }
        }
        when {
            row.url.isBlank() -> Caption("Ссылка на файл недоступна")
            busy -> Caption("Загружаем файл…")
            else -> {
                error?.let { Caption(it) }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Открыть", Modifier.journalClick {
                        runAction { attachment ->
                            if (mime(attachment).startsWith("image/")) preview = true
                            else {
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", attachment.file)
                                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime(attachment))
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            }
                        }
                    }.padding(vertical = 8.dp), color = LocalFlow.current.accent)
                    Text("Скачать", Modifier.journalClick {
                        runAction { attachment ->
                            saving = attachment
                            save.launch(attachment.file.name)
                        }
                    }.padding(vertical = 8.dp), color = LocalFlow.current.accent)
                }
            }
        }
    }
}

@Composable
private fun MeshAttachmentImage(path: String, maxDim: Int, modifier: Modifier, scale: ContentScale) {
    val bitmap by produceState<Bitmap?>(null, path, maxDim) {
        value = withContext(Dispatchers.IO) { AttachmentStore.decodeThumbnailBitmap(path, maxDim) }
    }
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), "Вложенное изображение", modifier, contentScale = scale)
    else Box(modifier, contentAlignment = Alignment.Center) {
        FlowIcon(Glyph.IMAGE, LocalFlow.current.secondary, Modifier.size(22.dp))
    }
}
