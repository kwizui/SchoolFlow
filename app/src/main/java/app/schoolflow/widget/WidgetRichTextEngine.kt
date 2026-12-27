package app.schoolflow.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.util.DisplayMetrics
import androidx.core.content.res.ResourcesCompat
import app.schoolflow.R
import app.schoolflow.SchoolCopy
import app.schoolflow.domain.Phase
import app.schoolflow.domain.RoomFormat
import app.schoolflow.domain.average
import app.schoolflow.domain.minuteText
import app.schoolflow.domain.secondsLeft
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Resolves all 10 School Flow 1.8.3 dynamic widget variables and renders rich multi-fragment
 * typography (per-word font, size, weight, italic, color, opacity, letter-spacing, line-height,
 * alignment, text case, padding) identically for both in-app live preview and desktop App Widgets.
 */
internal object WidgetVariableResolver {
    private val variableToken = Regex("""\{([a-z_]+)\}""")

    fun buildValues(snapshot: WidgetSnapshot): Map<String, String> {
        val data = snapshot.data
        val state = snapshot.day
        val now = state.now
        val locale = SchoolCopy.locale
        val focus = if (state.phase == Phase.LESSON) state.current else state.next
        val currentName = state.current?.lesson?.subjectId?.let(data::subject)?.name.orEmpty()
        val nextName = state.next?.lesson?.subjectId?.let(data::subject)?.name.orEmpty()
        val room = RoomFormat.formatRoomCompact(focus?.lesson?.room)
        val leftSec = secondsLeft(now, state.countdownEnd)
        val remainingMinutes = ((leftSec + 59L) / 60L).coerceAtLeast(0L)
        val remainingText = if (leftSec > 0L) "$remainingMinutes мин" else "0 мин"
        val startStr = focus?.let { minuteText(it.start) }.orEmpty()
        val endStr = focus?.let { minuteText(it.end) }.orEmpty()
        val dateStr = now.toLocalDate().format(DateTimeFormatter.ofPattern("d MMMM", locale))
        val weekdayStr = now.toLocalDate()
            .format(DateTimeFormatter.ofPattern("EEEE", locale))
            .replaceFirstChar { it.titlecase(locale) }
        val avgVal = data.average(data.grades)
        val avgStr = avgVal?.let { String.format(locale, "%.${data.config.decimals}f", it) } ?: "—"

        return mapOf(
            "current_lesson" to currentName.ifBlank { nextName.ifBlank { "Нет урока" } },
            "next_lesson" to nextName.ifBlank { "Нет урока" },
            "room" to room,
            "remaining_time" to remainingText,
            "remaining_minutes" to remainingMinutes.toString(),
            "remaining_seconds" to leftSec.toString(),
            "start_time" to startStr,
            "end_time" to endStr,
            "date" to dateStr,
            "weekday" to weekdayStr,
            "remaining_lessons" to state.remainingLessons.toString(),
            "average_grade" to avgStr,
            "subject" to (focus?.lesson?.subjectId?.let(data::subject)?.name ?: currentName)
        )
    }

    fun resolve(template: String, snapshot: WidgetSnapshot): String {
        if (!template.contains('{')) return template
        val values = buildValues(snapshot)
        return variableToken.replace(template) { match ->
            values[match.groupValues[1]] ?: match.value
        }
    }

    fun resolve(template: String, values: Map<String, String>): String {
        if (!template.contains('{')) return template
        return variableToken.replace(template) { match ->
            values[match.groupValues[1]] ?: match.value
        }
    }

    fun applyCase(text: String, textCase: WidgetTextCase, upperFallback: Boolean = false): String {
        val effective = if (textCase != WidgetTextCase.NORMAL) textCase else if (upperFallback) WidgetTextCase.UPPER else WidgetTextCase.NORMAL
        val locale: Locale = SchoolCopy.locale
        return when (effective) {
            WidgetTextCase.NORMAL -> text
            WidgetTextCase.UPPER -> text.uppercase(locale)
            WidgetTextCase.LOWER -> text.lowercase(locale)
            WidgetTextCase.CAPITALIZE -> text.split(" ").joinToString(" ") { word ->
                word.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(locale) else ch.toString() }
            }
        }
    }
}

