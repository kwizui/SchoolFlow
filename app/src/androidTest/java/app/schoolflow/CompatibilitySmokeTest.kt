package app.schoolflow

import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SessionKind
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.status
import app.schoolflow.widget.ReminderSystem
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetRenderer
import app.schoolflow.widget.WidgetSnapshot
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZonedDateTime

@RunWith(AndroidJUnit4::class)
class CompatibilitySmokeTest {
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun primaryScreensAndGradeShortcut() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            device.openHome(context)
            tapTab(R.string.nav_schedule)
            assertTrue(device.wait(Until.hasObject(By.desc(context.getString(R.string.copy_predyduschaya_nedelya))), 4_000))
            assertFalse("Weekly subtitle must be removed", device.hasObject(By.text(context.getString(R.string.copy_ezhenedelnoe_raspisanie))))
            choose(R.string.nav_grades, R.string.copy_uspevaemost)
            choose(R.string.nav_tasks, R.string.copy_domashnyaya_rabota)
            choose(R.string.nav_settings, R.string.copy_shkola)
            scenario.recreate()
            show(R.string.copy_shkola)
        }

        val shortcut = Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_ADD_GRADE)
        ActivityScenario.launch<MainActivity>(shortcut).use {
            show(R.string.copy_novaya_otsenka)
        }
        assertEquals(37, context.applicationInfo.targetSdkVersion)
    }

    @Test fun widgetManagerAndLiquidGlassEditorOpenAndApplyCleanly() {
        val shortcut = Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_WIDGETS)
        ActivityScenario.launch<MainActivity>(shortcut).use {
            show(R.string.widget_desktop_section)
            val width = device.displayWidth
            val height = device.displayHeight
            var found = false
            repeat(6) {
                if (!found) {
                    val glass = device.wait(Until.findObject(By.text("Liquid Glass")), 1_500)
                    if (glass != null) {
                        glass.click()
                        found = true
                    } else {
                        device.swipe(width / 2, height * 3 / 4, width / 2, height / 4, 15)
                    }
                }
            }
            assertTrue("Liquid Glass preset should be reachable in Widgets Manager", found)
            show(R.string.widget_editor_title)
            val button = By.res("widget_editor_mode")
            val searchField = By.res("widget_editor_search_input")
            repeat(3) {
                if (!device.hasObject(searchField)) {
                    val toggle = requireNotNull(device.wait(Until.findObject(button), 6_000)) {
                        "Advanced mode toggle missing"
                    }
                    val bounds = toggle.visibleBounds
                    assertTrue(device.click(bounds.centerX(), bounds.centerY()))
                    device.wait(Until.hasObject(searchField), 2_500)
                }
            }
            val search = device.wait(Until.findObject(searchField), 6_000)
            if (search == null) {
                device.takeScreenshot(java.io.File(context.cacheDir, "widget-editor-mode-failure.png"))
                device.dumpWindowHierarchy(java.io.File(context.cacheDir, "widget-editor-mode-failure.xml"))
            }
            requireNotNull(search) { "Advanced editor search field missing" }
            search.click()
            android.os.SystemClock.sleep(250)
            search.text = "порог"
            show(R.string.widget_group_rules)
            val applyText = context.getString(R.string.widget_apply)
            var apply = device.wait(Until.findObject(By.text(applyText)), 2_000)
            if (apply == null) {
                device.pressBack()
                apply = device.wait(Until.findObject(By.text(applyText)), 8_000)
            }
            requireNotNull(apply) { "Apply button missing" }
            apply.click()
            show(R.string.widget_desktop_section)
        }
    }

    @Test fun allWidgetSizesInflateAndUseSystemCountdown() {
        val subject = SubjectEntity("test-widget", "Проверка виджета")
        val now = ZonedDateTime.now().withHour(10).withMinute(15)
        val data = SchoolData(subjects = listOf(subject), lessons = listOf(
            LessonEntity(subjectId = subject.id, weekday = now.dayOfWeek.value,
                position = 1, startMinute = 600, endMinute = 645)
        ), config = app.schoolflow.data.AppConfig(studyDays = (1..7).toSet(), sessionKind = SessionKind.PAIRS))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val renderer = WidgetRenderer(activity)
                WidgetKind.entries.forEach { kind ->
                    val root = renderer.createViews(kind, WidgetSnapshot(data, data.status(now)))
                        .apply(activity, FrameLayout(activity))
                    assertEquals(0xFF000000.toInt(), (root.background as GradientDrawable).color?.defaultColor)
                    assertNotNull(root.findViewById<View>(R.id.widget_primary))
                    when (kind) {
                        WidgetKind.SMALL, WidgetKind.STRIP, WidgetKind.WIDE -> {
                            assertEquals(View.VISIBLE, root.findViewById<Chronometer>(R.id.widget_clock).visibility)
                            assertEquals(subject.name, root.findViewById<TextView>(R.id.widget_primary).text.toString())
                            assertEquals(if (kind == WidgetKind.WIDE) "Сейчас · Пара 1" else "Пара 1",
                                root.findViewById<TextView>(R.id.widget_header).text.toString())
                        }
                        WidgetKind.DAY -> assertNotNull(root.findViewById<View>(R.id.widget_lesson_line))
                        WidgetKind.GRADES -> {
                            assertNotNull(root.findViewById<TextView>(R.id.widget_primary))
                            assertNotNull(root.findViewById<TextView>(R.id.widget_header))
                        }
                    }
                }
                if (Build.VERSION.SDK_INT < 31) assertTrue(ReminderSystem.canScheduleExact(activity))
                if (Build.VERSION.SDK_INT < 33) assertTrue(ReminderSystem.hasNotificationPermission(activity))
            }
        }
    }

    private fun choose(tab: Int, title: Int) {
        tapTab(tab)
        show(title)
    }

    private fun tapTab(tab: Int) {
        val label = context.getString(tab)
        assertTrue(device.wait(Until.hasObject(By.text(label)), 30_000))
        device.findObjects(By.text(label)).maxBy { it.visibleBounds.centerY() }.click()
    }

    private fun show(resource: Int) {
        val label = context.getString(resource)
        assertTrue("Missing screen text: $label", device.wait(Until.hasObject(By.text(label)), 35_000))
    }
}
