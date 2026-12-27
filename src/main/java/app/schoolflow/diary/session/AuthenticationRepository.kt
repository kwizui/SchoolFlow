package app.schoolflow.diary.session

import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryTokenLoadResult

/**
 * Repository boundary abstracting secure credential access and session state observations.
 * Decouples UI / domain logic from Keystore encryption and network providers.
 */
class AuthenticationRepository(
    val tokenStorage: SecureTokenStorage,
    val requestCoordinator: RequestCoordinator = RequestCoordinator.shared
) {
    fun loadTokens(accountId: String): DiaryTokenLoadResult = tokenStorage.load(accountId)

    fun saveTokensAtomic(
        accountId: String,
        tokens: DiaryOAuthTokens,
        expectedMinVersion: Long = -1L,
        allowVersionReset: Boolean = false
    ): DiaryOAuthTokens? = tokenStorage.saveAtomic(accountId, tokens, expectedMinVersion, allowVersionReset)

    fun revokeRefreshCredentials(accountId: String, current: DiaryOAuthTokens) {
        tokenStorage.revokeRefreshCredentials(accountId, current)
    }

    fun wipeAccount(accountId: String) {
        tokenStorage.wipeAccount(accountId)
    }
}
