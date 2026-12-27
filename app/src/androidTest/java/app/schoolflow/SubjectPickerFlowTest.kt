package app.schoolflow

import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SubjectPickerFlowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val device get() = UiDevice.getInstance(instrumentation)

    @Test fun picksAnAliasAndKeepsCustomSubjectsInRecents() {
        val custom = "Киноклуб QA ${System.nanoTime().toString().takeLast(6)}"
        ActivityScenario.launch(MainActivity::class.java).use {
            device.openHome(context)
            val settings = context.getString(R.string.nav_settings)
            text(settings)
            device.findObjects(By.text(settings)).maxBy { it.visibleBounds.bottom }.click()
            text(context.getString(R.string.copy_predmety)).click()
            openPicker()
            val popular = By.text(context.getString(R.string.subjects_popular))
            // Repeated runs leave recently chosen subjects above the popular section.
            repeat(4) {
                if (!device.hasObject(popular)) {
                    device.findObject(By.scrollable(true))?.scroll(Direction.DOWN, .7f)
                    device.waitForIdle(500)
                }
            }
            text(context.getString(R.string.subjects_popular))
            search().text = "  АЛГ  "
            text("Алгебра")
            assertTrue(device.wait(Until.gone(By.text("Математика")), 5_000))
            assertTrue(device.takeScreenshot(File(context.cacheDir, "subject-picker-alias.png")))
            text("Алгебра").click()

            openPicker()
            text("Недавно использованные")
            text("Алгебра")
            search().text = custom
            text("Ничего не найдено")
            text("Создать «$custom»").click()

            openPicker()
            text("Недавно использованные")
            text(custom)
            search().text = "  КИНОКЛУБ  "
            text(custom)
            assertFalse(device.hasObject(By.text("Ничего не найдено")))
            device.pressBack()
        }
    }

    private fun openPicker() {
        text(context.getString(R.string.copy_dobavit_predmet)).click()
        text(context.getString(R.string.subject_picker_title))
    }

    private fun search(): UiObject2 = requireNotNull(device.wait(Until.findObject(By.clazz(EditText::class.java.name)), 20_000))
    private fun text(label: String): UiObject2 {
        val node = device.wait(Until.findObject(By.text(label)), 25_000)
        assertNotNull("Missing text: $label", node)
        return node!!
    }
}