private class CustomFragmentStyleSpan(
    private val customTypeface: Typeface,
    private val letterSpacingEm: Float
) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) {
        apply(tp)
    }

    override fun updateMeasureState(tp: TextPaint) {
        apply(tp)
    }

    private fun apply(tp: TextPaint) {
        tp.typeface = customTypeface
        if (letterSpacingEm != 0f) {
            tp.letterSpacing = letterSpacingEm
        }
    }
}

internal object WidgetRichTextRenderer {
    fun requiresRichCanvas(style: TextStyle, fragments: List<WidgetStyledFragment>? = null): Boolean {
        if (!fragments.isNullOrEmpty()) return true
        return style.italic ||
            style.letterSpacing != 0 ||
            style.lineHeightPct != 100 ||
            style.paddingTop > 0 ||
            style.paddingBottom > 0 ||
            style.paddingHorizontal > 0 ||
            style.customFontOverride ||
            style.textCase in setOf(WidgetTextCase.LOWER, WidgetTextCase.CAPITALIZE)
    }

    fun resolveTypeface(context: Context, font: WidgetFont, weight: WidgetWeight, italic: Boolean): Typeface {
        val base = when (font) {
            WidgetFont.INTER -> runCatching { ResourcesCompat.getFont(context, R.font.inter) }.getOrNull() ?: Typeface.SANS_SERIF
            WidgetFont.MONO -> Typeface.MONOSPACE
            WidgetFont.SERIF -> Typeface.SERIF
            WidgetFont.CONDENSED -> Typeface.create("sans-serif-condensed", Typeface.NORMAL)
            WidgetFont.SANS, WidgetFont.SYSTEM -> Typeface.SANS_SERIF
        }
        val weightNum = when (weight) {
            WidgetWeight.LIGHT -> 300
            WidgetWeight.REGULAR -> 400
            WidgetWeight.MEDIUM -> 500
            WidgetWeight.SEMIBOLD -> 600
            WidgetWeight.BOLD -> 700
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(base, weightNum, italic)
        } else {
            val styleBits = when {
                weightNum >= 600 && italic -> Typeface.BOLD_ITALIC
                weightNum >= 600 -> Typeface.BOLD
                italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            Typeface.create(base, styleBits)
        }
    }

    fun applyAlpha(argb: Int, opacityPercent: Int, overallOpacityPercent: Int = 100): Int {
        val combined = (Color.alpha(argb) * (opacityPercent.coerceIn(0, 100) / 100f) *
            (overallOpacityPercent.coerceIn(0, 100) / 100f)).roundToInt().coerceIn(0, 255)
        return Color.argb(combined, Color.red(argb), Color.green(argb), Color.blue(argb))
    }

    /**
     * Renders rich single- or multi-fragment text into a crisp ARGB_8888 bitmap with automatic
     * shrink-to-fit protection so large user fonts never clip or vanish inside small widgets.
     */
    fun renderRichBitmap(
        context: Context,
        fragments: List<WidgetStyledFragment>,
        baseStyle: TextStyle,
        baseColor: Int,
        overallOpacity: Int,
        maxWidthDp: Int,
        maxHeightDp: Int,
        maxLines: Int,
        density: Float,
        fontScale: Float,
        allowShrink: Boolean = true
    ): Bitmap? {
        if (fragments.isEmpty() || maxWidthDp <= 4 || maxHeightDp <= 4) return null
        val renderDensity = density.coerceIn(1.5f, 3.5f)
        val padH = baseStyle.paddingHorizontal.coerceIn(0, 16)
        val padTop = baseStyle.paddingTop.coerceIn(0, 16)
        val padBottom = baseStyle.paddingBottom.coerceIn(0, 16)
        val innerWidthPx = ((maxWidthDp - padH * 2).coerceAtLeast(12) * renderDensity).roundToInt()
        val maxHeightPx = ((maxHeightDp - padTop - padBottom).coerceAtLeast(10) * renderDensity).roundToInt()

        fun buildLayout(scaleFactor: Float): StaticLayout {
            val builder = SpannableStringBuilder()
            val baseSp = (baseStyle.size * scaleFactor).coerceAtLeast(8f)
            val basePaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                textSize = baseSp * fontScale * renderDensity
                color = applyAlpha(baseStyle.color ?: baseColor, baseStyle.opacity, overallOpacity)
                typeface = resolveTypeface(context, baseStyle.font, baseStyle.weight, baseStyle.italic)
                letterSpacing = baseStyle.letterSpacing / 100f
            }
            fragments.forEach { frag ->
                val transformed = WidgetVariableResolver.applyCase(
                    frag.text,
                    if (frag.textCase != WidgetTextCase.NORMAL) frag.textCase else baseStyle.effectiveCase,
                    upperFallback = baseStyle.upper
                )
                if (transformed.isEmpty()) return@forEach
                val start = builder.length
                builder.append(transformed)
                val end = builder.length
                val fSp = ((frag.sizeSp ?: baseStyle.size) * scaleFactor).coerceAtLeast(8f)
                val fFont = frag.font ?: baseStyle.font
                val fWeight = frag.weight ?: baseStyle.weight
                val fItalic = frag.italic || baseStyle.italic
                val fColor = applyAlpha(frag.color ?: baseStyle.color ?: baseColor, (frag.opacity * baseStyle.opacity) / 100, overallOpacity)
                val fLs = (if (frag.letterSpacing != 0) frag.letterSpacing else baseStyle.letterSpacing) / 100f
                val tf = resolveTypeface(context, fFont, fWeight, fItalic)
                builder.setSpan(AbsoluteSizeSpan((fSp * fontScale * renderDensity).roundToInt(), false), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(ForegroundColorSpan(fColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(CustomFragmentStyleSpan(tf, fLs), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val align = when (baseStyle.align) {
                WidgetAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
                WidgetAlign.END -> Layout.Alignment.ALIGN_OPPOSITE
                WidgetAlign.START -> Layout.Alignment.ALIGN_NORMAL
            }
            val lineMult = (baseStyle.lineHeightPct.coerceIn(80, 180) / 100f)
            return StaticLayout.Builder.obtain(builder, 0, builder.length, basePaint, innerWidthPx)
                .setAlignment(align)
                .setLineSpacing(0f, lineMult)
                .setIncludePad(false)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setMaxLines(maxLines.coerceIn(1, 6))
                .build()
        }

        // Auto-shrink smoothly when user increases font size so important text never clips/vanishes
        var scale = 1f
        var layout = buildLayout(scale)
        if (allowShrink) {
            while (scale > 0.56f && (layout.height > maxHeightPx || isEllipsized(layout))) {
                scale -= 0.08f
                layout = buildLayout(scale)
            }
        }
        if (layout.text.isEmpty()) return null

        val padHPx = (padH * renderDensity).roundToInt()
        val padTopPx = (padTop * renderDensity).roundToInt()
        val padBottomPx = (padBottom * renderDensity).roundToInt()
        val bmpW = (innerWidthPx + padHPx * 2).coerceIn(2, 1024)
        val bmpH = (ceil(layout.height.toDouble()).toInt() + padTopPx + padBottomPx + 4).coerceIn(2, 512)
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        bmp.density = (DisplayMetrics.DENSITY_DEFAULT * renderDensity).roundToInt()
        val canvas = Canvas(bmp)
        canvas.save()
        canvas.translate(padHPx.toFloat(), padTopPx + 1f)
        layout.draw(canvas)
        canvas.restore()
        return bmp
    }

    private fun isEllipsized(layout: StaticLayout): Boolean {
        for (i in 0 until layout.lineCount) {
            if (layout.getEllipsisCount(i) > 0) return true
        }
        return false
    }
}
