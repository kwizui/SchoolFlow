package app.schoolflow.widget

import android.content.res.Resources
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import app.schoolflow.R
import app.schoolflow.ui.ru
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Matches the font attributes of the RemoteViews resource inflated by the launcher. */
internal class WidgetTypography(private val resources: Resources) {
    private val faces = LruCache<Pair<WidgetFont, WidgetWeight>, Typeface>(30)
    private val interBase: Typeface by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        resources.getFont(R.font.inter)
    }
    private val density get() = resources.displayMetrics.density

    fun toPx(dp: Int) = (dp * density).roundToInt()
    fun sizePx(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
    fun asDp(px: Float) = px / density

    fun content(text: String, style: TextStyle) = text.take(360).let { if (style.upper) it.uppercase(ru) else it }

    fun typeface(style: TextStyle): Typeface = synchronized(faces) {
        val key = style.font to style.weight
        faces.get(key) ?: Typeface.create(
            if (style.font == WidgetFont.INTER) interBase
            else Typeface.create(style.font.family, Typeface.NORMAL),
            style.weight.cssWeight, false
        ).also { faces.put(key, it) }
    }

    fun paint(style: TextStyle, sp: Float, clock: Boolean = false) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = sizePx(sp)
        typeface = typeface(style)
        if (clock) fontFeatureSettings = "tnum"
    }

    fun width(text: CharSequence, paint: TextPaint) = asDp(Layout.getDesiredWidth(text, paint))

    fun layout(
        value: CharSequence, paint: TextPaint, maxWidthDp: Int, lines: Int, ellipsize: Boolean,
        widthPx: Int? = null
    ): StaticLayout {
        val desired = ceil(Layout.getDesiredWidth(value, paint)).toInt()
        val width = widthPx?.coerceAtLeast(1)
            ?: desired.coerceIn(1, toPx(maxWidthDp).coerceAtLeast(1))
        val builder = StaticLayout.Builder.obtain(value, 0, value.length, paint, width)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setIncludePad(false)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setUseLineSpacingFromFallbacks(false)
            .setMaxLines(lines)
            .apply { if (ellipsize) setEllipsize(TextUtils.TruncateAt.END) }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            builder.setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE)
        } else {
            @Suppress("WrongConstant")
            builder.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
        }
        return builder.build()
    }
}

private val WidgetWeight.cssWeight get() = when (this) {
    WidgetWeight.LIGHT -> 300
    WidgetWeight.REGULAR -> 400
    WidgetWeight.MEDIUM -> 500
    WidgetWeight.SEMIBOLD -> 600
    WidgetWeight.BOLD -> 700
}

internal val TextStyle.faceLayout get() = when (font) {
    WidgetFont.INTER -> when (weight) {
        WidgetWeight.LIGHT -> R.layout.widget_face_inter_light
        WidgetWeight.REGULAR -> R.layout.widget_face_inter_regular
        WidgetWeight.MEDIUM -> R.layout.widget_face_inter_medium
        WidgetWeight.SEMIBOLD -> R.layout.widget_face_inter_semibold
        WidgetWeight.BOLD -> R.layout.widget_face_inter_bold
    }
    WidgetFont.SYSTEM, WidgetFont.SANS -> when (weight) {
        WidgetWeight.LIGHT -> R.layout.widget_face_sans_light
        WidgetWeight.REGULAR -> R.layout.widget_face_sans_regular
        WidgetWeight.MEDIUM -> R.layout.widget_face_sans_medium
        WidgetWeight.SEMIBOLD -> R.layout.widget_face_sans
        WidgetWeight.BOLD -> R.layout.widget_face_sans_bold
    }
    WidgetFont.CONDENSED -> when (weight) {
        WidgetWeight.LIGHT -> R.layout.widget_face_condensed_light
        WidgetWeight.REGULAR -> R.layout.widget_face_condensed_regular
        WidgetWeight.MEDIUM -> R.layout.widget_face_condensed_medium
        WidgetWeight.SEMIBOLD -> R.layout.widget_face_condensed
        WidgetWeight.BOLD -> R.layout.widget_face_condensed_bold
    }
    WidgetFont.MONO -> when (weight) {
        WidgetWeight.LIGHT -> R.layout.widget_face_mono_light
        WidgetWeight.REGULAR -> R.layout.widget_face_mono_regular
        WidgetWeight.MEDIUM -> R.layout.widget_face_mono_medium
        WidgetWeight.SEMIBOLD -> R.layout.widget_face_mono
        WidgetWeight.BOLD -> R.layout.widget_face_mono_bold
    }
    WidgetFont.SERIF -> when (weight) {
        WidgetWeight.LIGHT -> R.layout.widget_face_serif_light
        WidgetWeight.REGULAR -> R.layout.widget_face_serif_regular
        WidgetWeight.MEDIUM -> R.layout.widget_face_serif_medium
        WidgetWeight.SEMIBOLD -> R.layout.widget_face_serif
        WidgetWeight.BOLD -> R.layout.widget_face_serif_bold
    }
}
