package app.schoolflow.diary.session

import java.net.URI
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class SessionDiagnosticCategory {
    STATE_CHANGE,
    NETWORK_ERROR,
    REFRESH,
    SESSION_END,
    CONCURRENCY,
    STORAGE_ERROR,
    RATE_LIMIT,
    ACCOUNT_RESTRICTION,
    RECOVERY,
    CDZ_ISOLATION
}

data class SessionDiagnosticEvent(
    val timestampMs: Long,
    val category: SessionDiagnosticCategory,
    val accountTag: String,
    val code: String,
    val detail: String
)

/**
 * Safe, zero-leak diagnostic ring buffer for МЭШ authentication, token refresh, rate-limiting,
 * storage faults, and CDZ session isolation.
 *
 * Strictly forbids recording passwords, access tokens, refresh tokens, cookies, Authorization
 * headers, emails, phone numbers, UUIDs, or student personal data.
 */
object SessionDiagnostics {

    private const val MAX_EVENTS = 250
    private const val LOG_TAG = "SkullFlowSession"

    private val lock = ReentrantLock()
    private val events = ArrayDeque<SessionDiagnosticEvent>(MAX_EVENTS)

    private val bearerPattern = Regex("""(?i)\bbearer\s+[A-Za-z0-9\-._~+/]+=*""")
    private val basicPattern = Regex("""(?i)\bbasic\s+[A-Za-z0-9+/]+=*""")
    private val jwtPattern = Regex("""eyJ[A-Za-z0-9\-_]{8,}\.[A-Za-z0-9\-_]{8,}\.[A-Za-z0-9\-_]*""")
    // Drop the whole value-bearing message for structured credentials and cookie jars.
    // Individual values may contain delimiters, escaped JSON or multiple cookies.
    private val privateField = Regex(
        """(?i)\b(?:[\w-]*token(?:eom)?|(?:set[-_]?)?cookie[s]?|authcookiesjson|authorization|(?:oauth[-_]?)?client[-_]?secret|code[-_]?verifier|password|pass|pwd|sharing[-_]?key|session[-_]?(?:id[-_]?external|eom[-_]?profile)|api[-_]?key|ltpatoken2|aet)\b[\\'"\s]*(?:[:=]|%3[ad])"""
    )
    private val headerSecretPattern = Regex("""(?i)\b(authorization|auth-token|cookie|set-cookie|x-auth-token|sharing-key)\s*[:=]\s*[^\r\n;,]+""")
    private val querySecretPattern = Regex(
        """(?i)\b(access_token|refresh_token|mesh_access_token|mesh_refresh_token|mos_access_token|mos_refresh_token|aupd_token|ltpatoken2|session-cookie|session-id-external|id_token|client_secret|password|pass|pwd|email-code|code|state|context|registration|actor|authurl|endpoint|fetch|ticket|sig|signature|elt|sharing_key|token|auth)=([^&\s;"']+)"""
    )
    private val emailPattern = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val phonePattern = Regex("""(?:\+7|8)[\s\-()]*(?:\d[\s\-()]*){10}""")
    private val uuidPattern = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
    private val longIdPathPattern = Regex("""(?<=/)\d{5,}(?=/|\?|$)""")

    @Volatile
    var logcatEnabled: Boolean = false

    fun record(
        category: SessionDiagnosticCategory,
        code: String,
        detail: String = "",
        accountId: String? = null,
        emitToLogcat: Boolean = true
    ) {
        val tag = accountId?.takeIf { it.isNotBlank() }?.let(::accountTag).orEmpty()
        val safeCode = redact(code).take(64)
        val safeDetail = redact(detail).take(220)
        val event = SessionDiagnosticEvent(
            timestampMs = System.currentTimeMillis(),
            category = category,
            accountTag = tag,
            code = safeCode,
            detail = safeDetail
        )
        lock.withLock {
            if (events.size >= MAX_EVENTS) events.removeFirst()
            events.addLast(event)
        }
        if (emitToLogcat && logcatEnabled) {
            val line = buildString {
                append('[').append(category.name).append(']')
                if (tag.isNotBlank()) append(" #").append(tag)
                append(' ').append(safeCode)
                if (safeDetail.isNotBlank()) append(": ").append(safeDetail)
            }
            emitAndroidLog(line)
        }
    }

    fun snapshot(limit: Int = MAX_EVENTS): List<SessionDiagnosticEvent> = lock.withLock {
        val list = events.toList()
        if (limit <= 0 || list.size <= limit) list else list.takeLast(limit)
    }

    fun formatReport(limit: Int = 50): String = snapshot(limit).joinToString("\n") { ev ->
        val acct = if (ev.accountTag.isNotBlank()) " #${ev.accountTag}" else ""
        val det = if (ev.detail.isNotBlank()) " — ${ev.detail}" else ""
        "${ev.timestampMs} [${ev.category.name}]$acct ${ev.code}$det"
    }

    fun clear() {
        lock.withLock { events.clear() }
    }

    /** Strips secrets, tokens, cookies, headers, PII, UUIDs, and numeric path IDs. */
    fun redact(raw: String): String {
        if (raw.isBlank()) return ""
        if (privateField.containsMatchIn(raw)) {
            return buildString {
                append("[REDACTED]")
                if (uuidPattern.containsMatchIn(raw)) append(" <UUID>")
                if (longIdPathPattern.containsMatchIn(raw)) append(" <ID>")
            }
        }
        return raw
            .replace(bearerPattern, "Bearer [REDACTED]")
            .replace(basicPattern, "Basic [REDACTED]")
            .replace(jwtPattern, "[JWT]")
            .replace(headerSecretPattern) { "${it.groupValues[1]}: [REDACTED]" }
            .replace(querySecretPattern) { "${it.groupValues[1]}=[REDACTED]" }
            .replace(emailPattern, "[EMAIL]")
            .replace(phonePattern, "[PHONE]")
            .replace(uuidPattern, "<UUID>")
            .replace(longIdPathPattern, "<ID>")
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
    }

    /** Produces `host/path?keys=[k1,k2]` with UUIDs and numeric path IDs masked and query values stripped. */
    fun safePath(url: String): String = runCatching {
        val uri = URI(url.trim())
        val host = uri.host.orEmpty()
        val path = uri.path.orEmpty()
            .replace(uuidPattern, "<UUID>")
            .replace(longIdPathPattern, "<ID>")
        val keys = uri.rawQuery.orEmpty().split('&')
            .mapNotNull { it.substringBefore('=').takeIf(String::isNotBlank) }
            .distinct()
            .joinToString(",")
        if (keys.isBlank()) "$host$path" else "$host$path?keys=[$keys]"
    }.getOrElse { redact(url.substringBefore('?')) }

    /** Deterministic non-reversible short tag for correlating an account without exposing IDs. */
    fun accountTag(accountId: String): String = runCatching {
        MessageDigest.getInstance("SHA-256")
            .digest(accountId.toByteArray(Charsets.UTF_8))
            .take(4)
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault("anon")

    private fun emitAndroidLog(line: String) {
        runCatching {
            val cls = Class.forName("android.util.Log")
            val method = cls.getMethod("d", String::class.java, String::class.java)
            method.invoke(null, LOG_TAG, line)
        }
    }
}
