package app.schoolflow.workbook

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.EOFException
import java.io.File
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.UnknownHostException

/**
 * Explicit, mutually exclusive load states for an electronic-notebook work.
 * A failed load is NEVER persisted as a final state of the work: only [Success] results reach the cache.
 */
enum class WorkbookLoadPhase { LOADING, SUCCESS, EMPTY, ERROR }

internal sealed interface WorkLoadOutcome {
    /** [stale] = data came from the local cache because the server was temporarily unavailable. */
    data class Success(val detail: WorkbookWorkDetail, val stale: Boolean = false) : WorkLoadOutcome

    /** Server definitively answered that the work does not exist (HTTP 404 for every work type). */
    object Empty : WorkLoadOutcome

    data class Error(
        val kind: WorkbookErrorKind,
        val message: String,
        val transient: Boolean
    ) : WorkLoadOutcome
}

/** Bounded retry with exponential backoff for TEMPORARY failures only. */
internal object WorkbookRetry {
    const val DEFAULT_MAX_ATTEMPTS = 3
    const val DEFAULT_INITIAL_DELAY_MS = 800L
    const val DEFAULT_FACTOR = 2.0
    const val DEFAULT_MAX_DELAY_MS = 8_000L

    fun delayBeforeAttempt(
        attemptIndex: Int,
        initialDelayMs: Long = DEFAULT_INITIAL_DELAY_MS,
        factor: Double = DEFAULT_FACTOR,
        maxDelayMs: Long = DEFAULT_MAX_DELAY_MS
    ): Long {
        var d = initialDelayMs.toDouble()
        repeat((attemptIndex - 1).coerceAtLeast(0)) { d *= factor }
        return d.toLong().coerceIn(0L, maxDelayMs)
    }

    /**
     * Runs [block] up to [maxAttempts] times. Between attempts waits 800ms, 1.6s, 3.2s ... (capped).
     * Only throwables accepted by [isTransient] are retried; the last failure is rethrown.
     */
    suspend fun <T> withBackoff(
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        initialDelayMs: Long = DEFAULT_INITIAL_DELAY_MS,
        factor: Double = DEFAULT_FACTOR,
        maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
        sleep: suspend (Long) -> Unit = { delay(it) },
        isTransient: (Throwable) -> Boolean = ::isTransientFailure,
        block: suspend (attempt: Int) -> T
    ): T {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
        var attempt = 1
        while (true) {
            try {
                return block(attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (attempt >= maxAttempts || !isTransient(t)) throw t
                sleep(delayBeforeAttempt(attempt, initialDelayMs, factor, maxDelayMs))
                attempt++
            }
        }
    }

    /** Network glitches and 5xx-like responses are temporary; auth, quota, 4xx and rate-limit errors are not. */
    fun isTransientFailure(t: Throwable): Boolean = when (t) {
        is CancellationException -> false
        is MeshWorkbookClient.WorkbookHttpException -> t.retryable
        is UnknownHostException, is ConnectException, is EOFException, is ProtocolException -> true
        is InterruptedIOException -> true // includes SocketTimeoutException
        is SocketException -> true
        else -> false
    }

    fun classify(t: Throwable): WorkLoadOutcome.Error {
        val transient = isTransientFailure(t)
        return when {
            t is MeshWorkbookClient.WorkbookHttpException ->
                WorkLoadOutcome.Error(t.kind, t.message, transient = transient || t.kind == WorkbookErrorKind.RATE_LIMITED)
            t.message?.contains("войти", ignoreCase = true) == true ->
                WorkLoadOutcome.Error(
                    WorkbookErrorKind.SESSION_EXPIRED,
                    "Сессия МЭШ истекла. Выполните вход заново.",
                    transient = false
                )
            else -> WorkLoadOutcome.Error(
                WorkbookErrorKind.NETWORK_ERROR,
                if (transient) "Нет соединения с МЭШ. Проверьте интернет и повторите."
                else t.message?.takeIf { it.isNotBlank() } ?: "Не удалось загрузить электронную работу.",
                transient = true
            )
        }
    }
}

/** Removes corrupted / stale entries from the persisted workbook cache without discarding good data. */
internal object WorkbookCacheSanitizer {
    const val CURRENT_SCHEMA = 2

    fun isUsable(detail: WorkbookWorkDetail): Boolean =
        detail.studentWorkId > 0L || detail.hasDisplayableContent

