package app.schoolflow

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.core.view.WindowCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ThemeSmokeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test fun lightThemeSwitchesImmediatelyCoversScreensAndSurvivesRecreate() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            device.openHome(context)
            tapTab(R.string.nav_settings)
            openAppearance()
            pick(R.string.appearance_theme_light)
            awaitBars(scenario, light = true)
            capture("light-appearance")
            closeSheet()
            capture("light-settings")

            listOf(R.string.nav_schedule, R.string.nav_grades, R.string.nav_tasks).forEach { tab ->
                tapTab(tab)
                SystemClock.sleep(350)
                capture("light-${context.getString(tab)}")
            }
            tapTab(R.string.nav_settings)
            scenario.recreate()
            SystemClock.sleep(700)
            assertLightBars(scenario, true)
            capture("light-after-recreate")

            openAppearance()
            pick(R.string.appearance_theme_amoled)
            awaitBars(scenario, light = false)
            capture("amoled-restored")
            closeSheet()
        }
    }

    @Test fun systemThemeTracksAndroidAcrossConfigurationChanges() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        // The shell night mode is only changed during an explicitly opted-in emulator run.
        val audit = InstrumentationRegistry.getArguments().getString("themeSystemAudit")
        assumeTrue(audit == "1" || audit == "root")
        // Some userdebug images lock this setting for the regular shell user.
        val command = if (audit == "root") "su 0 cmd uimode night" else "cmd uimode night"
        fun nightMode(mode: String) = device.executeShellCommand("$command $mode").trim()
        val reported = nightMode("").substringAfterLast(' ')
        val restore = reported.takeIf { it in setOf("yes", "no", "auto", "custom") } ?: "no"
        try {
            val night = nightMode("yes")
            assumeTrue("This emulator has locked night mode: $night", night.endsWith("yes"))
            nightMode("no")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                device.openHome(context)
                tapTab(R.string.nav_settings)
                openAppearance()
                pick(R.string.appearance_theme_system)
                awaitBars(scenario, light = true)
                capture("system-light")
                nightMode("yes")
                awaitBars(scenario, light = false)
                capture("system-amoled")
                nightMode("no")
                awaitBars(scenario, light = true)
                if (!device.hasObject(By.text(context.getString(R.string.appearance_theme)))) {
                    tapTab(R.string.nav_settings)
                    openAppearance()
                }
                pick(R.string.appearance_theme_amoled)
                awaitBars(scenario, light = false)
            }
        } finally {
            nightMode(restore)
        }
    }

    private fun awaitBars(scenario: ActivityScenario<MainActivity>, light: Boolean) {
        repeat(24) {
            var matches = false
            runCatching {
                scenario.onActivity { activity ->
                    val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    matches = controller.isAppearanceLightStatusBars == light && controller.isAppearanceLightNavigationBars == light
                }
            }
            if (matches) return
            SystemClock.sleep(250)
        }
        assertLightBars(scenario, light)
    }

    private fun openAppearance() {
        val label = context.getString(R.string.copy_vneshniy_vid)
        val appearance = device.wait(Until.findObject(By.text(label)), 20_000)
        assertNotNull("Appearance entry missing", appearance)
        appearance!!.click()
        assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.appearance_theme))), 10_000))
    }

    private fun pick(theme: Int) {
        val label = context.getString(theme)
        val option = device.wait(Until.findObject(By.text(label)), 10_000)
        assertNotNull("Theme option missing: $label", option)
        option!!.click()
    }

    private fun assertLightBars(scenario: ActivityScenario<MainActivity>, light: Boolean) {
        scenario.onActivity { activity ->
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            if (light) {
                assertTrue("status bar icons", controller.isAppearanceLightStatusBars)
                assertTrue("navigation bar icons", controller.isAppearanceLightNavigationBars)
            } else {
                assertFalse("status bar icons", controller.isAppearanceLightStatusBars)
                assertFalse("navigation bar icons", controller.isAppearanceLightNavigationBars)
            }
        }
    }

    private fun tapTab(tab: Int) {
        val label = context.getString(tab)
        assertTrue("Missing tab: $label", device.wait(Until.hasObject(By.text(label)), 25_000))
        val bounds = device.findObjects(By.text(label)).maxBy { it.visibleBounds.centerY() }.visibleBounds
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun closeSheet() {
        val label = context.getString(R.string.close_sheet)
        val close = device.wait(Until.findObject(By.desc(label)), 20_000)
        assertNotNull("Close sheet button missing", close)
        close!!.click()
        assertTrue(device.wait(Until.gone(By.desc(label)), 20_000))
    }

    private fun capture(name: String) {
        SystemClock.sleep(250)
        assertTrue(device.takeScreenshot(File(context.cacheDir, "theme-$name.png")))
    }
}
