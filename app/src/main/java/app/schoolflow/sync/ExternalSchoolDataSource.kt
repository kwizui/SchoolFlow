package app.schoolflow.sync

import java.time.LocalDate

/**
 * Extensible external school data source architecture prepared for School Flow 1.7
 * (including future МЭШ integration for schedule, grades, and homework).
 *
 * Version 1.7.3 Alpha intentionally does NOT implement МЭШ authentication or prompt for
 * school account credentials. Future connectors must use official supported auth
 * mechanisms (OAuth / official tokens) stored strictly in local encrypted storage in 1.8.
 */
enum class ExternalSourceId(val wireId: String) {
    MANUAL_LOCAL("manual_local"),
    MES_MOSCOW("mes_moscow_1_7"),
    CUSTOM_EXTENSIBLE("custom_extensible")
}

enum class ExternalSourceStatus {
    ACTIVE,
    PLANNED_1_7,
    DISABLED
}

enum class ExternalAuthMechanism {
    NONE,
    OFFICIAL_OAUTH_PKCE,
    OFFICIAL_TOKEN_EXCHANGE
}

enum class SyncCapability {
    SCHEDULE,
    GRADES,
    HOMEWORK
}

data class ExternalSourceDescriptor(
    val id: ExternalSourceId,
    val displayName: String,
    val description: String,
    val status: ExternalSourceStatus,
    val authMechanism: ExternalAuthMechanism,
    val capabilities: Set<SyncCapability>,
    val supportsAuthenticationInCurrentVersion: Boolean
)

data class ExternalLessonRecord(
    val weekday: Int,
    val position: Int,
    val subjectName: String,
    val startMinute: Int?,
    val endMinute: Int?,
    val room: String = "",
    val teacher: String = ""
)

data class ExternalGradeRecord(
    val externalId: String,
    val subjectName: String,
    val value: Int,
    val weight: Double = 1.0,
    val date: LocalDate,
    val workType: String = "",
    val comment: String = ""
)

data class ExternalHomeworkRecord(
    val externalId: String,
    val subjectName: String,
    val title: String,
    val description: String,
    val dueDate: LocalDate
)

sealed interface ExternalSyncResult<out T> {
    data class Success<T>(val items: List<T>, val syncedAtEpochMs: Long) : ExternalSyncResult<T>
    data class NotConfigured(val reason: String) : ExternalSyncResult<Nothing>
    data class UnsupportedInVersion(val targetVersion: String, val message: String) : ExternalSyncResult<Nothing>
    data class Failure(val message: String, val recoverable: Boolean = true) : ExternalSyncResult<Nothing>
}

/**
 * Contract for local secure token persistence (Android Keystore / Encrypted storage)
 * to be wired when an official external OAuth/token mechanism is enabled in 1.7+.
 */
interface SecureTokenVault {
    suspend fun readAccessToken(sourceId: ExternalSourceId): String?
    suspend fun writeAccessToken(sourceId: ExternalSourceId, token: String, expiresAtEpochMs: Long)
    suspend fun clearTokens(sourceId: ExternalSourceId)
}

interface ExternalScheduleSource {
    suspend fun fetchSchedule(fromDate: LocalDate, toDate: LocalDate): ExternalSyncResult<ExternalLessonRecord>
}

interface ExternalGradesSource {
    suspend fun fetchGrades(fromDate: LocalDate, toDate: LocalDate): ExternalSyncResult<ExternalGradeRecord>
}

interface ExternalHomeworkSource {
    suspend fun fetchHomework(fromDate: LocalDate, toDate: LocalDate): ExternalSyncResult<ExternalHomeworkRecord>
}

interface ExternalSchoolDataSource : ExternalScheduleSource, ExternalGradesSource, ExternalHomeworkSource {
    val descriptor: ExternalSourceDescriptor
}

/**
 * Placeholder connector defining the planned МЭШ integration boundary for School Flow 1.8.
 * Does NOT perform authentication, does NOT store passwords, and does NOT execute network calls in 1.7.3 Alpha.
 */
class MesPlannedDataSource : ExternalSchoolDataSource {
    override val descriptor = ExternalSourceDescriptor(
        id = ExternalSourceId.MES_MOSCOW,
        displayName = "МЭШ (запланировано в 1.7)",
        description = "Синхронизация расписания, актуальных оценок и домашних заданий через официальный поддерживаемый механизм авторизации с локальным защищённым хранением токенов.",
        status = ExternalSourceStatus.PLANNED_1_7,
        authMechanism = ExternalAuthMechanism.OFFICIAL_OAUTH_PKCE,
        capabilities = setOf(SyncCapability.SCHEDULE, SyncCapability.GRADES, SyncCapability.HOMEWORK),
        supportsAuthenticationInCurrentVersion = false
    )

    private fun planned(): ExternalSyncResult.UnsupportedInVersion =
        ExternalSyncResult.UnsupportedInVersion(
            targetVersion = "1.8",
            message = "Интеграция с МЭШ запланирована в School Flow 1.8. В текущей версии 1.7.3 Alpha авторизация отключена и логины/пароли не запрашиваются."
        )

    override suspend fun fetchSchedule(fromDate: LocalDate, toDate: LocalDate) = planned()
    override suspend fun fetchGrades(fromDate: LocalDate, toDate: LocalDate) = planned()
    override suspend fun fetchHomework(fromDate: LocalDate, toDate: LocalDate) = planned()
}

object ExternalDataSourceRegistry {
    private val sources: List<ExternalSchoolDataSource> = listOf(
        MesPlannedDataSource()
    )

    fun allSources(): List<ExternalSchoolDataSource> = sources
    fun byId(id: ExternalSourceId): ExternalSchoolDataSource? = sources.firstOrNull { it.descriptor.id == id }
}
