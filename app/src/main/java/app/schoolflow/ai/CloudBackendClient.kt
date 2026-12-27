package app.schoolflow.ai

import app.schoolflow.BuildConfig
import app.schoolflow.data.AttachmentStore
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.ocr.ImportParsers
import app.schoolflow.ocr.ImportedHomeworkSchema
import app.schoolflow.ocr.ImportedScheduleSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class AiChatInputMessage(
    val role: String,
    val content: String,
    val imagePaths: List<String> = emptyList()
)

data class AiChatRequest(
    val mode: AiMode,
    val provider: AiProviderType,
    val profileId: String,
    val profileDisplayName: String = profileId,
    val modelId: String,
    val nativeApiModelId: String = modelId,
    val systemPrompt: String,
    val reasoningLevel: ReasoningLevel,
    val temperature: Float = 0.55f,
    val topP: Float = 0.92f,
    val maxOutputTokens: Int = 2048,
    val responseStyle: String = "",
    val explanationStructure: String = "",
    val messages: List<AiChatInputMessage>,
    val requestId: String = UUID.randomUUID().toString(),
    val isDeveloperPreview: Boolean = false,
    val taskKind: String? = null,
    val responseMimeType: String? = null
)

sealed interface AiStreamEvent {
    data class Delta(val text: String) : AiStreamEvent
    data class Done(
        val fullText: String,
        val inputTokens: Int,
        val outputTokens: Int,
        val effectiveReasoning: String,
        val actualEngineId: String,
        val latencyMs: Long,
        val backendKind: String = "cloud",
        val updatedQuota: CloudQuotaState? = null
    ) : AiStreamEvent
    data class Error(
        val message: String,
        val httpCode: Int? = null,
        val retryAfterSeconds: Long? = null,
        val updatedQuota: CloudQuotaState? = null
    ) : AiStreamEvent
}

interface AiProvider {
    val type: AiProviderType
    val displayName: String
    fun streamChat(request: AiChatRequest): Flow<AiStreamEvent>
    fun cancel()
}

data class BackendResult<T>(val value: T? = null, val error: String? = null, val httpCode: Int = 0)

data class ManagedUserSubscription(
    val userId: String,
    val username: String,
    val displayName: String,
    val tier: String,
    val licenseCategory: String,
    val expiresAtEpochMs: Long? = null,
    val isDeveloper: Boolean = false
)

/**
 * Pure request serializer shared by runtime networking and automated tests proving
 * that UI reasoning level and profile generation settings directly alter the outgoing API request.
 */
internal fun buildCloudChatPayload(
    request: AiChatRequest,
    imageEncoder: (String) -> String? = { path -> AttachmentStore.fileToBase64(path, maxDim = 1280) }
): JsonObject = buildJsonObject {
    put("profileId", request.profileId)
    put("profileDisplayName", request.profileDisplayName)
    put("provider", request.provider.name.lowercase())
    put("modelId", request.modelId)
    put("nativeApiModelId", request.nativeApiModelId)
    put("reasoningLevel", request.reasoningLevel.wireValue)
    put("geminiThinkingLevel", request.reasoningLevel.flashLiteWireValue)
    put("systemPrompt", request.systemPrompt)
    put("maxOutputTokens", request.maxOutputTokens)
    put("temperature", request.temperature.toDouble())
    put("topP", request.topP.toDouble())
    put("isDeveloperPreview", request.isDeveloperPreview)
    put("messages", buildJsonArray {
        request.messages.forEach { msg ->
            add(buildJsonObject {
                put("role", msg.role)
                put("content", msg.content)
                if (msg.imagePaths.isNotEmpty()) {
                    put("images", buildJsonArray {
                        msg.imagePaths.forEach { p ->
                            val b64 = imageEncoder(p)
                            if (b64 != null) {
                                add(buildJsonObject {
                                    put("mimeType", "image/jpeg")
                                    put("base64", b64)
                                })
                            }
                        }
                    })
                }
            })
        }
    })
}

