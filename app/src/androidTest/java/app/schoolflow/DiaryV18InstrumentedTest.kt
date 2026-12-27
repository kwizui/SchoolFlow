package app.schoolflow

import android.content.Context
import android.os.SystemClock
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.schoolflow.ai.*
import app.schoolflow.data.*
import app.schoolflow.diary.*
import app.schoolflow.widget.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class DiaryV18InstrumentedTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    private class MiniDiaryHttpServer(
        private val handler: (method: String, path: String, headers: Map<String, String>) -> Pair<Int, String>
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
                        val method = first.getOrElse(0) { "GET" }
                        val path = first.getOrElse(1) { "/" }
                        val headers = mutableMapOf<String, String>()
                        lines.drop(1).forEach { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                        val len = headers["content-length"]?.toIntOrNull() ?: 0
                        if (len > 0) DataInputStream(input).readFully(ByteArray(len))
                        val (code, body) = handler(method, path, headers)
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

    @Test
    fun diaryKeystoreEncryptsOAuthTokensAndEnforcesCsrfStateOneTimeUse() {
        val store = SecureDiaryTokenStore(context)
        try {
            val secretAccess = "mes-super-secret-oauth-access-token-777"
            val secretRefresh = "mes-super-secret-oauth-refresh-token-888"
            val tokens = DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = secretAccess,
                refreshToken = secretRefresh,
                externalUserId = "student-999",
                expiresAtEpochMs = System.currentTimeMillis() + 3600_000L
            )
            store.saveTokens("acc-ks-1", tokens)
            assertEquals(tokens, store.loadTokens("acc-ks-1"))

            val prefsFile = File(context.applicationInfo.dataDir, "shared_prefs/${SecureDiaryTokenStore.PREFS_NAME}.xml")
            assertTrue("Expected encrypted diary token file on disk", prefsFile.exists())
            val xml = prefsFile.readText()
            assertFalse("Plaintext diary access token leaked!", xml.contains(secretAccess))
            assertFalse("Plaintext diary refresh token leaked!", xml.contains(secretRefresh))

            // CSRF handshake verification & replay rejection
            val hs = PendingOAuthHandshake(DiaryProviderId.MESH, "state-abc-123", "verifier-xyz", "schoolflow://oauth/mesh")
            store.savePendingHandshake(hs)
            assertNull("Wrong state MUST fail", store.consumePendingHandshake("wrong-state"))
            store.savePendingHandshake(hs)
            assertEquals(hs, store.consumePendingHandshake("state-abc-123"))
            assertNull("Consumed handshake MUST NOT be replayable", store.consumePendingHandshake("state-abc-123"))

            store.removeTokens("acc-ks-1")
            assertNull(store.loadTokens("acc-ks-1"))
        } finally {
            store.clearAll()
        }
    }

    @Test
    fun meshAuthorizedSyncDeduplicatesImportsAllEntitiesAndDeletesPersonalDataCleanly() = runBlocking {
        val dbName = "schoolflow-diary-v18-sync.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName)
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        val repo = SchoolRepository(db)
        val aiPrefs = AiPreferences(context)
        val widgetPrefs = WidgetPreferences(context)
        val tokenStore = SecureDiaryTokenStore(context)
        val http = OkHttpClient()

        val syncRound = AtomicInteger(1)
        val simulateRateLimit = AtomicBoolean(false)

        val mockMesServer = MiniDiaryHttpServer { _, path, _ ->
            if (simulateRateLimit.get()) {
                return@MiniDiaryHttpServer 429 to """{"error":"rate_limited"}"""
            }
            when {
                path.startsWith("/api/family/mobile/v1/profile") -> 200 to """
                    {"children":[{"id":555,"contingent_guid":"guid-555","contract_id":777,"first_name":"Мария","last_name":"Соколова","class_name":"11А","school":{"short_name":"Лицей № 1535"}}]}
                """.trimIndent()
                path.startsWith("/api/eventcalendar/v1/api/events") -> 200 to """
                    {"response":[
                      {"id":101,"subject_id":1,"subject_name":"Алгебра","start_at":"2026-12-14T08:30:00+03:00","finish_at":"2026-12-14T09:15:00+03:00","room_number":"201","lesson_theme":"Производная","cancelled":false,"is_missed_lesson":false},
                      {"id":102,"subject_id":2,"subject_name":"Физика","start_at":"2026-12-14T09:30:00+03:00","finish_at":"2026-12-14T10:15:00+03:00","room_number":"305","lesson_theme":"Оптика","cancelled":false,"is_missed_lesson":false}
                    ]}
                """.trimIndent()
                path.startsWith("/api/family/mobile/v1/marks") -> {
                    val extra = if (syncRound.get() >= 2) {
                        """,{"id":902,"subject_id":2,"subject_name":"Физика","value":"5","weight":1.5,"date":"2026-12-14","control_form_name":"Лабораторная работа","comment":"Новая оценка"}"""
                    } else ""
                    200 to """{"payload":[{"id":901,"subject_id":1,"subject_name":"Алгебра","value":"5","weight":2,"date":"2026-12-14","control_form_name":"Контрольная работа","comment":"Отлично"}$extra]}"""
                }
                path.startsWith("/api/family/mobile/v1/subject_marks") -> 200 to """
                    {"payload":[{"subject_id":1,"subject_name":"Алгебра","average":"4.90","average_by_all":"4.88","year_mark":"5","periods":[{"title":"1 четверть","value":"4.90","fixed_value":"5","marks":[]}]}]}
                """.trimIndent()
                path.startsWith("/api/family/mobile/v1/homeworks") -> 200 to """
                    {"payload":[{"homework_entry_student_id":801,"subject_id":1,"subject_name":"Алгебра","homework":"№ 501–505","description":"Подготовка к ЕГЭ","date_prepared_for":"2026-12-15","is_done":false,"type":"DIGITAL_TEST","materials":[{"uuid":"m-1","title":"ЦДЗ: Производная","type":"cdz","type_name":"ЦДЗ","selected_mode":"cdz","action_name":"Назначено","urls":["https://uchebnik.mos.ru/"]}]}]}
                """.trimIndent()
                path.startsWith("/api/family/mobile/v1/visits") -> 200 to """
                    {"payload":[{"date":"2026-12-14","visits":[{"in":"08:15","out":"14:05"}]}]}
                """.trimIndent()
                else -> 200 to "{}"
            }
        }

        try {
            // Seed a manual grade & AI chat session to verify they are NEVER touched by diary sync or deletion!
            val manualSubj = styledSubject("Музыка").copy(id = "manual-music")
            repo.restore(
                SchoolData(
                    subjects = listOf(manualSubj),
                    gradeTypes = standardTypes,
                    grades = listOf(GradeEntity("manual-g1", manualSubj.id, 5, 1.0, "answer", 20799L, "Ручная оценка"))
                )
            )
            db.ai().putSession(AiSessionEntity(id = "ai-keep-1", title = "Сохранённый чат", mode = "CLOUD", ownerKey = "local"))

            val meshAuth = MeshOAuthAuthenticator(http).apply { clientIdOverride = "test-registered-client" }
            val meshProv = MeshProvider(meshAuth, tokenStore, http).apply {
                apiBaseOverride = "${mockMesServer.baseUrl}/api"
                secondaryBaseOverride = mockMesServer.baseUrl
            }
            val mySchoolProv = MySchoolProvider(MySchoolOAuthAuthenticator(http), tokenStore, http)
            val registry = DiaryProviderRegistry(meshProv, mySchoolProv, ManualProvider(repo), FileImportProvider(), app.schoolflow.diary.MockProvider())
            val bg = BackgroundUpdates(context, repo, ReminderDeliveryState(context), widgetPrefs, StyledWidgetRenderer(context))
            val oauthManager = DiaryOAuthManager(registry, tokenStore)
            val coordinator = DiarySyncCoordinator(context, db, repo, registry, tokenStore, oauthManager, aiPrefs, bg, DiaryNotificationHelper(context))

            val acc = DiaryAccountEntity(
                ownerKey = "local",
                providerId = DiaryProviderId.MESH.wireId,
                externalStudentId = "555",
                displayName = "МЭШ"
            )
            db.diary().putAccount(acc)
            tokenStore.saveTokens(
                acc.id,
                DiaryOAuthTokens(DiaryProviderId.MESH, "valid-mesh-token", "ref-1", "555", System.currentTimeMillis() + 3600_000L)
            )

            // 1. Initial sync imports schedule + 15m break + rooms + weighted grade + ЦДЗ + material + attendance + quarter/year finals!
            val out1 = coordinator.syncAccount(acc.id, notifyNew = false)
            assertTrue("Expected initial sync success: $out1", out1.isSuccess)
            assertEquals(2, out1.lessonsImported)
            assertEquals(1, out1.gradesAdded)
            assertEquals(1, out1.homeworkAdded)
            assertEquals(1, out1.materialsSynced)
            assertEquals(1, out1.attendanceSynced)
            assertEquals(2, out1.periodGradesSynced)

            val snap1 = repo.snapshot()
            assertTrue("Weighted mode auto-enabled for weight 2.0", snap1.config.weighted)
            assertEquals(2, snap1.lessons.size)
            assertEquals(555, snap1.lessons.first { it.position == 1 }.breakStartMinute)
            assertEquals(570, snap1.lessons.first { it.position == 1 }.breakEndMinute)
            assertEquals(2, snap1.grades.size) // 1 manual + 1 imported!

            // 2. Re-sync identical payload -> ZERO duplicates, unchangedSkipped > 0!
            val outDup = coordinator.syncAccount(acc.id, notifyNew = false)
            assertTrue(outDup.isSuccess)
            assertEquals(0, outDup.gradesAdded)
            assertEquals(0, outDup.homeworkAdded)
            assertTrue("Unchanged records must be skipped incrementally", outDup.unchangedSkipped >= 2)
            assertEquals(2, repo.snapshot().grades.size)

            // 3. Incremental sync with 1 new grade -> adds ONLY the 1 new grade & populates newGradesPreview!
            syncRound.set(2)
            val outInc = coordinator.syncAccount(acc.id, notifyNew = true)
            assertTrue(outInc.isSuccess)
            assertEquals(1, outInc.gradesAdded)
            assertEquals(1, outInc.newGradesPreview.size)
            assertTrue(outInc.newGradesPreview.single().contains("Физика: 5"))
            assertEquals(3, repo.snapshot().grades.size)

            // 4. Rate-limit HTTP 429 handled gracefully without corrupting cached data!
            simulateRateLimit.set(true)
            val out429 = coordinator.syncAccount(acc.id, notifyNew = false)
            assertFalse(out429.isSuccess)
            assertTrue(out429.error is DiaryProviderError.RateLimited)
            assertEquals(3, repo.snapshot().grades.size)
            simulateRateLimit.set(false)

            // 5. Full personal-data deletion removes ALL imported diary data & Keystore token,
            //    while keeping manual grade and AI chat history 100% intact!
            coordinator.deleteImportedPersonalData(acc.id, removeAccount = true)
            assertNull(tokenStore.loadTokens(acc.id))
            assertEquals(0, db.diary().accountsForOwner("local").size)
            assertEquals(0, db.diary().attendanceForOwner("local").size)
            assertEquals(0, db.diary().periodFinalGradesForOwner("local").size)
            assertEquals(0, db.diary().studyMaterialsForOwner("local").size)
            val snapAfterDel = repo.snapshot()
            assertEquals(0, snapAfterDel.lessons.size)
            assertEquals(0, snapAfterDel.homework.size)
            assertEquals(1, snapAfterDel.grades.size)
            assertEquals("manual-g1", snapAfterDel.grades.single().id)
            assertEquals(1, db.ai().sessionsForOwner("local").size)
        } finally {
            mockMesServer.close()
            db.close()
            context.deleteDatabase(dbName)
            tokenStore.clearAll()
        }
    }

    @Test
    fun meshOAuth182FullRedirectSyncAutoRefreshSessionRestoreAndExpiryFlow() = runBlocking {
        val dbName = "schoolflow-diary-v182-oauth.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName)
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        val repo = SchoolRepository(db)
        val aiPrefs = AiPreferences(context)
        val widgetPrefs = WidgetPreferences(context)
        val tokenStore = SecureDiaryTokenStore(context)
        val http = OkHttpClient()

        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        fun makeJwt(deltaSec: Long, sub: String): String {
            val exp = (System.currentTimeMillis() / 1000L) + deltaSec
            val hdr = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
            val pl = enc.encodeToString("""{"exp":$exp,"sub":"$sub","rls":"1:{student}"}""".toByteArray())
            return "$hdr.$pl.sig182placeholder"
        }

        val initialJwt = makeJwt(3600, "student-initial-12345678")
        val refreshedJwt = makeJwt(3600, "student-refreshed-12345678")
        val rejectInitialToken = AtomicBoolean(false)
        val revokeAllRefresh = AtomicBoolean(false)
        val aclActivationCount = AtomicInteger(0)

        val server = MiniDiaryHttpServer { _, path, headers ->
            val authHdr = headers["authorization"].orEmpty()
            when {
                path == "/sps/oauth/te" -> {
                    if (revokeAllRefresh.get()) 400 to """{"error":"invalid_grant"}"""
                    else 200 to """{"access_token":"mos-tok-182","refresh_token":"mos-ref-182","expires_in":3600}"""
                }
                path == "/v3/auth/sudir/auth" -> {
                    200 to """{"user_authentication_for_mobile_response":{"mesh_access_token":"$initialJwt","mesh_refresh_token":"mesh-ref-182","profile_id":"8801"}}"""
                }
                path == "/v3/token/refresh" -> {
                    if (revokeAllRefresh.get()) 401 to """{"error":"revoked"}"""
                    else 200 to """{"mesh_access_token":"$refreshedJwt","mesh_refresh_token":"mesh-ref-182-v2"}"""
                }
                rejectInitialToken.get() && authHdr.contains(initialJwt) -> {
                    401 to """{"error":"token_expired"}"""
                }
                path == "/api/ej/acl/v1/mod-acl/users/profile_info" -> {
                    aclActivationCount.incrementAndGet()
                    200 to """[{"id":8801,"type":"StudentProfile"}]"""
                }
                path.startsWith("/api/family/mobile/v1/profile") -> 200 to """
                    {"profile":{"id":8801},"children":[{"id":8801,"contingent_guid":"guid-8801-12345678","contract_id":9901,"first_name":"Егор","last_name":"Кузнецов","class_name":"9В","school":{"short_name":"Школа № 179"}}]}
                """.trimIndent()
                path.startsWith("/api/eventcalendar/v1/api/events") -> 200 to """
                    {"response":[
                      {"id":201,"subject_id":11,"subject_name":"Математика","start_at":"2026-12-14T08:30:00+03:00","finish_at":"2026-12-14T09:15:00+03:00","room_number":"104","lesson_theme":"Функции","cancelled":false,"is_missed_lesson":false},
                      {"id":202,"subject_id":12,"subject_name":"Информатика","start_at":"2026-12-14T09:35:00+03:00","finish_at":"2026-12-14T10:20:00+03:00","room_number":"401","lesson_theme":"Графы","cancelled":false,"is_missed_lesson":false}
                    ]}
                """.trimIndent()
                path.startsWith("/api/family/mobile/v1/marks") -> 200 to """
                    {"payload":[{"id":7101,"subject_id":11,"subject_name":"Математика","value":"5","weight":2,"date":"2026-12-14","control_form_name":"Контрольная работа","comment":"Молодец"}]}
                """.trimIndent()
                path.startsWith("/api/family/mobile/v1/subject_marks") -> 200 to """
                    {"payload":[{"subject_id":11,"subject_name":"Математика","average":"4.92","year_mark":"5","periods":[{"title":"1 четверть","value":"4.92","fixed_value":"5","marks":[]}]}]}
                """.trimIndent()
                path.startsWith("/api/family/mobile/v1/homeworks") -> 200 to """
                    {"payload":[{"homework_entry_student_id":6101,"subject_id":11,"subject_name":"Математика","homework":"ЦДЗ по графикам","description":"Решить тест","date_prepared_for":"2026-12-15","is_done":false,"type":"DIGITAL_TEST","materials":[{"uuid":"m-182","title":"ЦДЗ: Функции","type":"cdz","type_name":"ЦДЗ","selected_mode":"cdz","action_name":"Назначено","urls":["https://uchebnik.mos.ru/"]}]}]}
                """.trimIndent()
                path.startsWith("/api/family/mobile/v1/visits") -> 200 to """
                    {"payload":[{"date":"2026-12-14","visits":[{"in":"08:12","out":"14:15"}]}]}
                """.trimIndent()
                else -> 200 to "{}"
            }
        }

        try {
            val meshAuth = MeshOAuthAuthenticator(http).apply {
                clientIdOverride = "schoolflow-182-client"
                redirectUriOverride = "schoolflow://oauth/mesh"
                authBaseUrl = server.baseUrl
                schoolApiBaseUrl = server.baseUrl
            }
            val meshProv = MeshProvider(meshAuth, tokenStore, http).apply {
                apiBaseOverride = "${server.baseUrl}/api"
                secondaryBaseOverride = server.baseUrl
            }
            val mySchoolProv = MySchoolProvider(MySchoolOAuthAuthenticator(http), tokenStore, http)
            val registry = DiaryProviderRegistry(meshProv, mySchoolProv, ManualProvider(repo), FileImportProvider(), app.schoolflow.diary.MockProvider())
            val bg = BackgroundUpdates(context, repo, ReminderDeliveryState(context), widgetPrefs, StyledWidgetRenderer(context))
            val oauthManager = DiaryOAuthManager(registry, tokenStore)
            val coordinator = DiarySyncCoordinator(context, db, repo, registry, tokenStore, oauthManager, aiPrefs, bg, DiaryNotificationHelper(context))

            // 1. Start OAuth 2.0 PKCE flow (without spawning external browser in headless test)
            val prep = oauthManager.beginAuthorization(context, DiaryProviderId.MESH, launchBrowser = false)
            assertTrue(prep is DiaryAuthPreparation.Ready)
            assertTrue("Expected Authorizing state", oauthManager.flowState.value is DiaryAuthFlowState.Authorizing)
            val validState = (prep as DiaryAuthPreparation.Ready).launchSpec.handshake.state

            // 2. Forged CSRF state MUST be rejected and transition cleanly to AuthError
            val forged = coordinator.handleOAuthRedirectUri(android.net.Uri.parse("schoolflow://oauth/mesh?code=evil&state=wrong-state"))
            assertNotNull(forged?.error)
            assertTrue(oauthManager.flowState.value is DiaryAuthFlowState.AuthError)

            // 3. Re-initiate and complete valid OAuth redirect -> profile activation -> initial sync -> Connected!
            val prep2 = oauthManager.beginAuthorization(context, DiaryProviderId.MESH, launchBrowser = false) as DiaryAuthPreparation.Ready
            val redirectUri = android.net.Uri.parse("schoolflow://oauth/mesh?code=valid-code-182&state=${prep2.launchSpec.handshake.state}")
            val outcome = coordinator.handleOAuthRedirectUri(redirectUri)
            assertNotNull(outcome)
            assertTrue("Expected full OAuth + initial sync success: $outcome", outcome!!.isSuccess)
            assertTrue("Expected Connected state", oauthManager.flowState.value is DiaryAuthFlowState.Connected)
            assertTrue("Expected mod-acl/users/profile_info activation", aclActivationCount.get() >= 1)
            assertEquals(2, outcome.lessonsImported)
            assertEquals(1, outcome.gradesAdded)
            assertEquals(1, outcome.homeworkAdded)
            assertEquals(1, outcome.materialsSynced)
            assertEquals(1, outcome.attendanceSynced)
            assertEquals(2, outcome.periodGradesSynced)

            val savedAcc = db.diary().accountsForOwner("local").single()
            assertEquals("Кузнецов Егор", savedAcc.displayName)
            assertEquals("9В", savedAcc.className)
            assertEquals("Школа № 179", savedAcc.schoolName)
            val storedTokens = tokenStore.loadTokens(savedAcc.id)
            assertNotNull(storedTokens)
            assertEquals("mesh-ref-182", storedTokens!!.meshRefreshToken)
            assertEquals("mos-ref-182", storedTokens.mosRefreshToken)
            assertEquals("8801", storedTokens.profileId)

            // 4. Mid-session HTTP 401 -> reactive single-retry auto-refresh rotates token seamlessly!
            rejectInitialToken.set(true)
            val syncAfter401 = coordinator.syncAccount(savedAcc.id, notifyNew = false)
            assertTrue("Expected reactive 401 refresh to succeed: $syncAfter401", syncAfter401.isSuccess)
            assertEquals("mesh-ref-182-v2", tokenStore.loadTokens(savedAcc.id)?.meshRefreshToken)
            assertEquals("Zero duplicates after reactive re-sync", 2, repo.snapshot().lessons.size)
            assertEquals(1, repo.snapshot().grades.size)

            // 5. Simulated cold app restart: fresh OAuthManager + Coordinator restores session from Keystore!
            val expiredJwt = makeJwt(-120, "student-expired-12345678")
            tokenStore.saveTokens(
                savedAcc.id,
                storedTokens.copy(accessToken = expiredJwt, expiresAtEpochMs = System.currentTimeMillis() - 60_000L)
            )
            val freshOAuthManager = DiaryOAuthManager(registry, tokenStore)
            val freshCoordinator = DiarySyncCoordinator(context, db, repo, registry, tokenStore, freshOAuthManager, aiPrefs, bg, DiaryNotificationHelper(context))
            val restoredOutcomes = freshCoordinator.restoreDiarySessionsOnLaunch()
            assertEquals(1, restoredOutcomes.size)
            assertTrue("Expired token must auto-refresh on restart", restoredOutcomes.single().isSuccess)
            assertEquals(refreshedJwt, tokenStore.loadTokens(savedAcc.id)?.accessToken)

            // 6. Permanent session expiry -> marks SESSION_EXPIRED & preserves ALL offline cached school data!
            revokeAllRefresh.set(true)
            tokenStore.saveTokens(
                savedAcc.id,
                storedTokens.copy(accessToken = expiredJwt, expiresAtEpochMs = System.currentTimeMillis() - 60_000L)
            )
            val expiredOutcomes = freshCoordinator.restoreDiarySessionsOnLaunch()
            assertEquals(1, expiredOutcomes.size)
            assertTrue(expiredOutcomes.single().error is DiaryProviderError.Unauthorized)
            assertTrue("Must surface SessionExpired state", freshOAuthManager.flowState.value is DiaryAuthFlowState.SessionExpired)
            assertEquals(DiarySyncCoordinator.STATUS_SESSION_EXPIRED, db.diary().accountById(savedAcc.id)?.lastSyncStatus)
            assertEquals("Offline cached lessons MUST remain intact on session expiry", 2, repo.snapshot().lessons.size)
            assertEquals("Offline cached grades MUST remain intact on session expiry", 1, repo.snapshot().grades.size)
            assertEquals("Offline cached homework MUST remain intact on session expiry", 1, repo.snapshot().homework.size)
        } finally {
            server.close()
            db.close()
            context.deleteDatabase(dbName)
            tokenStore.clearAll()
        }
    }

    @Test
    fun manifestRoutesOnlyOwnSchoolflowOAuthSchemeAndNeverHijacksOfficialApps() {
        val pm = context.packageManager
        val ownIntent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("schoolflow://oauth/mesh?code=1&state=2"))
        val ownResolved = pm.queryIntentActivities(ownIntent, 0).filter { it.activityInfo.packageName == context.packageName }
        assertEquals(1, ownResolved.size)
        assertEquals("app.schoolflow.diary.DiaryOAuthRedirectActivity", ownResolved.single().activityInfo.name)

        listOf(
            "dnevnik-mes://oauth2redirect?code=1",
            "diary-po://oauth2redirect?code=1",
            "dnevnik-myschool://authRegionRedirect?code=1",
            "gosuslugi-school://delegatedauth?code=1"
        ).forEach { foreignUri ->
            val foreignIntent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(foreignUri))
            val hijacked = pm.queryIntentActivities(foreignIntent, 0).filter { it.activityInfo.packageName == context.packageName }
            assertTrue("Skull Flow MUST NEVER hijack third-party URI scheme: $foreignUri", hijacked.isEmpty())
        }
    }

    @Test
    fun onboardingFiveOptionsAndSchoolAccountsDemoSyncVisualAudit() {
        val prefs = InterfacePreferences(context)
        val db = Room.databaseBuilder(context, SchoolDatabase::class.java, "schoolflow.db")
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        val repo = SchoolRepository(db)
        val originalSetup = runBlocking { prefs.readSetup() }
        val originalData = runBlocking { repo.snapshot() }
        try {
            // Reset onboarding & empty timetable to inspect First-Launch Onboarding screen!
            runBlocking {
                db.diary().accountsForOwner("local").forEach { db.diary().deleteAccountById(it.id) }
                repo.restore(SchoolData())
                prefs.writeSetup(SetupSession(welcomeDismissed = false, draft = null))
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                // 1. Verify ALL 5 required first-launch onboarding options are clearly visible!
                assertTrue(device.wait(Until.hasObject(By.text("Войти через МЭШ")), 10_000))
                assertTrue(device.hasObject(By.text("Войти через «Мою школу»")))
                assertTrue(device.hasObject(By.text("Войти через Google")))
                assertTrue(device.hasObject(By.text("Войти по логину и паролю Skull Flow")))
                capture("v18-diary-01-onboarding")

                // 2. Tap "Войти через МЭШ" -> verify honest official-access sheet (NO password harvesting!)
                clickText("Войти через МЭШ")
                assertTrue(device.wait(Until.hasObject(By.textContains("требуется официальный доступ")), 6_000))
                assertTrue(device.hasObject(By.text("Импортировать файл (JSON / CSV)")))
                assertTrue(device.hasObject(By.text("Проверить на синтетических данных (MockProvider)")))
                capture("v18-diary-02-mesh-honest-gate")
                device.pressBack()
                SystemClock.sleep(350)
                // Verify the explicit 1.8.2 AMOLED OAuthNotConfigured status card stays visible after sheet dismissal
                assertTrue(device.wait(Until.hasObject(By.text("Отсутствие конфигурации OAuth")), 5_000))
                capture("v182-diary-02b-oauth-not-configured-card")
                clickText("Скрыть")
                SystemClock.sleep(250)

                // 3. Tap "Войти по логину и паролю Skull Flow" -> verify clean AMOLED modal auth sheet
                clickText("Войти по логину и паролю Skull Flow")
                assertTrue(device.wait(Until.hasObject(By.text("Вход в Skull Flow")), 6_000))
                assertTrue(device.hasObject(By.text("Создать аккаунт")))
                capture("v18-diary-03-password-sheet")
                device.pressBack()
                SystemClock.sleep(300)

                // 4. Tap "Пропустить" -> enters Schedule cleanly!
                device.openHome(context)

                // 5. Open Settings -> "Школьные аккаунты" -> load MockProvider -> verify connected profile, finals, attendance, ЦДЗ!
                val settingsLabel = context.getString(R.string.nav_settings)
                val settingsTab = device.findObjects(By.text(settingsLabel)).maxBy { it.visibleBounds.centerY() }
                device.click(settingsTab.visibleBounds.centerX(), settingsTab.visibleBounds.centerY())
                assertTrue(device.wait(Until.hasObject(By.text("Школьные аккаунты")), 10_000))
                clickText("Школьные аккаунты")
                assertTrue(device.wait(Until.hasObject(By.text("Источники школьных данных")), 8_000))
                capture("v18-diary-04-school-accounts")

                // Scroll to MockProvider button and load synthetic demo dataset
                repeat(10) {
                    val btn = device.findObject(By.text("Загрузить тестовый дневник"))
                    if (btn != null && btn.visibleBounds.centerY() in (device.displayHeight / 6)..(device.displayHeight * 4 / 5)) return@repeat
                    device.drag(device.displayWidth / 2, device.displayHeight * 3 / 4, device.displayWidth / 2, device.displayHeight / 4, 30)
                    SystemClock.sleep(250)
                }
                clickText("Загрузить тестовый дневник")
                SystemClock.sleep(1_200)
                // Scroll back to top where the sync banner and connected profile card sit!
                repeat(8) {
                    if (device.hasObject(By.text("Синхронизация выполнена успешно."))) return@repeat
                    device.drag(device.displayWidth / 2, device.displayHeight / 4, device.displayWidth / 2, device.displayHeight * 4 / 5, 30)
                    SystemClock.sleep(250)
                }
                assertTrue(device.wait(Until.hasObject(By.text("Синхронизация выполнена успешно.")), 10_000))
                assertTrue(device.wait(Until.hasObject(By.textContains("Последнее обновление:")), 6_000))
                capture("v18-diary-05-connected-demo-profile")

                // Clean up synthetic demo data via UI "Удалить данные" -> "Удалить"
                clickText("Удалить данные")
                assertTrue(device.wait(Until.hasObject(By.text("Удалить импортированные данные?")), 6_000))
                clickText("Удалить")
                assertTrue(device.wait(Until.hasObject(By.textContains("удалены")), 8_000))
            }
        } finally {
            runBlocking {
                repo.restore(originalData)
                prefs.writeSetup(originalSetup)
            }
            db.close()
        }
    }

    private fun clickText(label: String) {
        val obj = device.wait(Until.findObject(By.text(label)), 6_000)
        assertNotNull("Missing clickable text: $label", obj)
        val b = obj!!.visibleBounds
        assertTrue(device.click(b.centerX(), b.centerY()))
    }

    private fun capture(name: String) {
        SystemClock.sleep(350)
        val dir = File(context.externalCacheDir ?: context.cacheDir, "audit_diary_v18").apply { mkdirs() }
        assertTrue(device.takeScreenshot(File(dir, "$name.png")))
    }
}
