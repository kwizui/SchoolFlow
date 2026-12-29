package app.schoolflow.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.painterResource

enum class Glyph {
    HOME, CALENDAR, GRADES, TASKS, SCHOOL, SETTINGS, PLUS, BACK, NEXT, UP, DOWN, CLOCK, PIN, BOOK,
    TROPHY, CUTLERY, NOTEBOOK,
    DRAG, CHECK, EDIT, TRASH, SEARCH, COPY, CLOSE, CHART,
    WIDGETS, BELL, PALETTE, TIMER, BREAK_TIMER,
    MATH, LANGUAGE, ATOM, FLASK, LEAF, GLOBE, CODE, SPORT, MUSIC, ART, TOOLS, SHIELD,
    SPARKLE, CAMERA, IMAGE, ARCHIVE, SEND, STOP, REFRESH, DOWNLOAD, PAUSE, CPU, KEY, USER, FILTER, SORT, LOCK, HAPTICS,
    USER_PLUS, MIC, VOLUME, HEADPHONES, PLAY, REPLY, CHECK_DOUBLE, MUTE, FLAG, ATTACH, PRIVACY, MORE_VERT, EMOJI,
    BRAND_CLAUDE, BRAND_OPENAI, BRAND_DEEPSEEK, BRAND_GEMINI, BRAND_AUTO
}

private val PAPERCLIP_PATH: Path by lazy(LazyThreadSafetyMode.NONE) {
    PathParser().parsePathString("M16.5,6v11.5c0,2.21 -1.79,4 -4,4s-4,-1.79 -4,-4V5c0,-1.38 1.12,-2.5 2.5,-2.5s2.5,1.12 2.5,2.5v10.5c0,0.55 -0.45,1 -1,1s-1,-0.45 -1,-1V6H10v9.5c0,1.38 1.12,2.5 2.5,2.5s2.5,-1.12 2.5,-2.5V5c0,-2.21 -1.79,-4 -4,-4S7,2.79 7,5v12.5c0,3.04 2.46,5.5 5.5,5.5s5.5,-2.46 5.5,-5.5V6h-1.5z").toPath()
}

