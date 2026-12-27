package app.schoolflow.sync

/**
 * Centralized local-first cache freshness policy for Skull Flow 2.3.9 Alpha.
 * Separates data into four tiers so repeat launches serve persisted Room/DataStore
 * data immediately without redundant full-dataset network reloads while keeping
 * security-critical checks timely and server-authoritative.
 */
object CacheFreshnessPolicy {

    enum class Tier(val ttlMs: Long) {
        /** Subjects, academic calendar metadata, static catalog dictionaries. */
        RARELY_CHANGING(6L * 60L * 60L * 1000L),

        /** Schedule weeks, homework, grades, diary launch background refresh. */
        PERIODIC(20L * 60L * 1000L),

        /** Incremental cloud delta sync cooldown, reconnect checks, message/chat updates. */
        FREQUENT(60L * 1000L),

        /** Auth tokens, entitlements, and developer verification — server-authoritative. */
        SECURITY_CRITICAL(5L * 60L * 1000L)
    }

    const val RARELY_CHANGING_TTL_MS: Long = 6L * 60L * 60L * 1000L
    const val PERIODIC_DIARY_TTL_MS: Long = 20L * 60L * 1000L
    const val PERIODIC_SCHEDULE_WEEK_TTL_MS: Long = 20L * 60L * 1000L
    const val FREQUENT_SYNC_TTL_MS: Long = 60L * 1000L
    const val FREQUENT_RECONNECT_TTL_MS: Long = 60L * 1000L
    const val SECURITY_DEV_STATUS_TTL_MS: Long = 5L * 60L * 1000L
    const val NON_DEV_STATUS_TTL_MS: Long = 30L * 60L * 1000L

    fun isFresh(lastSyncedAtMs: Long, tier: Tier, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (lastSyncedAtMs <= 0L) return false
        val elapsed = nowMs - lastSyncedAtMs
        return elapsed in 0L until tier.ttlMs
    }

    fun shouldRefreshDeveloperStatus(
        lastCheckedAtMs: Long,
        currentlyVerifiedDeveloper: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (lastCheckedAtMs <= 0L) return true
        val ttl = if (currentlyVerifiedDeveloper) SECURITY_DEV_STATUS_TTL_MS else NON_DEV_STATUS_TTL_MS
        val elapsed = nowMs - lastCheckedAtMs
        return elapsed < 0L || elapsed >= ttl
    }

    fun shouldAutoSyncCloud(
        lastSyncedAtMs: Long,
        pendingOutboxCount: Int,
        manual: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (manual || pendingOutboxCount > 0) return true
        if (lastSyncedAtMs <= 0L) return true
        val elapsed = nowMs - lastSyncedAtMs
        return elapsed < 0L || elapsed >= FREQUENT_SYNC_TTL_MS
    }
}
