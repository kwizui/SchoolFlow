package app.schoolflow.auth

import android.content.Context
import android.os.Build
import app.schoolflow.BuildConfig
import app.schoolflow.ai.AccountState
import app.schoolflow.ai.AiPreferences
import app.schoolflow.ai.CloudQuotaState
import app.schoolflow.ai.DirectGeminiApiClient
import app.schoolflow.ai.FREE_DAILY_CLOUD_LIMIT
import app.schoolflow.ai.SubscriptionTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class CloudSubscriptionInfo(
    val id: String = "",
    val tier: String = "FREE",
    val status: String = "ACTIVE",
    val provider: String = "none",
    val activatedAtEpochMs: Long = 0L,
    val expiresAtEpochMs: Long? = null,
    val canceledAtEpochMs: Long? = null,
    val autoRenew: Boolean = false
)

@Serializable
data class CloudPlanInfo(
    val tier: String,
    val name: String,
    val priceRub: Int,
    val dailyLimit: Int,
    val maxContextTokens: Int,
    val chatHistory: Boolean,
    val experimentalProfiles: Boolean,
    val allReasoningLevels: Boolean
)

@Serializable
data class ActiveSessionInfo(
    val sessionId: String,
    val deviceId: String = "",
    val deviceName: String = "Устройство SchoolFlow",
    val platform: String = "android",
    val osVersion: String = "",
    val appVersion: String = "",
    val current: Boolean = false,
    val createdAtEpochMs: Long = 0L,
    val lastUsedAtEpochMs: Long = 0L
)

@Serializable
data class UsernameAvailability(
    val available: Boolean,
    val username: String = "",
    val code: String = "",
    val message: String = ""
)

@Serializable
data class CloudAccountProfile(
    val userId: String = "",
    val username: String = "",
    val googleSub: String = "",
    val displayName: String = "",
    val bio: String = "",
    val email: String = "",
    val recoveryEmail: String = "",
    val recoveryEmailVerified: Boolean = false,
    val avatarUrl: String = "",
    val avatarMediaId: String = "",
    val timezoneId: String = "UTC",
    val searchableByUsername: Boolean = true,
    val allowFriendRequests: Boolean = true,
    val linkedProviders: List<String> = emptyList(),
    val tier: SubscriptionTier = SubscriptionTier.FREE,
    val licenseCategory: String = "Free",
    val subscription: CloudSubscriptionInfo? = null,
    val paymentProviderConfigured: Boolean = false,
    val plans: List<CloudPlanInfo> = emptyList(),
    val latestServerSeq: Long = 0L,
    val hasCloudData: Boolean = false,
    val devicesCount: Int = 1
)

sealed interface CloudApiResult<out T> {
    data class Success<T>(val data: T) : CloudApiResult<T>
    data class Error(val message: String, val httpCode: Int = 0, val code: String = "") : CloudApiResult<Nothing>
}

data class GoogleSignInOutcome(
    val isNewAccount: Boolean,
    val hasCloudData: Boolean,
    val profile: CloudAccountProfile
)

/**
 * Manages School Flow 1.8 Google-authenticated sessions, Android Keystore tokens,
 * automatic refresh-token rotation, server-verified subscription status, and account deletion.
 *
 * Offline-first: never blocks local app usage when VPS is unreachable.
 */
