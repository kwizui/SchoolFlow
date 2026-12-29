package app.schoolflow.workbook

import app.schoolflow.data.ExternalEntityLinkEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.JournalLinkRow
import kotlinx.serialization.Serializable

/**
 * Electronic Notebooks (Электронные тетради) domain & persistence models.
 * Contracts match confirmed МЭШ `api/ej/workbook/v1` and `api/ej/attachments/v1` schemas.
 */
@Serializable
enum class WorkbookWorkType(val apiValue: String, val displayTitle: String) {
    INDEPENDENT_WORK("INDEPENDENT_WORK", "Проверочная работа"),
    CONTROL_WORK("CONTROL_WORK", "Контрольная работа");

    companion object {
        fun fromRaw(raw: String?): WorkbookWorkType = when (raw?.trim()?.uppercase()) {
            "CONTROL_WORK" -> CONTROL_WORK
            else -> INDEPENDENT_WORK
        }
    }
}

@Serializable
data class WorkbookMarkValue(
    val gradeOrigin: String,
    val criterionName: String? = null
)

@Serializable
data class WorkbookMark(
    val id: Long = 0L,
    val gradeSystemType: String = "",
    val isPoint: Boolean = false,
    val pointDate: String? = null,
    val weight: Double? = null,
    val values: List<WorkbookMarkValue> = emptyList()
)

@Serializable
data class WorkbookFile(
    val fileUuid: String = "",
    val fileName: String = "",
    val size: Long = 0L,
    val extension: String = "",
    val orderNumber: Int = 0,
    val fileLink: String = "",
    val createdAt: String = "",
    val isArchived: Boolean = false
) {
    val isImage: Boolean
        get() = extension.lowercase() in WorkbookLimits.IMAGE_EXTENSIONS ||
            fileName.substringAfterLast('.', "").lowercase() in WorkbookLimits.IMAGE_EXTENSIONS
}

@Serializable
data class WorkbookWorkSummary(
    val studentWorkId: Long,
    val lessonScheduleItemId: Long,
    val lessonDate: String = "",
    val lessonTopic: String? = null,
    val subjectId: Long = 0L,
    val subjectName: String = "",
    val workType: WorkbookWorkType = WorkbookWorkType.INDEPENDENT_WORK,
    val marks: List<WorkbookMark> = emptyList()
)

@Serializable
data class WorkbookWorkDetail(
    val studentWorkId: Long,
    val lessonScheduleItemId: Long,
    val lessonDate: String = "",
    val lessonTopic: String? = null,
    val subjectName: String = "",
    val workType: WorkbookWorkType = WorkbookWorkType.INDEPENDENT_WORK,
    val isArchived: Boolean = false,
    val teacherComment: String? = null,
    val statusLabel: String? = null,
    val marks: List<WorkbookMark> = emptyList(),
    val workFiles: List<WorkbookFile> = emptyList(),
    val taskFiles: List<WorkbookFile> = emptyList(),
    val cachedAtMs: Long = 0L
) {
    val hasDisplayableContent: Boolean
        get() = workFiles.isNotEmpty() || taskFiles.isNotEmpty() || marks.isNotEmpty() ||
            !teacherComment.isNullOrBlank() || !statusLabel.isNullOrBlank()
}

@Serializable
data class WorkbookSubject(
    val id: Long,
    val name: String
)

@Serializable
data class WorkbookPeriod(
    val id: String,
    val name: String,
    val startDate: String,
    val endDate: String
)

@Serializable
enum class DraftFileStatus {
    PENDING,
    UPLOADING,
    UPLOADED,
    FAILED
}

@Serializable
data class WorkbookDraftFile(
    val localId: String,
    val localPath: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val extension: String,
    val status: DraftFileStatus = DraftFileStatus.PENDING,
    val uploadedFileUuid: String? = null,
    val errorText: String? = null
) {
    val isImage: Boolean
        get() = extension.lowercase() in WorkbookLimits.IMAGE_EXTENSIONS ||
            mimeType.startsWith("image/", ignoreCase = true)
}

