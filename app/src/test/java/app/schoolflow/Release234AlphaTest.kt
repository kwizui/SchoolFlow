package app.schoolflow

import app.schoolflow.ai.*
import app.schoolflow.data.*
import app.schoolflow.diary.*
import app.schoolflow.digital.*
import app.schoolflow.domain.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Release234AlphaTest {

    private val meshAccount = DiaryAccountEntity(
        id = "mesh-234", providerId = DiaryProviderId.MESH.wireId,
        displayName = "Ученик", externalStudentId = "9001"
    )

    @Test
    fun versionMatchesAlpha234() {
        assertEquals(93, BuildConfig.VERSION_CODE)
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
    }

    @Test
    fun fullMeshSyncCompletelyReplacesLocalScheduleWithoutMixingAndRemovesStaleDays() {
        val localSubj = SubjectEntity(id = "loc-math", name = "Старая локальная математика")
        val localSatSubj = SubjectEntity(id = "loc-sat", name = "Локальная суббота")
        val localOvr = ScheduleOverrideEntity(id = "loc-ovr", epochDay = 20_500L, dayOff = true)
        val localData = SchoolData(
            subjects = listOf(localSubj, localSatSubj),
            overrides = listOf(localOvr),
            lessons = listOf(
                LessonEntity("loc-l1", localSubj.id, weekday = 1, position = 1, startMinute = 480, endMinute = 525),
                LessonEntity("loc-l2", localSatSubj.id, weekday = 6, position = 1, startMinute = 540, endMinute = 585),
                LessonEntity("loc-ovr-l", localSubj.id, weekday = 2, position = 1, startMinute = 500, endMinute = 545, overrideId = localOvr.id)
            ),
            config = AppConfig(studyDays = setOf(1, 2, 3, 4, 5, 6)),
            scheduleSource = ScheduleSource.LOCAL
        )
        val meshBundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("9001", "Ученик"),
            subjects = listOf(ExternalSubject("s-alg", "Алгебра")),
            lessons = listOf(
                ExternalLesson("ev-1", "s-alg", "Алгебра", "2026-12-21", weekday = 1, position = 1, startMinute = 510, endMinute = 555)
            )
        )

        val first = DiaryBundleMerger.merge(
            account = meshAccount, bundle = meshBundle, current = localData,
            initialLinks = emptyList(), existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(), existingMaterialRows = emptyList(), now = 1_000L
        )
        assertEquals(ScheduleSource.MESH, first.nextData.scheduleSource)
        assertEquals(1, first.nextData.lessons.size)
        assertEquals(510, first.nextData.lessons.single().startMinute)
        assertTrue(first.nextData.lessons.none { it.id == "loc-l1" || it.id == "loc-l2" })
        assertTrue(first.nextData.overrides.none { it.id == "loc-ovr" })
        assertEquals(setOf(1), first.nextData.config.studyDays)

        // Repeated identical sync produces zero duplicate lessons
        val second = DiaryBundleMerger.merge(
            account = meshAccount, bundle = meshBundle, current = first.nextData,
            initialLinks = first.links, existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(), existingMaterialRows = emptyList(), now = 2_000L
        )
        assertEquals(1, second.nextData.lessons.size)
    }

    @Test
    fun partialOrEmptyMeshResponsePreservesLastValidSchedule() {
        val currentMesh = SchoolData(
            subjects = listOf(SubjectEntity("s1", "Физика")),
            lessons = listOf(LessonEntity("l1", "s1", weekday = 1, position = 1, startMinute = 510, endMinute = 555)),
            scheduleSource = ScheduleSource.MESH
        )
        val emptyBundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("9001", "Ученик"),
            lessons = emptyList()
        )
        val afterEmpty = DiaryBundleMerger.merge(
            account = meshAccount, bundle = emptyBundle, current = currentMesh,
            initialLinks = emptyList(), existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(), existingMaterialRows = emptyList(), now = 3_000L
        )
        assertEquals(1, afterEmpty.nextData.lessons.size)
        assertEquals("l1", afterEmpty.nextData.lessons.single().id)
        assertEquals(ScheduleSource.MESH, afterEmpty.nextData.scheduleSource)
    }

    @Test
    fun gradesExcludesExtracurricularsEvenWhenTaggedRegularAndKeepsUnassessedRegularSubjects() {
        val algebra = SubjectEntity("alg", "Алгебра")
        val biologyNoGrades = SubjectEntity("bio", "Биология")
        val conversations = SubjectEntity("rov", "Разговоры о важном")
        val heroic = SubjectEntity("hr", "Героический район России")
        val horizons = SubjectEntity("rmg", "Россия — мои горизонты")
        val classHour = SubjectEntity("ch", "Классный час")

        val allSubjects = listOf(algebra, biologyNoGrades, conversations, heroic, horizons, classHour)
        val grades = listOf(GradeEntity("g1", algebra.id, 5, 1.0, "answer", 20_500L))
        // Even if server erroneously marks these as `regular` in lessons/curriculum:
        val confirmedRegular = setOf(algebra.id, biologyNoGrades.id, conversations.id, heroic.id, horizons.id, classHour.id)

        val included = journalSubjectIds(allSubjects, grades, emptyList(), confirmedRegular)
        assertTrue(algebra.id in included)
        assertTrue(biologyNoGrades.id in included) // regular subject with 0 grades MUST stay!
        assertFalse(conversations.id in included)
        assertFalse(heroic.id in included)
        assertFalse(horizons.id in included)
        assertFalse(classHour.id in included)
    }

    @Test
    fun digitalAiStagesAndMapperNotesContainZeroTechnicalLeakage() {
        val banned = listOf("HTTP", "API", "JSON", "uchebnik.mos.ru", "Exception", "ID ", "context/", "registration")
        DigitalAiStage.entries.forEach { st ->
            banned.forEach { token ->
                assertFalse("Stage ${st.name} leaked '$token': ${st.label}", st.label.contains(token, ignoreCase = true))
            }
        }
        val hw = HomeworkEntity(id = "hw1", subjectId = "s1", text = "Логарифмы", dueDay = 20_500L)
        val mat = StudyMaterialEntity(
            id = "m1", accountId = "a1", ownerKey = "u1",
            externalId = "assigned:100:3f7a8cc9-8b4f-764e-e18f-136c843461ee",
            homeworkId = "hw1", title = "ЦДЗ", materialType = StudyMaterialType.CDZ.name,
            url = "https://uchebnik.mos.ru/exam/challenge/777"
        )
        val mapped = DigitalAssignmentMapper.mapFromHomework(hw, SchoolData(homework = listOf(hw)), listOf(mat))
        banned.forEach { token ->
            assertFalse("providerNote leaked '$token': ${mapped.providerNote}", mapped.providerNote.contains(token, ignoreCase = true))
        }
    }

    @Test
    fun geminiProviderSendsGatewayAuthHeadersStreamsResponseAndClassifiesErrorsCleanly() = runBlocking {
        val seenHeaders = java.util.Collections.synchronizedList(mutableListOf<Map<String, String>>())
        var responseCode = 200
        var responseBody = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Ответ: x = 9\"}]}}]}\n\n"
        var contentType = "text/event-stream; charset=utf-8"

        withLocalServer { _, headers, _ ->
            seenHeaders += headers
            Triple(responseCode, contentType, responseBody)
        }.use { srv ->
            val keyMgr = GeminiApiKeyManager(object : GeminiApiKeySource {
                override fun loadConfiguredKeys(): List<String> = listOf("", "", "")
            })
            val direct = DirectGeminiApiClient(keyMgr, OkHttpClient()).apply {
                apiBaseUrl = srv.baseUrl
                maxTechnicalRetries = 0
            }
            var activeGatewayToken: String? = "sf-gateway-jwt-test"
            val provider = GeminiProvider(
                directClient = direct,
                cloudClient = null,
                gatewayTokenLookup = { activeGatewayToken }
            )
            val req = AiChatRequest(
                mode = AiMode.CLOUD,
                provider = AiProviderType.GEMINI,
                profileId = "google_gemini_3_5_flash_lite",
                modelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                systemPrompt = "Помоги решить задачу",
                reasoningLevel = app.schoolflow.ai.ReasoningLevel.LOW,
                messages = listOf(AiChatInputMessage(role = "user", content = "log_2(x - 1) = 3"))
            )

            // 1. Success path attaches Authorization + X-SchoolFlow-Profile + X-SchoolFlow-Turn
            val events = provider.streamChat(req).toList()
            val done = events.filterIsInstance<AiStreamEvent.Done>().single()
            assertEquals("Ответ: x = 9", done.fullText)
            val sent = seenHeaders.last()
            assertEquals("Bearer sf-gateway-jwt-test", sent["authorization"])
            assertEquals("google_gemini_3_5_flash_lite", sent["x-schoolflow-profile"])
            assertTrue(!sent["x-schoolflow-turn"].isNullOrBlank())

            // 2. Missing gateway token fails fast WITHOUT hitting network!
            val beforeCount = seenHeaders.size
            activeGatewayToken = null
            val unauthEvents = provider.streamChat(req).toList()
            assertEquals(beforeCount, seenHeaders.size)
            assertTrue(unauthEvents.single() is AiStreamEvent.Error)
            assertTrue((unauthEvents.single() as AiStreamEvent.Error).message.contains("Войдите", ignoreCase = true))

            // Restore token and verify distinct HTTP error classification
            activeGatewayToken = "sf-gateway-jwt-test"
            contentType = "application/json"

            responseCode = 404
            responseBody = """{"error":{"message":"models/x is not found"}}"""
            val e404 = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(e404.message.contains("модель", ignoreCase = true))

            responseCode = 429
            responseBody = """{"error":{"message":"quota exceeded"}}"""
            val e429 = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(e429.message.contains("Лимит", ignoreCase = true))

            responseCode = 400
            responseBody = """{"error":{"message":"Request blocked by safety"}}"""
            val e400 = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(e400.message.contains("безопасности", ignoreCase = true))

            responseCode = 503
            responseBody = """{"error":{"message":"overloaded"}}"""
            val e503 = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(e503.message.contains("перегружен", ignoreCase = true))

            // Safety block inside 200 SSE
            responseCode = 200
            contentType = "text/event-stream; charset=utf-8"
            responseBody = "data: {\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}\n\n"
            val eSafety = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(eSafety.message.contains("безопасности", ignoreCase = true))
        }
    }

    private class LocalHttpServer(
        private val socket: ServerSocket,
        private val running: AtomicBoolean,
        private val thread: Thread
    ) : AutoCloseable {
        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}"
        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            runCatching { thread.join(1000) }
        }
    }

    private fun withLocalServer(handler: (path: String, headers: Map<String, String>, body: String) -> Triple<Int, String, String>): LocalHttpServer {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val seq = AtomicInteger(0)
        val thread = Thread {
            while (running.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    client.use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                        val requestLine = reader.readLine() ?: return@use
                        val path = requestLine.split(' ').getOrNull(1) ?: "/"
                        val headers = LinkedHashMap<String, String>()
                        var contentLen = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                val k = line.substring(0, idx).trim().lowercase()
                                val v = line.substring(idx + 1).trim()
                                headers[k] = v
                                if (k == "content-length") contentLen = v.toIntOrNull() ?: 0
                            }
                        }
                        val buf = CharArray(contentLen)
                        if (contentLen > 0) reader.read(buf, 0, contentLen)
                        val (code, cType, body) = handler(path, headers, String(buf))
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val out = sock.getOutputStream()
                        out.write(
                            ("HTTP/1.1 $code OK\r\n" +
                                "Content-Type: $cType\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                        )
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }.apply {
            name = "sf234-gemini-${seq.incrementAndGet()}"
            isDaemon = true
            start()
        }
        return LocalHttpServer(server, running, thread)
    }
}
