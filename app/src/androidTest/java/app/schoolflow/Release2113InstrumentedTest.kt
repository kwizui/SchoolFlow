package app.schoolflow

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.schoolflow.ai.AiPreferences
import app.schoolflow.data.*
import app.schoolflow.diary.*
import app.schoolflow.domain.day
import app.schoolflow.widget.BackgroundUpdates
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.WidgetPreferences
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * On-device Android instrumentation stress tests for Alpha 2.1.13 using real Android Keystore
 * (AES-256-GCM), real Room SQLite v15, real DiarySyncCoordinator, and real MainActivity UI.
 */
@RunWith(AndroidJUnit4::class)
class Release2113InstrumentedTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val device: UiDevice get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Before
    fun resetGuard() {
        MeshAntiFraudGuard.resetForTests()
    }

    private class LocalMockServer(
        private val handler: (path: String, headers: Map<String, String>) -> Pair<Int, String>
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}"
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
                        val path = first.getOrElse(1) { "/" }
                        val headers = mutableMapOf<String, String>()
                        lines.drop(1).forEach { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                        val len = headers["content-length"]?.toIntOrNull() ?: 0
                        if (len > 0) DataInputStream(input).readFully(ByteArray(len))
                        val (code, body) = handler(path, headers)
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val extra = if (code == 429) "Retry-After: 30\r\n" else ""
                        val respHdr = "HTTP/1.1 $code OK\r\nContent-Type: application/json; charset=utf-8\r\n${extra}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(respHdr.toByteArray(Charsets.UTF_8))
                            write(bytes)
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

    private fun makeJwt(deltaSec: Long, sub: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val exp = (System.currentTimeMillis() / 1000L) + deltaSec
        val hdr = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val pl = enc.encodeToString("""{"exp":$exp,"sub":"$sub","rls":"1:{student}"}""".toByteArray())
        return "$hdr.$pl.sig2113android"
    }

    @Test
    fun realKeystoreDualSlotRecoversAfterCorruptedPrimarySlotAndNeverLeaksPlaintext() {
        val store = SecureDiaryTokenStore(context)
        try {
            val accId = "acc-ks-dual-2113"
            val secretAccess = "secret-access-token-2113-android-keystore"
            val secretRefresh = "secret-refresh-token-2113-android-keystore"
            val saved = store.saveTokensAtomic(
                accId,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = secretAccess,
                    meshRefreshToken = secretRefresh,
                    mosRefreshToken = "secret-mos-refresh-2113",
                    profileId = "77"
                ),
                allowVersionReset = true
            )
            assertEquals(1L, saved.tokenVersion)

            val prefsFile = File(context.applicationInfo.dataDir, "shared_prefs/${SecureDiaryTokenStore.PREFS_NAME}.xml")
            assertTrue(prefsFile.exists())
            val xml = prefsFile.readText()
            assertFalse("Access token leaked in XML!", xml.contains(secretAccess))
            assertFalse("Refresh token leaked in XML!", xml.contains(secretRefresh))

            // Corrupt primary slot directly in SharedPreferences (simulating mid-write crash!)
            context.getSharedPreferences(SecureDiaryTokenStore.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("${SecureDiaryTokenStore.KEY_TOKEN_PREFIX}$accId", "CORRUPT_NOT_BASE64!!!")
                .commit()

            // Fresh SecureDiaryTokenStore instance (simulating process restart!) must recover from backup slot!
            val freshStore = SecureDiaryTokenStore(context)
            val recovered = freshStore.loadTokensResult(accId)
            assertTrue("Expected backup slot recovery on Android Keystore: $recovered", recovered is DiaryTokenLoadResult.Loaded)
            assertEquals(secretAccess, (recovered as DiaryTokenLoadResult.Loaded).tokens.accessToken)
            assertEquals(secretRefresh, recovered.tokens.meshRefreshToken)
        } finally {
            store.clearAll()
        }
    }

    @Test
    fun realRoomAndKeystoreCoordinatorEndToEndAuthStressAndPastLessonTeachers() = runBlocking {
        val dbName = "schoolflow-2113-stress.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName).build()
        val repo = SchoolRepository(db)
        val aiPrefs = AiPreferences(context)
        val widgetPrefs = WidgetPreferences(context)
        val tokenStore = SecureDiaryTokenStore(context)
        val http = OkHttpClient()

        val today = LocalDate.now()
        val pastDay = today.minusDays(5)
        val futureDay = today.plusDays(4)

        val jwt1 = makeJwt(3600, "real-android-1")
        val jwt2 = makeJwt(3600, "real-android-2")
        val failInitialSync = AtomicBoolean(true)
        val forceHttp503 = AtomicBoolean(false)
        val forceHttp401Old = AtomicBoolean(false)
        val revokeAll = AtomicBoolean(false)
        val refreshHits = AtomicInteger(0)

        val server = LocalMockServer { path, headers ->
            val cleanPath = path.substringBefore('?')
            val authHdr = headers["authorization"].orEmpty()
            when {
                cleanPath == "/sps/oauth/te" -> {
                    if (revokeAll.get()) 400 to """{"error":"invalid_grant"}"""
                    else 200 to """{"access_token":"mos-a1","refresh_token":"mos-r1","expires_in":3600}"""
                }
                cleanPath == "/v3/auth/sudir/auth" -> {
                    200 to """{"user_authentication_for_mobile_response":{"mesh_access_token":"$jwt1","mesh_refresh_token":"mesh-r1","profile_id":"800"}}"""
                }
                cleanPath == "/v3/token/refresh" -> {
                    if (revokeAll.get()) 401 to """{"msg":"token_revoked"}"""
                    else {
                        refreshHits.incrementAndGet()
                        200 to """{"mesh_access_token":"$jwt2","mesh_refresh_token":"mesh-r2"}"""
                    }
                }
                forceHttp503.get() -> 503 to """{"error":"server_maintenance"}"""
                failInitialSync.get() && cleanPath.startsWith("/api/family/mobile/v1/marks") -> 503 to """{"error":"init_503"}"""
                failInitialSync.get() && cleanPath.startsWith("/api/family/web/v1/marks") -> 503 to """{"error":"init_503"}"""
                failInitialSync.get() && cleanPath.startsWith("/api/eventcalendar/") -> 503 to """{"error":"init_503"}"""
                failInitialSync.get() && cleanPath.startsWith("/api/family/mobile/v1/subject_marks") -> 503 to """{"error":"init_503"}"""
                failInitialSync.get() && cleanPath.startsWith("/api/family/web/v1/subject_marks") -> 503 to """{"error":"init_503"}"""
                failInitialSync.get() && cleanPath.startsWith("/api/family/mobile/v1/homeworks") -> 503 to """{"error":"init_503"}"""
                failInitialSync.get() && cleanPath.startsWith("/api/family/web/v1/homeworks") -> 503 to """{"error":"init_503"}"""
                forceHttp401Old.get() && authHdr.contains(jwt1) -> 401 to """{"error":"expired"}"""
                cleanPath == "/api/ej/acl/v1/mod-acl/users/profile_info" -> 200 to """[{"id":800,"type":"StudentProfile"}]"""
                cleanPath == "/api/family/mobile/v1/profile" -> 200 to """
                    {"profile":{"id":800},"children":[{"id":801,"contingent_guid":"guid-2113-0001","first_name":"Артём","last_name":"Смирнов","class_name":"10Б","school":{"short_name":"Лицей № 1514"}}]}
                """.trimIndent()
                cleanPath == "/api/eventcalendar/v1/api/events" -> 200 to """
                    {"response":[
                      {"id":"p1","schedule_item_id":5001,"subject_id":10,"subject_name":"Алгебра","group_id":15,"start_at":"${pastDay}T08:30:00+03:00","finish_at":"${pastDay}T09:15:00+03:00"},
                      {"id":"t1","schedule_item_id":5002,"subject_id":10,"subject_name":"Алгебра","group_id":15,"start_at":"${today}T08:30:00+03:00","finish_at":"${today}T09:15:00+03:00"},
                      {"id":"f1","schedule_item_id":5003,"subject_id":10,"subject_name":"Алгебра","group_id":15,"start_at":"${futureDay}T08:30:00+03:00","finish_at":"${futureDay}T09:15:00+03:00"}
                    ]}
                """.trimIndent()
                cleanPath == "/api/family/mobile/v1/schedule" && path.contains("date=$pastDay") -> 200 to """
                    {"date":"$pastDay","activities":[{"type":"LESSON","begin_time":"08:30","lesson":{"id":5001,"subject_id":10,"group_id":15,"is_teacher_replaced":true,"teacher":{"user_id":12,"last_name":"Петрова","first_name":"Ольга"}}}]}
                """.trimIndent()
                cleanPath == "/api/family/mobile/v1/schedule" && path.contains("date=$today") -> 200 to """
                    {"date":"$today","activities":[{"type":"LESSON","begin_time":"08:30","lesson":{"id":5002,"subject_id":10,"group_id":15,"teacher":{"user_id":11,"last_name":"Иванова","first_name":"Анна"}}}]}
                """.trimIndent()
                cleanPath == "/api/family/mobile/v1/schedule" && path.contains("date=$futureDay") -> 200 to """
                    {"date":"$futureDay","activities":[{"type":"LESSON","begin_time":"08:30","lesson":{"id":5003,"subject_id":10,"group_id":15,"teacher":{"user_id":11,"last_name":"Иванова","first_name":"Анна"}}}]}
                """.trimIndent()
                else -> 200 to """{"payload":[]}"""
            }
        }

        try {
            val meshAuth = MeshOAuthAuthenticator(http).apply {
                clientIdOverride = "cid-2113-android"
                redirectUriOverride = "schoolflow://oauth/mesh"
                authBaseUrl = server.baseUrl
                schoolApiBaseUrl = server.baseUrl
            }
            val meshProv = MeshProvider(meshAuth, tokenStore, http).apply {
                apiBaseOverride = "${server.baseUrl}/api"
                secondaryBaseOverride = server.baseUrl
            }
            val mySchoolProv = MySchoolProvider(MySchoolOAuthAuthenticator(http), tokenStore, http)
            val registry = DiaryProviderRegistry(meshProv, mySchoolProv, ManualProvider(repo), FileImportProvider(), MockProvider())
            val bg = BackgroundUpdates(context, repo, ReminderDeliveryState(context), widgetPrefs, StyledWidgetRenderer(context))
            val oauthManager = DiaryOAuthManager(registry, tokenStore)
            val coordinator = DiarySyncCoordinator(context, db, repo, registry, tokenStore, oauthManager, aiPrefs, bg, DiaryNotificationHelper(context))

            // AUTH-001 + AUTH-018: First login with initial sync 503 -> tokens & account persisted, NOT logged out!
            val prep = oauthManager.beginAuthorization(context, DiaryProviderId.MESH, launchBrowser = false) as DiaryAuthPreparation.Ready
            val redirectUri = Uri.parse("schoolflow://oauth/mesh?code=c2113&state=${prep.launchSpec.handshake.state}")
            // Fire duplicate callbacks concurrently -> must NOT throw SQLiteConstraintException or fail!
            val outcomes = coroutineScope {
                listOf(
                    async { coordinator.handleOAuthRedirectUri(redirectUri) },
                    async { coordinator.handleOAuthRedirectUri(redirectUri) }
                ).awaitAll()
            }
            assertEquals("Duplicate callback must be ignored cleanly", 1, outcomes.count { it != null })
            val acc = db.diary().accountsForOwner("local").single()
            assertNotNull("Tokens MUST be persisted even when initial sync failed 503", tokenStore.loadTokens(acc.id))
            assertTrue(
                "Transient initial sync failure must set TemporarilyUnavailable, got ${oauthManager.sessionState.value}",
                oauthManager.sessionState.value is DiarySessionState.TemporarilyUnavailable
            )

            // Sync recovers -> past/current/future teachers loaded into Room!
            failInitialSync.set(false)
            val syncOk = coordinator.syncAccount(acc.id, notifyNew = false)
            assertTrue("Recovery sync must succeed: $syncOk", syncOk.isSuccess)
            assertTrue(oauthManager.sessionState.value is DiarySessionState.Authenticated)
            val snap = repo.snapshot()
            assertEquals("Петрова Ольга", snap.day(pastDay).single().lesson.teacher)
            assertTrue(snap.day(pastDay).single().lesson.replaced)
            assertEquals("Иванова Анна", snap.day(today).single().lesson.teacher)
            assertEquals("Иванова Анна", snap.day(futureDay).single().lesson.teacher)

            // AUTH-009: HTTP 503 during routine sync keeps session & cached lessons intact
            forceHttp503.set(true)
            val out503 = coordinator.syncAccount(acc.id, notifyNew = false)
            assertFalse(out503.isSuccess)
            assertEquals(DiarySyncCoordinator.STATUS_ERROR, db.diary().accountById(acc.id)?.lastSyncStatus)
            assertTrue(oauthManager.sessionState.value is DiarySessionState.TemporarilyUnavailable)
            assertEquals("Петрова Ольга", repo.snapshot().day(pastDay).single().lesson.teacher)
            forceHttp503.set(false)

            // AUTH-008 + AUTH-019: Mid-flight 401 across concurrent syncs refreshes once!
            forceHttp401Old.set(true)
            val concurrent = coroutineScope {
                listOf(
                    async { coordinator.syncAccount(acc.id, notifyNew = false) },
                    async { coordinator.syncScheduleWeek(acc.id, pastDay) },
                    async { coordinator.syncScheduleWeek(acc.id, today) }
                ).awaitAll()
            }
            assertTrue((concurrent[0] as DiarySyncOutcome).isSuccess)
            assertEquals("Expected exactly 1 single-flight refresh across concurrent Room/REST syncs", 1, refreshHits.get())
            assertEquals(jwt2, tokenStore.loadTokens(acc.id)?.accessToken)

            // AUTH-004: 50 consecutive cold session restorations from real Keystore + Room
            repeat(50) { i ->
                val freshMgr = DiaryOAuthManager(registry, tokenStore)
                val freshCoord = DiarySyncCoordinator(context, db, repo, registry, tokenStore, freshMgr, aiPrefs, bg, DiaryNotificationHelper(context))
                val restored = freshCoord.restoreDiarySessionsOnLaunch(minIntervalMs = 0L, notifyNew = false)
                assertEquals("Restart #$i should restore 1 account", 1, restored.size)
                assertTrue("Restart #$i must stay Authenticated", freshMgr.sessionState.value is DiarySessionState.Authenticated)
            }

            // AUTH-016: Server revocation -> ReauthenticationRequired while keeping cached lessons
            revokeAll.set(true)
            val expiredJwt = makeJwt(-120, "expired-revoked")
            tokenStore.saveTokensAtomic(acc.id, tokenStore.loadTokens(acc.id)!!.copy(accessToken = expiredJwt, expiresAtEpochMs = System.currentTimeMillis() - 120_000L), allowVersionReset = true)
            val revOutcomes = coordinator.restoreDiarySessionsOnLaunch(minIntervalMs = 0L, notifyNew = false)
            assertTrue(revOutcomes.single().error is DiaryProviderError.Unauthorized)
            assertEquals(DiarySyncCoordinator.STATUS_SESSION_EXPIRED, db.diary().accountById(acc.id)?.lastSyncStatus)
            assertTrue(oauthManager.sessionState.value is DiarySessionState.ReauthenticationRequired)
            assertEquals("Cached past teacher must remain accessible offline", "Петрова Ольга", repo.snapshot().day(pastDay).single().lesson.teacher)

            // AUTH-015: Voluntary logout cleanly removes data & transitions to Unauthenticated
            coordinator.deleteImportedPersonalData(acc.id, removeAccount = true)
            assertEquals(DiarySessionState.Unauthenticated, oauthManager.sessionState.value)
            assertNull(tokenStore.loadTokens(acc.id))
            assertTrue(db.diary().accountsForOwner("local").isEmpty())
        } finally {
            server.close()
            db.close()
            context.deleteDatabase(dbName)
            tokenStore.clearAll()
        }
    }

    @Test
    fun mainActivityUiStress100TabSwitchesAndAccountReopenWithActiveMeshSession() {
        val app = context.applicationContext as SchoolApp
        val prefs = InterfacePreferences(context)
        val tokenStore = SecureDiaryTokenStore(context)
        val origSetup = runBlocking { prefs.readSetup() }
        val today = LocalDate.now()
        val pastDay = today.minusDays(2)

        var createdAccountId: String? = null
        try {
            runBlocking {
                prefs.writeSetup(SetupSession(welcomeDismissed = true, draft = null))
                val bundle = DiarySyncBundle(
                    providerId = DiaryProviderId.MESH,
                    student = DiaryStudentProfile(
                        externalStudentId = "9901",
                        displayName = "Смирнов Артём",
                        className = "10Б",
                        schoolName = "Лицей № 1514"
                    ),
                    subjects = listOf(ExternalSubject("10", "Алгебра", listed = true)),
                    lessons = listOf(
                        ExternalLesson(
                            externalId = "ui-past-1",
                            subjectExternalId = "10",
                            subjectName = "Алгебра",
                            dateIso = pastDay.toString(),
                            weekday = pastDay.dayOfWeek.value,
                            position = 1,
                            startMinute = 510,
                            endMinute = 555,
                            room = "204",
                            teacher = "Соколова Мария Ивановна",
                            replaced = true,
                            replacementNote = "Замена учителя",
                            teacherRef = "replacement|15|41"
                        ),
                        ExternalLesson(
                            externalId = "ui-today-1",
                            subjectExternalId = "10",
                            subjectName = "Алгебра",
                            dateIso = today.toString(),
                            weekday = today.dayOfWeek.value,
                            position = 1,
                            startMinute = 510,
                            endMinute = 555,
                            room = "204",
                            teacher = "Иванова Анна",
                            teacherRef = "assigned|15|11"
                        )
                    ),
                    liveGradeFeed = true
                )
                val outcome = app.diaryCoordinator.ingestExternalBundle(bundle, notifyNew = false)
                assertTrue("Expected bundle ingest success: $outcome", outcome.isSuccess)
                createdAccountId = outcome.accountId
                // Disable auto-sync for offline UI stress so emulator doesn't hit live school.mos.ru
                app.diaryCoordinator.updateAccountPreferences(outcome.accountId, autoSync = false)
                tokenStore.saveTokensAtomic(
                    outcome.accountId,
                    DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(7200, "ui-stress"), meshRefreshToken = "ui-ref", profileId = "9901"),
                    allowVersionReset = true
                )
            }
            val accId = requireNotNull(createdAccountId)

            ActivityScenario.launch(MainActivity::class.java).use {
                assertTrue("Main schedule must load without crash", device.wait(Until.hasObject(By.text("Расписание")), 12_000))

                // AUTH-003: 100 rapid bottom-navigation tab switches!
                val tabLabels = listOf(
                    context.getString(R.string.nav_schedule),
                    context.getString(R.string.nav_grades),
                    context.getString(R.string.nav_tasks),
                    context.getString(R.string.nav_school),
                    context.getString(R.string.nav_settings)
                )
                val tabCoords = tabLabels.mapNotNull { label ->
                    device.findObjects(By.text(label))
                        .mapNotNull { runCatching { it.visibleBounds }.getOrNull() }
                        .maxByOrNull { it.centerY() }
                        ?.let { it.centerX() to it.centerY() }
                }
                assertEquals("All 5 bottom navigation tabs must be present", 5, tabCoords.size)
                for (i in 0 until 100) {
                    val (tx, ty) = tabCoords[i % tabCoords.size]
                    device.click(tx, ty)
                    SystemClock.sleep(30)
                }
                SystemClock.sleep(400)

                // AUTH-002: Repeatedly open Settings -> Аккаунт & Школьный аккаунт 5 times without crashing or triggering re-auth!
                val (sx, sy) = tabCoords.last()
                device.click(sx, sy)
                assertTrue("Settings must render after 100 tab switches", device.wait(Until.hasObject(By.text("Аккаунт")), 8_000))

                fun clickSafe(label: String) {
                    var lastErr: Throwable? = null
                    repeat(5) {
                        val obj = device.wait(Until.findObject(By.text(label)), 5_000)
                        if (obj != null) {
                            val clicked = runCatching {
                                val b = obj.visibleBounds
                                device.click(b.centerX(), b.centerY())
                            }
                            if (clicked.isSuccess) return
                            lastErr = clicked.exceptionOrNull()
                        }
                        SystemClock.sleep(200)
                    }
                    throw AssertionError("Failed to click '$label'", lastErr)
                }

                repeat(5) {
                    clickSafe("Аккаунт")
                    // Must show connected MЭШ profile card (NEVER auto-triggering re-auth or crashing!)
                    assertTrue(
                        "AccountScreen must display connected MЭШ profile instead of re-login prompt",
                        device.wait(Until.hasObject(By.text("Управление школьным аккаунтом")), 6_000)
                    )
                    SystemClock.sleep(150)
                    clickSafe("Управление школьным аккаунтом")
                    assertTrue(
                        "SchoolAccountsScreen must show active profile without crash",
                        device.wait(Until.hasObject(By.text("Смирнов Артём")), 6_000)
                    )
                    device.pressBack()
                    SystemClock.sleep(250)
                    device.pressBack()
                    SystemClock.sleep(250)
                }

                // AUTH-014: Background app and bring back to foreground -> session stays intact
                device.pressHome()
                SystemClock.sleep(500)
                val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                assertNotNull(launchIntent)
                context.startActivity(launchIntent)
                assertTrue(
                    "App must resume cleanly from background",
                    device.wait(Until.hasObject(By.pkg(context.packageName)), 8_000)
                )

                // Verify token & past lesson teacher are 100% intact after 100 tab switches + 5 account re-opens + background/resume!
                assertNotNull("Token must still exist in Android Keystore", tokenStore.loadTokens(accId))
                val finalSnap = runBlocking { app.repository.snapshot() }
                assertEquals("Соколова Мария Ивановна", finalSnap.day(pastDay).single().lesson.teacher)
                assertEquals("Иванова Анна", finalSnap.day(today).single().lesson.teacher)
            }
        } finally {
            runBlocking {
                createdAccountId?.let { app.diaryCoordinator.deleteImportedPersonalData(it, removeAccount = true) }
                prefs.writeSetup(origSetup)
            }
        }
    }
}