@Singleton
class CloudSessionManager @Inject constructor(
    private val tokenStore: SessionTokenStorage,
    private val googleAuth: GoogleAuthManager,
    private val prefs: AiPreferences,
    baseHttpClient: OkHttpClient
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val refreshMutex = Mutex()
    private val http = baseHttpClient.newBuilder()
        .callTimeout(35, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val syncHttp = http.newBuilder()
        .callTimeout(20, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val callHttp = http.newBuilder()
        .callTimeout(5, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // Dedicated long-timeout HTTP client for streaming photo/voice/video uploads and downloads (up to 50 MB)
    private val mediaHttp = baseHttpClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    private val _profile = MutableStateFlow<CloudAccountProfile?>(null)
    val profile: StateFlow<CloudAccountProfile?> = _profile.asStateFlow()

    fun deviceId(): String = tokenStore.getOrCreateDeviceId()

    fun currentTokens(): StoredSessionTokens? = tokenStore.load()

    suspend fun baseUrl(): String {
        if (!BuildConfig.IS_DEVELOPER_EDITION) {
            return DirectGeminiApiClient.DEFAULT_BACKEND_BASE_URL.trimEnd('/')
        }
        val raw = prefs.snapshot().serverUrl.trim().ifBlank { DirectGeminiApiClient.DEFAULT_BACKEND_BASE_URL }.trimEnd('/')
        return if (raw.startsWith("http://") || raw.startsWith("https://")) raw
        else DirectGeminiApiClient.DEFAULT_BACKEND_BASE_URL.trimEnd('/')
    }

    /** Adopts an independently minted session response (used by Developer Account Manager 1-tap switching). */
    suspend fun adoptSessionResponse(obj: JsonObject): CloudApiResult<CloudAccountProfile> = refreshMutex.withLock {
        val user = obj.obj("user") ?: return@withLock CloudApiResult.Error("Некорректный ответ сессии.")
        val tokens = StoredSessionTokens(
            accessToken = obj.str("accessToken"),
            accessTokenExpiresAtMs = obj.lng("accessTokenExpiresAtMs") ?: 0L,
            refreshToken = obj.str("refreshToken"),
            refreshTokenExpiresAtMs = obj.lng("refreshTokenExpiresAtMs") ?: 0L,
            sessionId = obj.str("sessionId"),
            sessionFamilyId = obj.str("sessionFamilyId"),
            userId = user.str("id"),
            googleSub = user.str("googleSub"),
            deviceId = obj.str("deviceId").ifBlank { deviceId() }
        )
        if (!tokens.hasTokens) return@withLock CloudApiResult.Error("Сервер не вернул токены сессии.")
        tokenStore.save(tokens)
        CloudApiResult.Success(persistAccountStateFromResponse(obj, tokens))
    }

    internal suspend fun restoreStoredSession(tokens: StoredSessionTokens): CloudApiResult<CloudAccountProfile> =
        withContext(Dispatchers.IO) {
            refreshMutex.withLock {
                val url = baseUrl()
                val profileRequest = buildAuthRequest("GET", "$url/v1/account/profile", tokens.accessToken, null)
                val result = executeJson(profileRequest)
                if (result is CloudApiResult.Success) {
                    if (result.data.obj("user")?.str("id") != tokens.userId) {
                        return@withLock CloudApiResult.Error("Сохранённая сессия относится к другому аккаунту.")
                    }
                    tokenStore.save(tokens)
                    return@withLock CloudApiResult.Success(persistAccountStateFromResponse(result.data, tokens))
                }
                if (result !is CloudApiResult.Error || result.httpCode != 401) {
                    return@withLock CloudApiResult.Error((result as CloudApiResult.Error).message)
                }
                when (val renewed = refreshTokensLocked(tokens, clearExpiredActiveSession = false)) {
                    is CloudApiResult.Error -> renewed
                    is CloudApiResult.Success -> CloudApiResult.Success(checkNotNull(_profile.value))
                }
            }
        }

    internal suspend fun changeServerSession(newUrl: String) = refreshMutex.withLock {
        clearLocalSessionOnly()
        prefs.update { it.copy(serverUrl = newUrl) }
    }

    fun sharedOkHttp(): OkHttpClient = http

    suspend fun webSocketUrl(pathAndQuery: String): String {
        val base = baseUrl()
        val wsBase = when {
            base.startsWith("https://") -> "wss://${base.removePrefix("https://")}"
            base.startsWith("http://") -> "ws://${base.removePrefix("http://")}"
            else -> base
        }
        return "$wsBase$pathAndQuery"
    }

    suspend fun checkUsernameAvailability(username: String): CloudApiResult<UsernameAvailability> = withContext(Dispatchers.IO) {
        val encoded = java.net.URLEncoder.encode(username.trim(), "UTF-8")
        val req = Request.Builder().url("${baseUrl()}/v1/auth/username/check?username=$encoded").get().build()
        when (val res = executeJson(req)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> {
                val obj = res.data
                CloudApiResult.Success(
                    UsernameAvailability(
                        available = obj["available"]?.jsonPrimitive?.booleanOrNull == true,
                        username = obj["username"]?.jsonPrimitive?.content.orEmpty(),
                        code = obj["code"]?.jsonPrimitive?.content.orEmpty(),
                        message = obj["message"]?.jsonPrimitive?.content.orEmpty()
                    )
                )
            }
        }
    }

    /**
     * Full SchoolFlow Account 1.0 registration: unique @username, password + confirmation,
     * display name, optional bio & recovery email, plus device timezone for Shared Schedule.
     */
    suspend fun registerSkullFlowAccount(
        username: String,
        password: String,
        passwordConfirm: String,
        displayName: String,
        bio: String = "",
        recoveryEmail: String = "",
        timezoneId: String = java.time.ZoneId.systemDefault().id,
        shareScheduleWithFriends: Boolean = false,
        showActivityStatus: Boolean = true
    ): CloudApiResult<GoogleSignInOutcome> = withContext(Dispatchers.IO) {
        val uCheck = UsernameValidator.validateUsername(username)
        if (!uCheck.valid) return@withContext CloudApiResult.Error(uCheck.error ?: "Некорректный логин.")
        UsernameValidator.validatePassword(password, passwordConfirm)?.let {
            return@withContext CloudApiResult.Error(it)
        }
        UsernameValidator.validateRecoveryEmail(recoveryEmail)?.let {
            return@withContext CloudApiResult.Error(it)
        }
        val cleanName = displayName.trim()
        if (cleanName.isEmpty()) return@withContext CloudApiResult.Error("Укажите отображаемое имя.")

        val payload = buildJsonObject {
            put("username", uCheck.normalized)
            put("password", password)
            put("passwordConfirm", passwordConfirm)
            put("displayName", cleanName)
            if (bio.isNotBlank()) put("bio", bio.trim())
            if (recoveryEmail.isNotBlank()) put("recoveryEmail", recoveryEmail.trim())
            put("timezoneId", timezoneId)
            put("initialPrivacy", buildJsonObject {
                put("shareScheduleWithFriends", shareScheduleWithFriends)
                put("showActivityStatus", showActivityStatus)
            })
            put("device", buildDeviceJson())
        }
        val req = Request.Builder()
            .url("${baseUrl()}/v1/auth/register-account")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        completeAuthTokenResponse(executeJson(req))
    }

    suspend fun listActiveSessions(): CloudApiResult<List<ActiveSessionInfo>> {
        return when (val res = authorizedJsonRequest("GET", "/v1/auth/sessions")) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> {
                val arr = (res.data["sessions"] as? JsonArray).orEmpty()
                val sessions = arr.mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val sid = o.strOrNull("sessionId") ?: return@mapNotNull null
                    ActiveSessionInfo(
                        sessionId = sid,
                        deviceId = o.str("deviceId"),
                        deviceName = o.str("deviceName").ifBlank { "Устройство SchoolFlow" },
                        platform = o.str("platform"),
                        osVersion = o.str("osVersion"),
                        appVersion = o.str("appVersion"),
                        current = o.bool("current") == true,
                        createdAtEpochMs = o.lng("createdAtEpochMs") ?: 0L,
                        lastUsedAtEpochMs = o.lng("lastUsedAtEpochMs") ?: 0L
                    )
                }
                CloudApiResult.Success(sessions)
            }
        }
    }

    suspend fun revokeSession(sessionId: String): CloudApiResult<Unit> {
        val enc = java.net.URLEncoder.encode(sessionId, "UTF-8")
        return when (val res = authorizedJsonRequest("DELETE", "/v1/auth/sessions/$enc")) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> CloudApiResult.Success(Unit)
        }
    }

    suspend fun changePassword(
        currentPassword: String,
        newPassword: String,
        confirmPassword: String,
        revokeOtherSessions: Boolean = true
    ): CloudApiResult<Int> {
        UsernameValidator.validatePassword(newPassword, confirmPassword)?.let {
            return CloudApiResult.Error(it)
        }
        val body = buildJsonObject {
            put("currentPassword", currentPassword)
            put("newPassword", newPassword)
            put("confirmPassword", confirmPassword)
            put("revokeOtherSessions", revokeOtherSessions)
        }
        return when (val res = authorizedJsonRequest("POST", "/v1/auth/password/change", body)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> CloudApiResult.Success(res.data["revokedOtherSessions"]?.jsonPrimitive?.intOrNull ?: 0)
        }
    }

    suspend fun requestPasswordReset(usernameOrEmail: String): CloudApiResult<String> = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("username", usernameOrEmail.trim()) }
        val req = Request.Builder()
            .url("${baseUrl()}/v1/auth/password/reset/request")
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        when (val res = executeJson(req)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> CloudApiResult.Success(
                res.data["message"]?.jsonPrimitive?.content ?: "Запрос на восстановление отправлен."
            )
        }
    }

    suspend fun confirmPasswordReset(
        usernameOrEmail: String,
        code: String,
        newPassword: String,
        confirmPassword: String
    ): CloudApiResult<String> = withContext(Dispatchers.IO) {
        UsernameValidator.validatePassword(newPassword, confirmPassword)?.let {
            return@withContext CloudApiResult.Error(it)
        }
        val body = buildJsonObject {
            put("username", usernameOrEmail.trim())
            put("code", code.trim())
            put("newPassword", newPassword)
            put("confirmPassword", confirmPassword)
        }
        val req = Request.Builder()
            .url("${baseUrl()}/v1/auth/password/reset/confirm")
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        when (val res = executeJson(req)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> CloudApiResult.Success(
                res.data["message"]?.jsonPrimitive?.content ?: "Пароль успешно обновлён."
            )
        }
    }

    suspend fun linkGoogleAccount(activityContext: Context): CloudApiResult<CloudAccountProfile> {
        if (!googleAuth.isConfigured()) {
            return CloudApiResult.Error("Вход через Google не настроен в конфигурации приложения.", code = "google_not_configured")
        }
        val nonceRes = requestGoogleNonce()
        if (nonceRes is CloudApiResult.Error) return nonceRes
        val nonce = (nonceRes as CloudApiResult.Success).data
        return when (val cred = googleAuth.requestGoogleIdToken(activityContext, serverNonce = nonce)) {
            is GoogleCredentialResult.Success -> {
                val body = buildJsonObject {
                    put("idToken", cred.idToken)
                    put("nonce", nonce)
                }
                when (val linkRes = authorizedJsonRequest("POST", "/v1/account/link-google", body)) {
                    is CloudApiResult.Error -> linkRes
                    is CloudApiResult.Success -> fetchAccountProfile()
                }
            }
            GoogleCredentialResult.Cancelled -> CloudApiResult.Error("Привязка Google отменена.", code = "cancelled")
            is GoogleCredentialResult.NotConfigured -> CloudApiResult.Error(cred.message, code = "google_not_configured")
            is GoogleCredentialResult.Failed -> CloudApiResult.Error(cred.message, code = "credential_error")
        }
    }

    suspend fun updateAccountProfile(
        displayName: String? = null,
        bio: String? = null,
        avatarMediaId: String? = null,
        recoveryEmail: String? = null,
        timezoneId: String? = null,
        searchableByUsername: Boolean? = null,
        allowFriendRequests: Boolean? = null
    ): CloudApiResult<CloudAccountProfile> {
        val body = buildJsonObject {
            displayName?.let { put("displayName", it.trim()) }
            bio?.let { put("bio", it.trim()) }
            avatarMediaId?.let { put("avatarMediaId", it.trim()) }
            recoveryEmail?.let { put("recoveryEmail", it.trim()) }
            timezoneId?.let { put("timezoneId", it.trim()) }
            searchableByUsername?.let { put("searchableByUsername", it) }
            allowFriendRequests?.let { put("allowFriendRequests", it) }
        }
        return when (val res = authorizedJsonRequest("PATCH", "/v1/account/profile", body)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> fetchAccountProfile()
        }
    }

    suspend fun changeUsername(newUsername: String): CloudApiResult<CloudAccountProfile> {
        val chk = UsernameValidator.validateUsername(newUsername)
        if (!chk.valid) return CloudApiResult.Error(chk.error ?: "Некорректный логин.")
        val body = buildJsonObject { put("username", chk.normalized) }
        return when (val res = authorizedJsonRequest("POST", "/v1/account/username", body)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> fetchAccountProfile()
        }
    }

    suspend fun authorizedUploadStream(
        pathAndQuery: String,
        body: okhttp3.RequestBody,
        extraHeaders: Map<String, String> = emptyMap()
    ): CloudApiResult<JsonObject> = withContext(Dispatchers.IO) {
        val fullUrl = "${baseUrl()}$pathAndQuery"
        val firstTokenRes = validAccessToken(forceRefresh = false)
        if (firstTokenRes is CloudApiResult.Error) return@withContext firstTokenRes
        val tok = (firstTokenRes as CloudApiResult.Success).data
        fun buildReq(t: String): Request {
            val b = Request.Builder()
                .url(fullUrl)
                .header("Authorization", "Bearer $t")
                .header("X-SchoolFlow-Client", "schoolflow-android")
                .post(body)
            extraHeaders.forEach { (k, v) -> b.header(k, v) }
            return b.build()
        }
        val first = executeJson(buildReq(tok), client = mediaHttp)
        if (first is CloudApiResult.Error && first.httpCode == 401) {
            val ref = validAccessToken(forceRefresh = true)
            if (ref is CloudApiResult.Error) return@withContext ref
            return@withContext executeJson(buildReq((ref as CloudApiResult.Success).data), client = mediaHttp)
        }
        first
    }

    suspend fun authorizedBinaryDownloadToFile(
        path: String,
        targetFile: java.io.File
    ): CloudApiResult<java.io.File> = withContext(Dispatchers.IO) {
        val fullUrl = "${baseUrl()}$path"
        val tokenRes = validAccessToken(forceRefresh = false)
        if (tokenRes is CloudApiResult.Error) return@withContext tokenRes
        var tok = (tokenRes as CloudApiResult.Success).data

        fun attempt(accessToken: String): CloudApiResult<java.io.File> {
            val req = Request.Builder()
                .url(fullUrl)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()
            return try {
                mediaHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return CloudApiResult.Error("Не удалось загрузить файл (${resp.code}).", httpCode = resp.code)
                    }
                    val stream = resp.body?.byteStream() ?: return CloudApiResult.Error("Пустой ответ сервера.")
                    targetFile.parentFile?.mkdirs()
                    val tmp = java.io.File(targetFile.parentFile, "${targetFile.name}.tmp")
                    tmp.outputStream().use { out -> stream.copyTo(out, bufferSize = 32 * 1024) }
                    if (targetFile.exists()) targetFile.delete()
                    tmp.renameTo(targetFile)
                    CloudApiResult.Success(targetFile)
                }
            } catch (_: IOException) {
                CloudApiResult.Error("Нет подключения к сети.", httpCode = 0, code = "network_error")
            }
        }

        val res = attempt(tok)
        if (res is CloudApiResult.Error && res.httpCode == 401) {
            val ref = validAccessToken(forceRefresh = true)
            if (ref is CloudApiResult.Error) return@withContext ref
            tok = (ref as CloudApiResult.Success).data
            return@withContext attempt(tok)
        }
        res
    }

    private fun buildDeviceJson(): JsonObject = buildJsonObject {
        put("deviceId", deviceId())
        put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" })
        put("platform", "android")
        put("osVersion", "Android ${Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT}")
        put("appVersion", BuildConfig.VERSION_NAME)
    }

    private suspend fun completeAuthTokenResponse(res: CloudApiResult<JsonObject>): CloudApiResult<GoogleSignInOutcome> {
        return when (res) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> {
                val obj = res.data
                val user = obj.obj("user") ?: return CloudApiResult.Error("Некорректный ответ сервера.")
                val tokens = StoredSessionTokens(
                    accessToken = obj.str("accessToken"),
                    accessTokenExpiresAtMs = obj.lng("accessTokenExpiresAtMs") ?: 0L,
                    refreshToken = obj.str("refreshToken"),
                    refreshTokenExpiresAtMs = obj.lng("refreshTokenExpiresAtMs") ?: 0L,
                    sessionId = obj.str("sessionId"),
                    sessionFamilyId = obj.str("sessionFamilyId"),
                    userId = user.str("id"),
                    googleSub = user.str("googleSub"),
                    deviceId = obj.str("deviceId").ifBlank { deviceId() }
                )
                if (!tokens.hasTokens) return CloudApiResult.Error("Сервер не вернул действительные токены сессии.")
                tokenStore.save(tokens)
                val profile = persistAccountStateFromResponse(obj, tokens)
                val isNew = obj.bool("isNewAccount") ?: false
                val hasCloud = obj.obj("sync")?.bool("hasCloudData") ?: false
                CloudApiResult.Success(GoogleSignInOutcome(isNewAccount = isNew, hasCloudData = hasCloud, profile = profile))
            }
        }
    }

    /**
     * Full interactive Google Account sign-in flow using Android Credential Manager.
     */
    suspend fun signInWithGoogle(activityContext: Context): CloudApiResult<GoogleSignInOutcome> {
        if (!googleAuth.isConfigured()) {
            return CloudApiResult.Error(
                "Для входа через Google необходимо указать GOOGLE_WEB_CLIENT_ID в конфигурации сборки и на сервере School Flow.",
                code = "google_not_configured"
            )
        }
        val nonceRes = requestGoogleNonce()
        if (nonceRes is CloudApiResult.Error) return nonceRes
        val nonce = (nonceRes as CloudApiResult.Success).data

        return when (val cred = googleAuth.requestGoogleIdToken(activityContext, serverNonce = nonce)) {
            is GoogleCredentialResult.Success -> completeGoogleIdTokenSignIn(cred.idToken, nonce)
            GoogleCredentialResult.Cancelled -> CloudApiResult.Error("Вход через Google отменён.", code = "cancelled")
            is GoogleCredentialResult.NotConfigured -> CloudApiResult.Error(cred.message, code = "google_not_configured")
            is GoogleCredentialResult.Failed -> CloudApiResult.Error(cred.message, code = "credential_error")
        }
    }

    suspend fun requestGoogleNonce(): CloudApiResult<String> = withContext(Dispatchers.IO) {
        val url = "${baseUrl()}/v1/auth/google/nonce"
        val req = Request.Builder().url(url).post("{}".toRequestBody(jsonMedia)).build()
        when (val res = executeJson(req)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> {
                val nonce = res.data["nonce"]?.jsonPrimitive?.content.orEmpty()
                if (nonce.isBlank()) CloudApiResult.Error("Сервер не выдал одноразовый nonce.")
                else CloudApiResult.Success(nonce)
            }
        }
    }

    /**
     * Completes server-side Google ID Token verification and stores access/refresh tokens in Android Keystore.
     */
    suspend fun completeGoogleIdTokenSignIn(idToken: String, nonce: String): CloudApiResult<GoogleSignInOutcome> =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("idToken", idToken)
                put("nonce", nonce)
                put("device", buildJsonObject {
                    put("deviceId", deviceId())
                    put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" })
                    put("platform", "android")
                    put("osVersion", "Android ${Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT}")
                    put("appVersion", BuildConfig.VERSION_NAME)
                })
            }
            val req = Request.Builder()
                .url("${baseUrl()}/v1/auth/google")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            when (val res = executeJson(req)) {
                is CloudApiResult.Error -> res
                is CloudApiResult.Success -> {
                    val obj = res.data
                    val user = obj.obj("user") ?: return@withContext CloudApiResult.Error("Некорректный ответ сервера.")
                    val tokens = StoredSessionTokens(
                        accessToken = obj.str("accessToken"),
                        accessTokenExpiresAtMs = obj.lng("accessTokenExpiresAtMs") ?: 0L,
                        refreshToken = obj.str("refreshToken"),
                        refreshTokenExpiresAtMs = obj.lng("refreshTokenExpiresAtMs") ?: 0L,
                        sessionId = obj.str("sessionId"),
                        sessionFamilyId = obj.str("sessionFamilyId"),
                        userId = user.str("id"),
                        googleSub = user.str("googleSub"),
                        deviceId = obj.str("deviceId").ifBlank { deviceId() }
                    )
                    if (!tokens.hasTokens) {
                        return@withContext CloudApiResult.Error("Сервер не вернул действительные токены сессии.")
                    }
                    tokenStore.save(tokens)
                    val profile = persistAccountStateFromResponse(obj, tokens)
                    val isNew = obj.bool("isNewAccount") ?: false
                    val hasCloud = obj.obj("sync")?.bool("hasCloudData") ?: false
                    CloudApiResult.Success(GoogleSignInOutcome(isNewAccount = isNew, hasCloudData = hasCloud, profile = profile))
                }
            }
        }

    /**
     * SchoolFlow native login & password authentication (for SchoolFlow accounts ONLY —
     * NEVER collects or accepts external МЭШ / Моя школа / Госуслуги passwords!).
     */
    suspend fun signInWithSkullFlowPassword(login: String, password: String): CloudApiResult<GoogleSignInOutcome> =
        authenticateWithPasswordEndpoint("/v1/auth/password/login", login, password, displayName = "")

    suspend fun registerWithSkullFlowPassword(
        login: String,
        password: String,
        displayName: String = ""
    ): CloudApiResult<GoogleSignInOutcome> =
        authenticateWithPasswordEndpoint("/v1/auth/password/register", login, password, displayName = displayName)

    private suspend fun authenticateWithPasswordEndpoint(
        endpoint: String,
        login: String,
        password: String,
        displayName: String
    ): CloudApiResult<GoogleSignInOutcome> = withContext(Dispatchers.IO) {
        val cleanLogin = login.trim().lowercase()
        if (cleanLogin.length < 3) {
            return@withContext CloudApiResult.Error("Укажите логин или e-mail (минимум 3 символа).")
        }
        if (endpoint.endsWith("/register")) {
            UsernameValidator.validatePassword(password)?.let {
                return@withContext CloudApiResult.Error(it)
            }
        } else if (password.isEmpty()) {
            return@withContext CloudApiResult.Error("Введите пароль.")
        }
        val payload = buildJsonObject {
            put("login", cleanLogin)
            put("password", password)
            if (displayName.isNotBlank()) put("displayName", displayName.trim())
            put("device", buildJsonObject {
                put("deviceId", deviceId())
                put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" })
                put("platform", "android")
                put("osVersion", "Android ${Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT}")
                put("appVersion", BuildConfig.VERSION_NAME)
            })
        }
        val req = Request.Builder()
            .url("${baseUrl()}$endpoint")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        when (val res = executeJson(req)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> {
                val obj = res.data
                val user = obj.obj("user") ?: return@withContext CloudApiResult.Error("Некорректный ответ сервера.")
                val tokens = StoredSessionTokens(
                    accessToken = obj.str("accessToken"),
                    accessTokenExpiresAtMs = obj.lng("accessTokenExpiresAtMs") ?: 0L,
                    refreshToken = obj.str("refreshToken"),
                    refreshTokenExpiresAtMs = obj.lng("refreshTokenExpiresAtMs") ?: 0L,
                    sessionId = obj.str("sessionId"),
                    sessionFamilyId = obj.str("sessionFamilyId"),
                    userId = user.str("id"),
                    googleSub = user.str("googleSub"),
                    deviceId = obj.str("deviceId").ifBlank { deviceId() }
                )
                if (!tokens.hasTokens) {
                    return@withContext CloudApiResult.Error("Сервер не вернул действительные токены сессии.")
                }
                tokenStore.save(tokens)
                val profile = persistAccountStateFromResponse(obj, tokens)
                val isNew = obj.bool("isNewAccount") ?: false
                val hasCloud = obj.obj("sync")?.bool("hasCloudData") ?: false
                CloudApiResult.Success(GoogleSignInOutcome(isNewAccount = isNew, hasCloudData = hasCloud, profile = profile))
            }
        }
    }

    /**
     * Automatically restores session on app launch without requiring re-login.
     * Safe when offline: keeps cached session intact if VPS is temporarily unreachable.
     */
    suspend fun restoreSessionOnLaunch(): CloudApiResult<CloudAccountProfile?> {
        val stored = tokenStore.load() ?: return CloudApiResult.Success(null)
        if (!stored.hasTokens) return CloudApiResult.Success(null)
        return when (val prof = fetchAccountProfile()) {
            is CloudApiResult.Success -> CloudApiResult.Success(prof.data)
            is CloudApiResult.Error -> prof
        }
    }

    suspend fun validAccessToken(forceRefresh: Boolean = false, rejectedToken: String? = null): CloudApiResult<String> = refreshMutex.withLock {
        val stored = tokenStore.load() ?: return@withLock CloudApiResult.Error("Не выполнен вход в аккаунт.", 401, "not_signed_in")
        if (!stored.hasTokens) return@withLock CloudApiResult.Error("Не выполнен вход в аккаунт.", 401, "not_signed_in")

        val nowMs = System.currentTimeMillis()
        val tokenWasReplaced = rejectedToken != null && stored.accessToken != rejectedToken
        if ((!forceRefresh || tokenWasReplaced) && stored.accessTokenExpiresAtMs > nowMs + 90_000L) {
            return@withLock CloudApiResult.Success(stored.accessToken)
        }
        refreshTokensLocked(stored)
    }

    private suspend fun refreshTokensLocked(
        stored: StoredSessionTokens,
        clearExpiredActiveSession: Boolean = true
    ): CloudApiResult<String> = withContext(Dispatchers.IO) {
        val payload = buildJsonObject { put("refreshToken", stored.refreshToken) }
        val req = Request.Builder()
            .url("${baseUrl()}/v1/auth/refresh")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        when (val res = executeJson(req)) {
            is CloudApiResult.Error -> {
                if (res.httpCode == 401 && clearExpiredActiveSession) {
                    clearLocalSessionOnly()
                }
                res
            }
            is CloudApiResult.Success -> {
                val obj = res.data
                val user = obj.obj("user")
                val updated = StoredSessionTokens(
                    accessToken = obj.str("accessToken"),
                    accessTokenExpiresAtMs = obj.lng("accessTokenExpiresAtMs") ?: 0L,
                    refreshToken = obj.str("refreshToken"),
                    refreshTokenExpiresAtMs = obj.lng("refreshTokenExpiresAtMs") ?: 0L,
                    sessionId = obj.str("sessionId"),
                    sessionFamilyId = obj.str("sessionFamilyId").ifBlank { stored.sessionFamilyId },
                    userId = user?.str("id").orEmpty().ifBlank { stored.userId },
                    googleSub = user?.str("googleSub").orEmpty().ifBlank { stored.googleSub },
                    deviceId = obj.str("deviceId").ifBlank { stored.deviceId }
                )
                if (!updated.hasTokens || updated.userId != stored.userId) {
                    return@withContext CloudApiResult.Error("Не удалось обновить токены сессии.")
                }
                tokenStore.save(updated)
                persistAccountStateFromResponse(obj, updated)
                CloudApiResult.Success(updated.accessToken)
            }
        }
    }

    suspend fun authorizedJsonRequest(
        method: String,
        path: String,
        body: JsonObject? = null,
        requireHttps: Boolean = false
    ): CloudApiResult<JsonObject> = withContext(Dispatchers.IO) {
        val owner = currentTokens()?.userId
        val base = baseUrl()
        if (requireHttps && !base.startsWith("https://", ignoreCase = true)) {
            return@withContext CloudApiResult.Error(
                "Текущий адрес сервера работает без HTTPS. Для безопасных голосовых звонков требуется сервер с HTTPS/WSS и настроенным TURN.",
                426,
                "call_tls_required"
            )
        }
        val isSync = path.startsWith("/v1/sync/")
        suspend fun execute(token: String): CloudApiResult<JsonObject> {
            val request = buildAuthRequest(method, "$base$path", token, body)
            if (isSync) return executeSyncJson(request)
            return executeJson(request, if (requireHttps) callHttp else http)
        }
        val firstToken = validAccessToken()
        if (firstToken is CloudApiResult.Error) return@withContext firstToken
        val changed = CloudApiResult.Error("Аккаунт или сервер изменился. Повторите действие.")
        if (currentTokens()?.userId != owner || baseUrl() != base) return@withContext changed
        val accessToken = (firstToken as CloudApiResult.Success).data
        val firstRes = execute(accessToken)
        if (currentTokens()?.userId != owner || baseUrl() != base) return@withContext changed
        if (firstRes is CloudApiResult.Error && firstRes.httpCode == 401) {
            val refreshed = validAccessToken(forceRefresh = true, rejectedToken = accessToken)
            if (refreshed is CloudApiResult.Error) return@withContext refreshed
            if (currentTokens()?.userId != owner || baseUrl() != base) return@withContext changed
            val response = execute((refreshed as CloudApiResult.Success).data)
            return@withContext if (currentTokens()?.userId != owner || baseUrl() != base) changed else response
        }
        firstRes
    }

    suspend fun fetchAccountProfile(): CloudApiResult<CloudAccountProfile> {
        val tokens = tokenStore.load() ?: return CloudApiResult.Error("Не выполнен вход в аккаунт.", 401)
        return when (val res = authorizedJsonRequest("GET", "/v1/account/profile")) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> {
                val subRes = authorizedJsonRequest("GET", "/v1/subscriptions/status")
                val combined = if (subRes is CloudApiResult.Success) {
                    buildJsonObject {
                        res.data.forEach { (k, v) -> put(k, v) }
                        subRes.data["plans"]?.let { put("plans", it) }
                        subRes.data["paymentProviderConfigured"]?.let { put("paymentProviderConfigured", it) }
                    }
                } else res.data
                refreshMutex.withLock {
                    if (currentTokens()?.userId != tokens.userId || res.data.obj("user")?.str("id") != tokens.userId) {
                        return@withLock CloudApiResult.Error("Аккаунт изменился. Повторите действие.")
                    }
                    val prof = persistAccountStateFromResponse(combined, tokens)
                    CloudApiResult.Success(prof)
                }
            }
        }
    }

    suspend fun restoreSubscription(): CloudApiResult<CloudAccountProfile> {
        val res = authorizedJsonRequest("POST", "/v1/subscriptions/restore", buildJsonObject {})
        if (res is CloudApiResult.Error) return res
        return fetchAccountProfile()
    }

    suspend fun verifyPurchase(provider: String, purchaseToken: String, productId: String): CloudApiResult<CloudAccountProfile> {
        val body = buildJsonObject {
            put("provider", provider)
            put("purchaseToken", purchaseToken)
            put("productId", productId)
        }
        val res = authorizedJsonRequest("POST", "/v1/subscriptions/verify", body)
        if (res is CloudApiResult.Error) return res
        return fetchAccountProfile()
    }

    suspend fun cancelSubscription(): CloudApiResult<CloudAccountProfile> {
        val res = authorizedJsonRequest("POST", "/v1/subscriptions/cancel", buildJsonObject {})
        if (res is CloudApiResult.Error) return res
        return fetchAccountProfile()
    }

    suspend fun exportAccountDataJson(): CloudApiResult<String> = when (val res = authorizedJsonRequest("GET", "/v1/account/export")) {
        is CloudApiResult.Error -> res
        is CloudApiResult.Success -> CloudApiResult.Success(res.data.toString())
    }

    suspend fun signOut(context: Context? = null, allDevices: Boolean = false) {
        runCatching {
            authorizedJsonRequest("POST", "/v1/auth/logout", buildJsonObject { put("allDevices", allDevices) })
        }
        clearLocalSessionOnly()
        if (context != null) googleAuth.clearCredentialState(context)
    }

    suspend fun deleteAccount(context: Context? = null): CloudApiResult<Unit> {
        val res = authorizedJsonRequest("DELETE", "/v1/account")
        if (res is CloudApiResult.Error) return res
        clearLocalSessionOnly()
        if (context != null) googleAuth.clearCredentialState(context)
        return CloudApiResult.Success(Unit)
    }

    private suspend fun clearLocalSessionOnly() {
        tokenStore.clear()
        _profile.value = null
        prefs.update {
            it.copy(
                account = AccountState(),
                quota = CloudQuotaState(),
                developerServerVerified = false,
                developerKeyPrefix = "",
                developerActivatedAtMs = 0L,
                developerPreviewEnabled = false,
                privateSimulationEnabled = false,
                developerIdentityPreviewEnabled = false,
                devSimulationToken = "",
                cloudSyncLocalChatsConsent = false,
                lastActiveSessionId = ""
            )
        }
        runCatching {
            val cm = android.webkit.CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
    }

    private suspend fun persistAccountStateFromResponse(
        obj: JsonObject,
        tokens: StoredSessionTokens
    ): CloudAccountProfile {
        val user = obj.obj("user")
        val ent = obj.obj("entitlement")
        val devObj = obj.obj("developerKey")
        val quotaObj = obj.obj("quota")
        val subObj = obj.obj("subscription")
        val syncObj = obj.obj("sync")

        val rawTierName = ent?.strOrNull("tier")
            ?: user?.strOrNull("tier")
            ?: "FREE"
        val parsedTier = runCatching { SubscriptionTier.valueOf(rawTierName.uppercase()) }.getOrDefault(SubscriptionTier.FREE)
        val isDevFromServer = parsedTier == SubscriptionTier.DEVELOPER ||
            devObj?.bool("active") == true ||
            ent?.bool("developerKeyActive") == true ||
            user?.bool("isDeveloper") == true
        val tier = if (isDevFromServer) SubscriptionTier.DEVELOPER else parsedTier
        val licenseCat = if (isDevFromServer) {
            SubscriptionTier.DEVELOPER.title
        } else {
            ent?.strOrNull("licenseCategory")
                ?: user?.strOrNull("licenseCategory")
                ?: tier.title
        }
        val devPrefix = devObj?.strOrNull("keyPrefix")
            ?: ent?.strOrNull("developerKeyPrefix")
            ?: user?.strOrNull("developerKeyPrefix")
            ?: ""
        val devActivatedAt = devObj?.lng("activatedAtEpochMs")
            ?: ent?.lng("developerActivatedAtEpochMs")
            ?: user?.lng("developerActivatedAt")
            ?: 0L

        val userId = user?.str("id").orEmpty().ifBlank { tokens.userId }
        val username = user?.str("username").orEmpty().lowercase(java.util.Locale.ROOT)
        val googleSub = user?.str("googleSub").orEmpty().ifBlank { tokens.googleSub }
        val email = user?.str("email").orEmpty()
        val recoveryEmail = user?.str("recoveryEmail").orEmpty()
        val recoveryVerified = user?.bool("recoveryEmailVerified") == true
        val displayName = user?.str("displayName").orEmpty()
        val bio = user?.str("bio").orEmpty()
        val avatarUrl = user?.str("avatarUrl").orEmpty()
        val avatarMediaId = user?.str("avatarMediaId").orEmpty()
        val timezoneId = user?.str("timezoneId").orEmpty().ifBlank { java.time.ZoneId.systemDefault().id }
        val searchableByUsername = user?.bool("searchableByUsername") ?: true
        val allowFriendRequests = user?.bool("allowFriendRequests") ?: true
        val linkedProviders = (user?.get("linkedProviders") as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull
        }.orEmpty()

        val plans = (obj["plans"] as? JsonArray)?.mapNotNull { el ->
            val p = el as? JsonObject ?: return@mapNotNull null
            CloudPlanInfo(
                tier = p.strOrNull("tier") ?: return@mapNotNull null,
                name = p.str("name"),
                priceRub = p.intVal("priceRub") ?: 0,
                dailyLimit = p.intVal("dailyLimit") ?: FREE_DAILY_CLOUD_LIMIT,
                maxContextTokens = p.intVal("maxContextTokens") ?: 24000,
                chatHistory = p.bool("chatHistory") ?: false,
                experimentalProfiles = p.bool("experimentalProfiles") ?: false,
                allReasoningLevels = p.bool("allReasoningLevels") ?: false
            )
        }.orEmpty()

        val subInfo = subObj?.let {
            CloudSubscriptionInfo(
                id = it.str("id"),
                tier = it.strOrNull("tier") ?: tier.name,
                status = it.strOrNull("status") ?: "ACTIVE",
                provider = it.strOrNull("provider") ?: "none",
                activatedAtEpochMs = it.lng("activatedAtEpochMs") ?: 0L,
                expiresAtEpochMs = it.lng("expiresAtEpochMs"),
                canceledAtEpochMs = it.lng("canceledAtEpochMs"),
                autoRenew = it.bool("autoRenew") ?: false
            )
        }

        val profile = CloudAccountProfile(
            userId = userId,
            username = username,
            googleSub = googleSub,
            displayName = displayName,
            bio = bio,
            email = email,
            recoveryEmail = recoveryEmail,
            recoveryEmailVerified = recoveryVerified,
            avatarUrl = avatarUrl,
            avatarMediaId = avatarMediaId,
            timezoneId = timezoneId,
            searchableByUsername = searchableByUsername,
            allowFriendRequests = allowFriendRequests,
            linkedProviders = linkedProviders,
            tier = tier,
            licenseCategory = licenseCat,
            subscription = subInfo,
            paymentProviderConfigured = obj.bool("paymentProviderConfigured") ?: false,
            plans = plans,
            latestServerSeq = syncObj?.lng("latestSeq") ?: 0L,
            hasCloudData = syncObj?.bool("hasCloudData") ?: false,
            devicesCount = (obj["devices"] as? JsonArray)?.size ?: 1
        )
        _profile.value = profile

        val parsedQuota = quotaObj?.let { q ->
            CloudQuotaState(
                tier = tier,
                licenseCategory = licenseCat,
                usedToday = q["usedToday"]?.jsonPrimitive?.intOrNull ?: 0,
                dailyLimit = if (isDevFromServer) -1 else (q["dailyLimit"]?.jsonPrimitive?.intOrNull ?: FREE_DAILY_CLOUD_LIMIT),
                remainingToday = if (isDevFromServer) -1 else (q["remainingToday"]?.jsonPrimitive?.intOrNull ?: FREE_DAILY_CLOUD_LIMIT),
                unlimitedDailyRequests = isDevFromServer || (q["unlimitedDailyRequests"]?.jsonPrimitive?.booleanOrNull == true),
                resetAtEpochMs = q["resetAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                serverTimeEpochMs = q["serverTimeEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                maxImagesPerRequest = q["maxImages"]?.jsonPrimitive?.intOrNull ?: 2,
                cloudScheduleImport = isDevFromServer || (q["cloudScheduleImport"]?.jsonPrimitive?.booleanOrNull ?: true),
                cloudHomeworkImport = isDevFromServer || (q["cloudHomeworkImport"]?.jsonPrimitive?.booleanOrNull ?: true),
                premiumWidgets = isDevFromServer || (q["premiumWidgets"]?.jsonPrimitive?.booleanOrNull
                    ?: (tier in setOf(SubscriptionTier.LITE, SubscriptionTier.PRO, SubscriptionTier.ULTRA, SubscriptionTier.LIFETIME))),
                experimentalProfiles = isDevFromServer || (q["experimentalProfiles"]?.jsonPrimitive?.booleanOrNull ?: false),
                allReasoningLevels = isDevFromServer || (q["allReasoningLevels"]?.jsonPrimitive?.booleanOrNull ?: false)
            )
        }

        prefs.update { curr ->
            val hasExplicitDevState = devObj != null || ent != null || user?.containsKey("isDeveloper") == true
            val verifiedDev = if (hasExplicitDevState) isDevFromServer else (isDevFromServer || (curr.account.userId == userId && curr.developerServerVerified))
            curr.copy(
                account = AccountState(
                    signedIn = true,
                    userId = userId,
                    username = username,
                    email = email,
                    displayName = displayName,
                    bio = bio,
                    avatarMediaId = avatarMediaId,
                    tier = tier,
                    licenseCategory = licenseCat,
                    // Never store raw tokens in plaintext DataStore — Keystore holds tokens!
                    token = ""
                ),
                quota = parsedQuota ?: if (curr.account.userId == userId) curr.quota else CloudQuotaState(tier = tier),
                developerServerVerified = verifiedDev,
                developerKeyPrefix = if (verifiedDev) devPrefix.ifBlank { curr.developerKeyPrefix } else "",
                developerActivatedAtMs = if (verifiedDev) (if (devActivatedAt > 0L) devActivatedAt else curr.developerActivatedAtMs) else 0L
            )
        }
        return profile
    }

    private fun buildAuthRequest(method: String, url: String, accessToken: String, body: JsonObject?): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("X-SchoolFlow-Client", "schoolflow-android")
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> if (body != null) builder.delete(body.toString().toRequestBody(jsonMedia)) else builder.delete()
            else -> builder.method(method.uppercase(), (body?.toString() ?: "{}").toRequestBody(jsonMedia))
        }
        return builder.build()
    }

    private fun executeJson(request: Request, client: OkHttpClient = http): CloudApiResult<JsonObject> =
        readJsonResponse { client.newCall(request).execute() }

    private suspend fun executeSyncJson(request: Request): CloudApiResult<JsonObject> =
        suspendCancellableCoroutine { continuation ->
            val call = syncHttp.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(networkError(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = readJsonResponse { response }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }

    private fun networkError(error: IOException): CloudApiResult.Error =
        if (error is java.io.InterruptedIOException) {
            CloudApiResult.Error("Сервер не ответил вовремя. Повторите попытку.", 408, "timeout")
        } else {
            CloudApiResult.Error("Нет подключения к облаку. Приложение продолжает работать автономно.", 0, "network_error")
        }

    private fun readJsonResponse(execute: () -> Response): CloudApiResult<JsonObject> {
        return try {
            execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val parsed = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                if (resp.isSuccessful && parsed != null) {
                    CloudApiResult.Success(parsed)
                } else {
                    val code = parsed?.str("error").orEmpty()
                    val msg = parsed?.strOrNull("message") ?: when (resp.code) {
                        401 -> "Сессия истекла. Войдите в аккаунт повторно."
                        403 -> "Доступ ограничен для текущего тарифа."
                        429 -> "Превышен лимит запросов. Попробуйте позже."
                        else -> "Сервис временно недоступен. Попробуйте позже."
                    }
                    CloudApiResult.Error(msg, httpCode = resp.code, code = code)
                }
            }
        } catch (error: IOException) {
            networkError(error)
        } catch (_: Exception) {
            CloudApiResult.Error("Не удалось выполнить запрос. Проверьте подключение к интернету.", 0, "client_error")
        }
    }

}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.strOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.str(key: String): String = strOrNull(key).orEmpty()
private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.intVal(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
