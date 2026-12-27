package app.schoolflow

import android.content.Context
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue

internal fun UiDevice.openHome(context: Context) {
    val schedule = By.desc(context.getString(R.string.copy_predyduschaya_nedelya))
    if (hasObject(schedule)) return
    val skipBtn = wait(Until.findObject(By.text("Пропустить")), 3_000)
        ?: wait(Until.findObject(By.text(context.getString(R.string.setup_later))), 3_000)
    if (skipBtn == null) {
        // Scroll onboarding down if "Пропустить" sits below the fold on smaller displays
        swipe(displayWidth / 2, displayHeight * 3 / 4, displayWidth / 2, displayHeight / 4, 24)
        (wait(Until.findObject(By.text("Пропустить")), 3_000)
            ?: wait(Until.findObject(By.text(context.getString(R.string.setup_later))), 2_000))?.click()
    } else {
        skipBtn.click()
    }
    assertTrue("Expected compact schedule controls", wait(Until.hasObject(schedule), 20_000))
}
