package app.schoolflow.auth

import app.schoolflow.diary.AtomicDualSlotTokenEngine
import app.schoolflow.diary.CookieJarJson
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
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.PkceGenerator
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class AuthSecurityTests {

    @Before
    fun setUp() {
        SessionDiagnostics.clear()
        SessionDiagnostics.logcatEnabled = false
        RequestCoordinator.shared.clearRestrictionsForTests()
    }

    private fun makeSyntheticJwt(sub: String = "student-1", expOffsetSec: Long = 3600L): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val exp = (System.currentTimeMillis() / 1000L) + expOffsetSec
        return enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
            enc.encodeToString("""{"exp":$exp,"sub":"$sub","rls":"1:{student}"}""".toByteArray()) +
            ".synthetic-sig-for-unit-test"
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
    fun diagnosticsRedactsSecretsCookiesPiiAndUuids() {
        val sampleJwt = makeSyntheticJwt()
        val raw = "Authorization: Bearer $sampleJwt token=dummy_val cookie: aupd_token=val1; Ltpatoken2=val2 " +
            "user@example.com +79000000000 https://example.invalid/cms/materials/11111111-2222-3333-4444-555555555555/launch?context=ctx1&registration=reg1 " +
            "https://example.invalid/exam/challenge/987654321"
        val clean = SessionDiagnostics.redact(raw)
        assertFalse(clean.contains("synthetic-sig-for-unit-test"))
        assertFalse(clean.contains("dummy_val"))
        assertFalse(clean.contains("Ltpatoken2=val2"))
        assertFalse(clean.contains("user@example.com"))
        assertFalse(clean.contains("9000000000"))
        assertFalse(clean.contains("11111111-2222"))
        assertFalse(clean.contains("reg1"))
        assertFalse(clean.contains("987654321"))
        assertTrue(clean.contains("<UUID>"))
        assertTrue(clean.contains("<ID>"))

        assertEquals(
            "127.0.0.1/api/launcher/v1/url?keys=[context,registration]",
            SessionDiagnostics.safePath("https://127.0.0.1/api/launcher/v1/url?context=ctxSample&registration=regSample")
        )
    }

    @Test
    fun errorHandlerDistinguishesRestrictionRateLimit403AndRevocation() {
        assertFalse(AuthenticationErrorHandler.isAccountRestrictionResponse(404, "<p>resource blocked by proxy</p>"))

        val restricted = AuthenticationErrorHandler.classifyHttp(400, """{"error":"E1110"}""")
        assertEquals(AuthErrorKind.ACCOUNT_RESTRICTED, restricted.kind)
        assertTrue(restricted.shouldHaltAutoActivity)

        val denied403 = AuthenticationErrorHandler.classifyHttp(403, "Forbidden", isSubService = true)
        assertEquals(AuthErrorKind.PERMISSION_DENIED, denied403.kind)
        assertFalse(denied403.shouldLogoutGlobalSession)
        assertTrue(denied403.isSubServiceScoped)

        val now = System.currentTimeMillis()
        assertEquals(185, AuthenticationErrorHandler.parseRetryAfterSeconds("185", now))
        val futureDate = ZonedDateTime.now().plusSeconds(140).format(DateTimeFormatter.RFC_1123_DATE_TIME)
        val parsedDateSec = AuthenticationErrorHandler.parseRetryAfterSeconds(futureDate, now)
        assertTrue("Expected ~140s, got $parsedDateSec", parsedDateSec in 120..160)

        val rl = AuthenticationErrorHandler.classifyHttp(429, "", "120")
        assertEquals(AuthErrorKind.RATE_LIMITED, rl.kind)
        assertEquals(120, rl.retryAfterSeconds)

        val rev = AuthenticationErrorHandler.classifyHttp(401, """{"error":"token_revoked"}""", isSubService = false)
        assertEquals(AuthErrorKind.SESSION_REVOKED, rev.kind)
        assertTrue(rev.shouldLogoutGlobalSession)
    }

    @Test
    fun concurrentRequestsDeduplicateIntoSingleTokenRefresh() = runBlocking {
        val backing = InMemoryTokenStorage()
        val expiredJwt = makeSyntheticJwt(expOffsetSec = -600L)
        val freshJwt = makeSyntheticJwt(expOffsetSec = 3600L)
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

        assertEquals(1, refreshCount.get())
        assertTrue(results.all { it is DiaryAuthExchangeResult.Success && it.tokens.accessToken == freshJwt })
        assertTrue(manager.state.value is SessionState.Authenticated)
    }

    @Test
    fun networkLossAndStorageErrorPreserveSessionWhileRevocationClearsCredentials() = runBlocking {
        val backing = InMemoryTokenStorage()
        val expiredJwt = makeSyntheticJwt(expOffsetSec = -600L)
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
                        accessToken = makeSyntheticJwt(expOffsetSec = 3600L),
                        expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L
                    )
                )
                else -> DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized("Сессия отозвана сервером"))
            }
        }
        val manager = SessionManager(AuthenticationRepository(SecureTokenStorage(backing), RequestCoordinator()))

        manager.acquireValidTokens("acc-net", DiaryProviderId.MESH, "У", auth, force = false)
        assertTrue(manager.state.value is SessionState.NetworkError)
        assertEquals("mrt-keep", backing.loadTokens("acc-net")?.meshRefreshToken)

        backing.failNextLoadAsStorageError = true
        manager.acquireValidTokens("acc-net", DiaryProviderId.MESH, "У", auth, force = false)
        assertTrue(manager.state.value is SessionState.SecureStorageError)
        backing.failNextLoadAsStorageError = false

        mode = "recover"
        manager.acquireValidTokens("acc-net", DiaryProviderId.MESH, "У", auth, force = false)
        assertTrue(manager.state.value is SessionState.Authenticated)

        mode = "revoke"
        manager.acquireValidTokens("acc-net", DiaryProviderId.MESH, "У", auth, force = true)
        assertTrue(manager.state.value is SessionState.SessionRevoked)
        val after = backing.loadTokens("acc-net")!!
        assertEquals("", after.refreshToken)
        assertEquals("", after.meshRefreshToken)
        assertEquals("", after.mosRefreshToken)
        assertFalse(CookieJarJson.hasRefreshableSessionCookies(CookieJarJson.parseJar(after.authCookiesJson)))
        assertEquals("keep", CookieJarJson.parseJar(after.authCookiesJson)["other"])
    }

    @Test
    fun rateLimitAndAccountRestrictionHaltAutoRequestsAndSignOutWipesTokens() = runBlocking {
        val rc = RequestCoordinator()
        val now = 1_000_000L
        val rl = rc.recordRateLimit("school.mos.ru", "180", nowMs = now)
        assertEquals(180, rl.remainingSeconds(now))
        assertTrue(rc.checkAllowed("https://school.mos.ru/api/family/mobile/v1/marks", now + 10_000L) is RequestGateResult.Blocked)
        assertTrue(rc.checkAllowed("https://school.mos.ru/api/family/mobile/v1/marks", now + 181_000L) is RequestGateResult.Allowed)

        val backing = InMemoryTokenStorage()
        backing.saveTokens(
            "acc-rl",
            DiaryOAuthTokens(
                DiaryProviderId.MESH,
                makeSyntheticJwt(),
                refreshToken = "rt",
                meshRefreshToken = "mrt",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L
            )
        )
        val mgr = SessionManager(AuthenticationRepository(SecureTokenStorage(backing), rc))
        mgr.dispatch(SessionEvent.Authenticated(DiaryProviderId.MESH, "acc-rl", "У"))
        rc.recordAccountRestriction("school.mos.ru", "600", nowMs = System.currentTimeMillis())
        assertFalse(mgr.canIssueAutoRequest("school.mos.ru"))

        mgr.dispatch(SessionEvent.SignedOut)
        mgr.repository.wipeAccount("acc-rl")
        assertTrue(mgr.state.value is SessionState.Unauthenticated)
        assertNull(backing.loadTokens("acc-rl"))
    }

    @Test
    fun dualSlotRecoveryAndAccountIsolationSurviveCorruption() {
        val disk = InMemoryDualSlotBacking()
        val fakeEnc: (String) -> String = { "ENC:$it" }
        val fakeDec: (String) -> String = { raw ->
            if (raw.startsWith("ENC:")) raw.removePrefix("ENC:") else error("corrupt")
        }
        val engineBefore = AtomicDualSlotTokenEngine(disk, fakeEnc, fakeDec)
        val jwtA = makeSyntheticJwt("student-A", 3600L)
        val jwtB = makeSyntheticJwt("student-B", 3600L)
        engineBefore.saveAtomic(
            "acc-A",
            DiaryOAuthTokens(DiaryProviderId.MESH, jwtA, meshRefreshToken = "rtA", expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L)
        )
        engineBefore.saveAtomic(
            "acc-B",
            DiaryOAuthTokens(DiaryProviderId.MESH, jwtB, meshRefreshToken = "rtB", expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L)
        )

        disk.kv["tok_acc-A"] = "CORRUPTED"
        val engineAfter = AtomicDualSlotTokenEngine(disk, fakeEnc, fakeDec)
        val loadedA = engineAfter.loadResult("acc-A")
        assertTrue(loadedA is DiaryTokenLoadResult.Loaded)
        assertEquals(jwtA, (loadedA as DiaryTokenLoadResult.Loaded).tokens.accessToken)
        assertEquals(jwtB, (engineAfter.loadResult("acc-B") as DiaryTokenLoadResult.Loaded).tokens.accessToken)

        disk.kv["tok_acc-A"] = "CORRUPT_1"
        disk.kv["tok_bak_acc-A"] = "CORRUPT_2"
        val engineBothCorrupt = AtomicDualSlotTokenEngine(disk, fakeEnc, fakeDec)
        assertTrue(engineBothCorrupt.loadResult("acc-A") is DiaryTokenLoadResult.StorageError)
        assertEquals(jwtB, (engineBothCorrupt.loadResult("acc-B") as DiaryTokenLoadResult.Loaded).tokens.accessToken)
    }

    @Test
    fun subService403NeverForcesRefreshOrTerminatesMainSession() = runBlocking {
        val validJwt = makeSyntheticJwt("student-sub", 3600L)
        val backing = InMemoryTokenStorage()
        backing.saveTokens(
            "acc-sub",
            DiaryOAuthTokens(
                DiaryProviderId.MESH, validJwt, refreshToken = "rt", meshRefreshToken = "mrt",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L, profileId = "100", roleId = "1"
            )
        )
        val refreshCalls = AtomicInteger(0)
        val auth = StubAuthProvider {
            refreshCalls.incrementAndGet()
            DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized("must not run"))
        }
        val manager = SessionManager(AuthenticationRepository(SecureTokenStorage(backing), RequestCoordinator()))
        manager.dispatch(SessionEvent.Authenticated(DiaryProviderId.MESH, "acc-sub", "Ученик"))

        val res = manager.acquireValidTokens(
            "acc-sub", DiaryProviderId.MESH, "Ученик", auth, force = true, allowGlobalLogout = false
        )
        assertTrue(res is DiaryAuthExchangeResult.Success)
        assertEquals(0, refreshCalls.get())

        val after403 = SessionStateMachine.reduce(
            manager.state.value,
            SessionEvent.ErrorObserved(
                DiaryProviderId.MESH, "acc-sub", "Ученик",
                AuthenticationErrorHandler.classifyHttp(403, "denied", isSubService = true)
            )
        )
        assertTrue(after403 is SessionState.Authenticated)
    }

    @Test
    fun sessionValidatorReportsExactTokenHealthWindows() {
        val valid = SessionValidator.inspect(
            DiaryOAuthTokens(DiaryProviderId.MESH, makeSyntheticJwt(expOffsetSec = 3600L), refreshToken = "rt",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L)
        )
        assertEquals(TokenHealth.VALID, valid.health)
        val expiringSoon = SessionValidator.inspect(
            DiaryOAuthTokens(DiaryProviderId.MESH, makeSyntheticJwt(expOffsetSec = 240L), refreshToken = "rt",
                expiresAtEpochMs = System.currentTimeMillis() + 240_000L)
        )
        assertEquals(TokenHealth.EXPIRING_SOON, expiringSoon.health)
        val withinSkew = SessionValidator.inspect(
            DiaryOAuthTokens(DiaryProviderId.MESH, makeSyntheticJwt(expOffsetSec = 120L), refreshToken = "rt",
                expiresAtEpochMs = System.currentTimeMillis() + 120_000L)
        )
        assertEquals(TokenHealth.ACCESS_EXPIRED_CAN_REFRESH, withinSkew.health)
    }

    @Test
    fun usernameAndPasswordValidatorBlocksReservedNamesHomoglyphsAndWeakPasswords() {
        assertTrue(UsernameValidator.validateUsername("@alice_01").valid)
        assertFalse(UsernameValidator.validateUsername("schoolflow").valid)
        assertFalse(UsernameValidator.validateUsername("sch00lfl0w").valid)
        assertFalse(UsernameValidator.validateUsername("adm1n").valid)
        assertFalse(UsernameValidator.validateUsername("иван").valid)
        assertFalse(UsernameValidator.validateUsername("a..b").valid)
        assertNotNull(UsernameValidator.validatePassword("short1"))
        assertNotNull(UsernameValidator.validatePassword("onlyletters"))
        assertNotNull(UsernameValidator.validatePassword("ValidPass1", "Different2"))
        assertNull(UsernameValidator.validatePassword("ValidPass1", "ValidPass1"))
    }

    @Test
    fun pkceGeneratorProducesRfc7636VerifierChallengeAndUniqueState() {
        val v1 = PkceGenerator.generateVerifier(64)
        val v2 = PkceGenerator.generateVerifier(64)
        assertEquals(64, v1.length)
        assertNotEquals(v1, v2)
        val c1 = PkceGenerator.computeS256Challenge(v1)
        assertEquals(43, c1.length)
        assertFalse(c1.contains('='))
        assertEquals(c1, PkceGenerator.computeS256Challenge(v1))
        assertNotEquals(PkceGenerator.generateState(), PkceGenerator.generateState())
    }
}
