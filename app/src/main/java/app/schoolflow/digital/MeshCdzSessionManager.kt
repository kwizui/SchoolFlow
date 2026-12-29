package app.schoolflow.digital

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.SchoolDatabase
import app.schoolflow.diary.DiaryAuthExchangeResult
import app.schoolflow.diary.DiaryOAuthManager
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.MeshCookieRefresh
import app.schoolflow.diary.session.AuthenticationErrorHandler
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.RequestGateResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authorized EOM session bundle held strictly in memory for `uchebnik.mos.ru`.
 *
 * Protocol adapted under MIT License from `CdzSessionBootstrap` and `CdzCookieJar`
 * in MESH Expressive (Copyright (c) 2026 ametistik1337), rewritten on OkHttp and
 * `kotlinx.serialization` with zero anti-fraud spoofing and zero mutation of
 * SchoolFlow's persisted [DiaryOAuthTokens].
 */
data class MeshCdzSessionAuth(
    val accessTokenEom: String,
    val userId: String,
    val profileId: String,
    val profileJson: String,
    val cookies: Map<String, String>,
    val schoolToken: String,
    val personId: String,
    val isCollege: Boolean,
    val roleId: String,
    val issuedAtMs: Long = System.currentTimeMillis()
) {
    override fun toString(): String = "MeshCdzSessionAuth([REDACTED])"

    fun cookieHeader(): String = cookies.entries
        .filter { it.key.isNotBlank() && it.value.isNotBlank() }
        .joinToString("; ") { "${it.key}=${it.value}" }

    fun isStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = EOM_SOFT_TTL_MS): Boolean =
        (nowMs - issuedAtMs) >= maxAgeMs

    companion object {
        const val EOM_SOFT_TTL_MS: Long = 10L * 60L * 1000L // refresh proactively before 15m EOM expiry
    }
}

interface MeshCdzTokenSource {
    suspend fun acquire(ownerKey: String, forceRefresh: Boolean, failedToken: String? = null): Result<Pair<DiaryAccountEntity, DiaryOAuthTokens>>
}

