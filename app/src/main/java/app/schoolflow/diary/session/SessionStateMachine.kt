package app.schoolflow.diary.session

import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiarySessionState

/**
 * Full 13-state typed lifecycle machine for external diary authentication.
 *
 * Core safety guarantees:
 * - Network loss, server 5xx, rate limits, account restrictions, and Keystore errors NEVER
 *   clear persisted tokens or force transition to [Unauthenticated].
 * - Sub-service errors (e.g. a single CDZ assignment returning 403/404) are never allowed to
 *   transition the main session into [SessionExpired], [SessionRevoked], or [ReauthenticationRequired].
 */
sealed interface SessionState {
    data object Initializing : SessionState
    data object Unauthenticated : SessionState

    data class Authenticating(
        val providerId: DiaryProviderId,
        val detail: String = ""
    ) : SessionState

    data class Authenticated(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val verifiedAtMs: Long = System.currentTimeMillis()
    ) : SessionState

    data class Refreshing(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String
    ) : SessionState

    data class TemporarilyUnavailable(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String
    ) : SessionState

    data class NetworkError(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String
    ) : SessionState

    data class RateLimited(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String,
        val retryAfterSeconds: Int,
        val untilEpochMs: Long
    ) : SessionState

    data class SessionExpired(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String
    ) : SessionState

    data class SessionRevoked(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String
    ) : SessionState

    data class AccountRestricted(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String,
        val retryAfterSeconds: Int,
        val untilEpochMs: Long
    ) : SessionState

    data class ReauthenticationRequired(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String
    ) : SessionState

    data class SecureStorageError(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val reason: String
    ) : SessionState
}

sealed interface SessionEvent {
    data object MarkInitializing : SessionEvent
    data object SignedOut : SessionEvent

    data class AuthStarted(
        val providerId: DiaryProviderId,
        val detail: String = ""
    ) : SessionEvent

    data class AuthCancelledOrFailed(
        val restoreState: SessionState?
    ) : SessionEvent

    data class Authenticated(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val verifiedAtMs: Long = System.currentTimeMillis()
    ) : SessionEvent

    data class RefreshStarted(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String
    ) : SessionEvent

    data class ErrorObserved(
        val providerId: DiaryProviderId,
        val accountId: String,
        val displayName: String,
        val error: ClassifiedAuthError,
        val nowMs: Long = System.currentTimeMillis()
    ) : SessionEvent
}

object SessionStateMachine {

