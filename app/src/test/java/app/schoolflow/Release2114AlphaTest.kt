package app.schoolflow

import android.net.Uri
import app.schoolflow.data.*
import app.schoolflow.diary.*
import app.schoolflow.domain.validate
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Alpha 2.1.14 Critical Auth Crash & Post-Auth Idle Stability Test Suite.
 *
 * Covers:
 * - Confirmed root-cause regressions (optional-endpoint 401 token wipe, HTTP 499/404 misclassification
 *   in exchangeMosTokenForMesh, malformed URL/header/SecurityException crash in getJson, Keystore
 *   failure in activateTokenIfNeeded, DiaryBundleMerger subject rename validation crash,
 *   background coroutine/Flow error isolation).
 * - All 8 mandatory test scenarios from the Alpha 2.1.14 specification:
 *   1. Initial authorization
 *   2. Re-authorization
 *   3. 30 minutes of simulated inactivity after login
 *   4. App restart recovery
 *   5. Force-stop process & session restore
 *   6. Internet loss & recovery
 *   7. Token expiration & single-flight refresh
 *   8. Concurrent sync of grades, schedule, and homework
 */
class Release2114AlphaTest {

    @Before
    fun resetRateLimitGuard() {
        MeshAntiFraudGuard.resetForTests()
    }

    private class FakeTokenStorage(
        private val failNextSaveWithKeystoreError: AtomicBoolean = AtomicBoolean(false)
    ) : DiaryTokenStorage {
        private val tokens = ConcurrentHashMap<String, DiaryOAuthTokens>()
        private var handshake: PendingOAuthHandshake? = null
        private val clients = ConcurrentHashMap<Boolean, DiaryOAuthClientCredentials>()

        override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) {
            if (failNextSaveWithKeystoreError.compareAndSet(true, false)) {
                throw IllegalStateException("Simulated AndroidKeyStore ProviderException")
            }
            this.tokens[accountId] = tokens
        }

