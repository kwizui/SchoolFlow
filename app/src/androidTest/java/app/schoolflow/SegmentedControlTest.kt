package app.schoolflow

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.data.AppConfig
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.SegmentLabel
import app.schoolflow.ui.UnifiedSlidingSegmentedControl
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SegmentedControlTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fill = Color(0xFF172744)

    @Test
    fun singleIndicatorMovesAcrossThreeOptionsWithoutFading() {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity {
                it.setContent {
                    SchoolTheme(AppConfig()) {
                        var selected by remember { mutableStateOf("Чаты") }
                        UnifiedSlidingSegmentedControl(
                            listOf("Чаты", "Друзья", "Запросы"), selected, { option -> selected = option },
                            modifier = Modifier.width(300.dp).testTag("test_segments")
                        ) { label, _ -> SegmentLabel(label) }
                    }
                }
            }

            val first = horizontalFill()
            compose.mainClock.autoAdvance = false
            compose.onNodeWithText("Запросы").performClick()
            compose.mainClock.advanceTimeBy(120)
            compose.onNodeWithText("Запросы").assertIsSelected()
            val moving = horizontalFill()
            compose.mainClock.advanceTimeBy(260)
            val final = horizontalFill()

            assertTrue(first.first < moving.first && moving.first < final.first)
            assertTrue(first.last < moving.last && moving.last < final.last)
            assertTrue(kotlin.math.abs(first.count() - moving.count()) <= 2)
            assertTrue(kotlin.math.abs(moving.count() - final.count()) <= 2)
            compose.onNodeWithText("Чаты").assertIsNotSelected()
        }
    }

    @Test
    fun scrollableAndVerticalControlsHonorSelectionAndDisabledOptions() {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity {
                it.setContent {
                    SchoolTheme(AppConfig()) {
                        var horizontal by remember { mutableStateOf("Регистрация") }
                        var vertical by remember { mutableStateOf("Auto") }
                        Column {
                            UnifiedSlidingSegmentedControl(
                                listOf("Регистрация", "Вход", "Отключено"), horizontal, { horizontal = it },
                                modifier = Modifier.width(160.dp), minSegmentWidth = 100.dp,
                                segmentEnabled = { it != "Отключено" }
                            ) { label, _ -> SegmentLabel(label) }
                            UnifiedSlidingSegmentedControl(
                                listOf("Auto", "Локальные", "Модели"), vertical, { vertical = it }, vertical = true
                            ) { label, _ -> SegmentLabel(label) }
                        }
                    }
                }
            }
            compose.onNodeWithText("Вход").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithText("Отключено").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("Модели").performClick().assertIsSelected()
            compose.onNodeWithText("Auto").assertIsNotSelected()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    private fun horizontalFill(): IntRange {
        val image = compose.onNodeWithTag("test_segments").captureToImage()
        val pixels = image.toPixelMap()
        val y = image.height * 3 / 4
        val blue = (0 until image.width).filter { x -> pixels[x, y] == fill }
        assertTrue("The indicator must use an opaque blue fill", blue.isNotEmpty())
        assertEquals(blue.last() - blue.first() + 1, blue.size)
        val inactive = if (blue.first() > image.width / 3) image.width / 6 else image.width * 5 / 6
        assertEquals(Color.Black, pixels[inactive, y])
        return blue.first()..blue.last()
    }
}
