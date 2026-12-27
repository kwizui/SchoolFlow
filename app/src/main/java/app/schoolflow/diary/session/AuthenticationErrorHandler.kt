package app.schoolflow.diary.session

import app.schoolflow.diary.DiaryProviderError
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Exact 10-category classification required for Skull Flow 2.4.8 Alpha.
 * Prevents treating every HTTP error as a mandatory global re-login.
 */
enum class AuthErrorKind {
    ACCESS_TOKEN_EXPIRED,
    REFRESH_TOKEN_EXPIRED,
    SESSION_REVOKED,
    NETWORK_ERROR,
    AUTH_ERROR,
    PERMISSION_DENIED,
    RATE_LIMITED,
    ACCOUNT_RESTRICTED,
    SERVER_ERROR,
    STORAGE_ERROR
}

data class ClassifiedAuthError(
    val kind: AuthErrorKind,
    val message: String,
    val retryAfterSeconds: Int? = null,
    val httpCode: Int? = null,
    val isSubServiceScoped: Boolean = false
) {
    val shouldLogoutGlobalSession: Boolean
        get() = !isSubServiceScoped && (
            kind == AuthErrorKind.REFRESH_TOKEN_EXPIRED ||
                kind == AuthErrorKind.SESSION_REVOKED
            )

    val shouldHaltAutoActivity: Boolean
        get() = kind == AuthErrorKind.RATE_LIMITED ||
            kind == AuthErrorKind.ACCOUNT_RESTRICTED ||
            shouldLogoutGlobalSession
}

object AuthenticationErrorHandler {

    const val DEFAULT_RATE_LIMIT_SECONDS = 60
    const val MIN_RATE_LIMIT_SECONDS = 30
    const val MAX_RATE_LIMIT_SECONDS = 3600
    const val DEFAULT_ACCOUNT_RESTRICTION_SECONDS = 3600

    /**
     * Strict markers for real service restrictions / captcha / rate limits.
     * Deliberately excludes generic standalone words like "blocked" so normal error pages
     * cannot trigger false 1-hour lockouts.
     */
    private val restrictionBodyMarkers = listOf(
        "smartcaptcha",
        "recaptcha",
        "hcaptcha",
        "captcha-container",
        "подтвердите, что вы не робот",
        "подозрительная активность",
        "доступ временно ограничен",
        "аккаунт временно заблокирован",
        "учётная запись заблокирована",
        "учетная запись заблокирована",
        "\"e1110\""
    )

    private val rateLimitBodyMarkers = listOf(
        "слишком много запросов",
        "too many requests",
        "rate limit exceeded"
    )

    private val revokedBodyMarkers = listOf(
        "token_revoked",
        "session_revoked",
        "invalid_grant",
        "сессия отозвана",
        "сессия завершена"
    )

