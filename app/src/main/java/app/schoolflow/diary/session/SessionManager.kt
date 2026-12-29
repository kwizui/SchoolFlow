package app.schoolflow.diary.session

import app.schoolflow.diary.DiaryAuthExchangeResult
import app.schoolflow.diary.DiaryAuthProvider
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiarySessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Centralized single-source-of-truth Session Lifecycle Manager for all external diary subsystems
 * (Schedule, Grades, Class Rating, Homework, Background Sync, and CDZ).
 */
class SessionManager(
    val repository: AuthenticationRepository,
    val requestCoordinator: RequestCoordinator = repository.requestCoordinator,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val _state = MutableStateFlow<SessionState>(SessionState.Initializing)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _legacyState = MutableStateFlow<DiarySessionState>(DiarySessionState.Initializing)
    val legacyState: StateFlow<DiarySessionState> = _legacyState.asStateFlow()

    // A refresh is a temporary UI state, never a valid target for cancelling a sign-in.
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()
    private var preRefreshSnapshot: SessionState? = null
    private var preAuthSnapshot: SessionState? = null

    val refreshCoordinator: TokenRefreshCoordinator = TokenRefreshCoordinator(
        tokenStorage = repository.tokenStorage,
        requestCoordinator = requestCoordinator,
        stateEmitter = object : TokenRefreshCoordinator.SessionStateEmitter {
            override fun onRefreshing(providerId: DiaryProviderId, accountId: String, displayName: String) {
                dispatch(SessionEvent.RefreshStarted(providerId, accountId, displayName), accountId)
            }

            override fun onRefreshFinished(accountId: String) = finishRefresh(accountId)

            override fun onAuthenticated(providerId: DiaryProviderId, accountId: String, displayName: String, resetLoopGuard: Boolean) {
                synchronized(this@SessionManager) {
                    // A background read/renewal is not completion of an interactive sign-in.
                    if (_state.value !is SessionState.Authenticating) {
                        dispatch(SessionEvent.Authenticated(providerId, accountId, displayName, clockMs()), accountId)
                    }
                }
            }

            override fun onError(
                providerId: DiaryProviderId,
                accountId: String,
                displayName: String,
                error: ClassifiedAuthError,
                emitSheet: Boolean
            ) {
                dispatch(SessionEvent.ErrorObserved(providerId, accountId, displayName, error, clockMs()), accountId)
            }
        },
        clockMs = clockMs
    )

    @Synchronized
    private fun finishRefresh(accountId: String) {
        val active = _state.value as? SessionState.Refreshing ?: return
        if (active.accountId == accountId) {
            preRefreshSnapshot?.let { publish(it, accountId) }
        }
    }

    @Synchronized
    fun dispatch(event: SessionEvent, accountId: String? = null): SessionState {
        val before = _state.value
        if (event is SessionEvent.AuthStarted && before !is SessionState.Authenticating) {
            preAuthSnapshot = preRefreshSnapshot ?: before
        }
        val next = SessionStateMachine.reduce(before, event)
        if (event is SessionEvent.AuthCancelledOrFailed || event is SessionEvent.Authenticated || event is SessionEvent.SignedOut) {
            preAuthSnapshot = null
        }
        publish(next, accountId)
        return next
    }

    private fun publish(next: SessionState, accountId: String?) {
        val before = _state.value
        if (next != before) {
            if (next !is SessionState.Refreshing) preRefreshSnapshot = null
            else if (before !is SessionState.Refreshing) preRefreshSnapshot = before
            _state.value = next
            _refreshing.value = next is SessionState.Refreshing
            _legacyState.value = SessionStateMachine.toLegacyDiarySessionState(next)
            SessionDiagnostics.record(
                category = SessionDiagnosticCategory.STATE_CHANGE,
                code = "${before::class.simpleName}->${next::class.simpleName}",
                accountId = accountId,
                emitToLogcat = false
            )
        }
    }

    @Synchronized
    fun restorePreAuthSnapshot(): SessionState =
        dispatch(SessionEvent.AuthCancelledOrFailed(preAuthSnapshot))

    fun canIssueAutoRequest(hostOrUrl: String = "school.mos.ru", accountId: String? = null): Boolean {
        val cur = _state.value
        if (cur is SessionState.Unauthenticated ||
            cur is SessionState.SessionExpired ||
            cur is SessionState.SessionRevoked ||
            cur is SessionState.ReauthenticationRequired
        ) return false
        val scope = accountId ?: when (cur) {
            is SessionState.AccountRestricted -> cur.accountId
            is SessionState.Authenticated -> cur.accountId
            is SessionState.Refreshing -> cur.accountId
            else -> null
        }
        return !requestCoordinator.isBackoffActive(hostOrUrl, clockMs(), scope)
    }

    suspend fun acquireValidTokens(
        accountId: String,
        providerId: DiaryProviderId,
        accountDisplayName: String,
        auth: DiaryAuthProvider,
        force: Boolean = false,
        failedAccessToken: String? = null,
        allowGlobalLogout: Boolean = true
    ): DiaryAuthExchangeResult = refreshCoordinator.acquireOrRefresh(
        accountId = accountId,
        providerId = providerId,
        accountDisplayName = accountDisplayName,
        auth = auth,
        force = force,
        failedAccessToken = failedAccessToken,
        allowGlobalLogout = allowGlobalLogout
    )

    fun clearAccount(accountId: String) {
        refreshCoordinator.clearAccountTracking(accountId)
    }

    fun resetLoopGuard(accountId: String) {
        refreshCoordinator.resetLoopGuard(accountId)
    }
}
