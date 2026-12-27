package app.schoolflow

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.status
import app.schoolflow.ui.PreviewMoment
import app.schoolflow.ui.previewSnapshot
import app.schoolflow.widget.ACTION_REFRESH_WIDGET
import app.schoolflow.widget.GlowColorSource
import app.schoolflow.widget.GlowPreset
import app.schoolflow.widget.SchoolWakeReceiver
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.TimerFormat
import app.schoolflow.widget.WidgetField
import app.schoolflow.widget.WidgetFont
import app.schoolflow.widget.WidgetGlow
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetSnapshot
import app.schoolflow.widget.WidgetStyle
import app.schoolflow.widget.WidgetTimer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class GlowGhostAuditTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = ZonedDateTime.parse("2026-12-07T20:48:00+03:00[Europe/Moscow]")

    private fun snapshot(): WidgetSnapshot {
        val subject = SubjectEntity(id = "russian", name = "Русский язык", color = 0)
        val lesson = LessonEntity(
            subjectId = subject.id, weekday = 1, position = 1, room = "301",
            startMinute = 20 * 60 + 10, endMinute = 20 * 60 + 55
        )
        val data = SchoolData(subjects = listOf(subject), lessons = listOf(lesson))
        return WidgetSnapshot(data, data.status(now))
    }

    private fun style(kind: WidgetKind, glow: WidgetGlow, font: WidgetFont = WidgetFont.SERIF): WidgetStyle {
        val base = WidgetStyle.forKind(kind)
        return base.copy(
            font = font,
            timer = WidgetTimer(format = TimerFormat.TO_CLOCK, live = false),
            glow = glow
        )
    }

    private fun intenseMagenta() = WidgetGlow()
        .preset(GlowPreset.INTENSE)
        .applyToAll()
        .withCustomColor(Color.MAGENTA)
        .copy(radius = 12)

    @Test fun inProcessLongTextRendersTextAndHalo() {
        val renderer = StyledWidgetRenderer(context)
        val width = 126
        val height = 233
        val full = intenseMagenta()
        val off = renderer.render(snapshot(), style(WidgetKind.SMALL, WidgetGlow()), width.toFloat(), height.toFloat(), preview = true)
        val on = renderer.render(snapshot(), style(WidgetKind.SMALL, full), width.toFloat(), height.toFloat(), preview = true)
        fun mount(remote: android.widget.RemoteViews): View {
            val root = remote.apply(context, FrameLayout(context))
            fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
            root.measure(exact(width), exact(height))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            return root
        }
        val plain = mount(off)
        val glowing = mount(on)
        fun save(name: String, view: View) {
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(image))
            File(context.cacheDir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        save("glow-long-off.png", plain)
        save("glow-long-on.png", glowing)
        val halos = glowing.children().filterIsInstance<ImageView>()
            .filter { it.id == R.id.styled_halo_image && it.drawable != null }.toList()
        halos.forEachIndexed { index, view ->
            val bitmap = (view.drawable as android.graphics.drawable.BitmapDrawable).bitmap
            File(context.cacheDir, "glow-long-halo-$index.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        assertTrue(halos.isNotEmpty())

        // Regression: the combined bitmap must carry the text at the same screen origin as the
        // native TextView, and its opaque text must match the native text pixel for pixel.
        val plainBitmap = Bitmap.createBitmap(plain.width, plain.height, Bitmap.Config.ARGB_8888)
        plain.draw(Canvas(plainBitmap))
        fun placed(target: View): List<Pair<View, Pair<Int, Int>>> {
            val out = mutableListOf<Pair<View, Pair<Int, Int>>>()
            fun walk(v: View, dx: Int, dy: Int) {
                if (v.visibility != View.VISIBLE) return
                val x = dx + v.left
                val y = dy + v.top
                out += v to (x to y)
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), x, y)
            }
            walk(target, 0, 0)
            return out
        }
        val onPlaced = placed(glowing)
        val onTexts = onPlaced.filter { (v, _) ->
            v is TextView && v.id == R.id.styled_text && v.text.isNotBlank()
        }
        val offTexts = placed(plain).filter { (v, _) ->
            v is TextView && v.id == R.id.styled_text && v.text.isNotBlank()
        }.map { it.first as TextView }
        val bleed = -context.resources.getDimension(R.dimen.widget_halo_origin)
        val bleedPx = bleed.roundToInt()
        var checked = 0
        halos.forEach { halo ->
            val parent = halo.parent as ViewGroup
            val tv = parent.findViewById<TextView>(R.id.styled_text)
            if (tv.visibility != View.VISIBLE || tv.text.isBlank()) return@forEach
            val index = onTexts.indexOfFirst { (v, _) -> v === tv }
            if (index !in offTexts.indices) return@forEach
            val offTv = offTexts[index]
            assertEquals(tv.text.toString(), offTv.text.toString())
            val color = offTv.currentTextColor
            if (Color.alpha(color) != 255) return@forEach
            val bitmap = (halo.drawable as android.graphics.drawable.BitmapDrawable).bitmap
            val pos = onPlaced.first { (v, _) -> v === halo }.second
            val bounds = Rect(0, 0, offTv.width, offTv.height)
            (plain as ViewGroup).offsetDescendantRectToMyCoords(offTv, bounds)
            var matched = 0
            var total = 0
            var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE; var maxY = Int.MIN_VALUE
            var nativeMinX = Int.MAX_VALUE; var nativeMinY = Int.MAX_VALUE
            var nativeMaxX = Int.MIN_VALUE; var nativeMaxY = Int.MIN_VALUE
            for (by in 0 until bitmap.height) for (bx in 0 until bitmap.width) {
                if (bitmap.getPixel(bx, by) != color) continue
                val sx = pos.first - bleedPx + bx
                val sy = pos.second - bleedPx + by
                if (!bounds.contains(sx, sy)) continue
                minX = minOf(minX, sx); minY = minOf(minY, sy)
                maxX = maxOf(maxX, sx); maxY = maxOf(maxY, sy)
                total++
                if (plainBitmap.getPixel(sx, sy) == color) matched++
            }
            for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
                if (plainBitmap.getPixel(x, y) == color) {
                    nativeMinX = minOf(nativeMinX, x); nativeMinY = minOf(nativeMinY, y)
                    nativeMaxX = maxOf(nativeMaxX, x); nativeMaxY = maxOf(nativeMaxY, y)
                }
            }
            if (total > 0) {
                assertEquals("text bitmap bbox left", nativeMinX, minX)
                assertEquals("text bitmap bbox top", nativeMinY, minY)
                assertEquals("text bitmap bbox right", nativeMaxX, maxX)
                assertEquals("text bitmap bbox bottom", nativeMaxY, maxY)
                assertTrue("text bitmap pixels must overlap native text", matched >= total * 0.97)
                checked++
            }
        }
        assertTrue("Expected at least one static glowing text", checked > 0)
        plainBitmap.recycle()
    }

    @Test fun inProcessContourGlowIsSymmetricAroundCounter() {
        val renderer = StyledWidgetRenderer(context)
        val width = 126
        val height = 233
        val full = intenseMagenta()
        val off = renderer.render(snapshot(), style(WidgetKind.SMALL, WidgetGlow()), width.toFloat(), height.toFloat(), preview = true)
        val on = renderer.render(snapshot(), style(WidgetKind.SMALL, full), width.toFloat(), height.toFloat(), preview = true)
        val plain = mountAt(off, width, height)
        val glowing = mountAt(on, width, height)
        val offBitmap = Bitmap.createBitmap(plain.width, plain.height, Bitmap.Config.ARGB_8888)
        val onBitmap = Bitmap.createBitmap(glowing.width, glowing.height, Bitmap.Config.ARGB_8888)
        plain.draw(Canvas(offBitmap))
        glowing.draw(Canvas(onBitmap))

        val tv = plain.children().filterIsInstance<TextView>()
            .first { it.text.toString() == "До 20:55" }
        val layout = requireNotNull(tv.layout)
        val index = tv.text.indexOf('0')
        check(index >= 0)
        val textBounds = Rect(0, 0, tv.width, tv.height)
        (plain as ViewGroup).offsetDescendantRectToMyCoords(tv, textBounds)
        val textLeft = textBounds.left + tv.totalPaddingLeft
        val textTop = textBounds.top + tv.totalPaddingTop
        val glyph = Rect(
            textLeft + layout.getPrimaryHorizontal(index).roundToInt(),
            textTop + layout.getLineTop(0),
            textLeft + layout.getPrimaryHorizontal(index + 1).roundToInt(),
            textTop + layout.getLineBottom(0)
        )
        fun ink(color: Int): Boolean {
            val r = Color.red(color); val g = Color.green(color); val b = Color.blue(color)
            return g > 80 && g > r + 25 && g > b + 15
        }
        val inside = mutableSetOf<Pair<Int, Int>>()
        for (y in glyph.top until glyph.bottom) for (x in glyph.left until glyph.right) {
            if (!ink(offBitmap.getPixel(x, y))) inside += x to y
        }
        val visited = mutableSetOf<Pair<Int, Int>>()
        val queue = ArrayDeque<Pair<Int, Int>>()
        for (x in glyph.left until glyph.right) for (y in listOf(glyph.top, glyph.bottom - 1)) {
            val p = x to y
            if (p in inside && visited.add(p)) queue.add(p)
        }
        for (y in glyph.top until glyph.bottom) for (x in listOf(glyph.left, glyph.right - 1)) {
            val p = x to y
            if (p in inside && visited.add(p)) queue.add(p)
        }
        while (queue.isNotEmpty()) {
            val (x, y) = queue.removeFirst()
            for (n in listOf(x - 1 to y, x + 1 to y, x to y - 1, x to y + 1)) {
                if (n in inside && visited.add(n)) queue.add(n)
            }
        }
        val counter = inside - visited
        assertTrue("The '0' counter must be found", counter.size > 10)
        var weight = 0.0
        var weightedX = 0.0
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        for ((x, y) in counter) {
            minX = minOf(minX, x); maxX = maxOf(maxX, x)
            val value = Color.red(onBitmap.getPixel(x, y)).toDouble()
            weight += value
            weightedX += x * value
        }
        assertTrue("The contour must put visible light into the counter", weight > 0)
        val center = (minX + maxX) / 2.0
        val centroid = weightedX / weight
        assertEquals("Glow centroid must stay centred in the counter", center, centroid, 0.75)
        val left = counter.filter { it.first < center }
        val right = counter.filter { it.first > center }
        val leftMean = left.sumOf { Color.red(onBitmap.getPixel(it.first, it.second)) } / left.size.toDouble()
        val rightMean = right.sumOf { Color.red(onBitmap.getPixel(it.first, it.second)) } / right.size.toDouble()
        assertTrue(
            "Glow must be balanced around the glyph: left=$leftMean right=$rightMean",
            abs(leftMean - rightMean) <= max(6.0, max(leftMean, rightMean) * 0.12)
        )
        // The opaque glyph pixels must be unchanged by the glow pass: no second text copy is
        // allowed to be painted over the native/baked glyph. Antialiased edges are excluded:
        // they are expected to blend with the contour underneath.
        val textColor = tv.currentTextColor
        for (y in glyph.top until glyph.bottom) for (x in glyph.left until glyph.right) {
            val before = offBitmap.getPixel(x, y)
            if (before == textColor) {
                assertEquals("Glyph pixel $x,$y must not be repainted", before, onBitmap.getPixel(x, y))
            }
        }
        offBitmap.recycle()
        onBitmap.recycle()
    }

    @Test fun stageLongTextOnLauncher() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val id = InstrumentationRegistry.getArguments().getString("widgetAuditId")?.toIntOrNull()
        assumeTrue("Set widgetAuditId to a placed SchoolFlow widget", id != null)
        checkNotNull(id)
        val device = UiDevice.getInstance(instrumentation)
        val manager = AppWidgetManager.getInstance(context)
        val info = requireNotNull(manager.getAppWidgetInfo(id))
        val kind = WidgetKind.entries.first { it.provider.name == info.provider.className }
        val options = manager.getAppWidgetOptions(id)
        val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: kind.width
        val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 } ?: kind.height
        val renderer = StyledWidgetRenderer(context)
        val full = intenseMagenta()
        fun place(glow: WidgetGlow) {
            manager.updateAppWidget(id, renderer.render(snapshot(), style(kind, glow), width.toFloat(), height.toFloat()))
            device.waitForIdle(600)
            SystemClock.sleep(800)
        }
        fun shot(name: String): Bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()).also { image ->
            File(context.cacheDir, "glow-long-$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        device.pressHome()
        try {
            place(WidgetGlow())
            if (!device.wait(Until.hasObject(By.text("Русский язык")), 2_500)) {
                val midY = device.displayHeight / 2
                device.swipe(device.displayWidth * 9 / 10, midY, device.displayWidth / 10, midY, 20)
            }
            assertTrue("Long subject must be visible on the launcher", device.wait(Until.hasObject(By.text("Русский язык")), 5_000))
            shot("launcher-off").recycle()
            place(full)
            assertTrue("Long subject with glow must be visible", device.wait(Until.hasObject(By.text("Русский язык")), 5_000))
            assertTrue("Timer must show 20:55", device.wait(Until.hasObject(By.text("До 20:55")), 5_000))
            shot("launcher-on").recycle()
        } finally {
            context.sendBroadcast(Intent(context, SchoolWakeReceiver::class.java).setAction(ACTION_REFRESH_WIDGET))
        }
    }

    private fun mountAt(remote: android.widget.RemoteViews, width: Int, height: Int): View {
        val root = remote.apply(context, FrameLayout(context))
        fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec(
            (dp * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY
        )
        root.measure(exact(width), exact(height))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        return root
    }

    private fun View.children(): Sequence<View> = sequence {
        if (visibility != View.VISIBLE) return@sequence
        yield(this@children)
        if (this@children is ViewGroup) for (index in 0 until childCount) yieldAll(getChildAt(index).children())
    }
}
