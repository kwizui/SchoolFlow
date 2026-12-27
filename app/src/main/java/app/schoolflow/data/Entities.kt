package app.schoolflow.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

private val entityJson = Json { ignoreUnknownKeys = true }

fun newId(): String = UUID.randomUUID().toString()

@Serializable
@Entity(tableName = "subjects")
data class SubjectEntity(
    @PrimaryKey val id: String = newId(),
    val name: String,
    @ColumnInfo(defaultValue = "0") val color: Int = 0,
    @ColumnInfo(defaultValue = "'book'") val icon: String = SubjectCatalog.DEFAULT_ICON,
    val catalogId: String? = null
)

@Serializable
@Entity(
    tableName = "overrides",
    indices = [Index(value = ["epochDay"], unique = true)]
)
data class ScheduleOverrideEntity(
    @PrimaryKey val id: String = newId(), val epochDay: Long, val dayOff: Boolean = false
)

@Serializable
@Entity(
    tableName = "lessons",
    indices = [Index("subjectId"), Index("overrideId"), Index("weekday")],
    foreignKeys = [
        ForeignKey(entity = SubjectEntity::class, parentColumns = ["id"], childColumns = ["subjectId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = ScheduleOverrideEntity::class, parentColumns = ["id"], childColumns = ["overrideId"], onDelete = ForeignKey.CASCADE)
    ]
)
data class LessonEntity(
    @PrimaryKey val id: String = newId(),
    val subjectId: String, val weekday: Int, val position: Int,
    val room: String = "", val teacher: String = "", val notes: String = "",
    val startMinute: Int? = null, val endMinute: Int? = null, val overrideId: String? = null,
    val breakStartMinute: Int? = null, val breakEndMinute: Int? = null,
    @ColumnInfo(defaultValue = "0") val replaced: Boolean = false,
    @ColumnInfo(defaultValue = "''") val replacementNote: String = "",
    val diaryActivityKind: String? = null,
    val diaryTeacherRef: String? = null
)

@Serializable
@Entity(tableName = "grade_types")
data class GradeTypeEntity(@PrimaryKey val id: String = newId(), val name: String, val standard: Boolean = false)

/**
 * Sentinel epochDay for grades imported from screenshots where the date is unknown.
 * Fits safely inside 32-bit signed integers, stays outside valid calendar range 1900..2200,
 * preserves Room v9 & Cloud Sync compatibility without destructive schema changes,
 * and sorts below all dated grades in descending chronological queries.
 */
const val UNKNOWN_GRADE_EPOCH_DAY: Long = -1_000_000L
internal val schoolDateRange = java.time.LocalDate.of(1900, 1, 1).toEpochDay()..
    java.time.LocalDate.of(2200, 12, 31).toEpochDay()

@Serializable
@Entity(
    tableName = "grades",
    indices = [
        Index("subjectId"),
        Index("typeId"),
        Index("lessonId"),
        Index("epochDay"),
        Index(value = ["epochDay", "createdAt"]),
        Index("periodId")
    ],
    foreignKeys = [
        ForeignKey(entity = SubjectEntity::class, parentColumns = ["id"], childColumns = ["subjectId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = GradeTypeEntity::class, parentColumns = ["id"], childColumns = ["typeId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = LessonEntity::class, parentColumns = ["id"], childColumns = ["lessonId"], onDelete = ForeignKey.SET_NULL)
    ]
)
data class GradeEntity(
    @PrimaryKey val id: String = newId(), val subjectId: String, val value: Int,
    val weight: Double, val typeId: String, val epochDay: Long, val comment: String = "",
    val lessonId: String? = null, val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val periodId: String? = null,
    val textValue: String? = null,
    val workLabel: String? = null,
    val teacherName: String? = null,
    val lessonTopic: String? = null,
    val diaryActivityKind: String? = null
) {
    val numericValue: Int? get() = value.takeIf { textValue == null && it in 1..5 }
    val displayValue: String get() = textValue ?: numericValue?.toString() ?: "—"
    val hasKnownDate: Boolean get() = epochDay in schoolDateRange
    fun knownDate(): java.time.LocalDate? = if (hasKnownDate) java.time.LocalDate.ofEpochDay(epochDay) else null
}

@Serializable
@Entity(tableName = "academic_years")
data class AcademicYearEntity(@PrimaryKey val id: String = newId(), val startDay: Long, val endDay: Long)

@Serializable
enum class PeriodKind { QUARTER, TRIMESTER, HALF }

@Serializable
@Entity(
    tableName = "academic_periods", indices = [Index("yearId")],
    foreignKeys = [ForeignKey(entity = AcademicYearEntity::class, parentColumns = ["id"],
        childColumns = ["yearId"], onDelete = ForeignKey.CASCADE)]
)
data class AcademicPeriodEntity(
    @PrimaryKey val id: String = newId(), val yearId: String, val kind: PeriodKind,
    val name: String, val startDay: Long, val endDay: Long,
    @ColumnInfo(defaultValue = "''") val externalId: String = "",
    @ColumnInfo(defaultValue = "0") val isCurrent: Boolean = false,
    @ColumnInfo(defaultValue = "0") val orderIndex: Int = 0
)

@Serializable
enum class HolidayKind { VACATION, PUBLIC, DAY_OFF }

@Serializable
@Entity(tableName = "holidays", indices = [Index(value = ["startDay", "endDay"])])
data class HolidayEntity(
    @PrimaryKey val id: String = newId(), val name: String, val startDay: Long,
    val endDay: Long, val kind: HolidayKind
)

@Serializable
enum class TaskStatus { NOT_STARTED, IN_PROGRESS, DONE }

enum class TaskDisplayStatus { NOT_STARTED, IN_PROGRESS, DONE, OVERDUE }

@Serializable
data class SubtaskItem(
    val id: String = newId(),
    val text: String,
    val done: Boolean = false
)

const val LOCAL_HOMEWORK_DONE = "local_done:1"
const val LOCAL_HOMEWORK_UNDONE = "local_done:0"

@Serializable
@Entity(
    tableName = "homework", indices = [Index("subjectId"), Index("dueDay")],
    foreignKeys = [ForeignKey(entity = SubjectEntity::class, parentColumns = ["id"],
        childColumns = ["subjectId"], onDelete = ForeignKey.CASCADE)]
)
data class HomeworkEntity(
    @PrimaryKey val id: String = newId(), val subjectId: String, val text: String,
    val dueDay: Long, val notes: String = "",
    val done: Boolean = false,
    @ColumnInfo(defaultValue = "''") val title: String = "",
    @ColumnInfo(defaultValue = "'NOT_STARTED'") val status: TaskStatus = if (done) TaskStatus.DONE else TaskStatus.NOT_STARTED,
    @ColumnInfo(defaultValue = "0") val archived: Boolean = false,
    @ColumnInfo(defaultValue = "'[]'") val attachmentsJson: String = "[]",
    @ColumnInfo(defaultValue = "'[]'") val subtasksJson: String = "[]",
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0L,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0L,
    val sourceHash: String? = null,
    val diaryAssignedAt: String? = null,
    val diaryModifiedAt: String? = null,
    val diaryLessonStartMinute: Int? = null,
    val diaryActivityKind: String? = null,
    val diaryDoneKnown: Boolean? = null
) {
    val displayTitle: String get() = title.trim().ifBlank { text.trim() }
    val displayDescription: String get() {
        val t = title.trim()
        val body = text.trim()
        return if (t.isEmpty() || body.equals(t, ignoreCase = true)) "" else body
    }

    val isCompleted: Boolean get() = done || status == TaskStatus.DONE

    fun effectiveStatus(todayEpochDay: Long): TaskDisplayStatus = when {
        isCompleted -> TaskDisplayStatus.DONE
        dueDay < todayEpochDay -> TaskDisplayStatus.OVERDUE
        else -> TaskDisplayStatus.NOT_STARTED
    }

    fun decodedSubtasks(): List<SubtaskItem> {
        val raw = subtasksJson
        if (raw.length <= 2 || raw == "[]") return emptyList()
        return runCatching { entityJson.decodeFromString<List<SubtaskItem>>(raw) }
            .getOrDefault(emptyList())
    }

    fun decodedAttachments(): List<String> {
        val raw = attachmentsJson
        if (raw.length <= 2 || raw == "[]") return emptyList()
        return runCatching { entityJson.decodeFromString<List<String>>(raw) }
            .getOrDefault(emptyList())
    }
}

@Serializable
@Entity(
    tableName = "ai_sessions",
    indices = [Index("ownerKey"), Index(value = ["ownerKey", "updatedAt"])]
)
data class AiSessionEntity(
    @PrimaryKey val id: String = newId(),
    val title: String,
    val mode: String = "LOCAL",
    val modelId: String = "",
    val reasoningLevel: String = "MEDIUM",
    val taskId: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "'local'")
    val ownerKey: String = "local",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt
)

@Serializable
@Entity(
    tableName = "ai_messages",
    indices = [Index("sessionId"), Index(value = ["sessionId", "createdAt"])],
    foreignKeys = [ForeignKey(entity = AiSessionEntity::class, parentColumns = ["id"],
        childColumns = ["sessionId"], onDelete = ForeignKey.CASCADE)]
)
data class AiMessageEntity(
    @PrimaryKey val id: String = newId(),
    val sessionId: String,
    val role: String,
    val content: String,
    val authorLabel: String = "",
    val attachmentsJson: String = "[]",
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "app_config")
data class ConfigEntity(@PrimaryKey val id: Int = 1, val json: String)

@Entity(
    tableName = "sync_outbox",
    indices = [
        Index(value = ["ownerKey", "entityType", "entityClientId"], unique = true),
        Index(value = ["ownerKey", "updatedAt"])
    ]
)
data class SyncOutboxEntity(
    @PrimaryKey val id: String = newId(),
    val ownerKey: String,
    val entityType: String,
    val entityClientId: String,
    val operation: String,
    val payloadJson: String,
    val clientVersion: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
    val retryCount: Int = 0,
    val lastError: String? = null
)

@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val ownerKey: String,
    val lastServerSeq: Long = 0L,
    val lastSyncedAtMs: Long = 0L,
    val localDataMigrated: Boolean = false,
    val entityVersionsJson: String = "{}"
)

@Entity(
    tableName = "diary_accounts",
    indices = [
        Index(value = ["ownerKey", "providerId", "externalStudentId"], unique = true),
        Index(value = ["ownerKey", "active"])
    ]
)
@Serializable
data class DiaryAccountEntity(
    @PrimaryKey val id: String = newId(),
    val ownerKey: String = "local",
    val providerId: String,
    val externalStudentId: String,
    val displayName: String,
    val className: String = "",
    val schoolName: String = "",
    val regionLabel: String = "",
    val active: Boolean = true,
    val isSyntheticDemo: Boolean = false,
    val autoSyncEnabled: Boolean = true,
    val notifyGrades: Boolean = true,
    val notifyHomework: Boolean = true,
    val lastSyncedAtMs: Long = 0L,
    val lastSyncStatus: String = "NEVER",
    val lastSyncError: String? = null,
    val syncCursor: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "external_entity_links",
    foreignKeys = [
        ForeignKey(
            entity = DiaryAccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["accountId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["accountId", "entityType", "externalId"], unique = true),
        Index(value = ["accountId", "entityType"]),
        Index(value = ["ownerKey", "entityType", "localEntityId"])
    ]
)
data class ExternalEntityLinkEntity(
    @PrimaryKey val id: String = newId(),
    val accountId: String,
    val ownerKey: String = "local",
    val providerId: String,
    val entityType: String,
    val externalId: String,
    val localEntityId: String,
    val contentHash: String,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "attendance_records",
    foreignKeys = [
        ForeignKey(
            entity = DiaryAccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["accountId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = SubjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["subjectId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["accountId", "externalId"], unique = true),
        Index(value = ["ownerKey", "epochDay"]),
        Index(value = ["subjectId"])
    ]
)
@Serializable
data class AttendanceRecordEntity(
    @PrimaryKey val id: String = newId(),
    val accountId: String,
    val ownerKey: String = "local",
    val externalId: String,
    val epochDay: Long,
    val subjectId: String? = null,
    val subjectName: String = "",
    val lessonNumber: Int? = null,
    val status: String,
    val arrivalTime: String = "",
    val departureTime: String = "",
    val reason: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
    val lessonExternalId: String? = null,
    val isPlanned: Boolean = false,
    val absenceReasonId: String? = null,
    val source: String = ""
)

@Entity(
    tableName = "notification_ledger",
    primaryKeys = ["ownerKey", "kind", "itemKey"],
    indices = [Index(value = ["ownerKey", "kind", "notifiedAtMs"])]
)
data class NotificationLedgerEntity(
    val ownerKey: String,
    val kind: String,
    val itemKey: String,
    val notifiedAtMs: Long
)

@Entity(
    tableName = "period_final_grades",
    foreignKeys = [
        ForeignKey(
            entity = DiaryAccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["accountId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = SubjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["subjectId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["accountId", "externalId"], unique = true),
        Index(value = ["ownerKey", "subjectId"]),
        Index(value = ["subjectId"])
    ]
)
@Serializable
data class PeriodFinalGradeEntity(
    @PrimaryKey val id: String = newId(),
    val accountId: String,
    val ownerKey: String = "local",
    val externalId: String,
    val subjectId: String,
    val subjectName: String,
    val periodName: String,
    val periodKind: String,
    val gradeValue: Int? = null,
    val weightedAverage: Double? = null,
    val startEpochDay: Long? = null,
    val endEpochDay: Long? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val textValue: String? = null,
    val periodExternalId: String? = null
) {
    val displayValue: String? get() = textValue ?: gradeValue?.toString()
}

@Entity(
    tableName = "study_materials",
    foreignKeys = [
        ForeignKey(
            entity = DiaryAccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["accountId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = SubjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["subjectId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = LessonEntity::class, parentColumns = ["id"], childColumns = ["lessonId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = HomeworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["homeworkId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["accountId", "externalId"], unique = true),
        Index(value = ["ownerKey", "dueEpochDay"]),
        Index(value = ["subjectId"]),
        Index(value = ["homeworkId"]),
        Index(value = ["lessonId"])
    ]
)
@Serializable
data class StudyMaterialEntity(
    @PrimaryKey val id: String = newId(),
    val accountId: String,
    val ownerKey: String = "local",
    val externalId: String,
    val subjectId: String? = null,
    val subjectName: String = "",
    val homeworkId: String? = null,
    val title: String,
    val materialType: String,
    val url: String = "",
    val status: String = "",
    val dueEpochDay: Long? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val lessonId: String? = null
)

@Serializable
enum class ThemeMode { AMOLED, GRAPHITE, LIGHT, SYSTEM }

@Serializable
enum class SessionKind { LESSONS, PAIRS }


@Serializable
data class ArchivedLesson(
    val lesson: LessonEntity,
    val subjectName: String,
    val epochDay: Long? = null,
    val gradeIds: List<String> = emptyList()
)

@Serializable
data class AppConfig(
    val studyDays: Set<Int> = setOf(1, 2, 3, 4, 5),
    val weighted: Boolean = false,
    val subjectMean: Boolean = false,
    val decimals: Int = 2,
    val thresholds: List<Double> = listOf(1.5, 2.5, 3.5, 4.5),
    // The AMOLED UI keeps these appearance fields readable in existing version 1–3 backups.
    val theme: ThemeMode = ThemeMode.AMOLED,
    val accent: Int = 0,
    val glass: Int = 70,
    val animations: Boolean = true,
    val haptics: Boolean = true,
    val hapticIntensity: Int = 70,
    val hapticIntensityMode: String = "MEDIUM",
    val hapticType: String = "ADAPTIVE",
    val widgetOpacity: Int = 90,
    val widgetLight: Boolean = false,
    val lessonNotice: Int = 0,
    val breakNotice: Int = 0,
    val homeworkNotice: Boolean = false,
    val sessionKind: SessionKind = SessionKind.LESSONS,
    val scheduleArchive: List<ArchivedLesson> = emptyList(),
    val recentSubjectIds: List<String> = emptyList(),
    val academicSystem: PeriodKind? = null,
    val scheduleSource: ScheduleSource = ScheduleSource.LOCAL
)

@Serializable
enum class ScheduleSource { LOCAL, MESH }

@Serializable
data class SchoolData(
    val subjects: List<SubjectEntity> = emptyList(),
    val overrides: List<ScheduleOverrideEntity> = emptyList(),
    val lessons: List<LessonEntity> = emptyList(),
    val gradeTypes: List<GradeTypeEntity> = standardTypes,
    val grades: List<GradeEntity> = emptyList(),
    val years: List<AcademicYearEntity> = emptyList(),
    val periods: List<AcademicPeriodEntity> = emptyList(),
    val holidays: List<HolidayEntity> = emptyList(),
    val homework: List<HomeworkEntity> = emptyList(),
    val config: AppConfig = AppConfig(),
    @kotlinx.serialization.Transient internal val journalLinks: List<JournalLinkRow> = emptyList(),
    @kotlinx.serialization.Transient internal val journalFinalGrades: List<PeriodFinalGradeEntity> = emptyList(),
    @kotlinx.serialization.Transient internal val managedSubjectIds: Set<String> = emptySet(),
    @kotlinx.serialization.Transient internal val hiddenDiarySubjectIds: Set<String> = emptySet(),
    @kotlinx.serialization.Transient internal val meshScheduleClock: Boolean = false,
    val scheduleSource: ScheduleSource = ScheduleSource.LOCAL
) {
    private val subjectById: Map<String, SubjectEntity> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        subjects.associateBy(SubjectEntity::id)
    }

    private val periodById: Map<String, AcademicPeriodEntity> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        periods.associateBy(AcademicPeriodEntity::id)
    }

    fun subject(id: String) = subjectById[id]
    fun period(id: String) = periodById[id]
}

val standardTypes = listOf("answer", "homework", "independent", "exam", "practical",
    "laboratory", "test", "project", "other").map { GradeTypeEntity(it, it, true) }

data class JournalLinkRow(
    val accountId: String,
    val ownerKey: String,
    val entityType: String,
    val localEntityId: String,
    val externalId: String = ""
)
