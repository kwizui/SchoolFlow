package app.schoolflow.auth

import android.content.Context
import android.os.Build
import app.schoolflow.BuildConfig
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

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
    val timezoneId: String = "UTC",
    val linkedProviders: List<String> = emptyList(),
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
 * Audited open-source extraction of SchoolFlow's cloud account session manager.
 *
 * Covers:
 * - Google Credential Manager sign-in with server-issued nonce
 * - Native SchoolFlow account registration/login (never accepts MESH or Gosuslugi passwords)
 * - Single-flight refresh-token rotation under [refreshMutex]
 * - Active session listing & revocation, password change/reset, Google account linking
 * - Sign-out (local & all devices) and account deletion
 *
 * Non-auth subsystems (billing/subscriptions, private server endpoints, closed sync modules)
 * are intentionally excluded from this public repository.
 */
@Singleton
class CloudSessionManager @Inject constructor(
    private val tokenStore: SessionTokenStorage,
    private val googleAuth: GoogleAuthManager,
    private val backendConfig: BackendAuthConfig,
    private val metadataStore: SessionMetadataStore,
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

    private val _profile = MutableStateFlow<CloudAccountProfile?>(null)
    val profile: StateFlow<CloudAccountProfile?> = _profile.asStateFlow()

    fun deviceId(): String = tokenStore.getOrCreateDeviceId()

    fun currentTokens(): StoredSessionTokens? = tokenStore.load()

    suspend fun baseUrl(): String {
        val raw = backendConfig.baseUrl().trim().trimEnd('/')
        require(raw.startsWith("https://", ignoreCase = true) ||
            (backendConfig.allowInsecureHttpInDev && raw.startsWith("http://", ignoreCase = true))
        ) {
            "Backend URL must use HTTPS."
        }
        return raw
    }

    suspend fun checkUsernameAvailability(username: String): CloudApiResult<UsernameAvailability> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(username.trim(), "UTF-8")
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

    suspend fun registerAccount(
        username: String,
        password: String,
        passwordConfirm: String,
        displayName: String,
        bio: String = "",
        recoveryEmail: String = "",
        timezoneId: String = ZoneId.systemDefault().id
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
            put("device", buildDeviceJson())
        }
        val req = Request.Builder()
            .url("${baseUrl()}/v1/auth/register-account")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        completeAuthTokenResponse(executeJson(req))
    }

    suspend fun signInWithPassword(login: String, password: String): CloudApiResult<GoogleSignInOutcome> =
        authenticateWithPasswordEndpoint("/v1/auth/password/login", login, password)

    private suspend fun authenticateWithPasswordEndpoint(
        endpoint: String,
        login: String,
        password: String
    ): CloudApiResult<GoogleSignInOutcome> = withContext(Dispatchers.IO) {
        val cleanLogin = login.trim().lowercase(Locale.ROOT)
        if (cleanLogin.length < 3) {
            return@withContext CloudApiResult.Error("Укажите логин или e-mail (минимум 3 символа).")
        }
        if (password.isEmpty()) {
            return@withContext CloudApiResult.Error("Введите пароль.")
        }
        val payload = buildJsonObject {
            put("login", cleanLogin)
            put("password", password)
            put("device", buildDeviceJson())
        }
        val req = Request.Builder()
            .url("${baseUrl()}$endpoint")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        completeAuthTokenResponse(executeJson(req))
    }

    suspend fun signInWithGoogle(activityContext: Context): CloudApiResult<GoogleSignInOutcome> {
        if (!googleAuth.isConfigured()) {
            return CloudApiResult.Error(
                "Для входа через Google необходимо указать GOOGLE_WEB_CLIENT_ID в конфигурации сборки и на сервере SchoolFlow.",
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
        val req = Request.Builder()
            .url("${baseUrl()}/v1/auth/google/nonce")
            .post("{}".toRequestBody(jsonMedia))
            .build()
        when (val res = executeJson(req)) {
            is CloudApiResult.Error -> res
            is CloudApiResult.Success -> {
                val nonce = res.data["nonce"]?.jsonPrimitive?.content.orEmpty()
                if (nonce.isBlank()) CloudApiResult.Error("Сервер не выдал одноразовый nonce.")
                else CloudApiResult.Success(nonce)
            }
        }
    }

    suspend fun completeGoogleIdTokenSignIn(idToken: String, nonce: String): CloudApiResult<GoogleSignInOutcome> =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("idToken", idToken)
                put("nonce", nonce)
                put("device", buildDeviceJson())
            }
            val req = Request.Builder()
                .url("${baseUrl()}/v1/auth/google")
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
        val enc = URLEncoder.encode(sessionId, "UTF-8")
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

    /**
     * Automatically restores session on app launch without requiring re-login.
     * Safe when offline: keeps cached session intact if backend is temporarily unreachable.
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
                "Для этого запроса требуется защищённое соединение HTTPS.",
                426,
                "tls_required"
            )
        }
        val isSync = path.startsWith("/v1/sync/")
        suspend fun execute(token: String): CloudApiResult<JsonObject> {
            val request = buildAuthRequest(method, "$base$path", token, body)
            return if (isSync) executeSyncJson(request) else executeJson(request)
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
            is CloudApiResult.Success -> refreshMutex.withLock {
                if (currentTokens()?.userId != tokens.userId || res.data.obj("user")?.str("id") != tokens.userId) {
                    return@withLock CloudApiResult.Error("Аккаунт изменился. Повторите действие.")
                }
                CloudApiResult.Success(persistAccountStateFromResponse(res.data, tokens))
            }
        }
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

    suspend fun clearLocalSessionOnly() {
        tokenStore.clear()
        _profile.value = null
        metadataStore.clearProfileMetadata()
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

    private suspend fun persistAccountStateFromResponse(
        obj: JsonObject,
        tokens: StoredSessionTokens
    ): CloudAccountProfile {
        val user = obj.obj("user")
        val profile = CloudAccountProfile(
            userId = user?.str("id").orEmpty().ifBlank { tokens.userId },
            username = user?.str("username").orEmpty().lowercase(Locale.ROOT),
            googleSub = user?.str("googleSub").orEmpty().ifBlank { tokens.googleSub },
            displayName = user?.str("displayName").orEmpty(),
            bio = user?.str("bio").orEmpty(),
            email = user?.str("email").orEmpty(),
            recoveryEmail = user?.str("recoveryEmail").orEmpty(),
            recoveryEmailVerified = user?.bool("recoveryEmailVerified") == true,
            avatarUrl = user?.str("avatarUrl").orEmpty(),
            timezoneId = user?.str("timezoneId").orEmpty().ifBlank { ZoneId.systemDefault().id },
            linkedProviders = (user?.get("linkedProviders") as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
            }.orEmpty(),
            devicesCount = (obj["devices"] as? JsonArray)?.size ?: 1
        )
        _profile.value = profile
        metadataStore.persistProfileMetadata(profile)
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

    private fun executeJson(request: Request): CloudApiResult<JsonObject> =
        readJsonResponse { http.newCall(request).execute() }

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
                        403 -> "Доступ ограничен."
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
