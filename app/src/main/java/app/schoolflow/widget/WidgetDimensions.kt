package app.schoolflow.widget

import kotlin.math.roundToInt

internal enum class WidgetSizeClass { STRIP, COMPACT, PORTRAIT, PANEL, BOARD }

internal class WidgetDimensions(
    val width: Float,
    val height: Float,
    val fontScale: Float,
    private val style: WidgetStyle
) {
    private val readableHeight = height / fontScale.coerceAtLeast(.85f)
    val sizeClass = when {
        width >= 130 && height < 68 -> WidgetSizeClass.STRIP
        width >= 188 && readableHeight >= 152 -> WidgetSizeClass.BOARD
        width >= 164 && readableHeight >= 77 -> WidgetSizeClass.PANEL
        width >= 85 && readableHeight >= 141 -> WidgetSizeClass.PORTRAIT
        else -> WidgetSizeClass.COMPACT
    }

    val fit = when (sizeClass) {
        WidgetSizeClass.STRIP -> minOf(width / 197, readableHeight / 52).coerceIn(.63f, 1.20f)
        WidgetSizeClass.COMPACT -> minOf(width / 112, readableHeight / 98).coerceIn(.65f, 1.20f)
        WidgetSizeClass.PORTRAIT -> minOf(width / 98, readableHeight / 110).coerceIn(.86f, 1.53f)
        WidgetSizeClass.PANEL -> minOf(width / 179, readableHeight / 88).coerceIn(.91f, 1.37f)
        WidgetSizeClass.BOARD -> minOf(width / 160, readableHeight / 143).coerceIn(1.13f, 2.00f)
    }

    private val effectiveRadius = style.geometry.radius.toFloat()
        .coerceAtMost((minOf(width, height) - style.geometry.shadow.coerceAtMost((minOf(width, height) / 4f).toInt()) * 2f) / 2f)
        .coerceAtLeast(0f)

    private val cornerSafeX = when {
        effectiveRadius <= 0f -> 0
        sizeClass == WidgetSizeClass.STRIP -> (effectiveRadius * .56f).roundToInt()
        else -> (effectiveRadius * .35f).roundToInt()
    }
    private val cornerSafeY = when {
        effectiveRadius <= 0f -> 0
        sizeClass == WidgetSizeClass.STRIP -> (effectiveRadius * .14f).roundToInt().coerceAtMost(3)
        else -> (effectiveRadius * .27f).roundToInt()
    }

    private val rawPadX = (style.geometry.horizontal * fit * if (sizeClass == WidgetSizeClass.COMPACT) .78f else 1f).roundToInt()
    private val rawPadY = (style.geometry.vertical * fit).roundToInt().let {
        if (sizeClass == WidgetSizeClass.PANEL && style.geometry.vertical > 0) maxOf(it, 8) else it
    }

    val paddingX = maxOf(rawPadX, cornerSafeX).coerceIn(0, (width * .17f).toInt())
    val paddingY = maxOf(rawPadY, cornerSafeY).coerceIn(0, (height * .15f).toInt())
    val gap = (style.geometry.gap * fit).roundToInt().coerceAtMost(14)
    val gutter = (8f * fit).roundToInt()
    val contentWidth = (width - 2 * paddingX).roundToInt().coerceAtLeast(18)
    val contentHeight = (height - 2 * paddingY).coerceAtLeast(18f)
    val textCap = minOf(if (width < 75 || height < 46) 14f else 39f, maxOf(14f, 23 * fit), contentHeight / 1.35f)

    fun textSize(role: WidgetText): Float =
        style.text(role).size * (style.scale / 100f) * if (style.adaptation.text) fit else 1f

    fun iconSize(roleSp: Float, small: Boolean, tiny: Boolean): Int {
        val adaptive = if (style.adaptation.text) fit.coerceIn(.78f, 1.48f) else 1f
        val target = (style.icon.size * (style.scale / 100f) * adaptive).roundToInt()
        val capRatio = if (small || tiny) .34f else .42f
        val roleCap = (roleSp * fontScale * 1.50f).roundToInt().coerceAtLeast(if (tiny) 8 else 12)
        return minOf(target, (contentHeight * capRatio).roundToInt(), roleCap)
            .coerceIn(if (tiny) 8 else 10, 48)
    }

    fun agendaIconSize(rowSp: Float, compact: Boolean): Int {
        val standard = (rowSp * fontScale * 1.12f).roundToInt().coerceIn(14, if (compact) 14 else 17)
        return (standard * style.icon.size / WidgetIcon().size.toFloat()).roundToInt()
            .coerceIn(10, if (compact) 18 else 22)
    }

    fun meterHeight(base: Int, mode: ProgressMode): Int {
        val scale = if (style.adaptation.progress) when (sizeClass) {
            WidgetSizeClass.STRIP -> fit.coerceIn(.50f, .72f)
            WidgetSizeClass.COMPACT -> fit.coerceIn(.65f, 1.05f)
            WidgetSizeClass.PORTRAIT, WidgetSizeClass.PANEL -> fit.coerceIn(.88f, 1.25f)
            WidgetSizeClass.BOARD -> (fit * .95f).coerceIn(1.15f, 1.55f)
        } else 1f
        val thickness = when (mode) {
            ProgressMode.LINE -> maxOf(2f, base * .45f)
            ProgressMode.THICK -> base + 3f
            else -> base.toFloat()
        }
        return (thickness * scale).roundToInt().coerceIn(1, (contentHeight * .17f).toInt().coerceIn(2, 24))
    }

    fun meterDetail(base: Int): Float = base * if (style.adaptation.progress) fit else 1f
}
