package app.schoolflow

import app.schoolflow.diary.*
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.SessionDiagnostics
import app.schoolflow.diary.session.SessionState
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.SocketTimeoutException

/** No device storage, real accounts or network. Rendezvous points make cancellation deterministic. */
class DiaryRefreshLifecycleTest {
    private val provider = DiaryProviderId.MESH
    private val account = "test-diary"
    private val original = DiaryOAuthTokens(provider, "fixture", refreshToken = "fixture-refresh",
        expiresAtEpochMs = 1L, tokenVersion = 2L)
    private var stored: DiaryOAuthTokens? = original
    private val storage = object : DiaryTokenStorage {
        override fun loadTokens(accountId: String) = stored
        override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { stored = tokens }
        override fun removeTokens(accountId: String) { stored = null }
        override fun clearAll() { stored = null }
        override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
        override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
    }
    private var refresh: suspend () -> DiaryAuthExchangeResult = { error("Unexpected refresh") }
    private val fake = object : DiaryAuthProvider {
        override val providerId = provider
        override val officialPortalUrl = "https://example.invalid/"
        override fun availability() = DiaryAuthCapability.AUTHORIZED_READY
        override fun availabilityExplanation() = "test"
        override fun prepareOfficialAuthorization() = DiaryAuthPreparation.NotConfigured(provider, "test", officialPortalUrl)
        override suspend fun exchangeAuthorizationCode(code: String, handshake: PendingOAuthHandshake) = error("Unexpected exchange")
        override suspend fun refreshAccessToken(current: DiaryOAuthTokens) = refresh()
    }
    private val oauth = DiaryOAuthManager({ fake }, storage)
    private suspend fun acquire(global: Boolean = true) =
        oauth.refreshTokensSafely(account, provider, "Test", allowGlobalLogout = global)
    private fun success() = DiaryAuthExchangeResult.Success(
        original.copy(accessToken = "renewed", expiresAtEpochMs = System.currentTimeMillis() + 3600000)
    )

    @Before fun init() {
        RequestCoordinator.shared.clearRestrictionsForTests()
        oauth.markAuthenticated(provider, account, "Test")
    }
    @After fun reset() { RequestCoordinator.shared.clearRestrictionsForTests() }

    @Test fun cancelRefreshRestoresLastScreenAndAllowsRetry() = runBlocking {
        val previous = oauth.lifecycleState.value
        val started = CompletableDeferred<Unit>()
        refresh = { started.complete(Unit); awaitCancellation() }
        val job = launch { acquire() }
        withTimeout(5000) { started.await() }
        assertTrue(oauth.isRefreshingSession.value)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertFalse(oauth.isRefreshingSession.value)
        assertEquals(previous, oauth.lifecycleState.value)
        assertSame(original, stored)
        refresh = { success() }
        assertTrue(acquire() is DiaryAuthExchangeResult.Success)
    }

    @Test fun cancelledInteractiveLoginDuringRefreshDoesNotRestoreSpinner() = runBlocking {
        val previous = oauth.lifecycleState.value
        val started = CompletableDeferred<Unit>()
        refresh = { started.complete(Unit); awaitCancellation() }
        val job = launch { acquire() }
        withTimeout(5000) { started.await() }
        oauth.emitConnecting(provider, "test")
        job.cancelAndJoin()
        oauth.resetState()
        assertEquals(previous, oauth.lifecycleState.value)
        assertFalse(oauth.isRefreshingSession.value)
    }

    @Test fun backgroundRefreshDoesNotDismissInteractiveLogin() = runBlocking {
        oauth.emitConnecting(provider, "test")
        refresh = { success() }
        assertTrue(acquire() is DiaryAuthExchangeResult.Success)
        assertTrue(oauth.lifecycleState.value is SessionState.Authenticating)
        oauth.resetState()
        assertTrue(oauth.lifecycleState.value is SessionState.Authenticated)
    }

    @Test fun subServiceErrorDoesNotLeaveGlobalSessionRefreshing() = runBlocking {
        val before = oauth.lifecycleState.value
        refresh = { DiaryAuthExchangeResult.Failure(DiaryProviderError.NetworkUnavailable("offline")) }
        assertTrue(acquire(global = false) is DiaryAuthExchangeResult.Failure)
        assertFalse(oauth.isRefreshingSession.value)
        assertEquals(before, oauth.lifecycleState.value)
        assertSame(original, stored)
    }

    @Test fun timeoutReturnsRecoverableFailureWithoutErasingData() = runBlocking {
        refresh = { throw SocketTimeoutException("test timeout") }
        val failure = acquire() as DiaryAuthExchangeResult.Failure
        assertTrue(failure.error is DiaryProviderError.NetworkUnavailable)
        assertTrue(oauth.lifecycleState.value is SessionState.NetworkError)
        assertFalse(oauth.isRefreshingSession.value)
        assertSame(original, stored)
        refresh = { success() }
        assertTrue(acquire() is DiaryAuthExchangeResult.Success)
    }