    fun reduce(current: SessionState, event: SessionEvent): SessionState = when (event) {
        SessionEvent.MarkInitializing -> SessionState.Initializing
        SessionEvent.SignedOut -> SessionState.Unauthenticated

        is SessionEvent.AuthStarted -> SessionState.Authenticating(event.providerId, event.detail)

        is SessionEvent.AuthCancelledOrFailed ->
            if (current is SessionState.Authenticating) {
                event.restoreState ?: SessionState.Unauthenticated
            } else current

        is SessionEvent.Authenticated -> SessionState.Authenticated(
            providerId = event.providerId,
            accountId = event.accountId,
            displayName = event.displayName,
            verifiedAtMs = event.verifiedAtMs
        )

        is SessionEvent.RefreshStarted -> {
            if (current is SessionState.Unauthenticated || current is SessionState.Authenticating) current
            else SessionState.Refreshing(event.providerId, event.accountId, event.displayName)
        }

        is SessionEvent.ErrorObserved -> {
            if (current is SessionState.Unauthenticated || current is SessionState.Authenticating) {
                current
            } else if (event.error.isSubServiceScoped &&
                event.error.kind != AuthErrorKind.RATE_LIMITED &&
                event.error.kind != AuthErrorKind.ACCOUNT_RESTRICTED
            ) {
                // Hard isolation: CDZ / sub-service errors NEVER terminate or corrupt main session state!
                current
            } else {
                val err = event.error
                when (err.kind) {
                    AuthErrorKind.NETWORK_ERROR -> SessionState.NetworkError(
                        event.providerId, event.accountId, event.displayName, err.message
                    )
                    AuthErrorKind.RATE_LIMITED -> {
                        val waitSec = (err.retryAfterSeconds ?: AuthenticationErrorHandler.DEFAULT_RATE_LIMIT_SECONDS)
                            .coerceAtLeast(AuthenticationErrorHandler.MIN_RATE_LIMIT_SECONDS)
                        SessionState.RateLimited(
                            event.providerId, event.accountId, event.displayName, err.message,
                            retryAfterSeconds = waitSec,
                            untilEpochMs = event.nowMs + waitSec * 1000L
                        )
                    }
                    AuthErrorKind.ACCOUNT_RESTRICTED -> {
                        val waitSec = (err.retryAfterSeconds ?: AuthenticationErrorHandler.DEFAULT_ACCOUNT_RESTRICTION_SECONDS)
                            .coerceAtLeast(AuthenticationErrorHandler.MIN_RATE_LIMIT_SECONDS)
                        SessionState.AccountRestricted(
                            event.providerId, event.accountId, event.displayName, err.message,
                            retryAfterSeconds = waitSec,
                            untilEpochMs = event.nowMs + waitSec * 1000L
                        )
                    }
                    AuthErrorKind.STORAGE_ERROR -> SessionState.SecureStorageError(
                        event.providerId, event.accountId, event.displayName, err.message
                    )
                    AuthErrorKind.SESSION_REVOKED -> SessionState.SessionRevoked(
                        event.providerId, event.accountId, event.displayName, err.message
                    )
                    AuthErrorKind.ACCESS_TOKEN_EXPIRED,
                    AuthErrorKind.REFRESH_TOKEN_EXPIRED -> SessionState.SessionExpired(
                        event.providerId, event.accountId, event.displayName, err.message
                    )
                    AuthErrorKind.PERMISSION_DENIED -> SessionState.TemporarilyUnavailable(
                        event.providerId, event.accountId, event.displayName, err.message
                    )
                    AuthErrorKind.SERVER_ERROR,
                    AuthErrorKind.AUTH_ERROR -> SessionState.TemporarilyUnavailable(
                        event.providerId, event.accountId, event.displayName, err.message
                    )
                }
            }
        }
    }

    /** Projects the 13-state model cleanly onto existing [DiarySessionState] for UI compatibility. */
    fun toLegacyDiarySessionState(state: SessionState): DiarySessionState = when (state) {
        SessionState.Initializing -> DiarySessionState.Initializing
        SessionState.Unauthenticated -> DiarySessionState.Unauthenticated
        is SessionState.Authenticating -> DiarySessionState.Authenticating(state.providerId, state.detail)
        is SessionState.Authenticated -> DiarySessionState.Authenticated(
            state.providerId, state.accountId, state.displayName, state.verifiedAtMs
        )
        is SessionState.Refreshing -> DiarySessionState.RefreshingSession(
            state.providerId, state.accountId, state.displayName
        )
        is SessionState.TemporarilyUnavailable -> DiarySessionState.TemporarilyUnavailable(
            state.providerId, state.accountId, state.displayName, state.reason
        )
        is SessionState.NetworkError -> DiarySessionState.TemporarilyUnavailable(
            state.providerId, state.accountId, state.displayName, state.reason, isOffline = true
        )
        is SessionState.RateLimited -> DiarySessionState.TemporarilyUnavailable(
            state.providerId, state.accountId, state.displayName, state.reason, isRateLimited = true
        )
        is SessionState.AccountRestricted -> DiarySessionState.TemporarilyUnavailable(
            state.providerId, state.accountId, state.displayName, state.reason, isRateLimited = true
        )
        is SessionState.SecureStorageError -> DiarySessionState.TemporarilyUnavailable(
            state.providerId, state.accountId, state.displayName, state.reason
        )
        is SessionState.SessionExpired -> DiarySessionState.ReauthenticationRequired(
            state.providerId, state.accountId, state.displayName, state.reason
        )
        is SessionState.SessionRevoked -> DiarySessionState.ReauthenticationRequired(
            state.providerId, state.accountId, state.displayName, state.reason
        )
        is SessionState.ReauthenticationRequired -> DiarySessionState.ReauthenticationRequired(
            state.providerId, state.accountId, state.displayName, state.reason
        )
    }
}
