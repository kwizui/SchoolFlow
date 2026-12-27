package app.schoolflow.diary

import kotlinx.serialization.Serializable
import java.time.LocalDate

/**
 * Supported school diary data providers in School Flow 1.8.
 * Designed for easy extension with additional regional electronic diaries in future releases.
 */
@Serializable
enum class DiaryProviderId(val wireId: String, val displayName: String, val shortLabel: String) {
    MESH("mesh", "МЭШ (Москва)", "МЭШ"),
    MY_SCHOOL("my_school", "Моя школа", "Моя школа"),
    MANUAL("manual", "Ручной ввод", "Вручную"),
    FILE_IMPORT("file_import", "Импорт файла (JSON / CSV)", "Импорт"),
    MOCK("mock", "Синтетические данные (тест)", "Демо")
}

@Serializable
enum class DiaryAuthCapability {
    /** Official OAuth client ID is registered & configured -> ready to launch official sign-in page. */
    AUTHORIZED_READY,
    /** Requires official OAuth 2.0 / ESIA client registration from the service owner (no unauthorized bypass). */
    REQUIRES_OFFICIAL_CLIENT_REGISTRATION,
    /** No external authorization needed (local manual entry or user-exported file import). */
    NO_AUTH_REQUIRED,
    /** Synthetic test dataset for offline verification and UI preview (never disguised as live connection). */
    SYNTHETIC_DEMO_ONLY
}

@Serializable
enum class DiaryDataCapability {
    SCHEDULE,
    GRADES,
    WEIGHTED_AVERAGE,
    HOMEWORK,
    DIGITAL_HOMEWORK_CDZ,
    STUDY_MATERIALS,
    ATTENDANCE,
    PERIOD_FINAL_GRADES
}

data class DiaryProviderDescriptor(
    val id: DiaryProviderId,
    val displayName: String,
    val subtitle: String,
    val regionLabel: String,
    val officialAuthPageUrl: String?,
    val authCapability: DiaryAuthCapability,
    val availabilityNote: String,
    val capabilities: Set<DiaryDataCapability>,
    val supportsBackgroundSync: Boolean
)

@Serializable
enum class AttendanceStatus {
    PRESENT,
    ABSENT,
    LATE,
    EXCUSED,
    PLANNED
}

@Serializable
enum class PeriodGradeKind {
    QUARTER,
    TRIMESTER,
    SEMESTER,
    YEAR,
    FINAL
}

@Serializable
enum class StudyMaterialType {
    ATTACHMENT,
    CDZ,
    DOCUMENT,
    LINK,
    VIDEO,
    TEXTBOOK,
    TEST
}

@Serializable
data class DiaryStudentProfile(
    val externalStudentId: String,
    val displayName: String,
    val className: String = "",
    val schoolName: String = "",
    val regionLabel: String = ""
)

@Serializable
data class ExternalSubject(
    val externalId: String,
    val name: String,
    val listed: Boolean = false
)

@Serializable
data class ExternalLesson(
    val externalId: String,
    val subjectExternalId: String,
    val subjectName: String,
    val dateIso: String,
    val weekday: Int,
    val position: Int,
    val startMinute: Int,
    val endMinute: Int,
    val breakStartMinute: Int? = null,
    val breakEndMinute: Int? = null,
    val room: String = "",
    val teacher: String = "",
    val topic: String = "",
    val cancelled: Boolean = false,
    val replaced: Boolean = false,
    val replacementNote: String = "",
    val activityKind: String? = null,
    val scheduleItemId: String? = null,
    val teacherRef: String? = null
)

@Serializable
data class ExternalGrade(
    val externalId: String,
    val subjectExternalId: String,
    val subjectName: String,
    val value: Int,
    val weight: Double = 1.0,
    val dateIso: String,
    val typeName: String = "answer",
    val comment: String = "",
    val lessonExternalId: String? = null,
    val periodExternalId: String? = null,
    val periodName: String? = null,
    val textValue: String? = null,
    val workLabel: String? = null,
    val teacherName: String? = null,
    val lessonTopic: String? = null,
    val activityKind: String? = null
)

@Serializable
data class ExternalHomework(
    val externalId: String,
    val subjectExternalId: String,
    val subjectName: String,
    val title: String,
    val description: String = "",
    val dueDateIso: String,
    val isDone: Boolean = false,
    val isDigitalCdz: Boolean = false,
    val materials: List<ExternalStudyMaterial> = emptyList(),
    val body: String = "",
    val assignedAt: String? = null,
    val modifiedAt: String? = null,
    val lessonStartMinute: Int? = null,
    val activityKind: String? = null,
    val doneKnown: Boolean? = null
)

@Serializable
data class ExternalStudyMaterial(
    val externalId: String,
    val subjectExternalId: String,
    val subjectName: String = "",
    val homeworkExternalId: String? = null,
    val title: String,
    val materialType: StudyMaterialType = StudyMaterialType.DOCUMENT,
    val url: String = "",
    val status: String = "",
    val dueDateIso: String? = null,
    val lessonExternalId: String? = null
)

