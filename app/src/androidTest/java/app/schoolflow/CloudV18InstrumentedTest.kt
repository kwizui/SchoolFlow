package app.schoolflow

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.ai.*
import app.schoolflow.auth.*
import app.schoolflow.data.*
import app.schoolflow.sync.*
import app.schoolflow.widget.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class CloudV18InstrumentedTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class MiniHttpServer(
        private val handler: (method: String, path: String, headers: Map<String, String>, body: String) -> Pair<Int, String>
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val baseUrl: String get() = "http://127.0.0.1:$port"
        private val running = AtomicBoolean(true)
        private val worker = thread(start = true, isDaemon = true) {
            while (running.get()) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                runCatching {
                    client.use { sock ->
                        val input = sock.getInputStream().buffered()
                        var marker = 0
                        val hdrBuf = StringBuilder()
                        while (marker != 0x0D0A0D0A) {
                            val b = input.read()
                            if (b < 0) return@use
                            marker = (marker shl 8) or b
                            hdrBuf.append(b.toChar())
                        }
                        val lines = hdrBuf.toString().split("\r\n").filter { it.isNotEmpty() }
                        val first = lines.firstOrNull().orEmpty().split(" ")
                        val method = first.getOrElse(0) { "GET" }
                        val path = first.getOrElse(1) { "/" }
                        val headers = mutableMapOf<String, String>()
                        lines.drop(1).forEach { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                            }
                        }
                        val len = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(len)
                        if (len > 0) DataInputStream(input).readFully(bodyBytes)
                        val body = String(bodyBytes, Charsets.UTF_8)
                        val (code, respBody) = handler(method, path, headers, body)
                        val reason = when (code) {
                            200 -> "OK"
                            401 -> "Unauthorized"
                            501 -> "Not Implemented"
                            else -> "Error"
                        }
                        val payload = respBody.toByteArray(Charsets.UTF_8)
                        val respHdr = "HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(respHdr.toByteArray(Charsets.UTF_8))
                            write(payload)
                            flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            runCatching { worker.join(1_000) }
        }
    }

    @Test
    fun androidKeystoreEncryptsSessionTokensAndNeverWritesPlaintextToDisk() {
        val store = SecureTokenStore(context)
        val original = store.load()
        try {
            val secretAccess = "sf-super-secret-access-token-987654321"
            val secretRefresh = "sf-super-secret-refresh-token-123456789"
            val sample = StoredSessionTokens(
                accessToken = secretAccess,
                accessTokenExpiresAtMs = System.currentTimeMillis() + 900_000L,
                refreshToken = secretRefresh,
                refreshTokenExpiresAtMs = System.currentTimeMillis() + 86_400_000L,
                sessionId = "sess-keystore-1",
                userId = "usr-keystore-1",
                googleSub = "google-sub-keystore-1",
                deviceId = store.getOrCreateDeviceId()
            )
            store.save(sample)

            val loaded = store.load()
            assertEquals(sample, loaded)
            assertEquals(sample.deviceId, store.getOrCreateDeviceId())

            // Verify raw SharedPreferences file on disk does NOT contain plaintext tokens!
            val prefsFile = File(context.applicationInfo.dataDir, "shared_prefs/schoolflow_secure_session_v1.xml")
            assertTrue("Expected encrypted prefs file on disk", prefsFile.exists())
            val rawXml = prefsFile.readText()
            assertFalse("Plaintext access token leaked to disk!", rawXml.contains(secretAccess))
            assertFalse("Plaintext refresh token leaked to disk!", rawXml.contains(secretRefresh))

            store.clear()
            assertNull(store.load())
        } finally {
            if (original != null) store.save(original) else store.clear()
        }
    }

    @Test
    fun sessionManagerRestoresRotatesTokensOn401HandlesOfflineAndDeletesAccount() = runBlocking {
        val prefs = AiPreferences(context)
        val originalSettings = prefs.snapshot()
        val store = SecureTokenStore(context)
        val originalTokens = store.load()

        val refreshCount = AtomicInteger(0)
        val seenPaths = CopyOnWriteArrayList<String>()
        val deleted = AtomicBoolean(false)

        fun profileJson(tier: String = "PRO", status: String = "ACTIVE") = """
            {
              "user": {
                "id": "usr-sub-42",
                "googleSub": "google-sub-42",
                "email": "student@gmail.com",
                "displayName": "Студент Тест",
                "avatarUrl": "",
                "tier": "$tier",
                "licenseCategory": "$tier"
              },
              "entitlement": { "tier": "$tier", "licenseCategory": "$tier" },
              "subscription": {
                "id": "sub-1",
                "tier": "$tier",
                "status": "$status",
                "provider": "none",
                "activatedAtEpochMs": 1765500000000,
                "autoRenew": false
              },
              "quota": {
                "usedToday": 3,
                "dailyLimit": 250,
                "remainingToday": 247,
                "unlimitedDailyRequests": false,
                "resetAtEpochMs": 1765600000000,
                "maxImages": 4,
                "chatHistory": true,
                "cloudScheduleImport": true,
                "experimentalProfiles": true,
                "allReasoningLevels": true
              },
              "sync": { "latestSeq": 5, "hasCloudData": true },
              "paymentProviderConfigured": false,
              "plans": []
            }
        """.trimIndent()

        val server = MiniHttpServer { method, path, headers, _ ->
            seenPaths += "$method $path"
            val auth = headers["authorization"].orEmpty()
            when {
                method == "POST" && path == "/v1/auth/google" -> 200 to """
                    {
                      "isNewAccount": true,
                      "sessionId": "s1",
                      "deviceId": "d1",
                      "accessToken": "acc-initial",
                      "accessTokenExpiresAtMs": ${System.currentTimeMillis() + 600_000L},
                      "refreshToken": "ref-initial",
                      "refreshTokenExpiresAtMs": ${System.currentTimeMillis() + 86_400_000L},
                      "user": { "id": "usr-sub-42", "googleSub": "google-sub-42", "email": "student@gmail.com", "displayName": "Студент Тест", "tier": "PRO" },
                      "entitlement": { "tier": "PRO", "licenseCategory": "Pro" },
                      "sync": { "latestSeq": 0, "hasCloudData": false }
                    }
                """.trimIndent()

                method == "POST" && path == "/v1/auth/refresh" -> {
                    val n = refreshCount.incrementAndGet()
                    200 to """
                        {
                          "sessionId": "s1",
                          "deviceId": "d1",
                          "accessToken": "acc-rotated-$n",
                          "accessTokenExpiresAtMs": ${System.currentTimeMillis() + 600_000L},
                          "refreshToken": "ref-rotated-$n",
                          "refreshTokenExpiresAtMs": ${System.currentTimeMillis() + 86_400_000L},
                          "user": { "id": "usr-sub-42", "googleSub": "google-sub-42", "email": "student@gmail.com", "displayName": "Студент Тест", "tier": "PRO" }
                        }
                    """.trimIndent()
                }

                method == "GET" && path == "/v1/account/profile" -> {
                    if (auth == "Bearer acc-initial") {
                        401 to """{"error":"token_expired","message":"Expired"}"""
                    } else {
                        200 to profileJson("PRO")
                    }
                }

                method == "GET" && path == "/v1/subscriptions/status" -> 200 to """{"plans":[],"paymentProviderConfigured":false}"""
                method == "POST" && path == "/v1/subscriptions/verify" -> 501 to """{"error":"payment_provider_not_configured","message":"Платёжный провайдер не настроен"}"""
                method == "POST" && path == "/v1/subscriptions/restore" -> 200 to """{"restored":true}"""
                method == "GET" && path == "/v1/account/export" -> 200 to """{"user":{"id":"usr-sub-42"},"subjects":[]}"""
                method == "DELETE" && path == "/v1/account" -> {
                    deleted.set(true)
                    200 to """{"deleted":true}"""
                }
                else -> 200 to """{}"""
            }
        }

        try {
            store.clear()
            prefs.update { it.copy(serverUrl = server.baseUrl, account = AccountState()) }
            val sessionMgr = CloudSessionManager(store, GoogleAuthManager(), prefs, OkHttpClient())

            // 1. Complete Google sign-in
            val signIn = sessionMgr.completeGoogleIdTokenSignIn("mock-google-id-token", "mock-nonce")
            assertTrue("Expected sign-in success: $signIn", signIn is CloudApiResult.Success)
            val outcome = (signIn as CloudApiResult.Success).data
            assertTrue(outcome.isNewAccount)
            assertEquals("usr-sub-42", outcome.profile.userId)
            assertEquals("google-sub-42", outcome.profile.googleSub)
            assertEquals("", prefs.snapshot().account.token) // Tokens live ONLY in Keystore, NEVER plaintext DataStore!
            assertEquals("acc-initial", store.load()?.accessToken)

            // 2. Restore session on launch: initial access token gets 401 -> automatic refresh rotation -> succeeds!
            val restored = sessionMgr.restoreSessionOnLaunch()
            assertTrue("Expected auto-refresh & restore success: $restored", restored is CloudApiResult.Success)
            assertEquals(1, refreshCount.get())
            assertEquals("acc-rotated-1", store.load()?.accessToken)
            assertEquals("ref-rotated-1", store.load()?.refreshToken)

            // 3. Payment verify returns honest HTTP 501 (never fakes paid purchase!)
            val payRes = sessionMgr.verifyPurchase("google_play", "tok", "pro_monthly")
            assertTrue(payRes is CloudApiResult.Error)
            assertEquals(501, (payRes as CloudApiResult.Error).httpCode)

            // 4. Data export works cleanly
            val exportRes = sessionMgr.exportAccountDataJson()
            assertTrue(exportRes is CloudApiResult.Success)
            assertTrue((exportRes as CloudApiResult.Success).data.contains("usr-sub-42"))

            // 5. Offline resilience: close server -> session stays intact locally without crashing!
            server.close()
            val offlineRes = sessionMgr.fetchAccountProfile()
            assertTrue(offlineRes is CloudApiResult.Error)
            assertEquals("network_error", (offlineRes as CloudApiResult.Error).code)
            assertNotNull("Offline failure must NOT wipe local Keystore session", store.load())

            // 6. Reopen server and permanently delete account
            val server2 = MiniHttpServer { method, path, _, _ ->
                if (method == "DELETE" && path == "/v1/account") {
                    deleted.set(true)
                    200 to """{"deleted":true}"""
                } else 200 to """{}"""
            }
            server2.use {
                prefs.update { it.copy(serverUrl = server2.baseUrl) }
                val delRes = sessionMgr.deleteAccount()
                assertTrue(delRes is CloudApiResult.Success)
                assertTrue(deleted.get())
                assertNull(store.load())
                assertFalse(prefs.snapshot().account.signedIn)
            }
        } finally {
            server.close()
            if (originalTokens != null) store.save(originalTokens) else store.clear()
            prefs.update { originalSettings }
        }
    }

    @Test
    fun cloudSyncEngineIncrementalDeltaOfflineQueueWidgetRestoreAndLocalChatPrivacy() = runBlocking {
        org.junit.Assume.assumeTrue(BuildConfig.IS_DEVELOPER_EDITION)
        val dbName = "schoolflow-sync-v18-test.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName)
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        val repo = SchoolRepository(db)
        val aiPrefs = AiPreferences(context)
        val widgetPrefs = WidgetPreferences(context)
        val store = SecureTokenStore(context)
        val originalAi = aiPrefs.snapshot()
        val originalWidgets = widgetPrefs.snapshot()
        val originalTokens = store.load()

        val pushedChanges = CopyOnWriteArrayList<JsonObject>()
        val networkOnline = AtomicBoolean(true)
        val cloudHasData = AtomicBoolean(false)
        val malformedAck = AtomicBoolean(false)
        val stuckCursor = AtomicBoolean(false)
        val splitLessons = AtomicBoolean(false)
        val serverSeq = AtomicInteger(1)
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        val liquidStyle = WidgetStyle.forKind(WidgetKind.WIDE).designerTheme(WidgetPreset.LIQUID_GLASS)
        val liquidPayloadJson = WidgetStyleFormat.encodeStyle(liquidStyle)
        val ownerKey = "user:usr-sync-1"

        val server = MiniHttpServer { method, path, _, body ->
            when {
                path == "/v1/sync/state" -> 200 to """{"hasCloudData":${cloudHasData.get()},"counts":{}}"""
                method == "POST" && path == "/v1/sync/push" -> {
                    if (malformedAck.get()) return@MiniHttpServer 200 to """{"applied":[],"conflicts":[],"skipped":[]}"""
                    val obj = json.parseToJsonElement(body).jsonObject
                    val changes = obj["changes"]?.jsonArray.orEmpty()
                    val applied = buildJsonArray {
                        changes.forEach { el ->
                            val c = el.jsonObject
                            pushedChanges += c
                            add(buildJsonObject {
                                put("entityType", c["entityType"]!!.jsonPrimitive.content)
                                put("entityClientId", c["entityClientId"]!!.jsonPrimitive.content)
                                put("version", 1)
                                put("serverSeq", serverSeq.incrementAndGet())
                            })
                        }
                    }
                    200 to buildJsonObject {
                        put("applied", applied)
                        put("conflicts", buildJsonArray {})
                        put("latestSeq", serverSeq.get())
                    }.toString()
                }
                method == "GET" && path.startsWith("/v1/sync/pull") -> {
                    val since = path.substringAfter("sinceSeq=").substringBefore('&').toLong()
                    if (splitLessons.get()) {
                        val page = if (since < 12) {
                            """{"hasMore":true,"nextSeq":12,"latestSeq":13,"changes":[
                               {"seq":10,"deviceId":"peer","entityType":"subject","entityClientId":"remote-sub","operation":"UPSERT",
                                "version":1,"payload":{"name":"Геометрия","color":3,"icon":"book"}},
                               {"seq":11,"deviceId":"peer","entityType":"lesson","entityClientId":"remote-first","operation":"UPSERT",
                                "version":1,"payload":{"subjectId":"remote-sub","weekday":1,"position":1,"startMinute":480,"endMinute":525}},
                               {"seq":12,"deviceId":"peer","entityType":"break","entityClientId":"brk:remote-first","operation":"UPSERT",
                                "version":1,"payload":{"lessonClientId":"remote-first","startMinute":525,"endMinute":535}}
                            ]}"""
                        } else {
                            """{"hasMore":false,"nextSeq":13,"latestSeq":13,"changes":[
                               {"seq":13,"deviceId":"peer","entityType":"lesson","entityClientId":"remote-second","operation":"UPSERT",
                                "version":1,"payload":{"subjectId":"remote-sub","weekday":1,"position":2,"startMinute":535,"endMinute":580}}
                            ]}"""
                        }
                        return@MiniHttpServer 200 to page
                    }
                    200 to buildJsonObject {
                        put("changes", buildJsonArray {})
                        put("nextSeq", since)
                        put("latestSeq", serverSeq.get())
                        put("hasMore", stuckCursor.get())
                    }.toString()
                }
                method == "GET" && path == "/v1/sync/snapshot" -> {
                    200 to buildJsonObject {
                        put("latestSeq", 25)
                        put("subjects", buildJsonArray {
                            add(buildJsonObject {
                                put("clientId", "sub-cloud-1")
                                put("name", "Астрономия")
                                put("color", 3)
                                put("icon", "subject_astronomy")
                            })
                        })
                        put("schedules", buildJsonArray {})
                        put("lessons", buildJsonArray {})
                        put("grades", buildJsonArray {})
                        put("homework", buildJsonArray {})
                        put("widgetConfigs", buildJsonArray {
                            add(buildJsonObject {
                                put("clientId", "kind:WIDE")
                                put("scope", "KIND")
                                put("widgetKind", "WIDE")
                                put("styleJson", liquidPayloadJson)
                            })
                        })
                        put("chats", buildJsonArray {})
                        put("messages", buildJsonArray {})
                    }.toString()
                }
                else -> 200 to "{}"
            }
        }

        try {
            store.save(
                StoredSessionTokens(
                    accessToken = "sync-acc-1",
                    accessTokenExpiresAtMs = System.currentTimeMillis() + 600_000L,
                    refreshToken = "sync-ref-1",
                    refreshTokenExpiresAtMs = System.currentTimeMillis() + 86_400_000L,
                    sessionId = "sync-s1",
                    userId = "usr-sync-1",
                    googleSub = "sub-sync-1",
                    deviceId = "dev-sync-1"
                )
            )
            aiPrefs.update {
                it.copy(
                    serverUrl = server.baseUrl,
                    cloudSyncLocalChatsConsent = false,
                    account = AccountState(signedIn = true, userId = "usr-sync-1", email = "sync@gmail.com", tier = SubscriptionTier.PRO)
                )
            }
            val transport = OkHttpClient.Builder().addInterceptor { chain ->
                if (!networkOnline.get()) throw java.io.IOException("Test connection is offline")
                chain.proceed(chain.request())
            }.build()
            val sessionMgr = CloudSessionManager(store, GoogleAuthManager(), aiPrefs, transport)
            val bgUpdates = BackgroundUpdates(context, repo, ReminderDeliveryState(context), widgetPrefs, StyledWidgetRenderer(context))
            db.sync().putState(SyncStateEntity(ownerKey, localDataMigrated = true))
            val engine = CloudSyncEngine(context, db, repo, widgetPrefs, aiPrefs, bgUpdates, sessionMgr)

            // 1. Seed base subject & grade -> verify incremental diff enqueues ONLY the new grade!
            val math = styledSubject("Алгебра").copy(id = "sub-math")
            val base = SchoolData(subjects = listOf(math), gradeTypes = standardTypes)
            val withGrade = base.copy(
                grades = listOf(GradeEntity("g-inc-1", math.id, 5, 1.0, "answer", LocalDate.of(2026, 12, 12).toEpochDay(), "У доски"))
            )
            engine.enqueueSchoolDataDiff(base, withGrade, flush = false)
            val queued = db.sync().pendingForOwner(ownerKey)
            assertEquals("Incremental diff MUST enqueue ONLY the 1 changed grade, NOT full DB", 1, queued.size)
            assertEquals("grade", queued.single().entityType)
            assertEquals("g-inc-1", queued.single().entityClientId)

            // 2. Local private AI chat privacy guard: LOCAL chat MUST NOT be queued, CLOUD chat MUST be queued!
            val localChat = AiSessionEntity(id = "chat-local-1", title = "Приватный локальный", mode = "LOCAL", ownerKey = ownerKey)
            val cloudChat = AiSessionEntity(id = "chat-cloud-1", title = "Облачный по физике", mode = "CLOUD", ownerKey = ownerKey)
            engine.enqueueCloudChatUpsert(localChat, flush = false)
            engine.enqueueCloudChatUpsert(cloudChat, flush = false)
            val queuedAfterChats = db.sync().pendingForOwner(ownerKey)
            assertFalse("Local AI chat MUST NOT be uploaded without consent", queuedAfterChats.any { it.entityClientId == "chat-local-1" })
            assertTrue("Cloud AI chat MUST be queued for sync", queuedAfterChats.any { it.entityClientId == "chat-cloud-1" })

            // Simulate transport loss, then an incomplete server acknowledgement before a successful retry.
            networkOnline.set(false)
            assertTrue(engine.syncNow(manual = true) is CloudApiResult.Error)
            assertEquals(SyncPhase.OFFLINE, engine.status.value.phase)
            assertEquals(0L, engine.status.value.lastSyncedAtMs)
            assertEquals(2, db.sync().pendingCountForOwner(ownerKey))

            networkOnline.set(true)
            malformedAck.set(true)
            assertTrue(engine.syncNow(manual = true) is CloudApiResult.Error)
            assertEquals(SyncPhase.ERROR, engine.status.value.phase)
            assertEquals(2, db.sync().pendingCountForOwner(ownerKey))
            assertEquals(0L, engine.status.value.lastSyncedAtMs)

            malformedAck.set(false)
            val okSync = engine.syncNow(manual = true)
            assertTrue("Sync must flush cleanly once server recovers: $okSync", okSync is CloudApiResult.Success)
            assertEquals(0, db.sync().pendingCountForOwner(ownerKey))
            assertEquals(2, pushedChanges.size)
            val successAt = engine.status.value.lastSyncedAtMs
            assertTrue(successAt > 0)

            stuckCursor.set(true)
            val stuck = engine.syncNow(manual = true) as CloudApiResult.Error
            assertEquals("sync_cursor", stuck.code)
            assertEquals(SyncPhase.ERROR, engine.status.value.phase)
            assertEquals(successAt, engine.status.value.lastSyncedAtMs)
            stuckCursor.set(false)
            splitLessons.set(true)
            assertTrue(engine.syncNow(manual = true) is CloudApiResult.Success)
            val splitSchedule = repo.snapshot().lessons
            assertEquals(2, splitSchedule.size)
            assertEquals(535, splitSchedule.first { it.id == "remote-first" }.breakEndMinute)
            splitLessons.set(false)

            // Any entry point must wait for first-login consent before marking an account migrated.
            repo.restore(withGrade)
            db.sync().clearStateForOwner(ownerKey)
            engine.syncNow()
            assertEquals(MigrationPromptMode.UPLOAD_LOCAL_TO_EMPTY_CLOUD, engine.status.value.migrationPrompt?.mode)
            assertNull(db.sync().state(ownerKey))
            assertEquals(2, pushedChanges.size)
            assertEquals(withGrade.grades.single(), repo.snapshot().grades.single())

            cloudHasData.set(true)
            engine.syncNow()
            assertEquals(MigrationPromptMode.RESOLVE_BOTH_EXIST, engine.status.value.migrationPrompt?.mode)

            // 5. Widget & data full restore from cloud snapshot (new device simulation!)
            val restoreRes = engine.restoreFromCloudSnapshot(replaceLocal = true)
            assertTrue("Cloud snapshot restore failed: $restoreRes", restoreRes is CloudApiResult.Success)
            assertEquals("Астрономия", repo.snapshot().subject("sub-cloud-1")?.name)
            assertEquals(WidgetPreset.LIQUID_GLASS, widgetPrefs.snapshot().byKind[WidgetKind.WIDE]?.preset)
        } finally {
            server.close()
            db.close()
            context.deleteDatabase(dbName)
            if (originalTokens != null) store.save(originalTokens) else store.clear()
            aiPrefs.update { originalAi }
            widgetPrefs.edit { originalWidgets }
        }
    }
}
