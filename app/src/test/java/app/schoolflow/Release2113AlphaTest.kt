package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.*
import app.schoolflow.domain.day
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Alpha 2.1.13 Critical Authentication, Session Stability & Past-Lesson Teachers Test Suite.
 *
 * Covers AUTH-001..AUTH-020 (local/mocked architecture invariants; live MЭШ server verification
 * remains explicitly marked BLOCKED in QA reports whenever a real profile is unavailable)
 * and P1 teacher resolution across past, current, and future lessons.
 */
class Release2113AlphaTest {

    private val account = DiaryAccountEntity(
        id = "acc-mesh-2113",
        ownerKey = "local",
        providerId = DiaryProviderId.MESH.wireId,
        externalStudentId = "600",
        displayName = "Иванов Олег",
        regionLabel = "Москва"
    )

    @Before
    fun resetAntiFraudState() {
        MeshAntiFraudGuard.resetForTests()
    }

    private fun makeJwt(deltaSec: Long, sub: String = "student-0123456789abcdef"): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val exp = (System.currentTimeMillis() / 1000L) + deltaSec
        val header = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
        val payload = enc.encodeToString("""{"exp":$exp,"sub":"$sub","rls":"1:{student}"}""".toByteArray(Charsets.UTF_8))
        return "$header.$payload.sig-placeholder-2113"
    }

    private class InMemoryKvBacking(
        val map: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        @Volatile var failOnExactKey: String? = null,
        @Volatile var corruptOnFail: Boolean = false
    ) : DualSlotKvBacking {
        override fun get(key: String): String? = map[key]
        override fun putCommit(key: String, value: String): Boolean {
            if (failOnExactKey != null && key == failOnExactKey) {
                if (corruptOnFail) {
                    map[key] = "CORRUPTED_PARTIAL_WRITE"
                }
                return false
            }
            map[key] = value
            return true
        }
        override fun removeCommit(key: String): Boolean {
            map.remove(key)
            return true
        }
        override fun clearCommit(): Boolean {
            map.clear()
            return true
        }
    }

    private class TestTokenStorage(
        val kv: InMemoryKvBacking = InMemoryKvBacking(),
        @Volatile var simulateDecryptFailure: Boolean = false
    ) : DiaryTokenStorage {
        private val engine = AtomicDualSlotTokenEngine(
            backing = kv,
            encryptor = { raw -> "ENC:$raw" },
            decryptor = { blob ->
                if (simulateDecryptFailure) throw IllegalStateException("Keystore temporarily locked")
                require(blob.startsWith("ENC:")) { "Corrupt encrypted blob" }
                blob.removePrefix("ENC:")
            }
        )
        private val handshakes = ConcurrentHashMap<String, PendingOAuthHandshake>()
        private val clientCreds = ConcurrentHashMap<Boolean, DiaryOAuthClientCredentials>()

        override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) {
            engine.saveAtomic(accountId, tokens, allowVersionReset = false)
        }

        override fun saveTokensAtomic(
            accountId: String,
            tokens: DiaryOAuthTokens,
            expectedMinVersion: Long,
            allowVersionReset: Boolean
        ): DiaryOAuthTokens = engine.saveAtomic(accountId, tokens, expectedMinVersion, allowVersionReset)

        override fun loadTokens(accountId: String): DiaryOAuthTokens? =
            (engine.loadResult(accountId) as? DiaryTokenLoadResult.Loaded)?.tokens

        override fun loadTokensResult(accountId: String): DiaryTokenLoadResult = engine.loadResult(accountId)

        override fun removeTokens(accountId: String) = engine.remove(accountId)
        override fun savePendingHandshake(handshake: PendingOAuthHandshake) { handshakes[handshake.state] = handshake }
        override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = handshakes.remove(state)
        override fun clearPendingHandshake() = handshakes.clear()
        override fun saveClientCredentials(isCollege: Boolean, creds: DiaryOAuthClientCredentials) { clientCreds[isCollege] = creds }
        override fun loadClientCredentials(isCollege: Boolean): DiaryOAuthClientCredentials? = clientCreds[isCollege]
        override fun clearClientCredentials(isCollege: Boolean) { clientCreds.remove(isCollege) }
        override fun clearAll() {
            engine.clearCache()
            kv.clearCommit()
            handshakes.clear()
            clientCreds.clear()
        }
        fun simulateProcessRestart(): TestTokenStorage = TestTokenStorage(kv = kv)
    }

    private fun buildRegistryAndManager(
        httpClient: OkHttpClient,
        tokenStore: DiaryTokenStorage,
        staticClientId: String? = "cid-2113"
    ): Triple<MeshOAuthAuthenticator, MeshProvider, DiaryOAuthManager> {
        val meshAuth = MeshOAuthAuthenticator(httpClient).apply {
            clientIdOverride = staticClientId
            clientSecretOverride = if (staticClientId != null) "sec-2113" else null
            dynamicRegistrationEnabled = staticClientId == null
            authBaseUrl = "https://login.mos.ru"
            schoolApiBaseUrl = "https://school.mos.ru"
        }
        val meshProvider = MeshProvider(meshAuth, tokenStore, httpClient)
        val mySchoolAuth = MySchoolOAuthAuthenticator(httpClient)
        val mySchoolProvider = MySchoolProvider(mySchoolAuth, tokenStore, httpClient)
        val manager = DiaryOAuthManager(
            authProviderLookup = { id ->
                when (id) {
                    DiaryProviderId.MESH -> meshAuth
                    DiaryProviderId.MY_SCHOOL -> mySchoolAuth
                    else -> null
                }
            },
            tokenStorage = tokenStore
        )
        meshProvider.oauthManager = manager
        mySchoolProvider.oauthManager = manager
        return Triple(meshAuth, meshProvider, manager)
    }

    private fun okJson(req: okhttp3.Request, body: String, code: Int = 200, headers: Map<String, String> = emptyMap()): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .body(body.toResponseBody())
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    // ==================== AUTH-001 & AUTH-002 ====================

    @Test
    fun auth001_and_auth002_firstLoginStoresBoundClientAndReopenNeverCorruptsActiveSession() = runBlocking {
        val freshJwt = makeJwt(3600, "first-login")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sps/oauth/register" -> okJson(req, """{"client_id":"dyn-cid-1","client_secret":"dyn-sec-1"}""")
                "/sps/oauth/ae" -> okJson(req, "<html>login</html>")
                "/sps/oauth/te" -> okJson(req, """{"access_token":"mos-tok-1","refresh_token":"mos-ref-1","expires_in":3600}""")
                "/v3/auth/sudir/auth" -> okJson(
                    req,
                    """{"user_authentication_for_mobile_response":{"mesh_access_token":"$freshJwt","mesh_refresh_token":"mesh-ref-1","profile_id":"55"}}"""
                )
                "/api/ej/acl/v1/mod-acl/users/profile_info" -> okJson(req, """[{"id":55,"type":"StudentProfile"}]""")
                "/api/family/mobile/v1/profile" -> okJson(
                    req,
                    """{"profile":{"id":55},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888","first_name":"Олег","last_name":"Иванов","class_name":"10А"}]}"""
                )
                else -> okJson(req, """{"payload":[],"response":[]}""")
            }
        }.build()

        val store = TestTokenStorage()
        val (auth, provider, manager) = buildRegistryAndManager(client, store, staticClientId = null)
        val prep = auth.prepareOfficialAuthorizationAsync(isCollege = false) as DiaryAuthPreparation.Ready
        val exchange = auth.exchangeAuthorizationCode("code-abc", prep.launchSpec.handshake)
        assertTrue("Expected first login exchange success: $exchange", exchange is DiaryAuthExchangeResult.Success)
        val tokens = (exchange as DiaryAuthExchangeResult.Success).tokens
        assertEquals("dyn-cid-1", tokens.oauthClientId)
        assertEquals("dyn-sec-1", tokens.oauthClientSecret)

        val saved = store.saveTokensAtomic(account.id, tokens, allowVersionReset = true)
        assertEquals(1L, saved.tokenVersion)
        manager.emitConnected(DiaryProviderId.MESH, account.id, account.displayName, DiarySyncOutcome(account.id, DiaryProviderId.MESH))
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)

        // AUTH-002: Re-opening account screen & resetting/cancelling auth UI must preserve active session!
        manager.resetState()
        assertEquals(DiaryAuthFlowState.Idle, manager.flowState.value)
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)

        manager.emitConnecting(DiaryProviderId.MESH, "Re-opening check")
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticating)
        manager.cancelAuthorization()
        assertEquals(DiaryAuthFlowState.Idle, manager.flowState.value)
        assertTrue(
            "Cancelling auth UI must restore previous Authenticated session",
            manager.sessionState.value is DiarySessionState.Authenticated
        )

        // Verify data fetch works cleanly afterward
        val bundle = provider.fetchBundle(account, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
        assertTrue(bundle is DiaryFetchResult.Success)
    }

    // ==================== AUTH-003 & AUTH-004 ====================

    @Test
    fun auth003_and_auth004_100NavigationSwitchesAnd50RestartsPreserveSession() = runBlocking {
        val validJwt = makeJwt(7200, "persistent-user")
        val refreshCalls = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/v3/token/refresh") refreshCalls.incrementAndGet()
            okJson(req, """{"profile":{"id":55},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888"}],"payload":[],"response":[]}""")
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = validJwt,
                meshRefreshToken = "mesh-ref-persist",
                mosRefreshToken = "mos-ref-persist",
                expiresAtEpochMs = System.currentTimeMillis() + 7_200_000L,
                profileId = "55",
                roleId = "1"
            ),
            allowVersionReset = true
        )

        // AUTH-003: 100 rapid section switches / token acquisitions
        val (_, _, manager) = buildRegistryAndManager(client, store)
        repeat(100) {
            val res = manager.obtainValidTokens(account.id, DiaryProviderId.MESH, account.displayName)
            assertTrue("Switch #$it must stay authenticated", res is DiaryAuthExchangeResult.Success)
            assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)
        }
        assertEquals("Valid token must require 0 network refreshes across 100 switches", 0, refreshCalls.get())

        // AUTH-004 + AUTH-011 + AUTH-012: 50 consecutive cold launches / process restarts / reboots
        var diskStore = store
        repeat(50) { launchIdx ->
            diskStore = diskStore.simulateProcessRestart()
            val (_, _, freshManager) = buildRegistryAndManager(client, diskStore)
            assertEquals(DiarySessionState.Initializing, freshManager.sessionState.value)
            val restored = freshManager.obtainValidTokens(account.id, DiaryProviderId.MESH, account.displayName)
            assertTrue("Restart #$launchIdx must restore valid tokens", restored is DiaryAuthExchangeResult.Success)
            assertEquals(validJwt, (restored as DiaryAuthExchangeResult.Success).tokens.accessToken)
            assertTrue("Restart #$launchIdx must enter Authenticated state", freshManager.sessionState.value is DiarySessionState.Authenticated)
        }
    }

    // ==================== AUTH-005 & AUTH-006 ====================

    @Test
    fun auth005_and_auth006_offlineLossKeepsSessionAndReconnectResumesSync() = runBlocking {
        val offline = AtomicBoolean(true)
        val rotatedJwt = makeJwt(3600, "reconnected")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (offline.get()) throw IOException("Network unreachable (airplane mode)")
            val req = chain.request()
            when (req.url.encodedPath) {
                "/v3/token/refresh" -> okJson(req, """{"mesh_access_token":"$rotatedJwt","mesh_refresh_token":"mesh-ref-2"}""")
                "/api/ej/acl/v1/mod-acl/users/profile_info" -> okJson(req, """[{"id":55,"type":"StudentProfile"}]""")
                "/api/family/mobile/v1/profile" -> okJson(
                    req,
                    """{"profile":{"id":55},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888","first_name":"Олег","last_name":"Иванов"}]}"""
                )
                else -> okJson(req, """{"payload":[],"response":[]}""")
            }
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = makeJwt(-600, "expired-offline"),
                meshRefreshToken = "mesh-ref-1",
                mosRefreshToken = "mos-ref-1",
                expiresAtEpochMs = System.currentTimeMillis() - 600_000L,
                profileId = "55"
            ),
            allowVersionReset = true
        )
        val (_, provider, manager) = buildRegistryAndManager(client, store)
        manager.markAuthenticated(DiaryProviderId.MESH, account.id, account.displayName)

        // AUTH-005: Internet lost -> must NOT log out or wipe refresh tokens!
        val offlineRes = provider.fetchBundle(account, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
        assertTrue(offlineRes is DiaryFetchResult.Failure)
        assertTrue((offlineRes as DiaryFetchResult.Failure).error is DiaryProviderError.NetworkUnavailable)
        val sessOffline = manager.sessionState.value
        assertTrue("Expected TemporarilyUnavailable offline, got $sessOffline", sessOffline is DiarySessionState.TemporarilyUnavailable)
        assertTrue((sessOffline as DiarySessionState.TemporarilyUnavailable).isOffline)
        assertEquals("Refresh token MUST NOT be cleared when offline", "mesh-ref-1", store.loadTokens(account.id)?.meshRefreshToken)

        // AUTH-006: Internet restored -> token refreshes and sync succeeds automatically
        offline.set(false)
        val onlineRes = provider.fetchBundle(account, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
        assertTrue("Expected sync recovery after reconnect: $onlineRes", onlineRes is DiaryFetchResult.Success)
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)
        assertEquals(rotatedJwt, store.loadTokens(account.id)?.accessToken)
    }

    // ==================== AUTH-007 & AUTH-008 ====================

    @Test
    fun auth007_and_auth008_concurrentExpiredRequestsUseSingleFlightWithZeroConflicts() = runBlocking {
        val refreshCalls = AtomicInteger(0)
        val expiredJwt = makeJwt(-300, "old-expired")
        val rotatedJwt = makeJwt(3600, "single-flight-fresh")

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/v3/token/refresh" -> {
                    val callNo = refreshCalls.incrementAndGet()
                    Thread.sleep(60)
                    // Simulate rotating single-use refresh token: any duplicate refresh fails 401!
                    if (callNo == 1) {
                        okJson(req, """{"mesh_access_token":"$rotatedJwt","mesh_refresh_token":"mesh-ref-rotated-2"}""")
                    } else {
                        okJson(req, """{"error":"token_revoked"}""", code = 401)
                    }
                }
                else -> okJson(req, """{"payload":[]}""")
            }
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = expiredJwt,
                meshRefreshToken = "single-use-ref-1",
                expiresAtEpochMs = System.currentTimeMillis() - 300_000L,
                profileId = "55"
            ),
            allowVersionReset = true
        )
        val (_, _, manager) = buildRegistryAndManager(client, store)

        // 24 concurrent callers hit refresh simultaneously (simulating parallel schedule/grades/hw/attachments 401 storm)
        val results = coroutineScope {
            (1..24).map {
                async(Dispatchers.Default) {
                    manager.refreshTokensSafely(
                        accountId = account.id,
                        providerId = DiaryProviderId.MESH,
                        accountDisplayName = account.displayName,
                        force = true,
                        failedAccessToken = expiredJwt
                    )
                }
            }.awaitAll()
        }

        assertEquals("Single-flight MUST invoke server refresh EXACTLY ONCE", 1, refreshCalls.get())
        assertTrue("All 24 concurrent callers must succeed", results.all { it is DiaryAuthExchangeResult.Success })
        assertTrue(
            "All 24 callers must receive the exact rotated JWT",
            results.all { (it as DiaryAuthExchangeResult.Success).tokens.accessToken == rotatedJwt }
        )
        assertEquals("mesh-ref-rotated-2", store.loadTokens(account.id)?.meshRefreshToken)
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)
    }

    @Test
    fun auth007_tier2UsesBoundClientAndReRegistersSameScopeOnInvalidClient() = runBlocking {
        val rotatedJwt = makeJwt(3600, "tier2-recovered")
        val registerScopes = CopyOnWriteArrayList<String>()
        val tokenCalls = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val bodyBuf = okio.Buffer()
            req.body?.writeTo(bodyBuf)
            val bodyStr = bodyBuf.readUtf8()
            when (req.url.encodedPath) {
                "/v3/token/refresh" -> okJson(req, """{"msg":"token_expired"}""", code = 401)
                "/sps/oauth/register" -> {
                    val swId = if (bodyStr.contains("diary-po")) "diary-po" else "dnevnik-mes"
                    registerScopes += swId
                    okJson(req, """{"client_id":"new-cid-${registerScopes.size}","client_secret":"new-sec-${registerScopes.size}"}""")
                }
                "/sps/oauth/te" -> {
                    val n = tokenCalls.incrementAndGet()
                    if (n == 1) okJson(req, """{"error":"invalid_client"}""", code = 401)
                    else okJson(req, """{"access_token":"mos-fresh-2","refresh_token":"mos-ref-2","expires_in":3600}""")
                }
                "/v3/auth/sudir/auth" -> okJson(
                    req,
                    """{"user_authentication_for_mobile_response":{"mesh_access_token":"$rotatedJwt","mesh_refresh_token":"mesh-ref-new"}}"""
                )
                else -> okJson(req, "{}")
            }
        }.build()

        val store = TestTokenStorage()
        val (auth, _, _) = buildRegistryAndManager(client, store, staticClientId = null)

        val res = auth.refreshAccessToken(
            DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = makeJwt(-100),
                meshRefreshToken = "dead-mesh-ref",
                mosRefreshToken = "valid-mos-ref",
                isCollege = false,
                oauthClientId = "stale-bound-cid",
                oauthClientSecret = "stale-bound-sec"
            )
        )
        assertTrue("Expected Tier 2 recovery after same-scope re-registration: $res", res is DiaryAuthExchangeResult.Success)
        val tok = (res as DiaryAuthExchangeResult.Success).tokens
        assertEquals(rotatedJwt, tok.accessToken)
        assertFalse("Must stay school scope (not switch to college)", tok.isCollege)
        assertTrue("Must re-register dnevnik-mes (school) scope", registerScopes.contains("dnevnik-mes"))
        assertFalse("Must NOT switch to diary-po when school re-registration succeeds", registerScopes.contains("diary-po"))
    }

    // ==================== AUTH-009 & HTTP 403 ====================

    @Test
    fun auth009_http500_502_503_504_and_403_neverLogOutOrWipeTokens() = runBlocking {
        val statusCode = AtomicInteger(500)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            okJson(chain.request(), """{"error":"upstream_failure"}""", code = statusCode.get())
        }.build()

        val store = TestTokenStorage()
        val initialTokens = DiaryOAuthTokens(
            providerId = DiaryProviderId.MESH,
            accessToken = makeJwt(-600, "expired-5xx"),
            meshRefreshToken = "keep-mesh-ref",
            mosRefreshToken = "keep-mos-ref",
            expiresAtEpochMs = System.currentTimeMillis() - 600_000L,
            profileId = "55"
        )
        store.saveTokensAtomic(account.id, initialTokens, allowVersionReset = true)
        val (_, provider, manager) = buildRegistryAndManager(client, store)
        manager.markAuthenticated(DiaryProviderId.MESH, account.id, account.displayName)

        for (code in listOf(500, 502, 503, 504)) {
            statusCode.set(code)
            val res = manager.refreshTokensSafely(account.id, DiaryProviderId.MESH, account.displayName, force = true)
            assertTrue("HTTP $code must fail transiently", res is DiaryAuthExchangeResult.Failure)
            val err = (res as DiaryAuthExchangeResult.Failure).error
            assertTrue("HTTP $code MUST NOT be Unauthorized, got $err", err is DiaryProviderError.ServiceUnavailable)
            assertTrue(
                "HTTP $code MUST transition to TemporarilyUnavailable, got ${manager.sessionState.value}",
                manager.sessionState.value is DiarySessionState.TemporarilyUnavailable
            )
            assertEquals("HTTP $code must preserve meshRefreshToken", "keep-mesh-ref", store.loadTokens(account.id)?.meshRefreshToken)
            assertEquals("HTTP $code must preserve mosRefreshToken", "keep-mos-ref", store.loadTokens(account.id)?.mosRefreshToken)
        }

        // HTTP 403 on REST endpoints must NEVER log out
        val validJwt = makeJwt(3600, "valid-for-403")
        store.saveTokensAtomic(account.id, initialTokens.copy(accessToken = validJwt, expiresAtEpochMs = System.currentTimeMillis() + 3600_000L), allowVersionReset = true)
        statusCode.set(403)
        val res403 = provider.fetchBundle(account, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
        assertTrue(res403 is DiaryFetchResult.Failure)
        assertTrue(
            "HTTP 403 MUST be ServiceUnavailable (not Unauthorized): $res403",
            (res403 as DiaryFetchResult.Failure).error is DiaryProviderError.ServiceUnavailable
        )
        assertFalse(
            "HTTP 403 MUST NEVER require re-authentication",
            manager.sessionState.value is DiarySessionState.ReauthenticationRequired
        )
    }

    // ==================== AUTH-010 (HTTP 429) ====================

    @Test
    fun auth010_http429RecordsRateLimitPreservesTokensAndShortCircuits() = runBlocking {
        val networkHits = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            networkHits.incrementAndGet()
            okJson(chain.request(), """{"error":"too_many_requests"}""", code = 429, headers = mapOf("Retry-After" to "45"))
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = makeJwt(-60, "expired-429"),
                meshRefreshToken = "keep-ref-429",
                expiresAtEpochMs = System.currentTimeMillis() - 60_000L,
                profileId = "55"
            ),
            allowVersionReset = true
        )
        val (_, _, manager) = buildRegistryAndManager(client, store)
        manager.markAuthenticated(DiaryProviderId.MESH, account.id, account.displayName)

        val first = manager.refreshTokensSafely(account.id, DiaryProviderId.MESH, account.displayName, force = true)
        assertTrue(first is DiaryAuthExchangeResult.Failure)
        assertTrue((first as DiaryAuthExchangeResult.Failure).error is DiaryProviderError.RateLimited)
        assertTrue(MeshAntiFraudGuard.isRateLimited())
        val sess = manager.sessionState.value
        assertTrue(sess is DiarySessionState.TemporarilyUnavailable && sess.isRateLimited)
        assertEquals("keep-ref-429", store.loadTokens(account.id)?.meshRefreshToken)

        val hitsBeforeSecond = networkHits.get()
        val second = manager.refreshTokensSafely(account.id, DiaryProviderId.MESH, account.displayName, force = true)
        assertTrue(second is DiaryAuthExchangeResult.Failure && (second.error is DiaryProviderError.RateLimited))
        assertEquals("Rate-limited refresh must short-circuit without hammering server", hitsBeforeSecond, networkHits.get())
    }

    // ==================== AUTH-011 / Keystore StorageError ====================

    @Test
    fun auth011_transientKeystoreErrorNeverTriggersLogout() = runBlocking {
        val client = OkHttpClient()
        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(3600), meshRefreshToken = "r1", profileId = "55"),
            allowVersionReset = true
        )
        // Fresh process with temporarily locked Keystore
        val restarted = store.simulateProcessRestart().apply { simulateDecryptFailure = true }
        val (_, _, manager) = buildRegistryAndManager(client, restarted)

        val res = manager.obtainValidTokens(account.id, DiaryProviderId.MESH, account.displayName)
        assertTrue(res is DiaryAuthExchangeResult.Failure)
        assertTrue((res as DiaryAuthExchangeResult.Failure).error is DiaryProviderError.ServiceUnavailable)
        assertTrue(
            "Transient Keystore failure must NOT emit ReauthenticationRequired",
            manager.sessionState.value !is DiarySessionState.ReauthenticationRequired
        )

        // Keystore unlocks -> immediate recovery!
        restarted.simulateDecryptFailure = false
        val recovered = manager.obtainValidTokens(account.id, DiaryProviderId.MESH, account.displayName)
        assertTrue(recovered is DiaryAuthExchangeResult.Success)
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)
    }

    // ==================== AUTH-013 (60-minute simulated continuous usage) ====================

    @Test
    fun auth013_simulated60MinuteSessionWithRotationsAndGlitchesHasZeroLogouts() = runBlocking {
        val rotationCount = AtomicInteger(0)
        val transientFault = AtomicBoolean(false)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (transientFault.get()) return@addInterceptor okJson(req, """{"error":"temp"}""", code = 503)
            when (req.url.encodedPath) {
                "/v3/token/refresh" -> {
                    val n = rotationCount.incrementAndGet()
                    okJson(req, """{"mesh_access_token":"${makeJwt(3600, "min-rot-$n")}","mesh_refresh_token":"ref-$n"}""")
                }
                "/api/ej/acl/v1/mod-acl/users/profile_info" -> okJson(req, """[{"id":55,"type":"StudentProfile"}]""")
                "/api/family/mobile/v1/profile" -> okJson(
                    req,
                    """{"profile":{"id":55},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888"}]}"""
                )
                else -> okJson(req, """{"payload":[],"response":[]}""")
            }
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(3600, "min-0"), meshRefreshToken = "ref-0", profileId = "55"),
            allowVersionReset = true
        )
        val (_, provider, manager) = buildRegistryAndManager(client, store)
        manager.markAuthenticated(DiaryProviderId.MESH, account.id, account.displayName)

        // 60 simulated minutes: rotate token every 5 minutes (12 rotations), inject 503 faults every 11 minutes
        for (minute in 1..60) {
            if (minute % 5 == 0) {
                val cur = store.loadTokens(account.id)!!
                store.saveTokensAtomic(
                    account.id,
                    cur.copy(accessToken = makeJwt(-10, "expired-$minute"), expiresAtEpochMs = System.currentTimeMillis() - 10_000L),
                    allowVersionReset = true
                )
            }
            transientFault.set(minute % 11 == 0)
            provider.fetchBundle(account, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
            assertFalse(
                "Minute $minute MUST NEVER require re-authentication (state=${manager.sessionState.value})",
                manager.sessionState.value is DiarySessionState.ReauthenticationRequired
            )
            assertFalse(
                "Minute $minute MUST NEVER become Unauthenticated",
                manager.sessionState.value is DiarySessionState.Unauthenticated
            )
        }
        transientFault.set(false)
        val finalSync = provider.fetchBundle(account, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
        assertTrue("Final sync at minute 60 must succeed: $finalSync", finalSync is DiaryFetchResult.Success)
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)
        assertTrue("Expected multiple clean token rotations", rotationCount.get() >= 10)
    }

    // ==================== AUTH-015, AUTH-016, AUTH-017 ====================

    @Test
    fun auth015_auth016_auth017_voluntaryLogoutServerRevocationAndRelogin() = runBlocking {
        val revoked = AtomicBoolean(false)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/v3/token/refresh" -> if (revoked.get()) okJson(req, """{"msg":"token_revoked"}""", code = 401)
                else okJson(req, """{"mesh_access_token":"${makeJwt(3600, "ok")}","mesh_refresh_token":"ref-ok"}""")
                "/sps/oauth/te" -> if (revoked.get()) okJson(req, """{"error":"invalid_grant"}""", code = 400)
                else okJson(req, """{"access_token":"mos-ok","refresh_token":"mos-ref-ok","expires_in":3600}""")
                else -> okJson(req, "{}")
            }
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(
                DiaryProviderId.MESH,
                makeJwt(-120, "revoked-tok"),
                meshRefreshToken = "dead-mesh",
                mosRefreshToken = "dead-mos",
                expiresAtEpochMs = System.currentTimeMillis() - 120_000L,
                profileId = "55"
            ),
            allowVersionReset = true
        )
        val (_, _, manager) = buildRegistryAndManager(client, store)

        // AUTH-016: Confirmed server revocation -> ReauthenticationRequired + SessionExpired
        revoked.set(true)
        val revRes = manager.refreshTokensSafely(account.id, DiaryProviderId.MESH, account.displayName, force = true)
        assertTrue(revRes is DiaryAuthExchangeResult.Failure && revRes.error is DiaryProviderError.Unauthorized)
        assertTrue(manager.sessionState.value is DiarySessionState.ReauthenticationRequired)
        assertTrue(manager.flowState.value is DiaryAuthFlowState.SessionExpired)
        assertEquals("", store.loadTokens(account.id)?.meshRefreshToken)
        assertEquals("", store.loadTokens(account.id)?.mosRefreshToken)

        // AUTH-015: Voluntary logout
        store.removeTokens(account.id)
        manager.clearAccountTracking(account.id)
        manager.markUnauthenticated()
        manager.resetState()
        assertEquals(DiarySessionState.Unauthenticated, manager.sessionState.value)
        assertNull(store.loadTokens(account.id))

        // AUTH-017: Re-login after logout -> clean Authenticated without stale loop-guard interference
        revoked.set(false)
        val reloginJwt = makeJwt(3600, "relogin-user")
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(DiaryProviderId.MESH, reloginJwt, meshRefreshToken = "fresh-ref", profileId = "55"),
            allowVersionReset = true
        )
        manager.emitConnected(DiaryProviderId.MESH, account.id, account.displayName, DiarySyncOutcome(account.id, DiaryProviderId.MESH))
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)
        val valid = manager.obtainValidTokens(account.id, DiaryProviderId.MESH, account.displayName)
        assertTrue(valid is DiaryAuthExchangeResult.Success)
        assertEquals(reloginJwt, (valid as DiaryAuthExchangeResult.Success).tokens.accessToken)
    }

    // ==================== AUTH-019 (Concurrent sync across all sections + post-refresh ACL activation) ====================

    @Test
    fun auth019_concurrentSectionsWithMidFlight401RefreshOnceActivateAclAndSucceed() = runBlocking {
        val oldJwt = makeJwt(1800, "revoked-by-server-early")
        val newJwt = makeJwt(3600, "fresh-midflight")
        val refreshCount = AtomicInteger(0)
        val aclActivatedNewToken = AtomicBoolean(false)

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val authHdr = req.header("Authorization").orEmpty()
            if (req.url.encodedPath == "/v3/token/refresh") {
                val n = refreshCount.incrementAndGet()
                Thread.sleep(50)
                return@addInterceptor if (n == 1) {
                    okJson(req, """{"mesh_access_token":"$newJwt","mesh_refresh_token":"mesh-ref-new"}""")
                } else {
                    okJson(req, """{"msg":"token_revoked"}""", code = 401)
                }
            }
            if (!authHdr.contains(newJwt)) {
                return@addInterceptor okJson(req, """{"error":"unauthorized"}""", code = 401)
            }
            if (req.url.encodedPath == "/api/ej/acl/v1/mod-acl/users/profile_info") {
                aclActivatedNewToken.set(true)
                return@addInterceptor okJson(req, """[{"id":55,"type":"StudentProfile"}]""")
            }
            // Enforce that profile/events/marks require post-refresh ACL activation!
            if (!aclActivatedNewToken.get() && req.url.encodedPath.startsWith("/api/family/")) {
                return@addInterceptor okJson(req, """{"error":"not_activated"}""", code = 401)
            }
            when {
                req.url.encodedPath == "/api/family/mobile/v1/profile" ->
                    okJson(req, """{"profile":{"id":55},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888"}]}""")
                req.url.encodedPath.endsWith("/lesson_schedule_item/991") ->
                    okJson(req, """{"lesson":{"lesson_topic":"Степенная функция"}}""")
                else -> okJson(req, """{"payload":[],"response":[]}""")
            }
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(DiaryProviderId.MESH, oldJwt, meshRefreshToken = "mesh-ref-1", profileId = "55"),
            allowVersionReset = true
        )
        val (_, provider, manager) = buildRegistryAndManager(client, store)

        val date = LocalDate.of(2026, 12, 14)
        val (fullRes, weekRes, detailRes) = coroutineScope {
            val d1 = async(Dispatchers.Default) { provider.fetchBundle(account, DiaryDateRange(date.minusWeeks(1), date.plusWeeks(1))) }
            val d2 = async(Dispatchers.Default) { provider.fetchBundle(account, DiaryDateRange(date, date.plusDays(6), scheduleOnly = true)) }
            val d3 = async(Dispatchers.Default) { provider.fetchLessonDetail(account, "991") }
            Triple(d1.await(), d2.await(), d3.await())
        }

        assertEquals("Concurrent sections MUST share 1 single-flight refresh", 1, refreshCount.get())
        assertTrue("Post-refresh ACL activation must run", aclActivatedNewToken.get())
        assertTrue("Full sync must succeed: $fullRes", fullRes is DiaryFetchResult.Success)
        assertTrue("Schedule week sync must succeed: $weekRes", weekRes is DiaryFetchResult.Success)
        assertEquals(LessonTopicResult.Loaded("Степенная функция"), detailRes.topic)
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)
    }

    // ==================== AUTH-020 (Crash during session save & stale write rejection) ====================

    @Test
    fun auth020_crashMidSaveRecoversFromBackupSlotAndRejectsStaleOverwrite() {
        val kv = InMemoryKvBacking()
        val store = TestTokenStorage(kv)

        val v1 = store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(DiaryProviderId.MESH, "token-v1", meshRefreshToken = "ref-v1", profileId = "55"),
            allowVersionReset = true
        )
        assertEquals(1L, v1.tokenVersion)

        // Simulate crash mid-write of v2 that corrupts primary slot while backup slot keeps v1 intact
        kv.failOnExactKey = "${SecureDiaryTokenStore.KEY_TOKEN_PREFIX}${account.id}"
        kv.corruptOnFail = true
        val saveAttempt = runCatching {
            store.saveTokensAtomic(
                account.id,
                v1.copy(accessToken = "token-v2-interrupted", meshRefreshToken = "ref-v2"),
                expectedMinVersion = v1.tokenVersion
            )
        }
        assertTrue("Interrupted primary commit must throw", saveAttempt.isFailure)

        // Process restarts with corrupted primary slot -> must seamlessly recover v1 from backup!
        kv.failOnExactKey = null
        kv.corruptOnFail = false
        val afterCrash = store.simulateProcessRestart()
        val loaded = afterCrash.loadTokensResult(account.id)
        assertTrue("Expected backup recovery after crash: $loaded", loaded is DiaryTokenLoadResult.Loaded)
        assertEquals("token-v1", (loaded as DiaryTokenLoadResult.Loaded).tokens.accessToken)
        assertEquals("ref-v1", loaded.tokens.meshRefreshToken)

        // Simulate crash during Step 3 (primary committed v2, backup still v1) -> must load v2 & repair backup!
        kv.failOnExactKey = "${SecureDiaryTokenStore.KEY_TOKEN_BACKUP_PREFIX}${account.id}"
        kv.corruptOnFail = false
        val v2 = afterCrash.saveTokensAtomic(
            account.id,
            loaded.tokens.copy(accessToken = "token-v2-good", meshRefreshToken = "ref-v2-good"),
            expectedMinVersion = loaded.tokens.tokenVersion
        )
        assertEquals(2L, v2.tokenVersion)
        kv.failOnExactKey = null
        val afterStep3Crash = afterCrash.simulateProcessRestart()
        val loadedV2 = afterStep3Crash.loadTokensResult(account.id)
        assertTrue(loadedV2 is DiaryTokenLoadResult.Loaded)
        assertEquals("token-v2-good", (loadedV2 as DiaryTokenLoadResult.Loaded).tokens.accessToken)

        // Attempt stale v1 overwrite -> must be rejected!
        val rejectedStale = afterStep3Crash.saveTokensAtomic(
            account.id,
            v1.copy(accessToken = "stale-token-v1", tokenVersion = 1L),
            expectedMinVersion = 1L,
            allowVersionReset = false
        )
        assertEquals("Stale write MUST NOT overwrite v2", "token-v2-good", rejectedStale.accessToken)
        assertEquals("token-v2-good", afterStep3Crash.loadTokens(account.id)?.accessToken)
    }

    // ==================== AUTH-014, AUTH-018, Anti-401 Loop Guard & Cookie Refresh ====================

    @Test
    fun auth014_and_auth018_backgroundReturnInitialSyncErrorAndValidJwt401LoopNeverLogOut() = runBlocking {
        val freshJwt = makeJwt(3600, "stable-jwt-after-refresh")
        val mode = AtomicReference("INITIAL_SYNC_503")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (mode.get()) {
                "INITIAL_SYNC_503" -> okJson(req, """{"error":"temp_down"}""", code = 503)
                "REFRESH_OK_ENDPOINT_401" -> when (req.url.encodedPath) {
                    "/v3/token/refresh" -> okJson(req, """{"mesh_access_token":"$freshJwt","mesh_refresh_token":"ref-loop-2"}""")
                    else -> okJson(req, """{"error":"endpoint_acl_glitch"}""", code = 401)
                }
                else -> okJson(req, """{"profile":{"id":55},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888"}],"payload":[],"response":[]}""")
            }
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(3600, "initial"), meshRefreshToken = "ref-loop-1", profileId = "55"),
            allowVersionReset = true
        )
        val (_, provider, manager) = buildRegistryAndManager(client, store)
        manager.markAuthenticated(DiaryProviderId.MESH, account.id, account.displayName)

        // AUTH-018: Initial sync fails transiently (503) right after login -> account & tokens stay intact!
        val initFail = provider.fetchBundle(account, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
        assertTrue(initFail is DiaryFetchResult.Failure && initFail.error is DiaryProviderError.ServiceUnavailable)
        assertNotNull("Tokens MUST stay persisted after initial sync failure", store.loadTokens(account.id))
        assertFalse(manager.sessionState.value is DiarySessionState.ReauthenticationRequired)

        // Anti-401 loop guard with STILL-VALID JWT: even if an endpoint keeps returning 401 right after
        // a valid refresh, DiaryOAuthManager must emit TemporarilyUnavailable (ServiceUnavailable), NEVER Unauthorized!
        mode.set("REFRESH_OK_ENDPOINT_401")
        val firstRefresh = manager.refreshTokensSafely(account.id, DiaryProviderId.MESH, account.displayName, force = true)
        assertTrue(firstRefresh is DiaryAuthExchangeResult.Success)
        val second401 = manager.refreshTokensSafely(account.id, DiaryProviderId.MESH, account.displayName, force = true)
        assertTrue(second401 is DiaryAuthExchangeResult.Success)
        val third401Guarded = manager.refreshTokensSafely(account.id, DiaryProviderId.MESH, account.displayName, force = true)
        assertTrue(third401Guarded is DiaryAuthExchangeResult.Failure)
        assertTrue(
            "Loop guard with valid JWT MUST return ServiceUnavailable (not Unauthorized): $third401Guarded",
            (third401Guarded as DiaryAuthExchangeResult.Failure).error is DiaryProviderError.ServiceUnavailable
        )
        assertTrue(
            "Loop guard with valid JWT MUST NOT require re-authentication",
            manager.sessionState.value is DiarySessionState.TemporarilyUnavailable
        )

        // AUTH-014: Return from background -> host resume does NOT cancel or disturb an active Authenticated session!
        mode.set("HEALTHY")
        val healthy = provider.fetchBundle(account, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
        assertTrue(healthy is DiaryFetchResult.Success)
        manager.onHostActivityResumed()
        assertTrue(manager.sessionState.value is DiarySessionState.Authenticated)
    }

    @Test
    fun cookieRefreshCooldownAnd5xxReturnTransientErrorsNeverUnauthorized() = runBlocking {
        // Trigger cookie refresh cooldown -> MeshOAuthAuthenticator must return ServiceUnavailable (NOT Unauthorized!)
        MeshAntiFraudGuard.recordCookieRefreshFailure(hardBlock = false)
        val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
            clientIdOverride = "cid"
            authBaseUrl = "http://127.0.0.1:1"
            schoolApiBaseUrl = "http://127.0.0.1:1"
        }
        val cookieOnlyTokens = DiaryOAuthTokens(
            providerId = DiaryProviderId.MESH,
            accessToken = makeJwt(-60, "qr-cookie"),
            authCookiesJson = """{"aupd_token":"old","Ltpatoken2":"ltpa-valid"}""",
            expiresAtEpochMs = System.currentTimeMillis() - 60_000L
        )
        val res = auth.refreshAccessToken(cookieOnlyTokens)
        assertTrue("Expected Failure on cooldown: $res", res is DiaryAuthExchangeResult.Failure)
        assertTrue(
            "Cooldown MUST return ServiceUnavailable (never Unauthorized logout): $res",
            (res as DiaryAuthExchangeResult.Failure).error is DiaryProviderError.ServiceUnavailable
        )
    }

    // ==================== P1: PAST, CURRENT & FUTURE LESSON TEACHERS ====================

    @Test
    fun p1_pastCurrentFutureTeachersWorkWithRootDateWebFallbackDetailFallbackAndHistoricalReplacement() = runBlocking {
        val pastDate = LocalDate.of(2026, 11, 9)
        val currentDate = LocalDate.of(2026, 12, 14)
        val futureDate = LocalDate.of(2026, 12, 21)

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val dateParam = req.url.queryParameter("date")
            when {
                path == "/api/family/mobile/v1/profile" -> okJson(
                    req,
                    """{"profile":{"id":"55"},"children":[{"id":"600","contingent_guid":"11112222-3333-4444-5555-666677778888"}]}"""
                )
                path == "/api/eventcalendar/v1/api/events" -> okJson(
                    req,
                    """{"response":[
                        {"id":"ev-past-1","schedule_item_id":1001,"subject_id":5,"subject_name":"Алгебра","group_id":15,
                         "start_at":"${pastDate}T08:30:00+03:00","finish_at":"${pastDate}T09:15:00+03:00"},
                        {"id":"ev-past-2","schedule_item_id":1002,"subject_id":6,"subject_name":"Физика","group_id":16,
                         "start_at":"${pastDate}T09:25:00+03:00","finish_at":"${pastDate}T10:10:00+03:00"},
                        {"id":"ev-past-rep","schedule_item_id":1003,"subject_id":7,"subject_name":"История","group_id":17,
                         "start_at":"${pastDate}T10:30:00+03:00","finish_at":"${pastDate}T11:15:00+03:00"},
                        {"id":"ev-cur-1","schedule_item_id":2001,"subject_id":5,"subject_name":"Алгебра","group_id":15,
                         "start_at":"${currentDate}T08:30:00+03:00","finish_at":"${currentDate}T09:15:00+03:00"},
                        {"id":"ev-fut-1","schedule_item_id":3001,"subject_id":5,"subject_name":"Алгебра","group_id":15,
                         "start_at":"${futureDate}T08:30:00+03:00","finish_at":"${futureDate}T09:15:00+03:00"}
                    ]}"""
                )
                // Mobile /schedule returns root "date" (NOT per-activity date!) for pastDate, and omits Physics (1002) teacher!
                path == "/api/family/mobile/v1/schedule" && dateParam == pastDate.toString() -> okJson(
                    req,
                    """{"date":"$pastDate","activities":[
                        {"type":"LESSON","begin_time":"08:30","lesson":{"subject_id":5,"group_id":15,"teacher":{"user_id":41,"last_name":"Соколова","first_name":"Мария","middle_name":"Ивановна"}}},
                        {"type":"LESSON","begin_time":"09:25","lesson":{"id":1002,"subject_id":6,"group_id":16}},
                        {"type":"LESSON","begin_time":"10:30","lesson":{"id":1003,"subject_id":7,"group_id":17,"is_teacher_replaced":true,"teacher":{"user_id":99,"last_name":"Орлов","first_name":"Денис"}}}
                    ]}"""
                )
                // Web /schedule fallback returns Physics (1002) teacher for pastDate!
                path == "/api/family/web/v1/schedule" && dateParam == pastDate.toString() -> {
                    assertEquals("familyweb", req.header("X-Mes-Subsystem"))
                    assertEquals("student", req.header("Profile-Type"))
                    okJson(
                        req,
                        """{"date":"$pastDate","activities":[
                            {"type":"LESSON","begin_time":"09:25","lesson":{"id":1002,"subject_id":6,"group_id":16,"teacher":{"user_id":42,"last_name":"Волков","first_name":"Сергей"}}}
                        ]}"""
                    )
                }
                // Current date returns a DIFFERENT Algebra teacher (teacher changed mid-year -> must NEVER overwrite past!)
                path == "/api/family/mobile/v1/schedule" && dateParam == currentDate.toString() -> okJson(
                    req,
                    """{"date":"$currentDate","activities":[
                        {"type":"LESSON","begin_time":"08:30","lesson":{"id":2001,"subject_id":5,"group_id":15,"teacher":{"user_id":88,"last_name":"Новикова","first_name":"Елена"}}}
                    ]}"""
                )
                // Future date mobile & web omit teacher -> falls back to official /lesson_schedule_items/3001?student_id=600&type=OO!
                path == "/api/family/mobile/v1/schedule" && dateParam == futureDate.toString() -> okJson(req, """{"date":"$futureDate","activities":[]}""")
                path == "/api/family/web/v1/schedule" && dateParam == futureDate.toString() -> okJson(req, """{"date":"$futureDate","activities":[]}""")
                path == "/api/family/mobile/v1/lesson_schedule_items/3001" -> {
                    assertEquals("600", req.url.queryParameter("student_id"))
                    okJson(
                        req,
                        """{"id":3001,"subject_id":5,"group_id":15,"teacher":{"user_id":88,"last_name":"Новикова","first_name":"Елена"}}"""
                    )
                }
                else -> okJson(req, """{"payload":[]}""")
            }
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(3600), profileId = "55", roleId = "1"),
            allowVersionReset = true
        )
        val (_, provider, _) = buildRegistryAndManager(client, store)

        // Full sync (NOT scheduleOnly!) must resolve ALL past, current, and future teachers identically!
        val result = provider.fetchBundle(account, DiaryDateRange(pastDate, futureDate, scheduleOnly = false))
        assertTrue("Expected success: $result", result is DiaryFetchResult.Success)
        val lessons = (result as DiaryFetchResult.Success).bundle.lessons.associateBy { it.externalId }

        assertEquals("Past Algebra teacher matched via root date slot", "Соколова Мария Ивановна", lessons["ev-past-1"]?.teacher)
        assertEquals("Past Physics teacher resolved via web/v1/schedule fallback", "Волков Сергей", lessons["ev-past-2"]?.teacher)
        assertEquals("Past replaced lesson uses actual substitute in teacher field", "Орлов Денис", lessons["ev-past-rep"]?.teacher)
        assertTrue("Past replaced lesson keeps replaced=true flag", lessons["ev-past-rep"]?.replaced == true)
        assertEquals("Current Algebra teacher is current teacher", "Новикова Елена", lessons["ev-cur-1"]?.teacher)
        assertEquals("Future Algebra teacher resolved via official lesson_schedule_items/3001 during full sync", "Новикова Елена", lessons["ev-fut-1"]?.teacher)

        // Verify merging into Room + partial refresh without teacher_id does NOT wipe cached past teacher!
        val firstMerge = DiaryBundleMerger.merge(
            account, result.bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList()
        )
        assertEquals("Соколова Мария Ивановна", firstMerge.nextData.day(pastDate).first { it.lesson.startMinute == 510 }.lesson.teacher)
        assertEquals("Новикова Елена", firstMerge.nextData.day(currentDate).first { it.lesson.startMinute == 510 }.lesson.teacher)

        // Partial refresh arrives with blank teacher and sparser ref ("assigned|15|" vs cached "assigned|15|41")
        val partialBundle = result.bundle.copy(
            lessons = result.bundle.lessons.map { l ->
                if (l.externalId == "ev-past-1") l.copy(teacher = "", teacherRef = "assigned|15|") else l
            }
        )
        val secondMerge = DiaryBundleMerger.merge(
            account, partialBundle, firstMerge.nextData, firstMerge.links, emptyList(), emptyList(), emptyList()
        )
        assertEquals(
            "Partial refresh with sparser ref MUST NOT wipe cached past teacher",
            "Соколова Мария Ивановна",
            secondMerge.nextData.day(pastDate).first { it.lesson.startMinute == 510 }.lesson.teacher
        )
    }

    @Test
    fun p1_fetchLessonDetailFallsBackToOfficialEndpointOn404AndUsesCollegeSubsystem() = runBlocking {
        val paths = CopyOnWriteArrayList<String>()
        val subsystems = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            paths += req.url.encodedPath
            subsystems += req.header("X-Mes-Subsystem").orEmpty()
            when {
                req.url.encodedPath.contains("/lesson_schedule_item/777") -> okJson(req, "{}", code = 404)
                req.url.encodedPath.contains("/lesson_schedule_items/777") ->
                    okJson(req, """{"lesson_topic":"Дифференциальные уравнения","teacher":{"last_name":"Кузнецов","first_name":"Артём"}}""")
                else -> okJson(req, "{}", code = 404)
            }
        }.build()

        val store = TestTokenStorage()
        store.saveTokensAtomic(
            account.id,
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(3600), profileId = "55", roleId = "32", isCollege = true),
            allowVersionReset = true
        )
        val (_, provider, _) = buildRegistryAndManager(client, store)
        val detail = provider.fetchLessonDetail(account, "777")
        assertEquals(LessonTopicResult.Loaded("Дифференциальные уравнения"), detail.topic)
        assertTrue(paths.any { it.contains("/api/profeducation/family/mobile/v1/lesson_schedule_items/777") })
        assertTrue("College requests must send familypom subsystem", subsystems.all { it == "familypom" })
    }
}
