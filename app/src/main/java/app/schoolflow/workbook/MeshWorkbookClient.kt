package app.schoolflow.workbook

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.MeshAuthorizedHttp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authorized client for verified МЭШ Electronic Notebook endpoints:
 * - `api/ej/workbook/v1/workBook/latest`
 * - `api/ej/workbook/v1/workBook/periods`
 * - `api/ej/workbook/v1/workBook/subjects/all` (school) / `workbook/subjects/all` (college)
 * - `api/ej/workbook/v1/workBook/subjects/{subject_id}`
 * - `api/ej/workbook/v1/workBook/work`
 * - `api/ej/attachments/v1/student_work` (create / variant / storage_access / attach files)
 */
@Singleton
class MeshWorkbookClient @Inject constructor(
    private val http: MeshAuthorizedHttp
) {
    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    data class StorageAccess(
        val fileUuid: String,
        val fileLink: String,
        val uploadToken: String
    )

    class WorkbookHttpException(
        val kind: WorkbookErrorKind,
        override val message: String,
        val retryable: Boolean = kind == WorkbookErrorKind.NETWORK_ERROR
    ) : IOException(message)

    private fun throwForHttpStatus(resp: MeshAuthorizedHttp.HttpResponse, fallback: String): Nothing {
        val kind = when {
            resp.statusCode == 401 -> WorkbookErrorKind.SESSION_EXPIRED
            resp.statusCode == 403 -> WorkbookErrorKind.FORBIDDEN
            resp.statusCode == 429 || resp.blockedByGate -> WorkbookErrorKind.RATE_LIMITED
            else -> WorkbookErrorKind.NETWORK_ERROR
        }
        val msg = when (kind) {
            WorkbookErrorKind.SESSION_EXPIRED -> "Сессия МЭШ истекла. Выполните вход заново."
            WorkbookErrorKind.FORBIDDEN -> "Доступ к электронным тетрадям ограничен для этого аккаунта."
            WorkbookErrorKind.RATE_LIMITED -> "Слишком много запросов к МЭШ. Повторите через минуту."
            else -> fallback
        }
        // Only 5xx / unknown statuses are temporary and worth retrying automatically; 4xx client errors are not.
        val retryable = kind == WorkbookErrorKind.NETWORK_ERROR && resp.statusCode !in 400..499
        throw WorkbookHttpException(kind, msg, retryable = retryable)
    }

    suspend fun fetchLatestWorks(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext
    ): List<WorkbookWorkSummary> {
        if (ctx.personGuid.isBlank()) return emptyList()
        val url = "${http.baseUrl()}/api/ej/workbook/v1/workBook/latest?personId=${enc(ctx.personGuid)}"
        val resp = http.requestJson(
            account = account,
            url = url,
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            allowGateFallback = true
        )
        if (!resp.isSuccessful) {
            if (resp.statusCode == 404) return emptyList()
            throwForHttpStatus(resp, "Не удалось загрузить последние работы.")
        }
        val arr = resp.element as? JsonArray
            ?: throw WorkbookHttpException(WorkbookErrorKind.NETWORK_ERROR, "Сервер МЭШ вернул некорректный ответ.")
        return parseWorkSummaries(arr)
    }

    suspend fun fetchPeriods(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext
    ): List<WorkbookPeriod> {
        val url = "${http.baseUrl()}/api/ej/workbook/v1/workBook/periods"
        val resp = http.requestJson(
            account = account,
            url = url,
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            allowGateFallback = true
        )
        if (!resp.isSuccessful) {
            if (resp.statusCode == 404) return emptyList()
            throwForHttpStatus(resp, "Не удалось загрузить учебные периоды.")
        }
        val arr = resp.element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("id")
            if (id.isBlank()) return@mapNotNull null
            WorkbookPeriod(
                id = id,
                name = o.str("name"),
                startDate = o.str("startDate"),
                endDate = o.str("endDate")
            )
        }
    }

    suspend fun fetchSubjects(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext
    ): List<WorkbookSubject> {
        if (ctx.personGuid.isBlank()) {
            throw WorkbookHttpException(WorkbookErrorKind.NO_PROFILE, "Профиль учащегося МЭШ не найден.")
        }
        val path = if (ctx.isCollege) "workbook/subjects/all" else "workBook/subjects/all"
        val url = "${http.baseUrl()}/api/ej/workbook/v1/$path?personId=${enc(ctx.personGuid)}"
        val resp = http.requestJson(
            account = account,
            url = url,
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            allowGateFallback = true
        )
        if (!resp.isSuccessful) {
            if (resp.statusCode == 404) return emptyList()
            throwForHttpStatus(resp, "Не удалось загрузить список предметов.")
        }
        val arr = resp.element as? JsonArray
            ?: throw WorkbookHttpException(WorkbookErrorKind.NETWORK_ERROR, "Сервер МЭШ вернул некорректный ответ.")
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.long("id") ?: return@mapNotNull null
            val name = o.str("name")
            if (id <= 0L || name.isBlank()) return@mapNotNull null
            WorkbookSubject(id = id, name = name)
        }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
    }

    suspend fun fetchSubjectWorks(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext,
        subjectId: Long,
        startDate: String,
        endDate: String
    ): List<WorkbookWorkSummary> {
        if (ctx.personGuid.isBlank() || subjectId <= 0L) return emptyList()
        val url = "${http.baseUrl()}/api/ej/workbook/v1/workBook/subjects/$subjectId" +
            "?personId=${enc(ctx.personGuid)}&startDate=${enc(startDate)}&endDate=${enc(endDate)}"
        val resp = http.requestJson(
            account = account,
            url = url,
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            allowGateFallback = true
        )
        if (!resp.isSuccessful) {
            if (resp.statusCode == 404) return emptyList()
            throwForHttpStatus(resp, "Не удалось загрузить работы по предмету.")
        }
        val arr = resp.element as? JsonArray
            ?: throw WorkbookHttpException(WorkbookErrorKind.NETWORK_ERROR, "Сервер МЭШ вернул некорректный ответ.")
        return parseWorkSummaries(arr, fallbackSubjectId = subjectId)
    }

    suspend fun fetchWorkDetail(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext,
        lessonScheduleItemId: Long,
        workType: WorkbookWorkType
    ): WorkbookWorkDetail? {
        if (ctx.personGuid.isBlank() || lessonScheduleItemId <= 0L) return null
        val url = "${http.baseUrl()}/api/ej/workbook/v1/workBook/work" +
            "?personId=${enc(ctx.personGuid)}&workType=${enc(workType.apiValue)}&lessonScheduleItemId=$lessonScheduleItemId"
        val resp = http.requestJson(
            account = account,
            url = url,
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            allowGateFallback = true
        )
        if (resp.statusCode == 404) return null
        if (!resp.isSuccessful) {
            // Only a definitive 404 means "no such work". Everything else is a failure that must NOT be
            // interpreted (or cached) as an empty/missing work.
            if (resp.blockedByGate) throw WorkbookHttpException(WorkbookErrorKind.RATE_LIMITED, "Сервер временно недоступен. Попробуйте немного позже.")
            throwForHttpStatus(resp, "Сервер МЭШ временно недоступен (код ${resp.statusCode}).")
        }
        val obj = resp.element as? JsonObject
            ?: throw WorkbookHttpException(WorkbookErrorKind.NETWORK_ERROR, "Сервер МЭШ вернул некорректный ответ.")
        val detail = parseWorkDetail(obj)
        return detail.takeIf { it.studentWorkId > 0L || it.hasDisplayableContent }
    }

    suspend fun createStudentWork(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext,
        lessonScheduleItemId: Long,
        workType: WorkbookWorkType,
        variant: Int?
    ): Long {
        val ejPrefix = if (ctx.isCollege) "api/profeducation" else "api/ej"
        val body = buildJsonObject {
            put("lesson_schedule_item_id", lessonScheduleItemId)
            put("student_profile_id", ctx.studentId)
            put("work_type", workType.apiValue)
            if (variant != null && variant > 0) put("variant", variant)
        }.toString()
        val resp = http.requestJson(
            account = account,
            url = "${http.baseUrl()}/$ejPrefix/attachments/v1/student_work",
            method = "POST",
            jsonBody = body,
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            includeClientType = false
        )
        if (!resp.isSuccessful) {
            val friendly = when (resp.statusCode) {
                400, 403, 404, 422 -> "Для этого урока отправка работы сейчас недоступна."
                401 -> "Необходимо заново войти в аккаунт МЭШ."
                else -> "Не удалось подготовить отправку работы. Попробуйте позже."
            }
            throw IOException(friendly)
        }
        val id = (resp.element as? JsonObject)?.long("id")
            ?: throw IOException("Для этого урока отправка работы сейчас недоступна.")
        return id
    }

    suspend fun updateStudentWorkVariant(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext,
        studentWorkId: Long,
        variant: Int
    ) {
        val ejPrefix = if (ctx.isCollege) "api/profeducation" else "api/ej"
        val body = buildJsonObject { put("variant", variant) }.toString()
        http.requestJson(
            account = account,
            url = "${http.baseUrl()}/$ejPrefix/attachments/v1/student_work/$studentWorkId/variant",
            method = "PUT",
            jsonBody = body,
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            includeClientType = false,
            allowGateFallback = true
        )
    }

    suspend fun requestStorageAccess(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext,
        studentWorkId: Long
    ): StorageAccess {
        val ejPrefix = if (ctx.isCollege) "api/profeducation" else "api/ej"
        val resp = http.requestJson(
            account = account,
            url = "${http.baseUrl()}/$ejPrefix/attachments/v1/files/by_student_work/$studentWorkId/storage_access",
            method = "POST",
            jsonBody = "{}",
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            includeClientType = false
        )
        if (!resp.isSuccessful) {
            throw IOException("Не удалось загрузить файл. Попробуйте ещё раз.")
        }
        val o = resp.element as? JsonObject
        val uuid = o?.str("file_uuid").orEmpty()
        val link = o?.str("file_link").orEmpty()
        val tok = o?.str("token").orEmpty()
        if (uuid.isBlank() || link.isBlank() || tok.isBlank()) {
            throw IOException("Сервис загрузки сейчас недоступен.")
        }
        return StorageAccess(uuid, link, tok)
    }

    suspend fun uploadBytes(
        storage: StorageAccess,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ) {
        val (code, _) = http.uploadMultipart(
            url = storage.fileLink,
            bearerToken = storage.uploadToken,
            fieldName = "content",
            fileName = fileName,
            mimeType = mimeType,
            bytes = bytes
        )
        if (code !in 200..299) {
            throw IOException("Не удалось отправить файл. Проверьте подключение и повторите попытку.")
        }
    }

    suspend fun attachUploadedFiles(
        account: DiaryAccountEntity,
        ctx: MeshAuthorizedHttp.MeshStudentContext,
        studentWorkId: Long,
        files: List<WorkbookDraftFile>
    ) {
        val ejPrefix = if (ctx.isCollege) "api/profeducation" else "api/ej"
        val payload = buildJsonObject {
            put("files", buildJsonArray {
                files.forEachIndexed { idx, file ->
                    val uuid = file.uploadedFileUuid ?: return@forEachIndexed
                    add(buildJsonObject {
                        put("file_uuid", uuid)
                        put("file_name", file.fileName)
                        put("order_number", idx + 1)
                        put("size", file.sizeBytes)
                        put("extension", file.extension.ifBlank { "bin" })
                    })
                }
            })
        }.toString()
        val resp = http.requestJson(
            account = account,
            url = "${http.baseUrl()}/$ejPrefix/attachments/v1/files/by_student_work/$studentWorkId",
            method = "POST",
            jsonBody = payload,
            profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
            subsystem = ctx.subsystem,
            roleIdHeader = ctx.roleId,
            includeClientType = false
        )
        if (!resp.isSuccessful) {
            throw IOException("Не удалось прикрепить файлы к уроку. Попробуйте снова.")
        }
    }

    internal fun parseWorkSummaries(arr: JsonArray, fallbackSubjectId: Long = 0L): List<WorkbookWorkSummary> =
        arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val workId = o.long("studentWorkId") ?: 0L
            val lessonId = o.long("lessonScheduleItemId") ?: 0L
            if (workId <= 0L && lessonId <= 0L) return@mapNotNull null
            val subjObj = o["subject"] as? JsonObject
            WorkbookWorkSummary(
                studentWorkId = workId,
                lessonScheduleItemId = lessonId,
                lessonDate = o.str("lessonDate"),
                lessonTopic = o.str("lessonTopic").takeIf { it.isNotBlank() },
                subjectId = subjObj?.long("id") ?: fallbackSubjectId,
                subjectName = subjObj?.str("name").orEmpty(),
                workType = WorkbookWorkType.fromRaw(o.str("workType")),
                marks = parseMarks(o["marks"] as? JsonArray)
            )
        }.sortedByDescending { it.lessonDate }

    internal fun parseWorkDetail(o: JsonObject): WorkbookWorkDetail {
        val rawTask = parseFiles(o["taskFiles"] as? JsonArray)
        val rawWork = parseFiles(o["workFiles"] as? JsonArray)
        val isArchived = rawTask.any { it.isArchived } || rawWork.any { it.isArchived }
        val comment = o.str("teacherComment").ifBlank { o.str("comment") }.takeIf { it.isNotBlank() }
        val status = o.str("statusName").ifBlank { o.str("checkStatus") }.takeIf { it.isNotBlank() }
        return WorkbookWorkDetail(
            studentWorkId = o.long("studentWorkId") ?: 0L,
            lessonScheduleItemId = o.long("lessonScheduleItemId") ?: 0L,
            lessonDate = o.str("lessonDate"),
            lessonTopic = o.str("lessonTopic").takeIf { it.isNotBlank() },
            subjectName = o.str("subjectName"),
            workType = WorkbookWorkType.fromRaw(o.str("workType")),
            isArchived = isArchived,
            teacherComment = comment,
            statusLabel = status,
            marks = parseMarks(o["marks"] as? JsonArray),
            workFiles = if (isArchived) emptyList() else rawWork,
            taskFiles = if (isArchived) emptyList() else rawTask,
            cachedAtMs = System.currentTimeMillis()
        )
    }

    private fun parseMarks(arr: JsonArray?): List<WorkbookMark> =
        arr.orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val vals = (o["values"] as? JsonArray).orEmpty().mapNotNull { vel ->
                val vo = vel as? JsonObject ?: return@mapNotNull null
                val origin = vo.str("gradeOrigin")
                if (origin.isBlank()) null else WorkbookMarkValue(
                    gradeOrigin = origin,
                    criterionName = vo.str("criterionName").takeIf { it.isNotBlank() }
                )
            }
            val weight = o.dbl("weight") ?: o.dbl("markWeight") ?: o.dbl("coefficient")
            WorkbookMark(
                id = o.long("id") ?: 0L,
                gradeSystemType = o.str("gradeSystemType"),
                isPoint = o.bool("isPoint") ?: false,
                pointDate = o.str("pointDate").takeIf { it.isNotBlank() },
                weight = weight?.takeIf { it > 0.0 },
                values = vals
            )
        }

    private fun parseFiles(arr: JsonArray?): List<WorkbookFile> =
        arr.orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            WorkbookFile(
                fileUuid = o.str("fileUuid"),
                fileName = o.str("fileName"),
                size = o.long("size") ?: 0L,
                extension = o.str("extension"),
                orderNumber = o.int("orderNumber") ?: 0,
                fileLink = o.str("fileLink"),
                createdAt = o.str("createdAt"),
                isArchived = o.bool("isArchived") ?: false
            )
        }.sortedBy { it.orderNumber }

    private fun JsonObject.str(key: String): String =
        (get(key) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.long(key: String): Long? {
        val prim = get(key) as? JsonPrimitive ?: return null
        return prim.longOrNull ?: prim.contentOrNull?.trim()?.toLongOrNull()
    }

    private fun JsonObject.int(key: String): Int? {
        val prim = get(key) as? JsonPrimitive ?: return null
        return prim.intOrNull ?: prim.contentOrNull?.trim()?.toIntOrNull()
    }

    private fun JsonObject.bool(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.dbl(key: String): Double? {
        val prim = get(key) as? JsonPrimitive ?: return null
        return prim.doubleOrNull ?: prim.contentOrNull?.trim()?.replace(',', '.')?.toDoubleOrNull()
    }
}
