package app.schoolflow.diary

import android.content.Context
import android.net.Uri
import app.schoolflow.diary.session.SessionDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * JWT inspection & diagnostics helpers for МЭШ / «Моя школа» session tokens.
 *
 * Adapted from `TokenUtils` in MESH Expressive (https://github.com/ametistik1337/mesh_expressive),
 * MIT License — Copyright (c) 2026 ametistik1337.
 * Re-implemented cleanly with kotlinx.serialization and java.util.Base64 for full JVM + Android support.
 */
object DiaryTokenUtils {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun normalizeRawToken(token: String?): String {
        val trimmed = token?.trim().orEmpty()
        return if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
            trimmed.substring(7).trim()
        } else {
            trimmed
        }
    }

    fun decodeJwtPayload(token: String?): JsonObject? {
        if (token.isNullOrBlank()) return null
        val clean = normalizeRawToken(token)
        val parts = clean.split('.')
        if (parts.size < 2) return null
        return runCatching {
            val decoded = Base64.getUrlDecoder().decode(parts[1])
            json.parseToJsonElement(String(decoded, Charsets.UTF_8)) as? JsonObject
        }.getOrNull()
    }

    fun extractExpiryEpochMs(token: String?): Long? {
        val obj = decodeJwtPayload(token) ?: return null
        val expSec = obj["exp"]?.jsonPrimitive?.longOrNull ?: return null
        return if (expSec > 0L) expSec * 1000L else null
    }

    fun isJwtExpired(
        token: String?,
        nowMs: Long = System.currentTimeMillis(),
        skewMs: Long = 30_000L
    ): Boolean {
        val expMs = extractExpiryEpochMs(token) ?: return false
        return nowMs >= (expMs - skewMs)
    }

    fun isTokenValidAndNotExpired(
        token: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val clean = token?.removePrefix("Bearer ")?.removePrefix("bearer ")?.trim().orEmpty()
        if (clean.length <= 16) return false
        return !isJwtExpired(clean, nowMs)
    }

    /**
     * Extracts numeric АУПД role identifiers (`1` = student, `2` = parent, `32` = college student)
     * from the JWT `rls` claim when present.
     */
    fun extractRoleIds(token: String?): List<String> {
        val obj = decodeJwtPayload(token) ?: return emptyList()
        val rls = obj["rls"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (rls.isBlank()) return emptyList()
        return Regex("""(?:^|[{},;\s])(\d+):""")
            .findAll(rls)
            .map { it.groupValues[1] }
            .distinct()
            .toList()
    }

    fun extractSub(token: String?): String? =
        decodeJwtPayload(token)?.get("sub")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    fun extractPersonGuid(token: String?): String? {
        val obj = decodeJwtPayload(token) ?: return null
        val keys = listOf("person_id", "person_guid", "contingent_guid", "personId", "sub")
        for (key in keys) {
            val value = obj[key]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (value.length >= 16) return value
        }
        return null
    }
}

/**
 * Single source of truth for external diary authentication & session lifecycle state.
 *
 * Explicitly separates transient failures ([TemporarilyUnavailable]: offline, HTTP 5xx, HTTP 429,
 * temporary storage lock) from confirmed session invalidation ([ReauthenticationRequired]) and
 * voluntary sign-out ([Unauthenticated]). Cached data always remains accessible in
 * [TemporarilyUnavailable] and [ReauthenticationRequired].
 */
sealed interface DiarySessionState {
    data object Initializing : DiarySessionState
    data object Unauthenticated : DiarySessionState
    data class Authenticating(
        val providerId: DiaryProviderId,
        val detail: String = ""
    ) : DiarySessionState

    data class Authenticated(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val verifiedAtMs: Long = System.currentTimeMillis()
    ) : DiarySessionState

    data class RefreshingSession(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String
    ) : DiarySessionState

    data class TemporarilyUnavailable(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String,
        val isRateLimited: Boolean = false,
        val isOffline: Boolean = false
    ) : DiarySessionState

    data class ReauthenticationRequired(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String
    ) : DiarySessionState
}

/**
 * Explicit observable state machine for the external school diary authorization UI flow.
 */
sealed interface DiaryAuthFlowState {
    data object Idle : DiaryAuthFlowState

    data class Authorizing(
        val providerId: DiaryProviderId,
        val authorizeUrl: String,
        val startedAtMs: Long = System.currentTimeMillis(),
        val isExternalBrowser: Boolean = true
    ) : DiaryAuthFlowState {
        override fun toString(): String = "Authorizing(providerId=$providerId, isExternalBrowser=$isExternalBrowser)"
    }

    data class ConnectingAccount(
        val providerId: DiaryProviderId,
        val detail: String = "Обмен кода авторизации и получение профиля…"
    ) : DiaryAuthFlowState

    data class InitialSyncing(
        val providerId: DiaryProviderId,
        val accountDisplayName: String
    ) : DiaryAuthFlowState

    data class Connected(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val outcome: DiarySyncOutcome
    ) : DiaryAuthFlowState

    data class SessionExpired(
        val providerId: DiaryProviderId,
        val accountId: String,
        val accountDisplayName: String,
        val message: String
    ) : DiaryAuthFlowState

    data class AuthError(
        val providerId: DiaryProviderId,
        val message: String,
        val retryable: Boolean = true
    ) : DiaryAuthFlowState

    data class OAuthNotConfigured(
        val providerId: DiaryProviderId,
        val reason: String,
        val officialPortalUrl: String
    ) : DiaryAuthFlowState
}

/**
 * Verified school profile resolved immediately after OAuth token exchange via
 * `mod-acl/users/profile_info` and `family/mobile/v1/profile`.
 */
data class DiaryVerifiedProfile(
    val profileId: String = "",
    val roleId: String = "1",
    val externalStudentId: String = "",
    val personGuid: String = "",
    val displayName: String = "",
    val className: String = "",
    val schoolName: String = ""
)

/**
 * Centralized OAuth 2.0 PKCE session lifecycle manager for МЭШ and «Моя школа».
 *
 * Architectural concepts adapted under MIT License from `OAuthManager` & `MeshMainViewModel` in
 * MESH Expressive (https://github.com/ametistik1337/mesh_expressive, Copyright (c) 2026 ametistik1337):
 * - Chrome Custom Tabs launch with `FLAG_ACTIVITY_NEW_TASK` & browser fallback
 * - `Mutex`-synchronized token refresh & 60-second anti-401 refresh-loop guard
 * - Graceful session-expiry surfacing without wiping cached offline school data
 *
 * Security invariants strictly enforced by School Flow:
 * - Uses ONLY School Flow's own registered OAuth client config & `schoolflow://oauth/...` redirect URI.
 * - NEVER embeds third-party `INITIAL_ACCESS_TOKEN`, `SOFTWARE_STATEMENT`, or official app schemes.
 * - NEVER opens embedded WebViews to scrape cookies or collect external passwords.
 */
@Singleton
class DiaryOAuthManager internal constructor(
    private val authProviderLookup: (DiaryProviderId) -> DiaryAuthProvider?,
    private val tokenStorage: DiaryTokenStorage
) {
    @Inject
    constructor(
        registry: DiaryProviderRegistry,
        tokenStorage: DiaryTokenStorage
    ) : this(registry::authProviderFor, tokenStorage)
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        app.schoolflow.diary.session.SessionDiagnostics.record(
            category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
            code = "ISOLATED_BG_FAILURE",
            detail = throwable.javaClass.simpleName
        )
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)
    private val callbackMutex = Mutex()
    private val handledCallbackKeys = ConcurrentHashMap<String, Long>()

    val sessionManager: app.schoolflow.diary.session.SessionManager = app.schoolflow.diary.session.SessionManager(
        repository = app.schoolflow.diary.session.AuthenticationRepository(
            tokenStorage = app.schoolflow.diary.session.SecureTokenStorage(tokenStorage),
            requestCoordinator = app.schoolflow.diary.session.RequestCoordinator.shared
        )
    )

    val lifecycleState: StateFlow<app.schoolflow.diary.session.SessionState> = sessionManager.state
    val sessionState: StateFlow<DiarySessionState> = sessionManager.legacyState

    private val _flowState = MutableStateFlow<DiaryAuthFlowState>(DiaryAuthFlowState.Idle)
    val flowState: StateFlow<DiaryAuthFlowState> = _flowState.asStateFlow()

    val isRefreshingSession: StateFlow<Boolean> = sessionManager.refreshing

    @Volatile
    private var resumeCancelCheckJob: Job? = null

    @Volatile
    private var lastCallbackHandledAtMs: Long = 0L

    fun markInitializing() {
        sessionManager.dispatch(app.schoolflow.diary.session.SessionEvent.MarkInitializing)
    }

    fun markUnauthenticated() {
        sessionManager.dispatch(app.schoolflow.diary.session.SessionEvent.SignedOut)
    }

    fun markAuthenticated(
        providerId: DiaryProviderId,
        accountId: String,
        displayName: String,
        resetLoopGuard: Boolean = true
    ) {
        if (resetLoopGuard) {
            sessionManager.resetLoopGuard(accountId)
        }
        sessionManager.dispatch(
            app.schoolflow.diary.session.SessionEvent.Authenticated(providerId, accountId, displayName),
            accountId = accountId
        )
    }

    fun markTemporarilyUnavailable(
        providerId: DiaryProviderId,
        accountId: String,
        displayName: String,
        reason: String,
        isRateLimited: Boolean = false,
        isOffline: Boolean = false
    ) {
        val kind = when {
            isRateLimited -> app.schoolflow.diary.session.AuthErrorKind.RATE_LIMITED
            isOffline -> app.schoolflow.diary.session.AuthErrorKind.NETWORK_ERROR
            else -> app.schoolflow.diary.session.AuthErrorKind.SERVER_ERROR
        }
        val waitSec = if (isRateLimited) {
            sessionManager.requestCoordinator.remainingBackoffSeconds("school.mos.ru")
                .coerceAtLeast(app.schoolflow.diary.session.AuthenticationErrorHandler.DEFAULT_RATE_LIMIT_SECONDS)
        } else null
        sessionManager.dispatch(
            app.schoolflow.diary.session.SessionEvent.ErrorObserved(
                providerId = providerId,
                accountId = accountId,
                displayName = displayName,
                error = app.schoolflow.diary.session.ClassifiedAuthError(kind, reason, retryAfterSeconds = waitSec)
            ),
            accountId = accountId
        )
    }

    fun markAccountRestricted(
        providerId: DiaryProviderId,
        accountId: String,
        displayName: String,
        reason: String,
        retryAfterSeconds: Int = app.schoolflow.diary.session.AuthenticationErrorHandler.DEFAULT_ACCOUNT_RESTRICTION_SECONDS
    ) {
        sessionManager.requestCoordinator.recordAccountRestriction(
            hostOrUrl = if (providerId == DiaryProviderId.MESH) "school.mos.ru" else "authedu.mosreg.ru",
            retryAfterHeader = retryAfterSeconds.toString(),
            accountId = accountId
        )
        sessionManager.dispatch(
            app.schoolflow.diary.session.SessionEvent.ErrorObserved(
                providerId = providerId,
                accountId = accountId,
                displayName = displayName,
                error = app.schoolflow.diary.session.ClassifiedAuthError(
                    kind = app.schoolflow.diary.session.AuthErrorKind.ACCOUNT_RESTRICTED,
                    message = reason,
                    retryAfterSeconds = retryAfterSeconds
                )
            ),
            accountId = accountId
        )
    }

    fun markReauthenticationRequired(
        providerId: DiaryProviderId,
        accountId: String,
        displayName: String,
        reason: String,
        emitFlowSheet: Boolean = true
    ) {
        sessionManager.dispatch(
            app.schoolflow.diary.session.SessionEvent.ErrorObserved(
                providerId = providerId,
                accountId = accountId,
                displayName = displayName,
                error = app.schoolflow.diary.session.ClassifiedAuthError(
                    kind = app.schoolflow.diary.session.AuthErrorKind.SESSION_REVOKED,
                    message = reason,
                    httpCode = 401
                )
            ),
            accountId = accountId
        )
        if (emitFlowSheet) {
            emitSessionExpired(providerId, accountId, displayName, reason)
        }
    }

    fun clearAccountTracking(accountId: String) {
        sessionManager.clearAccount(accountId)
    }

    fun markCallbackArriving() {
        resumeCancelCheckJob?.cancel()
        lastCallbackHandledAtMs = System.currentTimeMillis()
    }

    private fun enterAuthenticating(providerId: DiaryProviderId, detail: String) {
        sessionManager.dispatch(app.schoolflow.diary.session.SessionEvent.AuthStarted(providerId, detail))
    }

    private fun restorePreAuthSessionIfNeeded() {
        sessionManager.restorePreAuthSnapshot()
    }

    /**
     * Starts official OAuth 2.0 PKCE authorization in Chrome Custom Tabs using School Flow's own
     * registered client configuration. Emits [DiaryAuthFlowState.OAuthNotConfigured] honestly when
     * no official client ID is configured (never fakes login or uses unregistered third-party keys).
     */
    fun beginAuthorization(
        activityContext: Context,
        providerId: DiaryProviderId,
        launchBrowser: Boolean = true
    ): DiaryAuthPreparation {
        resumeCancelCheckJob?.cancel()
        val auth = authProviderLookup(providerId)
            ?: return DiaryAuthPreparation.NotConfigured(
                providerId = providerId,
                reason = "Провайдер ${providerId.displayName} не требует внешней OAuth-авторизации.",
                officialPortalUrl = ""
            ).also {
                _flowState.value = DiaryAuthFlowState.OAuthNotConfigured(it.providerId, it.reason, it.officialPortalUrl)
            }

        return when (val prep = auth.prepareOfficialAuthorization()) {
            is DiaryAuthPreparation.NotConfigured -> {
                _flowState.value = DiaryAuthFlowState.OAuthNotConfigured(
                    providerId = prep.providerId,
                    reason = prep.reason,
                    officialPortalUrl = prep.officialPortalUrl
                )
                prep
            }
            is DiaryAuthPreparation.Ready -> {
                val saved = runCatching { tokenStorage.savePendingHandshake(prep.launchSpec.handshake) }.isSuccess
                if (!saved) {
                    _flowState.value = DiaryAuthFlowState.AuthError(
                        providerId = providerId,
                        message = "Не удалось подготовить защищённую сессию входа. Повторите попытку.",
                        retryable = true
                    )
                    return prep
                }
                enterAuthenticating(providerId, "Авторизация ${providerId.shortLabel}…")
                if (launchBrowser) {
                    val launched = DiaryCustomTabsLauncher.openOfficialPage(
                        activityContext.applicationContext ?: activityContext,
                        prep.launchSpec.authorizeUrl
                    )
                    if (!launched) {
                        runCatching { tokenStorage.clearPendingHandshake() }
                        restorePreAuthSessionIfNeeded()
                        _flowState.value = DiaryAuthFlowState.AuthError(
                            providerId = providerId,
                            message = "Не удалось открыть Chrome Custom Tabs или системный браузер для входа.",
                            retryable = true
                        )
                        return prep
                    }
                }
                _flowState.value = DiaryAuthFlowState.Authorizing(
                    providerId = providerId,
                    authorizeUrl = prep.launchSpec.authorizeUrl
                )
                prep
            }
        }
    }

    /**
     * Async authorization launcher required for MESH Expressive dynamic client registration
     * (`POST https://login.mos.ru/sps/oauth/register`) before opening Chrome Custom Tabs or
     * the in-app WebView.
     */
    suspend fun beginAuthorizationAsync(
        activityContext: Context,
        providerId: DiaryProviderId,
        isCollege: Boolean = false,
        launchBrowser: Boolean = true
    ): DiaryAuthPreparation {
        resumeCancelCheckJob?.cancel()
        val auth = authProviderLookup(providerId)
            ?: return DiaryAuthPreparation.NotConfigured(
                providerId = providerId,
                reason = "Провайдер ${providerId.displayName} не требует внешней OAuth-авторизации.",
                officialPortalUrl = ""
            ).also {
                _flowState.value = DiaryAuthFlowState.OAuthNotConfigured(it.providerId, it.reason, it.officialPortalUrl)
            }

        enterAuthenticating(providerId, "Подготовка страницы входа ${providerId.shortLabel}…")
        val preparing = DiaryAuthFlowState.ConnectingAccount(
            providerId = providerId,
            detail = "Подготовка страницы входа ${providerId.shortLabel}…"
        )
        _flowState.value = preparing
        return try {
            when (val prep = auth.prepareOfficialAuthorizationAsync(isCollege = isCollege)) {
                is DiaryAuthPreparation.NotConfigured -> {
                    restorePreAuthSessionIfNeeded()
                    _flowState.value = DiaryAuthFlowState.OAuthNotConfigured(
                        providerId = prep.providerId,
                        reason = prep.reason,
                        officialPortalUrl = prep.officialPortalUrl
                    )
                    prep
                }
                is DiaryAuthPreparation.Ready -> {
                    withContext(Dispatchers.IO) {
                        tokenStorage.savePendingHandshake(prep.launchSpec.handshake)
                    }
                    if (launchBrowser) {
                        val safeCtx = activityContext.applicationContext ?: activityContext
                        val launched = withContext(Dispatchers.Main) {
                            DiaryCustomTabsLauncher.openOfficialPage(safeCtx, prep.launchSpec.authorizeUrl)
                        }
                        if (!launched) {
                            withContext(Dispatchers.IO) { runCatching { tokenStorage.clearPendingHandshake() } }
                            restorePreAuthSessionIfNeeded()
                            _flowState.value = DiaryAuthFlowState.AuthError(
                                providerId = providerId,
                                message = "Не удалось открыть Chrome Custom Tabs или системный браузер для входа.",
                                retryable = true
                            )
                            return prep
                        }
                    }
                    _flowState.value = DiaryAuthFlowState.Authorizing(
                        providerId = providerId,
                        authorizeUrl = prep.launchSpec.authorizeUrl,
                        isExternalBrowser = launchBrowser
                    )
                    prep
                }
            }
        } catch (e: CancellationException) {
            if (_flowState.value === preparing && _flowState.compareAndSet(preparing, DiaryAuthFlowState.Idle)) {
                restorePreAuthSessionIfNeeded()
            }
            throw e
        } catch (e: IOException) {
            restorePreAuthSessionIfNeeded()
            val mapped = DiaryNetworkErrors.toNetworkUnavailable(e, "Нет соединения с сервером авторизации МЭШ.")
            _flowState.value = DiaryAuthFlowState.AuthError(providerId, mapped.message, retryable = true)
            DiaryAuthPreparation.NotConfigured(providerId, mapped.message, auth.officialPortalUrl)
        } catch (e: Exception) {
            restorePreAuthSessionIfNeeded()
            val msg = "Не удалось подготовить авторизацию ${providerId.shortLabel}."
            _flowState.value = DiaryAuthFlowState.AuthError(providerId, msg, retryable = true)
            DiaryAuthPreparation.NotConfigured(providerId, msg, auth.officialPortalUrl)
        }
    }

    /**
     * Called from `MainActivity.onResume()`. If the user backed out of Chrome Custom Tabs without
     * completing sign-in and no redirect callback arrives within a grace window, exits
     * [DiaryAuthFlowState.Authorizing] cleanly without clearing an already active session.
     */
    fun onHostActivityResumed() {
        val current = _flowState.value as? DiaryAuthFlowState.Authorizing ?: return
        if (!current.isExternalBrowser) return
        val elapsedSinceStart = System.currentTimeMillis() - current.startedAtMs
        if (elapsedSinceStart < 400L) return
        resumeCancelCheckJob?.cancel()
        resumeCancelCheckJob = scope.launch {
            delay(2_000L)
            val stillAuthorizing = _flowState.value as? DiaryAuthFlowState.Authorizing ?: return@launch
            if (!stillAuthorizing.isExternalBrowser) return@launch
            if (lastCallbackHandledAtMs >= stillAuthorizing.startedAtMs) return@launch
            runCatching { tokenStorage.clearPendingHandshake() }
            restorePreAuthSessionIfNeeded()
            _flowState.value = DiaryAuthFlowState.AuthError(
                providerId = stillAuthorizing.providerId,
                message = "Авторизация не завершена: окно браузера было закрыто до подтверждения входа.",
                retryable = true
            )
        }
    }

    fun cancelAuthorization() {
        resumeCancelCheckJob?.cancel()
        scope.launch { runCatching { tokenStorage.clearPendingHandshake() } }
        restorePreAuthSessionIfNeeded()
        _flowState.value = DiaryAuthFlowState.Idle
    }

    fun resetState() {
        resumeCancelCheckJob?.cancel()
        restorePreAuthSessionIfNeeded()
        _flowState.value = DiaryAuthFlowState.Idle
    }

    fun emitConnecting(providerId: DiaryProviderId, detail: String) {
        resumeCancelCheckJob?.cancel()
        lastCallbackHandledAtMs = System.currentTimeMillis()
        enterAuthenticating(providerId, detail)
        _flowState.value = DiaryAuthFlowState.ConnectingAccount(providerId, detail)
    }

    fun emitInitialSyncing(providerId: DiaryProviderId, displayName: String) {
        _flowState.value = DiaryAuthFlowState.InitialSyncing(providerId, displayName)
    }

    fun emitConnected(providerId: DiaryProviderId, accountId: String, displayName: String, outcome: DiarySyncOutcome) {
        markAuthenticated(providerId, accountId, displayName)
        _flowState.value = DiaryAuthFlowState.Connected(providerId, accountId, displayName, outcome)
    }

    private fun safeAuthMessage(message: String, fallback: String): String {
        val text = message.trim()
        return if (text.isEmpty() || "://" in text || SessionDiagnostics.redact(text) != text) fallback
        else text.take(240)
    }

    fun emitSessionExpired(providerId: DiaryProviderId, accountId: String, displayName: String, message: String) {
        _flowState.value = DiaryAuthFlowState.SessionExpired(
            providerId, accountId, displayName, safeAuthMessage(message, "Сессия истекла. Войдите снова.")
        )
    }

    fun emitAuthError(providerId: DiaryProviderId, message: String, retryable: Boolean = true) {
        restorePreAuthSessionIfNeeded()
        _flowState.value = DiaryAuthFlowState.AuthError(
            providerId, safeAuthMessage(message, "Не удалось выполнить вход. Повторите попытку."), retryable
        )
    }

    /**
     * Validates an incoming OAuth redirect URI (`schoolflow://oauth/...`, `dnevnik-mes://oauth2redirect`,
     * `diary-po://oauth2redirect`), deduplicates duplicate callback deliveries, enforces one-time
     * CSRF `state` matching, exchanges the PKCE authorization code for tokens, and resolves the profile.
     */
    suspend fun completeAuthorizationRedirect(uri: Uri): RedirectExchangeOutcome {
        if (!isSupportedOAuthRedirect(uri)) {
            return RedirectExchangeOutcome.Ignored
        }
        markCallbackArriving()

        return callbackMutex.withLock {
            val inferredProvider = when {
                uri.scheme.equals("schoolflow", ignoreCase = true) &&
                    (uri.pathSegments.firstOrNull()?.lowercase() == "myschool" ||
                        uri.pathSegments.firstOrNull()?.lowercase() == "my_school") -> DiaryProviderId.MY_SCHOOL
                else -> DiaryProviderId.MESH
            }

            val errorParam = uri.getQueryParameter("error")
            if (!errorParam.isNullOrBlank()) {
                val stateParam = uri.getQueryParameter("state").orEmpty().trim()
                if (stateParam.isNotBlank()) {
                    withContext(Dispatchers.IO) { runCatching { tokenStorage.consumePendingHandshake(stateParam) } }
                }
                val msg = if (errorParam.equals("access_denied", ignoreCase = true)) {
                    "Вы отменили доступ на странице авторизации сервиса."
                } else {
                    "Сервис отклонил вход. Откройте страницу авторизации ещё раз."
                }
                emitAuthError(inferredProvider, msg, retryable = true)
                return@withLock RedirectExchangeOutcome.Failed(inferredProvider, DiaryProviderError.Unauthorized(msg))
            }

            val code = uri.getQueryParameter("code").orEmpty().trim()
            val state = uri.getQueryParameter("state").orEmpty().trim()
            if (code.isBlank() || state.isBlank()) {
                val msg = "Некорректный ответ OAuth: отсутствует код подтверждения или параметр state."
                emitAuthError(inferredProvider, msg, retryable = true)
                return@withLock RedirectExchangeOutcome.Failed(inferredProvider, DiaryProviderError.Unauthorized(msg))
            }

            // Deduplicate duplicate OS/WebView deliveries of the exact same (code, state) pair
            val now = System.currentTimeMillis()
            handledCallbackKeys.entries.removeIf { now - it.value > 5 * 60_000L }
            val dedupKey = "$state:${code.hashCode()}"
            if (handledCallbackKeys.putIfAbsent(dedupKey, now) != null) {
                return@withLock RedirectExchangeOutcome.Ignored
            }

            val handshake = withContext(Dispatchers.IO) {
                runCatching { tokenStorage.consumePendingHandshake(state) }.getOrNull()
            }
            if (handshake == null) {
                handledCallbackKeys.remove(dedupKey)
                val msg = "Сессия входа устарела или не совпал параметр защиты state (CSRF). Повторите вход."
                emitAuthError(inferredProvider, msg, retryable = true)
                return@withLock RedirectExchangeOutcome.Failed(inferredProvider, DiaryProviderError.Unauthorized(msg))
            }

            val providerId = handshake.providerId
            val auth = authProviderLookup(providerId)
                ?: run {
                    val msg = "Провайдер авторизации ${providerId.displayName} недоступен."
                    emitAuthError(providerId, msg, retryable = false)
                    return@withLock RedirectExchangeOutcome.Failed(providerId, DiaryProviderError.ServiceUnavailable(msg))
                }

            emitConnecting(providerId, "Обмен кода авторизации и получение токена ${providerId.shortLabel}…")

            when (val exchange = auth.exchangeAuthorizationCode(code, handshake)) {
                is DiaryAuthExchangeResult.Failure -> {
                    if (exchange.error is DiaryProviderError.AuthNotRegistered) {
                        restorePreAuthSessionIfNeeded()
                        _flowState.value = DiaryAuthFlowState.OAuthNotConfigured(
                            providerId = providerId,
                            reason = exchange.error.message,
                            officialPortalUrl = exchange.error.officialPortalUrl
                        )
                    } else {
                        emitAuthError(providerId, exchange.error.message, retryable = true)
                    }
                    RedirectExchangeOutcome.Failed(providerId, exchange.error)
                }
                is DiaryAuthExchangeResult.Success -> {
                    emitConnecting(providerId, "Подключение школьного аккаунта и загрузка профиля…")
                    val profile = runCatching { auth.fetchVerifiedProfile(exchange.tokens) }.getOrNull()
                    val enrichedTokens = if (profile != null) {
                        exchange.tokens.copy(
                            externalUserId = profile.externalStudentId.ifBlank { exchange.tokens.externalUserId },
                            profileId = profile.profileId.ifBlank { exchange.tokens.profileId },
                            roleId = profile.roleId.ifBlank { exchange.tokens.roleId }
                        )
                    } else {
                        exchange.tokens
                    }
                    RedirectExchangeOutcome.Exchanged(
                        providerId = providerId,
                        tokens = enrichedTokens,
                        verifiedProfile = profile
                    )
                }
            }
        }
    }

    /**
     * Single-flight token acquisition for every REST/sync/attachment/topic caller.
     * Reuses valid stored tokens without network calls and deduplicates concurrent refreshes.
     */
    suspend fun obtainValidTokens(
        accountId: String,
        providerId: DiaryProviderId,
        accountDisplayName: String
    ): DiaryAuthExchangeResult = refreshTokensSafely(
        accountId = accountId,
        providerId = providerId,
        accountDisplayName = accountDisplayName,
        force = false,
        failedAccessToken = null
    )

    /**
     * Single-flight `Mutex`-synchronized token refresh per account.
     *
     * Guarantees:
     * - Re-reads latest persisted tokens inside the lock; if another request already rotated the
     *   token ([failedAccessToken] != stored accessToken), returns the fresh token without a second refresh.
     * - Never wipes tokens or logs the user out on network loss, timeouts, HTTP 429, HTTP 5xx,
     *   or temporary Keystore unavailability -> transitions cleanly to [DiarySessionState.TemporarilyUnavailable].
     * - Atomically writes rotated tokens with monotonic version checks so stale tokens cannot overwrite newer ones.
     * - Transitions to [DiarySessionState.ReauthenticationRequired] ONLY on confirmed terminal invalidation.
     */
    suspend fun refreshTokensSafely(
        accountId: String,
        providerId: DiaryProviderId,
        accountDisplayName: String,
        force: Boolean = false,
        failedAccessToken: String? = null,
        allowGlobalLogout: Boolean = true
    ): DiaryAuthExchangeResult {
        val auth = authProviderLookup(providerId)
            ?: return DiaryAuthExchangeResult.Failure(
                DiaryProviderError.AuthNotRegistered(providerId, "Провайдер не поддерживает OAuth.", "")
            )
        val result = sessionManager.acquireValidTokens(
            accountId = accountId,
            providerId = providerId,
            accountDisplayName = accountDisplayName,
            auth = auth,
            force = force,
            failedAccessToken = failedAccessToken,
            allowGlobalLogout = allowGlobalLogout
        )
        if (allowGlobalLogout && result is DiaryAuthExchangeResult.Failure &&
            result.error is DiaryProviderError.Unauthorized
        ) {
            emitSessionExpired(providerId, accountId, accountDisplayName, result.error.message)
        }
        return result
    }

    sealed interface RedirectExchangeOutcome {
        data object Ignored : RedirectExchangeOutcome
        data class Failed(val providerId: DiaryProviderId, val error: DiaryProviderError) : RedirectExchangeOutcome
        data class Exchanged(
            val providerId: DiaryProviderId,
            val tokens: DiaryOAuthTokens,
            val verifiedProfile: DiaryVerifiedProfile?
        ) : RedirectExchangeOutcome
    }

    companion object {
        fun isSupportedOAuthRedirect(uri: Uri): Boolean {
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            return (scheme == "schoolflow" && host == "oauth") ||
                (scheme == "dnevnik-mes" && host == "oauth2redirect") ||
                (scheme == "diary-po" && host == "oauth2redirect")
        }
    }
}

/**
 * Shared network-error classifier (detects VPN/firewall EPERM socket blocks, adapted from MESH Expressive).
 */
internal object DiaryNetworkErrors {
    fun isEpermError(t: Throwable?): Boolean {
        var cur = t
        while (cur != null) {
            val msg = cur.message.orEmpty()
            if (msg.contains("EPERM", ignoreCase = true) ||
                msg.contains("Operation not permitted", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun toNetworkUnavailable(e: IOException, defaultMessage: String): DiaryProviderError.NetworkUnavailable {
        return if (isEpermError(e)) {
            DiaryProviderError.NetworkUnavailable(
                "Нет доступа к сети. Проверьте VPN или режим «Блокировать подключения без VPN»."
            )
        } else {
            DiaryProviderError.NetworkUnavailable(defaultMessage)
        }
    }
}