    @Test fun accountPauseStopsRefreshAndAutomaticSyncForThatAccount() = runBlocking {
        oauth.markAccountRestricted(provider, account, "Test", "Пауза", 95)
        var calls = 0
        refresh = { calls++; success() }
        assertFalse(oauth.sessionManager.canIssueAutoRequest())
        assertTrue(acquire() is DiaryAuthExchangeResult.Failure)
        assertEquals(0, calls)
        assertTrue(oauth.lifecycleState.value is SessionState.AccountRestricted)
        assertSame(original, stored)
    }

    @Test fun temporaryRestrictionIsNotExpiredLogin() = runBlocking {
        refresh = { DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized("Аккаунт временно заблокирован")) }
        val result = acquire() as DiaryAuthExchangeResult.Failure
        assertTrue(oauth.lifecycleState.value is SessionState.AccountRestricted)
        assertFalse(oauth.flowState.value is DiaryAuthFlowState.SessionExpired)
        assertTrue(result.error is DiaryProviderError.RateLimited)
        assertSame(original, stored)
    }

    @Test fun cancelledRefreshCannotOverwriteSignOut() = runBlocking {
        val started = CompletableDeferred<Unit>()
        refresh = { started.complete(Unit); awaitCancellation() }
        val job = launch { acquire() }
        withTimeout(5000) { started.await() }
        oauth.markUnauthenticated()
        job.cancelAndJoin()
        assertTrue(oauth.lifecycleState.value is SessionState.Unauthenticated)
        assertFalse(oauth.isRefreshingSession.value)
    }

    @Test fun overlappingOfflineRequestsShareFailureButNextRetryIsImmediate() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        refresh = {
            calls++
            started.complete(Unit)
            release.await()
            DiaryAuthExchangeResult.Failure(DiaryProviderError.NetworkUnavailable("offline"))
        }
        val first = async { acquire() }
        withTimeout(5000) { started.await() }
        val waiting = List(7) { async(start = CoroutineStart.UNDISPATCHED) { acquire() } }
        release.complete(Unit)
        val results = (waiting + first).awaitAll()
        assertTrue(results.all { it is DiaryAuthExchangeResult.Failure && it.error is DiaryProviderError.NetworkUnavailable })
        assertEquals(1, calls)
        refresh = { calls++; success() }
        assertTrue(acquire() is DiaryAuthExchangeResult.Success)
        assertEquals(2, calls)
    }

    @Test fun accountBackoffIsNotGlobalAndTerminalRevocationStillRequiresLogin() = runBlocking {
        oauth.markAccountRestricted(provider, account, "Test", "Пауза", 95)
        assertTrue(oauth.sessionManager.canIssueAutoRequest(accountId = "other"))
        RequestCoordinator.shared.clearAccountRestriction(account)
        refresh = { DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized("Сессия отозвана")) }
        val res = acquire() as DiaryAuthExchangeResult.Failure
        assertTrue(res.error is DiaryProviderError.Unauthorized)
        assertTrue(oauth.flowState.value is DiaryAuthFlowState.SessionExpired)
        assertTrue(oauth.lifecycleState.value is SessionState.SessionRevoked)
    }

    @Test fun loginSheetUsesLocalTextForSensitiveErrors() {
        oauth.emitAuthError(provider, "https://example.invalid/?code=fixture-private")
        assertFalse((oauth.flowState.value as DiaryAuthFlowState.AuthError).message.contains("fixture-private"))
        oauth.emitSessionExpired(provider, account, "Test", "cookie: other=fixture-private")
        assertFalse((oauth.flowState.value as DiaryAuthFlowState.SessionExpired).message.contains("fixture-private"))
        oauth.emitAuthError(provider, "Проверьте интернет.")
        assertEquals("Проверьте интернет.", (oauth.flowState.value as DiaryAuthFlowState.AuthError).message)
    }

    @Test fun diagnosticsAndCredentialDescriptionsOmitPrivateValues() {
        val sample = "fixture-private"
        val examples = listOf(
            """{"access_token":"$sample","refreshToken":"$sample"}""",
            "Cookie: session=one; secondary=$sample",
            "client_secret = $sample",
            "code_verifier=$sample",
            """{"authCookiesJson":"{\"other\":\"$sample\"}"}"""
        )
        for (example in examples) assertFalse(SessionDiagnostics.redact(example).contains(sample))
        assertFalse(original.copy(accessToken = sample).toString().contains(sample))
        assertFalse(PendingOAuthHandshake(provider, sample, sample, "local").toString().contains(sample))
        assertFalse(DiaryAuthFlowState.Authorizing(provider, sample).toString().contains(sample))
        assertFalse(DiaryOAuthClientCredentials("client", sample).toString().contains(sample))
    }
}
