package app.schoolflow

import app.schoolflow.ai.AiChatInputMessage
import app.schoolflow.ai.AiChatRequest
import app.schoolflow.ai.AiMode
import app.schoolflow.ai.AiProviderType
import app.schoolflow.ai.AiStreamEvent
import app.schoolflow.ai.DirectGeminiApiClient
import app.schoolflow.ai.GeminiApiKeyManager
import app.schoolflow.ai.GeminiApiKeySource
import app.schoolflow.ai.GeminiProvider
import app.schoolflow.ai.ModelRegistry
import app.schoolflow.ai.ReasoningLevel
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.DefaultDigitalAssignmentDataSource
import app.schoolflow.digital.DelayedSubmitTimer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalContentBlock
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.MeshCdzParser
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class Release238AlphaTest {
    @Test
    fun versionMetadataMatches238Alpha() {
        val expectedVersion = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expectedVersion, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun matchingParserNeverDuplicatesLeftColumnIntoRightColumnWhenSourceTagsMissing() {
        val raw = """
            {
              "challenge_attempt_id": 700,
              "challenge_test_groups": [{
                "test_group_num": 1,
                "challenge_tasks": [{
                  "id": 9101,
                  "task_order": 1,
                  "question_elements": [{"type": "content/text", "text": "Установите соответствие"}],
                  "answer": {
                    "type": "answer/match",
                    "options": [
                      {"id": "l1", "text": "Сила"},
                      {"id": "l2", "text": "Масса"},
                      {"id": "r1", "text": "кг"},
                      {"id": "r2", "text": "Н"}
                    ]
                  }
                }]
              }]
            }
        """.trimIndent()
        val parsed = MeshCdzParser.parseAttemptTasks(Json.parseToJsonElement(raw).jsonObject)
        assertEquals(1, parsed.size)
        val q = parsed.first()
        assertEquals(DigitalQuestionType.MATCHING, q.type)
        assertEquals(listOf("l1", "l2"), q.matchingSources.map { it.id })
        assertEquals(listOf("r1", "r2"), q.matchingTargets.map { it.id })
    }

    @Test
    fun independentMinuteSecondPartsDoNotInterfere() {
        assertEquals("05", DelayedSubmitTimer.padTwoDigits("5"))
        assertEquals("00", DelayedSubmitTimer.padTwoDigits(""))
        assertEquals("03", DelayedSubmitTimer.durationSecondsToMinutesPart(187))
        assertEquals("07", DelayedSubmitTimer.durationSecondsToSecondsPart(187))
        assertFalse(DelayedSubmitTimer.isSecondsOutOfRange("59"))
        assertFalse(DelayedSubmitTimer.isSecondsOutOfRange(""))
        assertTrue(DelayedSubmitTimer.isSecondsOutOfRange("60"))
        assertEquals(187, DelayedSubmitTimer.partsToDurationSeconds("3", "7"))
        assertEquals(119, DelayedSubmitTimer.partsToDurationSeconds("1", "99"))
        assertEquals("12", DelayedSubmitTimer.normalizePart("12a34", 2))
    }

    @Test
    fun digitalAssignmentMapperTracksHonestAvailabilityStates() {
        val hw = HomeworkEntity(
            id = "hw-1", subjectId = "s-1", text = "ЦДЗ", title = "ЦДЗ",
            dueDay = 20_500L, done = false
        )
        val cdzMat = StudyMaterialEntity(
            id = "m-1", accountId = "acc-1", ownerKey = "u1", homeworkId = "hw-1", subjectId = "s-1",
            subjectName = "Физика", externalId = "ext-1", title = "ЦДЗ: Сила",
            materialType = StudyMaterialType.CDZ.name, status = "",
            url = "https://uchebnik.mos.ru/exam/challenge/777"
        )
        val unverified = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(cdzMat), null)
        assertNotNull(unverified)
        assertEquals(DigitalAvailabilityState.UNVERIFIED, unverified!!.availabilityState)
        assertFalse(unverified.isNativeAvailable)

        val emptySession = DigitalAssignmentSession(
            assignmentId = unverified.assignmentId,
            ownerKey = "u1",
            lastAvailabilityState = DigitalAvailabilityState.EMPTY
        )
        val emptySummary = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(cdzMat), emptySession)
        assertEquals(DigitalAvailabilityState.EMPTY, emptySummary!!.availabilityState)
        assertFalse(emptySummary.isNativeAvailable)

        val transientSession = DigitalAssignmentSession(
            assignmentId = unverified.assignmentId,
            ownerKey = "u1",
            lastAvailabilityState = DigitalAvailabilityState.TRANSIENT_ERROR
        )
        val transientSummary = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(cdzMat), transientSession)
        assertEquals(DigitalAvailabilityState.TRANSIENT_ERROR, transientSummary!!.availabilityState)

        val confirmedSession = DigitalAssignmentSession(
            assignmentId = unverified.assignmentId,
            ownerKey = "u1",
            cachedAssignment = DigitalAssignment(
                id = unverified.assignmentId, homeworkId = "hw-1", materialExternalId = "ext-1",
                subjectId = "s-1", subjectName = "Физика", title = "ЦДЗ: Сила",
                sourceKind = DigitalSourceKind.MESH_LIVE,
                questions = listOf(
                    DigitalQuestion(
                        id = "q1", index = 0, type = DigitalQuestionType.NUMERIC_INPUT,
                        prompt = "Найдите силу", blocks = listOf(DigitalContentBlock.ImageBlock("https://uchebnik.mos.ru/img.png"))
                    )
                )
            )
        )
        val confirmed = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(cdzMat), confirmedSession)
        assertEquals(DigitalAvailabilityState.CONFIRMED, confirmed!!.availabilityState)
        assertTrue(confirmed.isNativeAvailable)
        assertEquals(1, confirmed.validatedQuestionCount)

        val unsupportedSession = DigitalAssignmentSession(
            assignmentId = unverified.assignmentId,
            ownerKey = "u1",
            cachedAssignment = confirmedSession.cachedAssignment!!.copy(
                questions = listOf(DigitalQuestion(id = "u1", index = 0, type = DigitalQuestionType.UNSUPPORTED, prompt = "Виджет"))
            )
        )
        val unsupported = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(cdzMat), unsupportedSession)
        assertEquals(DigitalAvailabilityState.UNSUPPORTED, unsupported!!.availabilityState)
        assertFalse(unsupported.isNativeAvailable)
    }

    @Test
    fun geminiProviderPassesRejectedTokenOn401Refresh() = runBlocking {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seenAuth = mutableListOf<String>()
        val count = AtomicInteger(0)
        srv.createContext("/") { ex ->
            seenAuth += ex.requestHeaders.getFirst("Authorization").orEmpty()
            ex.requestBody.readBytes()
            if (count.incrementAndGet() == 1) {
                val body = """{"error":{"code":401,"message":"expired"}}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(401, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"OK\"}]},\"finishReason\":\"STOP\"}]}\n\n".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        srv.start()
        try {
            val base = "http://127.0.0.1:${srv.address.port}"
            val keyMgr = GeminiApiKeyManager(object : GeminiApiKeySource {
                override fun loadConfiguredKeys(): List<String> = listOf("", "", "")
            })
            val direct = DirectGeminiApiClient(keyMgr, OkHttpClient()).apply {
                apiBaseUrl = base
                retryDelayHandler = {}
            }
            var capturedRejected: String? = null
            val provider = GeminiProvider(
                directClient = direct,
                cloudClient = null,
                gatewayTokenLookup = { "stale-jwt" },
                backendUrlLookup = { base },
                forceRefreshLookup = { rejected ->
                    capturedRejected = rejected
                    "fresh-jwt"
                }
            )
            val events = provider.streamChat(
                AiChatRequest(
                    mode = AiMode.CLOUD,
                    provider = AiProviderType.GEMINI,
                    profileId = "google_gemini_3_5_flash_lite",
                    profileDisplayName = "School Flow AI",
                    modelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                    nativeApiModelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                    systemPrompt = "sys",
                    messages = listOf(AiChatInputMessage("user", "test")),
                    reasoningLevel = ReasoningLevel.LOW,
                    temperature = 0.2f,
                    topP = 0.9f,
                    maxOutputTokens = 256,
                    requestId = "req-238"
                )
            ).toList()
            assertEquals("stale-jwt", capturedRejected)
            assertTrue(events.any { it is AiStreamEvent.Done && it.fullText == "OK" })
            assertEquals(listOf("Bearer stale-jwt", "Bearer fresh-jwt"), seenAuth)
        } finally {
            srv.stop(0)
        }
    }

    @Test
    fun repositoryPersistsAvailabilityStateAcrossRestart() = runBlocking {
        val dir = Files.createTempDirectory("sf_238_avail").toFile()
        try {
            val r1 = DigitalAssignmentRepository(dir, DefaultDigitalAssignmentDataSource())
            r1.updateAvailability("u1", "cdz:1", DigitalAvailabilityState.EMPTY)
            val r2 = DigitalAssignmentRepository(dir, DefaultDigitalAssignmentDataSource())
            r2.ensureLoaded("u1")
            assertEquals(DigitalAvailabilityState.EMPTY, r2.sessions.value["cdz:1"]?.lastAvailabilityState)
        } finally {
            dir.deleteRecursively()
        }
    }
}
