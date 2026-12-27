package app.schoolflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.ai.AiChatRequest
import app.schoolflow.ai.AiPreferences
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.digital.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Release235InstrumentedTest {

    @Test
    fun cdzAssistantAlwaysSendsPublicProfileEvenWhenExperimentalProfileSelected() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AiPreferences(context)
        val prev = prefs.snapshot()
        try {
            prefs.update {
                it.copy(selectedCloudProfileId = "anthropic_claude_fable_5_2")
            }
            var captured: AiChatRequest? = null
            val assistant = DigitalAssignmentAiAssistant(prefs) { req ->
                captured = req
                Result.success("Пошаговая подсказка")
            }
            val q = DigitalQuestion(
                id = "q235", index = 0, type = DigitalQuestionType.TEXT_INPUT,
                prompt = "Реши уравнение 2x = 8"
            )
            val res = assistant.requestHint(
                subjectName = "Алгебра",
                question = q,
                action = HintAction.STEP_HINT,
                difficulty = HintDifficulty.STANDARD,
                userAnswer = DigitalAnswer.Empty
            )
            assertTrue(res.isSuccess)
            val req = requireNotNull(captured)
            assertEquals("google_gemini_3_5_flash_lite", req.profileId)
            assertFalse(req.isDeveloperPreview)
        } finally {
            prefs.update { prev }
        }
    }

    @Test
    fun voiceCallsRequireHttpsAndRejectPlainHttpDefaultServer() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as SchoolApp
        val base = app.sessionManager.baseUrl()
        if (base.startsWith("http://", ignoreCase = true)) {
            val res = app.sessionManager.authorizedJsonRequest("GET", "/v1/calls/current", requireHttps = true)
            assertTrue("Expected TLS error on HTTP server, got $res", res is CloudApiResult.Error)
            val err = res as CloudApiResult.Error
            assertEquals(426, err.httpCode)
            assertEquals("call_tls_required", err.code)
            assertTrue(err.message.contains("HTTPS", ignoreCase = true))
        }
    }
}
