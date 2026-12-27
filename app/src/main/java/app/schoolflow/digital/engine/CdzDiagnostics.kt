package app.schoolflow.digital.engine

import app.schoolflow.diary.session.SessionDiagnosticCategory
import app.schoolflow.diary.session.SessionDiagnostics

enum class CdzDiagnosticStage {
    DATA_SOURCE,
    NETWORK,
    PARSER,
    NORMALIZER,
    TYPE_REGISTRY,
    VALIDATOR,
    STATE_MACHINE,
    PROGRESS,
    SESSION,
    RENDERER,
    ERROR
}

data class CdzDiagnosticEvent(
    val timestampMs: Long,
    val stage: CdzDiagnosticStage,
    val assignmentTag: String,
    val code: String,
    val detail: String
)

/**
 * Diagnostic facade for Universal CDZ Engine delegating strictly to 2.4.8 Alpha's centralized
 * zero-leak [SessionDiagnostics] ring buffer (single history across auth, sync, and CDZ).
 *
 * Strips tokens, cookies, passwords, emails, phones, UUIDs, and long numeric path IDs.
 */
object CdzDiagnostics {

    var logcatEnabled: Boolean
        get() = SessionDiagnostics.logcatEnabled
        set(value) { SessionDiagnostics.logcatEnabled = value }

    fun record(
        stage: CdzDiagnosticStage,
        code: String,
        detail: String = "",
        assignmentId: String? = null,
        emitToLogcat: Boolean = true
    ) {
        val category = when (stage) {
            CdzDiagnosticStage.NETWORK, CdzDiagnosticStage.DATA_SOURCE -> SessionDiagnosticCategory.CDZ_ISOLATION
            CdzDiagnosticStage.ERROR -> SessionDiagnosticCategory.NETWORK_ERROR
            CdzDiagnosticStage.SESSION -> SessionDiagnosticCategory.SESSION_END
            else -> SessionDiagnosticCategory.CDZ_ISOLATION
        }
        val tag = assignmentId?.takeIf { it.isNotBlank() }?.let(::hashTag).orEmpty()
        val combinedDetail = buildString {
            append('[').append(stage.name).append(']')
            if (tag.isNotBlank()) append(" #").append(tag)
            if (detail.isNotBlank()) append(' ').append(detail)
        }
        SessionDiagnostics.record(
            category = category,
            code = code,
            detail = combinedDetail,
            accountId = assignmentId,
            emitToLogcat = emitToLogcat
        )
    }

    fun snapshot(limit: Int = 200): List<CdzDiagnosticEvent> =
        SessionDiagnostics.snapshot(limit).mapNotNull { ev ->
            if (ev.category != SessionDiagnosticCategory.CDZ_ISOLATION &&
                !ev.detail.startsWith("[")
            ) return@mapNotNull null
            val stageName = ev.detail.substringAfter('[', "").substringBefore(']', "")
            val stage = CdzDiagnosticStage.entries.firstOrNull { it.name == stageName }
                ?: CdzDiagnosticStage.DATA_SOURCE
            CdzDiagnosticEvent(
                timestampMs = ev.timestampMs,
                stage = stage,
                assignmentTag = ev.accountTag,
                code = ev.code,
                detail = ev.detail
            )
        }

    fun clear() {
        SessionDiagnostics.clear()
    }

    fun redact(raw: String): String = SessionDiagnostics.redact(raw)

    fun safePath(url: String): String = SessionDiagnostics.safePath(url)

    fun hashTag(raw: String): String = SessionDiagnostics.accountTag(raw)
}
