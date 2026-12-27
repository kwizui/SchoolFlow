package app.schoolflow.diary.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

data class HostBackoffState(
    val host: String,
    val untilEpochMs: Long,
    val isAccountRestricted: Boolean,
    val reason: String
) {
    fun remainingSeconds(nowMs: Long = System.currentTimeMillis()): Int =
        ((untilEpochMs - nowMs + 999L) / 1000L).toInt().coerceAtLeast(0)
}

sealed interface RequestGateResult {
    data object Allowed : RequestGateResult
    data class Blocked(val backoff: HostBackoffState) : RequestGateResult
}

/**
 * Centralized network load, concurrency, and backoff coordinator shared by diary subsystems.
 *
 * Guarantees:
 * - Coalesces duplicate concurrent identical requests across screens/components.
 * - Bounds parallel requests per host (`Semaphore`) to avoid bursting remote endpoints.
 * - Tracks real `Retry-After` deadlines per host and global account restrictions.
 * - Halts non-essential automatic requests while rate-limited or restricted.
 * - Never sends artificial keep-alive traffic or bypasses server limits.
 */
class RequestCoordinator(
    private val maxConcurrentPerHost: Int = 4
) {
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Any?>>()
    private val hostSemaphores = ConcurrentHashMap<String, Semaphore>()
    private val hostBackoffs = ConcurrentHashMap<String, HostBackoffState>()

    @Volatile
    private var accountRestriction: HostBackoffState? = null

    fun normalizeHost(hostOrUrl: String): String {
        val raw = hostOrUrl.trim().lowercase()
        return runCatching {
            if ("://" in raw) java.net.URI(raw).host.orEmpty().lowercase()
            else raw.substringBefore('/').substringBefore(':')
        }.getOrDefault(raw).ifBlank { "default" }
    }

    fun checkAllowed(hostOrUrl: String, nowMs: Long = System.currentTimeMillis()): RequestGateResult {
        val restricted = accountRestriction
        if (restricted != null) {
            if (nowMs < restricted.untilEpochMs) return RequestGateResult.Blocked(restricted)
            accountRestriction = null
        }
        val host = normalizeHost(hostOrUrl)
        val backoff = hostBackoffs[host]
        if (backoff != null) {
            if (nowMs < backoff.untilEpochMs) return RequestGateResult.Blocked(backoff)
            hostBackoffs.remove(host, backoff)
        }
        return RequestGateResult.Allowed
    }

    fun isBackoffActive(hostOrUrl: String = "school.mos.ru", nowMs: Long = System.currentTimeMillis()): Boolean =
        checkAllowed(hostOrUrl, nowMs) is RequestGateResult.Blocked

    fun remainingBackoffSeconds(hostOrUrl: String = "school.mos.ru", nowMs: Long = System.currentTimeMillis()): Int {
        val gate = checkAllowed(hostOrUrl, nowMs)
        return if (gate is RequestGateResult.Blocked) gate.backoff.remainingSeconds(nowMs) else 0
    }

    fun recordRateLimit(
        hostOrUrl: String,
        retryAfterHeader: String?,
        nowMs: Long = System.currentTimeMillis(),
        accountId: String? = null
    ): HostBackoffState {
        val host = normalizeHost(hostOrUrl)
        val sec = AuthenticationErrorHandler.parseRetryAfterSeconds(retryAfterHeader, nowMs)
        val until = nowMs + sec * 1000L
        val existing = hostBackoffs[host]
        val resolved = if (existing != null && existing.untilEpochMs >= until) existing else {
            HostBackoffState(
                host = host,
                untilEpochMs = until,
                isAccountRestricted = false,
                reason = "МЭШ временно ограничил частоту запросов. Повторите через $sec с."
            ).also { hostBackoffs[host] = it }
        }
        SessionDiagnostics.record(
            category = SessionDiagnosticCategory.RATE_LIMIT,
            code = "HTTP_429",
            detail = "host=$host wait=${resolved.remainingSeconds(nowMs)}s",
            accountId = accountId
        )
        return resolved
    }

    fun recordAccountRestriction(
        hostOrUrl: String,
        retryAfterHeader: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        accountId: String? = null
    ): HostBackoffState {
        val host = normalizeHost(hostOrUrl)
        val sec = AuthenticationErrorHandler.parseRetryAfterSeconds(
            retryAfterHeader,
            nowMs,
            defaultSeconds = AuthenticationErrorHandler.DEFAULT_ACCOUNT_RESTRICTION_SECONDS
        )
        val until = nowMs + sec * 1000L
        val existing = accountRestriction
        val resolved = if (existing != null && existing.untilEpochMs >= until) existing else {
            HostBackoffState(
                host = host,
                untilEpochMs = until,
                isAccountRestricted = true,
                reason = "МЭШ временно ограничил доступ для аккаунта. Автоматические запросы приостановлены."
            ).also { accountRestriction = it }
        }
        SessionDiagnostics.record(
            category = SessionDiagnosticCategory.ACCOUNT_RESTRICTION,
            code = "RESTRICTED",
            detail = "host=$host wait=${resolved.remainingSeconds(nowMs)}s",
            accountId = accountId
        )
        return resolved
    }

    suspend fun <T> withHostPermit(hostOrUrl: String, block: suspend () -> T): T {
        val host = normalizeHost(hostOrUrl)
        val sem = hostSemaphores.getOrPut(host) { Semaphore(maxConcurrentPerHost) }
        return sem.withPermit { block() }
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> coalesce(key: String, accountId: String? = null, block: suspend () -> T): T {
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                SessionDiagnostics.record(
                    category = SessionDiagnosticCategory.CONCURRENCY,
                    code = "COALESCE_HIT",
                    detail = SessionDiagnostics.redact(key),
                    accountId = accountId,
                    emitToLogcat = false
                )
                return existing.await() as T
            }
            val created = CompletableDeferred<Any?>()
            if (inFlight.putIfAbsent(key, created) == null) {
                return try {
                    val value = block()
                    created.complete(value)
                    value
                } catch (c: CancellationException) {
                    created.cancel(c)
                    throw c
                } catch (t: Throwable) {
                    created.completeExceptionally(t)
                    throw t
                } finally {
                    inFlight.remove(key, created)
                }
            }
        }
    }

    fun clearRestrictionsForTests() {
        accountRestriction = null
        hostBackoffs.clear()
        inFlight.clear()
    }

    companion object {
        val shared: RequestCoordinator = RequestCoordinator(maxConcurrentPerHost = 4)
    }
}
