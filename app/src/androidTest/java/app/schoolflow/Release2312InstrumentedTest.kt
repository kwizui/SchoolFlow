package app.schoolflow

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.schoolflow.data.AppConfig
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalAssignmentSummary
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalBlankSlot
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionRenderer
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.TaskCard
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class Release2312InstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun taskCardShowsCompactContinueButtonForActiveSessionAndHidesWhenInactive() {
        var resumed = 0
        var opened = 0
        val hw = HomeworkEntity(id = "hw-2312", subjectId = "en", dueDay = 1L, text = "Условные предложения")
        val subj = SubjectEntity(id = "en", name = "Английский язык")
        val summary = DigitalAssignmentSummary(
            assignmentId = "a-2312",
            homeworkId = "hw-2312",
            title = "Conditionals 2, 3",
            subjectName = "Английский язык",
            dueEpochDay = 1L,
            sourceKind = DigitalSourceKind.MESH_LIVE,
            officialUrl = "",
            totalQuestions = 10,
            answeredQuestions = 7,
            officialCompleted = false,
            officialResultPercent = null,
            localCompleted = false,
            availabilityState = DigitalAvailabilityState.CONFIRMED,
            validatedQuestionCount = 10
        )
        val activeSession = DigitalAssignmentSession(
            assignmentId = "a-2312",
            ownerKey = "ownerA",
            cachedAssignment = DigitalAssignment(
                id = "a-2312", homeworkId = "hw-2312", materialExternalId = "m1",
                subjectId = "en", subjectName = "Английский язык", title = "Conditionals 2, 3",
                sourceKind = DigitalSourceKind.MESH_LIVE
            ),
            sessionActive = true,
            isMinimized = true,
            sessionStatusText = "Идёт обработка",
            activeRunProcessedCount = 7,
            activeRunQuestionCount = 10,
            activeRunRunning = true
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                TaskCard(
                    task = hw,
                    readOnly = false,
                    attachmentCount = 0,
                    subject = subj,
                    digitalSummaries = listOf(summary),
                    activeDigitalSessions = listOf(activeSession),
                    onOpenDigital = { opened++ },
                    onResumeDigitalSession = { resumed++ },
                    onOpen = {},
                    onToggleDone = {},
                    onToggleSubtask = {},
                    onPreviewPhoto = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Идёт обработка · 7/10").assertIsDisplayed()
        composeRule.onNodeWithText("Продолжить").assertIsDisplayed().performClick()
        assertEquals(1, resumed)
        assertEquals(0, opened)
    }

    @Test
    fun fillBlanksRendererShowsIntactInstructionAndSentenceWithVerb() {
        val q = DigitalQuestion(
            id = "mesh-task:8008",
            index = 7,
            type = DigitalQuestionType.FILL_BLANKS,
            prompt = "Put the verb in brackets into the right form (do not use contractions).",
            blankTemplate = "I {p1} (say) hello if I had noticed you.",
            blankTemplateReplacesPrompt = false,
            blankSlots = listOf(DigitalBlankSlot(id = "p1", textId = "sentence-8", position = 2))
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DigitalQuestionRenderer(
                    question = q,
                    answer = DigitalAnswer.Empty,
                    onAnswerChange = {},
                    onOpenOfficialUrl = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Put the verb in brackets into the right form (do not use contractions).").assertIsDisplayed()
        composeRule.onNodeWithText("I [ 1 ] (say) hello if I had noticed you.").assertIsDisplayed()
        composeRule.onNodeWithText("Pu[ 1 ]t", substring = true).assertDoesNotExist()
    }

    @Test
    fun taskCardHidesContinueButtonForInactiveSession() {
        val hw = HomeworkEntity(id = "hw-2312-i", subjectId = "en", dueDay = 1L, text = "Условные предложения")
        val subj = SubjectEntity(id = "en", name = "Английский язык")
        val summary = DigitalAssignmentSummary(
            assignmentId = "a-2312-i",
            homeworkId = "hw-2312-i",
            title = "Conditionals 2, 3",
            subjectName = "Английский язык",
            dueEpochDay = 1L,
            sourceKind = DigitalSourceKind.MESH_LIVE,
            officialUrl = "",
            totalQuestions = 10,
            answeredQuestions = 0,
            officialCompleted = false,
            officialResultPercent = null,
            localCompleted = false,
            availabilityState = DigitalAvailabilityState.CONFIRMED,
            validatedQuestionCount = 10
        )
        val inactiveSession = DigitalAssignmentSession(
            assignmentId = "a-2312-i",
            ownerKey = "ownerA",
            sessionActive = false,
            isMinimized = false
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                TaskCard(
                    task = hw,
                    readOnly = false,
                    attachmentCount = 0,
                    subject = subj,
                    digitalSummaries = listOf(summary),
                    activeDigitalSessions = listOf(inactiveSession),
                    onOpenDigital = {},
                    onResumeDigitalSession = {},
                    onOpen = {},
                    onToggleDone = {},
                    onToggleSubtask = {},
                    onPreviewPhoto = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Продолжить").assertDoesNotExist()
        composeRule.onNodeWithText("Пройти ЦДЗ").assertIsDisplayed()
    }
}
