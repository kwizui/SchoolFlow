package app.schoolflow.ai

import java.time.LocalDate
import java.time.ZoneId

/**
 * Single authoritative client-side entitlement model resolved from server-verified account state,
 * verified Developer Key status, active subscription tier, and daily cloud quota.
 *
 * Priority order (matches server `reconcile_entitlements` strictly):
 *   1. Active server-verified Developer Key (unlimited access to ALL features)
 *   2. Active Lifetime / Beta Tester Unlimited license
 *   3. Paid subscription (ULTRA > PRO > LITE) — preserves paid limits & capabilities
 *   4. Free tier — 100 cloud AI requests per UTC day; local/offline features remain unrestricted
 */
data class UserEntitlements(
    val effectiveTier: SubscriptionTier,
    val accessTier: AccessTier,
    val hasVerifiedDeveloperKey: Boolean,
    val hasUnlimitedQuota: Boolean,
    val dailyCloudLimit: Int,
    val usedCloudToday: Int,
    val remainingCloudToday: Int,
    val resetAtEpochMs: Long,
    val canUseScheduleImport: Boolean,
    val canUseHomeworkImport: Boolean,
    val canUseAllAiModels: Boolean,
    val canUseManualReasoning: Boolean,
    val canUseCloudChatHistory: Boolean,
    val canUsePremiumWidgets: Boolean,
    val canUseAdvancedWidgetCustomization: Boolean,
    val maxContextTokens: Int,
    val localFeaturesUnrestricted: Boolean = true
) {
    val isQuotaBlocked: Boolean
        get() = !hasUnlimitedQuota && remainingCloudToday <= 0

    fun toQuotaStatus(): LocalDailyQuotaStatus = LocalDailyQuotaStatus(
        usedToday = usedCloudToday,
        dailyLimit = dailyCloudLimit,
        remainingToday = remainingCloudToday,
        isUnlimited = hasUnlimitedQuota,
        resetAtEpochMs = resetAtEpochMs
    )
}

object EntitlementResolver {
    const val FREE_DAILY_LIMIT = FREE_DAILY_CLOUD_LIMIT
    const val LITE_DAILY_LIMIT = 80
    const val PRO_DAILY_LIMIT = 250
    const val ULTRA_DAILY_LIMIT = 600

