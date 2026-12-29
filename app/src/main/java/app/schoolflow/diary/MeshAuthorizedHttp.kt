package app.schoolflow.diary

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.session.AuthenticationErrorHandler
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.RequestGateResult
import app.schoolflow.diary.session.SessionValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Shared authorized МЭШ HTTP client reused by Electronic Notebooks, Moskvenok/Meals,
 * and Olympiads modules. Enforces single-flight OAuth refresh, host rate-limit permits,
 * bounded timeouts, and safe redacted errors without duplicating networking logic.
 */
@Singleton
class MeshAuthorizedHttp @Inject constructor(
    private val tokenStorage: DiaryTokenStorage,
    private val oauthManager: DiaryOAuthManager,
    baseHttpClient: OkHttpClient
) {
    val json: Json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .callTimeout(55, TimeUnit.SECONDS)
        .build()

    @Volatile
    internal var baseUrlOverride: String? = null

    @Volatile
    internal var oauthManagerOverride: DiaryOAuthManager? = null

    private val profileCacheMutex = Mutex()
    private val profileCache = ConcurrentHashMap<String, Pair<Long, MeshStudentContext>>()

    data class MeshStudentContext(
        val accountId: String,
        val profileId: Long,
        val studentId: Long,
        val personGuid: String,
        val roleId: String = "1",
        val subsystem: String = "familymp",
        val isCollege: Boolean = false,
        val contractId: Long? = null,
        val schoolName: String = "",
        val className: String = "",
        val fullName: String = ""
    )

    data class HttpResponse(
        val statusCode: Int,
        val body: String,
        val element: JsonElement?,
        val retryAfter: String? = null,
        val blockedByGate: Boolean = false
    ) {
        val isSuccessful: Boolean get() = !blockedByGate && statusCode in 200..299
    }

    fun baseUrl(): String = (baseUrlOverride ?: "https://school.mos.ru").trimEnd('/')

    private fun effectiveOAuth(): DiaryOAuthManager? = oauthManagerOverride ?: oauthManager

    suspend fun resolveTokens(account: DiaryAccountEntity, force: Boolean = false, failedToken: String? = null): DiaryOAuthTokens {
        val mgr = effectiveOAuth()
        if (mgr != null) {
            val provider = DiaryProviderId.entries.firstOrNull { it.name == account.providerId } ?: DiaryProviderId.MESH
            val res = mgr.refreshTokensSafely(
                accountId = account.id,
                providerId = provider,
                accountDisplayName = account.displayName,
                force = force,
                failedAccessToken = failedToken,
                allowGlobalLogout = false
            )
            return (res as? DiaryAuthExchangeResult.Success)?.tokens
                ?: throw IOException("Необходимо заново войти в аккаунт МЭШ.")
        }
        return when (val loaded = tokenStorage.loadTokensResult(account.id)) {
            is DiaryTokenLoadResult.Loaded -> loaded.tokens
            is DiaryTokenLoadResult.StorageError -> throw IOException("Хранилище сессии временно недоступно.")
            DiaryTokenLoadResult.Missing -> throw IOException("Выполните вход в МЭШ.")
        }
    }

    suspend fun requestJson(
        account: DiaryAccountEntity,
        url: String,
        method: String = "GET",
        jsonBody: String? = null,
        profileIdHeader: String? = null,
        subsystem: String = "familymp",
        roleIdHeader: String? = null,
        includeClientType: Boolean = true,
        allowGateFallback: Boolean = false
    ): HttpResponse = withContext(Dispatchers.IO) {
        val gate = RequestCoordinator.shared.checkAllowed(url, accountId = account.id)
        if (gate is RequestGateResult.Blocked) {
            if (!allowGateFallback) {
                throw IOException("Сервер временно недоступен. Попробуйте немного позже.")
            }
            return@withContext HttpResponse(429, "", null, blockedByGate = true)
        }

        val tokens = resolveTokens(account)
        val effProfile = profileIdHeader?.takeIf { it.isNotBlank() } ?: tokens.profileId
        val first = executeCall(url, tokens.accessToken, effProfile, method, jsonBody, subsystem, roleIdHeader, includeClientType)

        if (AuthenticationErrorHandler.isAccountRestrictionResponse(first.statusCode, first.body)) {
            RequestCoordinator.shared.recordAccountRestriction(url, first.retryAfter, accountId = account.id)
            if (!allowGateFallback) throw IOException("Доступ временно ограничен. Попробуйте позже.")
            return@withContext first.copy(blockedByGate = true)
        }
        if (first.statusCode == 429) {
            RequestCoordinator.shared.recordRateLimit(url, first.retryAfter, accountId = account.id)
            if (!allowGateFallback) throw IOException("Слишком много запросов. Повторите через минуту.")
            return@withContext first.copy(blockedByGate = true)
        }
        if (first.statusCode == 401) {
            val refreshed = runCatching { resolveTokens(account, force = true, failedToken = tokens.accessToken) }
                .getOrNull() ?: return@withContext first
            val second = executeCall(
                url,
                refreshed.accessToken,
                effProfile.ifBlank { refreshed.profileId },
                method,
                jsonBody,
                subsystem,
                roleIdHeader,
                includeClientType
            )
            if (AuthenticationErrorHandler.isAccountRestrictionResponse(second.statusCode, second.body)) {
                RequestCoordinator.shared.recordAccountRestriction(url, second.retryAfter, accountId = account.id)
                if (!allowGateFallback) throw IOException("Доступ временно ограничен. Попробуйте позже.")
                return@withContext second.copy(blockedByGate = true)
            }
            if (second.statusCode == 429) {
                RequestCoordinator.shared.recordRateLimit(url, second.retryAfter, accountId = account.id)
                if (!allowGateFallback) throw IOException("Слишком много запросов. Повторите через минуту.")
                return@withContext second.copy(blockedByGate = true)
            }
            return@withContext second
        }
        first
    }

    private suspend fun executeCall(
        url: String,
        accessToken: String,
        profileId: String,
        method: String,
        jsonBody: String?,
        subsystem: String,
        roleIdHeader: String?,
        includeClientType: Boolean
    ): HttpResponse = RequestCoordinator.shared.withHostPermit(url) {
        val clean = DiaryTokenUtils.normalizeRawToken(accessToken)
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $clean")
            .header("Accept", "application/json")
            .header("X-Mes-Subsystem", subsystem)
        if (includeClientType) reqBuilder.header("client-type", "diary-mobile")
        if (profileId.isNotBlank()) reqBuilder.header("Profile-Id", profileId)
        if (!roleIdHeader.isNullOrBlank()) reqBuilder.header("x-mes-roleid", roleIdHeader)

        when (method.uppercase()) {
            "POST" -> reqBuilder.post((jsonBody ?: "{}").toRequestBody(jsonMedia))
            "PUT" -> reqBuilder.put((jsonBody ?: "{}").toRequestBody(jsonMedia))
            "PATCH" -> reqBuilder.patch((jsonBody ?: "{}").toRequestBody(jsonMedia))
            "DELETE" -> if (jsonBody != null) reqBuilder.delete(jsonBody.toRequestBody(jsonMedia)) else reqBuilder.delete()
            else -> reqBuilder.get()
        }

        http.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val parsed = if (resp.code in 200..299 && raw.isNotBlank()) {
                runCatching { json.parseToJsonElement(raw) }.getOrNull()
            } else null
            HttpResponse(resp.code, raw, parsed, resp.header("Retry-After"))
        }
    }

    suspend fun uploadMultipart(
        url: String,
        bearerToken: String,
        fieldName: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://", ignoreCase = true) && baseUrlOverride == null) {
            throw IOException("Небезопасный адрес загрузки.")
        }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(fieldName, fileName, bytes.toRequestBody(mimeType.toMediaType()))
            .build()
        val req = Request.Builder()
            .url(url)
            .post(body)
            .header("Authorization", "Bearer ${DiaryTokenUtils.normalizeRawToken(bearerToken)}")
            .build()
        http.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    suspend fun downloadToFile(
        account: DiaryAccountEntity,
        url: String,
        destFile: File,
        maxBytes: Long = 25L * 1024L * 1024L
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val isAllowedScheme = url.startsWith("https://", ignoreCase = true) ||
                (baseUrlOverride != null && url.startsWith("http://127.0.0.1:", ignoreCase = true))
            if (!isAllowedScheme) throw IOException("Недопустимая ссылка на файл.")
            val tokens = resolveTokens(account)
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${DiaryTokenUtils.normalizeRawToken(tokens.accessToken)}")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("Не удалось скачать файл.")
                val stream = resp.body?.byteStream() ?: throw IOException("Пустой файл.")
                destFile.parentFile?.mkdirs()
                val tmp = File(destFile.parentFile, "${destFile.name}.part")
                val expected = resp.body?.contentLength() ?: -1L
                var total = 0L
                try {
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = stream.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) throw IOException("Файл слишком большой.")
                            out.write(buf, 0, n)
                        }
                    }
                    if (total <= 0L) throw IOException("Пустой файл.")
                    // A truncated body must never be promoted to the final file (it would be served forever).
                    if (expected > 0L && total != expected) throw IOException("Файл загружен не полностью.")
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
                if (destFile.exists()) destFile.delete()
                if (!tmp.renameTo(destFile)) {
                    tmp.copyTo(destFile, overwrite = true)
                    tmp.delete()
                }
                destFile
            }
        }
    }

    suspend fun resolveStudentContext(
        account: DiaryAccountEntity,
        forceRefresh: Boolean = false
    ): MeshStudentContext = profileCacheMutex.withLock {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            profileCache[account.id]?.takeIf { now - it.first < PROFILE_TTL_MS }?.let { return@withLock it.second }
        }
        val tokens = resolveTokens(account)
        val roleIds = DiaryTokenUtils.extractRoleIds(tokens.accessToken)
        val isCollege = "32" in roleIds
        val roleId = when {
            isCollege -> "32"
            "2" in roleIds && "1" !in roleIds -> "2"
            else -> "1"
        }
        val subsystem = if (isCollege) "familypom" else "familymp"
        val profileUrl = "${baseUrl()}/api/family/mobile/v1/profile"
        val resp = requestJson(account, profileUrl, subsystem = subsystem, roleIdHeader = roleId, allowGateFallback = true)
        val root = resp.element as? JsonObject
        val children = root?.get("children") as? JsonArray
        val targetId = account.externalStudentId.trim()
        val child = if (targetId.isNotBlank()) {
            children.orEmpty().mapNotNull { it as? JsonObject }.firstOrNull { obj ->
                obj.str("id") == targetId ||
                    obj.str("student_id") == targetId ||
                    obj.str("profile_id") == targetId
            } ?: if (!children.isNullOrEmpty()) {
                throw IOException("Не найден профиль выбранного ученика в ответе МЭШ.")
            } else null
        } else {
            children?.firstOrNull() as? JsonObject
        }

        val profileId = child?.long("id")
            ?: child?.long("profile_id")
            ?: tokens.profileId.toLongOrNull()
            ?: account.externalStudentId.toLongOrNull()
            ?: 0L
        val studentId = child?.long("student_id") ?: child?.long("id") ?: profileId
        val guid = child?.str("contingent_guid").orEmpty()
            .ifBlank { child?.str("person_id").orEmpty() }
            .ifBlank { DiaryTokenUtils.extractPersonGuid(tokens.accessToken).orEmpty() }
        val contractId = child?.long("contract_id") ?: (root?.get("profile") as? JsonObject)?.long("contract_id")
        val schoolObj = child?.get("school") as? JsonObject
        val schoolName = schoolObj?.str("short_name").orEmpty().ifBlank { schoolObj?.str("name").orEmpty() }
        val className = child?.str("class_name").orEmpty()
        val fullName = listOf(
            child?.str("last_name").orEmpty(),
            child?.str("first_name").orEmpty()
        ).filter { it.isNotBlank() }.joinToString(" ").ifBlank { account.displayName }

        val ctx = MeshStudentContext(
            accountId = account.id,
            profileId = profileId,
            studentId = studentId,
            personGuid = guid,
            roleId = roleId,
            subsystem = subsystem,
            isCollege = isCollege,
            contractId = contractId,
            schoolName = schoolName,
            className = className,
            fullName = fullName
        )
        if (ctx.personGuid.isNotBlank() || ctx.profileId > 0L) {
            profileCache[account.id] = now to ctx
        }
        ctx
    }

    fun clearAccountCache(accountId: String) {
        profileCache.remove(accountId)
    }

    internal fun JsonObject.str(key: String): String =
        (get(key) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    internal fun JsonObject.long(key: String): Long? {
        val prim = get(key) as? JsonPrimitive ?: return null
        return prim.longOrNull ?: prim.contentOrNull?.trim()?.toLongOrNull()
    }

    internal fun JsonObject.int(key: String): Int? {
        val prim = get(key) as? JsonPrimitive ?: return null
        return prim.intOrNull ?: prim.contentOrNull?.trim()?.toIntOrNull()
    }

    companion object {
        private const val PROFILE_TTL_MS = 30 * 60_000L
    }
}
