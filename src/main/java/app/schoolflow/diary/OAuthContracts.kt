package app.schoolflow.diary

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/**
 * Supported school diary data provider identifiers in SchoolFlow.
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
    AUTHORIZED_READY,
    REQUIRES_OFFICIAL_CLIENT_REGISTRATION,
    NO_AUTH_REQUIRED,
    SYNTHETIC_DEMO_ONLY
}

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
    val materialsSynced: Int = 0
)

/**
 * Pure JSON serializer/parser for encrypted cookie jars stored inside [DiaryOAuthTokens].
 * Replaces closed cookie-refresh code inside this public authorization module.
 */
object CookieJarJson {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val refreshCookieKeys = setOf(
        "aupd_token",
        "Ltpatoken2",
        "session-cookie",
        "Session-Id-External",
        "Session-Eom-Profile"
    )

    fun parseJar(rawJson: String): Map<String, String> {
        if (rawJson.isBlank()) return emptyMap()
        return runCatching {
            val obj = json.parseToJsonElement(rawJson).jsonObject
            buildMap {
                obj.forEach { (k, v) ->
                    val str = (v as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (k.isNotBlank() && str.isNotBlank()) put(k, str)
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun jarToJson(jar: Map<String, String>): String {
        if (jar.isEmpty()) return ""
        return buildJsonObject {
            jar.forEach { (k, v) -> put(k, v) }
        }.toString()
    }

    fun hasRefreshableSessionCookies(jar: Map<String, String>): Boolean =
        jar.keys.any { it in refreshCookieKeys }
}

/**
 * Encrypted token bundle persisted exclusively in Android Keystore ([SecureDiaryTokenStore]).
 *
 * Separates МЭШ LMS refresh token (`meshRefreshToken`) from mos.ru OAuth refresh token
 * (`mosRefreshToken`) for two-tier refresh.
 */
@Serializable
data class DiaryOAuthTokens(
    val providerId: DiaryProviderId,
    val accessToken: String,
    val refreshToken: String = "",
    val externalUserId: String = "",
    val expiresAtEpochMs: Long = 0L,
    val issuedAtEpochMs: Long = System.currentTimeMillis(),
    val meshRefreshToken: String = "",
    val mosAccessToken: String = "",
    val mosRefreshToken: String = "",
    val profileId: String = "",
    val roleId: String = "1",
    val authCookiesJson: String = "",
    val isCollege: Boolean = false,
    val oauthClientId: String = "",
    val oauthClientSecret: String = "",
    val tokenVersion: Long = 0L
) {
    fun effectiveMosRefreshToken(): String = mosRefreshToken.ifBlank { refreshToken }

    fun effectiveMeshRefreshToken(): String = meshRefreshToken

    fun hasRefreshCapability(): Boolean =
        effectiveMeshRefreshToken().isNotBlank() ||
            effectiveMosRefreshToken().isNotBlank() ||
            CookieJarJson.hasRefreshableSessionCookies(CookieJarJson.parseJar(authCookiesJson))

    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (DiaryTokenUtils.isJwtExpired(accessToken, nowMs, skewMs = 180_000L)) return true
        return expiresAtEpochMs > 0L && nowMs >= (expiresAtEpochMs - 180_000L)
    }
}

sealed interface DiaryTokenLoadResult {
    data class Loaded(val tokens: DiaryOAuthTokens) : DiaryTokenLoadResult
    data object Missing : DiaryTokenLoadResult
    data class StorageError(val reason: String) : DiaryTokenLoadResult
}

@Serializable
data class DiaryOAuthClientCredentials(
    val clientId: String,
    val clientSecret: String,
    val deviceType: String = "android_phone",
    val registeredAtEpochMs: Long = System.currentTimeMillis(),
    val isCollege: Boolean = false
)

@Serializable
data class PendingOAuthHandshake(
    val providerId: DiaryProviderId,
    val state: String,
    val codeVerifier: String,
    val redirectUri: String,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val isCollege: Boolean = false
)

interface DiaryTokenStorage {
    fun saveTokens(accountId: String, tokens: DiaryOAuthTokens)
    fun loadTokens(accountId: String): DiaryOAuthTokens?
    fun removeTokens(accountId: String)
    fun savePendingHandshake(handshake: PendingOAuthHandshake)
    fun consumePendingHandshake(state: String): PendingOAuthHandshake?
    fun clearPendingHandshake() = Unit
    fun saveClientCredentials(isCollege: Boolean, creds: DiaryOAuthClientCredentials) = Unit
    fun loadClientCredentials(isCollege: Boolean): DiaryOAuthClientCredentials? = null
    fun clearClientCredentials(isCollege: Boolean) = Unit
    fun clearAll()

    fun loadTokensResult(accountId: String): DiaryTokenLoadResult =
        loadTokens(accountId)?.let { DiaryTokenLoadResult.Loaded(it) } ?: DiaryTokenLoadResult.Missing

    /**
     * Atomically writes tokens with monotonic [DiaryOAuthTokens.tokenVersion] guard so a slower
     * concurrent coroutine cannot overwrite a freshly issued token with a stale one.
     */
    fun saveTokensAtomic(
        accountId: String,
        tokens: DiaryOAuthTokens,
        expectedMinVersion: Long = -1L,
        allowVersionReset: Boolean = false
    ): DiaryOAuthTokens {
        val current = loadTokens(accountId)
        if (!allowVersionReset && current != null) {
            val minVersion = maxOf(current.tokenVersion, expectedMinVersion)
            if (tokens.tokenVersion in 1L until minVersion) {
                return current
            }
            val nextVersion = maxOf(current.tokenVersion + 1L, tokens.tokenVersion, 1L)
            val stamped = tokens.copy(tokenVersion = nextVersion)
            saveTokens(accountId, stamped)
            return stamped
        }
        val nextVersion = maxOf((current?.tokenVersion ?: 0L) + 1L, tokens.tokenVersion, 1L)
        val stamped = tokens.copy(tokenVersion = nextVersion)
        saveTokens(accountId, stamped)
        return stamped
    }
}

/**
 * RFC 7636 PKCE generator (S256) + CSRF state generator.
 */
object PkceGenerator {
    private val random = SecureRandom()
    private val charset = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    fun generateVerifier(length: Int = 64): String {
        val safeLen = length.coerceIn(43, 128)
        return buildString(safeLen) {
            repeat(safeLen) { append(charset[random.nextInt(charset.length)]) }
        }
    }

    fun computeS256Challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun generateState(): String = UUID.randomUUID().toString()
}

data class DiaryAuthLaunchSpec(
    val providerId: DiaryProviderId,
    val authorizeUrl: String,
    val handshake: PendingOAuthHandshake
)

sealed interface DiaryAuthPreparation {
    data class Ready(val launchSpec: DiaryAuthLaunchSpec) : DiaryAuthPreparation
    data class NotConfigured(
        val providerId: DiaryProviderId,
        val reason: String,
        val officialPortalUrl: String
    ) : DiaryAuthPreparation
}

sealed interface DiaryAuthExchangeResult {
    data class Success(val tokens: DiaryOAuthTokens) : DiaryAuthExchangeResult
    data class Failure(val error: DiaryProviderError) : DiaryAuthExchangeResult
}

/**
 * Authorization layer cleanly decoupled from diary data fetching and storage.
 */
interface DiaryAuthProvider {
    val providerId: DiaryProviderId
    val officialPortalUrl: String
    fun availability(): DiaryAuthCapability
    fun availabilityExplanation(): String
    fun prepareOfficialAuthorization(): DiaryAuthPreparation
    suspend fun prepareOfficialAuthorizationAsync(isCollege: Boolean = false): DiaryAuthPreparation =
        prepareOfficialAuthorization()
    suspend fun exchangeAuthorizationCode(code: String, handshake: PendingOAuthHandshake): DiaryAuthExchangeResult
    suspend fun refreshAccessToken(current: DiaryOAuthTokens): DiaryAuthExchangeResult
    suspend fun fetchVerifiedProfile(tokens: DiaryOAuthTokens): DiaryVerifiedProfile? = null
}

interface DiaryProviderRegistry {
    fun authProviderFor(providerId: DiaryProviderId): DiaryAuthProvider?
}
