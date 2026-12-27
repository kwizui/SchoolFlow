package app.schoolflow.ai

import app.schoolflow.BuildConfig
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

interface GeminiApiKeySource {
    fun loadConfiguredKeys(): List<String>
    fun projectIdForSlot(slotNumber: Int): String = DEFAULT_PROJECT_ID

    companion object {
        const val DEFAULT_PROJECT_ID = "default-gcp-project"
    }
}

@Singleton
class BuildConfigGeminiKeySource @Inject constructor() : GeminiApiKeySource {
    override fun loadConfiguredKeys(): List<String> = listOf(
        BuildConfig.GEMINI_API_KEY_1,
        BuildConfig.GEMINI_API_KEY_2,
        BuildConfig.GEMINI_API_KEY_3
    ).map { it.trim() }
}

enum class KeyHealthState {
    VALID,
    INVALID_OR_REVOKED,
    UNCONFIGURED
}

/**
 * Shared project-level quota configuration for a single Google Cloud Project.
 * All keys belonging to the same project share this single pool — available quota
 * is NEVER multiplied by the number of keys.
 */
data class ProjectQuotaLimits(
    val rpmLimit: Int = 60,
    val tpmLimit: Int = 1_000_000,
    val rpdLimit: Int = 1_500
)

data class ProjectQuotaSnapshot(
    val projectId: String,
    val rpmUsed: Int,
    val rpmLimit: Int,
    val tpmUsed: Int,
    val tpmLimit: Int,
    val rpdUsed: Int,
    val rpdLimit: Int,
    val cooldownSecondsRemaining: Long
) {
    val isExhausted: Boolean
        get() = cooldownSecondsRemaining > 0L ||
            rpmUsed >= rpmLimit ||
            tpmUsed >= tpmLimit ||
            rpdUsed >= rpdLimit
}

data class KeySlotStatus(
    val slotNumber: Int,
    val projectId: String = GeminiApiKeySource.DEFAULT_PROJECT_ID,
    val configured: Boolean,
    val valid: Boolean,
    val health: KeyHealthState = when {
        !configured -> KeyHealthState.UNCONFIGURED
        valid -> KeyHealthState.VALID
        else -> KeyHealthState.INVALID_OR_REVOKED
    },
    val lastError: String? = null
)

data class KeyManagerSummary(
    val configuredCount: Int,
    val validCount: Int,
    val slots: List<KeySlotStatus>,
    val quotaCooldownSecondsRemaining: Long,
    val projectQuota: ProjectQuotaSnapshot
)

sealed interface KeySelectionResult {
    data class Selected(
        val slotNumber: Int,
        val apiKey: String,
        val projectId: String = GeminiApiKeySource.DEFAULT_PROJECT_ID
    ) : KeySelectionResult

    data class QuotaLimited(
        val retryAfterSeconds: Long,
        val reason: String = "Исчерпана квота проекта Google Cloud. Повторите позже."
    ) : KeySelectionResult

    data class Unavailable(val reason: String) : KeySelectionResult
}

/**
 * Centralized Project-Aware API Key Manager for up to 3 configured Gemini API keys.
 *
 * Compliance & reliability guarantees:
 * - Distributes normal requests across valid configured keys via Round Robin.
 * - Tracks shared project-level RPM, TPM, and RPD quotas per Google Cloud Project —
 *   NEVER multiplies project limits by the number of keys.
 * - On HTTP 429 or exhausted project quota, STOPS all new requests to that project until
 *   recovery; NEVER rotates keys in the same project to bypass provider limits.
 * - On HTTP 401/403 (revoked or invalid key), marks only that key invalid so the client
 *   can cleanly fail over to another valid key within the shared project quota.
 * - Computes bounded Exponential Backoff honoring upstream `Retry-After` headers.
 * - Scrubs every secret key from error messages, diagnostics, and logs.
 */