    fun resolve(
        state: AiSettingsState,
        today: LocalDate = LocalDate.now(),
        pendingReserved: Int = 0
    ): UserEntitlements {
        val verifiedDev = state.developerServerVerified &&
            state.account.signedIn &&
            (state.account.tier == SubscriptionTier.DEVELOPER || state.quota.tier == SubscriptionTier.DEVELOPER)

        val legacyDevRole = state.betaTesterActivated && state.betaTesterRole == BetaAccessRole.DEVELOPER.name
        val lifetime = state.betaTesterActivated ||
            state.account.tier == SubscriptionTier.LIFETIME ||
            state.quota.tier == SubscriptionTier.LIFETIME

        val effectiveTier: SubscriptionTier = when {
            verifiedDev -> SubscriptionTier.DEVELOPER
            lifetime -> SubscriptionTier.LIFETIME
            state.account.tier == SubscriptionTier.ULTRA || state.quota.tier == SubscriptionTier.ULTRA -> SubscriptionTier.ULTRA
            state.account.tier == SubscriptionTier.PRO || state.quota.tier == SubscriptionTier.PRO -> SubscriptionTier.PRO
            state.account.tier == SubscriptionTier.LITE || state.quota.tier == SubscriptionTier.LITE -> SubscriptionTier.LITE
            else -> SubscriptionTier.FREE
        }

        val accessTier: AccessTier = when {
            verifiedDev -> AccessTier.DEVELOPER
            lifetime -> AccessTier.BETA_PREMIUM_LIFETIME
            effectiveTier == SubscriptionTier.ULTRA -> AccessTier.ULTRA
            effectiveTier == SubscriptionTier.PRO -> AccessTier.PRO
            effectiveTier == SubscriptionTier.LITE -> AccessTier.LITE
            else -> AccessTier.FREE
        }

        val unlimited = verifiedDev || legacyDevRole || lifetime || state.quota.unlimitedDailyRequests
        val isPaid = effectiveTier in setOf(SubscriptionTier.LITE, SubscriptionTier.PRO, SubscriptionTier.ULTRA)

        val todayIso = today.toString()
        val persistedLocalUsed = if (state.localCloudQuotaDayIso == todayIso) {
            state.localCloudRequestsUsedToday.coerceAtLeast(0)
        } else 0

        val useServerCounters = state.usesAccountQuota &&
            state.quota.tier == effectiveTier &&
            state.quota.resetAtEpochMs > 0L

        val usedToday: Int
        val dailyLimit: Int
        val remainingToday: Int
        val resetEpochMs: Long

        when {
            unlimited -> {
                usedToday = if (useServerCounters) state.quota.usedToday.coerceAtLeast(0) else persistedLocalUsed
                dailyLimit = -1
                remainingToday = -1
                resetEpochMs = state.quota.resetAtEpochMs
            }
            useServerCounters -> {
                usedToday = state.quota.usedToday.coerceAtLeast(0)
                dailyLimit = state.quota.dailyLimit.takeIf { it > 0 } ?: tierLimitFor(effectiveTier)
                remainingToday = state.quota.remainingToday.coerceAtLeast(0)
                resetEpochMs = state.quota.resetAtEpochMs
            }
            else -> {
                usedToday = if (state.usesAccountQuota) 0 else persistedLocalUsed
                val effectiveUsed = usedToday + pendingReserved.coerceAtLeast(0)
                dailyLimit = if (isPaid && state.quota.tier == effectiveTier && state.quota.dailyLimit > 0) {
                    state.quota.dailyLimit
                } else {
                    tierLimitFor(effectiveTier)
                }
                remainingToday = (dailyLimit - effectiveUsed).coerceAtLeast(0)
                resetEpochMs = if (state.usesAccountQuota) {
                    0L
                } else {
                    today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                }
            }
        }

        val hasFullUnlock = verifiedDev || legacyDevRole || lifetime
        val maxContext = when {
            verifiedDev || legacyDevRole -> ContextBudgetManager.DEVELOPER_MAX_CONTEXT_TOKENS
            lifetime -> ContextBudgetManager.DEVELOPER_MAX_CONTEXT_TOKENS
            effectiveTier == SubscriptionTier.ULTRA -> 256_000
            effectiveTier == SubscriptionTier.PRO -> ContextBudgetManager.PAID_DEFAULT_CONTEXT_TOKENS
            effectiveTier == SubscriptionTier.LITE -> 64_000
            else -> ContextBudgetManager.FREE_MAX_CONTEXT_TOKENS
        }

        return UserEntitlements(
            effectiveTier = effectiveTier,
            accessTier = accessTier,
            hasVerifiedDeveloperKey = verifiedDev,
            hasUnlimitedQuota = unlimited,
            dailyCloudLimit = dailyLimit,
            usedCloudToday = usedToday,
            remainingCloudToday = remainingToday,
            resetAtEpochMs = resetEpochMs,
            canUseScheduleImport = true,
            canUseHomeworkImport = true,
            canUseAllAiModels = hasFullUnlock || isPaid || state.quota.experimentalProfiles,
            canUseManualReasoning = hasFullUnlock ||
                effectiveTier in setOf(SubscriptionTier.PRO, SubscriptionTier.ULTRA) ||
                state.quota.allReasoningLevels,
            canUseCloudChatHistory = hasFullUnlock || isPaid,
            canUsePremiumWidgets = hasFullUnlock || isPaid || state.quota.premiumWidgets,
            canUseAdvancedWidgetCustomization = true,
            maxContextTokens = maxContext,
            localFeaturesUnrestricted = true
        )
    }

    fun tierLimitFor(tier: SubscriptionTier): Int = when (tier) {
        SubscriptionTier.FREE -> FREE_DAILY_LIMIT
        SubscriptionTier.LITE -> LITE_DAILY_LIMIT
        SubscriptionTier.PRO -> PRO_DAILY_LIMIT
        SubscriptionTier.ULTRA -> ULTRA_DAILY_LIMIT
        SubscriptionTier.LIFETIME, SubscriptionTier.DEVELOPER -> -1
    }
}

fun AiSettingsState.entitlements(
    today: LocalDate = LocalDate.now(),
    pendingReserved: Int = 0
): UserEntitlements = EntitlementResolver.resolve(this, today, pendingReserved)