@Composable
fun FlowIcon(glyph: Glyph, tint: Color = LocalFlow.current.text, modifier: Modifier = Modifier) {
    // Delegate brand icons & canonical subject icons to AppIconRegistry vector drawables (single source of truth).
    AppIconRegistry.drawableForGlyph(glyph)?.let { drawableRes ->
        Icon(
            painter = painterResource(drawableRes),
            contentDescription = null,
            tint = tint,
            modifier = modifier.size(FlowSpace.icon)
        )
        return
    }
    Canvas(modifier.size(FlowSpace.icon)) {
        val sx = size.width / 24f
        val sy = size.height / 24f
        val stroke = Stroke(width = sx * AppIconRegistry.UNIFIED_STROKE_WIDTH_DP, cap = StrokeCap.Round, join = StrokeJoin.Round)

        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(tint, Offset(x1 * sx, y1 * sy), Offset(x2 * sx, y2 * sy), strokeWidth = stroke.width, cap = StrokeCap.Round)
        }
        fun lines(vararg points: Pair<Float, Float>) = vectorF(tint, stroke, points)
        fun circle(x: Float, y: Float, radius: Float) = drawCircle(
            tint,
            radius = radius * sx,
            center = Offset(x * sx, y * sy),
            style = stroke
        )
        fun dot(x: Float, y: Float, radius: Float) = drawCircle(
            tint,
            radius = radius * sx,
            center = Offset(x * sx, y * sy)
        )
        fun roundRect(x: Float, y: Float, w: Float, h: Float, r: Float) = drawRoundRect(
            color = tint,
            topLeft = Offset(x * sx, y * sy),
            size = Size(w * sx, h * sy),
            cornerRadius = CornerRadius(r * sx, r * sy),
            style = stroke
        )

        when (glyph) {
            Glyph.HOME -> {
                lines(3.8f to 10.6f, 12f to 3.8f, 20.2f to 10.6f)
                lines(5.8f to 9.2f, 5.8f to 19.6f, 18.2f to 19.6f, 18.2f to 9.2f)
                lines(9.8f to 19.6f, 9.8f to 14.4f, 14.2f to 14.4f, 14.2f to 19.6f)
            }
            Glyph.CALENDAR -> {
                roundRect(4f, 5.4f, 16f, 14.8f, 2.4f)
                line(4f, 10.2f, 20f, 10.2f)
                line(8.2f, 3.6f, 8.2f, 6.8f)
                line(15.8f, 3.6f, 15.8f, 6.8f)
                line(8f, 13.8f, 11.4f, 13.8f)
                line(8f, 16.8f, 14.8f, 16.8f)
            }
            Glyph.GRADES, Glyph.CHART -> {
                line(4.2f, 19.6f, 19.8f, 19.6f)
                line(7.2f, 16.4f, 7.2f, 12.2f)
                line(12f, 16.4f, 12f, 7.2f)
                line(16.8f, 16.4f, 16.8f, 10.0f)
                lines(4.2f to 4.4f, 4.2f to 19.6f)
            }
            Glyph.TASKS -> {
                roundRect(5f, 4.8f, 14f, 15.6f, 2.2f)
                roundRect(8.8f, 3.4f, 6.4f, 2.8f, 1.2f)
                lines(8.6f to 12.6f, 11.0f to 15.0f, 15.6f to 10.4f)
            }
            Glyph.SCHOOL -> {
                // Outlined school building: pitched central roof, side wings, doorway & clock dot.
                lines(3.6f to 10.8f, 12f to 4.6f, 20.4f to 10.8f)
                lines(5.2f to 9.8f, 5.2f to 19.6f, 18.8f to 19.6f, 18.8f to 9.8f)
                lines(9.8f to 19.6f, 9.8f to 14.6f, 14.2f to 14.6f, 14.2f to 19.6f)
                line(3.4f, 19.6f, 20.6f, 19.6f)
                circle(12f, 10.4f, 1.5f)
            }
            Glyph.TROPHY -> {
                // Outlined trophy cup with side handles, stem and flat base.
                val cup = Path().apply {
                    moveTo(7.4f * sx, 4.6f * sy)
                    lineTo(16.6f * sx, 4.6f * sy)
                    lineTo(16.2f * sx, 10.4f * sy)
                    cubicTo(16.0f * sx, 13.0f * sy, 14.2f * sx, 14.6f * sy, 12f * sx, 14.6f * sy)
                    cubicTo(9.8f * sx, 14.6f * sy, 8.0f * sx, 13.0f * sy, 7.8f * sx, 10.4f * sy)
                    close()
                }
                drawPath(cup, tint, style = stroke)
                val leftHandle = Path().apply {
                    moveTo(7.4f * sx, 6.2f * sy)
                    lineTo(5.2f * sx, 6.2f * sy)
                    cubicTo(4.2f * sx, 6.2f * sy, 4.2f * sx, 10.2f * sy, 7.8f * sx, 10.4f * sy)
                }
                val rightHandle = Path().apply {
                    moveTo(16.6f * sx, 6.2f * sy)
                    lineTo(18.8f * sx, 6.2f * sy)
                    cubicTo(19.8f * sx, 6.2f * sy, 19.8f * sx, 10.2f * sy, 16.2f * sx, 10.4f * sy)
                }
                drawPath(leftHandle, tint, style = stroke)
                drawPath(rightHandle, tint, style = stroke)
                line(12f, 14.6f, 12f, 18.8f)
                line(8.2f, 18.8f, 15.8f, 18.8f)
            }
            Glyph.CUTLERY -> {
                // Outlined fork (left) and knife (right).
                line(7.4f, 4.4f, 7.4f, 9.2f)
                line(5.2f, 4.4f, 5.2f, 8.6f)
                line(9.6f, 4.4f, 9.6f, 8.6f)
                val tines = Path().apply {
                    moveTo(5.2f * sx, 8.6f * sy)
                    cubicTo(5.2f * sx, 11.0f * sy, 9.6f * sx, 11.0f * sy, 9.6f * sx, 8.6f * sy)
                }
                drawPath(tines, tint, style = stroke)
                line(7.4f, 10.6f, 7.4f, 19.6f)
                val blade = Path().apply {
                    moveTo(16.6f * sx, 19.6f * sy)
                    lineTo(16.6f * sx, 4.4f * sy)
                    cubicTo(19.0f * sx, 5.2f * sy, 19.4f * sx, 9.4f * sy, 18.2f * sx, 12.6f * sy)
                    lineTo(16.6f * sx, 12.6f * sy)
                }
                drawPath(blade, tint, style = stroke)
            }
            Glyph.NOTEBOOK -> {
                // Outlined spiral/electronic notebook.
                roundRect(5.6f, 4.2f, 13.8f, 15.6f, 2.0f)
                line(9.4f, 4.2f, 9.4f, 19.8f)
                line(4.2f, 8.0f, 7.0f, 8.0f)
                line(4.2f, 12.0f, 7.0f, 12.0f)
                line(4.2f, 16.0f, 7.0f, 16.0f)
                line(12.2f, 9.2f, 16.6f, 9.2f)
                line(12.2f, 12.6f, 16.6f, 12.6f)
            }
            Glyph.SETTINGS -> {
                line(6.2f, 4f, 6.2f, 8f); line(6.2f, 12.2f, 6.2f, 20f); circle(6.2f, 10.1f, 2.0f)
                line(12f, 4f, 12f, 12.8f); line(12f, 17f, 12f, 20f); circle(12f, 14.9f, 2.0f)
                line(17.8f, 4f, 17.8f, 6.4f); line(17.8f, 10.6f, 17.8f, 20f); circle(17.8f, 8.5f, 2.0f)
            }
            Glyph.WIDGETS -> {
                roundRect(4f, 4f, 6.8f, 6.8f, 1.8f)
                roundRect(13.2f, 4f, 6.8f, 6.8f, 1.8f)
                roundRect(4f, 13.2f, 6.8f, 6.8f, 1.8f)
                roundRect(13.2f, 13.2f, 6.8f, 6.8f, 1.8f)
            }
            Glyph.BELL -> {
                val bell = Path().apply {
                    moveTo(6.2f * sx, 15.8f * sy)
                    lineTo(6.2f * sx, 10.4f * sy)
                    cubicTo(6.2f * sx, 6.8f * sy, 8.8f * sx, 4.4f * sy, 12f * sx, 4.4f * sy)
                    cubicTo(15.2f * sx, 4.4f * sy, 17.8f * sx, 6.8f * sy, 17.8f * sx, 10.4f * sy)
                    lineTo(17.8f * sx, 15.8f * sy)
                    lineTo(19.6f * sx, 17.4f * sy)
                    lineTo(4.4f * sx, 17.4f * sy)
                    close()
                }
                drawPath(bell, tint, style = stroke)
                val clapper = Path().apply {
                    moveTo(10.0f * sx, 19.4f * sy)
                    cubicTo(10.6f * sx, 20.6f * sy, 13.4f * sx, 20.6f * sy, 14.0f * sx, 19.4f * sy)
                }
                drawPath(clapper, tint, style = stroke)
            }
            Glyph.PALETTE -> {
                val pal = Path().apply {
                    moveTo(12f * sx, 4.2f * sy)
                    cubicTo(7.4f * sx, 4.2f * sy, 4.0f * sx, 7.6f * sy, 4.0f * sx, 12.0f * sy)
                    cubicTo(4.0f * sx, 16.4f * sy, 7.6f * sx, 19.8f * sy, 12.0f * sx, 19.8f * sy)
                    cubicTo(13.4f * sx, 19.8f * sy, 14.2f * sx, 18.8f * sy, 14.2f * sx, 17.6f * sy)
                    cubicTo(14.2f * sx, 16.5f * sy, 13.8f * sx, 15.8f * sy, 14.6f * sx, 15.2f * sy)
                    cubicTo(15.3f * sx, 14.7f * sy, 16.3f * sx, 15.0f * sy, 17.3f * sx, 15.0f * sy)
                    cubicTo(18.8f * sx, 15.0f * sy, 19.9f * sx, 13.8f * sy, 19.9f * sx, 12.2f * sy)
                    cubicTo(19.9f * sx, 7.6f * sy, 16.4f * sx, 4.2f * sy, 12f * sx, 4.2f * sy)
                    close()
                }
                drawPath(pal, tint, style = stroke)
                dot(8.5f, 10.2f, 1.0f)
                dot(12.0f, 7.8f, 1.0f)
                dot(15.4f, 9.8f, 1.0f)
            }
            Glyph.TIMER -> {
                line(9.4f, 3.6f, 14.6f, 3.6f)
                line(12f, 3.6f, 12f, 5.8f)
                circle(12f, 13.0f, 7.1f)
                line(12f, 13.0f, 12f, 9.2f)
                line(12f, 13.0f, 14.8f, 14.6f)
                line(17.2f, 7.4f, 18.6f, 6.0f)
            }
            Glyph.BREAK_TIMER -> {
                line(9.4f, 3.6f, 14.6f, 3.6f)
                line(12f, 3.6f, 12f, 5.8f)
                circle(12f, 13.0f, 7.1f)
                line(10.0f, 10.4f, 10.0f, 15.6f)
                line(14.0f, 10.4f, 14.0f, 15.6f)
            }
            Glyph.PLUS -> { line(5.2f, 12f, 18.8f, 12f); line(12f, 5.2f, 12f, 18.8f) }
            Glyph.BACK -> lines(14.8f to 5.4f, 8.2f to 12f, 14.8f to 18.6f)
            Glyph.NEXT -> lines(9.2f to 5.4f, 15.8f to 12f, 9.2f to 18.6f)
            Glyph.UP -> lines(5.4f to 14.8f, 12f to 8.2f, 18.6f to 14.8f)
            Glyph.DOWN -> lines(5.4f to 9.2f, 12f to 15.8f, 18.6f to 9.2f)
            Glyph.CLOCK -> {
                circle(12f, 12f, 8.0f)
                lines(12f to 7.4f, 12f to 12f, 15.4f to 14.0f)
            }
            Glyph.PIN -> {
                val pin = Path().apply {
                    moveTo(12f * sx, 20.2f * sy)
                    cubicTo(12f * sx, 20.2f * sy, 18.2f * sx, 14.8f * sy, 18.2f * sx, 10.2f * sy)
                    cubicTo(18.2f * sx, 6.7f * sy, 15.4f * sx, 4.0f * sy, 12f * sx, 4.0f * sy)
                    cubicTo(8.6f * sx, 4.0f * sy, 5.8f * sx, 6.7f * sy, 5.8f * sx, 10.2f * sy)
                    cubicTo(5.8f * sx, 14.8f * sy, 12f * sx, 20.2f * sy, 12f * sx, 20.2f * sy)
                    close()
                }
                drawPath(pin, tint, style = stroke)
                circle(12f, 10.2f, 2.2f)
            }
            Glyph.BOOK -> {
                val book = Path().apply {
                    moveTo(12f * sx, 7.2f * sy)
                    cubicTo(10f * sx, 5.5f * sy, 7f * sx, 5.0f * sy, 4f * sx, 5.5f * sy)
                    lineTo(4f * sx, 17.5f * sy)
                    cubicTo(7f * sx, 17.0f * sy, 10f * sx, 17.5f * sy, 12f * sx, 19.0f * sy)
                    cubicTo(14f * sx, 17.5f * sy, 17f * sx, 17.0f * sy, 20f * sx, 17.5f * sy)
                    lineTo(20f * sx, 5.5f * sy)
                    cubicTo(17f * sx, 5.0f * sy, 14f * sx, 5.5f * sy, 12f * sx, 7.2f * sy)
                    close()
                }
                drawPath(book, tint, style = stroke)
                line(12f, 7.2f, 12f, 19.0f)
            }
            Glyph.DRAG -> {
                line(5.8f, 8.2f, 18.2f, 8.2f)
                line(5.8f, 12f, 18.2f, 12f)
                line(5.8f, 15.8f, 18.2f, 15.8f)
            }
            Glyph.CHECK -> lines(5.0f to 12.4f, 9.8f to 17.2f, 19.0f to 7.2f)
            Glyph.EDIT -> {
                lines(4.4f to 19.6f, 5.4f to 15.2f, 15.8f to 4.8f, 19.2f to 8.2f, 8.8f to 18.6f, 4.4f to 19.6f)
                line(13.6f, 7.0f, 17.0f, 10.4f)
            }
            Glyph.TRASH -> {
                line(4.5f, 6.4f, 19.5f, 6.4f)
                lines(9.2f to 6.4f, 9.2f to 4.2f, 14.8f to 4.2f, 14.8f to 6.4f)
                lines(6.4f to 6.4f, 7.4f to 19.6f, 16.6f to 19.6f, 17.6f to 6.4f)
                line(10.2f, 10.2f, 10.2f, 16.2f)
                line(13.8f, 10.2f, 13.8f, 16.2f)
            }
            Glyph.SEARCH -> {
                circle(10.5f, 10.5f, 5.8f)
                line(14.8f, 14.8f, 19.6f, 19.6f)
            }
            Glyph.COPY -> {
                roundRect(8.4f, 8.4f, 11.4f, 11.4f, 2.0f)
                lines(15.6f to 5.4f, 15.6f to 4.4f, 6.2f to 4.4f, 4.4f to 6.2f, 4.4f to 15.6f, 5.4f to 15.6f)
            }
            Glyph.CLOSE -> { line(6.2f, 6.2f, 17.8f, 17.8f); line(17.8f, 6.2f, 6.2f, 17.8f) }
            Glyph.SPARKLE -> {
                val star = Path().apply {
                    moveTo(12f * sx, 3.6f * sy)
                    quadraticTo(12.6f * sx, 11.4f * sy, 20.4f * sx, 12f * sy)
                    quadraticTo(12.6f * sx, 12.6f * sy, 12f * sx, 20.4f * sy)
                    quadraticTo(11.4f * sx, 12.6f * sy, 3.6f * sx, 12f * sy)
                    quadraticTo(11.4f * sx, 11.4f * sy, 12f * sx, 3.6f * sy)
                    close()
                }
                drawPath(star, tint, style = stroke)
            }
            Glyph.CAMERA -> {
                roundRect(3.6f, 7.6f, 16.8f, 11.4f, 2.2f)
                lines(8.2f to 7.6f, 9.6f to 5.2f, 14.4f to 5.2f, 15.8f to 7.6f)
                circle(12f, 13.3f, 3.0f)
            }
            Glyph.IMAGE -> {
                roundRect(4f, 4.8f, 16f, 14.4f, 2.2f)
                circle(9.0f, 9.6f, 1.4f)
                lines(5.0f to 17.0f, 10.2f to 12.0f, 14.0f to 15.6f, 16.8f to 13.0f, 19.6f to 16.2f)
            }
            Glyph.ARCHIVE -> {
                roundRect(3.6f, 4.8f, 16.8f, 4.0f, 1.2f)
                lines(5.2f to 8.8f, 5.2f to 19.0f, 18.8f to 19.0f, 18.8f to 8.8f)
                line(9.4f, 13.0f, 14.6f, 13.0f)
            }
            Glyph.SEND -> {
                lines(3.8f to 11.6f, 19.8f to 4.4f, 14.8f to 19.8f, 11.2f to 12.8f, 3.8f to 11.6f)
                line(11.2f, 12.8f, 19.8f, 4.4f)
            }
            Glyph.STOP -> roundRect(6.2f, 6.2f, 11.6f, 11.6f, 2.2f)
            Glyph.REFRESH -> {
                lines(18.8f to 8.2f, 18.8f to 4.4f, 15.0f to 4.4f)
                val arc = Path().apply {
                    moveTo(18.6f * sx, 8.2f * sy)
                    cubicTo(16.8f * sx, 4.6f * sy, 11.8f * sx, 3.6f * sy, 8.2f * sx, 5.8f * sy)
                    cubicTo(4.6f * sx, 8.0f * sy, 3.8f * sx, 12.8f * sy, 6.2f * sx, 16.4f * sy)
                    cubicTo(8.6f * sx, 19.8f * sy, 14.0f * sx, 20.4f * sy, 17.6f * sx, 17.4f * sy)
                }
                drawPath(arc, tint, style = stroke)
            }
            Glyph.DOWNLOAD -> {
                line(12f, 4.4f, 12f, 14.8f)
                lines(8.2f to 11.2f, 12f to 14.8f, 15.8f to 11.2f)
                line(4.8f, 19.0f, 19.2f, 19.0f)
            }
            Glyph.PAUSE -> { line(8.4f, 5.4f, 8.4f, 18.6f); line(15.6f, 5.4f, 15.6f, 18.6f) }
            Glyph.CPU -> {
                roundRect(7.2f, 7.2f, 9.6f, 9.6f, 1.8f)
                line(10f, 4.2f, 10f, 7.2f); line(14f, 4.2f, 14f, 7.2f)
                line(10f, 16.8f, 10f, 19.8f); line(14f, 16.8f, 14f, 19.8f)
                line(4.2f, 10f, 7.2f, 10f); line(4.2f, 14f, 7.2f, 14f)
                line(16.8f, 10f, 19.8f, 10f); line(16.8f, 14f, 19.8f, 14f)
            }
            Glyph.KEY -> {
                circle(8.2f, 12f, 3.8f)
                line(12.0f, 12f, 20.2f, 12f)
                line(16.8f, 12f, 16.8f, 15.6f)
                line(19.6f, 12f, 19.6f, 14.8f)
            }
            Glyph.USER -> {
                circle(12f, 8.2f, 3.4f)
                val shoulders = Path().apply {
                    moveTo(5.2f * sx, 19.6f * sy)
                    cubicTo(5.6f * sx, 15.8f * sy, 8.2f * sx, 14.4f * sy, 12f * sx, 14.4f * sy)
                    cubicTo(15.8f * sx, 14.4f * sy, 18.4f * sx, 15.8f * sy, 18.8f * sx, 19.6f * sy)
                }
                drawPath(shoulders, tint, style = stroke)
            }
            Glyph.FILTER -> lines(4.4f to 5.8f, 19.6f to 5.8f, 13.8f to 12.6f, 13.8f to 18.8f, 10.2f to 17.0f, 10.2f to 12.6f, 4.4f to 5.8f)
            Glyph.SORT -> {
                line(4.2f, 7.2f, 15.2f, 7.2f)
                line(4.2f, 12.0f, 12.6f, 12.0f)
                line(4.2f, 16.8f, 9.8f, 16.8f)
                line(17.8f, 8.2f, 17.8f, 17.8f)
                lines(15.0f to 15.0f, 17.8f to 17.8f, 20.6f to 15.0f)
            }
            Glyph.LOCK -> {
                roundRect(5.8f, 10.8f, 12.4f, 8.8f, 2.2f)
                val shackle = Path().apply {
                    moveTo(8.4f * sx, 10.8f * sy)
                    lineTo(8.4f * sx, 8.0f * sy)
                    cubicTo(8.4f * sx, 5.6f * sy, 10.0f * sx, 4.4f * sy, 12f * sx, 4.4f * sy)
                    cubicTo(14.0f * sx, 4.4f * sy, 15.6f * sx, 5.6f * sy, 15.6f * sx, 8.0f * sy)
                    lineTo(15.6f * sx, 10.8f * sy)
                }
                drawPath(shackle, tint, style = stroke)
                dot(12f, 15.2f, 1.25f)
            }
            Glyph.HAPTICS -> {
                roundRect(8.2f, 4.8f, 7.6f, 14.4f, 2.0f)
                line(5.2f, 8.2f, 5.2f, 15.8f)
                line(18.8f, 8.2f, 18.8f, 15.8f)
                line(2.6f, 10.2f, 2.6f, 13.8f)
                line(21.4f, 10.2f, 21.4f, 13.8f)
            }
            Glyph.USER_PLUS -> {
                circle(9.4f, 8.2f, 3.2f)
                val sh = Path().apply {
                    moveTo(3.6f * sx, 19.4f * sy)
                    cubicTo(4.0f * sx, 15.8f * sy, 6.4f * sx, 14.4f * sy, 9.4f * sx, 14.4f * sy)
                    cubicTo(12.4f * sx, 14.4f * sy, 14.8f * sx, 15.8f * sy, 15.2f * sx, 19.4f * sy)
                }
                drawPath(sh, tint, style = stroke)
                line(18.2f, 8.2f, 18.2f, 14.2f)
                line(15.2f, 11.2f, 21.2f, 11.2f)
            }
            Glyph.VOLUME -> {
                line(4.0f, 9.0f, 8.0f, 9.0f)
                line(8.0f, 9.0f, 12.0f, 5.5f)
                line(12.0f, 5.5f, 12.0f, 18.5f)
                line(12.0f, 18.5f, 8.0f, 15.0f)
                line(8.0f, 15.0f, 4.0f, 15.0f)
                line(4.0f, 15.0f, 4.0f, 9.0f)
                val waves = Path().apply {
                    moveTo(15f * sx, 9f * sy)
                    quadraticTo(18f * sx, 12f * sy, 15f * sx, 15f * sy)
                    moveTo(18f * sx, 6f * sy)
                    quadraticTo(24f * sx, 12f * sy, 18f * sx, 18f * sy)
                }
                drawPath(waves, tint, style = stroke)
            }
            Glyph.HEADPHONES -> {
                val arch = Path().apply {
                    moveTo(4.5f * sx, 14f * sy)
                    lineTo(4.5f * sx, 11.5f * sy)
                    cubicTo(4.5f * sx, 2.5f * sy, 19.5f * sx, 2.5f * sy, 19.5f * sx, 11.5f * sy)
                    lineTo(19.5f * sx, 14f * sy)
                }
                drawPath(arch, tint, style = stroke)
                roundRect(4.5f, 12.5f, 4.0f, 6.0f, 1.5f)
                roundRect(15.5f, 12.5f, 4.0f, 6.0f, 1.5f)
            }
            Glyph.MIC -> {
                roundRect(9.2f, 3.8f, 5.6f, 9.8f, 2.8f)
                val arc = Path().apply {
                    moveTo(6.4f * sx, 11.4f * sy)
                    cubicTo(6.4f * sx, 15.4f * sy, 8.8f * sx, 17.4f * sy, 12.0f * sx, 17.4f * sy)
                    cubicTo(15.2f * sx, 17.4f * sy, 17.6f * sx, 15.4f * sy, 17.6f * sx, 11.4f * sy)
                }
                drawPath(arc, tint, style = stroke)
                line(12.0f, 17.4f, 12.0f, 20.4f)
                line(8.8f, 20.4f, 15.2f, 20.4f)
            }
            Glyph.PLAY -> lines(7.4f to 5.4f, 18.6f to 12.0f, 7.4f to 18.6f, 7.4f to 5.4f)
            Glyph.REPLY -> {
                lines(9.6f to 7.0f, 4.6f to 11.4f, 9.6f to 15.8f)
                val curve = Path().apply {
                    moveTo(5.2f * sx, 11.4f * sy)
                    lineTo(14.4f * sx, 11.4f * sy)
                    cubicTo(17.8f * sx, 11.4f * sy, 19.6f * sx, 13.4f * sy, 19.6f * sx, 17.4f * sy)
                }
                drawPath(curve, tint, style = stroke)
            }
            Glyph.CHECK_DOUBLE -> {
                lines(3.4f to 12.6f, 7.4f to 16.6f, 14.8f to 8.4f)
                lines(10.8f to 14.4f, 13.0f to 16.6f, 20.6f to 8.4f)
            }
            Glyph.MUTE -> {
                val bell = Path().apply {
                    moveTo(6.4f * sx, 15.4f * sy)
                    lineTo(6.4f * sx, 10.4f * sy)
                    cubicTo(6.4f * sx, 7.0f * sy, 8.8f * sx, 4.6f * sy, 12f * sx, 4.6f * sy)
                    cubicTo(15.2f * sx, 4.6f * sy, 17.6f * sx, 7.0f * sy, 17.6f * sx, 10.4f * sy)
                    lineTo(17.6f * sx, 15.4f * sy)
                    lineTo(19.2f * sx, 17.0f * sy)
                    lineTo(4.8f * sx, 17.0f * sy)
                    close()
                }
                drawPath(bell, tint, style = stroke)
                line(4.4f, 4.4f, 19.6f, 19.6f)
            }
            Glyph.FLAG -> {
                line(6.0f, 4.2f, 6.0f, 20.0f)
                lines(6.0f to 5.0f, 18.4f to 5.0f, 15.8f to 9.4f, 18.4f to 13.8f, 6.0f to 13.8f)
            }
            Glyph.ATTACH -> {
                // Canonical (Material "attach_file") paperclip: symmetric, filled, optically centred
                // in the 24x24 grid (source glyph spans x=6..18, so shift by -0.5 to centre on x=12).
                withTransform({
                    scale(sx, sy, pivot = Offset.Zero)
                    translate(left = -0.5f, top = 0f)
                }) {
                    drawPath(PAPERCLIP_PATH, tint)
                }
            }            Glyph.PRIVACY -> {
                val sh = Path().apply {
                    moveTo(12.0f * sx, 3.8f * sy)
                    lineTo(19.0f * sx, 6.4f * sy)
                    lineTo(19.0f * sx, 11.6f * sy)
                    cubicTo(19.0f * sx, 16.0f * sy, 15.8f * sx, 19.0f * sy, 12.0f * sx, 20.4f * sy)
                    cubicTo(8.2f * sx, 19.0f * sy, 5.0f * sx, 16.0f * sy, 5.0f * sx, 11.6f * sy)
                    lineTo(5.0f * sx, 6.4f * sy)
                    close()
                }
                drawPath(sh, tint, style = stroke)
                lines(9.2f to 12.2f, 11.2f to 14.2f, 15.2f to 10.0f)
            }
            Glyph.MORE_VERT -> {
                dot(12.0f, 6.0f, 1.55f)
                dot(12.0f, 12.0f, 1.55f)
                dot(12.0f, 18.0f, 1.55f)
            }
            Glyph.EMOJI -> {
                circle(12.0f, 12.0f, 8.2f)
                dot(9.2f, 10.2f, 1.0f)
                dot(14.8f, 10.2f, 1.0f)
                val smile = Path().apply {
                    moveTo(8.8f * sx, 14.2f * sy)
                    cubicTo(9.8f * sx, 16.4f * sy, 14.2f * sx, 16.4f * sy, 15.2f * sx, 14.2f * sy)
                }
                drawPath(smile, tint, style = stroke)
            }
            else -> Unit
        }
    }
}

private fun DrawScope.vectorF(tint: Color, stroke: Stroke, points: Array<out Pair<Float, Float>>) {
    val sx = size.width / 24f
    val sy = size.height / 24f
    val path = Path().apply {
        moveTo(points[0].first * sx, points[0].second * sy)
        points.drop(1).forEach { (x, y) -> lineTo(x * sx, y * sy) }
    }
    drawPath(path, tint, style = stroke)
}
