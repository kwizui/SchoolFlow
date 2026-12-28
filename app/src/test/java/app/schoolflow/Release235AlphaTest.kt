package app.schoolflow

import app.schoolflow.ai.*
import app.schoolflow.digital.*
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

class Release235AlphaTest {

    @Test
    fun versionIs235AlphaBuild65() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(95, BuildConfig.VERSION_CODE)
        assertEquals(expected, BuildConfig.VERSION_NAME)
    }

    @Test
    fun geminiProviderSyncsBackendUrlRefreshes401OnceAndMapsBackendStatuses() = runBlocking {
        val seenAuth = java.util.Collections.synchronizedList(mutableListOf<String>())
        val mode = java.util.concurrent.atomic.AtomicReference("refresh_test")

        withLocalServer { _, headers, _ ->
            seenAuth += headers["authorization"].orEmpty()
            when (mode.get()) {
                "refresh_test" -> {
                    if (headers["authorization"] == "Bearer stale-jwt") {
                        Triple(401, "application/json", """{"error":{"code":401,"message":"expired"}}""")
                    } else {
                        Triple(200, "text/event-stream; charset=utf-8", "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Ответ с бэкенда\"}]}}]}\n\n")
                    }
                }
                "not_activated" -> Triple(503, "application/json", """{"error":{"code":503,"status":"PROVIDER_NOT_ACTIVATED","message":"off"}}""")
                "region" -> Triple(403, "application/json", """{"error":{"code":403,"status":"REGION_RESTRICTED","message":"geo"}}""")
                "auth_key" -> Triple(502, "application/json", """{"error":{"code":502,"status":"GEMINI_AUTH_ERROR","message":"bad key"}}""")
                "timeout" -> Triple(504, "application/json", """{"error":{"code":504,"status":"UPSTREAM_TIMEOUT","message":"timeout"}}""")
                else -> Triple(403, "application/json", """{"error":{"code":403,"message":"profile_tier_locked"}}""")
            }
        }.use { srv ->
            val keyMgr = GeminiApiKeyManager(object : GeminiApiKeySource {
                override fun loadConfiguredKeys(): List<String> = listOf("", "", "")
            })
            val direct = DirectGeminiApiClient(keyMgr, OkHttpClient()).apply {
                // Intentionally start pointing at a dead/stale port (like old Developer :8788 bug)
                apiBaseUrl = "http://127.0.0.1:1"
                maxTechnicalRetries = 0
            }
            val refreshCalls = AtomicInteger(0)
            val provider = GeminiProvider(
                directClient = direct,
                cloudClient = null,
                gatewayTokenLookup = { "stale-jwt" },
                backendUrlLookup = { srv.baseUrl },
                forceRefreshLookup = { _ ->
                    refreshCalls.incrementAndGet()
                    "fresh-jwt"
                }
            )
            val req = AiChatRequest(
                mode = AiMode.CLOUD,
                provider = AiProviderType.GEMINI,
                profileId = "google_gemini_3_5_flash_lite",
                modelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                systemPrompt = "sys",
                reasoningLevel = ReasoningLevel.LOW,
                messages = listOf(AiChatInputMessage(role = "user", content = "2+2"))
            )

            // 1. Syncs live backend URL, refreshes expired JWT once, and streams response cleanly
            val done = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Done>().single()
            assertEquals("Ответ с бэкенда", done.fullText)
            assertEquals(1, refreshCalls.get())
            assertEquals(listOf("Bearer stale-jwt", "Bearer fresh-jwt"), seenAuth.toList())
            assertEquals(srv.baseUrl, direct.apiBaseUrl)

            // 2. Maps structured backend errors distinctly
            mode.set("not_activated")
            val eOff = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(eOff.message.contains("не активирован", ignoreCase = true))

            mode.set("region")
            val eGeo = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(eGeo.message.contains("региона", ignoreCase = true))

            mode.set("auth_key")
            val eKey = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(eKey.message.contains("ключ", ignoreCase = true))

            mode.set("timeout")
            val eTo = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(eTo.message.contains("ожидания", ignoreCase = true))

            mode.set("tier")
            val eTier = provider.streamChat(req).toList().filterIsInstance<AiStreamEvent.Error>().single()
            assertTrue(eTier.message.contains("тарифе", ignoreCase = true))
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
                        val bodyChars = CharArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = reader.read(bodyChars, read, contentLen - read)
                            if (n <= 0) break
                            read += n
                        }
                        val (code, contentType, body) = handler(path, headers, String(bodyChars, 0, read))
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 $code Status\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.UTF_8))
                            write(bytes)
                            flush()
                        }
                    }
                }
            }
        }
        thread.isDaemon = true
        thread.start()
        return LocalHttpServer(server, running, thread)
    }
}
