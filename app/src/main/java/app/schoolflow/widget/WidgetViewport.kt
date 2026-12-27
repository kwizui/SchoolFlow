package app.schoolflow.widget

import android.appwidget.AppWidgetManager
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import kotlin.math.abs

internal class WidgetViewport(kind: WidgetKind, options: Bundle) {
    private fun Bundle.positive(key: String, fallback: Int) = getInt(key).takeIf { it > 0 } ?: fallback

    private val width = options.positive(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, kind.width)
    private val height = options.positive(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, kind.height)
    val portrait = SizeF(width.toFloat(), options.positive(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, height).toFloat())
    val landscape = SizeF(options.positive(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, width).toFloat(), height.toFloat())

    @Suppress("DEPRECATION")
    val responsive: List<SizeF> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty().filter {
            it.width > 0f && it.height > 0f && it.width.isFinite() && it.height.isFinite()
        }.distinct().takeIf { it.size <= 16 }.orEmpty()
    } else emptyList()

    val hostSizes get() = responsive.ifEmpty { listOf(portrait, landscape).distinct() }

    fun preferred(inLandscape: Boolean): SizeF {
        val expected = if (inLandscape) landscape else portrait
        return responsive.minByOrNull { abs(it.width - expected.width) + abs(it.height - expected.height) } ?: expected
    }
}
