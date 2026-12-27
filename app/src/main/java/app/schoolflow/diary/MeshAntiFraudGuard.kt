package app.schoolflow.diary

import android.os.Build
import app.schoolflow.diary.session.AuthenticationErrorHandler
import app.schoolflow.diary.session.RequestCoordinator

/**
 * Guard against false-positive anti-fraud triggers on mos.ru / СУДИР.
 * Delegates rate-limit and account-restriction tracking to [RequestCoordinator.shared]
 * and strict marker matching to [AuthenticationErrorHandler] so every subsystem shares
 * one authoritative backoff deadline (honoring server `Retry-After` seconds & HTTP-dates).
 */
internal object MeshAntiFraudGuard {
    const val DEFAULT_COOKIE_REFRESH_COOLDOWN_MS = 15L * 60L * 1000L
    const val HARD_BLOCK_COOLDOWN_MS = 60L * 60L * 1000L
    const val DEFAULT_RATE_LIMIT_MS = 60L * 1000L
    const val MIN_RATE_LIMIT_MS = 30L * 1000L
    const val MAX_RATE_LIMIT_MS = 3600L * 1000L
    const val ACCEPT_LANGUAGE_RU = "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7"

    val browserUserAgent: String by lazy {
        val release = runCatching { Build.VERSION.RELEASE }.getOrNull()?.takeIf { it.isNotBlank() } ?: "14"
        val model = runCatching { Build.MODEL }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Pixel 8"
        "Mozilla/5.0 (Linux; Android $release; $model) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.200 Mobile Safari/537.36"
    }

    private const val GLOBAL_KEY = "__global__"
    private val cookieRefreshBlockedUntilByAccount = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun isSuspiciousOrBlocked(statusCode: Int, body: String?): Boolean =
        AuthenticationErrorHandler.isRateLimitResponse(statusCode, body) ||
            AuthenticationErrorHandler.isAccountRestrictionResponse(statusCode, body)

    fun isAccountRestricted(statusCode: Int, body: String?): Boolean =
        AuthenticationErrorHandler.isAccountRestrictionResponse(statusCode, body)

    fun canAttemptCookieRefresh(
        nowMs: Long = System.currentTimeMillis(),
        accountId: String? = null,
        host: String = "school.mos.ru"
    ): Boolean {
        val key = accountId?.takeIf { it.isNotBlank() } ?: GLOBAL_KEY
        val blockedUntil = maxOf(
            cookieRefreshBlockedUntilByAccount[key] ?: 0L,
            cookieRefreshBlockedUntilByAccount[GLOBAL_KEY] ?: 0L
        )
        return nowMs >= blockedUntil && !isRateLimited(nowMs, host = host, accountId = accountId)
    }

    fun recordCookieRefreshFailure(
        nowMs: Long = System.currentTimeMillis(),
        hardBlock: Boolean = false,
        accountId: String? = null
    ) {
        val key = accountId?.takeIf { it.isNotBlank() } ?: GLOBAL_KEY
        val duration = if (hardBlock) HARD_BLOCK_COOLDOWN_MS else DEFAULT_COOKIE_REFRESH_COOLDOWN_MS
        val target = nowMs + duration
        cookieRefreshBlockedUntilByAccount.compute(key) { _, prev ->
            if (prev != null && prev > target) prev else target
        }
    }

    fun recordCookieRefreshSuccess(accountId: String? = null) {
        val key = accountId?.takeIf { it.isNotBlank() } ?: GLOBAL_KEY
        cookieRefreshBlockedUntilByAccount.remove(key)
    }

    fun isRateLimited(
        nowMs: Long = System.currentTimeMillis(),
        host: String = "school.mos.ru",
        accountId: String? = null
    ): Boolean =
        RequestCoordinator.shared.isBackoffActive(host, nowMs, accountId = accountId)

    fun remainingRateLimitSeconds(
        nowMs: Long = System.currentTimeMillis(),
        host: String = "school.mos.ru",
        accountId: String? = null
    ): Int =
        RequestCoordinator.shared.remainingBackoffSeconds(host, nowMs, accountId = accountId)

    fun recordRateLimit(
        retryAfterHeader: String?,
        nowMs: Long = System.currentTimeMillis(),
        host: String = "school.mos.ru",
        accountId: String? = null
    ): Long {
        val backoff = RequestCoordinator.shared.recordRateLimit(host, retryAfterHeader, nowMs, accountId = accountId)
        return backoff.remainingSeconds(nowMs).coerceAtLeast(AuthenticationErrorHandler.MIN_RATE_LIMIT_SECONDS) * 1000L
    }

    fun recordAccountRestriction(
        retryAfterHeader: String?,
        nowMs: Long = System.currentTimeMillis(),
        host: String = "school.mos.ru",
        accountId: String? = null
    ): Long {
        val backoff = RequestCoordinator.shared.recordAccountRestriction(host, retryAfterHeader, nowMs, accountId = accountId)
        recordCookieRefreshFailure(nowMs = nowMs, hardBlock = true, accountId = accountId)
        return backoff.remainingSeconds(nowMs).coerceAtLeast(AuthenticationErrorHandler.MIN_RATE_LIMIT_SECONDS) * 1000L
    }

    internal fun resetForTests() {
        cookieRefreshBlockedUntilByAccount.clear()
        RequestCoordinator.shared.clearRestrictionsForTests()
    }
}
