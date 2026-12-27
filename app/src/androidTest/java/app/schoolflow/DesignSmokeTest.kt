package app.schoolflow

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DesignSmokeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test fun rapidTabsAndSharedSheets() {
        ActivityScenario.launch(MainActivity::class.java).use {
            device.openHome(context)
            assertFalse("Home tab should be removed", device.hasObject(By.text(context.getString(R.string.nav_today))))
            val tabs = listOf(R.string.nav_schedule, R.string.nav_grades, R.string.nav_tasks, R.string.nav_settings)
                .associateWith { tabBounds(it) }
            val burst = listOf(R.string.nav_schedule, R.string.nav_tasks, R.string.nav_grades,
                R.string.nav_settings, R.string.nav_schedule, R.string.nav_grades)
            burst.forEach { tab ->
                val position = tabs.getValue(tab)
                assertTrue(device.click(position.centerX(), position.centerY()))
                SystemClock.sleep(35)
            }
            waitForText(R.string.copy_uspevaemost)
            capture("tabs")

            clickIcon(R.string.copy_novaya_otsenka)
            waitForText(R.string.copy_novaya_otsenka)
            capture("grade-sheet")
            device.findObject(By.text(context.getString(R.string.copy_svernut)))?.click()
            val date = device.wait(Until.findObject(By.text(context.getString(R.string.copy_data_polucheniya))), 10_000)
            assertNotNull(date)
            date!!.click()
            assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_otmena))), 20_000))
            capture("calendar")
            device.pressBack()
            closeSheet()
            waitForText(R.string.copy_uspevaemost)

            tapTab(R.string.nav_tasks)
            waitForText(R.string.copy_domashnyaya_rabota)
            clickIcon(R.string.copy_novoe_zadanie)
            waitForText(R.string.copy_novoe_zadanie)
            capture("homework-sheet")
            device.pressBack()
            waitForText(R.string.copy_domashnyaya_rabota)

            tapTab(R.string.nav_schedule)
            assertTrue(device.wait(Until.hasObject(By.desc(context.getString(R.string.copy_predyduschaya_nedelya))), 8_000))
            assertFalse("Weekly subtitle must be removed from main schedule screen", device.hasObject(By.text(context.getString(R.string.copy_ezhenedelnoe_raspisanie))))
            assertFalse(device.hasObject(By.text("Звонки")))
            assertFalse(device.hasObject(By.text("Неделя 1")))
            assertFalse(device.hasObject(By.text("Неделя 2")))
            clickIcon(R.string.copy_redaktirovat_den)
            capture("schedule-day-editor")
            closeSheet()
            tapTab(R.string.nav_settings)
            val appearance = context.getString(R.string.copy_vneshniy_vid)
            assertNotNull(device.wait(Until.findObject(By.text(appearance)), 20_000))
            device.findObject(By.text(appearance)).click()
            waitForText(R.string.copy_animatsii)
            capture("appearance-sheet")
            closeSheet()
        }
    }

    private fun capture(name: String) {
        SystemClock.sleep(250)
        assertTrue(device.takeScreenshot(File(context.cacheDir, "design-$name.png")))
    }

    private fun tabBounds(resource: Int): android.graphics.Rect {
        val selector = By.text(context.getString(resource))
        assertTrue(device.wait(Until.hasObject(selector), 25_000))
        return device.findObjects(selector).maxBy { it.visibleBounds.centerY() }.visibleBounds
    }

    private fun tapTab(resource: Int) {
        val bounds = tabBounds(resource)
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun clickIcon(resource: Int) {
        val label = context.getString(resource)
        val node = device.wait(Until.findObject(By.desc(label)), 25_000)
        assertNotNull("Missing button: $label", node)
        node!!.click()
    }

    private fun waitForText(resource: Int) {
        val label = context.getString(resource)
        assertTrue("Missing screen text: $label", device.wait(Until.hasObject(By.text(label)), 25_000))
    }

    private fun closeSheet() {
        clickIcon(R.string.close_sheet)
        assertTrue(device.wait(Until.gone(By.desc(context.getString(R.string.close_sheet))), 20_000))
    }
}
