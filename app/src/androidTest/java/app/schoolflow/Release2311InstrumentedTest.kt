package app.schoolflow

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.ui.MinimizedDigitalSessionBanner
import app.schoolflow.ui.SchoolTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class Release2311InstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun minimizedSessionBannerShowsTitleStatusCountTimerAndResumes() {
        var resumed = 0
        val qs = (0 until 10).map {
            DigitalQuestion(id = "q$it", index = it, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "Q$it")
        }
        val session = DigitalAssignmentSession(
            assignmentId = "a-min",
            ownerKey = "ownerA",
            cachedAssignment = DigitalAssignment(
                id = "a-min", homeworkId = "hw-min", materialExternalId = "m-min",
                subjectId = "en", subjectName = "Английский язык", title = "Conditionals 2, 3",
                sourceKind = DigitalSourceKind.MESH_LIVE, questions = qs
            ),
            sessionActive = true,
            isMinimized = true,
            sessionStatusText = "Идёт обработка",
            activeRunProcessedCount = 7,
            activeRunQuestionCount = 10,
            activeRunRunning = true,
            delayedSubmitDurationSeconds = 120,
            delayedSubmitReadyAtEpochMs = System.currentTimeMillis() + 95_000L
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                MinimizedDigitalSessionBanner(
                    session = session,
                    onResume = { resumed++ }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Conditionals 2, 3").assertIsDisplayed()
        composeRule.onNodeWithText("Идёт обработка · 7 из 10", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Вернуться").assertIsDisplayed().performClick()
        assertEquals(1, resumed)
    }
}
