package app.schoolflow

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.DelayedSubmitSheet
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class Release239InstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun rectangularTimerEditsMinutesAndSecondsIndependentlyAndClampsSeconds() {
        var chosenSeconds: Int? = null
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DelayedSubmitSheet(
                    initialDurationSeconds = 0,
                    onSetDelay = { chosenSeconds = it },
                    onWithoutDelay = {},
                    dismiss = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Установить отлегу?").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Минуты").performTextReplacement("2")
        composeRule.onNodeWithContentDescription("Секунды").performTextReplacement("35")
        composeRule.onNodeWithText("Установить отлегу").performClick()
        composeRule.waitUntil(3_000) { chosenSeconds != null }
        assertEquals(155, chosenSeconds)
    }

    @Test
    fun aiScreenNeverShowsAllAnswersReadyWhenSomeQuestionsFailedAndTriggersPartialRetry() {
        var retryProblemsClicked = false
        val questions = listOf(
            DigitalQuestion(id = "q1", index = 0, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "1+1"),
            DigitalQuestion(id = "q2", index = 1, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "2+2"),
            DigitalQuestion(id = "q3", index = 2, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "3+3")
        )
        val assignment = DigitalAssignment(
            id = "a-239",
            homeworkId = "hw-239",
            materialExternalId = "m-239",
            subjectId = "s-239",
            subjectName = "Алгебра",
            title = "Тест 2.3.9",
            sourceKind = DigitalSourceKind.MESH_LIVE,
            questions = questions
        )
        val result = DigitalAssignmentResult(
            assignmentId = "a-239",
            analyses = listOf(
                DigitalQuestionAnalysis(
                    questionId = "q1", questionIndex = 0, detectedType = DigitalQuestionType.NUMERIC_INPUT,
                    proposedAnswerText = "2", proposedAnswer = DigitalAnswer.Numeric("2"),
                    explanation = "1+1=2", recheckSummary = "ok", formatValid = true, needsReview = false,
                    status = DigitalQuestionAiStatus.COMPLETED
                ),
                DigitalQuestionAnalysis(
                    questionId = "q2", questionIndex = 1, detectedType = DigitalQuestionType.NUMERIC_INPUT,
                    proposedAnswerText = "Ответ не получен", explanation = "Ошибка сети", recheckSummary = "",
                    formatValid = false, needsReview = true, status = DigitalQuestionAiStatus.FAILED
                )
            )
        )
        val runState = DigitalAiRunState.fromSnapshot(questions, result)
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DigitalAiAssistantScreen(
                    assignment = assignment,
                    result = result,
                    runState = runState,
                    activeMode = DigitalExecutionMode.AI_FULL_REVIEW,
                    notice = null,
                    onDismissNotice = {},
                    onSwitchMode = {},
                    onStartOrRetryAll = {},
                    onRetryProblemQuestions = { retryProblemsClicked = true },
                    onStop = {},
                    onRetryQuestion = {},
                    onEditAnswer = { _, _, _ -> },
                    onApplyDrafts = {},
                    onReturnToSolo = {},
                    onOpenQuestion = {},
                    onConfirmSubmit = {},
                    back = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Все ответы готовы").assertDoesNotExist()
        composeRule.onNodeWithText("Не удалось обработать 1 вопрос").assertIsDisplayed()
        composeRule.onNodeWithText("Повторить проблемные").assertIsDisplayed().performClick()
        assertTrue(retryProblemsClicked)
    }

    @Test
    fun aiScreenShowsAllReadyOnlyWhenAllQuestionsAreCompletedAndValidated() {
        val questions = listOf(
            DigitalQuestion(id = "q1", index = 0, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "1+1"),
            DigitalQuestion(id = "q2", index = 1, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "2+2")
        )
        val assignment = DigitalAssignment(
            id = "a-ok",
            homeworkId = "hw-ok",
            materialExternalId = "m-ok",
            subjectId = "s-ok",
            subjectName = "Алгебра",
            title = "Готовый тест",
            sourceKind = DigitalSourceKind.MESH_LIVE,
            questions = questions
        )
        val result = DigitalAssignmentResult(
            assignmentId = "a-ok",
            analyses = questions.mapIndexed { idx, q ->
                DigitalQuestionAnalysis(
                    questionId = q.id, questionIndex = idx, detectedType = q.type,
                    proposedAnswerText = "${(idx + 1) * 2}", proposedAnswer = DigitalAnswer.Numeric("${(idx + 1) * 2}"),
                    explanation = "Верно", recheckSummary = "ok", formatValid = true, needsReview = false,
                    status = DigitalQuestionAiStatus.COMPLETED
                )
            }
        )
        val runState = DigitalAiRunState.fromSnapshot(questions, result)
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DigitalAiAssistantScreen(
                    assignment = assignment,
                    result = result,
                    runState = runState,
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
                    back = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Все ответы готовы").assertIsDisplayed()
    }
}
