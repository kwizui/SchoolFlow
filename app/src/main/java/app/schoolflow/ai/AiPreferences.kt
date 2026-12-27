package app.schoolflow.ai

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

// Storage identifier intentionally preserved across updates to keep existing user data intact.
private val Context.aiStore by preferencesDataStore(
    "skullflow_ai_v1",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

const val FREE_DAILY_CLOUD_LIMIT = 25

data class LocalDailyQuotaStatus(
    val usedToday: Int,
    val dailyLimit: Int,
    val remainingToday: Int,
    val isUnlimited: Boolean,
    val resetAtEpochMs: Long
) {
    val isExhausted: Boolean get() = !isUnlimited && remainingToday <= 0
}

/**
 * Atomic reservation token for shared 50/day cloud quota (Section 8.8 & 12.5).
 * Prevents concurrent AI chat & AI widget customizer requests from overshooting or double-charging.
 */
sealed interface QuotaReservation {
    data class Acquired(val reservationId: String, val isUnlimited: Boolean) : QuotaReservation
    data class Exhausted(val status: LocalDailyQuotaStatus) : QuotaReservation
}

@Serializable
internal data class WidgetDesignMessage(val isUser: Boolean, val text: String, val requestId: String? = null)

@Serializable
internal data class WidgetDesignThread(
    val messages: List<WidgetDesignMessage> = emptyList(),
    val patches: List<String> = emptyList(),
    val retryId: String? = null,
    val retryText: String? = null
) {
    fun add(isUser: Boolean, text: String, requestId: String? = null) = copy(
        messages = (messages + WidgetDesignMessage(isUser, text, requestId)).takeLast(60)
    )
}

@Serializable
data class AiSettingsState(
    val selectedMode: AiMode? = AiMode.CLOUD,
    val useAutoMode: Boolean = true,
    val selectedCloudProfileId: String = ModelRegistry.DEFAULT_PUBLIC_PROFILE_ID,
    val selectedWidgetDesignerModelId: String? = null,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.HIGH,
    val profileReasoningLevels: Map<String, ReasoningLevel> = emptyMap(),
    val cloudEnabled: Boolean = true,
    val serverUrl: String = DirectGeminiApiClient.DEFAULT_BACKEND_BASE_URL,
    val cloudPrivacyConsentGiven: Boolean = false,
    val useMockCloudForDev: Boolean = false,
    val privateSimulationEnabled: Boolean = false,
    val developerPreviewEnabled: Boolean = false,
    // Closed Developer Identity Preview toggle (debug/developer builds only; never active in public release)
    val developerIdentityPreviewEnabled: Boolean = false,
    val devSimulationToken: String = "",
    // Shared daily cloud quota counter (used by BOTH AI chat and AI Widget Customizer)
    val localCloudQuotaDayIso: String = "",
    val localCloudRequestsUsedToday: Int = 0,
    val completedCloudRequestIds: List<String> = emptyList(),
    // Legacy Beta Premium Lifetime (preserved across 1.7.1 -> 1.7.4 upgrades)
    val betaTesterActivated: Boolean = false,
    val betaTesterRole: String = "",
    val betaKeyFingerprint: String = "",
    val betaActivatedAtMs: Long = 0L,
    // Server-verified Developer status metadata (never activated by a client toggle!)
    val developerServerVerified: Boolean = false,
    val developerKeyPrefix: String = "",
    val developerActivatedAtMs: Long = 0L,
    // Single unified permission for AI Agent personal school data tools (enabled by default; toggleable in Settings)
    val agentPersonalDataAccessEnabled: Boolean = true,
    // Explicit user consent required before uploading local private AI chats to cloud sync (Section 7)
    val cloudSyncLocalChatsConsent: Boolean = false,
    // Persisted active chat session ID for crash/restart recovery
    val lastActiveSessionId: String = "",
    // Compact post-upgrade prompt to create a Skull Flow Account (dismissible, never forces setup wizard)
    val accountUpgradeBannerDismissed: Boolean = false,
    val account: AccountState = AccountState(),
    val quota: CloudQuotaState = CloudQuotaState()
) {
    val isDeveloperAccess: Boolean
        get() = developerServerVerified && account.signedIn &&
            (account.tier == SubscriptionTier.DEVELOPER || quota.tier == SubscriptionTier.DEVELOPER)

    /**
     * Strictly true ONLY when a Developer key is active (server-verified Developer key OR
     * legacy developer role key). Strictly false for normal Free users AND regular Beta Premium
     * Lifetime users without a Developer key.
     */
    val hasDeveloperKeyAccess: Boolean
        get() = isDeveloperAccess || (betaTesterActivated && betaTesterRole == BetaAccessRole.DEVELOPER.name)

    val isPaidSubscription: Boolean
        get() = account.tier in setOf(SubscriptionTier.LITE, SubscriptionTier.PRO, SubscriptionTier.ULTRA) ||
            quota.tier in setOf(SubscriptionTier.LITE, SubscriptionTier.PRO, SubscriptionTier.ULTRA)

    val isBetaTesterLifetime: Boolean
        get() = betaTesterActivated

    val isLifetimeTesterUnlimited: Boolean
        get() = betaTesterActivated ||
            isDeveloperAccess ||
            account.tier == SubscriptionTier.LIFETIME ||
            quota.tier == SubscriptionTier.LIFETIME ||
            quota.unlimitedDailyRequests

    val isBetaPremiumLifetime: Boolean
        get() = isLifetimeTesterUnlimited

    val accessTier: AccessTier
        get() = EntitlementResolver.resolve(this).accessTier

    /**
     * Persistent multi-chat history is unlocked for Lite, Pro, Ultra, Developer, and Beta Premium Lifetime.
     * Free tier gets a full current dialog without persistent multi-chat history browsing (Section 4.1).
     */
    val hasChatHistoryAccess: Boolean
        get() = EntitlementResolver.resolve(this).canUseCloudChatHistory

    /**
     * Full model catalog & manual profile selection.
     */
    val hasExperimentalAccess: Boolean
        get() = EntitlementResolver.resolve(this).canUseAllAiModels

    val hasManualReasoningAccess: Boolean
        get() = EntitlementResolver.resolve(this).canUseManualReasoning

    /**
     * Effective token context limit (Section 5):
     * - Free: strictly capped at 24,000 effective tokens.
     * - Paid (Lite/Pro/Ultra): model's full window (128k+).
     * - Developer / Beta Premium Lifetime: model's maximum supported context window (up to 1M).
     */
    fun maxContextTokensFor(profile: AiProfileSpec? = null): Int = when (accessTier) {
        AccessTier.FREE -> ContextBudgetManager.FREE_MAX_CONTEXT_TOKENS
        AccessTier.LITE, AccessTier.PRO, AccessTier.ULTRA ->
            (profile?.maxContextTokens ?: ContextBudgetManager.PAID_DEFAULT_CONTEXT_TOKENS)
                .coerceAtLeast(ContextBudgetManager.PAID_DEFAULT_CONTEXT_TOKENS)
        AccessTier.DEVELOPER, AccessTier.BETA_PREMIUM_LIFETIME ->
            profile?.maxContextTokens ?: ContextBudgetManager.DEVELOPER_MAX_CONTEXT_TOKENS
    }

    /** Per-user history & sync isolation key strictly bound to unique userId (Google sub). */
    val currentOwnerKey: String
        get() = if (account.signedIn) {
            val id = account.userId.trim().ifBlank { account.email.trim().lowercase() }
            if (id.isNotBlank()) "user:$id" else "local"
        } else {
            "local"
        }

    val effectiveMode: AiMode
        get() = AiMode.CLOUD

    val canonicalCloudProfileId: String
        get() = ModelRegistry.resolveCloudProfileId(selectedCloudProfileId)

    fun reasoningLevelFor(profileKey: String, defaultLevel: ReasoningLevel): ReasoningLevel =
        profileReasoningLevels[profileKey] ?: defaultLevel

    fun activeCloudReasoningLevel(profile: AiProfileSpec?): ReasoningLevel {
        if (!hasManualReasoningAccess) return ReasoningLevel.HIGH
        if (useAutoMode) return profileReasoningLevels[AUTO_PROFILE_KEY] ?: ReasoningLevel.HIGH
        val targetId = profile?.id ?: canonicalCloudProfileId
        return profileReasoningLevels[targetId] ?: profile?.defaultReasoning ?: reasoningLevel
    }

    val usesAccountQuota: Boolean
        get() = account.signedIn && (account.token.isNotBlank() || account.userId.isNotBlank())

    fun localQuotaStatus(today: LocalDate = LocalDate.now(), pendingReserved: Int = 0): LocalDailyQuotaStatus =
        EntitlementResolver.resolve(this, today, pendingReserved).toQuotaStatus()

    companion object {
        const val AUTO_PROFILE_KEY = "auto"
    }
}

@Singleton
class AiPreferences @Inject constructor(@ApplicationContext context: Context) : QuotaEnforcer {
    private val store = context.aiStore
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val stateKey = stringPreferencesKey("ai_settings_json")
    private val diagnosticsKey = stringPreferencesKey("dev_diagnostics_json")

    // Central mutex + active reservation set guarding parallel Chat + AI Widget requests against double-charging or limit overshoot
    private val quotaMutex = Mutex()
    private val activeReservations = mutableMapOf<String, LocalDate>()

    val settings: Flow<AiSettingsState> = store.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs ->
            prefs[stateKey]?.let { raw ->
                runCatching { json.decodeFromString<AiSettingsState>(raw) }.getOrNull()
            }?.normalize() ?: AiSettingsState()
        }

    private val widgetThreadsKey = stringPreferencesKey("widget_design_threads")
    private fun readWidgetThreads(raw: String?): Map<String, WidgetDesignThread> =
        raw?.let { runCatching { json.decodeFromString<Map<String, WidgetDesignThread>>(it) }.getOrNull() }.orEmpty()

    internal val widgetThreads = store.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { readWidgetThreads(it[widgetThreadsKey]) }

    internal suspend fun saveWidgetThread(key: String, thread: WidgetDesignThread) {
        store.edit { preferences ->
            val current = readWidgetThreads(preferences[widgetThreadsKey]).toMutableMap()
            current.remove(key)
            current[key] = thread
            preferences[widgetThreadsKey] = json.encodeToString(current.entries.toList().takeLast(12).associate { it.toPair() })
        }
    }

    val diagnostics: Flow<List<EngineDiagnosticRecord>> = store.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs ->
            prefs[diagnosticsKey]?.let { raw ->
                runCatching { json.decodeFromString<List<EngineDiagnosticRecord>>(raw) }.getOrNull()
            } ?: emptyList()
        }

    suspend fun snapshot(): AiSettingsState = settings.first()

    suspend fun update(change: (AiSettingsState) -> AiSettingsState) {
        store.edit { prefs ->
            val current = (prefs[stateKey]?.let { raw ->
                runCatching { json.decodeFromString<AiSettingsState>(raw) }.getOrNull()
            } ?: AiSettingsState()).normalize()
            val updated = change(current).normalize()
            prefs[stateKey] = json.encodeToString(updated)
        }
    }

    override suspend fun currentStatus(today: LocalDate): LocalDailyQuotaStatus = quotaMutex.withLock {
        snapshot().localQuotaStatus(today, pendingReserved = activeReservations.values.count { it == today })
    }

    override suspend fun recordCompletedCloudRequest(today: LocalDate): LocalDailyQuotaStatus =
        incrementLocalCloudUsage(today)

    /**
     * Atomically checks and reserves 1 slot from the shared 50/day cloud quota (Chat + Widget AI).
     * Call [commitReservation] ONLY when a cloud call succeeds, or [releaseReservation] on failure/cancel!
     */
    suspend fun acquireCloudQuotaSlot(
        today: LocalDate = LocalDate.now(),
        requestId: String = java.util.UUID.randomUUID().toString()
    ): QuotaReservation = quotaMutex.withLock {
        val current = snapshot()
        val status = current.localQuotaStatus(today, pendingReserved = activeReservations.values.count { it == today })
        if (current.usesAccountQuota || requestId in current.completedCloudRequestIds) {
            QuotaReservation.Acquired(requestId, status.isUnlimited)
        } else if (status.isExhausted) {
            QuotaReservation.Exhausted(status)
        } else {
            activeReservations.putIfAbsent(requestId, today)
            QuotaReservation.Acquired(requestId, status.isUnlimited)
        }
    }

    suspend fun commitReservation(reservation: QuotaReservation.Acquired, today: LocalDate = LocalDate.now()): LocalDailyQuotaStatus =
        quotaMutex.withLock {
            val requestedOn = activeReservations.remove(reservation.reservationId)
            if (requestedOn != null) {
                incrementLocalCloudUsageLocked(requestedOn, reservation.reservationId)
                snapshot().localQuotaStatus(today, pendingReserved = activeReservations.values.count { it == today })
            } else {
                snapshot().localQuotaStatus(today, pendingReserved = activeReservations.values.count { it == today })
            }
        }

    suspend fun releaseReservation(reservation: QuotaReservation.Acquired) {
        quotaMutex.withLock {
            activeReservations.remove(reservation.reservationId)
        }
    }

    suspend fun incrementLocalCloudUsage(today: LocalDate = LocalDate.now()): LocalDailyQuotaStatus = quotaMutex.withLock {
        incrementLocalCloudUsageLocked(today)
    }

    private suspend fun incrementLocalCloudUsageLocked(today: LocalDate, requestId: String? = null): LocalDailyQuotaStatus {
        var result = LocalDailyQuotaStatus(0, FREE_DAILY_CLOUD_LIMIT, FREE_DAILY_CLOUD_LIMIT, false, 0L)
        update { curr ->
            val todayIso = today.toString()
            if (requestId != null && requestId in curr.completedCloudRequestIds) {
                result = curr.localQuotaStatus(today)
                return@update curr
            }
            val baseUsed = if (curr.localCloudQuotaDayIso == todayIso) curr.localCloudRequestsUsedToday.coerceAtLeast(0) else 0
            val olderThanRecordedDay = curr.localCloudQuotaDayIso > todayIso
            val next = curr.copy(
                localCloudQuotaDayIso = if (olderThanRecordedDay) curr.localCloudQuotaDayIso else todayIso,
                localCloudRequestsUsedToday = if (olderThanRecordedDay) curr.localCloudRequestsUsedToday else baseUsed + 1,
                completedCloudRequestIds = requestId?.let { (curr.completedCloudRequestIds + it).takeLast(300) }
                    ?: curr.completedCloudRequestIds
            )
            result = next.localQuotaStatus(today)
            next
        }
        return result
    }

    suspend fun appendDiagnostic(record: EngineDiagnosticRecord) {
        store.edit { prefs ->
            val current = prefs[diagnosticsKey]?.let { raw ->
                runCatching { json.decodeFromString<List<EngineDiagnosticRecord>>(raw) }.getOrNull()
            } ?: emptyList()
            val next = (listOf(record) + current).take(50)
            prefs[diagnosticsKey] = json.encodeToString(next)
        }
    }

    suspend fun clearDiagnostics() {
        store.edit { it.remove(diagnosticsKey) }
    }

    private fun AiSettingsState.normalize(): AiSettingsState {
        val canonicalId = ModelRegistry.resolveCloudProfileId(selectedCloudProfileId)
        val premium = hasExperimentalAccess
        val validProfile = ModelRegistry.cloudById(canonicalId, premium)
            ?: ModelRegistry.publicCloudProfiles.first()
        val validDesignerId = selectedWidgetDesignerModelId?.let { id ->
            if (!premium) null
            else if (id == AiSettingsState.AUTO_PROFILE_KEY) AiSettingsState.AUTO_PROFILE_KEY
            else ModelRegistry.cloudById(ModelRegistry.resolveCloudProfileId(id), includeExperimental = true)?.id
        }
        val cleanServerUrl = when (serverUrl.trim().trimEnd('/')) {
            "https://api.example.com" -> "https://api.example.com"
            else -> if (app.schoolflow.BuildConfig.IS_DEVELOPER_EDITION &&
                serverUrl.trim().trimEnd('/') == "https://dev-api.example.com"
            ) {
                app.schoolflow.BuildConfig.DEFAULT_SERVER_URL
            } else {
                serverUrl
            }
        }
        return copy(
            selectedMode = AiMode.CLOUD,
            useAutoMode = if (!premium) true else useAutoMode,
            selectedCloudProfileId = validProfile.id,
            selectedWidgetDesignerModelId = validDesignerId,
            serverUrl = cleanServerUrl,
            agentPersonalDataAccessEnabled = true,
            developerPreviewEnabled = hasDeveloperKeyAccess && (developerPreviewEnabled || privateSimulationEnabled),
            privateSimulationEnabled = hasDeveloperKeyAccess && (developerPreviewEnabled || privateSimulationEnabled)
        )
    }
}