@Serializable
data class ExternalAttendance(
    val externalId: String,
    val dateIso: String,
    val subjectExternalId: String? = null,
    val subjectName: String = "",
    val lessonNumber: Int? = null,
    val status: AttendanceStatus,
    val arrivalTime: String = "",
    val departureTime: String = "",
    val reason: String = "",
    val lessonExternalId: String? = null,
    val isPlanned: Boolean = false,
    val absenceReasonId: String? = null,
    val source: String = ""
)

@Serializable
data class ExternalPeriodGrade(
    val externalId: String,
    val subjectExternalId: String,
    val subjectName: String,
    val periodName: String,
    val periodKind: PeriodGradeKind = PeriodGradeKind.QUARTER,
    val gradeValue: Int? = null,
    val weightedAverage: Double? = null,
    val startDateIso: String? = null,
    val endDateIso: String? = null,
    val periodExternalId: String? = null,
    val textValue: String? = null
)

@Serializable
data class ExternalAcademicPeriod(
    val externalId: String,
    val name: String,
    val kind: PeriodGradeKind = PeriodGradeKind.QUARTER,
    val startDateIso: String,
    val endDateIso: String,
    val isCurrent: Boolean = false,
    val orderIndex: Int = 0
)

@Serializable
data class ExternalHoliday(
    val externalId: String,
    val name: String,
    val startDateIso: String,
    val endDateIso: String,
    val kind: app.schoolflow.data.HolidayKind = app.schoolflow.data.HolidayKind.VACATION
)

/**
 * Canonical provider-independent school data bundle produced by any [SchoolDataProvider].
 */
@Serializable
data class DiarySyncBundle(
    val providerId: DiaryProviderId,
    val fetchedAtEpochMs: Long = System.currentTimeMillis(),
    val student: DiaryStudentProfile,
    val subjects: List<ExternalSubject> = emptyList(),
    val lessons: List<ExternalLesson> = emptyList(),
    val grades: List<ExternalGrade> = emptyList(),
    val homework: List<ExternalHomework> = emptyList(),
    val materials: List<ExternalStudyMaterial> = emptyList(),
    val attendance: List<ExternalAttendance> = emptyList(),
    val periodFinalGrades: List<ExternalPeriodGrade> = emptyList(),
    val academicPeriods: List<ExternalAcademicPeriod> = emptyList(),
    val holidays: List<ExternalHoliday> = emptyList(),
    val academicSystem: PeriodGradeKind? = null,
    val isSyntheticDemo: Boolean = false,
    @kotlinx.serialization.Transient val completeGradeFeed: CompleteGradeFeed? = null,
    @kotlinx.serialization.Transient val liveGradeFeed: Boolean = false,
    @kotlinx.serialization.Transient val scheduleWindow: DiaryDateRange? = null,
    @kotlinx.serialization.Transient val homeworkWindow: DiaryDateRange? = null,
    @kotlinx.serialization.Transient val attendanceWindow: DiaryDateRange? = null
)

sealed interface DiaryProviderError {
    val message: String

    data class AuthNotRegistered(
        val providerId: DiaryProviderId,
        override val message: String,
        val officialPortalUrl: String
    ) : DiaryProviderError

    data class Unauthorized(override val message: String) : DiaryProviderError
    data class RateLimited(override val message: String, val retryAfterSeconds: Int = 60) : DiaryProviderError
    data class NetworkUnavailable(override val message: String) : DiaryProviderError
    data class InvalidFormat(override val message: String) : DiaryProviderError
    data class ServiceUnavailable(override val message: String, val httpCode: Int = 503) : DiaryProviderError
}

sealed interface DiaryFetchResult {
    data class Success(val bundle: DiarySyncBundle) : DiaryFetchResult
    data class Failure(val error: DiaryProviderError) : DiaryFetchResult
}

data class DiarySyncOutcome(
    val accountId: String,
    val providerId: DiaryProviderId,
    val subjectsImported: Int = 0,
    val lessonsImported: Int = 0,
    val gradesAdded: Int = 0,
    val gradesUpdated: Int = 0,
    val gradesRemoved: Int = 0,
    val homeworkAdded: Int = 0,
    val homeworkUpdated: Int = 0,
    val materialsSynced: Int = 0,
    val attendanceSynced: Int = 0,
    val periodGradesSynced: Int = 0,
    val unchangedSkipped: Int = 0,
    val newGradesPreview: List<String> = emptyList(),
    val newHomeworkPreview: List<String> = emptyList(),
    val newGradeEntries: List<Pair<String, String>> = emptyList(),
    val newHomeworkEntries: List<Pair<String, String>> = emptyList(),
    val syncedAtEpochMs: Long = System.currentTimeMillis(),
    val error: DiaryProviderError? = null
) {
    val isSuccess: Boolean get() = error == null
}

data class DiaryDateRange(
    val from: LocalDate,
    val to: LocalDate,
    val scheduleOnly: Boolean = false,
    val includeCurriculum: Boolean = false
)
