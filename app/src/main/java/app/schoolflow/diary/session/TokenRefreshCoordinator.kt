package app.schoolflow.diary.session

import app.schoolflow.diary.DiaryAuthExchangeResult
import app.schoolflow.diary.DiaryAuthProvider
import app.schoolflow.diary.DiaryProviderError
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryTokenLoadResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure single-flight token refresh coordinator shared across the entire application.
 *
 * Enforces:
 * - Strictly ONE refresh operation per account at any moment (`Mutex`).
 * - Re-reads latest persisted token version inside the lock to avoid duplicate refreshes.
 * - Anti-401 loop guard (stops retrying after repeated 401s within 60s).
 * - Never wipes tokens or signs out on network error, 5xx, 429, account restriction, or Keystore error.
 * - Sub-service calls (`allowGlobalLogout = false`, e.g. CDZ / Rating) can NEVER terminate the global session.
 * - On confirmed terminal refresh revocation, clears both refresh tokens and refresh cookies.
 */
class TokenRefreshCoordinator(
    private val tokenStorage: SecureTokenStorage,
    private val requestCoordinator: RequestCoordinator,
    private val stateEmitter: SessionStateEmitter,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    interface SessionStateEmitter {
        fun onRefreshing(providerId: DiaryProviderId, accountId: String, displayName: String)
        fun onRefreshFinished(accountId: String)
        fun onAuthenticated(providerId: DiaryProviderId, accountId: String, displayName: String, resetLoopGuard: Boolean)
        fun onError(providerId: DiaryProviderId, accountId: String, displayName: String, error: ClassifiedAuthError, emitSheet: Boolean)
    }

    // Only overlapping callers share a transport failure. Never cache credentials or a
    // negative result for later retries. The mutex still serializes storage and rotation.
    private class Waiters {
        var failure: DiaryAuthExchangeResult.Failure? = null
        var tokenVersion: Long = -1
    }

    private class RefreshQueue {
        val mutex = Mutex()
        @Volatile var waiters = Waiters()
    }

    private val queues = ConcurrentHashMap<String, RefreshQueue>()
    private val lastRefreshSuccessMs = ConcurrentHashMap<String, Long>()
    private val consecutivePostRefresh401 = ConcurrentHashMap<String, Int>()

    fun clearAccountTracking(accountId: String) {
        lastRefreshSuccessMs.remove(accountId)
        consecutivePostRefresh401.remove(accountId)
    }

    fun resetLoopGuard(accountId: String) {
        consecutivePostRefresh401.remove(accountId)
    }

    suspend fun acquireOrRefresh(
        accountId: String,
        providerId: DiaryProviderId,
        accountDisplayName: String,
        auth: DiaryAuthProvider,
        force: Boolean = false,
        failedAccessToken: String? = null,
        allowGlobalLogout: Boolean = true
    ): DiaryAuthExchangeResult {
        val queue = queues.getOrPut(accountId) { RefreshQueue() }
        val waiting = queue.waiters
        if (queue.mutex.isLocked) {
            SessionDiagnostics.record(
                category = SessionDiagnosticCategory.CONCURRENCY,
                code = "REFRESH_WAITED",
                accountId = accountId,
                emitToLogcat = false
            )
        }
        return queue.mutex.withLock {
            val now = clockMs()
            val loadRes = withContext(Dispatchers.IO) { tokenStorage.load(accountId) }
            val current = when (loadRes) {
                is DiaryTokenLoadResult.Loaded -> loadRes.tokens
                is DiaryTokenLoadResult.StorageError -> {
                    val err = ClassifiedAuthError(AuthErrorKind.STORAGE_ERROR, loadRes.reason)
                    stateEmitter.onError(providerId, accountId, accountDisplayName, err, emitSheet = false)
                    return@withLock DiaryAuthExchangeResult.Failure(
                        DiaryProviderError.ServiceUnavailable(loadRes.reason, 503)
                    )
                }
                DiaryTokenLoadResult.Missing -> {
                    val msg = "Сессия ${providerId.shortLabel} отсутствует. Выполните вход."
                    if (allowGlobalLogout) {
                        stateEmitter.onError(
                            providerId, accountId, accountDisplayName,
                            ClassifiedAuthError(AuthErrorKind.SESSION_REVOKED, msg, httpCode = 401),
                            emitSheet = true
                        )
                    }
                    return@withLock DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized(msg))
                }
            }

            // Single-flight dedup: another coroutine already rotated past failedAccessToken.
            if (failedAccessToken != null &&
                current.accessToken.isNotBlank() &&
                current.accessToken != failedAccessToken &&
                !current.isExpired(now)
            ) {
                SessionDiagnostics.record(
                    category = SessionDiagnosticCategory.RECOVERY,
                    code = "REUSED_ROTATED_TOKEN",
                    accountId = accountId,
                    emitToLogcat = false
                )
                stateEmitter.onAuthenticated(providerId, accountId, accountDisplayName, resetLoopGuard = true)
                return@withLock DiaryAuthExchangeResult.Success(current)
            }

            if (!force && !current.isExpired(now)) {
                stateEmitter.onAuthenticated(providerId, accountId, accountDisplayName, resetLoopGuard = false)
                return@withLock DiaryAuthExchangeResult.Success(current)
            }

            // Honor active rate limit / account restriction BEFORE touching refresh endpoints.
            val host = if (providerId == DiaryProviderId.MESH) "school.mos.ru" else "authedu.mosreg.ru"
            when (val gate = requestCoordinator.checkAllowed(host, now, accountId)) {
                is RequestGateResult.Blocked -> {
                    val sec = gate.backoff.remainingSeconds(now).coerceAtLeast(1)
                    val kind = if (gate.backoff.isAccountRestricted) AuthErrorKind.ACCOUNT_RESTRICTED else AuthErrorKind.RATE_LIMITED
                    val msg = if (gate.backoff.isAccountRestricted) {
                        gate.backoff.reason
                    } else {
                        "МЭШ временно ограничил частоту запросов. Повторите через $sec с."
                    }
                    stateEmitter.onError(
                        providerId, accountId, accountDisplayName,
                        ClassifiedAuthError(kind, msg, retryAfterSeconds = sec, httpCode = 429),
                        emitSheet = false
                    )
                    return@withLock DiaryAuthExchangeResult.Failure(DiaryProviderError.RateLimited(msg, sec))
                }
                RequestGateResult.Allowed -> Unit
            }

            // Sub-service calls MUST NOT force-rotate or kill a still-valid main session!
            if (force && !allowGlobalLogout && SessionValidator.isAccessTokenStillUsable(current, now)) {
                SessionDiagnostics.record(
                    category = SessionDiagnosticCategory.CDZ_ISOLATION,
                    code = "SUB_SERVICE_FORCE_REFRESH_BLOCKED",
                    detail = "main JWT still valid",
                    accountId = accountId
                )
                return@withLock DiaryAuthExchangeResult.Success(current)
            }

            // Re-check the current token and all server pauses before sharing any failure.
            if (waiting.tokenVersion == current.tokenVersion) {
                waiting.failure?.let { return@withLock it }
            }

            // Anti-401 loop guard: prevent hammering auth endpoints on repeated rejections within 60s.
            if (force) {
                val lastOk = lastRefreshSuccessMs[accountId] ?: 0L
                val count = if (now - lastOk < 60_000L) {
                    (consecutivePostRefresh401[accountId] ?: 0) + 1
                } else {
                    0
                }
                consecutivePostRefresh401[accountId] = count
                if (count >= 2) {
                    val jwtStillValid = SessionValidator.isAccessTokenStillUsable(current, now)
                    return@withLock if (jwtStillValid || !allowGlobalLogout) {
                        val msg = "Сервер ${providerId.shortLabel} временно отклоняет запросы. Офлайн-данные сохранены."
                        stateEmitter.onError(
                            providerId, accountId, accountDisplayName,
                            ClassifiedAuthError(AuthErrorKind.SERVER_ERROR, msg, httpCode = 503, isSubServiceScoped = !allowGlobalLogout),
                            emitSheet = false
                        )
                        DiaryAuthExchangeResult.Failure(DiaryProviderError.ServiceUnavailable(msg, 503))
                    } else {
                        val msg = "Срок действия сессии ${providerId.shortLabel} завершился. Выполните повторный вход."
                        stateEmitter.onError(
                            providerId, accountId, accountDisplayName,
                            ClassifiedAuthError(AuthErrorKind.SESSION_REVOKED, msg, httpCode = 401),
                            emitSheet = true
                        )
                        DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized(msg))
                    }
                }
            }

            if (!current.hasRefreshCapability()) {
                val msg = "Сессия ${providerId.shortLabel} истекла (нет данных для автообновления). Войдите снова."
                if (allowGlobalLogout) {
                    stateEmitter.onError(
                        providerId, accountId, accountDisplayName,
                        ClassifiedAuthError(AuthErrorKind.REFRESH_TOKEN_EXPIRED, msg, httpCode = 401),
                        emitSheet = true
                    )
                }
                return@withLock DiaryAuthExchangeResult.Failure(DiaryProviderError.Unauthorized(msg))
            }

            SessionDiagnostics.record(
                category = SessionDiagnosticCategory.REFRESH,
                code = if (force) "REFRESH_FORCED" else "REFRESH_PROACTIVE",
                accountId = accountId
            )
            if (allowGlobalLogout) stateEmitter.onRefreshing(providerId, accountId, accountDisplayName)
            try {
                val refreshed = try {
                    auth.refreshAccessToken(current)
                } catch (c: CancellationException) {
                    SessionDiagnostics.record(
                        category = SessionDiagnosticCategory.REFRESH,
                        code = "REFRESH_CANCELLED",
                        accountId = accountId,
                        emitToLogcat = false
                    )
                    throw c
                } catch (_: IOException) {
                    DiaryAuthExchangeResult.Failure(
                        DiaryProviderError.NetworkUnavailable("Не удалось обновить сессию. Проверьте подключение и повторите попытку.")
                    )
                }

                when (refreshed) {
                    is DiaryAuthExchangeResult.Success -> {
                        val saved = withContext(Dispatchers.IO) {
                            tokenStorage.saveAtomic(
                                accountId = accountId,
                                tokens = refreshed.tokens,
                                expectedMinVersion = current.tokenVersion,
                                allowVersionReset = false
                            )
                        }
                        if (saved == null) {
                            val msg = "Защищённое хранилище Android временно недоступно. Повторите синхронизацию."
                            stateEmitter.onError(
                                providerId, accountId, accountDisplayName,
                                ClassifiedAuthError(AuthErrorKind.STORAGE_ERROR, msg, httpCode = 503),
                                emitSheet = false
                            )
                            return@withLock DiaryAuthExchangeResult.Failure(DiaryProviderError.ServiceUnavailable(msg, 503))
                        }
                        lastRefreshSuccessMs[accountId] = clockMs()
                        if (!force) consecutivePostRefresh401[accountId] = 0
                        SessionDiagnostics.record(
                            category = SessionDiagnosticCategory.REFRESH,
                            code = "REFRESH_OK",
                            detail = "ver=${saved.tokenVersion}",
                            accountId = accountId
                        )
                        stateEmitter.onAuthenticated(providerId, accountId, accountDisplayName, resetLoopGuard = !force)
                        DiaryAuthExchangeResult.Success(saved)
                    }
                    is DiaryAuthExchangeResult.Failure -> {
                        val classified = AuthenticationErrorHandler.classifyProviderError(
                            error = refreshed.error,
                            isRefreshFailure = true,
                            isSubService = !allowGlobalLogout
                        )
                        if (classified.kind == AuthErrorKind.NETWORK_ERROR ||
                            (classified.kind == AuthErrorKind.SERVER_ERROR && (classified.httpCode ?: 0) in 500..599)
                        ) {
                            // Publish only to callers already queued behind this request.
                            val pending = queue.waiters
                            queue.waiters = Waiters()
                            pending.tokenVersion = current.tokenVersion
                            pending.failure = refreshed
                        }
                        when (classified.kind) {
                            AuthErrorKind.REFRESH_TOKEN_EXPIRED,
                            AuthErrorKind.SESSION_REVOKED -> {
                                // Race guard: did a manual login write a fresher token version while refresh ran?
                                val latest = (withContext(Dispatchers.IO) { tokenStorage.load(accountId) } as? DiaryTokenLoadResult.Loaded)?.tokens
                                if (latest != null && latest.tokenVersion > current.tokenVersion && !latest.isExpired(clockMs())) {
                                    SessionDiagnostics.record(
                                        category = SessionDiagnosticCategory.RECOVERY,
                                        code = "NEWER_LOGIN_WON_RACE",
                                        accountId = accountId
                                    )
                                    stateEmitter.onAuthenticated(providerId, accountId, accountDisplayName, resetLoopGuard = true)
                                    return@withLock DiaryAuthExchangeResult.Success(latest)
                                }
                                if (allowGlobalLogout) {
                                    withContext(Dispatchers.IO) {
                                        tokenStorage.revokeRefreshCredentials(accountId, current)
                                    }
                                }
                                stateEmitter.onError(providerId, accountId, accountDisplayName, classified, emitSheet = allowGlobalLogout)
                            }
                            AuthErrorKind.ACCOUNT_RESTRICTED -> {
                                val pause = requestCoordinator.recordAccountRestriction(
                                    hostOrUrl = host,
                                    retryAfterHeader = classified.retryAfterSeconds?.toString(),
                                    nowMs = clockMs(),
                                    accountId = accountId
                                )
                                stateEmitter.onError(providerId, accountId, accountDisplayName, classified, emitSheet = false)
                                // The sync and sign-in UIs must both see a pause, not an expired login.
                                return@withLock DiaryAuthExchangeResult.Failure(
                                    DiaryProviderError.RateLimited(pause.reason, pause.remainingSeconds(clockMs()).coerceAtLeast(1))
                                )
                            }
                            AuthErrorKind.RATE_LIMITED -> {
                                requestCoordinator.recordRateLimit(
                                    hostOrUrl = host,
                                    retryAfterHeader = classified.retryAfterSeconds?.toString(),
                                    nowMs = clockMs(),
                                    accountId = accountId
                                )
                                stateEmitter.onError(providerId, accountId, accountDisplayName, classified, emitSheet = false)
                            }
                            else -> {
                                SessionDiagnostics.record(
                                    category = SessionDiagnosticCategory.NETWORK_ERROR,
                                    code = "REFRESH_FAILED_${classified.kind.name}",
                                    accountId = accountId
                                )
                                stateEmitter.onError(providerId, accountId, accountDisplayName, classified, emitSheet = false)
                            }
                        }
                        refreshed
                    }
                }
            } finally {
                // Includes cancellation during I/O or persistence, and errors scoped to one service.
                if (allowGlobalLogout) stateEmitter.onRefreshFinished(accountId)
            }
        }
    }
}