@Serializable
data class WorkbookDraft(
    val ownerKey: String,
    val accountId: String,
    val lessonScheduleItemId: Long,
    val workType: WorkbookWorkType = WorkbookWorkType.INDEPENDENT_WORK,
    val variant: Int? = null,
    val studentWorkId: Long? = null,
    val files: List<WorkbookDraftFile> = emptyList(),
    val updatedAtMs: Long = 0L
)

enum class WorkbookUploadPhase {
    IDLE,
    PREPARING,
    UPLOADING,
    SENT,
    OFFLINE_SAVED,
    ERROR
}

data class WorkbookLessonUiState(
    val lessonScheduleItemId: Long? = null,
    val loading: Boolean = false,
    val canAttach: Boolean = false,
    val workDetail: WorkbookWorkDetail? = null,
    val loadPhase: WorkbookLoadPhase = WorkbookLoadPhase.LOADING,
    val loadError: String? = null,
    val draft: WorkbookDraft? = null,
    val uploadPhase: WorkbookUploadPhase = WorkbookUploadPhase.IDLE,
    val uploadProgressCurrent: Int = 0,
    val uploadProgressTotal: Int = 0,
    val message: String? = null,
    val isError: Boolean = false
)

@Serializable
internal data class WorkbookCacheStore(
    /** Bumped when persisted semantics change; older stores are sanitized on load (see WorkbookCacheSanitizer). */
    val schemaVersion: Int = 1,
    val latestByAccount: Map<String, List<WorkbookWorkSummary>> = emptyMap(),
    val detailsByKey: Map<String, WorkbookWorkDetail> = emptyMap(),
    val markToLessonKey: Map<String, String> = emptyMap(),
    val cachedAtByAccount: Map<String, Long> = emptyMap(),
    val subjectsByAccount: Map<String, List<WorkbookSubject>> = emptyMap(),
    val subjectsCachedAtByAccount: Map<String, Long> = emptyMap(),
    val periodsByAccount: Map<String, List<WorkbookPeriod>> = emptyMap(),
    val worksBySubjectKey: Map<String, List<WorkbookWorkSummary>> = emptyMap(),
    val worksCachedAtBySubjectKey: Map<String, Long> = emptyMap()
)

@Serializable
enum class WorkbookErrorKind {
    NONE,
    NO_PROFILE,
    SESSION_EXPIRED,
    RATE_LIMITED,
    FORBIDDEN,
    NETWORK_ERROR
}

data class WorkbookSubjectsUiState(
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val canLoad: Boolean = false,
    val offlineFallback: Boolean = false,
    val subjects: List<WorkbookSubject> = emptyList(),
    val errorKind: WorkbookErrorKind = WorkbookErrorKind.NONE,
    val errorMessage: String? = null
)

data class WorkbookSubjectWorksUiState(
    val subjectId: Long = 0L,
    val subjectName: String = "",
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val canLoad: Boolean = false,
    val offlineFallback: Boolean = false,
    val periods: List<WorkbookPeriod> = emptyList(),
    val selectedPeriodId: String? = null,
    val works: List<WorkbookWorkSummary> = emptyList(),
    val detailsByLessonId: Map<Long, WorkbookWorkDetail> = emptyMap(),
    val previewFilesByLessonId: Map<Long, List<String>> = emptyMap(),
    val errorKind: WorkbookErrorKind = WorkbookErrorKind.NONE,
    val errorMessage: String? = null
)

data class WorkbookWorkViewerUiState(
    val lessonScheduleItemId: Long = 0L,
    val workType: WorkbookWorkType = WorkbookWorkType.INDEPENDENT_WORK,
    val loading: Boolean = false,
    val phase: WorkbookLoadPhase = WorkbookLoadPhase.LOADING,
    /** True when [detail] is a previously saved copy because the server could not be reached. */
    val stale: Boolean = false,
    val detail: WorkbookWorkDetail? = null,
    val errorKind: WorkbookErrorKind = WorkbookErrorKind.NONE,
    val errorMessage: String? = null
)

@Serializable
internal data class WorkbookDraftStore(
    val draftsByKey: Map<String, WorkbookDraft> = emptyMap()
)

