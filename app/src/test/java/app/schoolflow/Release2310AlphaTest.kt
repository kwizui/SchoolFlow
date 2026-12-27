package app.schoolflow

import app.schoolflow.ai.AiChatRequest
import app.schoolflow.ai.ReasoningLevel
import app.schoolflow.digital.DigitalAiRunState
import app.schoolflow.digital.DigitalAiStage
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentAiAssistant
import app.schoolflow.digital.DigitalAssignmentResult
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionAiStatus
import app.schoolflow.digital.DigitalQuestionAnalysis
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class Release2310AlphaTest {

    @Test
    fun versionMatches2310Alpha() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun matchingPassesFullStructuredPairsToRecheckAndUsesMaxHighReasoning() = runBlocking {
        val requests = mutableListOf<AiChatRequest>()
        var verifyCalled = false
        val assistant = DigitalAssignmentAiAssistant(
            aiPreferences = null,
            streamRunner = { req ->
                requests += req
                if (req.taskKind == "cdz_recheck") {
                    Result.success("""{"agrees":true,"summary":"Обе пары проверены и согласуются.","issue":""}""")
                } else {
                    Result.success(
                        """{"answerText":"Third Conditional и Second Conditional","matching":{"src1":"dst1","src2":"dst2"},"explanation":"If I had known — Third Conditional.","ambiguous":false,"uncertaintyReason":""}"""
                    )
                }
            },
            serverVerifier = { payload ->
                verifyCalled = true
                assertTrue(payload.toString().contains("src1"))
                buildJsonObject {
                    put("ok", true)
                    put("formatValid", true)
                    put("needsReview", false)
                    put("issues", buildJsonArray {})
                }
            },
            retryDelayMs = {}
        )
        val q = DigitalQuestion(
            id = "qm",
            index = 0,
            type = DigitalQuestionType.MATCHING,
            prompt = "Сопоставьте тип условия и пример:",
            matchingSources = listOf(
                DigitalQuestionOption("src1", "Third Conditional"),
                DigitalQuestionOption("src2", "Second Conditional")
            ),
            matchingTargets = listOf(
                DigitalQuestionOption("dst1", "If I had known"),
                DigitalQuestionOption("dst2", "If I knew")
            )
        )
        val assignment = DigitalAssignment(
            id = "a-m", homeworkId = "hw-m", materialExternalId = "m1",
            subjectId = "en", subjectName = "Английский язык", title = "Conditionals",
            sourceKind = DigitalSourceKind.MESH_LIVE, questions = listOf(q)
        )
        val res = assistant.analyzeAssignment(assignment) { }.getOrThrow()
        assertEquals(DigitalQuestionAiStatus.COMPLETED, res.analyses.single().resolvedStatus())
        assertTrue(verifyCalled)

        val solveReq = requests.first { it.taskKind == "cdz_solve" }
        val recheckReq = requests.first { it.taskKind == "cdz_recheck" }
        assertEquals(ReasoningLevel.HIGH, solveReq.reasoningLevel)
        assertEquals("high", solveReq.reasoningLevel.flashLiteWireValue)
        assertEquals(8192, solveReq.maxOutputTokens)
        assertEquals(ReasoningLevel.HIGH, recheckReq.reasoningLevel)
        assertEquals("high", recheckReq.reasoningLevel.flashLiteWireValue)
        assertTrue("Recheck must receive structured <selected_answer>", recheckReq.messages.first().content.contains("<selected_answer>"))
        assertTrue("Recheck must contain mapped left->right pair", recheckReq.messages.first().content.contains("src1") && recheckReq.messages.first().content.contains("dst1"))
    }

    @Test
    fun proseOnlyExplanationWithoutStructureIsRejectedBeforeRecheckAndNoJargonLeaks() = runBlocking {
        var recheckCalled = false
        val assistant = DigitalAssignmentAiAssistant(
            aiPreferences = null,
            streamRunner = { req ->
                if (req.taskKind == "cdz_recheck") recheckCalled = true
                Result.success("""{"answerText":"Third Conditional","explanation":"Это Third Conditional для нереального прошлого.","ambiguous":false}""")
            },
            serverVerifier = null,
            retryDelayMs = {}
        )
        val q = DigitalQuestion(
            id = "qm2",
            index = 0,
            type = DigitalQuestionType.MATCHING,
            prompt = "Сопоставьте:",
            matchingSources = listOf(DigitalQuestionOption("l1", "A")),
            matchingTargets = listOf(DigitalQuestionOption("r1", "B"))
        )
        val assignment = DigitalAssignment(
            id = "a-m2", homeworkId = "hw-m2", materialExternalId = "m2",
            subjectId = "en", subjectName = "Английский язык", title = "Conditionals",
            sourceKind = DigitalSourceKind.MESH_LIVE, questions = listOf(q)
        )
        val out = assistant.analyzeAssignment(assignment) { }.getOrThrow().analyses.single()
        assertFalse("Prose-only output must never invoke recheck on empty mapping", recheckCalled)
        assertEquals(DigitalQuestionAiStatus.FAILED, out.resolvedStatus())
        assertEquals(DigitalAnswer.Empty, out.proposedAnswer)
        assertFalse(out.uncertaintyReason.orEmpty().contains("маппинг", ignoreCase = true))
        assertFalse(out.uncertaintyReason.orEmpty().contains("идентификатор", ignoreCase = true))
    }

    @Test
    fun transientErrorsRetryWithBackoffWhile429AndOfflineDoNotLoop() = runBlocking {
        var transientCalls = 0
        val assistantOk = DigitalAssignmentAiAssistant(
            aiPreferences = null,
            streamRunner = { req ->
                if (req.taskKind == "cdz_solve") {
                    transientCalls++
                    if (transientCalls < 3) return@DigitalAssignmentAiAssistant Result.failure(IOException("Сервис ИИ временно перегружен."))
                    Result.success("""{"answerText":"4","explanation":"2+2=4","ambiguous":false}""")
                } else {
                    Result.success("""{"agrees":true,"summary":"Верно","issue":""}""")
                }
            },
            serverVerifier = null,
            retryDelayMs = {}
        )
        val q = DigitalQuestion(id = "qn", index = 0, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "2+2?")
        val a = DigitalAssignment(
            id = "a-r", homeworkId = "hw-r", materialExternalId = "mr",
            subjectId = "m", subjectName = "Математика", title = "Retry",
            sourceKind = DigitalSourceKind.MESH_LIVE, questions = listOf(q)
        )
        val okRes = assistantOk.analyzeAssignment(a) { }.getOrThrow().analyses.single()
        assertEquals(3, transientCalls)
        assertEquals(DigitalQuestionAiStatus.COMPLETED, okRes.resolvedStatus())

        var quotaCalls = 0
        val assistantQuota = DigitalAssignmentAiAssistant(
            aiPreferences = null,
            streamRunner = {
                quotaCalls++
                Result.failure(IOException("Лимит запросов временно исчерпан (429)."))
            },
            serverVerifier = null,
            retryDelayMs = {}
        )
        val qRes = assistantQuota.analyzeAssignment(a) { }.getOrThrow().analyses.single()
        assertEquals(1, quotaCalls)
        assertEquals(DigitalQuestionAiStatus.FAILED, qRes.resolvedStatus())
    }

    @Test
    fun statusBannerTextReflectsRealProcessingReviewAndCompletion() {
        val qs = listOf(
            DigitalQuestion(id = "q1", index = 0, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "1+1"),
            DigitalQuestion(id = "q2", index = 1, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "2+2")
        )
        val running = DigitalAiRunState(
            stage = DigitalAiStage.FORMING_SOLUTIONS,
            totalCount = 2,
            questionStatuses = mapOf("q1" to DigitalQuestionAiStatus.PROCESSING, "q2" to DigitalQuestionAiStatus.PENDING)
        )
        assertEquals("Идёт обработка задания", running.summaryBannerText(2))

        val checking = running.copy(stage = DigitalAiStage.CHECKING_ANSWERS)
        assertTrue(checking.summaryBannerText(2).startsWith("Проверка результатов"))

        val oneReview = DigitalAiRunState.fromSnapshot(
            qs,
            DigitalAssignmentResult(
                assignmentId = "a1",
                analyses = listOf(
                    DigitalQuestionAnalysis("q1", 0, DigitalQuestionType.NUMERIC_INPUT, "2", DigitalAnswer.Numeric("2"), "ok", "ok", true, false, status = DigitalQuestionAiStatus.COMPLETED),
                    DigitalQuestionAnalysis("q2", 1, DigitalQuestionType.NUMERIC_INPUT, "4", DigitalAnswer.Numeric("4"), "ok", "?", true, true, status = DigitalQuestionAiStatus.NEEDS_REVIEW)
                )
            )
        )
        assertFalse(oneReview.isAllCompletedAndValidated)
        assertEquals("Необходима проверка одного вопроса", oneReview.summaryBannerText(2))
    }
}
