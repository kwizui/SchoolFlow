package app.schoolflow.diary.session

import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryTokenUtils

enum class TokenHealth {
    VALID,
    EXPIRING_SOON,
    ACCESS_EXPIRED_CAN_REFRESH,
    ACCESS_EXPIRED_NO_REFRESH,
    MALFORMED
}

data class TokenInspection(
    val health: TokenHealth,
    val expiresAtEpochMs: Long?
)

/**
 * Pure read-only token and session health inspector.
 * Never modifies server-issued expiry times and never attempts to extend invalid/revoked tokens.
 */
object SessionValidator {

    private const val EXPIRING_SOON_WINDOW_MS = 5L * 60L * 1000L

    fun inspect(
        tokens: DiaryOAuthTokens?,
        nowMs: Long = System.currentTimeMillis()
    ): TokenInspection {
        if (tokens == null) {
            return TokenInspection(TokenHealth.MALFORMED, null)
        }
        val clean = DiaryTokenUtils.normalizeRawToken(tokens.accessToken)
        if (clean.length <= 16) {
            return TokenInspection(
                if (tokens.hasRefreshCapability()) TokenHealth.ACCESS_EXPIRED_CAN_REFRESH
                else TokenHealth.MALFORMED,
                null
            )
        }
        val expMs = DiaryTokenUtils.extractExpiryEpochMs(clean)
            ?: tokens.expiresAtEpochMs.takeIf { it > 0L }
        if (tokens.isExpired(nowMs)) {
            return TokenInspection(
                if (tokens.hasRefreshCapability()) TokenHealth.ACCESS_EXPIRED_CAN_REFRESH
                else TokenHealth.ACCESS_EXPIRED_NO_REFRESH,
                expMs
            )
        }
        if (expMs != null && (expMs - nowMs) <= EXPIRING_SOON_WINDOW_MS) {
            return TokenInspection(TokenHealth.EXPIRING_SOON, expMs)
        }
        return TokenInspection(TokenHealth.VALID, expMs)
    }

    fun isAccessTokenStillUsable(
        tokens: DiaryOAuthTokens,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = !tokens.isExpired(nowMs) && DiaryTokenUtils.isTokenValidAndNotExpired(tokens.accessToken, nowMs)
}
