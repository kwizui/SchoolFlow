package app.schoolflow

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.diary.ConnectionNotice
import app.schoolflow.digital.DelayedSubmitSheet
import app.schoolflow.digital.DigitalAiAssistantScreen
import app.schoolflow.digital.DigitalAiRunState
import app.schoolflow.digital.DigitalAiStage
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.DigitalAssignmentResult
import app.schoolflow.digital.DigitalExecutionMode
import app.schoolflow.digital.DigitalQuestionAnalysis
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.ui.MeshConnectionBanner
import app.schoolflow.ui.SchoolTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class Release237InstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun delayedSubmitSheetDisplaysExactCopyAndActions() {
        var setDelayResult: Int? = null
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DelayedSubmitSheet(
                    initialDurationSeconds = 95,
                    onSetDelay = { setDelayResult = it },
                    onWithoutDelay = {},
                    dismiss = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Установить отлегу?").assertIsDisplayed()
        composeRule.onNodeWithText("Минуты").assertIsDisplayed()
        composeRule.onNodeWithText("Секунды").assertIsDisplayed()
        composeRule.onNodeWithText("01").assertIsDisplayed()
        composeRule.onNodeWithText("35").assertIsDisplayed()
        composeRule.onNodeWithText("Без отлеги").assertIsDisplayed()
        composeRule.onNodeWithText("Установить отлегу").assertIsDisplayed().performClick()
        composeRule.waitUntil(3_000) { setDelayResult != null }
        assertEquals(95, setDelayResult)
    }

    @Test
    fun aiScreenCountdownShowsRemainingTimeAndAllowsCancel() {
        val assignment = DigitalAssignment(
            id = "cdz:237", homeworkId = "hw-1", materialExternalId = "m-1",
            subjectId = "s-1", subjectName = "Алгебра", title = "ЦДЗ: Уравнения",
            sourceKind = DigitalSourceKind.MESH_LIVE, isGraded = true,
            questions = DigitalAssignmentMapper.demoPracticeQuestions("cdz:237", "Уравнения").take(1)
        )
        val result = DigitalAssignmentResult(
            assignmentId = "cdz:237",
            analyses = listOf(
                DigitalQuestionAnalysis(
                    questionId = assignment.questions.first().id,
                    questionIndex = 0,
                    detectedType = DigitalQuestionType.NUMERIC_INPUT,
                    proposedAnswerText = "42",
                    proposedAnswer = DigitalAnswer.Numeric("42"),
                    explanation = "Решим уравнение по шагам.",
                    recheckSummary = "HTTP 200 JSON internal",
                    formatValid = true,
                    needsReview = false
                )
            )
        )
        var cancelled = false
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DigitalAiAssistantScreen(
                    assignment = assignment,
                    result = result,
                    runState = DigitalAiRunState(stage = DigitalAiStage.REVIEW_AND_CONFIRM, processedCount = 1, totalCount = 1),
                    activeMode = DigitalExecutionMode.AI_FULL_REVIEW,
                    notice = null,
                    onDismissNotice = {},
                    onSwitchMode = {},
                    onStartOrRetryAll = {},
                    onStop = {},
                    onRetryQuestion = {},
                    onEditAnswer = { _, _, _ -> },
                    onApplyDrafts = {},
                    onReturnToSolo = {},
                    onOpenQuestion = {},
                    onConfirmSubmit = {},
                    back = {},
                    delayedSubmitDurationSeconds = 120,
                    delayedSubmitReadyAtEpochMs = System.currentTimeMillis() + 120_000L,
                    onCancelDelayTimer = { cancelled = true }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Готово к отправке через").assertIsDisplayed()
        composeRule.onNodeWithText("1. Анализ задания").assertIsDisplayed()
        composeRule.onNodeWithText("5. Решение готово").assertIsDisplayed()
        composeRule.onNodeWithText("HTTP", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("JSON", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Через ", substring = true).assertIsNotEnabled()
        composeRule.onNodeWithText("Отменить таймер").performClick()
        assertTrue(cancelled)
    }

    @Test
    fun vpnBannerRendersExactCopyOnPureBlack() {
        val notice = ConnectionNotice(
            title = "Рекомендуем отключить VPN",
            text = "VPN может влиять на стабильность подключения к МЭШ. При возникновении проблем попробуйте временно отключить его, если это безопасно.",
            vpnRelated = true
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    MeshConnectionBanner(notice = notice, animations = false, dismiss = {})
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Рекомендуем отключить VPN").assertIsDisplayed()
        composeRule.onNodeWithText("VPN может влиять на стабильность подключения к МЭШ", substring = true).assertIsDisplayed()
    }
}
