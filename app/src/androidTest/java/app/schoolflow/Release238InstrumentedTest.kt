package app.schoolflow

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.ai.AiPreferences
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.DelayedSubmitSheet
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentAiAssistant
import app.schoolflow.digital.DigitalContentBlock
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.ui.SchoolTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class Release238InstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun delaySheetAllowsIndependentMinutesAndSecondsEditing() {
        var chosen: Int? = null
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DelayedSubmitSheet(
                    initialDurationSeconds = 0,
                    onSetDelay = { chosen = it },
                    onWithoutDelay = {},
                    dismiss = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Минуты").assertIsDisplayed()
        composeRule.onNodeWithText("Секунды").assertIsDisplayed()

        // Edit ONLY minutes to 3 — seconds stays 00
        composeRule.onNodeWithContentDescription("Минуты").performTextReplacement("3")
        composeRule.onNodeWithContentDescription("Секунды").performTextReplacement("45")
        composeRule.onNodeWithText("Установить отлегу").performClick()
        composeRule.waitUntil(3_000) { chosen != null }
        assertEquals(225, chosen)
    }

    @Test
    fun incomingCallShowsAcceptAndDeclineActions() {
        var acceptedId: String? = null
        val call = VoiceCall(
            id = "c-in", conversationId = "conv2", outgoing = false,
            peer = BriefSocialUser(userId = "u3", username = "anna", displayName = "Анна"),
            state = CallState.RINGING, relayOnly = false,
            expiresAt = System.currentTimeMillis() + 30_000L,
            serverNow = System.currentTimeMillis()
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                VoiceCallContent(
                    state = CallUiState(call = call),
                    entryNotice = null,
                    avatar = null,
                    onToggleMic = {}, onToggleSpeaker = {}, onChooseRoute = {},
                    onRequestBluetooth = {},
                    onAccept = { acceptedId = it }, onEnd = {}, onClose = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Входящий звонок").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Отклонить звонок").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Принять звонок").performClick()
        assertEquals("c-in", acceptedId)
    }

    @Test
    fun matchingAndImageQuestionsPreserveFullContextAndSavePartialResults() = runBlocking {
        val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val q1 = DigitalQuestion(
            id = "q-match-1", index = 0, type = DigitalQuestionType.MATCHING,
            prompt = "Установите соответствие",
            blocks = listOf(DigitalContentBlock.ImageBlock("https://uchebnik.mos.ru/img/force.png")),
            options = listOf(
                DigitalQuestionOption("a", "Сила", isSource = true),
                DigitalQuestionOption("1", "Н")
            ),
            matchingSources = listOf(DigitalQuestionOption("a", "Сила", isSource = true)),
            matchingTargets = listOf(DigitalQuestionOption("1", "Н"))
        )
        val q2Incomplete = DigitalQuestion(
            id = "q-match-broken", index = 1, type = DigitalQuestionType.MATCHING,
            prompt = "Установите соответствие"
        )
        val seenPrompts = mutableListOf<String>()
        val seenImages = mutableListOf<List<String>>()
        var partialCount = 0
        val assistant = DigitalAssignmentAiAssistant(AiPreferences(ctx)) { req ->
            val msg = req.messages.first()
            seenPrompts += msg.content
            seenImages += msg.imagePaths
            if (req.systemPrompt.contains("проверяющий")) {
                Result.success("""{"agrees":true,"summary":"Верно","issue":""}""")
            } else {
                Result.success("""{"answerText":"a → 1","matching":{"[a]":["1"]},"explanation":"Сила измеряется в ньютонах.","ambiguous":false,"uncertaintyReason":""}""")
            }
        }
        val assignment = DigitalAssignment(
            id = "cdz:238", homeworkId = "hw-1", materialExternalId = "m-1",
            subjectId = "s-1", subjectName = "Физика", title = "ЦДЗ",
            sourceKind = DigitalSourceKind.MESH_LIVE,
            questions = listOf(q1, q2Incomplete)
        )
        val res = assistant.analyzeAssignment(
            assignment = assignment,
            onProgress = {},
            onQuestionResult = { partialCount++ },
            imageFileLoader = { "/tmp/fake-force.png" }
        ).getOrThrow()

        assertEquals(2, res.analyses.size)
        assertTrue(partialCount >= 2)
        // First question solved with normalized matching IDs and attached image path!
        assertEquals(DigitalAnswer.Matching(mapOf("a" to "1")), res.analyses[0].proposedAnswer)
        assertTrue(seenPrompts.first().contains("Левая колонка (source):"))
        assertFalse(seenPrompts.first().contains("Варианты / элементы:"))
        assertEquals(listOf("/tmp/fake-force.png"), seenImages.first())
        // Incomplete matching question flagged WITHOUT calling Gemini!
        assertFalse(res.analyses[1].formatValid)
        assertTrue(res.analyses[1].needsReview)
        assertEquals(2, seenPrompts.size) // only solve + recheck for q1
    }
}
