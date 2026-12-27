package app.schoolflow

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.DigitalAiAssistantScreen
import app.schoolflow.digital.DigitalAiRunState
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentResult
import app.schoolflow.digital.DigitalExecutionMode
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionAiStatus
import app.schoolflow.digital.DigitalQuestionAnalysis
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.ui.SchoolTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class Release2310InstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun topBarExposesDistinctMinimizeAndCloseButtonsAndShowsOneQuestionReviewCopy() {
        var minimized = 0
        var closed = 0
        val qs = listOf(
            DigitalQuestion(id = "q1", index = 0, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "1+1"),
            DigitalQuestion(id = "q2", index = 1, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "2+2")
        )
        val assignment = DigitalAssignment(
            id = "a-2310", homeworkId = "hw-2310", materialExternalId = "m-2310",
            subjectId = "en", subjectName = "Английский язык", title = "Conditionals 2, 3",
            sourceKind = DigitalSourceKind.MESH_LIVE, questions = qs
        )
        val result = DigitalAssignmentResult(
            assignmentId = "a-2310",
            analyses = listOf(
                DigitalQuestionAnalysis(
                    "q1", 0, DigitalQuestionType.NUMERIC_INPUT, "2", DigitalAnswer.Numeric("2"),
                    "ok", "ok", true, false, status = DigitalQuestionAiStatus.COMPLETED
                ),
                DigitalQuestionAnalysis(
                    "q2", 1, DigitalQuestionType.NUMERIC_INPUT, "4", DigitalAnswer.Numeric("4"),
                    "Проверьте форму", "Расхождение", true, true, uncertaintyReason = "Проверьте форму",
                    status = DigitalQuestionAiStatus.NEEDS_REVIEW
                )
            )
        )
        val state = DigitalAiRunState.fromSnapshot(qs, result)

        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DigitalAiAssistantScreen(
                    assignment = assignment,
                    result = result,
                    runState = state,
                    activeMode = DigitalExecutionMode.AI_FULL_REVIEW,
                    notice = null,
                    onDismissNotice = {},
                    onSwitchMode = {},
                    onStartOrRetryAll = {},
                    onRetryProblemQuestions = {},
                    onStop = {},
                    onRetryQuestion = {},
                    onEditAnswer = { _, _, _ -> },
                    onApplyDrafts = {},
                    onReturnToSolo = {},
                    onOpenQuestion = {},
                    onConfirmSubmit = {},
                    onMinimize = { minimized++ },
                    back = { closed++ }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Необходима проверка одного вопроса").assertIsDisplayed()
        composeRule.onNodeWithText("Все ответы готовы").assertDoesNotExist()
        composeRule.onNodeWithText("маппинг", substring = true, ignoreCase = true).assertDoesNotExist()

        composeRule.onNodeWithContentDescription("Свернуть").assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription("Закрыть").assertIsDisplayed().performClick()
        assertEquals(1, minimized)
        assertEquals(1, closed)
    }
}
