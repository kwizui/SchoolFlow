package app.schoolflow.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import app.schoolflow.data.AttachmentStore
import com.googlecode.tesseract.android.TessBaseAPI
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

data class OcrResult(
    val text: String,
    val confidence: Int,
    val warning: String? = null
)

@Singleton
class CyrillicOcrEngine @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataDir: File get() = File(context.filesDir, "tesseract")
    private val ocrMutex = Mutex()

    private fun ensureTrainedData(): Boolean {
        val tessDir = File(dataDir, "tessdata").apply { mkdirs() }
        val rusFile = File(tessDir, "rus.traineddata")
        val expectedSize = runCatching {
            context.assets.openFd("tessdata/rus.traineddata").use { it.length }
        }.getOrElse { -1L }
        if (rusFile.isFile && (if (expectedSize > 0L) rusFile.length() == expectedSize else rusFile.length() > 100_000L)) {
            return true
        }
        val tmpFile = File(tessDir, "rus.traineddata.tmp")
        return runCatching {
            context.assets.open("tessdata/rus.traineddata").use { input ->
                FileOutputStream(tmpFile).use { output -> input.copyTo(output) }
            }
            val copiedOk = tmpFile.isFile &&
                (if (expectedSize > 0L) tmpFile.length() == expectedSize else tmpFile.length() > 100_000L)
            if (!copiedOk) {
                tmpFile.delete()
                return@runCatching false
            }
            if (!tmpFile.renameTo(rusFile)) {
                tmpFile.copyTo(rusFile, overwrite = true)
                tmpFile.delete()
            }
            rusFile.isFile && rusFile.length() > 100_000L
        }.getOrElse {
            runCatching { tmpFile.delete() }
            false
        }
    }

    suspend fun recognizeFile(path: String): OcrResult = withContext(Dispatchers.IO) {
        val rawBitmap = AttachmentStore.decodeFileBitmap(path, maxDim = 2000)
            ?: return@withContext OcrResult("", 0, "Не удалось прочитать изображение.")
        try {
            recognizeBitmap(rawBitmap)
        } finally {
            rawBitmap.recycle()
        }
    }

    suspend fun recognizeBitmap(source: Bitmap): OcrResult = withContext(Dispatchers.IO) {
        if (source.width < 16 || source.height < 16) {
            return@withContext OcrResult("", 0, "Изображение слишком маленькое или повреждено.")
        }
        ocrMutex.withLock {
            if (!ensureTrainedData()) {
                return@withLock OcrResult("", 0, "Не удалось загрузить языковой модуль распознавания.")
            }
            val prepared = preprocessForOcr(source)
            val tess = TessBaseAPI()
            try {
                val ok = tess.init(dataDir.absolutePath, "rus")
                if (!ok) {
                    return@withLock OcrResult("", 0, "Не удалось запустить офлайн-распознавание.")
                }
                tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
                tess.setImage(prepared)
                val text = tess.utF8Text.orEmpty().trim()
                val conf = tess.meanConfidence()
                val warning = when {
                    text.isBlank() -> "Текст не распознан — изображение может быть размытым или пустым."
                    conf in 1..44 -> "Низкое качество распознавания ($conf%). Проверьте результаты перед сохранением."
                    else -> null
                }
                OcrResult(text, conf, warning)
            } catch (_: Exception) {
                OcrResult("", 0, "Не удалось распознать изображение. Попробуйте более чёткий снимок.")
            } finally {
                runCatching { tess.recycle() }
                if (prepared !== source) prepared.recycle()
            }
        }
    }

    private fun preprocessForOcr(src: Bitmap): Bitmap {
        // Ensure ARGB_8888 grayscale with mild contrast boost while bounding max side to prevent OOM.
        val upscale = if (src.width < 900) (900f / src.width).coerceAtMost(2f) else 1f
        val maxSideAfter = maxOf(src.width * upscale, src.height * upscale)
        val scale = if (maxSideAfter > 2200f) upscale * (2200f / maxSideAfter) else upscale
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cm = ColorMatrix().apply { setSaturation(0f) }
        val contrast = 1.25f
        val translate = (-.5f * contrast + .5f) * 255f
        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        cm.postConcat(contrastMatrix)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(src, null, android.graphics.Rect(0, 0, w, h), paint)
        return out
    }
}
