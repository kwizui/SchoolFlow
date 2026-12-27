package app.schoolflow.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.LruCache
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

data class AttachedDocument(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String,
    val mimeType: String,
    val extractedText: String? = null,
    val renderedImagePaths: List<String> = emptyList(),
    val sizeBytes: Long = 0L
)

object AttachmentStore {
    private const val MAX_DIM = 1600
    private const val MAX_TEXT_DOC_BYTES = 32_768
    private const val MAX_PDF_PAGES = 3
    private const val CAMERA_CAPTURE_TTL_MS = 24L * 60L * 60L * 1000L

    private val thumbCacheMaxBytes: Int = (Runtime.getRuntime().maxMemory() / 32L)
        .coerceIn(1L * 1024L * 1024L, 4L * 1024L * 1024L)
        .toInt()

    private val thumbnailCache = object : LruCache<String, Bitmap>(thumbCacheMaxBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    fun clearThumbnailCache() {
        thumbnailCache.evictAll()
    }

    fun trimThumbnailCache(aggressive: Boolean) {
        if (aggressive) {
            thumbnailCache.evictAll()
        } else {
            thumbnailCache.trimToSize(thumbCacheMaxBytes / 2)
        }
    }

    /** Removes orphaned temporary camera capture files older than 24 hours from app cache. */
    fun cleanupStaleCameraCaptures(context: Context, maxAgeMs: Long = CAMERA_CAPTURE_TTL_MS): Int {
        val dir = File(context.cacheDir, "camera_captures")
        if (!dir.isDirectory) return 0
        val cutoff = System.currentTimeMillis() - maxAgeMs
        var deleted = 0
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff && file.delete()) {
                deleted++
            }
        }
        return deleted
    }

    val supportedDocumentMimeTypes: Array<String> = arrayOf(
        "text/*",
        "application/pdf",
        "application/json",
        "application/xml",
        "application/csv",
        "text/csv",
        "text/markdown"
    )

    private val textExtensions = setOf(
        "txt", "md", "markdown", "csv", "json", "xml", "html", "htm",
        "kt", "java", "py", "js", "ts", "c", "cpp", "h", "css", "yaml", "yml", "ini", "log"
    )

    fun readSupportedDocument(context: Context, uri: Uri): AttachedDocument? {
        val resolver = context.contentResolver
        var displayName = "document"
        var sizeBytes = 0L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) displayName = c.getString(nameIdx)?.takeIf { it.isNotBlank() } ?: displayName
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) sizeBytes = c.getLong(sizeIdx)
                }
            }
        }
        val mime = resolver.getType(uri).orEmpty().lowercase()
        val ext = displayName.substringAfterLast('.', "").lowercase()

        if (mime == "application/pdf" || ext == "pdf") {
            val pages = renderPdfPages(context, uri)
            if (pages.isEmpty()) return null
            return AttachedDocument(
                displayName = displayName,
                mimeType = "application/pdf",
                extractedText = "[Прикреплён PDF-документ «$displayName», страниц для анализа: ${pages.size}]",
                renderedImagePaths = pages,
                sizeBytes = sizeBytes
            )
        }

        val isText = mime.startsWith("text/") || mime in setOf("application/json", "application/xml", "application/csv") || ext in textExtensions
        if (!isText) return null

        val text = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                val buf = ByteArray(MAX_TEXT_DOC_BYTES)
                val read = stream.read(buf)
                if (read <= 0) "" else String(buf, 0, read, Charsets.UTF_8)
            }
        }.getOrNull()?.trim() ?: return null

        return AttachedDocument(
            displayName = displayName,
            mimeType = mime.ifBlank { "text/plain" },
            extractedText = text,
            sizeBytes = if (sizeBytes > 0L) sizeBytes else text.toByteArray(Charsets.UTF_8).size.toLong()
        )
    }

    private fun renderPdfPages(context: Context, uri: Uri): List<String> = runCatching {
        val out = mutableListOf<String>()
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val count = renderer.pageCount.coerceAtMost(MAX_PDF_PAGES)
                for (i in 0 until count) {
                    renderer.openPage(i).use { page ->
                        val scale = (1200f / maxOf(page.width, page.height).coerceAtLeast(1)).coerceIn(1f, 2f)
                        val w = (page.width * scale).toInt().coerceAtLeast(1)
                        val h = (page.height * scale).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bmp).drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            saveBitmap(context, bmp, "ai_attachments")?.let { out += it }
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    fun createCameraCaptureUri(context: Context): Pair<Uri, File> {
        val dir = File(context.cacheDir, "camera_captures").apply { mkdirs() }
        val file = File(dir, "capture_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return uri to file
    }

    fun importImage(context: Context, uri: Uri, bucket: String = "task_attachments", temporary: Boolean = false): String? {
        val dir = File(if (temporary) context.cacheDir else context.filesDir, bucket).apply { mkdirs() }
        val target = File(dir, "img_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg")
        return runCatching {
            val bitmap = decodeScaledBitmap(context, uri, MAX_DIM) ?: return null
            FileOutputStream(target).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 86, out)
            }
            bitmap.recycle()
            target.absolutePath
        }.getOrNull()
    }

    fun decodeScaledBitmap(context: Context, uri: Uri, maxDim: Int = MAX_DIM): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDim || bounds.outHeight / (sample * 2) >= maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return null
        val maxSide = maxOf(raw.width, raw.height)
        if (maxSide <= maxDim) return raw
        val scale = maxDim.toFloat() / maxSide
        val scaled = Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt().coerceAtLeast(1), (raw.height * scale).toInt().coerceAtLeast(1), true)
        if (scaled != raw) raw.recycle()
        return scaled
    }

    fun decodeFileBitmap(path: String, maxDim: Int = MAX_DIM, preferRgb565: Boolean = false): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDim || bounds.outHeight / (sample * 2) >= maxDim) {
            sample *= 2
        }
        val useRgb565 = preferRgb565 &&
            !path.endsWith(".png", ignoreCase = true) &&
            !path.endsWith(".webp", ignoreCase = true)
        val raw = BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                if (useRgb565) inPreferredConfig = Bitmap.Config.RGB_565
            }
        ) ?: return null
        val maxSide = maxOf(raw.width, raw.height)
        if (maxSide <= maxDim) return raw
        val scale = maxDim.toFloat() / maxSide
        val scaled = Bitmap.createScaledBitmap(
            raw,
            (raw.width * scale).toInt().coerceAtLeast(1),
            (raw.height * scale).toInt().coerceAtLeast(1),
            true
        )
        if (scaled != raw) raw.recycle()
        return scaled
    }

    /** Bounded LRU-cached thumbnail decode to prevent repeated disk I/O during list scrolling. */
    fun decodeThumbnailBitmap(path: String, maxDim: Int = 320): Bitmap? {
        val cacheKey = "$path@$maxDim"
        thumbnailCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }
        val decoded = decodeFileBitmap(path, maxDim, preferRgb565 = true) ?: return null
        thumbnailCache.put(cacheKey, decoded)
        return decoded
    }

    fun fileToJpegBytes(path: String, maxDim: Int = 1280, quality: Int = 82): ByteArray? {
        val bmp = decodeFileBitmap(path, maxDim) ?: return null
        return try {
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    fun fileToBase64(path: String, maxDim: Int = 1280): String? =
        fileToJpegBytes(path, maxDim)?.let { Base64.encodeToString(it, Base64.NO_WRAP) }

    fun cropBitmap(source: Bitmap, leftFrac: Float, topFrac: Float, rightFrac: Float, bottomFrac: Float): Bitmap {
        val l = (source.width * leftFrac.coerceIn(0f, 0.9f)).toInt()
        val t = (source.height * topFrac.coerceIn(0f, 0.9f)).toInt()
        val r = (source.width * rightFrac.coerceIn(0.1f, 1f)).toInt()
        val b = (source.height * bottomFrac.coerceIn(0.1f, 1f)).toInt()
        val w = (r - l).coerceAtLeast(1).coerceAtMost(source.width - l)
        val h = (b - t).coerceAtLeast(1).coerceAtMost(source.height - t)
        return Bitmap.createBitmap(source, l, t, w, h)
    }

    fun saveBitmap(context: Context, bitmap: Bitmap, bucket: String = "ai_attachments"): String? {
        val dir = File(context.filesDir, bucket).apply { mkdirs() }
        val target = File(dir, "crop_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg")
        return runCatching {
            FileOutputStream(target).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out) }
            target.absolutePath
        }.getOrNull()
    }
}
