package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.AtomicDualSlotTokenEngine
import app.schoolflow.diary.DiaryAuthCapability
import app.schoolflow.diary.DiaryAuthExchangeResult
import app.schoolflow.diary.DiaryAuthPreparation
import app.schoolflow.diary.DiaryAuthProvider
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderError
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryTokenLoadResult
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.DualSlotKvBacking
import app.schoolflow.diary.MeshAntiFraudGuard
import app.schoolflow.diary.MeshCookieRefresh
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.session.AuthErrorKind
import app.schoolflow.diary.session.AuthenticationErrorHandler
import app.schoolflow.diary.session.AuthenticationRepository
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.RequestGateResult
import app.schoolflow.diary.session.SecureTokenStorage
import app.schoolflow.diary.session.SessionDiagnostics
import app.schoolflow.diary.session.SessionEvent
import app.schoolflow.diary.session.SessionManager
import app.schoolflow.diary.session.SessionState
import app.schoolflow.diary.session.SessionStateMachine
import app.schoolflow.diary.session.SessionValidator
import app.schoolflow.diary.session.TokenHealth
import app.schoolflow.digital.MeshCdzApiClient
import app.schoolflow.digital.MeshCdzServiceUnavailableException
import app.schoolflow.digital.MeshCdzSessionManager
import app.schoolflow.digital.MeshCdzTokenSource
import app.schoolflow.sync.CacheFreshnessPolicy
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class Release248AuthSecurityTest {

    @Before
    fun setUp() {
        SessionDiagnostics.clear()
        SessionDiagnostics.logcatEnabled = false
        MeshAntiFraudGuard.resetForTests()
    }

    private fun makeJwt(sub: String = "student-1", expOffsetSec: Long = 3600L): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val exp = (System.currentTimeMillis() / 1000L) + expOffsetSec
        return enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
            enc.encodeToString("""{"exp":$exp,"sub":"$sub","rls":"1:{student}"}""".toByteArray()) +
            ".signature-segment-012345"
    }

    private class InMemoryTokenStorage : DiaryTokenStorage {
        val map = ConcurrentHashMap<String, DiaryOAuthTokens>()
        var failNextLoadAsStorageError: Boolean = false
        override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { map[accountId] = tokens }
        override fun loadTokens(accountId: String): DiaryOAuthTokens? = map[accountId]
        override fun loadTokensResult(accountId: String): DiaryTokenLoadResult =
            if (failNextLoadAsStorageError) DiaryTokenLoadResult.StorageError("Keystore busy")
            else map[accountId]?.let { DiaryTokenLoadResult.Loaded(it) } ?: DiaryTokenLoadResult.Missing
        override fun removeTokens(accountId: String) { map.remove(accountId) }
        override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
        override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
        override fun clearAll() { map.clear() }
    }

    private class InMemoryDualSlotBacking : DualSlotKvBacking {
        val kv = ConcurrentHashMap<String, String>()
        override fun get(key: String): String? = kv[key]
        override fun putCommit(key: String, value: String): Boolean { kv[key] = value; return true }
        override fun removeCommit(key: String): Boolean { kv.remove(key); return true }
        override fun clearCommit(): Boolean { kv.clear(); return true }
    }

    private class StubAuthProvider(
        private val onRefresh: suspend (DiaryOAuthTokens) -> DiaryAuthExchangeResult
    ) : DiaryAuthProvider {
        override val providerId = DiaryProviderId.MESH
        override val officialPortalUrl = "https://school.mos.ru/"
        override fun availability() = DiaryAuthCapability.AUTHORIZED_READY
        override fun availabilityExplanation() = "ok"
        override fun prepareOfficialAuthorization(): DiaryAuthPreparation =
            DiaryAuthPreparation.NotConfigured(providerId, "test", officialPortalUrl)
        override suspend fun exchangeAuthorizationCode(code: String, handshake: PendingOAuthHandshake) =
            DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized("unused"))
        override suspend fun refreshAccessToken(current: DiaryOAuthTokens) = onRefresh(current)
    }

    @Test
    fun versionIs248AlphaV82() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun diagnosticsRedactsAllSecretsTokensCookiesPiiAndUuids() {
        val raw = "Authorization: Bearer abc.def.ghi token=secret123 cookie: aupd_token=xyz; Ltpatoken2=qrs " +
            "user@example.com +79991234567 https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch?context=eyJ.abc.def&registration=reg1 " +
            "https://uchebnik.mos.ru/exam/challenge/987654321"
        val clean = SessionDiagnostics.redact(raw)
        assertFalse(clean.contains("abc.def.ghi"))
        assertFalse(clean.contains("secret123"))
        assertFalse(clean.contains("Ltpatoken2=qrs"))
        assertFalse(clean.contains("user@example.com"))
        assertFalse(clean.contains("9991234567"))
        assertFalse(clean.contains("11111111-2222"))
        assertFalse(clean.contains("reg1"))
        assertFalse(clean.contains("987654321"))
        assertTrue(clean.contains("<UUID>"))
        assertTrue(clean.contains("<ID>"))

        assertEquals(
            "127.0.0.1/api/launcher/v1/url?keys=[context,registration]",
            SessionDiagnostics.safePath("https://127.0.0.1/api/launcher/v1/url?context=secretJwt&registration=secretReg")
        )
    }

    @Test
    fun errorHandlerDistinguishesRestrictionRateLimit403RevocationAndRejectsBlockedFalsePositive() {
        // Harmless HTML containing "blocked" must NOT trigger 1-hour account restriction.
        assertFalse(AuthenticationErrorHandler.isAccountRestrictionResponse(404, "<p>resource blocked by proxy</p>"))
        assertFalse(MeshAntiFraudGuard.isSuspiciousOrBlocked(404, "blocked"))

        // Explicit account restriction triggers ACCOUNT_RESTRICTED.
        val restricted = AuthenticationErrorHandler.classifyHttp(400, """{"error":"E1110"}""")
        assertEquals(AuthErrorKind.ACCOUNT_RESTRICTED, restricted.kind)
        assertTrue(restricted.shouldHaltAutoActivity)

        // Sub-service HTTP 403 is permission denied and NEVER logs out main session.
        val denied403 = AuthenticationErrorHandler.classifyHttp(403, "Forbidden", isSubService = true)
        assertEquals(AuthErrorKind.PERMISSION_DENIED, denied403.kind)
        assertFalse(denied403.shouldLogoutGlobalSession)
        assertTrue(denied403.isSubServiceScoped)

        // HTTP 429 parses integer seconds AND RFC 1123 HTTP-date Retry-After.
        val now = System.currentTimeMillis()
        assertEquals(185, AuthenticationErrorHandler.parseRetryAfterSeconds("185", now))
        val futureDate = ZonedDateTime.now().plusSeconds(140).format(DateTimeFormatter.RFC_1123_DATE_TIME)
        val parsedDateSec = AuthenticationErrorHandler.parseRetryAfterSeconds(futureDate, now)
        assertTrue("Expected ~140s, got $parsedDateSec", parsedDateSec in 120..160)

        val rl = AuthenticationErrorHandler.classifyHttp(429, "", "120")
        assertEquals(AuthErrorKind.RATE_LIMITED, rl.kind)
        assertEquals(120, rl.retryAfterSeconds)

        // Confirmed revoked 401 on core endpoint maps to SESSION_REVOKED.
        val rev = AuthenticationErrorHandler.classifyHttp(401, """{"error":"token_revoked"}""", isSubService = false)
        assertEquals(AuthErrorKind.SESSION_REVOKED, rev.kind)
        assertTrue(rev.shouldLogoutGlobalSession)
    }

    @Test
    fun concurrentRequestsDeduplicateIntoSingleTokenRefresh() = runBlocking {
        val backing = InMemoryTokenStorage()
        val expiredJwt = makeJwt(expOffsetSec = -600L)
        val freshJwt = makeJwt(expOffsetSec = 3600L)
        backing.saveTokens(
            "acc-1",
            DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = expiredJwt,
                refreshToken = "rt-1",
                meshRefreshToken = "mrt-1",
                expiresAtEpochMs = System.currentTimeMillis() - 60_000L,
                tokenVersion = 1L
            )
        )
        val refreshCount = AtomicInteger(0)
        val auth = StubAuthProvider { cur ->
            refreshCount.incrementAndGet()
            delay(80)
            DiaryAuthExchangeResult.Success(
                cur.copy(
                    accessToken = freshJwt,
                    expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L
                )
            )
        }
        val manager = SessionManager(AuthenticationRepository(SecureTokenStorage(backing), RequestCoordinator()))
        val results = (1..8).map {
            async {
                manager.acquireValidTokens(
                    accountId = "acc-1",
                    providerId = DiaryProviderId.MESH,
                    accountDisplayName = "Ученик",
                    auth = auth,
                    force = false,
                    failedAccessToken = expiredJwt
                )
            }
        }.awaitAll()

        assertEquals("Concurrent requests must execute exactly ONE refresh", 1, refreshCount.get())
        assertTrue(results.all { it is DiaryAuthExchangeResult.Success && it.tokens.accessToken == freshJwt })
        assertTrue(manager.state.value is SessionState.Authenticated)
    }

    @Test
    fun networkLossAndStorageErrorPreserveSessionWhileRevocationClearsRefreshTokensAndCookies() = runBlocking {
        val backing = InMemoryTokenStorage()
        val expiredJwt = makeJwt(expOffsetSec = -600L)
        backing.saveTokens(
            "acc-net",
            DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = expiredJwt,
                refreshToken = "rt-keep",
                meshRefreshToken = "mrt-keep",
                authCookiesJson = """{"aupd_token":"old","Ltpatoken2":"ltpa","session-cookie":"sc","other":"keep"}""",
                expiresAtEpochMs = System.currentTimeMillis() - 60_000L,
                tokenVersion = 1L
            )
        )

        var mode = "network"
        val auth = StubAuthProvider {
            when (mode) {
                "network" -> DiaryAuthExchangeResult.Failure(DiaryProviderError.NetworkUnavailable("offline"))
                "recover" -> DiaryAuthExchangeResult.Success(
                    backing.loadTokens("acc-net")!!.copy(
                        accessToken = makeJwt(expOffsetSec = 3600L),
                        expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L
                    )
                )
                else -> DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized("Сессия отозвана сервером"))
            }
        }
        val rc = RequestCoordinator()
        val manager = SessionManager(AuthenticationRepository(SecureTokenStorage(backing), rc))

        // 1. Network loss preserves stored tokens & enters NetworkError (NEVER Unauthenticated).
        manager.acquireValidTokens("acc-net", DiaryProviderId.MESH, "У", auth, force = false)
        assertTrue(manager.state.value is SessionState.NetworkError)
        assertEquals("mrt-keep", backing.loadTokens("acc-net")?.meshRefreshToken)

        // 2. Storage error preserves session state as SecureStorageError.
        backing.failNextLoadAsStorageError = true
        manager.acquireValidTokens("acc-net", DiaryProviderId.MESH, "У", auth, force = false)
        assertTrue(manager.state.value is SessionState.SecureStorageError)
        backing.failNextLoadAsStorageError = false

        // 3. Network recovery restores Authenticated.
        mode = "recover"
        manager.acquireValidTokens("acc-net", DiaryProviderId.MESH, "У", auth, force = false)
        assertTrue(manager.state.value is SessionState.Authenticated)

        // 4. Confirmed revocation clears refresh tokens AND refreshable cookies (aupd_token, Ltpatoken2, session-cookie).
        mode = "revoke"
        manager.acquireValidTokens("acc-net", DiaryProviderId.MESH, "У", auth, force = true)
        assertTrue(manager.state.value is SessionState.SessionRevoked)
        val after = backing.loadTokens("acc-net")!!
        assertEquals("", after.refreshToken)
        assertEquals("", after.meshRefreshToken)
        assertEquals("", after.mosRefreshToken)
        assertFalse(MeshCookieRefresh.hasRefreshableSessionCookies(MeshCookieRefresh.parseJar(after.authCookiesJson)))
        assertEquals("keep", MeshCookieRefresh.parseJar(after.authCookiesJson)["other"])
    }

    @Test
    fun rateLimitAndAccountRestrictionHaltAutoRequestsAndHonorRetryAfter() = runBlocking {
        val rc = RequestCoordinator()
        val now = 1_000_000L
        val rl = rc.recordRateLimit("school.mos.ru", "180", nowMs = now)
        assertEquals(180, rl.remainingSeconds(now))
        assertTrue(rc.checkAllowed("https://school.mos.ru/api/family/mobile/v1/marks", now + 10_000L) is RequestGateResult.Blocked)
        assertTrue(rc.checkAllowed("https://school.mos.ru/api/family/mobile/v1/marks", now + 181_000L) is RequestGateResult.Allowed)

        val backing = InMemoryTokenStorage()
        backing.saveTokens(
            "acc-rl",
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(), refreshToken = "rt", meshRefreshToken = "mrt",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L)
        )
        val mgr = SessionManager(AuthenticationRepository(SecureTokenStorage(backing), rc))
        mgr.dispatch(SessionEvent.Authenticated(DiaryProviderId.MESH, "acc-rl", "У"))
        rc.recordAccountRestriction("school.mos.ru", "600", nowMs = System.currentTimeMillis())
        assertFalse(mgr.canIssueAutoRequest("school.mos.ru"))

        // Voluntary sign-out moves cleanly to Unauthenticated.
        mgr.dispatch(SessionEvent.SignedOut)
        mgr.repository.wipeAccount("acc-rl")
        assertTrue(mgr.state.value is SessionState.Unauthenticated)
        assertEquals(null, backing.loadTokens("acc-rl"))
    }

    @Test
    fun rebootPersistenceDualSlotRecoveryAndAccountIsolation() {
        val disk = InMemoryDualSlotBacking()
        val fakeEnc: (String) -> String = { "ENC:$it" }
        val fakeDec: (String) -> String = { raw ->
            if (raw.startsWith("ENC:")) raw.removePrefix("ENC:") else error("corrupt")
        }
        val engineBeforeReboot = AtomicDualSlotTokenEngine(disk, fakeEnc, fakeDec)
        val jwtA = makeJwt("student-A", 3600L)
        val jwtB = makeJwt("student-B", 3600L)
        engineBeforeReboot.saveAtomic(
            "acc-A",
            DiaryOAuthTokens(DiaryProviderId.MESH, jwtA, meshRefreshToken = "rtA",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L)
        )
        engineBeforeReboot.saveAtomic(
            "acc-B",
            DiaryOAuthTokens(DiaryProviderId.MESH, jwtB, meshRefreshToken = "rtB",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L)
        )

        // Simulate corrupted primary slot for acc-A on disk.
        disk.kv["tok_acc-A"] = "GARBAGE_CORRUPTED"

        // Simulate device reboot: brand-new engine reading only persisted storage.
        val engineAfterReboot = AtomicDualSlotTokenEngine(disk, fakeEnc, fakeDec)
        val loadedA = engineAfterReboot.loadResult("acc-A")
        assertTrue("Backup slot must restore acc-A after corruption", loadedA is DiaryTokenLoadResult.Loaded)
        assertEquals(jwtA, (loadedA as DiaryTokenLoadResult.Loaded).tokens.accessToken)
        assertEquals(jwtB, (engineAfterReboot.loadResult("acc-B") as DiaryTokenLoadResult.Loaded).tokens.accessToken)

        // Corrupt BOTH slots -> explicit StorageError (never silently Missing/logout).
        disk.kv["tok_acc-A"] = "CORRUPT_1"
        disk.kv["tok_bak_acc-A"] = "CORRUPT_2"
        val engineBothCorrupt = AtomicDualSlotTokenEngine(disk, fakeEnc, fakeDec)
        assertTrue(engineBothCorrupt.loadResult("acc-A") is DiaryTokenLoadResult.StorageError)
        // Account B stays completely isolated & valid!
        assertEquals(jwtB, (engineBothCorrupt.loadResult("acc-B") as DiaryTokenLoadResult.Loaded).tokens.accessToken)
    }

    @Test
    fun cdzSubService403And500NeverForceRefreshOrLogoutMainSession() = runBlocking {
        val validJwt = makeJwt("student-cdz", 3600L)
        val backing = InMemoryTokenStorage()
        backing.saveTokens(
            "acc-cdz",
            DiaryOAuthTokens(DiaryProviderId.MESH, validJwt, refreshToken = "rt", meshRefreshToken = "mrt",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L, profileId = "100", roleId = "1")
        )
        val refreshCalls = AtomicInteger(0)
        val auth = StubAuthProvider {
            refreshCalls.incrementAndGet()
            DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized("should not happen"))
        }
        val manager = SessionManager(AuthenticationRepository(SecureTokenStorage(backing), RequestCoordinator.shared))
        manager.dispatch(SessionEvent.Authenticated(DiaryProviderId.MESH, "acc-cdz", "Ученик"))

        // Sub-service forced refresh request while main JWT is valid MUST be blocked cleanly.
        val res = manager.acquireValidTokens(
            "acc-cdz", DiaryProviderId.MESH, "Ученик", auth, force = true, allowGlobalLogout = false
        )
        assertTrue(res is DiaryAuthExchangeResult.Success)
        assertEquals(0, refreshCalls.get())
        assertTrue(manager.state.value is SessionState.Authenticated)

        // Sub-service HTTP 403/500 in StateMachine never downgrades Authenticated -> SessionExpired.
        val after403 = SessionStateMachine.reduce(
            manager.state.value,
            SessionEvent.ErrorObserved(
                DiaryProviderId.MESH, "acc-cdz", "Ученик",
                AuthenticationErrorHandler.classifyHttp(403, "denied", isSubService = true)
            )
        )
        assertTrue(after403 is SessionState.Authenticated)

        // MeshCdzApiClient stops immediately on HTTP 429 and records shared backoff.
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val (code, body) = when {
                    path.contains("/acl/api/session/") -> 200 to """{"accessTokenEom":"$validJwt","profileId":"100"}"""
                    path.contains("/cms/materials/") -> 429 to "too many requests"
                    else -> 403 to "forbidden"
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("M")
                    .header("Retry-After", "95")
                    .body(body.toResponseBody()).build()
            }.build()
        val tokenSource = object : MeshCdzTokenSource {
            override suspend fun acquire(ownerKey: String, forceRefresh: Boolean, failedToken: String?) =
                Result.success(
                    DiaryAccountEntity(id = "acc-cdz", providerId = "mesh", displayName = "У", externalStudentId = "100") to
                        backing.loadTokens("acc-cdz")!!
                )
        }
        val cdzSession = MeshCdzSessionManager(http, tokenSource, "https://school.mos.ru", "https://uchebnik.mos.ru")
        val cdzClient = MeshCdzApiClient(http, cdzSession, "https://uchebnik.mos.ru", "https://school.mos.ru")
        val err = runCatching {
            cdzClient.resolveNativeTargetUrl("local", "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch")
        }.exceptionOrNull()
        assertTrue("Expected 429 MeshCdzServiceUnavailableException, got $err", err is MeshCdzServiceUnavailableException && err.httpCode == 429)
        assertTrue(RequestCoordinator.shared.isBackoffActive("uchebnik.mos.ru"))
        assertTrue("Main session must remain Authenticated", manager.state.value is SessionState.Authenticated)
    }

    @Test
    fun cookieRefreshDefaultsToStudentRoleAndCachePolicyPreventsResumeBurst() {
        val defaults = MeshCookieRefresh.defaultCookies(isCollege = false).toMap()
        assertEquals("2:1", defaults["aupd_current_role"])
        assertEquals(20L * 60L * 1000L, CacheFreshnessPolicy.PERIODIC_DIARY_TTL_MS)

        val valid = SessionValidator.inspect(
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(expOffsetSec = 3600L), refreshToken = "rt",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L)
        )
        assertEquals(TokenHealth.VALID, valid.health)
        val expiringSoon = SessionValidator.inspect(
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(expOffsetSec = 240L), refreshToken = "rt",
                expiresAtEpochMs = System.currentTimeMillis() + 240_000L)
        )
        assertEquals(TokenHealth.EXPIRING_SOON, expiringSoon.health)
        val withinRefreshSkew = SessionValidator.inspect(
            DiaryOAuthTokens(DiaryProviderId.MESH, makeJwt(expOffsetSec = 120L), refreshToken = "rt",
                expiresAtEpochMs = System.currentTimeMillis() + 120_000L)
        )
        assertEquals(TokenHealth.ACCESS_EXPIRED_CAN_REFRESH, withinRefreshSkew.health)
    }
}