@Singleton
class MeshCdzSessionManager internal constructor(
    private val httpClient: OkHttpClient,
    private val tokenSource: MeshCdzTokenSource,
    private val schoolBaseUrl: String = SCHOOL_BASE,
    private val eomBaseUrl: String = EOM_BASE
) {
    @Inject
    constructor(
        sharedHttpClient: OkHttpClient,
        db: SchoolDatabase,
        oauthManager: DiaryOAuthManager
    ) : this(
        httpClient = sharedHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .build(),
        tokenSource = object : MeshCdzTokenSource {
            override suspend fun acquire(
                ownerKey: String,
                forceRefresh: Boolean,
                failedToken: String?
            ): Result<Pair<DiaryAccountEntity, DiaryOAuthTokens>> {
                val safeOwner = ownerKey.ifBlank { "local" }
                val accounts = withContext(Dispatchers.IO) {
                    db.diary().accountsForOwner(safeOwner)
                }
                val account = accounts.firstOrNull { it.providerId == DiaryProviderId.MESH.wireId && it.active }
                    ?: accounts.firstOrNull { it.providerId == DiaryProviderId.MESH.wireId }
                    ?: return Result.failure(
                        MeshCdzAuthRequiredException("Аккаунт МЭШ не подключён. Войдите в МЭШ в настройках.")
                    )
                return when (
                    val res = oauthManager.refreshTokensSafely(
                        accountId = account.id,
                        providerId = DiaryProviderId.MESH,
                        accountDisplayName = account.displayName,
                        force = forceRefresh,
                        failedAccessToken = failedToken,
                        // HARD CDZ ISOLATION: errors inside a single ЦДЗ/EOM assignment MUST NEVER
                        // terminate or log out the user's primary МЭШ session!
                        allowGlobalLogout = false
                    )
                ) {
                    is DiaryAuthExchangeResult.Success -> Result.success(account to res.tokens)
                    is DiaryAuthExchangeResult.Failure -> {
                        when (val err = res.error) {
                            is app.schoolflow.diary.DiaryProviderError.Unauthorized ->
                                Result.failure(MeshCdzAuthRequiredException("Доступ к Библиотеке МЭШ не подтверждён. Основная сессия сохранена."))
                            is app.schoolflow.diary.DiaryProviderError.RateLimited ->
                                Result.failure(MeshCdzServiceUnavailableException(429, err.message))
                            is app.schoolflow.diary.DiaryProviderError.ServiceUnavailable ->
                                Result.failure(MeshCdzServiceUnavailableException(err.httpCode, err.message))
                            else ->
                                Result.failure(MeshCdzNetworkException(err.message.ifBlank { "МЭШ временно недоступен." }))
                        }
                    }
                }
            }
        }
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val sessionLocks = ConcurrentHashMap<String, Mutex>()
    private val cachedSessions = ConcurrentHashMap<String, MeshCdzSessionAuth>()
    private val lastForcedBootstrapMs = ConcurrentHashMap<String, Long>()

    suspend fun ensureSession(
        ownerKey: String,
        referer: String = "$eomBaseUrl/exam/",
        sharingKey: String = "",
        forceRefresh: Boolean = false,
        rejected: MeshCdzSessionAuth? = null
    ): MeshCdzSessionAuth = withContext(Dispatchers.IO) {
        val safeOwner = ownerKey.ifBlank { "local" }
        val lock = sessionLocks.getOrPut(safeOwner) { Mutex() }
        lock.withLock {
            val existing = cachedSessions[safeOwner]
            val now = System.currentTimeMillis()
            // A second response from the old session may arrive after a parallel renewal.
            // Compare instances inside the owner lock so it cannot evict the new one.
            if (existing != null && !existing.isStale(now) &&
                (!forceRefresh || (rejected != null && existing !== rejected))
            ) return@withLock existing
            if (rejected != null && existing === rejected) cachedSessions.remove(safeOwner)
            // Honor shared rate-limit / account-restriction backoff across all МЭШ hosts.
            when (val gate = RequestCoordinator.shared.checkAllowed(eomBaseUrl, now)) {
                is RequestGateResult.Blocked -> {
                    throw MeshCdzServiceUnavailableException(429, gate.backoff.reason)
                }
                RequestGateResult.Allowed -> Unit
            }
            // Prevent rapid forced EOM OAuth re-bootstrap storms (max 1 forced bootstrap per 30s per owner).
            if (forceRefresh) {
                val lastForced = lastForcedBootstrapMs[safeOwner] ?: 0L
                if (now - lastForced in 0L until FORCED_BOOTSTRAP_COOLDOWN_MS && (existing != null || rejected != null)) {
                    app.schoolflow.diary.session.SessionDiagnostics.record(
                        category = app.schoolflow.diary.session.SessionDiagnosticCategory.CDZ_ISOLATION,
                        code = "EOM_FORCE_COOLDOWN",
                        accountId = safeOwner
                    )
                    if (existing != null && existing !== rejected && !existing.isStale(now)) return@withLock existing
                    throw MeshCdzAuthRequiredException("Библиотека МЭШ не подтвердила вход. Повторите вход в МЭШ.")
                }
            }
            val (account, tokens) = tokenSource.acquire(
                ownerKey = safeOwner,
                forceRefresh = false,
                failedToken = null
            ).getOrElse { throw it }

            val jar = LinkedHashMap<String, String>()
            if (!forceRefresh && existing != null) {
                jar.putAll(existing.cookies)
            }
            MeshCookieRefresh.parseJar(tokens.authCookiesJson).forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) jar[k] = v
            }
            val rawSchoolToken = tokens.accessToken.removePrefix("Bearer ").trim()
            val roleValue = if (tokens.isCollege) "59:${tokens.roleId.ifBlank { "32" }}" else "2:${tokens.roleId.ifBlank { "1" }}"
            val personId = extractPersonGuid(rawSchoolToken)
                .ifBlank { account.externalStudentId }
                .ifBlank { tokens.externalUserId }

            if (rawSchoolToken.isNotBlank()) {
                jar["aupd_token"] = rawSchoolToken
            }
            if (jar["aupd_current_role"].isNullOrBlank()) {
                jar["aupd_current_role"] = roleValue
            }
            if (jar["student_person_id"].isNullOrBlank() && personId.isNotBlank()) {
                jar["student_person_id"] = personId
            }
            if (forceRefresh) {
                jar.remove("Session-Id-External")
                jar.remove("Session-Eom-Profile")
            }

            val established = establishEomAuth(
                jar = jar,
                account = account,
                tokens = tokens,
                rawSchoolToken = rawSchoolToken,
                personId = personId,
                referer = referer,
                sharingKey = sharingKey
            ) ?: throw MeshCdzAuthRequiredException(
                "Не удалось открыть сессию Библиотеки МЭШ. Повторите вход или откройте задание в браузере."
            )

            if (forceRefresh) lastForcedBootstrapMs[safeOwner] = System.currentTimeMillis()
            cachedSessions[safeOwner] = established
            established
        }
    }

    internal fun discardRejected(ownerKey: String, rejected: MeshCdzSessionAuth) {
        cachedSessions.computeIfPresent(ownerKey.ifBlank { "local" }) { _, current ->
            if (current === rejected) null else current
        }
    }

    fun invalidate(ownerKey: String) {
        val safeOwner = ownerKey.ifBlank { "local" }
        cachedSessions.remove(safeOwner)
    }

    internal suspend fun getSchoolToken(ownerKey: String, forceRefresh: Boolean = false, failedToken: String? = null): Pair<DiaryAccountEntity, DiaryOAuthTokens> =
        tokenSource.acquire(ownerKey.ifBlank { "local" }, forceRefresh, failedToken).getOrElse { throw it }

    internal fun buildSeededCookiesForUrl(
        auth: MeshCdzSessionAuth?,
        tokens: DiaryOAuthTokens?,
        account: DiaryAccountEntity?,
        url: String
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        if (tokens != null) {
            MeshCookieRefresh.parseJar(tokens.authCookiesJson).forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) merged[k] = v
            }
        }
        auth?.cookies?.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) merged[k] = v
        }
        val rawSchoolToken = tokens?.accessToken?.removePrefix("Bearer ")?.trim()
            ?: auth?.schoolToken.orEmpty()
        val isMeshHost = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("").let { host ->
            host == "mos.ru" || host.endsWith(".mos.ru")
        }
        if (isMeshHost && rawSchoolToken.isNotBlank()) {
            if (merged["aupd_token"].isNullOrBlank()) merged["aupd_token"] = rawSchoolToken
            val isCollege = tokens?.isCollege ?: auth?.isCollege ?: false
            val roleId = (tokens?.roleId ?: auth?.roleId).orEmpty().ifBlank { if (isCollege) "32" else "1" }
            if (merged["aupd_current_role"].isNullOrBlank()) {
                merged["aupd_current_role"] = if (isCollege) "59:$roleId" else "2:$roleId"
            }
            val personId = auth?.personId?.ifBlank { null }
                ?: account?.externalStudentId?.ifBlank { null }
                ?: extractPersonGuid(rawSchoolToken)
            if (merged["student_person_id"].isNullOrBlank() && personId.isNotBlank()) {
                merged["student_person_id"] = personId
            }
        }
        return merged
    }

    private fun establishEomAuth(
        jar: MutableMap<String, String>,
        account: DiaryAccountEntity,
        tokens: DiaryOAuthTokens,
        rawSchoolToken: String,
        personId: String,
        referer: String,
        sharingKey: String
    ): MeshCdzSessionAuth? {
        var eomToken: String? = null
        var profileIdOverride: String? = null
        var refreshed = false

        if (hasEomSessionCookies(jar)) {
            val res = runCatching { refreshEomOnce(jar, referer, sharingKey) }
                .getOrElse { err ->
                    if (err is CancellationException || err is MeshCdzNetworkException || err is MeshCdzServiceUnavailableException) throw err
                    null
                }
            if (res != null && !res.token.isNullOrBlank()) {
                eomToken = res.token
                profileIdOverride = res.profileId
                refreshed = true
            }
        }

        if (!refreshed) {
            jar.remove("Session-Id-External")
            jar.remove("Session-Eom-Profile")
            val boot = bootstrapOAuthSession(jar, rawSchoolToken)
            if (boot != null) {
                jar.putAll(boot.cookies)
                if (!boot.token.isNullOrBlank()) eomToken = boot.token
            }
            val res = refreshEomOnce(jar, referer, sharingKey)
            if (res != null) {
                if (!res.token.isNullOrBlank()) eomToken = res.token
                if (!res.profileId.isNullOrBlank()) profileIdOverride = res.profileId
            }
        }

        val accessToken = eomToken?.takeIf { it.isNotBlank() } ?: return null
        val claims = decodeJwtClaims(accessToken)
        val userId = claims.stringField("usr")
            .ifBlank { claims.stringField("sub") }
            .ifBlank { jar["obr_id"].orEmpty() }
            .ifBlank { tokens.externalUserId }
            .ifBlank { account.externalStudentId }
            .ifBlank { tokens.profileId }

        val profiles = (claims["prf"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val preferredId = profileIdOverride?.takeIf { it.isNotBlank() }
        val profileObj = if (preferredId != null) {
            profiles.firstOrNull { it.stringField("id") == preferredId }
                ?: profiles.firstOrNull { it.stringField("type") == "student" }
                ?: profiles.firstOrNull()
        } else {
            profiles.firstOrNull { it.stringField("type") == "student" }
                ?: profiles.firstOrNull()
        }
        val profileId = preferredId
            ?: profileObj?.stringField("id")?.takeIf { it.isNotBlank() }
            ?: tokens.profileId.ifBlank { account.externalStudentId }
        val profileJson = buildProfileHeaderJson(profileObj, profileId)

        return MeshCdzSessionAuth(
            accessTokenEom = accessToken,
            userId = userId,
            profileId = profileId,
            profileJson = profileJson,
            cookies = jar.toMap(),
            schoolToken = rawSchoolToken,
            personId = personId,
            isCollege = tokens.isCollege,
            roleId = tokens.roleId.ifBlank { "1" }
        )
    }

    private class EomRefreshResult(val token: String?, val profileId: String?)

    private fun checkLibraryResponse(url: String, status: Int, raw: String, retryAfter: String?) {
        val requests = RequestCoordinator.shared
        val pause = when {
            AuthenticationErrorHandler.isAccountRestrictionResponse(status, raw) ->
                requests.recordAccountRestriction(url, retryAfter)
            status == 429 -> requests.recordRateLimit(url, retryAfter)
            status >= 500 -> throw MeshCdzServiceUnavailableException(
                status, "Библиотека МЭШ временно недоступна. Попробуйте позже."
            )
            else -> return
        }
        throw MeshCdzServiceUnavailableException(429, pause.reason)
    }

    private fun refreshEomOnce(
        jar: MutableMap<String, String>,
        referer: String,
        sharingKey: String
    ): EomRefreshResult? {
        val url = "${eomBaseUrl.trimEnd('/')}/acl/api/session/v2/refresh"
        val reqBuilder = Request.Builder()
            .url(url)
            .post("null".toRequestBody("application/json".toMediaType()))
            .header("User-Agent", STANDARD_USER_AGENT)
            .header("Accept", "application/json;charset=UTF-8")
            .header("Content-Type", "application/json")
            .header("X-Mes-Subsystem", "testw")
            .header("Origin", eomBaseUrl.trimEnd('/'))
            .header("Referer", referer)
        if (sharingKey.isNotBlank()) {
            reqBuilder.header("Sharing-key", sharingKey)
        }
        if (jar.isNotEmpty()) {
            reqBuilder.header("Cookie", cookieHeader(jar))
        }
        return try {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                storeSetCookies(resp.headers("Set-Cookie"), jar)
                val raw = resp.body?.string().orEmpty()
                checkLibraryResponse(url, resp.code, raw, resp.header("Retry-After"))
                if (!resp.isSuccessful) {
                    return null
                }
                parseRefreshPayload(raw)
            }
        } catch (e: IOException) {
            throw MeshCdzNetworkException("Нет связи с сервером МЭШ. Проверьте интернет.", e)
        }
    }

    private class BootstrapResult(val token: String?, val cookies: Map<String, String>)

    /**
     * Standard OAuth 2.0 authorization code exchange between `school.mos.ru` and `uchebnik.mos.ru`.
     * Uses only the user's authorized session credentials; manual hop tracking validates `state`.
     */
    private fun bootstrapOAuthSession(
        cookies: MutableMap<String, String>,
        schoolBearer: String
    ): BootstrapResult? {
        if (cookies.isEmpty() && schoolBearer.isBlank()) return null
        val state = UUID.randomUUID().toString().replace("-", "")
        var current = buildAuthorizeUrl(state, schoolBaseUrl, eomBaseUrl)
        var code: String? = null
        var callbackState: String? = null

        for (hop in 0 until 8) {
            val response = executeBootstrapGet(current, cookies, schoolBearer, HTML_ACCEPT)
            if (response.status !in 200..399) return null
            val next = response.location ?: extractMetaRefreshUrl(response.body) ?: return null
            val resolved = resolveUrl(current, next)
            if (isUchebnikAuthenticateUrl(resolved, eomBaseUrl)) {
                val pair = extractCodeAndState(resolved) ?: return null
                code = pair.first
                callbackState = pair.second
                break
            }
            current = resolved
        }

        val freshCode = code ?: return null
        val freshState = callbackState ?: return null
        if (freshState != state) return null

        var callback = executeBootstrapGet(
            url = buildCallbackUrl(freshState, freshCode, eomBaseUrl, v2 = true),
            cookies = cookies,
            schoolBearer = schoolBearer,
            accept = "application/json, text/plain, */*"
        )
        if (callback.status == 404 || callback.status == 405) {
            callback = executeBootstrapGet(
                url = buildCallbackUrl(freshState, freshCode, eomBaseUrl, v2 = false),
                cookies = cookies,
                schoolBearer = schoolBearer,
                accept = "application/json, text/plain, */*"
            )
        }
        if (callback.status !in 200..299) return null

        val parsed = parseRefreshPayload(callback.body)
        if (parsed?.token.isNullOrBlank() && !hasEomSessionCookies(cookies)) {
            return null
        }
        return BootstrapResult(parsed?.token, cookies.toMap())
    }

    private class BootstrapHttpResponse(val status: Int, val location: String?, val body: String)

    private fun executeBootstrapGet(
        url: String,
        cookies: MutableMap<String, String>,
        schoolBearer: String,
        accept: String
    ): BootstrapHttpResponse {
        val host = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        val bearer = cookies["aet"]?.takeIf { it.isNotBlank() }
            ?: cookies["auth_token"]?.takeIf { it.isNotBlank() }
            ?: cookies["aupd_token"]?.takeIf { it.isNotBlank() }
            ?: schoolBearer
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", STANDARD_USER_AGENT)
            .header("Accept", accept)
            .header("Accept-Language", "ru-RU,ru;q=0.9")
            .header("Referer", "${eomBaseUrl.trimEnd('/')}/exam/")
            .apply {
                val uri = runCatching { URI(url.trim()) }.getOrNull()
                val scheme = uri?.scheme?.lowercase().orEmpty()
                val baseUri = runCatching { URI(eomBaseUrl.trim()) }.getOrNull()
                val isLocalOverride = baseUri != null &&
                    (baseUri.host.equals("127.0.0.1", ignoreCase = true) || baseUri.host.equals("localhost", ignoreCase = true)) &&
                    scheme == baseUri.scheme?.lowercase() && host == baseUri.host?.lowercase() && uri?.port == baseUri.port
                val isMosAuthHost = scheme == "https" &&
                    (host == "mos.ru" || host.endsWith(".mos.ru") || host == "mosreg.ru" || host.endsWith(".mosreg.ru"))
                val allowCreds = isMosAuthHost || isLocalOverride
                if (allowCreds && bearer.isNotBlank()) {
                    header("Authorization", "Bearer $bearer")
                }
                if (allowCreds && cookies.isNotEmpty()) {
                    header("Cookie", cookieHeader(cookies))
                }
            }
            .build()
        val gate = RequestCoordinator.shared.checkAllowed(url)
        if (gate is RequestGateResult.Blocked) throw MeshCdzServiceUnavailableException(429, gate.backoff.reason)
        return try {
            httpClient.newCall(request).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                checkLibraryResponse(url, resp.code, body, resp.header("Retry-After"))
                storeSetCookies(resp.headers("Set-Cookie"), cookies)
                BootstrapHttpResponse(resp.code, resp.header("Location"), body)
            }
        } catch (e: IOException) {
            throw MeshCdzNetworkException("Сетевая ошибка при входе в Библиотеку МЭШ.", e)
        }
    }

    private fun parseRefreshPayload(raw: String): EomRefreshResult? {
        val text = raw.trim()
        if (text.isBlank()) return null
        if (looksLikeJwt(text)) return EomRefreshResult(text, null)
        return runCatching {
            val el = json.parseToJsonElement(text)
            when {
                el is JsonPrimitive && el.isString -> {
                    val v = el.content.trim()
                    if (looksLikeJwt(v)) EomRefreshResult(v, null) else null
                }
                el is JsonObject -> {
                    val tok = el.stringField("accessTokenEom").takeIf { it.isNotBlank() }
                    val pid = el.stringField("profileId").takeIf { it.isNotBlank() }
                    EomRefreshResult(tok, pid)
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun decodeJwtClaims(token: String): JsonObject {
        val part = token.substringAfter('.', "").substringBefore('.')
        if (part.isBlank()) return JsonObject(emptyMap())
        val padded = part + "=".repeat((4 - part.length % 4) % 4)
        return runCatching {
            val decoded = String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
            json.parseToJsonElement(decoded).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))
    }

    private fun extractPersonGuid(token: String): String {
        val claims = decodeJwtClaims(token)
        return claims.stringField("person_id")
            .ifBlank { claims.stringField("pid") }
            .ifBlank { claims.stringField("usr") }
            .ifBlank { claims.stringField("sub") }
    }

    private fun JsonObject.stringField(key: String): String {
        val prim = get(key) as? JsonPrimitive ?: return ""
        return prim.contentOrNull?.trim().orEmpty()
    }

    companion object {
        const val SCHOOL_BASE = "https://school.mos.ru"
        const val EOM_BASE = "https://uchebnik.mos.ru"
        internal const val STANDARD_USER_AGENT = "SchoolFlow/2.9.7-rc3 (Android)"
        private const val FORCED_BOOTSTRAP_COOLDOWN_MS = 30_000L
        private const val HTML_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        private const val OAUTH_SCOPE = "email phone profile oic_given_name oic_family_name oic_middle_name oic_birthdate"
        private const val ROLE_STUDENT = "student"

        internal fun cookieHeader(jar: Map<String, String>): String =
            jar.entries.filter { it.key.isNotBlank() && it.value.isNotBlank() }
                .joinToString("; ") { "${it.key}=${it.value}" }

        internal fun storeSetCookies(rawCookies: List<String>, jar: MutableMap<String, String>) {
            rawCookies.forEach { raw ->
                val pair = raw.substringBefore(';').trim()
                val eq = pair.indexOf('=')
                if (eq <= 0) return@forEach
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (name.isNotBlank()) {
                    if (value.isBlank()) jar.remove(name) else jar[name] = value
                }
            }
        }

        internal fun hasEomSessionCookies(jar: Map<String, String>): Boolean =
            jar.entries.any { (k, v) ->
                k.equals("Session-Id-External", ignoreCase = true) && v.isNotBlank()
            }

        internal fun looksLikeJwt(value: String): Boolean =
            value.count { it == '.' } == 2 && value.length > 40

        internal fun buildProfileHeaderJson(profile: JsonObject?, fallbackProfileId: String): String =
            buildJsonObject {
                val rawId = profile?.get("id") as? JsonPrimitive
                when {
                    rawId != null && rawId.contentOrNull?.isNotBlank() == true -> put("id", rawId)
                    fallbackProfileId.isNotBlank() -> fallbackProfileId.toLongOrNull()?.let { put("id", it) }
                        ?: put("id", fallbackProfileId)
                }
                val type = (profile?.get("type") as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotBlank() } ?: ROLE_STUDENT
                put("type", type)
            }.toString()

        internal fun buildAuthorizeUrl(
            state: String,
            schoolBaseUrl: String = SCHOOL_BASE,
            eomBaseUrl: String = EOM_BASE
        ): String {
            val school = schoolBaseUrl.trimEnd('/')
            val eom = eomBaseUrl.trimEnd('/')
            val redirect = "$eom/authenticate?" + encodeQuery(
                "backurl" to "/exam/",
                "role" to ROLE_STUDENT,
                "rgn" to "77"
            )
            return "$school/v1/oauth/sudir/authorize?" + encodeQuery(
                "client_id" to "library",
                "scope" to OAUTH_SCOPE,
                "response_type" to "code",
                "response_mode" to "query",
                "redirect_uri" to redirect,
                "state" to state
            )
        }

        internal fun buildCallbackUrl(
            state: String,
            code: String,
            eomBaseUrl: String = EOM_BASE,
            v2: Boolean = true
        ): String {
            val path = if (v2) "/acl/api/session/v2/callback" else "/acl/api/session/callback"
            return "${eomBaseUrl.trimEnd('/')}$path?" + encodeQuery(
                "state" to state,
                "code" to code,
                "rgn" to "77",
                "aupd_current_role" to ROLE_STUDENT
            )
        }

        internal fun extractMetaRefreshUrl(html: String): String? {
            val head = Regex(
                """(?is)<meta[^>]+http-equiv\s*=\s*["']?refresh["']?[^>]*content\s*=\s*["']([^"']+)["']"""
            ).find(html)?.groupValues?.getOrNull(1)
                ?: Regex(
                    """(?is)<meta[^>]+content\s*=\s*["']([^"']+)["'][^>]*http-equiv\s*=\s*["']?refresh["']?"""
                ).find(html)?.groupValues?.getOrNull(1)
                ?: return null
            val url = Regex("""(?i)url\s*=\s*(.+)$""").find(head)?.groupValues?.getOrNull(1)?.trim()
                ?: return null
            return url.replace("&amp;", "&").replace("&#38;", "&")
        }

        internal fun isUchebnikAuthenticateUrl(url: String, eomBaseUrl: String = EOM_BASE): Boolean = runCatching {
            val uri = URI(url)
            val eomHost = URI(eomBaseUrl).host.orEmpty()
            (uri.host?.equals("uchebnik.mos.ru", ignoreCase = true) == true ||
                (eomHost.isNotBlank() && uri.host?.equals(eomHost, ignoreCase = true) == true)) &&
                uri.path.orEmpty().startsWith("/authenticate")
        }.getOrDefault(false)

        internal fun extractCodeAndState(url: String): Pair<String, String>? = runCatching {
            val raw = URI(url).rawQuery ?: return@runCatching null
            val map = raw.split('&').mapNotNull { pair ->
                val key = runCatching { URLDecoder.decode(pair.substringBefore('='), "UTF-8") }.getOrDefault("")
                val valStr = runCatching { URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
                if (key.isBlank()) null else key to valStr
            }.toMap()
            val code = map["code"].orEmpty()
            val state = map["state"].orEmpty()
            if (code.isBlank() || state.isBlank()) null else code to state
        }.getOrNull()

        private fun resolveUrl(base: String, location: String): String =
            runCatching { URI(base).resolve(location).toString() }.getOrDefault(location)

        private fun encodeQuery(vararg values: Pair<String, String>): String =
            values.joinToString("&") { (k, v) ->
                "$k=${URLEncoder.encode(v, "UTF-8").replace("+", "%20")}"
            }
    }
}
