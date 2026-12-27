package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.*
import app.schoolflow.digital.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory

class Release233AlphaTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val sampleUuid = "3f7a8cc9-8b4f-764e-e18f-136c843461ee"
    private val secondUuid = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"

    @Test
    fun versionMatchesAlpha233() {
        assertEquals(93, BuildConfig.VERSION_CODE)
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
    }

    @Test
    fun parserExtractsExecuteUuidFromMaterialsAmountArrayWithoutDescriptionKeywords() {
        val raw = """
        [
          {
            "homework_entry_student_id": "50123",
            "homework_entry_id": "9001",
            "subject_id": "7",
            "subject_name": "Алгебра",
            "date_prepared_for": "2026-12-24",
            "homework": "",
            "materials_amount": [
              {"selected_mode": "learn", "uuids": ["$secondUuid"]},
              {"selected_mode": "execute", "uuids": ["$sampleUuid"]}
            ]
          }
        ]
        """.trimIndent()
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile(externalStudentId = "st-1", displayName = "Тест"),
            homeworksArray = json.parseToJsonElement(raw).jsonArray
        )
        assertEquals(1, bundle.homework.size)
        val hw = bundle.homework[0]
        assertTrue(hw.isDigitalCdz)
        assertEquals(1, hw.materials.size)
        assertEquals("assigned:50123:$sampleUuid", hw.materials[0].externalId)
        assertEquals(StudyMaterialType.CDZ, hw.materials[0].materialType)
        assertEquals("mode:execute", hw.materials[0].status)
    }

    @Test
    fun parserPrioritizesLaunchUrlOverViewUrlInsideUrlsArray() {
        val raw = """
        [
          {
            "homework_entry_student_id": "777",
            "subject_id": "9",
            "subject_name": "Физика",
            "date_prepared_for": "2026-12-24",
            "homework": "Повторить формулы",
            "materials": [
              {
                "uuid": "$sampleUuid",
                "title": "Кинематика",
                "type": "test_specification",
                "urls": [
                  {"type": "view", "url": "https://uchebnik.mos.ru/cms/materials/$sampleUuid/view"},
                  {"type": "launch", "url": "https://uchebnik.mos.ru/exam/challenge/445566?context=ctx1"}
                ]
              }
            ]
          }
        ]
        """.trimIndent()
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile(externalStudentId = "st-1", displayName = "Тест"),
            homeworksArray = json.parseToJsonElement(raw).jsonArray
        )
        assertEquals(
            "https://uchebnik.mos.ru/exam/challenge/445566?context=ctx1",
            bundle.homework[0].materials[0].url
        )
    }

    @Test
    fun mapperTreatsUrlLessUuidMaterialAsMeshLiveInsteadOfPrematureFallback() {
        val hw = HomeworkEntity(id = "hw-uuid", subjectId = "s1", title = "Параграф 10", text = "", dueDay = 20_500L)
        val mat = StudyMaterialEntity(
            id = "m-uuid", accountId = "acc-1", ownerKey = "u1",
            externalId = "assigned:50123:$sampleUuid",
            homeworkId = "hw-uuid", title = "Цифровое задание",
            materialType = StudyMaterialType.CDZ.name,
            url = "" // real МЭШ short homework has NO URL yet!
        )
        val summary = DigitalAssignmentMapper.buildSummaries(hw, "Алгебра", listOf(mat), emptyMap()).single()
        assertEquals(DigitalSourceKind.MESH_LIVE, summary.sourceKind)

        val mapped = DigitalAssignmentMapper.mapFromHomework(hw, SchoolData(homework = listOf(hw)), listOf(mat))
        assertEquals(DigitalSourceKind.MESH_LIVE, mapped.sourceKind)
        assertEquals(sampleUuid, mapped.materialUuid)
        assertEquals(50123L, mapped.homeworkEntryStudentId)
    }

    @Test
    fun resolvesMaterialViaWebHomeworksAdditionalMaterialsAndSignedPartnersLaunch() = runBlocking {
        val hits = java.util.Collections.synchronizedList(mutableListOf<String>())
        withLocalServer { path, _, _ ->
            hits += path.substringBefore('?')
            when {
                path.startsWith("/api/family/web/v1/homeworks") -> HttpReply(
                    200,
                    """{"payload":[{"homework_entry_student_id":50123,"homework_entry_id":9001,"materials_amount":[{"selected_mode":"execute","uuids":["$sampleUuid"]}]}]}"""
                )
                path.startsWith("/api/family/materials/v1/additional_materials") -> HttpReply(
                    200,
                    """{"additional_materials":[{"purpose":"for_home","material_groups":[{"selected_mode":"execute","homework_entry_student_id":50123,"materials":[{"uuid":"$sampleUuid","title":"Реальный тест МЭШ","type":"test_specification","type_name":"Тест","action_name":"Пройти","urls":[{"type":"view","url":"https://uchebnik.mos.ru/cms/materials/$sampleUuid/view"}]}]}]}]}"""
                )
                path.startsWith("/api/ej/partners/v1/homeworks/launch") -> HttpReply(
                    200,
                    """{"url":"http://127.0.0.1/exam/challenge/778899?context=ctx&registration=reg"}"""
                )
                else -> HttpReply(404, "{}")
            }
        }.use { srv ->
            val client = buildClient(srv.baseUrl)
            val resolved = client.resolveHomeworkMaterialLaunchUrl(
                ownerKey = "u1",
                materialUuid = sampleUuid,
                homeworkEntryId = null,
                homeworkEntryStudentId = 50123L,
                officialUrl = "",
                dueEpochDay = 20_500L
            )
            assertNotNull(resolved)
            assertTrue(resolved!!.contains("/exam/challenge/778899"))
            assertTrue("/api/family/web/v1/homeworks" in hits)
            assertTrue("/api/family/materials/v1/additional_materials" in hits)
            assertTrue("/api/ej/partners/v1/homeworks/launch" in hits)
        }
    }

    @Test
    fun propagatesDistinctAuthUnavailableAndParseErrorsWithoutMaskingAsEmpty() = runBlocking {
        // 401/403 -> MeshCdzAuthRequiredException
        withLocalServer { path, _, _ ->
            if (path.contains("/additional_materials")) HttpReply(401, """{"error":"expired"}""")
            else HttpReply(401, "{}")
        }.use { srv ->
            val client = buildClient(srv.baseUrl)
            val err = runCatching {
                client.fetchAdditionalMaterials("u1", listOf(MeshCdzApiClient.MaterialRef(sampleUuid, "execute")))
            }.exceptionOrNull()
            assertTrue("Expected AuthRequired, got $err", err is MeshCdzAuthRequiredException)
        }

        // 503 -> MeshCdzServiceUnavailableException
        withLocalServer { _, _, _ -> HttpReply(503, """{"error":"maintenance"}""") }.use { srv ->
            val client = buildClient(srv.baseUrl)
            val err = runCatching {
                client.fetchAdditionalMaterials("u1", listOf(MeshCdzApiClient.MaterialRef(sampleUuid, "execute")))
            }.exceptionOrNull()
            assertTrue("Expected ServiceUnavailable, got $err", err is MeshCdzServiceUnavailableException)
            assertEquals(503, (err as MeshCdzServiceUnavailableException).httpCode)
        }

        // Malformed JSON on HTTP 200 -> MeshCdzParseException
        withLocalServer { _, _, _ -> HttpReply(200, "<html>not json</html>") }.use { srv ->
            val client = buildClient(srv.baseUrl)
            val err = runCatching {
                client.fetchAdditionalMaterials("u1", listOf(MeshCdzApiClient.MaterialRef(sampleUuid, "execute")))
            }.exceptionOrNull()
            assertTrue("Expected ParseException, got $err", err is MeshCdzParseException)
        }

        // Unreachable port -> MeshCdzNetworkException
        val closedPort = ServerSocket(0).use { it.localPort }
        val offlineClient = buildClient("http://127.0.0.1:$closedPort")
        val netErr = runCatching {
            offlineClient.fetchAdditionalMaterials("u1", listOf(MeshCdzApiClient.MaterialRef(sampleUuid, "execute")))
        }.exceptionOrNull()
        assertTrue("Expected NetworkException, got $netErr", netErr is MeshCdzNetworkException)
    }

    @Test
    fun resolveNativeTargetUrlPropagatesServiceUnavailableAndExtractsActivityLaunchAttrs() = runBlocking {
        assertEquals(
            "tok-abc",
            MeshCdzApiClient.extractActivityLaunchAttrs(
                """<div id="activity-launch" data-auth-bearer="tok-abc" data-profile-id="42" data-skip-auth="false"></div>"""
            )?.authBearer
        )
        assertEquals(
            "127.0.0.1/api/launcher/v1/url?keys=[context,registration]",
            MeshCdzApiClient.safePathForLog("https://127.0.0.1/api/launcher/v1/url?context=secretJwt&registration=secretReg")
        )
        val closedPort = ServerSocket(0).use { it.localPort }
        val offlineClient = buildClient("http://127.0.0.1:$closedPort")
        val err = runCatching {
            offlineClient.resolveNativeTargetUrl("u1", "http://127.0.0.1:$closedPort/cms/materials/$sampleUuid/launch")
        }.exceptionOrNull()
        assertTrue("Expected MeshCdzNetworkException, got $err", err is MeshCdzNetworkException)
    }

    @Test
    fun partialSyncMergerNeverWipesExistingResolvedMaterialUrl() {
        val account = DiaryAccountEntity(id = "acc-1", providerId = "mesh", displayName = "Тест", externalStudentId = "100")
        val existing = StudyMaterialEntity(
            id = "m1", accountId = "acc-1", ownerKey = "local",
            externalId = "assigned:hw1:$sampleUuid",
            title = "Тест", materialType = StudyMaterialType.CDZ.name,
            url = "https://uchebnik.mos.ru/exam/challenge/999?context=ctx"
        )
        val bundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("100", "Тест"),
            materials = listOf(
                ExternalStudyMaterial(
                    externalId = "assigned:hw1:$sampleUuid",
                    subjectExternalId = "s1",
                    title = "Тест",
                    materialType = StudyMaterialType.CDZ,
                    url = "" // empty in partial follow-up sync
                )
            )
        )
        val merged = DiaryBundleMerger.merge(
            account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), listOf(existing)
        )
        assertEquals(
            "https://uchebnik.mos.ru/exam/challenge/999?context=ctx",
            merged.studyMaterials.single().url
        )
    }

    private fun buildClient(baseUrl: String): MeshCdzApiClient {
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        val tokenSource = object : MeshCdzTokenSource {
            override suspend fun acquire(ownerKey: String, forceRefresh: Boolean, failedToken: String?) =
                Result.success(
                    DiaryAccountEntity(id = "acc-1", providerId = "mesh", displayName = "Тест", externalStudentId = "100") to
                        DiaryOAuthTokens(DiaryProviderId.MESH, accessToken = "fake-token-for-test", profileId = "200", roleId = "1")
                )
        }
        val sessionMgr = MeshCdzSessionManager(http, tokenSource, schoolBaseUrl = baseUrl, eomBaseUrl = baseUrl)
        return MeshCdzApiClient(http, sessionMgr, eomBaseUrl = baseUrl, schoolBaseUrl = baseUrl)
    }

    private data class HttpReply(val code: Int, val body: String)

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

    private fun withLocalServer(handler: (path: String, headers: Map<String, String>, body: String) -> HttpReply): LocalHttpServer {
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
                        val bodyBuf = CharArray(contentLen)
                        if (contentLen > 0) reader.read(bodyBuf, 0, contentLen)
                        val reply = handler(path, headers, String(bodyBuf))
                        val bytes = reply.body.toByteArray(Charsets.UTF_8)
                        val out = sock.getOutputStream()
                        val status = when (reply.code) {
                            200 -> "OK"
                            401 -> "Unauthorized"
                            404 -> "Not Found"
                            503 -> "Service Unavailable"
                            else -> "Status"
                        }
                        out.write(
                            ("HTTP/1.1 ${reply.code} $status\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                        )
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }.apply {
            name = "sf233-local-${seq.incrementAndGet()}"
            isDaemon = true
            start()
        }
        return LocalHttpServer(server, running, thread)
    }
}
