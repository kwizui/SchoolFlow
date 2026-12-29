package app.schoolflow.digital.engine

import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.RequestGateResult
import app.schoolflow.digital.MeshCdzServiceUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates safe async data operations for the Universal CDZ Engine on top of 2.4.8 Alpha's
 * shared [RequestCoordinator]:
 * - Per-key in-flight request coalescing (prevents duplicate network calls on rapid taps).
 * - Immediate stop when host rate-limit (`HTTP 429`) or account restriction backoff is active.
 * - Controlled exponential backoff retries strictly for retryable transient errors
 *   ([CdzError.Network] and [CdzError.ServiceUnavailable] for 5xx only).
 * - Immediate propagation of [CancellationException].
 * - Zero retries on 401/403/404/429, parse errors, empty assignments, or unsupported formats.
 */
class CdzRequestCoordinator(
    private val maxRetries: Int = 2,
    private val baseBackoffMs: Long = 250L,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val sharedCoordinator: RequestCoordinator = RequestCoordinator.shared
) {
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Any?>>()

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> coalesce(
        key: String,
        assignmentId: String? = null,
        block: suspend () -> Result<T>
    ): Result<T> {
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                CdzDiagnostics.record(
                    stage = CdzDiagnosticStage.DATA_SOURCE,
                    code = "COALESCE_HIT",
                    detail = "request joined",
                    assignmentId = assignmentId,
                    emitToLogcat = false
                )
                return try {
                    existing.await() as Result<T>
                } catch (c: CancellationException) {
                    throw c
                }
            }
            val created = CompletableDeferred<Any?>()
            if (inFlight.putIfAbsent(key, created) == null) {
                return try {
                    val result = block()
                    created.complete(result)
                    result
                } catch (c: CancellationException) {
                    created.cancel(c)
                    throw c
                } catch (t: Throwable) {
                    val failure = Result.failure<T>(t)
                    created.complete(failure)
                    failure
                } finally {
                    inFlight.remove(key, created)
                }
            }
        }
    }

    suspend fun <T> withTransientRetry(
        assignmentId: String? = null,
        operation: String = "fetch",
        hostOrUrl: String = "uchebnik.mos.ru",
        block: suspend () -> Result<T>
    ): Result<T> {
        var attempt = 0
        while (true) {
            when (val gate = sharedCoordinator.checkAllowed(hostOrUrl)) {
                is RequestGateResult.Blocked -> {
                    CdzDiagnostics.record(
                        stage = CdzDiagnosticStage.NETWORK,
                        code = if (gate.backoff.isAccountRestricted) "RESTRICTED_STOP" else "RATE_LIMIT_STOP",
                        detail = "$operation wait=${gate.backoff.remainingSeconds()}s",
                        assignmentId = assignmentId
                    )
                    return Result.failure(MeshCdzServiceUnavailableException(429, gate.backoff.reason))
                }
                RequestGateResult.Allowed -> Unit
            }
            val res = try {
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (res.isSuccess) return res
            val err = res.exceptionOrNull() ?: return res
            if (err is CancellationException) throw err
            val classified = CdzErrorHandler.classify(err)
            if (!classified.retryable || attempt >= maxRetries || sharedCoordinator.isBackoffActive(hostOrUrl)) {
                CdzErrorHandler.recordDiagnostic(classified, assignmentId)
                return Result.failure(err)
            }
            val backoffMs = baseBackoffMs * (1L shl attempt)
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.NETWORK,
                code = "RETRY_${attempt + 1}",
                detail = "$operation backoff=${backoffMs}ms error=${classified::class.simpleName}",
                assignmentId = assignmentId
            )
            delayFn(backoffMs)
            attempt++
        }
    }
}
