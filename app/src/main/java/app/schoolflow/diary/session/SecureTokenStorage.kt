package app.schoolflow.diary.session

import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryTokenLoadResult
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.MeshCookieRefresh

/**
 * Safe facade over [DiaryTokenStorage] (Android Keystore AES-256-GCM dual-slot vault).
 *
 * Key safety fixes in 2.4.8 Alpha:
 * - On confirmed terminal revocation, clears BOTH refresh tokens AND refreshable session cookies
 *   (`aupd_token`, `Ltpatoken2`, `session-cookie`) so stale cookies never trigger retry loops.
 * - Reports storage/Keystore errors explicitly as [DiaryTokenLoadResult.StorageError] without
 *   wiping encrypted slots or silently signing out.
 * - Records redacted storage events into [SessionDiagnostics].
 */
class SecureTokenStorage(
    private val delegate: DiaryTokenStorage
) {
    fun load(accountId: String): DiaryTokenLoadResult = runCatching {
        delegate.loadTokensResult(accountId)
    }.getOrElse { err ->
        SessionDiagnostics.record(
            category = SessionDiagnosticCategory.STORAGE_ERROR,
            code = "LOAD_EXCEPTION",
            detail = err::class.simpleName.orEmpty(),
            accountId = accountId
        )
        DiaryTokenLoadResult.StorageError(
            "Защищённое хранилище Android временно недоступно. Повторите попытку позже."
        )
    }

    fun saveAtomic(
        accountId: String,
        tokens: DiaryOAuthTokens,
        expectedMinVersion: Long = -1L,
        allowVersionReset: Boolean = false
    ): DiaryOAuthTokens? = runCatching {
        delegate.saveTokensAtomic(
            accountId = accountId,
            tokens = tokens,
            expectedMinVersion = expectedMinVersion,
            allowVersionReset = allowVersionReset
        )
    }.getOrElse { err ->
        SessionDiagnostics.record(
            category = SessionDiagnosticCategory.STORAGE_ERROR,
            code = "SAVE_EXCEPTION",
            detail = err::class.simpleName.orEmpty(),
            accountId = accountId
        )
        null
    }

    /**
     * Clears refresh tokens AND refresh-capable cookies on confirmed terminal revocation,
     * while leaving all offline Room school data untouched.
     */
    fun revokeRefreshCredentials(accountId: String, current: DiaryOAuthTokens) {
        val cleanedJar = MeshCookieRefresh.parseJar(current.authCookiesJson)
            .filterKeys { key -> key !in REFRESH_COOKIE_KEYS }
        val sanitized = current.copy(
            refreshToken = "",
            meshRefreshToken = "",
            mosRefreshToken = "",
            authCookiesJson = if (cleanedJar.isEmpty()) "" else MeshCookieRefresh.jarToJson(cleanedJar)
        )
        saveAtomic(
            accountId = accountId,
            tokens = sanitized,
            expectedMinVersion = current.tokenVersion,
            allowVersionReset = false
        )
        SessionDiagnostics.record(
            category = SessionDiagnosticCategory.SESSION_END,
            code = "REVOKED_CREDENTIALS_CLEARED",
            accountId = accountId
        )
    }

    fun wipeAccount(accountId: String) {
        runCatching { delegate.removeTokens(accountId) }
        SessionDiagnostics.record(
            category = SessionDiagnosticCategory.SESSION_END,
            code = "ACCOUNT_WIPED",
            accountId = accountId
        )
    }

    companion object {
        private val REFRESH_COOKIE_KEYS = setOf(
            "aupd_token",
            "Ltpatoken2",
            "session-cookie",
            "Session-Id-External",
            "Session-Eom-Profile"
        )
    }
}