    fun sanitize(store: WorkbookCacheStore, nowMs: Long = System.currentTimeMillis()): WorkbookCacheStore {
        val legacy = store.schemaVersion < CURRENT_SCHEMA
        val maxFutureMs = nowMs + 60_000L

        val details = store.detailsByKey
            .filterValues { isUsable(it) }
            // Legacy entries or entries stamped in the future (clock skew) stay as offline fallback
            // but are forced to refresh on next open.
            .mapValues { (_, v) ->
                if (legacy || v.cachedAtMs > maxFutureMs || v.cachedAtMs < 0L) v.copy(cachedAtMs = 0L) else v
            }

        val works = store.worksBySubjectKey.filterValues { it.isNotEmpty() }
        val latest = store.latestByAccount.filterValues { it.isNotEmpty() }
        val subjects = store.subjectsByAccount.filterValues { it.isNotEmpty() }

        return store.copy(
            schemaVersion = CURRENT_SCHEMA,
            detailsByKey = details,
            worksBySubjectKey = works,
            worksCachedAtBySubjectKey = if (legacy) emptyMap() else store.worksCachedAtBySubjectKey.filter { (k, ts) -> k in works && ts in 1L..maxFutureMs },
            latestByAccount = latest,
            cachedAtByAccount = if (legacy) emptyMap() else store.cachedAtByAccount.filter { (k, ts) -> k in latest && ts in 1L..maxFutureMs },
            subjectsByAccount = subjects,
            subjectsCachedAtByAccount = if (legacy) emptyMap() else store.subjectsCachedAtByAccount.filter { (k, ts) -> k in subjects && ts in 1L..maxFutureMs }
        )
    }
}

/** Cheap magic-byte validation so an HTML error page or truncated blob is never kept as a "downloaded page". */
internal object WorkbookFileValidator {
    enum class Kind { JPEG, PNG, GIF, WEBP, HEIF, PDF, ZIP, OLE, RTF, HTML, UNKNOWN }

    private val imageKinds = setOf(Kind.JPEG, Kind.PNG, Kind.GIF, Kind.WEBP, Kind.HEIF)

    fun sniff(h: ByteArray, n: Int = h.size): Kind {
        fun b(i: Int): Int = if (i < n) h[i].toInt() and 0xFF else -1
        fun starts(vararg v: Int): Boolean = v.indices.all { b(it) == v[it] }
        return when {
            starts(0xFF, 0xD8, 0xFF) -> Kind.JPEG
            starts(0x89, 0x50, 0x4E, 0x47) -> Kind.PNG
            starts(0x47, 0x49, 0x46, 0x38) -> Kind.GIF
            starts(0x52, 0x49, 0x46, 0x46) && b(8) == 0x57 && b(9) == 0x45 && b(10) == 0x42 && b(11) == 0x50 -> Kind.WEBP
            b(4) == 0x66 && b(5) == 0x74 && b(6) == 0x79 && b(7) == 0x70 -> Kind.HEIF
            starts(0x25, 0x50, 0x44, 0x46) -> Kind.PDF
            starts(0x50, 0x4B) -> Kind.ZIP
            starts(0xD0, 0xCF, 0x11, 0xE0) -> Kind.OLE
            starts(0x7B, 0x5C, 0x72, 0x74, 0x66) -> Kind.RTF
            looksLikeHtmlOrJson(h, n) -> Kind.HTML
            else -> Kind.UNKNOWN
        }
    }

    private fun looksLikeHtmlOrJson(h: ByteArray, n: Int): Boolean {
        val text = String(h, 0, n.coerceAtMost(h.size), Charsets.ISO_8859_1).trimStart('\uFEFF', ' ', '\r', '\n', '\t').lowercase()
        return text.startsWith("<!doctype") || text.startsWith("<html") || text.startsWith("<?xml") ||
            text.startsWith("<head") || text.startsWith("<body") || text.startsWith("{\"") || text.startsWith("[{")
    }

    fun matchesExtension(kind: Kind, extension: String): Boolean {
        val ext = extension.lowercase().trimStart('.')
        return when (ext) {
            in WorkbookLimits.IMAGE_EXTENSIONS -> kind in imageKinds
            "pdf" -> kind == Kind.PDF
            "docx", "xlsx" -> kind == Kind.ZIP
            "doc", "xls" -> kind == Kind.OLE || kind == Kind.ZIP || kind == Kind.RTF
            "rtf" -> kind == Kind.RTF
            "txt" -> true
            else -> kind != Kind.HTML
        }
    }

    fun isPlausible(file: File, extension: String): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val header = ByteArray(32)
        val n = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(-1)
        if (n <= 0) return false
        return matchesExtension(sniff(header, n), extension.ifBlank { file.extension })
    }
}
