package app.schoolflow

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.schoolflow.ai.*
import app.schoolflow.domain.status
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class SchoolFlow161InstrumentedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun brandingBuildConfigAndAll45AssetPromptsAreBundledCleanly() {
        assertEquals("Skull Flow", context.getString(R.string.app_name))
        assertEquals(if (BuildConfig.IS_DEVELOPER_EDITION) "2.0.1 Alpha-dev" else "2.0.1 Alpha", BuildConfig.VERSION_NAME)
        assertEquals(45, BuildConfig.VERSION_CODE)
        assertTrue("Closed debug build should have 3 configured Gemini API key slots", BuildConfig.GEMINI_API_KEY_1.isNotBlank())
        assertTrue(BuildConfig.GEMINI_API_KEY_2.isNotBlank())
        assertTrue(BuildConfig.GEMINI_API_KEY_3.isNotBlank())
        assertEquals(45, ModelRegistry.cloudProfiles.size)

        // Verify all 46 built-in subject drawables + custom drawable inflate cleanly on Android
        (app.schoolflow.ui.SubjectIconRegistry.allBuiltInIcons + "book").forEach { iconKey ->
            val resId = app.schoolflow.ui.SubjectIconRegistry.resolve(iconKey)
            assertNotNull("Subject vector drawable $iconKey failed to inflate", androidx.core.content.ContextCompat.getDrawable(context, resId))
        }

        // Verify all 5 brand Vector Drawables inflate cleanly on Android
        val brandDrawables = listOf(
            R.drawable.ic_brand_openai,
            R.drawable.ic_brand_claude,
            R.drawable.ic_brand_gemini,
            R.drawable.ic_brand_deepseek,
            R.drawable.ic_brand_auto
        )
        brandDrawables.forEach { resId ->
            assertNotNull("Brand vector drawable $resId failed to inflate", androidx.core.content.ContextCompat.getDrawable(context, resId))
        }

        // Verify unified AiProviderRegistry routes ALL cloud providers to the exact same GeminiProvider!
        val prefs = AiPreferences(context)
        val mgr = GeminiApiKeyManager(BuildConfigGeminiKeySource())
        val registry = AiProviderRegistry(
            directGeminiClient = DirectGeminiApiClient(mgr),
            cloudClient = CloudBackendClient(prefs)
        )
        val geminiProv = registry.get(AiProviderType.GEMINI)
        assertTrue(geminiProv is GeminiProvider)
        assertSame(geminiProv, registry.get(AiProviderType.OPENAI))
        assertSame(geminiProv, registry.get(AiProviderType.ANTHROPIC))
        assertSame(geminiProv, registry.get(AiProviderType.DEEPSEEK))

        val repo = SystemPromptRepository(context)
        val seen = mutableSetOf<String>()
        ModelRegistry.cloudProfiles.forEach { profile ->
            val prompt = repo.promptFor(profile)
            assertTrue("Missing asset prompt for ${profile.id}", prompt.length > 200)
            assertFalse("Unexpected old brand in ${profile.id}", prompt.contains("Skull Flow", ignoreCase = true))
            assertTrue("Duplicate prompt in APK assets for ${profile.id}", seen.add(prompt))
        }
        assertEquals(45, seen.size)
    }

    @Test
    fun directGeminiClientStreamsSseAndDistributesKeysOnAndroid() = runBlocking {
        val capturedKeys = mutableListOf<String>()
        val capturedLevels = mutableListOf<String>()
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverThread = thread(start = true, isDaemon = true) {
            repeat(4) { idx ->
                server.accept().use { sock ->
                    val rawStream = sock.getInputStream()
                    val headerBuf = StringBuilder()
                    var prev4 = 0
                    while (true) {
                        val b = rawStream.read()
                        if (b == -1) break
                        headerBuf.append(b.toChar())
                        prev4 = ((prev4 shl 8) or (b and 0xFF))
                        if (prev4 == 0x0D0A0D0A) break
                    }
                    var contentLength = 0
                    var apiKeyHeader = ""
                    headerBuf.toString().lines().forEach { line ->
                        val lower = line.lowercase()
                        if (lower.startsWith("content-length:")) {
                            contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        } else if (lower.startsWith("x-goog-api-key:")) {
                            apiKeyHeader = line.substringAfter(":").trim()
                        }
                    }
                    val bodyBytes = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = rawStream.read(bodyBytes, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val body = String(bodyBytes, 0, read, Charsets.UTF_8)
                    synchronized(capturedKeys) { capturedKeys += apiKeyHeader }
                    val lvl = Regex(""""thinkingLevel"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1).orEmpty()
                    synchronized(capturedLevels) { capturedLevels += lvl }
                    val resp = if (idx < 3) {
                        val sse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Ответ Gemini \"}]}}]}\n\n" +
                            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"#$idx\"}]}}],\"usageMetadata\":{\"promptTokenCount\":9,\"candidatesTokenCount\":3}}\n\n"
                        "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nConnection: close\r\n\r\n$sse"
                    } else {
                        val err = """{"error":{"code":429,"message":"RESOURCE_EXHAUSTED","details":[{"retryDelay":"25s"}]}}"""
                        "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 25\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n$err"
                    }
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
        }
        try {
            val mgr = GeminiApiKeyManager(object : GeminiApiKeySource {
                override fun loadConfiguredKeys(): List<String> = listOf("ANDR-K1", "ANDR-K2", "ANDR-K3")
            })
            val client = DirectGeminiApiClient(mgr).apply { apiBaseUrl = "http://127.0.0.1:$port" }
            val lvls = listOf(ReasoningLevel.MINIMAL, ReasoningLevel.MEDIUM, ReasoningLevel.HIGH)
            lvls.forEachIndexed { idx, lvl ->
                val req = AiChatRequest(
                    mode = AiMode.CLOUD,
                    provider = AiProviderType.GEMINI,
                    profileId = "auto",
                    profileDisplayName = "Auto",
                    modelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                    systemPrompt = "sys",
                    reasoningLevel = lvl,
                    messages = listOf(AiChatInputMessage("user", "ping $idx"))
                )
                val done = client.streamChat(req).toList().last() as AiStreamEvent.Done
                assertEquals("Ответ Gemini #$idx", done.fullText)
                assertEquals("gemini-direct", done.backendKind)
            }
            // 4th call triggers 429 cooldown
            val req429 = AiChatRequest(
                mode = AiMode.CLOUD,
                provider = AiProviderType.GEMINI,
                profileId = "auto",
                profileDisplayName = "Auto",
                modelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                systemPrompt = "sys",
                reasoningLevel = ReasoningLevel.LOW,
                messages = listOf(AiChatInputMessage("user", "quota"))
            )
            val err1 = client.streamChat(req429).toList().last() as AiStreamEvent.Error
            assertEquals(429, err1.httpCode)
            val err2 = client.streamChat(req429).toList().last() as AiStreamEvent.Error
            assertEquals(429, err2.httpCode)

            serverThread.join(5_000)
            assertEquals(listOf("ANDR-K1", "ANDR-K2", "ANDR-K3", "ANDR-K1"), capturedKeys)
            assertEquals(listOf("minimal", "medium", "high", "low"), capturedLevels)
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun cloudBackendClientSendsRealReasoningLevelOverHttp() = runBlocking {
        val prefs = AiPreferences(context)
        val capturedBodies = mutableListOf<JSONObject>()
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val levelsToTest = listOf(
            ReasoningLevel.MINIMAL to "minimal",
            ReasoningLevel.LOW to "low",
            ReasoningLevel.MEDIUM to "medium",
            ReasoningLevel.HIGH to "high",
            ReasoningLevel.EXTRA_HIGH to "high",
            ReasoningLevel.MAX to "high"
        )
        val serverThread = thread(start = true, isDaemon = true) {
            repeat(levelsToTest.size) {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val bodyJson = JSONObject(String(buf, 0, read))
                    synchronized(capturedBodies) { capturedBodies += bodyJson }
                    val eff = bodyJson.optString("geminiThinkingLevel", "medium")
                    val sse = "data: {\"delta\":\"ok\"}\n\ndata: {\"done\":true,\"effectiveReasoning\":\"$eff\",\"actualEngineId\":\"gemini-3.5-flash-lite\",\"usage\":{\"inputTokens\":5,\"outputTokens\":2}}\n\n"
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nConnection: close\r\n\r\n$sse"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
        }

        val previous = prefs.snapshot()
        try {
            prefs.update {
                it.copy(
                    cloudEnabled = true,
                    serverUrl = "http://127.0.0.1:$port",
                    account = AccountState(signedIn = true, token = "test-tok", email = "dev@schoolflow.app", tier = SubscriptionTier.LIFETIME)
                )
            }
            val client = CloudBackendClient(prefs)
            levelsToTest.forEach { (level, expectedGeminiLevel) ->
                val req = AiChatRequest(
                    mode = AiMode.CLOUD,
                    provider = AiProviderType.GEMINI,
                    profileId = "anthropic_claude_fable_5_2",
                    profileDisplayName = "Claude Fable 5.2",
                    modelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                    nativeApiModelId = "claude-fable-5-2",
                    systemPrompt = "prompt",
                    reasoningLevel = level,
                    messages = listOf(AiChatInputMessage("user", "ping")),
                    isDeveloperPreview = true
                )
                val events = client.streamCloudChat(req).toList()
                val done = events.last() as AiStreamEvent.Done
                assertEquals(expectedGeminiLevel, done.effectiveReasoning)
            }
            serverThread.join(5_000)
            assertEquals(levelsToTest.size, capturedBodies.size)
            levelsToTest.forEachIndexed { i, (level, expectedGemini) ->
                assertEquals(level.wireValue, capturedBodies[i].getString("reasoningLevel"))
                assertEquals(expectedGemini, capturedBodies[i].getString("geminiThinkingLevel"))
            }
        } finally {
            prefs.update { previous }
            runCatching { server.close() }
        }
    }

    @Test
    fun navigationFourTabsUniformAiButtonAutoModeQuotaAndBetaAccessAudit() {
        val prefs = AiPreferences(context)
        val initialSettings = runBlocking { prefs.snapshot() }
        // Start clean in Free / Auto mode
        runBlocking {
            prefs.update {
                it.copy(
                    selectedMode = AiMode.CLOUD,
                    useAutoMode = true,
                    betaTesterActivated = false,
                    betaTesterRole = "",
                    betaKeyFingerprint = "",
                    developerPreviewEnabled = false,
                    privateSimulationEnabled = false,
                    localCloudQuotaDayIso = java.time.LocalDate.now().toString(),
                    localCloudRequestsUsedToday = 0
                )
            }
        }

        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                device.openHome(context)

                // 1. Default screen is Schedule, strictly 4 tabs, NO "Главная", NO "Повторяется каждую неделю", uniform AI trigger present
                assertTrue(device.wait(Until.hasObject(By.desc(context.getString(R.string.copy_predyduschaya_nedelya))), 15_000))
                assertTrue(device.findObjects(By.text(context.getString(R.string.copy_raspisanie))).none {
                    it.visibleBounds.centerY() < device.displayHeight / 2
                })
                assertFalse("Weekly subtitle must be removed from Schedule header", device.hasObject(By.text(context.getString(R.string.copy_ezhenedelnoe_raspisanie))))
                assertFalse("Главная tab must be completely removed", device.hasObject(By.text(context.getString(R.string.nav_today))))
                val tabs = listOf(R.string.nav_schedule, R.string.nav_grades, R.string.nav_tasks, R.string.nav_settings)
                tabs.forEach { tab ->
                    assertTrue("Missing tab ${context.getString(tab)}", device.hasObject(By.text(context.getString(tab))))
                }

                val scheduleAiBtn = device.wait(Until.findObject(By.desc("Открыть School Flow AI 1.0")), 10_000)
                assertNotNull("Uniform AI button missing on Schedule", scheduleAiBtn)
                val baseBounds = scheduleAiBtn!!.visibleBounds
                capture("01-tab-schedule-ai-btn")

                // 2. Verify identical uniform AI button position across Grades, Tasks, and Settings
                tapTab(R.string.nav_grades)
                assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_zhurnal_otsenok))), 10_000))
                val gradesAiBtn = device.wait(Until.findObject(By.desc("Открыть School Flow AI 1.0")), 5_000)
                assertNotNull("Uniform AI button missing on Grades", gradesAiBtn)
                assertEquals(baseBounds.centerX(), gradesAiBtn!!.visibleBounds.centerX())
                assertEquals(baseBounds.centerY(), gradesAiBtn.visibleBounds.centerY())
                capture("02-tab-grades-ai-btn")

                tapTab(R.string.nav_tasks)
                assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_domashnyaya_rabota))), 10_000))
                val tasksAiBtn = device.wait(Until.findObject(By.desc("Открыть School Flow AI 1.0")), 5_000)
                assertNotNull("Uniform AI button missing on Tasks", tasksAiBtn)
                assertEquals(baseBounds.centerX(), tasksAiBtn!!.visibleBounds.centerX())
                assertEquals(baseBounds.centerY(), tasksAiBtn.visibleBounds.centerY())
                capture("03-tab-tasks-ai-btn")

                tapTab(R.string.nav_settings)
                assertTrue(device.wait(Until.hasObject(By.text("Аккаунт")), 10_000))
                assertTrue(device.hasObject(By.text("Войти через Google")))
                assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_predmety))), 10_000))
                assertFalse(device.hasObject(By.text(context.getString(R.string.copy_uchebnyy_protsess))))
                assertFalse(device.hasObject(By.text(context.getString(R.string.copy_vesa_tipy_rabot_i_sredniy_ball))))
                val settingsAiBtn = device.wait(Until.findObject(By.desc("Открыть School Flow AI 1.0")), 5_000)
                assertNotNull("Uniform AI button missing on Settings", settingsAiBtn)
                assertEquals(baseBounds.centerX(), settingsAiBtn!!.visibleBounds.centerX())
                assertEquals(baseBounds.centerY(), settingsAiBtn.visibleBounds.centerY())
                capture("04-tab-settings-ai-btn")

                // 2b. Verify AI Settings hub hides agent data toggle & developer-only blocks on Free tier
                scrollAndClickText("Искусственный интеллект")
                assertTrue(device.wait(Until.hasObject(By.text("Ассистент и режимы")), 8_000))
                assertFalse("Agent data toggle must be removed", device.hasObject(By.text("Доступ ИИ-агента к данным приложения")))
                assertFalse("Device diagnostics must be hidden for Free", device.hasObject(By.text("Диагностика устройства")))
                assertFalse("Experimental settings must be hidden for Free", device.hasObject(By.text("Экспериментальные настройки")))
                assertFalse("Developer Preview must be hidden for Free", device.hasObject(By.textContains("Developer Preview")))
                capture("04b-ai-settings-free-clean")
                device.pressBack()
                assertTrue(device.wait(Until.hasObject(By.text("Искусственный интеллект")), 8_000))

                // 3. Open AI via uniform button -> verify minimalist universal welcome (NO private data-sharing chips!)
                tapTab(R.string.nav_schedule)
                assertTrue(device.wait(Until.hasObject(By.desc(context.getString(R.string.copy_predyduschaya_nedelya))), 10_000))
                assertFalse(device.hasObject(By.text(context.getString(R.string.copy_ezhenedelnoe_raspisanie))))
                device.findObject(By.desc("Открыть School Flow AI 1.0")).click()

                assertTrue(device.wait(Until.hasObject(By.text("School Flow AI 1.0")), 10_000))
                assertTrue(device.wait(Until.hasObject(By.text("Чем помочь с учёбой?")), 10_000))
                assertFalse("Private section sharing MUST be removed in 1.7.4", device.hasObject(By.textContains("Поделиться разделом")))
                assertTrue(device.hasObject(By.text("Auto")))
                // Zero technical clutter & ZERO manual Effort switcher or cloud catalog on Free tier!
                assertFalse("Cloud AI top pill must be removed", device.hasObject(By.text("Cloud AI")))
                assertFalse("Local AI top pill must be removed", device.hasObject(By.text("Local AI")))
                assertFalse("Experimental catalog must not clutter Free composer", device.hasObject(By.text("Fable 5.2")))
                assertFalse("Effort switcher MUST NOT appear on Free tier", device.hasObject(By.text("High")))
                capture("05-ai-chat-auto-free")

                // 4. Tap History button on Free tier -> dedicated AiChatHistoryScreen subscription gate!
                device.findObject(By.desc("История чатов")).click()
                assertTrue(device.wait(Until.hasObject(By.text("История чатов по подписке")), 6_000))
                capture("06-ai-history-free-gate")
                device.pressBack()
                assertTrue(device.wait(Until.hasObject(By.text("Auto")), 6_000))

                // 5. Tap "Auto" pill -> verify redesigned Free 3-card Mode Switcher
                device.findObject(By.text("Auto")).click()
                assertTrue(device.wait(Until.hasObject(By.text("Режим ИИ")), 5_000))
                assertTrue(device.hasObject(By.text("Автоматически подстраивается под ваши задачи")))
                assertTrue(device.hasObject(By.text("Локальные модели")))
                assertTrue(device.hasObject(By.text("Искусственный интеллект, работающий непосредственно на вашем устройстве")))
                assertTrue(device.hasObject(By.text("Расширенные модели")))
                assertTrue(device.hasObject(By.text("Дополнительные модели и индивидуальная настройка рассуждений")))
                assertTrue(device.hasObject(By.text("Доступно с тарифами Lite, Pro и Ultra")))
                capture("07-ai-free-3card-mode-sheet")

                // 5b. Tapping locked "Расширенные модели" on Free opens informational screen (NO payments!)
                clickText("Расширенные модели")
                assertTrue(device.wait(Until.hasObject(By.text("Ввести ключ бета-тестирования")), 8_000))
                assertTrue(device.hasObject(By.text("Доступно с тарифами Lite, Pro и Ultra")))
                assertFalse("No 1.8 payment flow allowed in 1.7.4", device.hasObject(By.textContains("Оплатить")))
                capture("07b-extended-access-info")
                device.pressBack()
                assertTrue(device.wait(Until.hasObject(By.text("Auto")), 8_000))

                // 5c. Verify clean AssistantIdentityRegistry responses via zero-quota IdentityGuard in real UI:
                // (a) Simple "Кто ты?" -> warm public name WITHOUT technical dump!
                val idEdit0 = device.findObjects(By.clazz("android.widget.EditText")).lastOrNull()
                assertNotNull("Chat composer input missing", idEdit0)
                idEdit0!!.click()
                SystemClock.sleep(250)
                idEdit0.text = "Кто ты?"
                SystemClock.sleep(300)
                val sendBtn0 = device.wait(Until.findObject(By.desc("Отправить")), 5_000)
                assertNotNull("Send button missing", sendBtn0)
                val sb0 = sendBtn0!!.visibleBounds
                assertTrue(device.click(sb0.centerX(), sb0.centerY()))
                assertTrue(
                    "Expected warm friendly intro mentioning School Flow AI",
                    device.wait(Until.hasObject(By.textContains("School Flow AI")), 8_000)
                )
                assertFalse("Friendly intro must NOT dump technical model IDs", device.hasObject(By.textContains("Gemini 3.5 Flash-Lite")))
                assertEquals("IdentityGuard must NOT consume cloud quota", 0, runBlocking { prefs.snapshot().localCloudRequestsUsedToday })

                // (b) Direct model question -> concise factual Gemini 3.5 Flash-Lite answer
                SystemClock.sleep(400)
                val idEdit = device.findObjects(By.clazz("android.widget.EditText")).lastOrNull()
                assertNotNull("Chat composer input missing", idEdit)
                idEdit!!.click()
                SystemClock.sleep(300)
                val freshEdit = device.findObjects(By.clazz("android.widget.EditText")).lastOrNull() ?: idEdit
                freshEdit.text = "What model are you?"
                SystemClock.sleep(450)
                val sendBtn = device.wait(Until.findObject(By.desc("Отправить")), 8_000)
                assertNotNull("Send button missing", sendBtn)
                val sb = sendBtn!!.visibleBounds
                assertTrue(device.click(sb.centerX(), sb.centerY()))
                assertTrue(
                    "Expected factual backend model reply mentioning Gemini 3.5 Flash-Lite",
                    device.wait(Until.hasObject(By.textContains("Gemini 3.5 Flash-Lite")), 8_000)
                )
                assertFalse("Zero cosplay/simulation wording in identity reply", device.hasObject(By.textContains("симуляц")))
                assertEquals("IdentityGuard must NOT consume cloud quota", 0, runBlocking { prefs.snapshot().localCloudRequestsUsedToday })
                capture("07c-auto-identity-reply")
                // Dismiss IME cleanly
                if ((device.findObject(By.desc("Отправить"))?.visibleBounds?.bottom ?: 9999) < device.displayHeight * 3 / 4) {
                    device.pressBack()
                    SystemClock.sleep(350)
                }
                // Start fresh chat so sample prompts reappear for quota test
                val newChatBtn = device.wait(Until.findObject(By.desc("Новый чат")), 5_000)
                assertNotNull("New chat button missing", newChatBtn)
                val ncb = newChatBtn!!.visibleBounds
                assertTrue(device.click(ncb.centerX(), ncb.centerY()))
                assertTrue(device.wait(Until.hasObject(By.text("Чем помочь с учёбой?")), 6_000))

                // 6. Tap "+" attachment button -> verify ONLY 3 safe attachment options (ZERO task/section hooks!)
                device.findObject(By.desc("Прикрепить вложение")).click()
                assertTrue(device.wait(Until.hasObject(By.text("Сделать фотографию")), 5_000))
                assertTrue(device.hasObject(By.text("Выбрать изображения")))
                assertTrue(device.hasObject(By.text("Прикрепить поддерживаемый документ")))
                assertFalse("Task context hook MUST be removed in 1.7.4", device.hasObject(By.text("Добавить контекст задания")))
                capture("08-ai-attach-menu")
                device.pressBack()
                SystemClock.sleep(300)

                // 7. Focus composer input to capture soft keyboard layout cleanly
                val editFields = device.findObjects(By.clazz("android.widget.EditText"))
                if (editFields.isNotEmpty()) {
                    editFields.last().click()
                    SystemClock.sleep(650)
                    capture("09-ai-composer-keyboard")
                    device.pressBack()
                    SystemClock.sleep(300)
                }

                // 8. Verify 50/day free cloud quota exhaustion card!
                runBlocking {
                    prefs.update {
                        it.copy(
                            localCloudQuotaDayIso = java.time.LocalDate.now().toString(),
                            localCloudRequestsUsedToday = FREE_DAILY_CLOUD_LIMIT
                        )
                    }
                }
                SystemClock.sleep(300)
                device.findObject(By.text("Какой у меня сейчас урок и сколько осталось?")).click()
                SystemClock.sleep(250)
                device.findObject(By.desc("Отправить")).click()
                assertTrue(device.wait(Until.hasObject(By.text("Дневной лимит облачных запросов исчерпан")), 8_000))
                assertTrue(device.hasObject(By.textContains("50 из 50")))
                assertTrue(device.hasObject(By.text("Перейти на локальный ИИ →")))
                assertTrue(device.hasObject(By.text("Расширенный доступ →")))
                capture("10-ai-quota-exhausted")

                // 9. Open Access & Licenses screen -> verify Server Developer Key + Beta Key activation!
                device.findObject(By.text("Расширенный доступ →")).click()
                assertTrue(device.wait(Until.hasObject(By.text("Доступ и лицензии")), 10_000))
                assertTrue(device.hasObject(By.text("Free")))
                capture("11-beta-access-free")

                // Scroll to Beta key section (past Server Developer Key section)
                device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 5, 18)
                SystemClock.sleep(350)
                device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 5, 18)
                SystemClock.sleep(350)

                val betaKeyField = device.findObjects(By.clazz("android.widget.EditText")).lastOrNull()
                assertNotNull("Beta key input field missing", betaKeyField)
                betaKeyField!!.text = "SF-BETA-INVALID-0000"
                SystemClock.sleep(400)
                hideKeyboardIfOpen()
                clickText("Активировать Beta-ключ")
                assertTrue(device.wait(Until.hasObject(By.textContains("не найден")), 6_000))

                val suppliedBetaKey = InstrumentationRegistry.getArguments().getString("test_beta_key").orEmpty().trim()
                if (suppliedBetaKey.isNotEmpty()) {
                    assertTrue("Supplied test_beta_key failed registry verify", BetaAccessRegistry.verify(suppliedBetaKey).valid)
                    val keyField2 = device.findObjects(By.clazz("android.widget.EditText")).lastOrNull()
                    assertNotNull(keyField2)
                    keyField2!!.text = "1. $suppliedBetaKey"
                    SystemClock.sleep(400)
                    hideKeyboardIfOpen()
                    clickText("Активировать Beta-ключ")
                    val activatedVisible = device.wait(Until.hasObject(By.textContains(BetaAccessRegistry.LICENSE_STATUS_TITLE)), 8_000)
                    device.swipe(device.displayWidth / 2, device.displayHeight / 5, device.displayWidth / 2, device.displayHeight * 4 / 5, 18)
                    SystemClock.sleep(300)
                    device.swipe(device.displayWidth / 2, device.displayHeight / 5, device.displayWidth / 2, device.displayHeight * 4 / 5, 18)
                    SystemClock.sleep(300)
                    capture("12-beta-access-activated")
                    assertTrue(
                        "Expected Beta Premium Lifetime status after valid key activation (persisted=${runBlocking { prefs.snapshot().isBetaPremiumLifetime }})",
                        activatedVisible
                    )

                    // 10. Navigate back to AI Chat -> verify unlocked History screen (search + date groups + rename/delete!)
                    device.pressBack()
                    assertTrue(device.wait(Until.hasObject(By.text("Auto")), 10_000))
                    assertTrue("Premium composer must show Effort switcher inside bottom bar", device.wait(Until.hasObject(By.text("High")), 5_000))
                    capture("15-ai-chat-premium-auto-high")

                    device.findObject(By.desc("История чатов")).click()
                    assertTrue(device.wait(Until.hasObject(By.text("История чатов")), 8_000))
                    assertFalse("Premium must NOT see Free history gate", device.hasObject(By.text("История чатов по подписке")))
                    assertTrue(device.wait(Until.hasObject(By.text("Сегодня")), 5_000))
                    capture("15b-ai-history-premium")
                    device.pressBack()
                    assertTrue(device.wait(Until.hasObject(By.text("Auto")), 8_000))

                    // Tap Auto pill -> opens 3-card sheet with unlocked Расширенные модели -> opens full Model Catalog!
                    device.findObject(By.text("Auto")).click()
                    assertTrue(device.wait(Until.hasObject(By.text("Расширенные модели")), 5_000))
                    assertFalse("Beta Premium Lifetime must NOT show Free lock caption", device.hasObject(By.text("Доступно с тарифами Lite, Pro и Ultra")))
                    clickText("Расширенные модели")
                    assertTrue(device.wait(Until.hasObject(By.text("Каталог моделей")), 10_000))
                    assertTrue(device.hasObject(By.text("OpenAI")))
                    assertTrue(device.hasObject(By.text("Anthropic")))
                    assertTrue(device.hasObject(By.text("Google")))
                    // Clean cards: NO technical API IDs or "Уровни: Min/Low" clutter!
                    assertFalse("API ID must be hidden from model cards", device.hasObject(By.textContains("gpt-6.2-astra")))
                    assertFalse("Technical levels line must be hidden from model cards", device.hasObject(By.textContains("Уровни:")))
                    capture("16-premium-model-catalog")

                    // Horizontally scroll the sticky category bar to bring DeepSeek & Локальные into center!
                    val googleChip = device.findObject(By.text("Google"))
                    assertNotNull("Google category pill missing", googleChip)
                    val chipY = googleChip!!.visibleBounds.centerY()
                    device.swipe(device.displayWidth * 3 / 4, chipY, device.displayWidth / 6, chipY, 24)
                    SystemClock.sleep(500)
                    capture("16a-after-scroll")
                    val dsObj = device.wait(Until.findObject(By.text("DeepSeek")), 5_000)
                    assertNotNull("DeepSeek category must be visible after horizontal scroll", dsObj)
                    val dsBounds = dsObj!!.visibleBounds
                    // Tap via Compose clickable parent center (or screen center if bounds are still clipped to right edge)
                    if (dsBounds.width() > 40) {
                        device.click(dsBounds.centerX(), dsBounds.centerY())
                    } else {
                        device.click(device.displayWidth / 2, chipY)
                    }
                    SystemClock.sleep(400)
                    capture("16b-catalog-deepseek")
                    assertTrue(
                        "Expected DeepSeek V4 Pro after selecting DeepSeek",
                        device.wait(Until.hasObject(By.textContains("DeepSeek V4 Pro")), 5_000)
                    )

                    // Scroll category bar back to Anthropic & pick Claude Fable 5.2
                    device.swipe(device.displayWidth / 5, chipY, device.displayWidth * 9 / 10, chipY, 24)
                    SystemClock.sleep(500)
                    val anthObj = device.wait(Until.findObject(By.text("Anthropic")), 5_000)
                    assertNotNull("Anthropic pill missing", anthObj)
                    anthObj!!.click()
                    assertTrue(device.wait(Until.hasObject(By.textContains("Claude Fable 5.2")), 5_000))
                    capture("16c-catalog-anthropic")
                    clickTextContains("Claude Fable 5.2")
                    assertTrue(device.wait(Until.hasObject(By.text("Fable 5.2")), 10_000))
                    assertTrue(device.wait(Until.hasObject(By.text("High")), 5_000))
                    capture("17-ai-chat-premium-fable-high")

                    // Open clean Reasoning Menu (Section 10/11) -> verify clean subtitle and ZERO technical API strings!
                    clickText("High")
                    assertTrue(device.wait(Until.hasObject(By.text("Уровень рассуждений")), 5_000))
                    assertTrue(device.hasObject(By.text("Выберите глубину анализа")))
                    assertTrue(device.hasObject(By.textContains("Minimal")))
                    assertTrue(device.hasObject(By.textContains("Low")))
                    assertTrue(device.hasObject(By.textContains("Medium")))
                    assertFalse("No technical thinkingLevel jargon allowed in Reasoning UI", device.hasObject(By.textContains("thinkingLevel")))
                    assertFalse("No technical → high jargon allowed in Reasoning UI", device.hasObject(By.textContains("→ high")))
                    capture("17b-clean-reasoning-sheet")
                    clickTextContains("Лёгкие рассуждения")
                    assertTrue(device.wait(Until.hasObject(By.text("Low")), 5_000))
                    capture("18-ai-chat-premium-fable-low")

                    // Verify per-profile Effort persistence: switch to GPT-6.2 Astra (High), then back to Fable 5.2 (still Low!)
                    clickText("Fable 5.2")
                    assertTrue(device.wait(Until.hasObject(By.text("Каталог моделей")), 8_000))
                    device.wait(Until.findObject(By.text("OpenAI")), 5_000)?.click()
                    assertTrue(device.wait(Until.hasObject(By.textContains("GPT-6.2 Astra")), 5_000))
                    clickTextContains("GPT-6.2 Astra")
                    assertTrue(device.wait(Until.hasObject(By.text("GPT-6.2 Astra")), 8_000))
                    assertTrue("GPT-6.2 Astra should keep its own default High level", device.wait(Until.hasObject(By.text("High")), 5_000))
                    clickText("GPT-6.2 Astra")
                    assertTrue(device.wait(Until.hasObject(By.text("Каталог моделей")), 8_000))
                    device.wait(Until.findObject(By.text("Anthropic")), 5_000)?.click()
                    assertTrue(device.wait(Until.hasObject(By.textContains("Claude Fable 5.2")), 5_000))
                    clickTextContains("Claude Fable 5.2")
                    assertTrue(device.wait(Until.hasObject(By.text("Fable 5.2")), 8_000))
                    assertTrue("Claude Fable 5.2 must persist its individual Low level", device.wait(Until.hasObject(By.text("Low")), 5_000))
                }
            }

            // 10. Verify Beta Tester status persists across fresh Activity launch when activated!
            val suppliedBetaKey = InstrumentationRegistry.getArguments().getString("test_beta_key").orEmpty().trim()
            if (suppliedBetaKey.isNotEmpty()) {
                val persisted = runBlocking { prefs.snapshot() }
                assertTrue("Beta Tester status must persist in DataStore", persisted.isBetaTesterLifetime)
                assertTrue("Beta Tester must have unlimited internal daily quota", persisted.localQuotaStatus().isUnlimited)
            }
        } finally {
            runBlocking { prefs.update { initialSettings } }
        }
    }

    @Test
    fun redesignedSubjectIconsAndAiWidgetCustomizerVisualAudit() {
        // Seed all representative school subjects into Room DB so we visually inspect EVERY redesigned icon!
        val db = androidx.room.Room.databaseBuilder(context, app.schoolflow.data.SchoolDatabase::class.java, "schoolflow.db")
            .addMigrations(
                app.schoolflow.data.MIGRATION_2_3,
                app.schoolflow.data.MIGRATION_3_4,
                app.schoolflow.data.MIGRATION_4_5,
                app.schoolflow.data.MIGRATION_5_6,
                app.schoolflow.data.MIGRATION_6_7,
                app.schoolflow.data.MIGRATION_7_8,
                app.schoolflow.data.MIGRATION_8_9
            ).build()
        val repo = app.schoolflow.data.SchoolRepository(db)
        val originalData = runBlocking { repo.snapshot() }
        val showcaseNames = listOf(
            "Алгебра", "Геометрия", "Математика", "Русский язык", "Литература", "История",
            "Физика", "Химия", "Биология", "География", "Информатика", "Английский язык",
            "Физкультура", "Вероятность и статистика", "Обществознание", "Музыка", "ИЗО",
            "Технология", "ОБЗР", "Астрономия", "Мой факультатив"
        )
        runBlocking {
            val existingNames = originalData.subjects.map { it.name }.toSet()
            val added = showcaseNames.filterNot { it in existingNames }.map { app.schoolflow.data.styledSubject(it) }
            if (added.isNotEmpty()) {
                repo.restore(originalData.copy(subjects = originalData.subjects + added))
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                device.openHome(context)

                // 1. Capture redesigned AMOLED subject icons in Settings -> Предметы (3 pages so every single icon is visible!)
                tapTab(R.string.nav_settings)
                assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_predmety))), 10_000))
                clickText(context.getString(R.string.copy_predmety))
                assertTrue(device.wait(Until.hasObject(By.text("Алгебра")), 8_000))
                capture("19-subjects-icons-amoled-1")
                device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 5, 22)
                SystemClock.sleep(350)
                capture("19b-subjects-icons-amoled-2")
                device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 5, 22)
                SystemClock.sleep(350)
                capture("19c-subjects-icons-amoled-3")
                device.pressBack()
                SystemClock.sleep(300)

                // 2. Open Settings -> Виджеты -> Настроить виджеты с помощью ИИ (Beta)
                assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_vidzhety))), 10_000))
                clickText(context.getString(R.string.copy_vidzhety))
                assertTrue(device.wait(Until.hasObject(By.text("Настроить виджеты с помощью ИИ (Beta)")), 10_000))
                capture("20-widget-manager-ai-entry")
                clickText("Настроить виджеты с помощью ИИ (Beta)")
                assertTrue(device.wait(Until.hasObject(By.text("Дизайнер виджетов")), 10_000))
                assertTrue(device.wait(Until.hasObject(By.text("Предпросмотр")), 6_000))
                assertTrue(device.hasObject(By.text("AMOLED")))
                assertTrue(device.hasObject(By.text("Minimal White")))
                assertTrue(device.hasObject(By.text("Liquid Glass")))
                assertFalse(device.hasObject(By.text("Цветной")))
                assertFalse(device.hasObject(By.text("Светлый")))
                assertTrue(device.hasObject(By.text("Выбранный")))
                assertTrue(device.hasObject(By.text("Все виджеты")))
                assertTrue(device.wait(Until.hasObject(By.text("Отправить")), 4_000))
                capture("21-widget-ai-customizer")
                device.pressBack()
                SystemClock.sleep(250)
                device.pressBack()
                SystemClock.sleep(300)

                // 3. Switch to Light theme and capture redesigned Subject icons in Light mode too!
                assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_vneshniy_vid))), 10_000))
                clickText(context.getString(R.string.copy_vneshniy_vid))
                assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.appearance_theme_light))), 5_000))
                clickText(context.getString(R.string.appearance_theme_light))
                SystemClock.sleep(300)
                device.pressBack()
                SystemClock.sleep(300)
                clickText(context.getString(R.string.copy_predmety))
                assertTrue(device.wait(Until.hasObject(By.text("Алгебра")), 8_000))
                capture("22-subjects-icons-light")
                device.pressBack()
                SystemClock.sleep(300)

                // Restore AMOLED theme
                clickText(context.getString(R.string.copy_vneshniy_vid))
                assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.appearance_theme_amoled))), 5_000))
                clickText(context.getString(R.string.appearance_theme_amoled))
                SystemClock.sleep(250)
            }
        } finally {
            runBlocking { repo.restore(originalData) }
            db.close()
        }
    }

    @Test
    fun lightThemeUniformAiButtonAndAutoChatVisualAudit() {
        ActivityScenario.launch(MainActivity::class.java).use {
            device.openHome(context)
            tapTab(R.string.nav_settings)
            assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_vneshniy_vid))), 10_000))
            clickText(context.getString(R.string.copy_vneshniy_vid))
            assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.appearance_theme_light))), 5_000))
            clickText(context.getString(R.string.appearance_theme_light))
            SystemClock.sleep(300)
            device.pressBack()
            SystemClock.sleep(300)

            tapTab(R.string.nav_schedule)
            assertTrue(device.wait(Until.hasObject(By.desc("Открыть School Flow AI 1.0")), 10_000))
            capture("13-light-schedule-ai-btn")

            device.findObject(By.desc("Открыть School Flow AI 1.0")).click()
            assertTrue(device.wait(Until.hasObject(By.text("Auto")), 10_000))
            capture("14-light-ai-chat-auto")
            device.findObject(By.text("Auto")).click()
            assertTrue(device.wait(Until.hasObject(By.text("Расширенные модели")), 5_000))
            capture("14b-light-3card-mode-sheet")
            device.pressBack()
            SystemClock.sleep(250)
            device.pressBack()
            SystemClock.sleep(300)

            // Restore AMOLED dark theme cleanly
            tapTab(R.string.nav_settings)
            assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.copy_vneshniy_vid))), 10_000))
            clickText(context.getString(R.string.copy_vneshniy_vid))
            assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.appearance_theme_amoled))), 5_000))
            clickText(context.getString(R.string.appearance_theme_amoled))
            SystemClock.sleep(250)
        }
    }

    @Test
    fun widgetConfigurationEnginePersistsAppliesRestoresAndRendersRealWidgetViews() = runBlocking {
        val widgetPrefs = app.schoolflow.widget.WidgetPreferences(context)
        val originalLib = widgetPrefs.snapshot()
        try {
            // Seed a shadowed custom instance #101 (AMOLED) to reproduce & prove the 1.7.7 fix on real Android DataStore + RemoteViews!
            val baseAmol = app.schoolflow.widget.WidgetStyle.forKind(app.schoolflow.widget.WidgetKind.WIDE)
                .theme(app.schoolflow.widget.WidgetPreset.AMOLED)
            widgetPrefs.edit {
                app.schoolflow.widget.WidgetLibrary(
                    legacyRead = true,
                    default = baseAmol,
                    byKind = mapOf(app.schoolflow.widget.WidgetKind.WIDE to baseAmol),
                    instances = mapOf(101 to baseAmol)
                )
            }
            val before = widgetPrefs.snapshot()
            widgetPrefs.saveBackup(before)

            val patchJson = """{"summary":"Liquid Glass с зелёным таймером","preset":"LIQUID_GLASS","backgroundOpacity":60,"cornerRadius":24,"timerColor":"#30D158","timerTextSize":26,"border":2,"applyToAll":true}"""
            val proposal = app.schoolflow.widget.WidgetAiCustomizer.applyValidatedPatch(baseAmol, patchJson, "Liquid Glass").getOrThrow()
            val installedSim = listOf(
                app.schoolflow.widget.InstalledWidgetInfo(101, app.schoolflow.widget.WidgetKind.WIDE, 260, 120, true)
            )
            val (nextLib, updatedIds, _) = app.schoolflow.widget.WidgetConfigurationPlanner.applyPatchToLibrary(
                library = before,
                installed = installedSim,
                patchJson = proposal.normalizedPatchJson,
                fallbackStyle = proposal.style,
                userPromptHint = "Liquid Glass",
                applyToAll = true
            )
            assertEquals(listOf(101), updatedIds)
            widgetPrefs.edit { nextLib }

            // Re-read fresh from DataStore (simulating app restart / reboot persistence!)
            val persisted = widgetPrefs.snapshot()
            val live101 = persisted.style(101, app.schoolflow.widget.WidgetKind.WIDE)!!
            assertEquals(app.schoolflow.widget.WidgetPreset.LIQUID_GLASS, live101.preset)
            assertEquals(0xFF30D158.toInt(), live101.colors[app.schoolflow.widget.WidgetInk.TIMER]?.argb)
            assertEquals(26, live101.text(app.schoolflow.widget.WidgetText.TIMER).size)
            assertEquals(24, live101.geometry.radius)

            // Render actual Android RemoteViews & inflate into real View hierarchy to prove ZERO crash/overlap!
            val now = java.time.ZonedDateTime.now()
            val sampleData = app.schoolflow.data.SchoolData(
                subjects = listOf(app.schoolflow.data.styledSubject("Алгебра")),
                lessons = listOf(
                    app.schoolflow.data.LessonEntity("w1", app.schoolflow.data.styledSubject("Алгебра").id, weekday = now.dayOfWeek.value, position = 1, startMinute = 8 * 60 + 30, endMinute = 9 * 60 + 15)
                )
            )
            val snap = app.schoolflow.widget.WidgetSnapshot(sampleData, sampleData.status(now))
            val renderer = app.schoolflow.widget.StyledWidgetRenderer(context)
            val rv = renderer.render(snap, live101, 260f, 120f, app.schoolflow.widget.WidgetTaps(), allowLive = true)
            val container = android.widget.FrameLayout(context)
            val inflated = rv.apply(context, container)
            assertNotNull("Rendered Liquid Glass RemoteViews failed to inflate", inflated)

            // Verify persistent restore from DataStore backup brings back exact original AMOLED style!
            val restored = widgetPrefs.readBackup()
            assertNotNull("Persistent widget backup missing in DataStore", restored)
            widgetPrefs.edit { restored!! }
            assertEquals(app.schoolflow.widget.WidgetPreset.AMOLED, widgetPrefs.snapshot().style(101, app.schoolflow.widget.WidgetKind.WIDE)!!.preset)
        } finally {
            widgetPrefs.edit { originalLib }
        }
    }

    @Test
    fun widgetDesignerAppliesTwoTurnsAndCancelsNextDraftAcrossRestart() {
        val prefs = AiPreferences(context)
        val widgets = app.schoolflow.widget.WidgetPreferences(context)
        val originalSettings = runBlocking { prefs.snapshot() }
        val originalWidgets = runBlocking { widgets.snapshot() }
        val originalThreads = runBlocking { prefs.widgetThreads.first() }
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val prompts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val patches = listOf(
            """{"summary":"Обновил скругление.","cornerRadius":22}""",
            """{"summary":"Увеличил таймер.","typography":{"TIMER":{"size":28}}}""",
            """{"summary":"Увеличил скругление.","cornerRadius":32}"""
        )
        val fixture = thread(isDaemon = true) {
            runCatching {
                for (patch in patches) server.accept().use { socket ->
                    val input = socket.getInputStream().buffered()
                    var marker = 0
                    val header = StringBuilder()
                    while (marker != 0x0d0a0d0a) {
                        val byte = input.read()
                        check(byte >= 0)
                        marker = (marker shl 8) or byte
                        header.append(byte.toChar())
                    }
                    val length = header.lineSequence().first { it.startsWith("Content-Length:", true) }
                        .substringAfter(':').trim().toInt()
                    val data = ByteArray(length)
                    java.io.DataInputStream(input).readFully(data)
                    prompts += String(data, Charsets.UTF_8)
                    val response = """{"candidates":[{"content":{"parts":[{"text":${JSONObject.quote(patch)}}]}}]}"""
                        .toByteArray(Charsets.UTF_8)
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().apply { write(headers.toByteArray()); write(response); flush() }
                }
            }
        }
        try {
            runBlocking {
                prefs.update {
                    it.copy(
                        cloudEnabled = true, serverUrl = "http://127.0.0.1:${server.localPort}",
                        account = AccountState(), quota = CloudQuotaState(), betaTesterActivated = false,
                        localCloudRequestsUsedToday = 0, completedCloudRequestIds = emptyList(),
                        localCloudQuotaDayIso = java.time.LocalDate.now().toString()
                    )
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun openDesigner() {
                    device.openHome(context)
                    tapTab(R.string.nav_settings)
                    clickText(context.getString(R.string.copy_vidzhety))
                    clickText("Настроить виджеты с помощью ИИ (Beta)")
                    assertTrue(device.wait(Until.hasObject(By.text("Дизайнер виджетов")), 10_000))
                }
                fun send(message: String, reply: String) {
                    val field = device.wait(Until.findObject(By.clazz("android.widget.EditText")), 6_000)
                    assertNotNull(field)
                    field.text = message
                    clickText("Отправить")
                    hideKeyboardIfOpen()
                    assertTrue("Ответ дизайнера: $reply", device.wait(Until.hasObject(By.textContains(reply)), 15_000))
                }
                fun previewButton(label: String) {
                    if (!device.hasObject(By.text(label))) {
                        device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4,
                            device.displayWidth / 2, device.displayHeight / 3, 18)
                    }
                    val button = device.wait(Until.findObject(By.text(label).enabled(true)), 8_000)
                    assertNotNull("Active action $label", button)
                    button!!.click()
                }

                openDesigner()
                send("Скругли углы", "Обновил скругление")
                send("Увеличь таймер", "Увеличил таймер")
                assertTrue(prompts[1].contains("Скругли углы"))
                previewButton("Применить")
                val confirmation = java.util.regex.Pattern.compile(".*(Дизайн (сохранён|успешно применён)|Конфигурация сохранена).*")
                assertTrue(device.wait(Until.hasObject(By.text(confirmation)), 10_000))
                val savedLibrary = runBlocking { widgets.snapshot() }
                val saved = requireNotNull((savedLibrary.instances.values + savedLibrary.byKind.values)
                    .firstOrNull { it.geometry.radius == 22 && it.text(app.schoolflow.widget.WidgetText.TIMER).size == 28 })
                assertEquals(22, saved.geometry.radius)
                assertEquals(28, saved.text(app.schoolflow.widget.WidgetText.TIMER).size)
                send("Увеличь скругление", "Увеличил скругление")
                previewButton("Отменить")
                assertTrue(device.wait(Until.hasObject(By.text("Черновик отменён.")), 8_000))
                assertEquals(savedLibrary, runBlocking { widgets.snapshot() })
                assertEquals(3, runBlocking { prefs.snapshot().localCloudRequestsUsedToday })
                scenario.recreate()
                if (!device.wait(Until.hasObject(By.text("Дизайнер виджетов")), 4_000)) openDesigner()
                assertTrue(device.wait(Until.hasObject(By.textContains("Увеличил скругление")), 6_000))
            }
        } finally {
            server.close()
            fixture.join(1_000)
            runBlocking {
                prefs.update { originalSettings }
                prefs.widgetThreads.first().keys.forEach { key ->
                    prefs.saveWidgetThread(key, originalThreads[key] ?: WidgetDesignThread())
                }
                widgets.edit { originalWidgets }
            }
        }
    }

    @Test
    fun finishedScheduleStartsWithSelectedDayAndUsesTheConfiguredSessionKind() {
        val db = androidx.room.Room.databaseBuilder(context, app.schoolflow.data.SchoolDatabase::class.java, "schoolflow.db")
            .addMigrations(app.schoolflow.data.MIGRATION_2_3, app.schoolflow.data.MIGRATION_3_4,
                app.schoolflow.data.MIGRATION_4_5, app.schoolflow.data.MIGRATION_5_6, app.schoolflow.data.MIGRATION_6_7, app.schoolflow.data.MIGRATION_7_8, app.schoolflow.data.MIGRATION_8_9)
            .build()
        val repo = app.schoolflow.data.SchoolRepository(db)
        val original = runBlocking { repo.snapshot() }
        val today = java.time.LocalDate.now()
        val subject = app.schoolflow.data.styledSubject("Геометрия")
        val schedule = original.copy(
            subjects = listOf(subject), overrides = emptyList(),
            lessons = (1..2).map {
                app.schoolflow.data.LessonEntity("schedule-audit-$it", subject.id, weekday = today.dayOfWeek.value,
                    position = it, startMinute = it * 2, endMinute = it * 2 + 1)
            },
            config = original.config.copy(
                studyDays = original.config.studyDays + today.dayOfWeek.value,
                sessionKind = app.schoolflow.data.SessionKind.LESSONS,
                animations = false
            )
        )
        try {
            val cases = listOf(app.schoolflow.data.SessionKind.LESSONS to "Уроков: 2",
                app.schoolflow.data.SessionKind.PAIRS to "Пар: 2")
            for ((kind, count) in cases) {
                runBlocking { repo.restore(schedule.copy(config = schedule.config.copy(sessionKind = kind))) }
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.openHome(context)
                    assertTrue(device.wait(Until.hasObject(By.text(count)), 8_000))
                    assertTrue(device.hasObject(By.textContains("Геометрия")))
                    val completed = if (kind == app.schoolflow.data.SessionKind.LESSONS) "Завершён" else "Завершена"
                    assertTrue(device.hasObject(By.text(completed)))
                    assertFalse(device.hasObject(By.text("День завершён")))
                    assertFalse(device.hasObject(By.text("Уроки закончились")))
                    assertFalse(device.hasObject(By.text("Занятий: 2")))
                    assertFalse(device.hasObject(By.text("Пары закончились")))
                    capture("compact-schedule-${kind.name.lowercase()}")
                }
            }
        } finally {
            runBlocking { repo.restore(original) }
            db.close()
        }
    }

    @Test
    fun sharedQuotaPersistsOneChargePerRequestAndResetsNextDay() = runBlocking {
        val prefs = AiPreferences(context)
        val original = prefs.snapshot()
        val day = java.time.LocalDate.now()
        try {
            prefs.update {
                it.copy(account = AccountState(), quota = CloudQuotaState(), betaTesterActivated = false,
                    localCloudQuotaDayIso = day.toString(), localCloudRequestsUsedToday = 49,
                    completedCloudRequestIds = emptyList())
            }
            val ticket = prefs.acquireCloudQuotaSlot(day, "designer-and-chat-retry") as QuotaReservation.Acquired
            assertTrue(prefs.acquireCloudQuotaSlot(day, "parallel-turn") is QuotaReservation.Exhausted)
            prefs.commitReservation(ticket, day)
            val reopen = AiPreferences(context)
            val retry = reopen.acquireCloudQuotaSlot(day, "designer-and-chat-retry") as QuotaReservation.Acquired
            reopen.commitReservation(retry, day)
            assertEquals(50, reopen.currentStatus(day).usedToday)
            assertEquals(50, reopen.currentStatus(day.plusDays(1)).remainingToday)
        } finally {
            prefs.update { original }
        }
    }

    @Test
    fun v178AccessGatesCloudUiAndWidgetDesignerVisualAudit() {
        val prefs = AiPreferences(context)
        val widgets = app.schoolflow.widget.WidgetPreferences(context)
        val originalSettings = runBlocking { prefs.snapshot() }
        val originalThreads = runBlocking { prefs.widgetThreads.first() }
        val originalWidgets = runBlocking { widgets.snapshot() }

        try {
            // 1. Free tier: hidden clutter blocks + hidden developer-only sections + removed agent toggle
            runBlocking {
                prefs.update {
                    AiSettingsState(
                        cloudEnabled = true,
                        developerPreviewEnabled = true
                    )
                }
                prefs.widgetThreads.first().keys.forEach { k -> prefs.saveWidgetThread(k, WidgetDesignThread()) }
                widgets.edit { app.schoolflow.widget.WidgetLibrary(legacyRead = true) }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                device.openHome(context)
                tapTab(R.string.nav_settings)
                assertTrue(device.wait(Until.hasObject(By.text("Аккаунт")), 10_000))
                assertTrue(device.hasObject(By.text("Войти через Google")))
                capture("v18-00-settings-top-account")
                scrollAndClickText("Искусственный интеллект")
                assertTrue(device.wait(Until.hasObject(By.text("Ассистент и режимы")), 8_000))
                assertFalse(device.hasObject(By.text("Доступ ИИ-агента к данным приложения")))
                assertFalse(device.hasObject(By.text("Диагностика устройства")))
                assertFalse(device.hasObject(By.text("Экспериментальные настройки")))
                assertFalse(device.hasObject(By.textContains("Developer Preview")))
                capture("v178-01-ai-hub-free")

                clickText("Аккаунт и облачное подключение")
                assertTrue(device.wait(Until.hasObject(By.text("Аккаунт")), 8_000))
                assertTrue("Google Sign-In button must be shown when signed out", device.wait(Until.hasObject(By.text("Войти через Google")), 6_000))
                assertFalse("No email/password login allowed in 1.8", device.hasObject(By.text("Пароль")))
                assertFalse("Облачный сервер School Flow must be hidden", device.hasObject(By.text("Облачный сервер School Flow")))
                assertFalse("Категории доступа must be hidden", device.hasObject(By.textContains("Категории доступа")))
                capture("v18-02-account-google-signin")
                device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 5, 20)
                SystemClock.sleep(300)
                assertTrue("Tier limits card must be visible", device.hasObject(By.text("Тариф и лимиты ИИ")))
                assertFalse("Облачный сервер School Flow must remain hidden after scroll", device.hasObject(By.text("Облачный сервер School Flow")))
                assertFalse("Категории доступа must remain hidden after scroll", device.hasObject(By.textContains("Категории доступа")))
                capture("v18-02b-account-tiers-bottom")
                device.pressBack()
                assertTrue(device.wait(Until.hasObject(By.text("Локальные модели")), 8_000))

                clickText("Локальные модели")
                assertTrue(device.wait(Until.hasObject(By.text("Локальные модели")), 8_000))
                assertFalse("Device diagnostics button must be hidden in Local Models on Free", device.hasObject(By.textContains("диагностику устройства")))
                assertFalse(device.hasObject(By.desc("Диагностика устройства")))
                capture("v178-03-local-models-free")
            }

            // 2. Beta Premium Lifetime WITHOUT developer key: STILL must NOT see developer-only sections!
            runBlocking {
                prefs.update {
                    AiSettingsState(
                        cloudEnabled = true,
                        betaTesterActivated = true,
                        betaTesterRole = BetaAccessRole.BETA_TESTER.name
                    )
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                device.openHome(context)
                tapTab(R.string.nav_settings)
                scrollAndClickText("Искусственный интеллект")
                assertTrue(device.wait(Until.hasObject(By.text("Каталог моделей")), 8_000))
                assertFalse(device.hasObject(By.text("Доступ ИИ-агента к данным приложения")))
                assertFalse("Beta Premium without dev key must NOT see Диагностика устройства", device.hasObject(By.text("Диагностика устройства")))
                assertFalse("Beta Premium without dev key must NOT see Экспериментальные настройки", device.hasObject(By.text("Экспериментальные настройки")))
                assertFalse("Beta Premium without dev key must NOT see Developer Preview", device.hasObject(By.textContains("Developer Preview")))
                capture("v178-04-ai-hub-beta-no-dev")
            }

            // 3. Developer Key active: developer-only sections visible + full Widget Designer audit
            runBlocking {
                prefs.update {
                    AiSettingsState(
                        cloudEnabled = true,
                        serverUrl = "",
                        developerServerVerified = true,
                        developerKeyPrefix = "SF-DEV-AUDIT",
                        account = AccountState(signedIn = true, email = "dev@schoolflow.local", tier = SubscriptionTier.DEVELOPER)
                    )
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                device.openHome(context)
                tapTab(R.string.nav_settings)
                scrollAndClickText("Искусственный интеллект")
                assertTrue(device.wait(Until.hasObject(By.text("Диагностика устройства")), 8_000))
                device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 4, 18)
                SystemClock.sleep(300)
                assertTrue("Developer key MUST reveal Экспериментальные настройки", device.wait(Until.hasObject(By.text("Экспериментальные настройки")), 6_000))
                assertTrue("Developer key MUST reveal Developer Preview", device.hasObject(By.textContains("Developer Preview")))
                capture("v178-05-ai-hub-developer")
                device.pressBack()
                assertTrue(device.wait(Until.hasObject(By.text("School Flow AI")), 8_000))

                // Open Widget Designer
                scrollUpToText(context.getString(R.string.copy_vidzhety))
                clickText(context.getString(R.string.copy_vidzhety))
                assertTrue(device.wait(Until.hasObject(By.text("Настроить виджеты с помощью ИИ (Beta)")), 8_000))
                clickText("Настроить виджеты с помощью ИИ (Beta)")
                assertTrue(device.wait(Until.hasObject(By.text("Дизайнер виджетов")), 10_000))
                assertTrue(device.wait(Until.hasObject(By.text("Дизайнер")), 6_000))
                assertTrue(device.wait(Until.hasObject(By.text("Предпросмотр")), 6_000))
                assertTrue(device.hasObject(By.text("AMOLED")))
                assertTrue(device.hasObject(By.text("Minimal White")))
                assertTrue(device.hasObject(By.text("Liquid Glass")))
                capture("v178-06-designer-amoled")

                // Switch to Minimal White theme
                clickText("Minimal White")
                if (!device.wait(Until.hasObject(By.text("Применить")), 3_000)) {
                    device.drag(device.displayWidth / 2, device.displayHeight * 3 / 5, device.displayWidth / 2, device.displayHeight * 2 / 5, 35)
                }
                assertTrue(device.wait(Until.hasObject(By.text("Применить")), 6_000))
                assertTrue(device.hasObject(By.text("Отменить")))
                assertTrue(device.hasObject(By.text("Доработать")))
                capture("v178-07-designer-minimal-white")

                // Switch to Liquid Glass theme
                clickText("Liquid Glass")
                SystemClock.sleep(450)
                capture("v178-08-designer-liquid-glass")

                // Switch back to AMOLED & open Model Picker inside Widget Designer
                clickText("AMOLED")
                SystemClock.sleep(350)
                clickText("Auto")
                assertTrue(device.wait(Until.hasObject(By.text("Модель дизайнера")), 6_000))
                assertTrue(device.wait(Until.hasObject(By.text("Claude Fable 5.2")), 6_000))
                assertTrue(device.hasObject(By.text("GPT-6.2 Astra")))
                capture("v178-09-designer-model-picker")

                clickText("Claude Fable 5.2")
                assertTrue(device.wait(Until.hasObject(By.text("Claude Fable 5.2")), 6_000))
                capture("v178-10-designer-model-selected")
            }

            // 4. Direct 1:1 high-DPI bitmap dumps of the actual WIDE widget in AMOLED, Minimal White & Liquid Glass
            //    to inspect every single text element's font and soft glow pixel by pixel!
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val renderer = app.schoolflow.widget.StyledWidgetRenderer(context)
                val now = java.time.ZonedDateTime.parse("2026-12-07T08:30:00+03:00[Europe/Moscow]")
                val snapshot = app.schoolflow.ui.previewSnapshot(
                    app.schoolflow.data.SchoolData(), now, app.schoolflow.ui.PreviewMoment.LEFT_7,
                    context.getString(R.string.widget_preview_sample_math), false, 6
                )
                val outDir = File(context.externalCacheDir ?: context.cacheDir, "audit177").apply { mkdirs() }
                val base = app.schoolflow.widget.WidgetStyle.forKind(app.schoolflow.widget.WidgetKind.WIDE)
                val presets = listOf(
                    "amoled" to base.designerTheme(app.schoolflow.widget.WidgetPreset.AMOLED),
                    "minimal_white" to base.designerTheme(app.schoolflow.widget.WidgetPreset.SNOW),
                    "liquid_glass" to base.designerTheme(app.schoolflow.widget.WidgetPreset.LIQUID_GLASS)
                )
                val density = context.resources.displayMetrics.density
                val wPx = (240 * density).toInt()
                val hPx = (128 * density).toInt()
                presets.forEach { (name, style) ->
                    val rv = renderer.render(snapshot, style, 240f, 128f, preview = true)
                    val host = android.widget.FrameLayout(context)
                    val view = rv.apply(context, host)
                    view.measure(
                        android.view.View.MeasureSpec.makeMeasureSpec(wPx, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(hPx, android.view.View.MeasureSpec.EXACTLY)
                    )
                    view.layout(0, 0, wPx, hPx)
                    val pad = (16 * density).toInt()
                    val bmp = android.graphics.Bitmap.createBitmap(wPx + pad * 2, hPx + pad * 2, android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(bmp)
                    canvas.drawColor(android.graphics.Color.BLACK)
                    canvas.translate(pad.toFloat(), pad.toFloat())
                    view.draw(canvas)
                    File(outDir, "v178-widget-closeup-$name.png").outputStream().use {
                        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                    bmp.recycle()
                }
            }
        } finally {
            runBlocking {
                prefs.update { originalSettings }
                prefs.widgetThreads.first().keys.forEach { k ->
                    prefs.saveWidgetThread(k, originalThreads[k] ?: WidgetDesignThread())
                }
                widgets.edit { originalWidgets }
            }
        }
    }

    private fun hideKeyboardIfOpen() {
        val ime = runCatching { device.executeShellCommand("dumpsys input_method") }.getOrDefault("")
        if (ime.contains("mInputShown=true") || device.hasObject(By.pkg("com.google.android.inputmethod.latin"))) {
            device.pressBack()
            SystemClock.sleep(450)
        }
    }

    private fun scrollAndClickText(label: String) {
        val topSafe = device.displayHeight / 6
        val bottomSafe = device.displayHeight * 3 / 4
        val cx = device.displayWidth / 2
        repeat(8) {
            val obj = device.findObject(By.text(label))
            if (obj != null) {
                val cy = obj.visibleBounds.centerY()
                if (cy in topSafe..bottomSafe) {
                    assertTrue(device.click(obj.visibleBounds.centerX(), cy))
                    return
                }
                if (cy < topSafe) {
                    device.drag(cx, device.displayHeight * 2 / 5, cx, device.displayHeight * 3 / 5, 40)
                } else {
                    device.drag(cx, device.displayHeight * 3 / 5, cx, device.displayHeight * 2 / 5, 40)
                }
            } else {
                device.drag(cx, device.displayHeight * 3 / 5, cx, device.displayHeight * 2 / 5, 40)
            }
            SystemClock.sleep(300)
        }
        clickText(label)
    }

    private fun scrollUpToText(label: String) {
        val topSafe = device.displayHeight / 6
        val bottomSafe = device.displayHeight * 3 / 4
        val cx = device.displayWidth / 2
        repeat(8) {
            val obj = device.findObject(By.text(label))
            if (obj != null && obj.visibleBounds.centerY() in topSafe..bottomSafe) return
            device.drag(cx, device.displayHeight * 2 / 5, cx, device.displayHeight * 3 / 5, 40)
            SystemClock.sleep(300)
        }
        assertTrue("Missing scrolled text: $label", device.wait(Until.hasObject(By.text(label)), 6_000))
    }

    private fun clickText(label: String) {
        if (!device.hasObject(By.text(label))) {
            hideKeyboardIfOpen()
        }
        val obj = device.wait(Until.findObject(By.text(label)), 5_000)
        assertNotNull("Missing clickable text: $label", obj)
        val b = obj!!.visibleBounds
        assertTrue(device.click(b.centerX(), b.centerY()))
    }

    private fun clickTextContains(snippet: String) {
        if (!device.hasObject(By.textContains(snippet))) {
            hideKeyboardIfOpen()
        }
        val obj = device.wait(Until.findObject(By.textContains(snippet)), 5_000)
        assertNotNull("Missing clickable text containing: $snippet", obj)
        val b = obj!!.visibleBounds
        assertTrue(device.click(b.centerX(), b.centerY()))
    }

    private fun tapTab(tab: Int) {
        val label = context.getString(tab)
        assertTrue("Missing tab: $label", device.wait(Until.hasObject(By.text(label)), 15_000))
        val bounds = device.findObjects(By.text(label)).maxBy { it.visibleBounds.centerY() }.visibleBounds
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun capture(name: String) {
        SystemClock.sleep(350)
        val dir = File(context.externalCacheDir ?: context.cacheDir, "audit177").apply { mkdirs() }
        assertTrue(device.takeScreenshot(File(dir, "$name.png")))
    }
}
