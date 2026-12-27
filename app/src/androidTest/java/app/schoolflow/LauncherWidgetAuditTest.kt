package app.schoolflow

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.schoolflow.data.SchoolData
import app.schoolflow.ui.PreviewMoment
import app.schoolflow.ui.previewSnapshot
import app.schoolflow.widget.ACTION_REFRESH_WIDGET
import app.schoolflow.widget.GlowPreset
import app.schoolflow.widget.SchoolWakeReceiver
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.TimerFormat
import app.schoolflow.widget.WidgetAdaptation
import app.schoolflow.widget.WidgetElement
import app.schoolflow.widget.WidgetField
import app.schoolflow.widget.WidgetLayoutMode
import app.schoolflow.widget.WidgetPosition
import app.schoolflow.widget.WidgetTemplate
import app.schoolflow.widget.WidgetFont
import app.schoolflow.widget.WidgetGlow
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetStyle
import app.schoolflow.widget.WidgetTimer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.ZonedDateTime

@RunWith(AndroidJUnit4::class)
class LauncherWidgetAuditTest {
    @Test fun stageAndCompareOnTheLauncher() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val id = InstrumentationRegistry.getArguments().getString("widgetAuditId")?.toIntOrNull()
        assumeTrue("Set widgetAuditId to a placed SchoolFlow widget on a test launcher", id != null)
        checkNotNull(id)
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val manager = AppWidgetManager.getInstance(context)
        val info = requireNotNull(manager.getAppWidgetInfo(id))
        val kind = WidgetKind.entries.first { it.provider.name == info.provider.className }
        val options = manager.getAppWidgetOptions(id)
        val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: kind.width
        val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 } ?: kind.height
        val renderer = StyledWidgetRenderer(context)
        val now = ZonedDateTime.parse("2026-12-07T08:18:00+03:00[Europe/Moscow]")
        val base = WidgetStyle.forKind(kind).copy(
            fields = WidgetStyle.forKind(kind).fields + WidgetField.DATE + WidgetField.WEEKDAY,
            font = WidgetFont.SERIF, timer = WidgetTimer(format = TimerFormat.TO_CLOCK, live = false)
        )
        val glow = WidgetGlow().preset(GlowPreset.INTENSE).applyToAll().withCustomColor(Color.MAGENTA)
        fun place(style: WidgetStyle, moment: PreviewMoment = PreviewMoment.LEFT_7) {
            val snapshot = previewSnapshot(SchoolData(), now, moment, "Алгебра", false, 6)
            manager.updateAppWidget(id, renderer.render(snapshot, style, width.toFloat(), height.toFloat()))
            device.waitForIdle(500)
            SystemClock.sleep(300)
        }
        fun shot(name: String): Bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()).also { image ->
            File(context.cacheDir, "launcher-157-$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        val text = By.res(context.packageName, "styled_text")
        fun geometry(): List<Pair<String, Rect>> = device.findObjects(text).mapNotNull { item ->
            val label = item.text ?: return@mapNotNull null
            label to item.visibleBounds
        }.sortedWith(compareBy({ it.first }, { it.second.top }, { it.second.left }))
        device.pressHome()
        try {
            place(base)
            val subject = Until.hasObject(By.text("Алгебра"))
            if (!device.wait(subject, 2_500)) {
                val midY = device.displayHeight / 2
                device.swipe(device.displayWidth * 9 / 10, midY, device.displayWidth / 10, midY, 20)
            }
            assertTrue("Placed widget must be visible on the launcher", device.wait(subject, 5_000))
            val off = geometry()
            assertTrue(off.toString(), off.any { it.first.contains("08:45") })
            val baseline = shot("off")
            val states = listOf(glow.copy(intensity = 18), glow.copy(intensity = 60), glow, glow.copy(radius = 12),
                glow.withCustomColor(Color.CYAN), glow.copy(opacity = 70), WidgetGlow())
            states.forEachIndexed { index, effect ->
                place(base.copy(glow = effect))
                assertEquals("Launcher case $index", off, geometry())
                val image = shot("effect-$index")
                val subject = off.first { it.first == "Алгебра" }.second
                val region = Rect(subject).apply { inset(-4, -4) }
                val changes = (region.top until region.bottom).sumOf { y ->
                    (region.left until region.right).count { x -> image.getPixel(x, y) != baseline.getPixel(x, y) }
                }
                if (index == states.lastIndex) assertEquals("Toggle off restores the original pixels", 0, changes)
                if (index == 3) assertTrue("Colored glow visible around the original subject", changes > 20)
                image.recycle()
            }
            baseline.recycle()
            place(base.copy(font = WidgetFont.MONO))
            assertNotEquals("Launcher font must affect actual metrics", off, geometry())
            shot("monospace").recycle()
            place(base.copy(timer = WidgetTimer(format = TimerFormat.DIGITAL, live = true)))
            val clock = By.res(context.packageName, "styled_clock")
            val first = device.wait(Until.findObject(clock), 5_000)?.text
            assertNotNull("Launcher contains a native countdown", first)
            SystemClock.sleep(1_300)
            assertNotEquals("Native launcher countdown is ticking", first, device.findObject(clock)?.text)
            shot("clock").recycle()
            if (width >= 195 && height >= 152) {
                val agenda = WidgetStyle.forKind(WidgetKind.DAY).withFont(WidgetFont.INTER)
                place(agenda.copy(adaptation = WidgetAdaptation(layout = WidgetLayoutMode.AGENDA)), PreviewMoment.MIDDLE)
                assertTrue("Launcher agenda includes multiple lessons", geometry().count { it.first.matches(Regex("[1-9]\\.")) } >= 3)
                shot("agenda").recycle()
                val progress = base.template(WidgetTemplate.DAY_PROGRESS)
                place(progress.copy(adaptation = WidgetAdaptation(layout = WidgetLayoutMode.STACK)), PreviewMoment.MIDDLE)
                assertTrue("Launcher day progress has a dedicated grid", geometry().any { it.first.startsWith("Завершено") })
                assertTrue(geometry().any { it.first.startsWith("Всего") })
                shot("stack-progress").recycle()
                place(base.template(WidgetTemplate.CUSTOM).place(WidgetElement.TIMER, WidgetPosition.TOP).withFont(WidgetFont.CONDENSED))
                assertTrue("Launcher custom layout retains the end-time label", geometry().any { it.first == "До 08:45" })
                shot("custom").recycle()
                place(agenda.copy(glow = glow), PreviewMoment.FREE)
                assertTrue("Launcher free day clears old lesson state", geometry().any { "Сегодня нет уроков" in it.first })
                assertFalse(geometry().any { it.first == "Урок 1" })
                shot("free-day").recycle()
            }
        } finally {
            context.sendBroadcast(Intent(context, SchoolWakeReceiver::class.java).setAction(ACTION_REFRESH_WIDGET))
        }
    }
}