@Singleton
class GeminiApiKeyManager @Inject constructor(
    keySource: GeminiApiKeySource
) {
    private data class SlotState(
        val slotNumber: Int,
        val projectId: String,
        val rawKey: String,
        @Volatile var invalid: Boolean = false,
        @Volatile var lastError: String? = null
    )

    private data class TokenEvent(val timestampMs: Long, val tokens: Int)

    private class ProjectQuotaBucket(val projectId: String) {
        val requestTimestampsMs = ArrayDeque<Long>()
        val tokenEvents = ArrayDeque<TokenEvent>()
        var rpdDayIso: String = ""
        var rpdUsed: Int = 0
        var blockedUntilMs: Long = 0L

        fun prune(nowMs: Long, todayIso: String) {
            val cutoff = nowMs - 60_000L
            while (requestTimestampsMs.isNotEmpty() && requestTimestampsMs.first() <= cutoff) {
                requestTimestampsMs.removeFirst()
            }
            while (tokenEvents.isNotEmpty() && tokenEvents.first().timestampMs <= cutoff) {
                tokenEvents.removeFirst()
            }
            if (rpdDayIso != todayIso) {
                rpdDayIso = todayIso
                rpdUsed = 0
            }
        }

        fun tpmUsed(): Int = tokenEvents.sumOf { it.tokens }
    }

    private val lock = Any()
    private val slots: List<SlotState> = keySource.loadConfiguredKeys()
        .take(3)
        .mapIndexed { index, raw ->
            val num = index + 1
            SlotState(
                slotNumber = num,
                projectId = keySource.projectIdForSlot(num).ifBlank { GeminiApiKeySource.DEFAULT_PROJECT_ID },
                rawKey = raw.trim()
            )
        }
    private val roundRobinCursor = AtomicInteger(0)
    private val projectBuckets = mutableMapOf<String, ProjectQuotaBucket>()

    @Volatile var projectQuotaLimits: ProjectQuotaLimits = ProjectQuotaLimits()
    @Volatile var baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS
    @Volatile var maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS

    private fun bucketFor(projectId: String): ProjectQuotaBucket =
        projectBuckets.getOrPut(projectId) { ProjectQuotaBucket(projectId) }

    private fun utcDayIso(nowMs: Long): String =
        Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).toLocalDate().toString()

    fun hasConfiguredKeys(): Boolean = synchronized(lock) {
        slots.any { it.rawKey.isNotBlank() && !it.invalid }
    }

    fun hasValidKeyExcluding(excludedSlots: Set<Int>): Boolean = synchronized(lock) {
        slots.any { it.rawKey.isNotBlank() && !it.invalid && it.slotNumber !in excludedSlots }
    }

    fun nextKeyForRequest(
        nowMs: Long = System.currentTimeMillis(),
        excludedSlots: Set<Int> = emptySet()
    ): KeySelectionResult = synchronized(lock) {
        val todayIso = utcDayIso(nowMs)
        val limits = projectQuotaLimits

        // Evaluate shared project quota BEFORE selecting any key — never rotate to bypass project limits!
        val primaryProjectId = slots.firstOrNull { it.rawKey.isNotBlank() }?.projectId
            ?: GeminiApiKeySource.DEFAULT_PROJECT_ID
        val primaryBucket = bucketFor(primaryProjectId)
        primaryBucket.prune(nowMs, todayIso)

        val candidates = slots.filter { it.rawKey.isNotBlank() && !it.invalid && it.slotNumber !in excludedSlots }
        if (candidates.isEmpty()) {
            val anyRaw = slots.any { it.rawKey.isNotBlank() }
            val reason = if (anyRaw) {
                "Все настроенные API-ключи Gemini недействительны или отозваны. Проверьте конфигурацию ключей."
            } else {
                "API-ключи Gemini не настроены в этой сборке."
            }
            return KeySelectionResult.Unavailable(reason)
        }

        // Check project-level cooldown & RPM/TPM/RPD for the candidate's project.
        // Because keys in the same GCP project share a single quota, if the project is limited
        // we stop new requests for that project instead of switching keys inside it.
        val distinctProjects = candidates.map { it.projectId }.distinct()
        var bestRetrySec = Long.MAX_VALUE
        var bestReason = "Исчерпана квота проекта Gemini API."

        val permittedCandidates = candidates.filter { slot ->
            val b = bucketFor(slot.projectId)
            b.prune(nowMs, todayIso)
            val blockReasonAndWait = checkProjectLimit(b, limits, nowMs)
            if (blockReasonAndWait != null) {
                if (blockReasonAndWait.first < bestRetrySec) {
                    bestRetrySec = blockReasonAndWait.first
                    bestReason = blockReasonAndWait.second
                }
                false
            } else {
                true
            }
        }

        if (permittedCandidates.isEmpty()) {
            val wait = if (bestRetrySec == Long.MAX_VALUE) 60L else bestRetrySec.coerceAtLeast(1L)
            return KeySelectionResult.QuotaLimited(wait, bestReason)
        }

        // If all configured slots share one project, primaryBucket already guarded them.
        // Pick among permitted valid keys via Round Robin.
        val idx = Math.floorMod(roundRobinCursor.getAndIncrement(), permittedCandidates.size)
        val picked = permittedCandidates[idx]
        if (distinctProjects.size == 1) {
            primaryBucket.prune(nowMs, todayIso)
        }
        KeySelectionResult.Selected(picked.slotNumber, picked.rawKey, picked.projectId)
    }

    private fun checkProjectLimit(
        bucket: ProjectQuotaBucket,
        limits: ProjectQuotaLimits,
        nowMs: Long
    ): Pair<Long, String>? {
        if (nowMs < bucket.blockedUntilMs) {
            val rem = ((bucket.blockedUntilMs - nowMs + 999L) / 1000L).coerceAtLeast(1L)
            return rem to "Исчерпана квота Gemini API. Новые запросы временно приостановлены до восстановления."
        }
        if (bucket.requestTimestampsMs.size >= limits.rpmLimit) {
            val oldest = bucket.requestTimestampsMs.firstOrNull() ?: nowMs
            val rem = (((oldest + 60_000L) - nowMs + 999L) / 1000L).coerceAtLeast(1L)
            return rem to "Достигнут минутный лимит запросов проекта (RPM: ${bucket.requestTimestampsMs.size}/${limits.rpmLimit})."
        }
        val tpm = bucket.tpmUsed()
        if (tpm >= limits.tpmLimit) {
            val oldest = bucket.tokenEvents.firstOrNull()?.timestampMs ?: nowMs
            val rem = (((oldest + 60_000L) - nowMs + 999L) / 1000L).coerceAtLeast(1L)
            return rem to "Достигнут минутный лимит токенов проекта (TPM: $tpm/${limits.tpmLimit})."
        }
        if (bucket.rpdUsed >= limits.rpdLimit) {
            val tomorrowStartMs = LocalDate.parse(bucket.rpdDayIso)
                .plusDays(1)
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli()
            val rem = ((tomorrowStartMs - nowMs + 999L) / 1000L).coerceAtLeast(60L)
            return rem to "Достигнут суточный лимит запросов проекта (RPD: ${bucket.rpdUsed}/${limits.rpdLimit})."
        }
        return null
    }

    fun recordRequestAttempt(
        slotNumber: Int,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        val projectId = slots.firstOrNull { it.slotNumber == slotNumber }?.projectId
            ?: GeminiApiKeySource.DEFAULT_PROJECT_ID
        val bucket = bucketFor(projectId)
        bucket.prune(nowMs, utcDayIso(nowMs))
        bucket.requestTimestampsMs.addLast(nowMs)
        bucket.rpdUsed += 1
    }

    fun recordTokenUsage(
        slotNumber: Int,
        totalTokens: Int,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        if (totalTokens <= 0) return@synchronized
        val projectId = slots.firstOrNull { it.slotNumber == slotNumber }?.projectId
            ?: GeminiApiKeySource.DEFAULT_PROJECT_ID
        val bucket = bucketFor(projectId)
        bucket.prune(nowMs, utcDayIso(nowMs))
        bucket.tokenEvents.addLast(TokenEvent(nowMs, totalTokens))
    }

    fun recordSuccess(slotNumber: Int) = synchronized(lock) {
        slots.firstOrNull { it.slotNumber == slotNumber }?.let {
            it.invalid = false
            it.lastError = null
        }
    }

    /**
     * Marks a single invalid or revoked key unavailable so the caller may safely
     * fail over to another valid key while continuing to obey the shared project quota.
     */
    fun recordInvalidKey(slotNumber: Int, reason: String) = synchronized(lock) {
        slots.firstOrNull { it.slotNumber == slotNumber }?.let {
            it.invalid = true
            it.lastError = scrubSecrets(reason)
        }
    }

    /**
     * Respects upstream HTTP 429 rate-limit / project quota exhaustion:
     * blocks the ENTIRE project until cooldown elapses and intentionally NEVER
     * rotates to other keys in that project to circumvent provider quotas.
     */
    fun recordQuotaExhausted(
        slotNumber: Int,
        retryAfterSeconds: Long?,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        val slot = slots.firstOrNull { it.slotNumber == slotNumber }
        val projectId = slot?.projectId ?: GeminiApiKeySource.DEFAULT_PROJECT_ID
        val cooldownSec = (retryAfterSeconds ?: 60L).coerceIn(5L, 3600L)
        val bucket = bucketFor(projectId)
        bucket.blockedUntilMs = maxOf(bucket.blockedUntilMs, nowMs + cooldownSec * 1000L)
        slot?.lastError = "HTTP 429 (квота проекта)"
    }

    fun computeBackoffMs(attemptIndex: Int, retryAfterSeconds: Long? = null): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return retryAfterSeconds.coerceIn(1L, MAX_RETRY_AFTER_WAIT_SEC) * 1000L
        }
        val shift = attemptIndex.coerceIn(0, 6)
        return (baseBackoffMs * (1L shl shift)).coerceAtMost(maxBackoffMs)
    }

    fun scrubSecrets(text: String): String {
        var cleaned = text
        slots.forEach { slot ->
            if (slot.rawKey.isNotBlank() && cleaned.contains(slot.rawKey)) {
                cleaned = cleaned.replace(slot.rawKey, "[REDACTED]")
            }
        }
        return cleaned
    }

    fun summary(nowMs: Long = System.currentTimeMillis()): KeyManagerSummary = synchronized(lock) {
        val todayIso = utcDayIso(nowMs)
        val limits = projectQuotaLimits
        val primaryProjectId = slots.firstOrNull { it.rawKey.isNotBlank() }?.projectId
            ?: GeminiApiKeySource.DEFAULT_PROJECT_ID
        val bucket = bucketFor(primaryProjectId)
        bucket.prune(nowMs, todayIso)

        val statuses = slots.map { s ->
            val health = when {
                s.rawKey.isBlank() -> KeyHealthState.UNCONFIGURED
                s.invalid -> KeyHealthState.INVALID_OR_REVOKED
                else -> KeyHealthState.VALID
            }
            KeySlotStatus(
                slotNumber = s.slotNumber,
                projectId = s.projectId,
                configured = s.rawKey.isNotBlank(),
                valid = health == KeyHealthState.VALID,
                health = health,
                lastError = s.lastError
            )
        }
        val cooldownRemaining = if (nowMs < bucket.blockedUntilMs) {
            ((bucket.blockedUntilMs - nowMs + 999L) / 1000L).coerceAtLeast(1L)
        } else 0L
        val snapshot = ProjectQuotaSnapshot(
            projectId = primaryProjectId,
            rpmUsed = bucket.requestTimestampsMs.size,
            rpmLimit = limits.rpmLimit,
            tpmUsed = bucket.tpmUsed(),
            tpmLimit = limits.tpmLimit,
            rpdUsed = bucket.rpdUsed,
            rpdLimit = limits.rpdLimit,
            cooldownSecondsRemaining = cooldownRemaining
        )
        KeyManagerSummary(
            configuredCount = statuses.count { it.configured },
            validCount = statuses.count { it.valid },
            slots = statuses,
            quotaCooldownSecondsRemaining = cooldownRemaining,
            projectQuota = snapshot
        )
    }

    companion object {
        const val DEFAULT_BASE_BACKOFF_MS = 600L
        const val DEFAULT_MAX_BACKOFF_MS = 6_000L
        const val MAX_RETRY_AFTER_WAIT_SEC = 15L
    }
}