        override fun loadTokens(accountId: String): DiaryOAuthTokens? = tokens[accountId]
        override fun removeTokens(accountId: String) { tokens.remove(accountId) }
        override fun savePendingHandshake(handshake: PendingOAuthHandshake) { this.handshake = handshake }
        override fun consumePendingHandshake(state: String): PendingOAuthHandshake? {
            val h = handshake ?: return null
            handshake = null
            return if (h.state == state) h else null
        }
        override fun clearPendingHandshake() { handshake = null }
        override fun saveClientCredentials(isCollege: Boolean, creds: DiaryOAuthClientCredentials) { clients[isCollege] = creds }
        override fun loadClientCredentials(isCollege: Boolean): DiaryOAuthClientCredentials? = clients[isCollege]
        override fun clearClientCredentials(isCollege: Boolean) { clients.remove(isCollege) }
        override fun clearAll() {
            tokens.clear()
            handshake = null
            clients.clear()
        }
    }

    private fun makeJwt(expDeltaSec: Long, sub: String = "student-2114"): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val exp = (System.currentTimeMillis() / 1000L) + expDeltaSec
        val payload = enc.encodeToString("""{"exp":$exp,"sub":"$sub","rls":"1:{student}"}""".toByteArray())
        return "$header.$payload.sig2114"
    }

    private fun startServer(
        handler: (method: String, path: String, query: String, authHeader: String, body: String) -> Pair<Int, String>
    ): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val method = ex.requestMethod
            val path = ex.requestURI.path.orEmpty()
            val query = ex.requestURI.rawQuery.orEmpty()
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            val body = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            val (code, respBody) = handler(method, path, query, auth, body)
            val bytes = respBody.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server to "http://127.0.0.1:${server.address.port}"
    }

    private fun testAccount(id: String = "acc-2114", extId: String = "9002") = DiaryAccountEntity(
        id = id,
        ownerKey = "local",
        providerId = DiaryProviderId.MESH.wireId,
        externalStudentId = extId,
        displayName = "Иван Петров",
        className = "10А",
        schoolName = "Школа № 179",
        active = true,
        autoSyncEnabled = true
    )

    // -------------------------------------------------------------------------
    // ROOT CAUSE 1: Optional enrichment endpoint HTTP 401 MUST NOT trigger
    // global refresh-token wipe or ReauthenticationRequired when JWT is valid!
    // -------------------------------------------------------------------------
    @Test
    fun optionalEndpoint401WithValidJwtDoesNotWipeRefreshTokensOrLogout() = runBlocking {
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val validJwt = makeJwt(3600L, "opt401-student")
        val refreshAttempts = AtomicInteger(0)
        val hits = CopyOnWriteArrayList<String>()

        val (server, base) = startServer { _, path, _, _, _ ->
            hits += path
            when {
                path == "/api/ej/acl/v1/mod-acl/users/profile_info" ->
                    200 to """[{"id":9001,"type":"StudentProfile"}]"""
                path == "/api/family/mobile/v1/profile" ->
                    200 to """{"profile":{"id":9001},"children":[{"id":9002,"contingent_guid":"guid-opt401-0001","first_name":"Иван","last_name":"Петров","class_name":"10А","school":{"short_name":"Школа № 179"}}]}"""
                path == "/api/eventcalendar/v1/api/events" ->
                    200 to """{"response":[{"id":"ev-1","schedule_item_id":5001,"subject_id":101,"subject_name":"Алгебра","start_at":"${yesterday}T08:30:00+03:00","finish_at":"${yesterday}T09:15:00+03:00"}]}"""
                path == "/api/family/mobile/v1/marks" ->
                    200 to """{"payload":[{"id":"m-1","student_id":9002,"subject_id":101,"subject_name":"Алгебра","value":5,"weight":1,"date":"$today"}]}"""
                path == "/api/family/mobile/v1/homeworks/short" ->
                    200 to """{"payload":[]}"""
                // Optional enrichment endpoints reject mobile token with HTTP 401!
                path == "/api/family/mobile/v1/schedule" ->
                    200 to """{"date":"$yesterday","activities":[{"type":"LESSON","begin_time":"08:30","lesson":{"id":5001,"subject_id":101}}]}"""
                path == "/api/family/web/v1/schedule" ||
                    path == "/api/family/mobile/v1/lesson_schedule_items" ||
                    path.startsWith("/api/family/mobile/v1/lesson_schedule_items/") ||
                    path.startsWith("/api/family/mobile/v1/student/") ||
                    path == "/api/family/web/v1/homeworks" ||
                    path == "/api/family/mobile/v1/visits" ->
                    401 to """{"message":"Subsystem web token required"}"""
                // Refresh endpoint fails (e.g., QR/mobile token cannot refresh on web or returns 401)
                path == "/v3/token/refresh" || path == "/sps/oauth/te" -> {
                    refreshAttempts.incrementAndGet()
                    401 to """{"error":"invalid_grant"}"""
                }
                else -> 200 to """{"payload":[]}"""
            }
        }
        try {
            val storage = FakeTokenStorage()
            val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
                authBaseUrl = base
                schoolApiBaseUrl = base
                clientIdOverride = "static-cid"
                clientSecretOverride = "static-secret"
            }
            val provider = MeshProvider(auth, storage, OkHttpClient()).apply {
                apiBaseOverride = "$base/api"
                secondaryBaseOverride = base
            }
            val oauth = DiaryOAuthManager({ if (it == DiaryProviderId.MESH) auth else null }, storage)
            provider.oauthManager = oauth

            val acc = testAccount()
            storage.saveTokensAtomic(
                acc.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = validJwt,
                    refreshToken = "mos-ref-must-survive",
                    meshRefreshToken = "mesh-ref-must-survive",
                    mosRefreshToken = "mos-ref-must-survive",
                    expiresAtEpochMs = System.currentTimeMillis() + 3600_000L,
                    profileId = "9001",
                    roleId = "1",
                    tokenVersion = 1L
                ),
                allowVersionReset = true
            )
            oauth.markAuthenticated(DiaryProviderId.MESH, acc.id, acc.displayName)

            val res = provider.fetchBundle(acc, DiaryDateRange(yesterday, today, scheduleOnly = false))
            assertTrue("Core sync must succeed even when optional enrichment endpoints return 401: $res", res is DiaryFetchResult.Success)
            assertEquals("Optional endpoint 401 with valid JWT must NOT force token refresh", 0, refreshAttempts.get())
            assertTrue("Session must remain Authenticated, was ${oauth.sessionState.value}", oauth.sessionState.value is DiarySessionState.Authenticated)
            assertFalse("SessionExpired sheet must NOT be emitted", oauth.flowState.value is DiaryAuthFlowState.SessionExpired)

            val savedTokens = storage.loadTokens(acc.id)
            assertNotNull(savedTokens)
            assertEquals("meshRefreshToken must NOT be wiped", "mesh-ref-must-survive", savedTokens!!.meshRefreshToken)
            assertEquals("mosRefreshToken must NOT be wiped", "mos-ref-must-survive", savedTokens.mosRefreshToken)
        } finally {
            server.stop(0)
        }
    }

    // -------------------------------------------------------------------------
    // ROOT CAUSE 2: Transient HTTP 499/408/404 from school.mos.ru/v3/auth/sudir/auth
    // during Tier-2 refresh MUST be ServiceUnavailable (NOT Unauthorized -> token wipe!)
    // -------------------------------------------------------------------------
    @Test
    fun transient499OnSudirExchangeDoesNotWipeTokensOrLogout() = runBlocking {
        val (server, base) = startServer { _, path, _, _, _ ->
            when (path) {
                "/v3/token/refresh" -> 404 to """{"msg":"token_expired"}"""
                "/sps/oauth/te" -> 200 to """{"access_token":"mos-tok-2","refresh_token":"mos-ref-2","expires_in":3600}"""
                // nginx 499 / proxy disconnect on school.mos.ru
                "/v3/auth/sudir/auth" -> 499 to """"""
                else -> 200 to "{}"
            }
        }
        try {
            val storage = FakeTokenStorage()
            val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
                authBaseUrl = base
                schoolApiBaseUrl = base
                clientIdOverride = "static-cid"
                clientSecretOverride = "static-secret"
            }
            val oauth = DiaryOAuthManager({ if (it == DiaryProviderId.MESH) auth else null }, storage)
            val acc = testAccount()
            storage.saveTokensAtomic(
                acc.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = makeJwt(-120L),
                    refreshToken = "mos-ref-1",
                    meshRefreshToken = "mesh-ref-1",
                    mosRefreshToken = "mos-ref-1",
                    expiresAtEpochMs = System.currentTimeMillis() - 120_000L,
                    tokenVersion = 1L
                ),
                allowVersionReset = true
            )
            oauth.markAuthenticated(DiaryProviderId.MESH, acc.id, acc.displayName)

            val res = oauth.refreshTokensSafely(acc.id, DiaryProviderId.MESH, acc.displayName, force = false)
            assertTrue("Expected Failure on 499, got $res", res is DiaryAuthExchangeResult.Failure)
            val err = (res as DiaryAuthExchangeResult.Failure).error
            assertTrue("HTTP 499 must map to ServiceUnavailable, NOT Unauthorized! Was: $err", err is DiaryProviderError.ServiceUnavailable)
            assertTrue(
                "Session must transition to TemporarilyUnavailable (NOT ReauthenticationRequired), was ${oauth.sessionState.value}",
                oauth.sessionState.value is DiarySessionState.TemporarilyUnavailable
            )
            val saved = storage.loadTokens(acc.id)!!
            assertEquals("mosRefreshToken must stay intact after 499", "mos-ref-1", saved.mosRefreshToken)
        } finally {
            server.stop(0)
        }
    }

    // -------------------------------------------------------------------------
    // ROOT CAUSE 3: Malformed header/URL chars or Keystore error during
    // activateTokenIfNeeded MUST NEVER throw uncaught exceptions out of fetchBundle!
    // -------------------------------------------------------------------------
    @Test
    fun invalidHeaderTokenOrKeystoreWriteFailureInActivateDoesNotCrashFetchBundle() = runBlocking {
        val today = LocalDate.now()
        val (server, base) = startServer { _, path, _, _, _ ->
            when {
                path == "/api/ej/acl/v1/mod-acl/users/profile_info" ->
                    200 to """[{"id":9001,"type":"StudentProfile"}]"""
                path == "/api/family/mobile/v1/profile" ->
                    200 to """{"profile":{"id":9001},"children":[{"id":9002,"contingent_guid":"guid-ks-0001","first_name":"Иван","last_name":"Петров"}]}"""
                path == "/api/eventcalendar/v1/api/events" ->
                    200 to """{"response":[]}"""
                path == "/api/family/mobile/v1/marks" ->
                    200 to """{"payload":[]}"""
                path == "/api/family/mobile/v1/homeworks/short" ->
                    200 to """{"payload":[]}"""
                else -> 200 to """{"payload":[]}"""
            }
        }
        try {
            // Case A: Keystore throws during activateTokenIfNeeded saveTokensAtomic
            val failSave = AtomicBoolean(false)
            val storage = FakeTokenStorage(failSave)
            val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
                authBaseUrl = base
                schoolApiBaseUrl = base
                clientIdOverride = "static-cid"
            }
            val provider = MeshProvider(auth, storage, OkHttpClient()).apply {
                apiBaseOverride = "$base/api"
                secondaryBaseOverride = base
            }
            val acc = testAccount()
            storage.saveTokensAtomic(
                acc.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = makeJwt(3600L),
                    expiresAtEpochMs = System.currentTimeMillis() + 3600_000L,
                    profileId = "", // triggers activateTokenIfNeeded -> saveTokensAtomic!
                    roleId = "1"
                ),
                allowVersionReset = true
            )
            failSave.set(true)
            val resA = provider.fetchBundle(acc, DiaryDateRange(today, today))
            assertTrue("Keystore write failure during activation must NOT crash fetchBundle: $resA", resA is DiaryFetchResult.Success)

            // Case B: Non-ASCII / control character inside accessToken (would throw IllegalArgumentException in OkHttp Request.Builder)
            storage.saveTokensAtomic(
                acc.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = "bad\ntoken\u0410",
                    expiresAtEpochMs = System.currentTimeMillis() + 3600_000L,
                    profileId = "9001"
                ),
                allowVersionReset = true
            )
            provider.clearResponseCache(acc.id)
            val resB = provider.fetchBundle(acc, DiaryDateRange(today, today))
            assertTrue("Malformed token header must return Failure cleanly, never throw IllegalArgumentException: $resB", resB is DiaryFetchResult.Failure)
        } finally {
            server.stop(0)
        }
    }

    // -------------------------------------------------------------------------
    // ROOT CAUSE 4: DiaryBundleMerger subject rename must never leave duplicate
    // lowercase names that crash SchoolData.validate() with InvalidData(NAME)
    // -------------------------------------------------------------------------
    @Test
    fun bundleMergerSubjectRenamePreservesSchoolDataValidationInvariant() {
        val acc = testAccount()
        val existingSubjectA = SubjectEntity(id = "sub-a", name = "Иностранный язык", color = 0, icon = SubjectCatalog.DEFAULT_ICON)
        val existingSubjectB = SubjectEntity(id = "sub-b", name = "Иностранный язык (английский)", color = 1, icon = SubjectCatalog.DEFAULT_ICON)
        val current = SchoolData(subjects = listOf(existingSubjectA, existingSubjectB))
        val initialLinks = listOf(
            ExternalEntityLinkEntity(
                accountId = acc.id,
                ownerKey = "local",
                providerId = DiaryProviderId.MESH.wireId,
                entityType = "subject",
                externalId = "101",
                localEntityId = existingSubjectA.id,
                contentHash = "h1"
            ),
            ExternalEntityLinkEntity(
                accountId = acc.id,
                ownerKey = "local",
                providerId = DiaryProviderId.MESH.wireId,
                entityType = "subject",
                externalId = "102",
                localEntityId = existingSubjectB.id,
                contentHash = "h2"
            )
        )
        val bundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("9002", "Иван Петров"),
            subjects = listOf(
                // Tries to expand sub-a to same name as sub-b (case-insensitively) AND rename a third listed subject
                ExternalSubject("101", "иностранный язык (английский)", listed = true),
                ExternalSubject("102", "Иностранный язык (английский)", listed = true),
                ExternalSubject("103", "Иностранный язык", listed = true)
            )
        )
        val merged = DiaryBundleMerger.merge(
            account = acc,
            bundle = bundle,
            current = current,
            initialLinks = initialLinks,
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        // Must NOT throw InvalidData(Issue.NAME)
        merged.nextData.validate()
    }

    // -------------------------------------------------------------------------
    // MANDATORY SCENARIO 8: Concurrent sync of grades, schedule, homework +
    // single-flight token expiration (Scenario 7) + 30 min simulated idle (Scenario 3)
    // -------------------------------------------------------------------------
    @Test
    fun concurrentSyncAnd30MinSimulatedIdleKeepSessionAuthenticated() = runBlocking {
        val today = LocalDate.now()
        val refreshCount = AtomicInteger(0)
        val currentValidToken = java.util.concurrent.atomic.AtomicReference(makeJwt(3600L, "v1"))

        val (server, base) = startServer { _, path, _, authHdr, _ ->
            val bearer = authHdr.removePrefix("Bearer ").trim()
            when {
                path == "/v3/token/refresh" -> {
                    val n = refreshCount.incrementAndGet()
                    val next = makeJwt(3600L, "v$n")
                    currentValidToken.set(next)
                    200 to """{"mesh_access_token":"$next","mesh_refresh_token":"mesh-ref-$n"}"""
                }
                path == "/api/ej/acl/v1/mod-acl/users/profile_info" ->
                    200 to """[{"id":9001,"type":"StudentProfile"}]"""
                path == "/api/family/mobile/v1/profile" -> {
                    if (bearer != currentValidToken.get()) 401 to """{"error":"expired"}"""
                    else 200 to """{"profile":{"id":9001},"children":[{"id":9002,"contingent_guid":"guid-conc-0001","first_name":"Иван","last_name":"Петров"}]}"""
                }
                path == "/api/eventcalendar/v1/api/events" -> {
                    if (bearer != currentValidToken.get()) 401 to """{"error":"expired"}"""
                    else 200 to """{"response":[{"id":"ev-c1","schedule_item_id":8001,"subject_id":101,"subject_name":"Алгебра","start_at":"${today}T08:30:00+03:00","finish_at":"${today}T09:15:00+03:00","teacher":{"user_id":7,"last_name":"Иванова","first_name":"Мария"}}]}"""
                }
                path == "/api/family/mobile/v1/marks" -> {
                    if (bearer != currentValidToken.get()) 401 to """{"error":"expired"}"""
                    else 200 to """{"payload":[{"id":"m-c1","student_id":9002,"subject_id":101,"subject_name":"Алгебра","value":5,"weight":1,"date":"$today"}]}"""
                }
                path == "/api/family/mobile/v1/homeworks/short" -> {
                    if (bearer != currentValidToken.get()) 401 to """{"error":"expired"}"""
                    else 200 to """{"payload":[{"homework_entry_student_id":"hw-c1","subject_id":101,"subject_name":"Алгебра","description":"№15","date_prepared_for":"$today"}]}"""
                }
                else -> 200 to """{"payload":[]}"""
            }
        }
        try {
            val storage = FakeTokenStorage()
            val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
                authBaseUrl = base
                schoolApiBaseUrl = base
                clientIdOverride = "static-cid"
            }
            val provider = MeshProvider(auth, storage, OkHttpClient()).apply {
                apiBaseOverride = "$base/api"
                secondaryBaseOverride = base
            }
            val oauth = DiaryOAuthManager({ if (it == DiaryProviderId.MESH) auth else null }, storage)
            provider.oauthManager = oauth

            val acc = testAccount()
            // Start with an EXPIRED token to exercise single-flight refresh across concurrent syncs
            storage.saveTokensAtomic(
                acc.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = makeJwt(-60L, "expired-v0"),
                    refreshToken = "mos-ref-0",
                    meshRefreshToken = "mesh-ref-0",
                    mosRefreshToken = "mos-ref-0",
                    expiresAtEpochMs = System.currentTimeMillis() - 60_000L,
                    profileId = "9001"
                ),
                allowVersionReset = true
            )
            oauth.markAuthenticated(DiaryProviderId.MESH, acc.id, acc.displayName)

            // Concurrent full sync (grades+schedule+homework) + schedule-only week sync + token reads
            val results = (1..8).map { idx ->
                async {
                    provider.fetchBundle(acc, DiaryDateRange(today, today, scheduleOnly = idx % 2 == 0))
                }
            }.awaitAll()

            assertTrue("All concurrent syncs must succeed: $results", results.all { it is DiaryFetchResult.Success })
            assertEquals("Single-flight lock must issue exactly 1 refresh across 8 concurrent syncs", 1, refreshCount.get())
            assertTrue("Session must be Authenticated", oauth.sessionState.value is DiarySessionState.Authenticated)

            // Simulate 30 minutes of periodic background ticks (6 cycles x 5 min with 2 token rotations)
            repeat(6) { tick ->
                if (tick == 2 || tick == 5) {
                    val cur = storage.loadTokens(acc.id)!!
                    storage.saveTokensAtomic(
                        acc.id,
                        cur.copy(accessToken = makeJwt(-30L, "exp-$tick"), expiresAtEpochMs = System.currentTimeMillis() - 30_000L),
                        expectedMinVersion = cur.tokenVersion
                    )
                }
                val r = provider.fetchBundle(acc, DiaryDateRange(today, today, scheduleOnly = tick % 2 == 1))
                assertTrue("Tick $tick must succeed: $r", r is DiaryFetchResult.Success)
                assertTrue("Tick $tick must keep Authenticated state", oauth.sessionState.value is DiarySessionState.Authenticated)
            }
            assertEquals("Expected exactly 3 refreshes total (initial + 2 simulated rotations)", 3, refreshCount.get())
        } finally {
            server.stop(0)
        }
    }

    // -------------------------------------------------------------------------
    // MANDATORY SCENARIOS 1, 2, 4, 5, 6, 7:
    // Initial auth -> Restart restore -> Internet loss & recovery ->
    // Confirmed server revocation -> Re-authorization -> Version 2.1.14
    // -------------------------------------------------------------------------
    @Test
    fun fullLifecycleInitialAuthRestartOfflineRecoveryAndReAuth() = runBlocking {
        val today = LocalDate.now()
        val offline = AtomicBoolean(false)
        val revokeRefresh = AtomicBoolean(false)
        val validJwt = java.util.concurrent.atomic.AtomicReference(makeJwt(3600L, "life-v1"))

        val (server, base) = startServer { _, path, _, authHdr, _ ->
            if (offline.get()) {
                return@startServer 503 to """{"error":"temporarily_unavailable"}"""
            }
            val bearer = authHdr.removePrefix("Bearer ").trim()
            when {
                path == "/sps/oauth/te" -> {
                    if (revokeRefresh.get()) 401 to """{"error":"invalid_grant"}"""
                    else 200 to """{"access_token":"mos-life-1","refresh_token":"mos-ref-life-1","expires_in":3600}"""
                }
                path == "/v3/auth/sudir/auth" ->
                    200 to """{"user_authentication_for_mobile_response":{"mesh_access_token":"${validJwt.get()}","mesh_refresh_token":"mesh-ref-life-1","profile_id":"9001"}}"""
                path == "/v3/token/refresh" -> {
                    if (revokeRefresh.get()) 401 to """{"error":"invalid_grant"}"""
                    else {
                        val next = makeJwt(3600L, "life-refreshed")
                        validJwt.set(next)
                        200 to """{"mesh_access_token":"$next","mesh_refresh_token":"mesh-ref-life-2"}"""
                    }
                }
                path == "/api/ej/acl/v1/mod-acl/users/profile_info" ->
                    200 to """[{"id":9001,"type":"StudentProfile"}]"""
                path == "/api/family/mobile/v1/profile" -> {
                    if (bearer != validJwt.get()) 401 to """{"error":"expired"}"""
                    else 200 to """{"profile":{"id":9001},"children":[{"id":9002,"contingent_guid":"guid-life-0001","first_name":"Иван","last_name":"Петров","class_name":"10А"}]}"""
                }
                path == "/api/eventcalendar/v1/api/events" -> {
                    if (bearer != validJwt.get()) 401 to """{"error":"expired"}"""
                    else 200 to """{"response":[{"id":"ev-life-1","schedule_item_id":6001,"subject_id":101,"subject_name":"Алгебра","start_at":"${today}T08:30:00+03:00","finish_at":"${today}T09:15:00+03:00"}]}"""
                }
                path == "/api/family/mobile/v1/marks" -> {
                    if (bearer != validJwt.get()) 401 to """{"error":"expired"}"""
                    else 200 to """{"payload":[{"id":"m-life-1","student_id":9002,"subject_id":101,"subject_name":"Алгебра","value":5,"weight":1,"date":"$today"}]}"""
                }
                path == "/api/family/mobile/v1/homeworks/short" -> {
                    if (bearer != validJwt.get()) 401 to """{"error":"expired"}"""
                    else 200 to """{"payload":[]}"""
                }
                else -> 200 to """{"payload":[]}"""
            }
        }
        try {
            val storage = FakeTokenStorage()
            fun createStack(): Triple<MeshOAuthAuthenticator, MeshProvider, DiaryOAuthManager> {
                val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
                    authBaseUrl = base
                    schoolApiBaseUrl = base
                    clientIdOverride = "cid-life"
                    clientSecretOverride = "csec-life"
                }
                val provider = MeshProvider(auth, storage, OkHttpClient()).apply {
                    apiBaseOverride = "$base/api"
                    secondaryBaseOverride = base
                }
                val oauth = DiaryOAuthManager({ if (it == DiaryProviderId.MESH) auth else null }, storage)
                provider.oauthManager = oauth
                return Triple(auth, provider, oauth)
            }

            val acc = testAccount("acc-life")

            // 1. Initial authorization (PKCE code exchange -> mos -> sudir -> atomic save)
            val (auth1, provider1, oauth1) = createStack()
            val handshake = PendingOAuthHandshake(
                providerId = DiaryProviderId.MESH,
                state = "st-life-1",
                codeVerifier = "verifier-life-1",
                redirectUri = "dnevnik-mes://oauth2redirect",
                isCollege = false
            )
            val exchanged = auth1.exchangeAuthorizationCode("code-life-1", handshake)
            assertTrue("Initial exchange must succeed: $exchanged", exchanged is DiaryAuthExchangeResult.Success)
            val initialTokens = (exchanged as DiaryAuthExchangeResult.Success).tokens
            storage.saveTokensAtomic(acc.id, initialTokens, allowVersionReset = true)
            oauth1.markAuthenticated(DiaryProviderId.MESH, acc.id, acc.displayName)
            val firstSync = provider1.fetchBundle(acc, DiaryDateRange(today, today))
            assertTrue("Initial sync must succeed: $firstSync", firstSync is DiaryFetchResult.Success)

            // 4 & 5. Process restart / force-stop simulation: brand-new manager & provider over persisted storage
            val (_, provider2, oauth2) = createStack()
            val restoredTokens = storage.loadTokens(acc.id)
            assertNotNull("Persisted tokens must survive restart", restoredTokens)
            oauth2.markAuthenticated(DiaryProviderId.MESH, acc.id, acc.displayName)
            val afterRestart = provider2.fetchBundle(acc, DiaryDateRange(today, today))
            assertTrue("Post-restart sync must succeed without re-login: $afterRestart", afterRestart is DiaryFetchResult.Success)

            // 6a. Internet loss (unreachable host + 503 outage) -> MUST NOT wipe tokens or require re-auth
            offline.set(true)
            provider2.clearResponseCache(acc.id)
            val offlineRes = provider2.fetchBundle(acc, DiaryDateRange(today, today))
            assertTrue("Offline sync returns Failure", offlineRes is DiaryFetchResult.Failure)
            assertFalse("Outage must NOT return Unauthorized", (offlineRes as DiaryFetchResult.Failure).error is DiaryProviderError.Unauthorized)
            assertNotNull("Tokens must remain intact during outage", storage.loadTokens(acc.id))
            assertEquals("meshRefreshToken must remain intact", "mesh-ref-life-1", storage.loadTokens(acc.id)!!.meshRefreshToken)

            // Also test real socket connect failure (closed port)
            provider2.apiBaseOverride = "http://127.0.0.1:1/api"
            val netLoss = provider2.fetchBundle(acc, DiaryDateRange(today, today))
            assertTrue("Network loss must map to NetworkUnavailable: $netLoss", (netLoss as? DiaryFetchResult.Failure)?.error is DiaryProviderError.NetworkUnavailable)
            assertNotNull("Tokens must remain intact during network loss", storage.loadTokens(acc.id))

            // 6b. Internet recovery -> sync resumes cleanly
            provider2.apiBaseOverride = "$base/api"
            offline.set(false)
            val recovered = provider2.fetchBundle(acc, DiaryDateRange(today, today))
            assertTrue("Recovery sync must succeed: $recovered", recovered is DiaryFetchResult.Success)

            // 7. Confirmed server revocation (both Tier-1 and Tier-2 rejected) -> ReauthenticationRequired
            revokeRefresh.set(true)
            val cur = storage.loadTokens(acc.id)!!
            storage.saveTokensAtomic(
                acc.id,
                cur.copy(accessToken = makeJwt(-120L, "revoked"), expiresAtEpochMs = System.currentTimeMillis() - 120_000L, mosRefreshToken = ""),
                expectedMinVersion = cur.tokenVersion
            )
            val revokedRes = oauth2.refreshTokensSafely(acc.id, DiaryProviderId.MESH, acc.displayName, force = false)
            assertTrue("Revoked refresh must fail with Unauthorized: $revokedRes", (revokedRes as? DiaryAuthExchangeResult.Failure)?.error is DiaryProviderError.Unauthorized)
            assertTrue("Session must transition to ReauthenticationRequired", oauth2.sessionState.value is DiarySessionState.ReauthenticationRequired)

            // 2. Re-authorization after revocation / sign-out -> clean new session without conflicts
            revokeRefresh.set(false)
            val nextJwt = makeJwt(3600L, "life-reauth-v2")
            validJwt.set(nextJwt)
            val (auth3, provider3, oauth3) = createStack()
            val reExchanged = auth3.exchangeAuthorizationCode("code-life-2", handshake.copy(state = "st-life-2"))
            assertTrue("Re-auth exchange must succeed: $reExchanged", reExchanged is DiaryAuthExchangeResult.Success)
            storage.saveTokensAtomic(acc.id, (reExchanged as DiaryAuthExchangeResult.Success).tokens, allowVersionReset = true)
            oauth3.markAuthenticated(DiaryProviderId.MESH, acc.id, acc.displayName)
            val reSync = provider3.fetchBundle(acc, DiaryDateRange(today, today))
            assertTrue("Re-auth sync must succeed cleanly: $reSync", reSync is DiaryFetchResult.Success)
            assertTrue("Session must be Authenticated after re-auth", oauth3.sessionState.value is DiarySessionState.Authenticated)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun versionMetadataIs2114Alpha() {
        assertEquals(93, BuildConfig.VERSION_CODE)
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
    }
}
