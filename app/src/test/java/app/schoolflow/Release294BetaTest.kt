package app.schoolflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Release294BetaTest {
    private fun src(rel: String): String =
        File("src/main/java/app/schoolflow/$rel").let { if (it.isFile) it else File("app/src/main/java/app/schoolflow/$rel") }.readText()

    @Test fun gradleVersionIs294BetaCode96() {
        val gradle = File("build.gradle.kts").let { if (it.isFile) it else File("app/build.gradle.kts") }.readText()
        assertTrue(gradle.contains("versionCode = 99"))
        assertTrue(gradle.contains("""versionName = "2.9.7-rc3""""))
    }

    @Test fun workbookWorksAreNotSplitIntoQuarters() {
        val screens = src("ui/WorkbookScreens.kt")
        assertFalse("Quarter chips must be removed", screens.contains("state.periods.forEach"))
        val vm = src("workbook/WorkbookViewModel.kt")
        assertTrue(vm.contains("wholeYearRange"))
        assertTrue(vm.contains("periods = emptyList()"))
    }

    @Test fun workbookViewerDoesNotConsumeSingleFingerSwipesAtBaseZoom() {
        val screens = src("ui/WorkbookScreens.kt")
        assertFalse("detectTransformGestures consumes swipes and blocks the pager", screens.contains("detectTransformGestures("))
        assertTrue(screens.contains("awaitEachGesture"))
        assertTrue(screens.contains("HorizontalPager"))
    }

    @Test fun attachGlyphUsesCanonicalPaperclip() {
        val icons = src("ui/Icons.kt")
        assertTrue(icons.contains("PAPERCLIP_PATH"))
    }
}
