package app.schoolflow.ai

import kotlinx.serialization.Serializable
import java.time.LocalDate

/**
 * Active access tiers in School Flow 1.7.4 Alpha.
 */
@Serializable
enum class AccessTier(val title: String) {
    FREE("Free"),
    LITE("Lite"),
    PRO("Pro"),
    ULTRA("Ultra"),
    BETA_PREMIUM_LIFETIME("Beta Premium Lifetime"),
    DEVELOPER("Developer")
}

/**
 * Trusted entitlement boundary resolving subscription & server-verified Developer privileges.
 */
interface EntitlementProvider {
    fun currentTier(): AccessTier
    fun hasExperimentalProfiles(): Boolean
    fun hasManualReasoningSelection(): Boolean
    fun hasChatHistory(): Boolean
    fun hasCloudImport(): Boolean
    fun hasUnlimitedInternalDailyQuota(): Boolean
    fun maxContextTokens(): Int
}

/**
 * Shared cloud quota enforcement contract (50/day shared across AI chat and AI widget designer on Free).
 */
interface QuotaEnforcer {
    suspend fun currentStatus(today: LocalDate = LocalDate.now()): LocalDailyQuotaStatus
    suspend fun recordCompletedCloudRequest(today: LocalDate = LocalDate.now()): LocalDailyQuotaStatus
}

/**
 * Gateway contract for server-managed keys and trusted backend verification.
 */
interface RemoteKeyGateway {
    val isServerManaged: Boolean
    fun endpointBaseUrl(): String
}