object WorkbookLimits {
    const val MAX_FILES_PER_WORK = 10
    const val MAX_IMAGE_SIZE_BYTES = 5L * 1024L * 1024L
    const val MAX_DOCUMENT_SIZE_BYTES = 20L * 1024L * 1024L
    val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif")
    val ALLOWED_EXTENSIONS = IMAGE_EXTENSIONS + setOf("pdf", "doc", "docx", "xls", "xlsx", "rtf", "txt")
    val ALLOWED_DOCUMENT_MIME_TYPES = arrayOf(
        "image/*",
        "application/pdf",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/rtf",
        "text/rtf",
        "text/plain"
    )

    fun maxSizeFor(extension: String, mimeType: String): Long =
        if (extension.lowercase() in IMAGE_EXTENSIONS || mimeType.startsWith("image/", ignoreCase = true)) {
            MAX_IMAGE_SIZE_BYTES
        } else {
            MAX_DOCUMENT_SIZE_BYTES
        }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.forLanguageTag("ru-RU"), "%.1f МБ", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "${(bytes / 1024L).coerceAtLeast(1L)} КБ"
        else -> "$bytes Б"
    }

    /**
     * Resolves numeric МЭШ `lesson_schedule_item_id` from Room `ExternalEntityLinkEntity`
     * or raw lesson ID (`"123456"` / `"ev_123456_0"`). Returns null for local/non-МЭШ lessons.
     */
    @JvmName("resolveLessonScheduleItemIdFromEntities")
    fun resolveLessonScheduleItemId(
        localLessonId: String,
        journalLinks: List<ExternalEntityLinkEntity>
    ): Long? {
        val topicLink = journalLinks.filter {
            it.entityType == app.schoolflow.diary.lessonTopicSourceLink && it.localEntityId == localLessonId
        }.maxByOrNull { it.updatedAt }
        val lessonLink = journalLinks.firstOrNull { it.entityType == "lesson" && it.localEntityId == localLessonId }
        val candidates = listOfNotNull(topicLink?.externalId, lessonLink?.externalId, localLessonId)
        for (raw in candidates) {
            parseNumericId(raw)?.let { return it }
        }
        return null
    }

    fun resolveLessonScheduleItemId(
        localLessonId: String,
        journalLinks: List<JournalLinkRow>
    ): Long? {
        val topicLink = journalLinks.firstOrNull {
            it.entityType == app.schoolflow.diary.lessonTopicSourceLink && it.localEntityId == localLessonId
        }
        val lessonLink = journalLinks.firstOrNull { it.entityType == "lesson" && it.localEntityId == localLessonId }
        val candidates = listOfNotNull(topicLink?.externalId, lessonLink?.externalId, localLessonId)
        for (raw in candidates) {
            parseNumericId(raw)?.let { return it }
        }
        return null
    }

    @JvmName("resolveMarkIdFromEntities")
    fun resolveMarkId(
        grade: GradeEntity,
        journalLinks: List<ExternalEntityLinkEntity>
    ): Long? {
        val link = journalLinks.firstOrNull { it.entityType == "grade" && it.localEntityId == grade.id }
        val raw = link?.externalId ?: return null
        return parseNumericId(raw)
    }

    fun resolveMarkId(
        grade: GradeEntity,
        journalLinks: List<JournalLinkRow>
    ): Long? {
        val link = journalLinks.firstOrNull { it.entityType == "grade" && it.localEntityId == grade.id }
        val raw = link?.externalId ?: return null
        return parseNumericId(raw)
    }

    fun parseNumericId(raw: String?): Long? {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        val unwrapped = app.schoolflow.diary.meshLessonScheduleItemId(cleaned).trim()
        unwrapped.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        cleaned.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        if (cleaned.startsWith("ev_", ignoreCase = true)) {
            cleaned.substring(3).substringBefore('_').toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        }
        if (cleaned.startsWith("schedule_item:", ignoreCase = true)) {
            cleaned.substringAfter(':').substringBefore(':').toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        }
        if (cleaned.startsWith("ovr:", ignoreCase = true)) {
            cleaned.substringAfterLast(':').toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        }
        Regex("""^\d{5,}$""").find(unwrapped)?.value?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        return Regex("""(?:lesson|item|mark)[_:-](\d{4,})""", RegexOption.IGNORE_CASE)
            .find(cleaned)?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
    }
}