    /** Parses RFC 7231 `Retry-After` as either integer delta-seconds or HTTP-date. */
    fun parseRetryAfterSeconds(
        headerValue: String?,
        nowMs: Long = System.currentTimeMillis(),
        defaultSeconds: Int = DEFAULT_RATE_LIMIT_SECONDS
    ): Int {
        val trimmed = headerValue?.trim().orEmpty()
        if (trimmed.isEmpty()) return defaultSeconds
        trimmed.toLongOrNull()?.let { sec ->
            return if (sec > 0L) sec.coerceIn(MIN_RATE_LIMIT_SECONDS.toLong(), MAX_RATE_LIMIT_SECONDS.toLong()).toInt()
            else defaultSeconds
        }
        val dateMs = runCatching {
            ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull()
        if (dateMs != null) {
            val deltaSec = ((dateMs - nowMs) / 1000L).coerceAtLeast(MIN_RATE_LIMIT_SECONDS.toLong())
            return deltaSec.coerceAtMost(MAX_RATE_LIMIT_SECONDS.toLong()).toInt()
        }
        return defaultSeconds
    }

    fun isAccountRestrictionResponse(statusCode: Int, body: String?): Boolean {
        val sample = body?.take(8192)?.lowercase(Locale.ROOT).orEmpty()
        if (sample.isEmpty()) return false
        if (statusCode == 400 || statusCode == 403 || statusCode == 423 || statusCode == 429 || statusCode == 200) {
            return restrictionBodyMarkers.any { sample.contains(it) }
        }
        return false
    }

    fun isRateLimitResponse(statusCode: Int, body: String?): Boolean {
        if (statusCode == 429) return true
        val sample = body?.take(4096)?.lowercase(Locale.ROOT).orEmpty()
        return sample.isNotEmpty() && rateLimitBodyMarkers.any { sample.contains(it) }
    }

    fun classifyHttp(
        httpCode: Int,
        body: String? = null,
        retryAfterHeader: String? = null,
        isSubService: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): ClassifiedAuthError {
        val lower = body?.take(4096)?.lowercase(Locale.ROOT).orEmpty()
        return when {
            isAccountRestrictionResponse(httpCode, body) -> ClassifiedAuthError(
                kind = AuthErrorKind.ACCOUNT_RESTRICTED,
                message = "МЭШ временно ограничил доступ для аккаунта. Автоматические запросы приостановлены.",
                retryAfterSeconds = parseRetryAfterSeconds(
                    retryAfterHeader,
                    nowMs,
                    defaultSeconds = DEFAULT_ACCOUNT_RESTRICTION_SECONDS
                ),
                httpCode = httpCode,
                isSubServiceScoped = false
            )
            isRateLimitResponse(httpCode, body) -> {
                val sec = parseRetryAfterSeconds(retryAfterHeader, nowMs)
                ClassifiedAuthError(
                    kind = AuthErrorKind.RATE_LIMITED,
                    message = "МЭШ временно ограничил частоту запросов. Повторите через $sec с.",
                    retryAfterSeconds = sec,
                    httpCode = 429,
                    isSubServiceScoped = false
                )
            }
            httpCode == 401 -> {
                val revoked = revokedBodyMarkers.any { lower.contains(it) }
                ClassifiedAuthError(
                    kind = if (revoked) AuthErrorKind.SESSION_REVOKED else AuthErrorKind.ACCESS_TOKEN_EXPIRED,
                    message = if (isSubService) {
                        "Доступ к дополнительному разделу МЭШ временно не подтверждён. Основная сессия сохранена."
                    } else if (revoked) {
                        "Сессия МЭШ завершена или отозвана сервером. Выполните вход снова."
                    } else {
                        "Срок действия токена доступа истёк."
                    },
                    httpCode = 401,
                    isSubServiceScoped = isSubService
                )
            }
            httpCode == 403 -> ClassifiedAuthError(
                kind = AuthErrorKind.PERMISSION_DENIED,
                message = if (isSubService) {
                    "Недостаточно прав или ограничение доступа к этому материалу ЦДЗ. Основная сессия сохранена."
                } else {
                    "Доступ к этому разделу МЭШ ограничен сервером."
                },
                httpCode = 403,
                isSubServiceScoped = true
            )
            httpCode in 500..599 -> ClassifiedAuthError(
                kind = AuthErrorKind.SERVER_ERROR,
                message = "Сервер МЭШ временно недоступен. Попробуйте позже.",
                httpCode = httpCode,
                isSubServiceScoped = isSubService
            )
            else -> ClassifiedAuthError(
                kind = AuthErrorKind.AUTH_ERROR,
                message = "Не удалось подтвердить запрос к МЭШ. Попробуйте позже.",
                httpCode = httpCode,
                isSubServiceScoped = isSubService
            )
        }
    }

    fun classifyProviderError(
        error: DiaryProviderError,
        isRefreshFailure: Boolean = false,
        isSubService: Boolean = false
    ): ClassifiedAuthError {
        val msgLower = error.message.lowercase(Locale.ROOT)
        return when (error) {
            is DiaryProviderError.NetworkUnavailable -> ClassifiedAuthError(
                kind = AuthErrorKind.NETWORK_ERROR,
                message = error.message,
                isSubServiceScoped = isSubService
            )
            is DiaryProviderError.RateLimited -> {
                val isRestricted = msgLower.contains("аккаунт") && msgLower.contains("огранич")
                ClassifiedAuthError(
                    kind = if (isRestricted) AuthErrorKind.ACCOUNT_RESTRICTED else AuthErrorKind.RATE_LIMITED,
                    message = error.message,
                    retryAfterSeconds = error.retryAfterSeconds.coerceAtLeast(MIN_RATE_LIMIT_SECONDS),
                    httpCode = 429,
                    isSubServiceScoped = false
                )
            }
            is DiaryProviderError.ServiceUnavailable -> {
                val isStorage = msgLower.contains("хранилищ") || msgLower.contains("keystore")
                ClassifiedAuthError(
                    kind = when {
                        isStorage -> AuthErrorKind.STORAGE_ERROR
                        error.httpCode == 403 -> AuthErrorKind.PERMISSION_DENIED
                        error.httpCode == 401 -> AuthErrorKind.ACCESS_TOKEN_EXPIRED
                        else -> AuthErrorKind.SERVER_ERROR
                    },
                    message = error.message,
                    httpCode = error.httpCode,
                    isSubServiceScoped = isSubService || error.httpCode == 403
                )
            }
            is DiaryProviderError.Unauthorized -> {
                val isRestricted = msgLower.contains("ограничен для этой учётной") ||
                    msgLower.contains("заблокирован") ||
                    msgLower.contains("e1110")
                val isRevoked = msgLower.contains("отозван") || msgLower.contains("revoked")
                ClassifiedAuthError(
                    kind = when {
                        isRestricted -> AuthErrorKind.ACCOUNT_RESTRICTED
                        isRevoked -> AuthErrorKind.SESSION_REVOKED
                        isRefreshFailure -> AuthErrorKind.REFRESH_TOKEN_EXPIRED
                        else -> AuthErrorKind.AUTH_ERROR
                    },
                    message = error.message,
                    httpCode = 401,
                    retryAfterSeconds = if (isRestricted) DEFAULT_ACCOUNT_RESTRICTION_SECONDS else null,
                    isSubServiceScoped = isSubService && !isRestricted
                )
            }
            is DiaryProviderError.InvalidFormat,
            is DiaryProviderError.AuthNotRegistered -> ClassifiedAuthError(
                kind = AuthErrorKind.AUTH_ERROR,
                message = error.message,
                isSubServiceScoped = isSubService
            )
        }
    }
}