@Singleton
class CloudBackendClient @Inject constructor(
    private val prefs: AiPreferences,
    baseHttpClient: OkHttpClient
) {
    constructor(prefs: AiPreferences) : this(prefs, OkHttpClient())

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = baseHttpClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val activeCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    @Volatile var sessionTokenProvider: (suspend () -> String?)? = null
    @Volatile var forceRefreshTokenProvider: (suspend (String?) -> String?)? = null

    internal suspend fun resolveBackendBaseUrl(): String? = baseUrl(prefs.snapshot())

    internal suspend fun resolveGatewayToken(): String? {
        val fromProvider = sessionTokenProvider?.invoke()?.takeIf { it.isNotBlank() }
        if (fromProvider != null) return fromProvider
        val s = prefs.snapshot()
        return s.account.token.takeIf { s.usesAccountQuota && it.isNotBlank() }
    }

    internal suspend fun forceRefreshGatewayToken(rejectedToken: String? = null): String? =
        forceRefreshTokenProvider?.invoke(rejectedToken)?.takeIf { it.isNotBlank() }

    private suspend fun resolveAuthToken(settings: AiSettingsState): String? =
        sessionTokenProvider?.invoke()?.takeIf { it.isNotBlank() }
            ?: settings.account.token.takeIf { it.isNotBlank() }

    fun cancelActiveCall() {
        val snapshot = activeCalls.toList()
        activeCalls.clear()
        snapshot.forEach { runCatching { it.cancel() } }
    }

    private fun baseUrl(settings: AiSettingsState): String? {
        if (!BuildConfig.IS_DEVELOPER_EDITION) return BuildConfig.DEFAULT_SERVER_URL
        val raw = settings.serverUrl.trim().ifBlank { DirectGeminiApiClient.DEFAULT_BACKEND_BASE_URL }.trimEnd('/')
        if (raw.startsWith("https://", ignoreCase = true)) return raw
        if (raw.startsWith("http://", ignoreCase = true)) {
            val host = runCatching { java.net.URI(raw).host?.lowercase().orEmpty() }.getOrDefault("")
            if (host == "127.0.0.1" || host == "localhost" || host == "10.0.2.2") return raw
        }
        return null
    }

    suspend fun checkHealth(): BackendResult<JsonObject> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Адрес сервера не указан.")
        executeJsonRequest(Request.Builder().url("$base/v1/health").get().build())
    }

    suspend fun register(email: String, password: String, displayName: String): BackendResult<AccountState> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Укажите адрес сервера School Flow в настройках.")
        val payload = buildJsonObject {
            put("email", email.trim())
            put("password", password)
            put("displayName", displayName.trim())
        }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/auth/register").post(payload.toString().toRequestBody(jsonMedia)).build()
        )
        handleAuthResponse(res)
    }

    suspend fun login(email: String, password: String): BackendResult<AccountState> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Укажите адрес сервера School Flow в настройках.")
        val payload = buildJsonObject {
            put("email", email.trim())
            put("password", password)
        }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/auth/login").post(payload.toString().toRequestBody(jsonMedia)).build()
        )
        handleAuthResponse(res)
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s)
        if (base != null && s.account.token.isNotBlank()) {
            runCatching {
                executeJsonRequest(
                    Request.Builder().url("$base/v1/auth/logout")
                        .addHeader("Authorization", "Bearer ${s.account.token}")
                        .post("{}".toRequestBody(jsonMedia)).build()
                )
            }
        }
        prefs.update {
            it.copy(
                account = AccountState(),
                quota = CloudQuotaState(),
                developerServerVerified = false,
                developerKeyPrefix = "",
                developerActivatedAtMs = 0L
            )
        }
    }

    suspend fun legacyOcrOperation(action: String, payload: JsonObject): BackendResult<JsonObject> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Облачный сервис School Flow недоступен.")
        val token = resolveAuthToken(s) ?: return@withContext BackendResult(error = "Войдите в аккаунт School Flow.")
        executeJsonRequest(
            Request.Builder().url("$base/v1/ai/ocr/$action")
                .addHeader("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(jsonMedia)).build()
        )
    }

    suspend fun acceptOperationQuota(body: JsonObject, ownerKey: String) {
        val updated = (body["quota"] as? JsonObject)?.let(::parseQuota) ?: return
        val entObj = body["entitlement"] as? JsonObject
        val devObj = body["developerKey"] as? JsonObject
        val serverDevActive = updated.tier == SubscriptionTier.DEVELOPER ||
            entObj?.get("developerKeyActive")?.jsonPrimitive?.booleanOrNull == true ||
            devObj?.get("active")?.jsonPrimitive?.booleanOrNull == true
        prefs.update { state ->
            if (state.currentOwnerKey != ownerKey) state
            else if (state.quota.serverTimeEpochMs > updated.serverTimeEpochMs && updated.serverTimeEpochMs > 0) state
            else {
                val effectiveTier = if (serverDevActive) SubscriptionTier.DEVELOPER else updated.tier
                val syncedQuota = if (serverDevActive) {
                    updated.copy(
                        tier = SubscriptionTier.DEVELOPER,
                        licenseCategory = SubscriptionTier.DEVELOPER.title,
                        dailyLimit = -1,
                        remainingToday = -1,
                        unlimitedDailyRequests = true,
                        experimentalProfiles = true,
                        allReasoningLevels = true,
                        cloudScheduleImport = true,
                        cloudHomeworkImport = true,
                        premiumWidgets = true
                    )
                } else updated
                val keepVerifiedDev = serverDevActive || (state.developerServerVerified && devObj == null && entObj == null && updated.tier == SubscriptionTier.DEVELOPER)
                state.copy(
                    account = state.account.copy(
                        tier = effectiveTier,
                        licenseCategory = syncedQuota.licenseCategory
                    ),
                    quota = syncedQuota,
                    developerServerVerified = if (devObj != null || entObj != null || serverDevActive) serverDevActive else keepVerifiedDev,
                    developerKeyPrefix = devObj?.get("keyPrefix")?.jsonPrimitive?.content
                        ?: entObj?.get("developerKeyPrefix")?.jsonPrimitive?.content
                        ?: state.developerKeyPrefix,
                    developerActivatedAtMs = devObj?.get("activatedAtEpochMs")?.jsonPrimitive?.longOrNull
                        ?: entObj?.get("developerActivatedAtEpochMs")?.jsonPrimitive?.longOrNull
                        ?: state.developerActivatedAtMs
                )
            }
        }
    }

    suspend fun refreshQuota(): BackendResult<CloudQuotaState> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Облачный сервис School Flow недоступен.")
        val token = resolveAuthToken(s)
        if (!s.account.signedIn || token == null) {
            return@withContext BackendResult(error = "Войдите в аккаунт для просмотра квоты и подписки.")
        }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/auth/me")
                .addHeader("Authorization", "Bearer $token")
                .get().build()
        )
        val obj = res.value ?: return@withContext BackendResult(error = res.error, httpCode = res.httpCode)
        val quotaObj = obj["quota"]?.jsonObject
        val userObj = obj["user"]?.jsonObject
        val devObj = obj["developerKey"]?.jsonObject
        val quota = quotaObj?.let(::parseQuota) ?: CloudQuotaState()
        prefs.update { curr ->
            if (curr.currentOwnerKey != s.currentOwnerKey || curr.serverUrl != s.serverUrl) return@update curr
            val rawTier = parseTier(userObj?.get("tier")?.jsonPrimitive?.content ?: quota.tier.name)
            val isDev = devObj?.get("active")?.jsonPrimitive?.booleanOrNull == true ||
                (rawTier == SubscriptionTier.DEVELOPER && (userObj?.get("isDeveloper")?.jsonPrimitive?.booleanOrNull != false))
            val tier = if (isDev) SubscriptionTier.DEVELOPER else rawTier
            val category = if (isDev) SubscriptionTier.DEVELOPER.title else (userObj?.get("licenseCategory")?.jsonPrimitive?.content ?: quota.licenseCategory)
            val syncedQuota = if (isDev) {
                quota.copy(
                    tier = SubscriptionTier.DEVELOPER,
                    licenseCategory = SubscriptionTier.DEVELOPER.title,
                    dailyLimit = -1,
                    remainingToday = -1,
                    unlimitedDailyRequests = true,
                    experimentalProfiles = true,
                    allReasoningLevels = true,
                    cloudScheduleImport = true,
                    cloudHomeworkImport = true,
                    premiumWidgets = true
                )
            } else quota
            curr.copy(
                account = curr.account.copy(tier = tier, licenseCategory = category),
                quota = syncedQuota,
                developerServerVerified = isDev,
                developerKeyPrefix = if (isDev) {
                    devObj?.get("keyPrefix")?.jsonPrimitive?.content
                        ?: userObj?.get("developerKeyPrefix")?.jsonPrimitive?.content
                        ?: curr.developerKeyPrefix
                } else "",
                developerActivatedAtMs = if (isDev) {
                    devObj?.get("activatedAtEpochMs")?.jsonPrimitive?.longOrNull
                        ?: userObj?.get("developerActivatedAt")?.jsonPrimitive?.longOrNull
                        ?: curr.developerActivatedAtMs
                } else 0L
            )
        }
        BackendResult(value = quota, httpCode = res.httpCode)
    }

    /**
     * Server-side activation of a Developer key. Never logs or persists the plaintext key.
     * Supports X-Idempotency-Key for safe retry without replay errors.
     */
    suspend fun activateDeveloperKey(
        rawKey: String,
        idempotencyKey: String = UUID.randomUUID().toString()
    ): BackendResult<String> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s)
            ?: return@withContext BackendResult(
                error = "Облачный сервис School Flow недоступен. Проверьте подключение к интернету."
            )
        val token = resolveAuthToken(s)
        if (!s.account.signedIn || token == null) {
            return@withContext BackendResult(
                error = "Войдите в аккаунт School Flow, чтобы активировать ключ доступа."
            )
        }
        val clean = rawKey.trim()
        val payload = buildJsonObject { put("key", clean) }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/developer-keys/activate")
                .addHeader("Authorization", "Bearer $token")
                .addHeader("X-Idempotency-Key", idempotencyKey)
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
        )
        val obj = res.value ?: return@withContext BackendResult(
            error = res.error?.replace(clean, "[REDACTED]"),
            httpCode = res.httpCode
        )
        val tier = parseTier(obj["tier"]?.jsonPrimitive?.content)
        val quota = obj["quota"]?.jsonObject?.let(::parseQuota)
        val prefix = obj["keyPrefix"]?.jsonPrimitive?.content.orEmpty()
        val activatedAt = obj["activatedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        val isDev = tier == SubscriptionTier.DEVELOPER
        prefs.update { curr ->
            curr.copy(
                account = curr.account.copy(tier = tier, licenseCategory = tier.title),
                quota = (quota ?: curr.quota).copy(
                    tier = tier,
                    licenseCategory = tier.title,
                    dailyLimit = if (isDev) -1 else (quota?.dailyLimit ?: curr.quota.dailyLimit),
                    remainingToday = if (isDev) -1 else (quota?.remainingToday ?: curr.quota.remainingToday),
                    unlimitedDailyRequests = isDev || (quota?.unlimitedDailyRequests == true),
                    experimentalProfiles = isDev || (quota?.experimentalProfiles == true),
                    allReasoningLevels = isDev || (quota?.allReasoningLevels == true),
                    cloudScheduleImport = true,
                    cloudHomeworkImport = true,
                    premiumWidgets = isDev || (quota?.premiumWidgets == true)
                ),
                developerServerVerified = isDev,
                developerKeyPrefix = prefix,
                developerActivatedAtMs = activatedAt,
                developerPreviewEnabled = isDev
            )
        }
        val msg = obj["message"]?.jsonPrimitive?.content ?: "Полный безлимитный доступ успешно активирован."
        BackendResult(value = msg, httpCode = res.httpCode)
    }

    suspend fun refreshDeveloperStatus(): BackendResult<Boolean> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s) ?: return@withContext BackendResult(value = s.developerServerVerified)
        if (!s.account.signedIn) {
            prefs.update { it.copy(developerServerVerified = false, developerKeyPrefix = "", developerActivatedAtMs = 0L) }
            return@withContext BackendResult(value = false)
        }
        // If session token is temporarily unavailable (e.g. offline), preserve cached verified status rather than wiping it!
        val token = resolveAuthToken(s) ?: return@withContext BackendResult(value = s.developerServerVerified)
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/developer-keys/status")
                .addHeader("Authorization", "Bearer $token")
                .get().build()
        )
        val obj = res.value ?: return@withContext BackendResult(value = s.developerServerVerified, error = res.error, httpCode = res.httpCode)
        val active = obj["active"]?.jsonPrimitive?.booleanOrNull == true
        val tier = if (active) SubscriptionTier.DEVELOPER else parseTier(obj["tier"]?.jsonPrimitive?.content)
        val quota = obj["quota"]?.jsonObject?.let(::parseQuota)
        prefs.update { curr ->
            if (curr.currentOwnerKey != s.currentOwnerKey) return@update curr
            val syncedQuota = (quota ?: curr.quota).let { q ->
                if (active) {
                    q.copy(
                        tier = SubscriptionTier.DEVELOPER,
                        licenseCategory = SubscriptionTier.DEVELOPER.title,
                        dailyLimit = -1,
                        remainingToday = -1,
                        unlimitedDailyRequests = true,
                        experimentalProfiles = true,
                        allReasoningLevels = true,
                        cloudScheduleImport = true,
                        cloudHomeworkImport = true,
                        premiumWidgets = true
                    )
                } else q
            }
            curr.copy(
                account = curr.account.copy(tier = tier, licenseCategory = tier.title),
                quota = syncedQuota,
                developerServerVerified = active,
                developerKeyPrefix = if (active) obj["keyPrefix"]?.jsonPrimitive?.content.orEmpty() else "",
                developerActivatedAtMs = if (active) obj["activatedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: curr.developerActivatedAtMs else 0L
            )
        }
        BackendResult(value = active, httpCode = res.httpCode)
    }

    suspend fun lookupUserSubscription(username: String): BackendResult<ManagedUserSubscription> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s)
            ?: return@withContext BackendResult(error = "Облачный сервис School Flow недоступен.")
        val token = resolveAuthToken(s)
        if (!s.account.signedIn || token == null) {
            return@withContext BackendResult(error = "Войдите в аккаунт School Flow.")
        }
        val clean = username.trim().removePrefix("@").lowercase()
        if (clean.length < 3) {
            return@withContext BackendResult(error = "Введите @логин (минимум 3 символа).")
        }
        val encoded = URLEncoder.encode(clean, Charsets.UTF_8.name())
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/developer/subscriptions/lookup?username=$encoded")
                .addHeader("Authorization", "Bearer $token")
                .get()
                .build()
        )
        val obj = res.value ?: return@withContext BackendResult(error = res.error, httpCode = res.httpCode)
        BackendResult(
            value = ManagedUserSubscription(
                userId = obj["userId"]?.jsonPrimitive?.content.orEmpty(),
                username = obj["username"]?.jsonPrimitive?.content.orEmpty(),
                displayName = obj["displayName"]?.jsonPrimitive?.content.orEmpty(),
                tier = obj["tier"]?.jsonPrimitive?.content.orEmpty(),
                licenseCategory = obj["licenseCategory"]?.jsonPrimitive?.content.orEmpty(),
                expiresAtEpochMs = obj["expiresAtEpochMs"]?.jsonPrimitive?.longOrNull,
                isDeveloper = obj["isDeveloper"]?.jsonPrimitive?.booleanOrNull == true
            ),
            httpCode = res.httpCode
        )
    }

    suspend fun grantUserSubscription(
        username: String,
        tier: String,
        durationDays: Int
    ): BackendResult<String> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s)
            ?: return@withContext BackendResult(error = "Облачный сервис School Flow недоступен.")
        val token = resolveAuthToken(s)
        if (!s.account.signedIn || token == null) {
            return@withContext BackendResult(error = "Войдите в аккаунт School Flow.")
        }
        val clean = username.trim().removePrefix("@").lowercase()
        if (clean.length < 3) {
            return@withContext BackendResult(error = "Введите @логин (минимум 3 символа).")
        }
        val payload = buildJsonObject {
            put("username", clean)
            put("tier", tier.trim().uppercase())
            put("durationDays", durationDays.coerceIn(0, 3650))
        }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/developer/subscriptions/grant")
                .addHeader("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
        )
        val obj = res.value ?: return@withContext BackendResult(error = res.error, httpCode = res.httpCode)
        val msg = obj["message"]?.jsonPrimitive?.content
            ?: "Тариф ${tier.trim().uppercase()} установлен для @$clean."
        BackendResult(value = msg, httpCode = res.httpCode)
    }

    /**
     * Runs server-side structural & consistency verification on a proposed ЦДЗ result.
     * Gracefully returns HTTP 404 when talking to an older backend (e.g. live 2.3.5-alpha).
     */
    suspend fun verifyCdzAnswer(payload: JsonObject): BackendResult<JsonObject> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Сервер недоступен.", httpCode = 0)
        val token = resolveAuthToken(s) ?: return@withContext BackendResult(error = "Сессия истекла.", httpCode = 401)
        val reqBody = payload.toString().toRequestBody(jsonMedia)
        var res = executeJsonRequest(
            Request.Builder().url("$base/v1/cdz/verify")
                .addHeader("Authorization", "Bearer $token")
                .post(reqBody).build()
        )
        if (res.httpCode == 401) {
            val fresh = forceRefreshTokenProvider?.invoke(token)?.takeIf { it.isNotBlank() && it != token }
            if (fresh != null) {
                res = executeJsonRequest(
                    Request.Builder().url("$base/v1/cdz/verify")
                        .addHeader("Authorization", "Bearer $fresh")
                        .post(reqBody).build()
                )
            }
        }
        res
    }

    suspend fun cloudCustomizeWidget(systemPrompt: String, userPrompt: String, requestId: String = UUID.randomUUID().toString()): BackendResult<String> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        if (!s.cloudEnabled) return@withContext BackendResult(error = "Облачные функции отключены в настройках.")
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Облачный сервис School Flow недоступен.")
        val token = resolveAuthToken(s)
        if (!s.account.signedIn || token == null) return@withContext BackendResult(error = "Войдите в аккаунт для настройки виджетов с ИИ.")
        val payload = buildJsonObject {
            put("systemPrompt", systemPrompt)
            put("userPrompt", userPrompt)
            put("provider", if (s.useMockCloudForDev) "mock" else "gemini")
        }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/ai/widgets/customize")
                .addHeader("X-Request-Id", requestId)
                .addHeader("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
        )
        val obj = res.value ?: return@withContext BackendResult(error = res.error, httpCode = res.httpCode)
        obj["quota"]?.jsonObject?.let(::parseQuota)?.let { q -> prefs.update { it.copy(quota = q) } }
        val patch = obj["patchJson"]?.jsonPrimitive?.content
            ?: return@withContext BackendResult(error = "Не удалось получить оформление виджета. Попробуйте снова.")
        BackendResult(value = patch, httpCode = res.httpCode)
    }

    suspend fun redeemPromo(code: String): BackendResult<String> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        val base = baseUrl(s)
            ?: return@withContext BackendResult(
                error = "Облачный сервис School Flow недоступен. Проверьте подключение к интернету."
            )
        val token = resolveAuthToken(s)
        if (!s.account.signedIn || token == null) {
            return@withContext BackendResult(error = "Войдите в аккаунт, чтобы активировать промокод.")
        }
        val payload = buildJsonObject { put("code", code.trim()) }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/promos/redeem")
                .addHeader("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(jsonMedia)).build()
        )
        val obj = res.value ?: return@withContext BackendResult(error = res.error, httpCode = res.httpCode)
        val tier = parseTier(obj["tier"]?.jsonPrimitive?.content)
        val licenseCategory = obj["licenseCategory"]?.jsonPrimitive?.content ?: tier.title
        val quota = obj["quota"]?.jsonObject?.let(::parseQuota)
        prefs.update { curr ->
            curr.copy(
                account = curr.account.copy(tier = tier, licenseCategory = licenseCategory),
                quota = quota ?: curr.quota.copy(
                    tier = tier,
                    licenseCategory = licenseCategory,
                    unlimitedDailyRequests = tier == SubscriptionTier.LIFETIME,
                    experimentalProfiles = tier == SubscriptionTier.LIFETIME,
                    allReasoningLevels = tier == SubscriptionTier.LIFETIME,
                    cloudScheduleImport = true,
                    cloudHomeworkImport = true
                )
            )
        }
        val msg = obj["message"]?.jsonPrimitive?.content ?: "Промокод активирован: $licenseCategory."
        BackendResult(value = msg, httpCode = res.httpCode)
    }

    suspend fun cloudImportSchedule(imagePaths: List<String>): BackendResult<ImportedScheduleSchema> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        if (!s.cloudEnabled) return@withContext BackendResult(error = "Облачные функции отключены в настройках.")
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Сервер School Flow не настроен.")
        if (!s.account.signedIn) return@withContext BackendResult(error = "Войдите в аккаунт для облачного распознавания.")

        val imagesArr = buildJsonArray {
            imagePaths.forEach { path ->
                val b64 = AttachmentStore.fileToBase64(path, maxDim = 1400)
                if (b64 != null) {
                    add(buildJsonObject {
                        put("mimeType", "image/jpeg")
                        put("base64", b64)
                    })
                }
            }
        }
        val token = resolveAuthToken(s)
            ?: return@withContext BackendResult(error = "Войдите в аккаунт для облачного распознавания.")
        val payload = buildJsonObject { put("images", imagesArr) }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/ai/import/schedule")
                .addHeader("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(jsonMedia)).build()
        )
        val obj = res.value ?: return@withContext BackendResult(error = res.error, httpCode = res.httpCode)
        obj["quota"]?.jsonObject?.let(::parseQuota)?.let { q -> prefs.update { it.copy(quota = q) } }
        val resultStr = obj["result"]?.toString()
            ?: return@withContext BackendResult(error = "Пустой ответ от облачного распознавания.")
        return@withContext runCatching { ImportParsers.decodeScheduleJson(resultStr) }.fold(
            onSuccess = { BackendResult(value = it, httpCode = res.httpCode) },
            onFailure = { BackendResult(error = "Ошибка валидации схемы расписания: ${it.message}") }
        )
    }

    suspend fun cloudImportHomework(
        imagePaths: List<String>,
        today: LocalDate,
        existingHomework: List<HomeworkEntity>,
        subjectNameById: Map<String, String>
    ): BackendResult<ImportedHomeworkSchema> = withContext(Dispatchers.IO) {
        val s = prefs.snapshot()
        if (!s.cloudEnabled) return@withContext BackendResult(error = "Облачные функции отключены в настройках.")
        val base = baseUrl(s) ?: return@withContext BackendResult(error = "Сервер School Flow не настроен.")
        if (!s.account.signedIn) return@withContext BackendResult(error = "Войдите в аккаунт для облачного распознавания.")

        val imagesArr = buildJsonArray {
            imagePaths.forEach { path ->
                val b64 = AttachmentStore.fileToBase64(path, maxDim = 1400)
                if (b64 != null) {
                    add(buildJsonObject {
                        put("mimeType", "image/jpeg")
                        put("base64", b64)
                    })
                }
            }
        }
        val token = resolveAuthToken(s)
            ?: return@withContext BackendResult(error = "Войдите в аккаунт для облачного распознавания.")
        val payload = buildJsonObject { put("images", imagesArr) }
        val res = executeJsonRequest(
            Request.Builder().url("$base/v1/ai/import/homework")
                .addHeader("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(jsonMedia)).build()
        )
        val obj = res.value ?: return@withContext BackendResult(error = res.error, httpCode = res.httpCode)
        obj["quota"]?.jsonObject?.let(::parseQuota)?.let { q -> prefs.update { it.copy(quota = q) } }
        val resultStr = obj["result"]?.toString()
            ?: return@withContext BackendResult(error = "Пустой ответ от облачного распознавания.")
        return@withContext runCatching {
            ImportParsers.decodeHomeworkJson(resultStr, today, existingHomework, subjectNameById)
        }.fold(
            onSuccess = { BackendResult(value = it, httpCode = res.httpCode) },
            onFailure = { BackendResult(error = "Ошибка валидации схемы ДЗ: ${it.message}") }
        )
    }

    fun streamCloudChat(request: AiChatRequest): Flow<AiStreamEvent> = channelFlow {
        val s = prefs.snapshot()
        if (!s.cloudEnabled) {
            send(AiStreamEvent.Error("Облачный ИИ отключён в настройках."))
            return@channelFlow
        }
        val base = baseUrl(s)
        if (base == null) {
            send(AiStreamEvent.Error("Облачный сервис School Flow недоступен."))
            return@channelFlow
        }
        val token = resolveAuthToken(s)
        if (!s.account.signedIn || token == null) {
            send(AiStreamEvent.Error("Войдите в аккаунт School Flow, чтобы пользоваться облачным ИИ."))
            return@channelFlow
        }

        val startMs = System.currentTimeMillis()
        val payload = buildCloudChatPayload(request)

        val reqBuilder = Request.Builder()
            .url("$base/v1/ai/chat/stream")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("X-Request-Id", request.requestId)
            .addHeader("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(jsonMedia))
        if (request.isDeveloperPreview && s.devSimulationToken.isNotBlank()) {
            reqBuilder.addHeader("X-Dev-Simulation-Token", s.devSimulationToken.trim())
        }

        val call = http.newCall(reqBuilder.build())
        activeCalls.add(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val rawErr = resp.body?.string().orEmpty()
                    val parsedErr = runCatching { json.parseToJsonElement(rawErr).jsonObject }.getOrNull()
                    val quota = parsedErr?.get("quota")?.jsonObject?.let(::parseQuota)
                    if (quota != null) {
                        prefs.update { curr ->
                            if (curr.currentOwnerKey == s.currentOwnerKey) curr.copy(quota = quota) else curr
                        }
                    }
                    val retrySec = parsedErr?.get("retryAfterSeconds")?.jsonPrimitive?.longOrNull
                        ?: resp.header("Retry-After")?.toLongOrNull()
                    val resetMs = parsedErr?.get("resetAtEpochMs")?.jsonPrimitive?.longOrNull
                        ?: quota?.resetAtEpochMs?.takeIf { it > 0L }
                    val recoveryHint = buildRecoveryHint(retrySec, resetMs)
                    val serverMsg = parsedErr?.get("message")?.jsonPrimitive?.content
                    val friendly = when (resp.code) {
                        401 -> "Сессия истекла. Войдите в аккаунт повторно."
                        403 -> serverMsg ?: "Функция недоступна на текущем тарифе."
                        429 -> (serverMsg ?: "Дневной лимит облачных запросов исчерпан.") + recoveryHint
                        503 -> "Облачный сервис временно недоступен. Попробуйте позже."
                        else -> serverMsg ?: "Временная ошибка сервиса. Попробуйте позже."
                    }
                    send(AiStreamEvent.Error(friendly, resp.code, retrySec, quota))
                    return@channelFlow
                }

                val stream = resp.body?.byteStream()
                    ?: throw IllegalStateException("Пустой поток ответа")
                val full = StringBuilder()
                var inTok = 0
                var outTok = 0
                var effReasoning = request.reasoningLevel.flashLiteWireValue
                var actualEngine = request.modelId
                var updatedQuota: CloudQuotaState? = null

                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty()) continue
                        val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                        val delta = obj["delta"]?.jsonPrimitive?.content
                        if (delta != null) {
                            full.append(delta)
                            send(AiStreamEvent.Delta(delta))
                        }
                        if (obj["done"]?.jsonPrimitive?.booleanOrNull == true) {
                            val usage = obj["usage"]?.jsonObject
                            inTok = usage?.get("inputTokens")?.jsonPrimitive?.intOrNull ?: 0
                            outTok = usage?.get("outputTokens")?.jsonPrimitive?.intOrNull ?: 0
                            effReasoning = obj["effectiveReasoning"]?.jsonPrimitive?.content ?: effReasoning
                            actualEngine = obj["actualEngineId"]?.jsonPrimitive?.content ?: actualEngine
                            updatedQuota = obj["quota"]?.jsonObject?.let(::parseQuota)
                        }
                    }
                }
                if (updatedQuota != null) prefs.update { it.copy(quota = updatedQuota) }
                send(
                    AiStreamEvent.Done(
                        fullText = full.toString(),
                        inputTokens = inTok,
                        outputTokens = outTok,
                        effectiveReasoning = effReasoning,
                        actualEngineId = actualEngine,
                        latencyMs = System.currentTimeMillis() - startMs,
                        backendKind = "cloud",
                        updatedQuota = updatedQuota
                    )
                )
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: Exception) {
            if (call.isCanceled()) throw CancellationException("Generation cancelled")
            send(AiStreamEvent.Error("Нет связи с облачным сервисом. Проверьте подключение к интернету — повтор запроса не расходует лимит дважды."))
        } finally {
            activeCalls.remove(call)
        }
    }.flowOn(Dispatchers.IO)

    private fun buildRecoveryHint(retryAfterSec: Long?, resetAtEpochMs: Long?): String {
        if (retryAfterSec != null && retryAfterSec > 0) {
            val mins = retryAfterSec / 60
            val secs = retryAfterSec % 60
            return if (mins > 0) " Восстановление примерно через $mins мин $secs с." else " Повторите через $secs с."
        }
        if (resetAtEpochMs != null && resetAtEpochMs > 0L) {
            val formatted = Instant.ofEpochMilli(resetAtEpochMs)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("HH:mm (dd.MM)"))
            return " Сброс квоты: $formatted."
        }
        return ""
    }

    private suspend fun handleAuthResponse(res: BackendResult<JsonObject>): BackendResult<AccountState> {
        val obj = res.value ?: return BackendResult(error = res.error, httpCode = res.httpCode)
        val token = obj["token"]?.jsonPrimitive?.content.orEmpty()
        val userObj = obj["user"]?.jsonObject ?: return BackendResult(error = "Некорректный ответ сервера.")
        val tier = parseTier(userObj["tier"]?.jsonPrimitive?.content)
        val licenseCategory = userObj["licenseCategory"]?.jsonPrimitive?.content ?: tier.title
        val account = AccountState(
            signedIn = token.isNotBlank(),
            token = token,
            userId = userObj["id"]?.jsonPrimitive?.content.orEmpty(),
            email = userObj["email"]?.jsonPrimitive?.content.orEmpty(),
            displayName = userObj["displayName"]?.jsonPrimitive?.content.orEmpty(),
            tier = tier,
            licenseCategory = licenseCategory
        )
        val quota = obj["quota"]?.jsonObject?.let(::parseQuota) ?: CloudQuotaState(tier = tier, licenseCategory = licenseCategory)
        val isDev = tier == SubscriptionTier.DEVELOPER && (userObj["isDeveloper"]?.jsonPrimitive?.booleanOrNull != false)
        prefs.update {
            it.copy(
                account = account,
                quota = quota,
                developerServerVerified = isDev,
                developerKeyPrefix = if (isDev) userObj["developerKeyPrefix"]?.jsonPrimitive?.content.orEmpty() else "",
                developerActivatedAtMs = if (isDev) userObj["developerActivatedAt"]?.jsonPrimitive?.longOrNull ?: 0L else 0L
            )
        }
        return BackendResult(value = account, httpCode = res.httpCode)
    }

    private fun executeJsonRequest(request: Request): BackendResult<JsonObject> {
        return try {
            http.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                if (!resp.isSuccessful) {
                    val msg = obj?.get("message")?.jsonPrimitive?.content
                        ?: when (resp.code) {
                            401 -> "Сессия истекла. Войдите в аккаунт повторно."
                            403 -> "Недостаточно прав для выполнения действия."
                            404 -> "Запрошенные данные не найдены."
                            429 -> "Дневной лимит запросов исчерпан. Попробуйте позже."
                            else -> "Сервис временно недоступен. Попробуйте позже."
                        }
                    BackendResult(error = msg, httpCode = resp.code)
                } else {
                    BackendResult(value = obj ?: buildJsonObject {}, httpCode = resp.code)
                }
            }
        } catch (_: Exception) {
            BackendResult(error = "Нет соединения с интернетом. Проверьте подключение и попробуйте снова.")
        }
    }

    private fun parseTier(raw: String?): SubscriptionTier =
        SubscriptionTier.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SubscriptionTier.FREE

    private fun parseQuota(obj: JsonObject): CloudQuotaState {
        val tier = parseTier(obj["tier"]?.jsonPrimitive?.content)
        val unlimited = obj["unlimitedDailyRequests"]?.jsonPrimitive?.booleanOrNull
            ?: (tier == SubscriptionTier.LIFETIME || tier == SubscriptionTier.DEVELOPER)
        return CloudQuotaState(
            tier = tier,
            licenseCategory = obj["licenseCategory"]?.jsonPrimitive?.content ?: tier.title,
            dailyLimit = obj["dailyLimit"]?.jsonPrimitive?.intOrNull ?: if (unlimited) -1 else FREE_DAILY_CLOUD_LIMIT,
            usedToday = obj["usedToday"]?.jsonPrimitive?.intOrNull ?: 0,
            remainingToday = obj["remainingToday"]?.jsonPrimitive?.intOrNull ?: if (unlimited) -1 else FREE_DAILY_CLOUD_LIMIT,
            unlimitedDailyRequests = unlimited,
            inputTokensToday = obj["inputTokensToday"]?.jsonPrimitive?.intOrNull ?: 0,
            outputTokensToday = obj["outputTokensToday"]?.jsonPrimitive?.intOrNull ?: 0,
            resetAtEpochMs = obj["resetAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
            serverTimeEpochMs = obj["serverTimeEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
            maxImagesPerRequest = (obj["maxImagesPerRequest"] ?: obj["maxImages"])?.jsonPrimitive?.intOrNull ?: 2,
            maxContextChars = obj["maxContextChars"]?.jsonPrimitive?.intOrNull ?: 96000,
            maxOutputTokens = obj["maxOutputTokens"]?.jsonPrimitive?.intOrNull ?: 2048,
            cloudScheduleImport = obj["cloudScheduleImport"]?.jsonPrimitive?.booleanOrNull ?: true,
            cloudHomeworkImport = obj["cloudHomeworkImport"]?.jsonPrimitive?.booleanOrNull ?: true,
            premiumWidgets = obj["premiumWidgets"]?.jsonPrimitive?.booleanOrNull
                ?: (tier in setOf(SubscriptionTier.LITE, SubscriptionTier.PRO, SubscriptionTier.ULTRA, SubscriptionTier.LIFETIME, SubscriptionTier.DEVELOPER)),
            expertProfiles = obj["expertProfiles"]?.jsonPrimitive?.booleanOrNull ?: false,
            experimentalProfiles = obj["experimentalProfiles"]?.jsonPrimitive?.booleanOrNull
                ?: (tier == SubscriptionTier.LIFETIME || tier == SubscriptionTier.DEVELOPER),
            allReasoningLevels = obj["allReasoningLevels"]?.jsonPrimitive?.booleanOrNull
                ?: (tier == SubscriptionTier.LIFETIME || tier == SubscriptionTier.DEVELOPER)
        )
    }
}

class GeminiProvider internal constructor(
    private val directClient: DirectGeminiApiClient,
    private val cloudClient: CloudBackendClient?,
    private val gatewayTokenLookup: suspend () -> String?,
    private val backendUrlLookup: suspend () -> String? = { null },
    private val forceRefreshLookup: suspend (String?) -> String? = { null }
) : AiProvider {
    constructor(
        directClient: DirectGeminiApiClient,
        cloudClient: CloudBackendClient
    ) : this(
        directClient,
        cloudClient,
        cloudClient::resolveGatewayToken,
        cloudClient::resolveBackendBaseUrl,
        cloudClient::forceRefreshGatewayToken
    )

    override val type = AiProviderType.GEMINI
    override val displayName = "Gemini 3.5 Flash-Lite (School Flow Backend)"

    override fun streamChat(request: AiChatRequest): Flow<AiStreamEvent> = channelFlow {
        if (directClient.isConfigured()) {
            if (directClient.usesSchoolFlowBackend()) {
                val resolvedBase = backendUrlLookup()?.trim()?.trimEnd('/')
                if (!resolvedBase.isNullOrBlank() && (resolvedBase.startsWith("http://") || resolvedBase.startsWith("https://"))) {
                    directClient.apiBaseUrl = resolvedBase
                }
            }
            val gatewayToken = if (directClient.usesSchoolFlowBackend()) {
                gatewayTokenLookup()?.takeIf { it.isNotBlank() }
            } else null
            if (directClient.usesSchoolFlowBackend() && gatewayToken == null && !directClient.hasDirectKeys()) {
                send(AiStreamEvent.Error("Войдите в аккаунт School Flow, чтобы пользоваться ИИ."))
                return@channelFlow
            }
            directClient.streamChatWithTools(
                request = request.copy(provider = AiProviderType.GEMINI),
                tools = null,
                toolExecutor = null,
                gatewayToken = gatewayToken,
                profileIdHeader = request.profileId,
                tokenRefresher = if (directClient.usesSchoolFlowBackend()) forceRefreshLookup else null
            ).collect { send(it) }
        } else {
            val cc = cloudClient
            if (cc == null) {
                send(AiStreamEvent.Error("Сервис ИИ не настроен."))
                return@channelFlow
            }
            cc.streamCloudChat(request.copy(provider = AiProviderType.GEMINI)).collect { send(it) }
        }
    }

    override fun cancel() {
        directClient.cancelActiveCall()
        cloudClient?.cancelActiveCall()
    }
}

class OpenAiProvider(private val client: CloudBackendClient) : AiProvider {
    override val type = AiProviderType.OPENAI
    override val displayName = "OpenAI Provider"
    override fun streamChat(request: AiChatRequest): Flow<AiStreamEvent> =
        client.streamCloudChat(request.copy(provider = AiProviderType.OPENAI))
    override fun cancel() = client.cancelActiveCall()
}

class AnthropicProvider(private val client: CloudBackendClient) : AiProvider {
    override val type = AiProviderType.ANTHROPIC
    override val displayName = "Anthropic Provider"
    override fun streamChat(request: AiChatRequest): Flow<AiStreamEvent> =
        client.streamCloudChat(request.copy(provider = AiProviderType.ANTHROPIC))
    override fun cancel() = client.cancelActiveCall()
}

class DeepSeekProvider(private val client: CloudBackendClient) : AiProvider {
    override val type = AiProviderType.DEEPSEEK
    override val displayName = "DeepSeek Provider"
    override fun streamChat(request: AiChatRequest): Flow<AiStreamEvent> =
        client.streamCloudChat(request.copy(provider = AiProviderType.DEEPSEEK))
    override fun cancel() = client.cancelActiveCall()
}

/**
 * Transparent local Test Backend used until a real cloud provider is configured.
 * Explicitly marks output as test-backend output and NEVER presents it as a real cloud API response.
 */
class MockProvider : AiProvider {
    override val type = AiProviderType.MOCK
    override val displayName = "Test Backend (не облачный API)"
    @Volatile private var cancelled = false

    override fun streamChat(request: AiChatRequest): Flow<AiStreamEvent> = channelFlow {
        cancelled = false
        val start = System.currentTimeMillis()
        val prompt = request.messages.lastOrNull()?.content.orEmpty().trim()
        val lower = prompt.lowercase()
        val askedAboutEngine = listOf("какая ты модель", "на чем ты работаешь", "на чём ты работаешь", "gemini", "реальная модель", "движок")
            .any { it in lower }

        val reasoningNote = if (request.reasoningLevel.isVisualAliasOnFlashLite) {
            "${request.reasoningLevel.label} → API thinkingLevel=${request.reasoningLevel.flashLiteWireValue} (макс. для gemini-3.5-flash-lite)"
        } else {
            "${request.reasoningLevel.label} → API thinkingLevel=${request.reasoningLevel.flashLiteWireValue}"
        }

        val text = buildString {
            append("_[Тестовый backend · не реальный облачный запрос]_\n\n")
            if (askedAboutEngine) {
                append("Выбран визуальный профиль **${request.profileDisplayName}**, однако сейчас активен **тестовый backend** (облачный API не подключён). ")
                append("После подключения сервера экспериментальные профили работают на базовом движке `${ModelRegistry.GEMINI_UNIFIED_ENGINE_ID}`.\n\n")
            } else {
                append("**Профиль:** ${request.profileDisplayName}\n")
                if (request.responseStyle.isNotBlank()) append("**Стиль:** ${request.responseStyle}\n")
                append("**Уровень рассуждений:** $reasoningNote\n")
                append("**Параметры генерации:** temperature=${"%.2f".format(request.temperature)}, topP=${"%.2f".format(request.topP)}, maxTokens=${request.maxOutputTokens}\n\n")
                append("Получен запрос:\n> ${prompt.take(220)}\n\n")
                append("Это ответ тестового backend для проверки интерфейса, переключения профилей, системных промптов и параметров рассуждений. ")
                append("Для реальных облачных ответов подключите сервер School Flow в «Настройки → Искусственный интеллект → Аккаунт и подписка».")
            }
        }

        val words = text.split(" ")
        val acc = StringBuilder()
        for ((i, w) in words.withIndex()) {
            if (cancelled) throw CancellationException("Cancelled")
            val chunk = if (i == 0) w else " $w"
            acc.append(chunk)
            send(AiStreamEvent.Delta(chunk))
            delay(14)
        }
        send(
            AiStreamEvent.Done(
                fullText = acc.toString(),
                inputTokens = ((prompt.length + request.systemPrompt.length) / 4).coerceAtLeast(1),
                outputTokens = (acc.length / 4).coerceAtLeast(1),
                effectiveReasoning = request.reasoningLevel.flashLiteWireValue,
                actualEngineId = "test-backend (${ModelRegistry.GEMINI_UNIFIED_ENGINE_ID})",
                latencyMs = System.currentTimeMillis() - start,
                backendKind = "test"
            )
        )
    }.flowOn(Dispatchers.Default)

    override fun cancel() {
        cancelled = true
    }
}

@Singleton
class AiProviderRegistry @Inject constructor(
    private val directGeminiClient: DirectGeminiApiClient,
    private val cloudClient: CloudBackendClient
) {
    // Unified cloud compute engine: ALL cloud providers (Auto, OpenAI, Anthropic, Google, DeepSeek
    // profiles in private simulation) share the exact same GeminiProvider -> DirectGeminiApiClient
    // -> gemini-3.5-flash-lite pipeline without requiring external third-party API keys.
    private val unifiedGeminiProvider = GeminiProvider(directGeminiClient, cloudClient)

    private val providers: Map<AiProviderType, AiProvider> = mapOf(
        AiProviderType.GEMINI to unifiedGeminiProvider,
        AiProviderType.OPENAI to unifiedGeminiProvider,
        AiProviderType.ANTHROPIC to unifiedGeminiProvider,
        AiProviderType.DEEPSEEK to unifiedGeminiProvider,
        AiProviderType.LOCAL to unifiedGeminiProvider,
        AiProviderType.MOCK to MockProvider()
    )

    fun get(type: AiProviderType): AiProvider = providers.getValue(type)

    fun cancelAll() {
        providers.values.distinct().forEach { it.cancel() }
    }
}
