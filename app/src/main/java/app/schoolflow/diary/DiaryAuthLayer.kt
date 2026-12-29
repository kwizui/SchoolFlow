package app.schoolflow.diary

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import app.schoolflow.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Encrypted token bundle persisted exclusively in Android Keystore ([SecureDiaryTokenStore]).
 *
 * Backward-compatible with School Flow 1.8.0 persisted tokens (new 1.8.2 fields carry safe defaults).
 * Separates МЭШ LMS refresh token (`meshRefreshToken`) from mos.ru OAuth refresh token
 * (`mosRefreshToken`) for reliable two-tier refresh, matching MESH Expressive (MIT) architecture.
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
    override fun toString(): String = "DiaryOAuthTokens(providerId=$providerId, tokenVersion=$tokenVersion)"

    fun effectiveMosRefreshToken(): String = mosRefreshToken.ifBlank { refreshToken }

    fun effectiveMeshRefreshToken(): String = meshRefreshToken

    fun hasRefreshCapability(): Boolean =
        effectiveMeshRefreshToken().isNotBlank() ||
            effectiveMosRefreshToken().isNotBlank() ||
            MeshCookieRefresh.hasRefreshableSessionCookies(MeshCookieRefresh.parseJar(authCookiesJson))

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
) {
    override fun toString(): String = "DiaryOAuthClientCredentials([REDACTED])"
}

@Serializable
data class PendingOAuthHandshake(
    val providerId: DiaryProviderId,
    val state: String,
    val codeVerifier: String,
    val redirectUri: String,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val isCollege: Boolean = false
) {
    override fun toString(): String = "PendingOAuthHandshake(providerId=$providerId)"
}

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
     * concurrent coroutine can NEVER overwrite a freshly issued token with a stale one.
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

internal interface DualSlotKvBacking {
    fun get(key: String): String?
    fun putCommit(key: String, value: String): Boolean
    fun removeCommit(key: String): Boolean
    fun clearCommit(): Boolean
}

/**
 * Crash-safe dual-slot token persistence engine (primary + backup encrypted blob) with monotonic
 * version protection and in-memory fallback for transient Keystore errors.
 *
 * Write protocol:
 * 1. Ensure existing valid primary blob is safely mirrored in backup slot (`commit`).
 * 2. Write new encrypted blob into primary slot (`commit`).
 * 3. Mirror new encrypted blob into backup slot (`commit`).
 *
 * A process kill at any step leaves at least one intact, decryptable copy on disk.
 */
internal class AtomicDualSlotTokenEngine(
    private val backing: DualSlotKvBacking,
    private val encryptor: (String) -> String,
    private val decryptor: (String) -> String
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val memoryCache = java.util.concurrent.ConcurrentHashMap<String, DiaryOAuthTokens>()

    private fun primaryKey(accountId: String) = "${SecureDiaryTokenStore.KEY_TOKEN_PREFIX}$accountId"
    private fun backupKey(accountId: String) = "${SecureDiaryTokenStore.KEY_TOKEN_BACKUP_PREFIX}$accountId"

    fun saveAtomic(
        accountId: String,
        tokens: DiaryOAuthTokens,
        expectedMinVersion: Long = -1L,
        allowVersionReset: Boolean = false,
        stampVersion: Boolean = true
    ): DiaryOAuthTokens = synchronized(this) {
        val existing = (loadResult(accountId) as? DiaryTokenLoadResult.Loaded)?.tokens
        if (stampVersion && !allowVersionReset && existing != null) {
            val minVersion = maxOf(existing.tokenVersion, expectedMinVersion)
            if (tokens.tokenVersion in 1L until minVersion) {
                return existing
            }
        }
        val stamped = if (stampVersion) {
            val nextVersion = maxOf((existing?.tokenVersion ?: 0L) + 1L, tokens.tokenVersion, 1L)
            tokens.copy(tokenVersion = nextVersion)
        } else {
            tokens
        }
        val newEncrypted = encryptor(json.encodeToString(stamped))

        val pKey = primaryKey(accountId)
        val bKey = backupKey(accountId)

        // Step 1: Preserve previous intact primary blob in backup before touching primary
        val prevPrimary = backing.get(pKey)
        if (!prevPrimary.isNullOrBlank() && decodeSlot(prevPrimary) != null && backing.get(bKey) != prevPrimary) {
            val committedBackup = backing.putCommit(bKey, prevPrimary)
            check(committedBackup) { "Failed to commit backup encrypted token slot" }
        }
        // Step 2: Commit new primary blob
        val committedPrimary = backing.putCommit(pKey, newEncrypted)
        check(committedPrimary) { "Failed to commit primary encrypted token slot" }
        // Step 3: Mirror into backup slot (best effort; primary is already durable)
        runCatching { backing.putCommit(bKey, newEncrypted) }

        memoryCache[accountId] = stamped
        stamped
    }

    fun loadResult(accountId: String): DiaryTokenLoadResult = synchronized(this) {
        val pKey = primaryKey(accountId)
        val bKey = backupKey(accountId)
        val rawPrimary = backing.get(pKey)
        val rawBackup = backing.get(bKey)

        if (rawPrimary == null && rawBackup == null) {
            return memoryCache[accountId]?.let { DiaryTokenLoadResult.Loaded(it) }
                ?: DiaryTokenLoadResult.Missing
        }

        val primaryDecoded = rawPrimary?.let { decodeSlot(it) }
        val backupDecoded = rawBackup?.let { decodeSlot(it) }

        val best = when {
            primaryDecoded != null && backupDecoded != null -> {
                if (backupDecoded.tokenVersion > primaryDecoded.tokenVersion) {
                    runCatching { backing.putCommit(pKey, rawBackup) }
                    backupDecoded
                } else {
                    if (rawBackup != rawPrimary) runCatching { backing.putCommit(bKey, rawPrimary) }
                    primaryDecoded
                }
            }
            primaryDecoded != null -> {
                if (rawBackup == null) runCatching { backing.putCommit(bKey, rawPrimary) }
                primaryDecoded
            }
            backupDecoded != null -> {
                // Recovered cleanly from backup after interrupted/corrupted primary write!
                runCatching { backing.putCommit(pKey, rawBackup) }
                backupDecoded
            }
            else -> null
        }

        if (best != null) {
            memoryCache[accountId] = best
            return DiaryTokenLoadResult.Loaded(best)
        }

        memoryCache[accountId]?.let { return DiaryTokenLoadResult.Loaded(it) }
        DiaryTokenLoadResult.StorageError(
            "Защищённое хранилище Android временно недоступно. Попробуйте повторить синхронизацию."
        )
    }

    fun remove(accountId: String) = synchronized(this) {
        memoryCache.remove(accountId)
        backing.removeCommit(primaryKey(accountId))
        backing.removeCommit(backupKey(accountId))
        Unit
    }

    fun clearCache() = synchronized(this) {
        memoryCache.clear()
    }

    private fun decodeSlot(encoded: String): DiaryOAuthTokens? {
        val plaintext = runCatching { decryptor(encoded) }.getOrNull() ?: return null
        return runCatching { json.decodeFromString<DiaryOAuthTokens>(plaintext) }.getOrNull()
    }
}

/**
 * Hardware/OS-backed Android Keystore (AES-256-GCM) token vault for external electronic diaries.
 * Strictly isolated from SQLite Room DB and NEVER writes plaintext tokens to disk or logs.
 * Uses dual-slot atomic commits so crashes mid-save cannot corrupt stored session credentials.
 */
@Singleton
class SecureDiaryTokenStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) : DiaryTokenStorage {
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val kvBacking by lazy {
        object : DualSlotKvBacking {
            override fun get(key: String): String? = prefs.getString(key, null)
            override fun putCommit(key: String, value: String): Boolean =
                prefs.edit().putString(key, value).commit()
            override fun removeCommit(key: String): Boolean =
                prefs.edit().remove(key).commit()
            override fun clearCommit(): Boolean =
                prefs.edit().clear().commit()
        }
    }
    private val tokenEngine by lazy {
        AtomicDualSlotTokenEngine(
            backing = kvBacking,
            encryptor = ::encrypt,
            decryptor = ::decrypt
        )
    }

    override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) {
        synchronized(this) {
            tokenEngine.saveAtomic(
                accountId = accountId,
                tokens = tokens,
                allowVersionReset = true,
                stampVersion = false
            )
        }
    }

    override fun saveTokensAtomic(
        accountId: String,
        tokens: DiaryOAuthTokens,
        expectedMinVersion: Long,
        allowVersionReset: Boolean
    ): DiaryOAuthTokens = synchronized(this) {
        tokenEngine.saveAtomic(
            accountId = accountId,
            tokens = tokens,
            expectedMinVersion = expectedMinVersion,
            allowVersionReset = allowVersionReset
        )
    }

    override fun loadTokens(accountId: String): DiaryOAuthTokens? = synchronized(this) {
        (tokenEngine.loadResult(accountId) as? DiaryTokenLoadResult.Loaded)?.tokens
    }

    override fun loadTokensResult(accountId: String): DiaryTokenLoadResult = synchronized(this) {
        tokenEngine.loadResult(accountId)
    }

    override fun removeTokens(accountId: String) = synchronized(this) {
        tokenEngine.remove(accountId)
    }

    override fun savePendingHandshake(handshake: PendingOAuthHandshake) = synchronized(this) {
        val encrypted = encrypt(json.encodeToString(handshake))
        prefs.edit().putString(KEY_PENDING_HANDSHAKE, encrypted).commit()
        Unit
    }

    override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = synchronized(this) {
        if (state.isBlank()) return null
        val encoded = prefs.getString(KEY_PENDING_HANDSHAKE, null) ?: return null
        val raw = runCatching { decrypt(encoded) }.getOrNull() ?: return null
        val parsed = runCatching { json.decodeFromString<PendingOAuthHandshake>(raw) }.getOrNull() ?: return null
        // Strict CSRF state validation + 15-minute handshake expiry + one-time consumption
        val fresh = System.currentTimeMillis() - parsed.createdAtEpochMs <= 15 * 60_000L
        if (!fresh) {
            prefs.edit().remove(KEY_PENDING_HANDSHAKE).commit()
            return null
        }
        if (parsed.state != state) return null
        prefs.edit().remove(KEY_PENDING_HANDSHAKE).commit()
        return parsed
    }

    override fun clearPendingHandshake() = synchronized(this) {
        runCatching { prefs.edit().remove(KEY_PENDING_HANDSHAKE).commit() }
        Unit
    }

    override fun saveClientCredentials(isCollege: Boolean, creds: DiaryOAuthClientCredentials) = synchronized(this) {
        val key = if (isCollege) KEY_CLIENT_CREDS_PO else KEY_CLIENT_CREDS_SCHOOL
        runCatching {
            val encrypted = encrypt(json.encodeToString(creds))
            prefs.edit().putString(key, encrypted).commit()
        }
        Unit
    }

    override fun loadClientCredentials(isCollege: Boolean): DiaryOAuthClientCredentials? = synchronized(this) {
        val key = if (isCollege) KEY_CLIENT_CREDS_PO else KEY_CLIENT_CREDS_SCHOOL
        val encoded = prefs.getString(key, null) ?: return null
        val raw = runCatching { decrypt(encoded) }.getOrNull() ?: return null
        runCatching { json.decodeFromString<DiaryOAuthClientCredentials>(raw) }.getOrNull()
    }

    override fun clearClientCredentials(isCollege: Boolean) = synchronized(this) {
        val key = if (isCollege) KEY_CLIENT_CREDS_PO else KEY_CLIENT_CREDS_SCHOOL
        runCatching { prefs.edit().remove(key).commit() }
        Unit
    }

    override fun clearAll() = synchronized(this) {
        tokenEngine.clearCache()
        prefs.edit().clear().commit()
        Unit
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        require(combined.size > 14) { "Invalid encrypted blob" }
        val ivLen = combined[0].toInt() and 0xFF
        require(ivLen in 12..16 && combined.size > 1 + ivLen) { "Invalid GCM IV" }
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    internal companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "schoolflow_diary_master_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS_NAME = "schoolflow_diary_tokens_v1"
        const val KEY_TOKEN_PREFIX = "tok_"
        const val KEY_TOKEN_BACKUP_PREFIX = "tok_bak_"
        const val KEY_PENDING_HANDSHAKE = "pending_oauth_handshake"
        const val KEY_CLIENT_CREDS_SCHOOL = "oauth_client_creds_school_v1"
        const val KEY_CLIENT_CREDS_PO = "oauth_client_creds_po_v1"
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
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun generateState(): String = UUID.randomUUID().toString()
}

data class DiaryAuthLaunchSpec(
    val providerId: DiaryProviderId,
    val authorizeUrl: String,
    val handshake: PendingOAuthHandshake
) {
    override fun toString(): String = "DiaryAuthLaunchSpec(providerId=$providerId)"
}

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
 *
 * Security invariants:
 * - Credentials are entered ONLY on the official provider page (Chrome Custom Tabs, official WebView,
 *   or one-time QR confirmation on mos.ru).
 * - Zero password collection inside native forms.
 * - Tokens and dynamic client credentials are encrypted inside Android Keystore (AES-256-GCM).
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

/**
 * OAuth 2.0 + PKCE authenticator for МЭШ (login.mos.ru / school.mos.ru) and МЭШ Колледж (СПО).
 *
 * Ported under MIT License from `OAuthManager` & `MeshRepository` in
 * MESH Expressive (https://github.com/ametistik1337/mesh_expressive, Copyright (c) 2026 ametistik1337):
 * - RFC 7591 dynamic client registration (`login.mos.ru/sps/oauth/register`) for `dnevnik-mes` / `diary-po`
 * - Cached `client_id` validation probe & automatic re-registration on `invalid_client` / `unauthorized_client`
 * - Literal `+`-separated scope formatting for `login.mos.ru/sps/oauth/ae` (`buildMosOAuthUrlString`)
 * - Official `school.mos.ru/v3/auth/sudir/auth` `user_authentication_for_mobile_request` exchange
 * - АУПД error code mapping (`E1105`, `E1112`, `E1110`, HTTP 499/4xx/5xx)
 * - Three-tier `Mutex`-protected token refresh (`v3/token/refresh` -> `oauth/te` + `v3/auth/sudir/auth` -> QR cookie refresh)
 * - Terminal refresh error invalidation (`MESH_REFRESH_TERMINAL_MSGS`) & `aupd_token` cookie jar sync
 * - VPN/firewall `EPERM` fallback network routing
 * - Profile activation & role resolution via `api/ej/acl/v1/mod-acl/users/profile_info`
 *
 * Also honors explicit `BuildConfig.MESH_OAUTH_CLIENT_ID` / `clientIdOverride` when configured.
 */
@Singleton
class MeshOAuthAuthenticator @Inject constructor(
    baseHttpClient: OkHttpClient
) : DiaryAuthProvider {
    override val providerId = DiaryProviderId.MESH
    override val officialPortalUrl = "https://school.mos.ru/"

    private val http = baseHttpClient.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val refreshMutex = Mutex()
    private val registerMutex = Mutex()

    @Volatile private var appContextRef: Context? = null
    @Volatile private var tokenStorageRef: DiaryTokenStorage? = null
    private val inMemoryClientCreds = java.util.concurrent.ConcurrentHashMap<Boolean, DiaryOAuthClientCredentials>()

    internal var clientIdOverride: String? = null
    internal var clientSecretOverride: String? = null
    internal var redirectUriOverride: String? = null
    internal var scopesOverride: String? = null
    internal var dynamicRegistrationEnabled: Boolean = true
    internal var authBaseUrl: String = "https://login.mos.ru"
    internal var schoolApiBaseUrl: String = "https://school.mos.ru"

    internal fun bindRuntimeDependencies(context: Context, tokenStorage: DiaryTokenStorage) {
        appContextRef = context.applicationContext
        tokenStorageRef = tokenStorage
    }

    private fun staticClientId(): String = (clientIdOverride ?: BuildConfig.MESH_OAUTH_CLIENT_ID).trim()
    private fun staticClientSecret(): String = (clientSecretOverride ?: BuildConfig.MESH_OAUTH_CLIENT_SECRET).trim()
    private fun useStaticClient(): Boolean = staticClientId().isNotBlank()
    private fun configuredRedirectUri(isCollege: Boolean): String {
        val override = redirectUriOverride?.trim().orEmpty()
        if (override.isNotBlank()) return override
        if (useStaticClient()) return BuildConfig.MESH_OAUTH_REDIRECT_URI.trim().ifBlank { "schoolflow://oauth/mesh" }
        return if (isCollege) REDIRECT_URI_PO else REDIRECT_URI
    }
    private fun configuredScopes(isCollege: Boolean): String {
        val override = scopesOverride?.trim().orEmpty()
        if (override.isNotBlank()) return override
        if (useStaticClient()) return BuildConfig.MESH_OAUTH_SCOPES.trim().ifBlank { DEFAULT_MOS_SCOPES }
        return if (isCollege) SCOPES_PO else SCOPES
    }

    override fun availability(): DiaryAuthCapability =
        if (useStaticClient() || dynamicRegistrationEnabled) DiaryAuthCapability.AUTHORIZED_READY
        else DiaryAuthCapability.REQUIRES_OFFICIAL_CLIENT_REGISTRATION

    override fun availabilityExplanation(): String = when {
        useStaticClient() ->
            "Авторизация МЭШ настроена через OAuth 2.0 PKCE (login.mos.ru -> school.mos.ru)."
        dynamicRegistrationEnabled ->
            "Вход через МЭШ (mos.ru) готов: используются Chrome Custom Tabs, встроенное окно и QR-ссылка (на базе MESH Expressive, MIT)."
        else ->
            "Прямой вход в МЭШ требует регистрации собственного OAuth-клиента приложения у оператора ДИТ Москвы (login.mos.ru) " +
                "с разрешённым возвратом schoolflow://oauth/mesh."
    }

    override fun prepareOfficialAuthorization(): DiaryAuthPreparation {
        if (useStaticClient()) {
            return buildReadyPreparation(
                clientId = staticClientId(),
                isCollege = false
            )
        }
        if (!dynamicRegistrationEnabled) {
            return DiaryAuthPreparation.NotConfigured(
                providerId = providerId,
                reason = availabilityExplanation(),
                officialPortalUrl = officialPortalUrl
            )
        }
        val cached = loadClientCredentials(isCollege = false)
        if (cached != null && cached.clientId.isNotBlank()) {
            return buildReadyPreparation(
                clientId = cached.clientId,
                isCollege = false
            )
        }
        return DiaryAuthPreparation.NotConfigured(
            providerId = providerId,
            reason = "Выполните асинхронную подготовку авторизации МЭШ (регистрация OAuth-клиента).",
            officialPortalUrl = officialPortalUrl
        )
    }

    override suspend fun prepareOfficialAuthorizationAsync(isCollege: Boolean): DiaryAuthPreparation =
        withContext(Dispatchers.IO) {
            if (useStaticClient()) {
                return@withContext buildReadyPreparation(
                    clientId = staticClientId(),
                    isCollege = isCollege
                )
            }
            if (!dynamicRegistrationEnabled) {
                return@withContext DiaryAuthPreparation.NotConfigured(
                    providerId = providerId,
                    reason = availabilityExplanation(),
                    officialPortalUrl = officialPortalUrl
                )
            }
            try {
                val creds = getOrRegisterClient(isCollege = isCollege, checkTtl = true)
                buildReadyPreparation(clientId = creds.clientId, isCollege = isCollege)
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException(e.message ?: "Не удалось подготовить авторизацию МЭШ", e)
            }
        }

    private fun buildReadyPreparation(clientId: String, isCollege: Boolean): DiaryAuthPreparation.Ready {
        val verifier = PkceGenerator.generateVerifier(64)
        val challenge = PkceGenerator.computeS256Challenge(verifier)
        val state = PkceGenerator.generateState()
        val redirectUri = configuredRedirectUri(isCollege)
        val url = buildMosOAuthUrlString(
            authEndpoint = "${authBaseUrl.trimEnd('/')}/sps/oauth/ae",
            clientId = clientId,
            redirectUri = redirectUri,
            state = state,
            codeChallenge = challenge,
            scopes = configuredScopes(isCollege)
        )
        return DiaryAuthPreparation.Ready(
            DiaryAuthLaunchSpec(
                providerId = providerId,
                authorizeUrl = url,
                handshake = PendingOAuthHandshake(
                    providerId = providerId,
                    state = state,
                    codeVerifier = verifier,
                    redirectUri = redirectUri,
                    isCollege = isCollege
                )
            )
        )
    }

    private fun resolveDeviceType(): String {
        val swDp = appContextRef?.resources?.configuration?.smallestScreenWidthDp ?: 0
        return if (swDp >= 600) "android_tab" else "android_phone"
    }

    private fun loadClientCredentials(isCollege: Boolean): DiaryOAuthClientCredentials? {
        tokenStorageRef?.loadClientCredentials(isCollege)?.let {
            inMemoryClientCreds[isCollege] = it
            return it
        }
        return inMemoryClientCreds[isCollege]
    }

    private fun saveClientCredentials(isCollege: Boolean, creds: DiaryOAuthClientCredentials) {
        inMemoryClientCreds[isCollege] = creds
        tokenStorageRef?.saveClientCredentials(isCollege, creds)
    }

    internal fun clearClientCredentials(isCollege: Boolean) {
        inMemoryClientCreds.remove(isCollege)
        tokenStorageRef?.clearClientCredentials(isCollege)
    }

    private fun findFallbackNetwork(preferNonVpn: Boolean): Network? = runCatching {
        val ctx = appContextRef ?: return@runCatching null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching null
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks
        nets.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            hasInternet && if (preferNonVpn) !isVpn else isVpn
        }
    }.getOrNull()

    private fun isOfficialMeshHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "mos.ru" || h.endsWith(".mos.ru") || h == "myschool.edu.ru" || h.endsWith(".myschool.edu.ru")
    }

    private fun executeCall(request: Request): Response {
        return try {
            http.newCall(request).execute()
        } catch (e: SecurityException) {
            throw IOException("Сетевой сокет ограничен системой безопасности.", e)
        } catch (e: IOException) {
            if (!DiaryNetworkErrors.isEpermError(e) || !isOfficialMeshHost(request.url.host)) throw e
            val altNetwork = findFallbackNetwork(preferNonVpn = true)
                ?: throw IOException(
                    "Нет доступа к сети. Проверьте VPN или настройки приватного доступа.",
                    e
                )
            val fallbackClient = http.newBuilder()
                .socketFactory(altNetwork.socketFactory)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        altNetwork.getAllByName(hostname).toList()
                })
                .build()
            try {
                fallbackClient.newCall(request).execute()
            } catch (fallbackErr: IOException) {
                if (DiaryNetworkErrors.isEpermError(fallbackErr)) {
                    throw IOException(
                        "Нет доступа к сети. Отключите режим «Блокировать подключения без VPN» или добавьте SchoolFlow в исключения VPN.",
                        fallbackErr
                    )
                }
                throw fallbackErr
            }
        }
    }

    private fun isMosClientValid(authUrl: String): Boolean {
        val probe = Request.Builder().url(authUrl).get().build()
        return try {
            executeCall(probe).use { resp ->
                val body = if (resp.code in 400..499) resp.body?.string().orEmpty() else ""
                val rejected = resp.code in listOf(400, 401) && (
                    body.contains("invalid_client", ignoreCase = true) ||
                        body.contains("Unknown client", ignoreCase = true)
                    )
                !rejected
            }
        } catch (_: Exception) {
            true
        }
    }

    suspend fun getOrRegisterClient(
        isCollege: Boolean = false,
        checkTtl: Boolean = false,
        forceReRegister: Boolean = false
    ): DiaryOAuthClientCredentials = withContext(Dispatchers.IO) {
        if (useStaticClient()) {
            return@withContext DiaryOAuthClientCredentials(
                clientId = staticClientId(),
                clientSecret = staticClientSecret(),
                deviceType = resolveDeviceType(),
                isCollege = isCollege
            )
        }
        registerMutex.withLock {
            val currentDeviceType = resolveDeviceType()
            val existing = loadClientCredentials(isCollege)
            val isStaleDeviceType = existing != null && existing.deviceType != currentDeviceType
            val isExpiredTtl = checkTtl &&
                existing != null &&
                existing.registeredAtEpochMs > 0L &&
                (System.currentTimeMillis() - existing.registeredAtEpochMs) >= LEGAL_AUTH_REGISTRATION_PERIOD_MS

            if (!forceReRegister &&
                existing != null &&
                existing.clientId.isNotBlank() &&
                existing.clientSecret.isNotBlank() &&
                !(checkTtl && isStaleDeviceType) &&
                !isExpiredTtl
            ) {
                return@withLock existing
            }

            // Only public registration metadata belongs in an installed client.
            val payload = buildJsonObject {
                put("software_id", if (isCollege) "diary-po" else "dnevnik-mes")
                put("device_type", currentDeviceType)
            }.toString()
            val req = Request.Builder()
                .url("${authBaseUrl.trimEnd('/')}/sps/oauth/register")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .build()

            executeCall(req).use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val retrySec = if (resp.code == 429) {
                        (MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After")) / 1000L).toInt().coerceAtLeast(30)
                    } else 60
                    throw OAuthRegistrationException(
                        httpCode = resp.code,
                        retryAfterSeconds = retrySec,
                        message = if (resp.code == 401 || resp.code == 403) {
                            "МЭШ отклонила регистрацию приложения. Для входа нужен зарегистрированный OAuth-клиент."
                        } else "Не удалось подготовить вход в МЭШ. Попробуйте позже."
                    )
                }
                if (raw.isBlank()) {
                    throw OAuthRegistrationException(
                        httpCode = 502,
                        message = "Пустой ответ от сервера регистрации МЭШ."
                    )
                }
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                    ?: throw OAuthRegistrationException(
                        httpCode = 502,
                        message = "Некорректный формат ответа сервера регистрации МЭШ."
                    )
                val clientId = obj.str("client_id")
                val clientSecret = obj.str("client_secret")
                if (clientId.isBlank() || clientSecret.isBlank()) {
                    throw OAuthRegistrationException(
                        httpCode = 502,
                        message = "Не удалось получить данные для входа в МЭШ."
                    )
                }
                val creds = DiaryOAuthClientCredentials(
                    clientId = clientId,
                    clientSecret = clientSecret,
                    deviceType = currentDeviceType,
                    registeredAtEpochMs = System.currentTimeMillis(),
                    isCollege = isCollege
                )
                saveClientCredentials(isCollege, creds)
                creds
            }
        }
    }

    override suspend fun exchangeAuthorizationCode(
        code: String,
        handshake: PendingOAuthHandshake
    ): DiaryAuthExchangeResult = withContext(Dispatchers.IO) {
        if (!useStaticClient() && !dynamicRegistrationEnabled) {
            return@withContext DiaryAuthExchangeResult.Failure(
                DiaryProviderError.AuthNotRegistered(providerId, availabilityExplanation(), officialPortalUrl)
            )
        }
        val isCollege = handshake.isCollege || handshake.redirectUri.startsWith("diary-po://", ignoreCase = true)
        val effectiveRedirectUri = handshake.redirectUri.ifBlank { configuredRedirectUri(isCollege) }

        try {
            var mosToken: MosTokenBundle? = null
            var usedCreds: DiaryOAuthClientCredentials? = null
            for (attempt in 0..1) {
                val creds = getOrRegisterClient(isCollege = isCollege, forceReRegister = attempt > 0 && !useStaticClient())
                val formBuilder = FormBody.Builder()
                    .add("grant_type", "authorization_code")
                    .add("code", code)
                    .add("redirect_uri", effectiveRedirectUri)
                    .add("code_verifier", handshake.codeVerifier)
                if (creds.clientSecret.isBlank()) {
                    formBuilder.add("client_id", creds.clientId)
                }
                val reqBuilder = Request.Builder()
                    .url("${authBaseUrl.trimEnd('/')}/sps/oauth/te")
                    .post(formBuilder.build())
                    .header("Accept", "application/json")
                if (creds.clientSecret.isNotBlank()) {
                    val basic = java.util.Base64.getEncoder()
                        .encodeToString("${creds.clientId}:${creds.clientSecret}".toByteArray(Charsets.UTF_8))
                    reqBuilder.header("Authorization", "Basic $basic")
                }

                var shouldRetry = false
                executeCall(reqBuilder.build()).use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                            ?: return@withContext DiaryAuthExchangeResult.Failure(
                                DiaryProviderError.ServiceUnavailable(
                                    "Сервер login.mos.ru вернул некорректный ответ.",
                                    502
                                )
                            )
                        mosToken = MosTokenBundle(
                            accessToken = obj.str("access_token"),
                            refreshToken = obj.str("refresh_token"),
                            expiresInSec = obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
                        )
                        usedCreds = creds
                    } else if (resp.code == 429) {
                        val waitMs = MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After"))
                        return@withContext DiaryAuthExchangeResult.Failure(
                            DiaryProviderError.RateLimited(
                                "МЭШ временно ограничил частоту запросов. Попробуйте через минуту.",
                                (waitMs / 1000L).toInt().coerceAtLeast(30)
                            )
                        )
                    } else if (resp.code in 500..599) {
                        return@withContext DiaryAuthExchangeResult.Failure(
                            DiaryProviderError.ServiceUnavailable(
                                "Сервер входа МЭШ временно недоступен. Попробуйте позже.",
                                resp.code
                            )
                        )
                    } else {
                        val isClientRejected = !useStaticClient() && resp.code in listOf(400, 401) && (
                            raw.contains("invalid_client", ignoreCase = true) ||
                                raw.contains("unauthorized_client", ignoreCase = true)
                            )
                        if (isClientRejected && attempt == 0) {
                            clearClientCredentials(isCollege)
                            shouldRetry = true
                        } else {
                            val detail = extractOAuthErrorDetail(raw)
                            return@withContext DiaryAuthExchangeResult.Failure(
                                DiaryProviderError.Unauthorized(
                                    "Не удалось подтвердить вход в МЭШ. Попробуйте войти снова."
                                )
                            )
                        }
                    }
                }
                if (!shouldRetry) break
            }

            val resolvedMosToken = mosToken
            if (resolvedMosToken == null || resolvedMosToken.accessToken.isBlank()) {
                return@withContext DiaryAuthExchangeResult.Failure(
                    DiaryProviderError.ServiceUnavailable("Сервер login.mos.ru не вернул токен доступа.", 502)
                )
            }

            // Step 2: Official exchange mos_access_token -> МЭШ АУПД JWT token
            exchangeMosTokenForMesh(resolvedMosToken, isCollege = isCollege, boundCreds = usedCreds)
        } catch (e: OAuthRegistrationException) {
            if (e.httpCode == 429) {
                DiaryAuthExchangeResult.Failure(DiaryProviderError.RateLimited(e.message, e.retryAfterSeconds))
            } else {
                DiaryAuthExchangeResult.Failure(DiaryProviderError.ServiceUnavailable(e.message, e.httpCode))
            }
        } catch (e: IOException) {
            DiaryAuthExchangeResult.Failure(
                DiaryNetworkErrors.toNetworkUnavailable(e, "Нет соединения с сервером авторизации МЭШ.")
            )
        } catch (_: Exception) {
            DiaryAuthExchangeResult.Failure(
                DiaryProviderError.ServiceUnavailable("Временная ошибка авторизации МЭШ. Попробуйте ещё раз.")
            )
        }
    }

    override suspend fun refreshAccessToken(current: DiaryOAuthTokens): DiaryAuthExchangeResult =
        withContext(Dispatchers.IO) {
            refreshMutex.withLock {
                if (!useStaticClient() && !dynamicRegistrationEnabled) {
                    return@withLock DiaryAuthExchangeResult.Failure(
                        DiaryProviderError.AuthNotRegistered(providerId, availabilityExplanation(), officialPortalUrl)
                    )
                }

                var lastIoError: IOException? = null
                var lastTransientError: DiaryProviderError? = null

                // Tier 1: Direct МЭШ LMS refresh via school.mos.ru/v3/token/refresh
                val meshRefresh = current.effectiveMeshRefreshToken()
                if (meshRefresh.isNotBlank()) {
                    val form = FormBody.Builder()
                        .add("refresh_token", meshRefresh)
                        .build()
                    val req = Request.Builder()
                        .url("${schoolApiBaseUrl.trimEnd('/')}/v3/token/refresh")
                        .post(form)
                        .header("Accept", "application/json")
                        .build()
                    try {
                        executeCall(req).use { resp ->
                            val raw = resp.body?.string().orEmpty()
                            when {
                                resp.isSuccessful -> {
                                    val parsed = parseMeshAuthResponse(raw)
                                    if (parsed.accessToken.isNotBlank()) {
                                        val cleanTok = DiaryTokenUtils.normalizeRawToken(parsed.accessToken)
                                        val jwtExp = DiaryTokenUtils.extractExpiryEpochMs(cleanTok)
                                            ?: (System.currentTimeMillis() + 3600_000L)
                                        return@withLock DiaryAuthExchangeResult.Success(
                                            current.copy(
                                                accessToken = cleanTok,
                                                meshRefreshToken = parsed.refreshToken.ifBlank { meshRefresh },
                                                profileId = parsed.profileId.ifBlank { current.profileId },
                                                authCookiesJson = syncAupdCookieIfPresent(current.authCookiesJson, cleanTok),
                                                expiresAtEpochMs = jwtExp,
                                                issuedAtEpochMs = System.currentTimeMillis()
                                            )
                                        )
                                    } else {
                                        lastTransientError = DiaryProviderError.ServiceUnavailable(
                                            "Сервер МЭШ вернул пустой ответ при обновлении сессии.",
                                            502
                                        )
                                    }
                                }
                                resp.code == 429 -> {
                                    val waitMs = MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After"))
                                    lastTransientError = DiaryProviderError.RateLimited(
                                        "МЭШ временно ограничил частоту запросов. Попробуйте позже.",
                                        (waitMs / 1000L).toInt().coerceAtLeast(30)
                                    )
                                }
                                resp.code in 500..599 -> {
                                    lastTransientError = DiaryProviderError.ServiceUnavailable(
                                        "Сервер МЭШ временно недоступен. Попробуйте позже.",
                                        resp.code
                                    )
                                }
                                shouldInvalidateMeshRefreshToken(resp.code, raw) -> {
                                    app.schoolflow.diary.session.SessionDiagnostics.record(
                                        category = app.schoolflow.diary.session.SessionDiagnosticCategory.REFRESH,
                                        code = "REFRESH_T1_INVALIDATED_${resp.code}",
                                        detail = "oauthErr=${safeOAuthErrorCode(raw)}"
                                    )
                                    // Terminal for Tier 1 only; fall through to Tier 2 (mos.ru refresh) / Tier 3 (cookie)
                                }
                                else -> {
                                    app.schoolflow.diary.session.SessionDiagnostics.record(
                                        category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
                                        code = "REFRESH_T1_HTTP_${resp.code}",
                                        detail = "oauthErr=${safeOAuthErrorCode(raw)}"
                                    )
                                    lastTransientError = DiaryProviderError.ServiceUnavailable(
                                        "Не удалось обновить сессию МЭШ. Повторите попытку позже.",
                                        resp.code
                                    )
                                }
                            }
                        }
                    } catch (e: IOException) {
                        app.schoolflow.diary.session.SessionDiagnostics.record(
                            category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
                            code = "REFRESH_T1_IO",
                            detail = e.javaClass.simpleName
                        )
                        lastIoError = e
                    } catch (e: Exception) {
                        app.schoolflow.diary.session.SessionDiagnostics.record(
                            category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
                            code = "REFRESH_T1_PARSE",
                            detail = e.javaClass.simpleName
                        )
                        lastTransientError = DiaryProviderError.ServiceUnavailable(
                            "Временная ошибка разбора ответа обновления МЭШ.",
                            502
                        )
                    }
                }

                // Tier 2: Refresh mos.ru OAuth token via login.mos.ru/sps/oauth/te, then school.mos.ru/v3/auth/sudir/auth
                val mosRefresh = current.effectiveMosRefreshToken()
                if (mosRefresh.isNotBlank() && lastTransientError !is DiaryProviderError.RateLimited) {
                    val clientOrder = if (useStaticClient()) listOf(current.isCollege)
                    else listOf(current.isCollege, !current.isCollege).distinct()

                    val boundCreds = if (!useStaticClient() &&
                        current.oauthClientId.isNotBlank() &&
                        current.oauthClientSecret.isNotBlank()
                    ) {
                        DiaryOAuthClientCredentials(
                            clientId = current.oauthClientId,
                            clientSecret = current.oauthClientSecret,
                            isCollege = current.isCollege
                        )
                    } else null

                    tier2Loop@ for (clientIsCollege in clientOrder) {
                        var shouldTryOtherScope = false
                        val candidateAttempts = buildList {
                            if (boundCreds != null && clientIsCollege == current.isCollege) {
                                add(Pair(boundCreds, false))
                            }
                            add(Pair(null, false))
                            if (!useStaticClient()) {
                                add(Pair(null, true))
                            }
                        }
                        var usedClientIds = mutableSetOf<String>()
                        var sawClientRejection = false

                        for ((presetCreds, forceReReg) in candidateAttempts) {
                            if (forceReReg && !sawClientRejection) continue
                            try {
                                val creds = presetCreds ?: getOrRegisterClient(
                                    isCollege = clientIsCollege,
                                    forceReRegister = forceReReg
                                )
                                if (!forceReReg && !usedClientIds.add(creds.clientId)) continue
                                val formBuilder = FormBody.Builder()
                                    .add("grant_type", "refresh_token")
                                    .add("refresh_token", mosRefresh)
                                if (creds.clientSecret.isBlank()) {
                                    formBuilder.add("client_id", creds.clientId)
                                }
                                val reqBuilder = Request.Builder()
                                    .url("${authBaseUrl.trimEnd('/')}/sps/oauth/te")
                                    .post(formBuilder.build())
                                    .header("Accept", "application/json")
                                if (creds.clientSecret.isNotBlank()) {
                                    val basic = java.util.Base64.getEncoder()
                                        .encodeToString("${creds.clientId}:${creds.clientSecret}".toByteArray(Charsets.UTF_8))
                                    reqBuilder.header("Authorization", "Basic $basic")
                                }

                                var refreshedMos: MosTokenBundle? = null
                                var retrySameScope = false
                                executeCall(reqBuilder.build()).use { resp ->
                                    val raw = resp.body?.string().orEmpty()
                                    when {
                                        resp.isSuccessful -> {
                                            val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                                            if (obj == null) {
                                                lastTransientError = DiaryProviderError.ServiceUnavailable(
                                                    "Сервер login.mos.ru вернул некорректный ответ.",
                                                    502
                                                )
                                            } else {
                                                refreshedMos = MosTokenBundle(
                                                    accessToken = obj.str("access_token"),
                                                    refreshToken = obj.str("refresh_token").ifBlank { mosRefresh },
                                                    expiresInSec = obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
                                                )
                                            }
                                        }
                                        resp.code == 429 -> {
                                            val waitMs = MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After"))
                                            lastTransientError = DiaryProviderError.RateLimited(
                                                "МЭШ временно ограничил частоту запросов. Попробуйте позже.",
                                                (waitMs / 1000L).toInt().coerceAtLeast(30)
                                            )
                                        }
                                        resp.code in 500..599 -> {
                                            lastTransientError = DiaryProviderError.ServiceUnavailable(
                                                "Сервер входа МЭШ временно недоступен. Попробуйте позже.",
                                                resp.code
                                            )
                                        }
                                        !useStaticClient() && (
                                            raw.contains("invalid_client", ignoreCase = true) ||
                                                raw.contains("unauthorized_client", ignoreCase = true)
                                            ) -> {
                                            app.schoolflow.diary.session.SessionDiagnostics.record(
                                                category = app.schoolflow.diary.session.SessionDiagnosticCategory.REFRESH,
                                                code = "REFRESH_T2_CLIENT_REJECT_${resp.code}",
                                                detail = "college=$clientIsCollege err=${safeOAuthErrorCode(raw)}"
                                            )
                                            sawClientRejection = true
                                            clearClientCredentials(clientIsCollege)
                                            retrySameScope = true
                                            shouldTryOtherScope = true
                                        }
                                        resp.code == 400 && (
                                            raw.contains("invalid_grant", ignoreCase = true) ||
                                                safeOAuthErrorCode(raw) == "access_denied"
                                            ) -> {
                                            app.schoolflow.diary.session.SessionDiagnostics.record(
                                                category = app.schoolflow.diary.session.SessionDiagnosticCategory.REFRESH,
                                                code = "REFRESH_T2_TERMINAL_${safeOAuthErrorCode(raw).uppercase()}",
                                                detail = "college=$clientIsCollege"
                                            )
                                            shouldTryOtherScope = true
                                        }
                                        resp.code == 401 || resp.code == 403 -> {
                                            app.schoolflow.diary.session.SessionDiagnostics.record(
                                                category = app.schoolflow.diary.session.SessionDiagnosticCategory.REFRESH,
                                                code = "REFRESH_T2_AUTH_${resp.code}",
                                                detail = "college=$clientIsCollege err=${safeOAuthErrorCode(raw)}"
                                            )
                                            shouldTryOtherScope = true
                                        }
                                        else -> {
                                            app.schoolflow.diary.session.SessionDiagnostics.record(
                                                category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
                                                code = "REFRESH_T2_HTTP_${resp.code}",
                                                detail = "college=$clientIsCollege err=${safeOAuthErrorCode(raw)} desc=${safeOAuthErrorDesc(raw)} bound=${boundCreds != null} cookies=${current.authCookiesJson.isNotBlank()} len=${raw.length}"
                                            )
                                            lastTransientError = DiaryProviderError.ServiceUnavailable(
                                                "Временная ошибка входа в МЭШ. Попробуйте позже.",
                                                resp.code
                                            )
                                        }
                                    }
                                }

                                val resolvedMos = refreshedMos
                                if (resolvedMos != null && resolvedMos.accessToken.isNotBlank()) {
                                    when (val meshRes = exchangeMosTokenForMesh(resolvedMos, isCollege = clientIsCollege, boundCreds = creds)) {
                                        is DiaryAuthExchangeResult.Success -> return@withLock DiaryAuthExchangeResult.Success(
                                            meshRes.tokens.copy(
                                                externalUserId = meshRes.tokens.externalUserId.ifBlank { current.externalUserId },
                                                profileId = meshRes.tokens.profileId.ifBlank { current.profileId },
                                                roleId = current.roleId,
                                                authCookiesJson = syncAupdCookieIfPresent(current.authCookiesJson, meshRes.tokens.accessToken),
                                                isCollege = clientIsCollege,
                                                oauthClientId = creds.clientId,
                                                oauthClientSecret = creds.clientSecret
                                            )
                                        )
                                        is DiaryAuthExchangeResult.Failure -> {
                                            when (meshRes.error) {
                                                is DiaryProviderError.NetworkUnavailable -> return@withLock meshRes
                                                is DiaryProviderError.RateLimited,
                                                is DiaryProviderError.ServiceUnavailable -> {
                                                    lastTransientError = meshRes.error
                                                    break@tier2Loop
                                                }
                                                else -> Unit
                                            }
                                        }
                                    }
                                }
                                if (lastTransientError is DiaryProviderError.RateLimited ||
                                    lastTransientError is DiaryProviderError.ServiceUnavailable
                                ) {
                                    break@tier2Loop
                                }
                                if (!retrySameScope) break
                            } catch (e: OAuthRegistrationException) {
                                app.schoolflow.diary.session.SessionDiagnostics.record(
                                    category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
                                    code = "REFRESH_T2_REG_${e.httpCode}",
                                    detail = "college=$clientIsCollege"
                                )
                                lastTransientError = if (e.httpCode == 429) {
                                    DiaryProviderError.RateLimited(e.message, e.retryAfterSeconds)
                                } else {
                                    DiaryProviderError.ServiceUnavailable(e.message, e.httpCode)
                                }
                                break@tier2Loop
                            } catch (e: IOException) {
                                app.schoolflow.diary.session.SessionDiagnostics.record(
                                    category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
                                    code = "REFRESH_T2_IO",
                                    detail = e.javaClass.simpleName
                                )
                                lastIoError = e
                                break@tier2Loop
                            } catch (e: Exception) {
                                app.schoolflow.diary.session.SessionDiagnostics.record(
                                    category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
                                    code = "REFRESH_T2_ERR",
                                    detail = e.javaClass.simpleName
                                )
                                lastTransientError = DiaryProviderError.ServiceUnavailable(
                                    "Временная ошибка обновления сессии mos.ru.",
                                    502
                                )
                                break@tier2Loop
                            }
                        }
                        if (!shouldTryOtherScope) break
                    }
                }

                // Tier 3: Cookie-jar refresh for QR / cookie sessions
                if (current.authCookiesJson.isNotBlank() && lastTransientError !is DiaryProviderError.RateLimited) {
                    val jar = MeshCookieRefresh.parseJar(current.authCookiesJson)
                    if (MeshCookieRefresh.hasRefreshableSessionCookies(jar)) {
                        when (
                            val cookieOutcome = MeshCookieRefresh.refreshDetailed(
                                jar = jar,
                                isCollege = current.isCollege,
                                roleCookie = if (current.isCollege) "59:32" else if (current.roleId == "2") "2:2" else "2:1",
                                schoolBaseUrl = schoolApiBaseUrl
                            )
                        ) {
                            is MeshCookieRefresh.Outcome.Refreshed -> {
                                val cleanTok = DiaryTokenUtils.normalizeRawToken(cookieOutcome.result.token)
                                val jwtExp = DiaryTokenUtils.extractExpiryEpochMs(cleanTok)
                                    ?: (System.currentTimeMillis() + 3600_000L)
                                return@withLock DiaryAuthExchangeResult.Success(
                                    current.copy(
                                        accessToken = cleanTok,
                                        authCookiesJson = MeshCookieRefresh.jarToJson(cookieOutcome.result.jar),
                                        expiresAtEpochMs = jwtExp,
                                        issuedAtEpochMs = System.currentTimeMillis()
                                    )
                                )
                            }
                            is MeshCookieRefresh.Outcome.AccountRestricted -> {
                                lastTransientError = DiaryProviderError.RateLimited(
                                    "МЭШ временно ограничил доступ для аккаунта. Автоматические запросы приостановлены.",
                                    cookieOutcome.retryAfterSeconds
                                )
                            }
                            is MeshCookieRefresh.Outcome.RateLimited -> {
                                lastTransientError = DiaryProviderError.RateLimited(
                                    "МЭШ временно ограничил обновление сессии. Попробуйте через ${cookieOutcome.retryAfterSeconds} с.",
                                    cookieOutcome.retryAfterSeconds
                                )
                            }
                            is MeshCookieRefresh.Outcome.NetworkError -> {
                                lastIoError = cookieOutcome.cause
                            }
                            is MeshCookieRefresh.Outcome.ServerError -> {
                                lastTransientError = DiaryProviderError.ServiceUnavailable(
                                    "Сервер МЭШ временно недоступен. Попробуйте позже.",
                                    cookieOutcome.httpCode
                                )
                            }
                            MeshCookieRefresh.Outcome.CooldownBlocked -> {
                                lastTransientError = lastTransientError ?: DiaryProviderError.ServiceUnavailable(
                                    "Повторное обновление сессии временно отложено для защиты аккаунта.",
                                    429
                                )
                            }
                            MeshCookieRefresh.Outcome.SessionRevoked -> Unit
                        }
                    }
                }

                val ioErr = lastIoError
                if (ioErr != null) {
                    return@withLock DiaryAuthExchangeResult.Failure(
                        DiaryNetworkErrors.toNetworkUnavailable(ioErr, "Не удалось связаться с МЭШ для обновления токена.")
                    )
                }
                val transientErr = lastTransientError
                if (transientErr != null) {
                    return@withLock DiaryAuthExchangeResult.Failure(transientErr)
                }
                DiaryAuthExchangeResult.Failure(
                    DiaryProviderError.Unauthorized("Срок действия сессии МЭШ истёк. Выполните повторный вход.")
                )
            }
        }

    /**
     * Activates a freshly issued МЭШ token via `api/ej/acl/v1/mod-acl/users/profile_info` (resolving
     * `Profile-Id` and Student/Parent/College `X-Mes-RoleId`) and fetches the student identity from
     * `api/family/mobile/v1/profile` (with fallback to `api/family/web/v1/profile`).
     */
    override suspend fun fetchVerifiedProfile(tokens: DiaryOAuthTokens): DiaryVerifiedProfile? =
        withContext(Dispatchers.IO) {
            resolveMesVerifiedProfile(http, json, schoolApiBaseUrl.trimEnd('/'), tokens)
        }

    private fun safeOAuthErrorCode(raw: String): String {
        val parsed = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val code = parsed?.get("error")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val sanitized = code.lowercase().replace(Regex("[^a-z0-9_\\-]"), "").take(40)
        return sanitized.ifBlank { "none" }
    }

    private fun safeOAuthErrorDesc(raw: String): String {
        val parsed = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val desc = parsed?.get("error_description")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (desc.isBlank()) return "none"
        // Strictly redact anything numeric/hex/token-like while keeping generic OAuth phrasing.
        return desc
            .replace(Regex("[A-Za-z0-9_\\-]{20,}"), "<tok>")
            .replace(Regex("\\d{4,}"), "<num>")
            .replace(Regex("[\\r\\n]+"), " ")
            .take(80)
    }

    private fun exchangeMosTokenForMesh(
        mosToken: MosTokenBundle,
        isCollege: Boolean,
        boundCreds: DiaryOAuthClientCredentials? = null
    ): DiaryAuthExchangeResult {
        val payloadJson = buildJsonObject {
            putJsonObject("user_authentication_for_mobile_request") {
                put("mos_access_token", mosToken.accessToken)
            }
        }.toString()
        val meshReq = Request.Builder()
            .url("${schoolApiBaseUrl.trimEnd('/')}/v3/auth/sudir/auth")
            .post(payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json")
            .build()

        return executeCall(meshReq).use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                app.schoolflow.diary.session.SessionDiagnostics.record(
                    category = app.schoolflow.diary.session.SessionDiagnosticCategory.NETWORK_ERROR,
                    code = "REFRESH_AUPD_HTTP_${resp.code}",
                    detail = "college=$isCollege err=${safeOAuthErrorCode(raw)}"
                )
                if (resp.code == 429) {
                    val waitMs = MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After"))
                    val waitSec = (waitMs / 1000L).toInt().coerceAtLeast(30)
                    return@use DiaryAuthExchangeResult.Failure(
                        DiaryProviderError.RateLimited(
                            "МЭШ временно ограничил частоту запросов. Повторите через $waitSec с.",
                            waitSec
                        )
                    )
                }
                if (MeshAntiFraudGuard.isAccountRestricted(resp.code, raw)) {
                    val waitMs = MeshAntiFraudGuard.recordAccountRestriction(resp.header("Retry-After"))
                    val waitSec = (waitMs / 1000L).toInt().coerceAtLeast(30)
                    return@use DiaryAuthExchangeResult.Failure(
                        DiaryProviderError.RateLimited(
                            "МЭШ временно ограничил доступ для аккаунта. Автоматические запросы приостановлены.",
                            waitSec
                        )
                    )
                }
                val friendly = if (resp.code in 400..499) {
                    mapAupdErrorMessage(resp.code, raw)
                } else {
                    "Сервер МЭШ временно недоступен. Попробуйте позже."
                }
                val isConfirmedAuthRejection = resp.code == 401 ||
                    ((resp.code == 400 || resp.code == 403) && isTerminalAupdBody(raw))
                val err = if (isConfirmedAuthRejection) {
                    DiaryProviderError.Unauthorized(friendly)
                } else {
                    DiaryProviderError.ServiceUnavailable(friendly, resp.code)
                }
                return@use DiaryAuthExchangeResult.Failure(err)
            }
            val parsed = parseMeshAuthResponse(raw)
            val cleanTok = DiaryTokenUtils.normalizeRawToken(parsed.accessToken)
            if (cleanTok.isBlank()) {
                return@use DiaryAuthExchangeResult.Failure(
                    DiaryProviderError.ServiceUnavailable("Сервер school.mos.ru не вернул токен МЭШ.", 502)
                )
            }
            val now = System.currentTimeMillis()
            val jwtExp = DiaryTokenUtils.extractExpiryEpochMs(cleanTok)
            val expiresAt = jwtExp ?: (now + mosToken.expiresInSec * 1000L)
            val jwtRoles = DiaryTokenUtils.extractRoleIds(cleanTok)
            val resolvedRole = when {
                isCollege && "32" in jwtRoles -> "32"
                isCollege -> "32"
                "1" in jwtRoles -> "1"
                "2" in jwtRoles -> "2"
                else -> "1"
            }
            DiaryAuthExchangeResult.Success(
                DiaryOAuthTokens(
                    providerId = providerId,
                    accessToken = cleanTok,
                    refreshToken = mosToken.refreshToken,
                    externalUserId = parsed.profileId,
                    expiresAtEpochMs = expiresAt,
                    issuedAtEpochMs = now,
                    meshRefreshToken = parsed.refreshToken,
                    mosAccessToken = mosToken.accessToken,
                    mosRefreshToken = mosToken.refreshToken,
                    profileId = parsed.profileId,
                    roleId = resolvedRole,
                    isCollege = isCollege,
                    oauthClientId = boundCreds?.clientId.orEmpty(),
                    oauthClientSecret = boundCreds?.clientSecret.orEmpty()
                )
            )
        }
    }

    private class OAuthRegistrationException(
        val httpCode: Int,
        val retryAfterSeconds: Int = 60,
        override val message: String
    ) : Exception(message)

    private data class MosTokenBundle(
        val accessToken: String,
        val refreshToken: String,
        val expiresInSec: Long
    )

    internal data class ParsedMeshAuth(
        val accessToken: String,
        val refreshToken: String,
        val profileId: String
    )

    internal companion object {
        const val REDIRECT_URI = "dnevnik-mes://oauth2redirect"
        const val REDIRECT_URI_PO = "diary-po://oauth2redirect"
        const val SCOPES = "birthday+contacts+openid+profile+snils+blitz_change_password+blitz_user_rights+blitz_qr_auth"
        const val SCOPES_PO = "openid+profile+snils+birthday+contacts+blitz_qr_auth"
        const val DEFAULT_MOS_SCOPES = "openid+profile+snils+birthday+contacts"
        private const val LEGAL_AUTH_REGISTRATION_PERIOD_MS = 3600L * 1000L

        private val MESH_REFRESH_TERMINAL_MSGS = setOf(
            "empty_token",
            "verification_failed",
            "bad_issuer",
            "bad_audience",
            "token_expired",
            "token_revoked",
            "user_not_found"
        )

        private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

        internal fun isTerminalAupdBody(errBody: String): Boolean {
            if (errBody.isBlank()) return false
            val errorCode = runCatching {
                val obj = lenientJson.parseToJsonElement(errBody).jsonObject
                obj["error"]?.let { it as? JsonPrimitive }?.takeIf { it !is JsonNull }?.contentOrNull?.trim()
            }.getOrNull()
            if (errorCode in setOf("E1105", "E1112", "E1110", "invalid_grant", "invalid_token", "unauthorized")) {
                return true
            }
            val lower = errBody.lowercase()
            return lower.contains("invalid_grant") || lower.contains("token_revoked") || lower.contains("token_expired")
        }

        internal fun shouldInvalidateMeshRefreshToken(httpCode: Int, responseBody: String): Boolean {
            if (httpCode == 401) return true
            if (httpCode == 400 || httpCode == 403) return isTerminalAupdBody(responseBody) || httpCode == 400
            if (httpCode == 404) {
                val msg = runCatching {
                    lenientJson.parseToJsonElement(responseBody).jsonObject
                        .str("msg").takeIf { it.isNotBlank() }
                }.getOrNull()
                return msg != null && msg in MESH_REFRESH_TERMINAL_MSGS
            }
            return false
        }

        internal fun syncAupdCookieIfPresent(rawCookiesJson: String, newToken: String): String {
            if (rawCookiesJson.isBlank()) return rawCookiesJson
            val clean = DiaryTokenUtils.normalizeRawToken(newToken)
            if (clean.isBlank()) return rawCookiesJson
            val jar = MeshCookieRefresh.parseJar(rawCookiesJson).toMutableMap()
            if (jar.isEmpty()) return rawCookiesJson
            jar["aupd_token"] = clean
            return MeshCookieRefresh.jarToJson(jar)
        }

        /**
         * Builds a `login.mos.ru/sps/oauth/ae` authorization URL preserving literal `+` separators
         * in `scope` (without encoding `+` as `%2B` or spaces as `%20`), as required by mos.ru Blitz OAuth.
         */
        fun buildMosOAuthUrlString(
            authEndpoint: String = "https://login.mos.ru/sps/oauth/ae",
            clientId: String,
            redirectUri: String,
            state: String,
            codeChallenge: String,
            scopes: String = DEFAULT_MOS_SCOPES
        ): String {
            val normalizedScopes = scopes.trim().split(Regex("[\\s+]+")).filter { it.isNotBlank() }.joinToString("+")
            val enc: (String) -> String = { URLEncoder.encode(it, "UTF-8") }
            return buildString {
                append(authEndpoint)
                append("?scope=").append(normalizedScopes)
                append("&access_type=offline")
                append("&response_type=code")
                append("&state=").append(enc(state))
                append("&client_id=").append(enc(clientId))
                append("&redirect_uri=").append(enc(redirectUri))
                append("&prompt=login")
                append("&code_challenge=").append(enc(codeChallenge))
                append("&code_challenge_method=S256")
            }
        }

        /**
         * Maps documented МЭШ АУПД error codes (`E1105`, `E1112`, `E1110`, HTTP 499, etc.) to
         * clear Russian user guidance.
         */
        fun mapAupdErrorMessage(httpCode: Int, errBody: String): String {
            val errorCode = runCatching {
                val obj = lenientJson.parseToJsonElement(errBody).jsonObject
                obj["error"]?.let { it as? JsonPrimitive }?.takeIf { it !is JsonNull }?.contentOrNull?.trim()
            }.getOrNull()
            return when (errorCode) {
                "E1105" -> "В профиле не указан СНИЛС. Проверьте данные учётной записи."
                "E1112" -> "Учётная запись МЭШ не найдена. Проверьте данные профиля."
                "E1110" -> "Доступ временно ограничен для этой учётной записи МЭШ."
                else -> "МЭШ отклонил вход. Попробуйте войти во встроенном окне или по ссылке."
            }
        }

        internal fun parseMeshAuthResponse(rawJson: String): ParsedMeshAuth {
            return runCatching {
                val root = lenientJson.parseToJsonElement(rawJson).jsonObject
                val nested = root["user_authentication_for_mobile_response"] as? JsonObject
                val target = nested ?: root
                val token = target.str("mesh_access_token")
                    .ifBlank { target.str("authentication_token") }
                    .ifBlank { target.str("token") }
                    .ifBlank { target.str("access_token") }
                val refresh = target.str("mesh_refresh_token")
                    .ifBlank { target.str("refreshToken") }
                    .ifBlank { target.str("refresh_token") }
                val profileId = target.str("profile_id").ifBlank { root.str("profile_id") }
                ParsedMeshAuth(token, refresh, profileId)
            }.getOrDefault(ParsedMeshAuth("", "", ""))
        }

        internal fun extractOAuthErrorDetail(rawJson: String): String? = runCatching {
            val obj = lenientJson.parseToJsonElement(rawJson).jsonObject
            obj.str("error_description").ifBlank { obj.str("error") }.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}

/**
 * Official OAuth 2.0 / ЕСИА authenticator for «Моя школа» (ФГИС «Моя школа» / Моя школа МО).
 *
 * Architectural difference from МЭШ:
 * «Моя школа» uses ЕСИА (Госуслуги) OAuth 2.0 / regional auth gateways (`authedu.mosreg.ru` / `myschool.edu.ru`)
 * and does NOT share mos.ru's Blitz OAuth flow. Official third-party access requires registered
 * ЕСИА/OAuth credentials from the service operator with `schoolflow://oauth/myschool` callback.
 */
@Singleton
class MySchoolOAuthAuthenticator @Inject constructor(
    baseHttpClient: OkHttpClient
) : DiaryAuthProvider {
    override val providerId = DiaryProviderId.MY_SCHOOL
    override val officialPortalUrl = "https://myschool.mosreg.ru/"

    private val http = baseHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val refreshMutex = Mutex()

    internal var clientIdOverride: String? = null
    internal var clientSecretOverride: String? = null
    internal var redirectUriOverride: String? = null
    internal var authBaseUrl: String = "https://authedu.mosreg.ru"

    private fun configuredClientId(): String = (clientIdOverride ?: BuildConfig.MYSCHOOL_OAUTH_CLIENT_ID).trim()
    private fun configuredClientSecret(): String = (clientSecretOverride ?: BuildConfig.MYSCHOOL_OAUTH_CLIENT_SECRET).trim()
    private fun configuredRedirectUri(): String = (redirectUriOverride ?: BuildConfig.MYSCHOOL_OAUTH_REDIRECT_URI).trim()

    override fun availability(): DiaryAuthCapability =
        if (configuredClientId().isNotBlank()) DiaryAuthCapability.AUTHORIZED_READY
        else DiaryAuthCapability.REQUIRES_OFFICIAL_CLIENT_REGISTRATION

    override fun availabilityExplanation(): String =
        if (configuredClientId().isNotBlank()) {
            "Авторизация «Моей школы» настроена через официальный ЕСИА / OAuth 2.0 (PKCE)."
        } else {
            "Прямой вход в «Мою школу» (ФГИС / МО) использует ЕСИА (Госуслуги) и требует официальной регистрации " +
                "клиента у оператора сервиса с разрешённым возвратом schoolflow://oauth/myschool. SchoolFlow не собирает " +
                "пароли Госуслуг и не использует схему перехвата дневника. До получения допуска доступны импорт файла и демо-стенд."
        }

    override fun prepareOfficialAuthorization(): DiaryAuthPreparation {
        val clientId = configuredClientId()
        if (clientId.isBlank()) {
            return DiaryAuthPreparation.NotConfigured(
                providerId = providerId,
                reason = availabilityExplanation(),
                officialPortalUrl = officialPortalUrl
            )
        }
        val verifier = PkceGenerator.generateVerifier(64)
        val challenge = PkceGenerator.computeS256Challenge(verifier)
        val state = PkceGenerator.generateState()
        val redirectUri = configuredRedirectUri()
        val url = Uri.parse("${authBaseUrl.trimEnd('/')}/v3/auth/esia/login").buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_url", redirectUri)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
            .toString()
        return DiaryAuthPreparation.Ready(
            DiaryAuthLaunchSpec(
                providerId = providerId,
                authorizeUrl = url,
                handshake = PendingOAuthHandshake(providerId, state, verifier, redirectUri)
            )
        )
    }

    override suspend fun exchangeAuthorizationCode(
        code: String,
        handshake: PendingOAuthHandshake
    ): DiaryAuthExchangeResult = withContext(Dispatchers.IO) {
        val clientId = configuredClientId()
        if (clientId.isBlank()) {
            return@withContext DiaryAuthExchangeResult.Failure(
                DiaryProviderError.AuthNotRegistered(providerId, availabilityExplanation(), officialPortalUrl)
            )
        }
        val url = Uri.parse("${authBaseUrl.trimEnd('/')}/v3/auth/token").buildUpon()
            .appendQueryParameter("code", code)
            .appendQueryParameter("state", handshake.state)
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("code_verifier", handshake.codeVerifier)
            .build()
            .toString()
        val reqBuilder = Request.Builder().url(url).get().header("Accept", "application/json")
        val clientSecret = configuredClientSecret()
        if (clientSecret.isNotBlank()) {
            val basic = java.util.Base64.getEncoder()
                .encodeToString("$clientId:$clientSecret".toByteArray(Charsets.UTF_8))
            reqBuilder.header("Authorization", "Basic $basic")
        }
        try {
            http.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext DiaryAuthExchangeResult.Failure(
                        DiaryProviderError.Unauthorized("Не удалось завершить вход в «Мою школу». Попробуйте снова.")
                    )
                }
                val parsed = MeshOAuthAuthenticator.parseMeshAuthResponse(raw)
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val expiresIn = obj?.get("expires_in")?.jsonPrimitive?.longOrNull ?: 7200L
                if (parsed.accessToken.isBlank()) {
                    return@withContext DiaryAuthExchangeResult.Failure(
                        DiaryProviderError.Unauthorized("Сервер «Моей школы» не вернул токен доступа.")
                    )
                }
                val now = System.currentTimeMillis()
                val jwtExp = DiaryTokenUtils.extractExpiryEpochMs(parsed.accessToken)
                DiaryAuthExchangeResult.Success(
                    DiaryOAuthTokens(
                        providerId = providerId,
                        accessToken = parsed.accessToken,
                        refreshToken = parsed.refreshToken,
                        meshRefreshToken = parsed.refreshToken,
                        profileId = parsed.profileId,
                        externalUserId = parsed.profileId,
                        expiresAtEpochMs = jwtExp ?: (now + expiresIn * 1000L),
                        issuedAtEpochMs = now
                    )
                )
            }
        } catch (e: IOException) {
            DiaryAuthExchangeResult.Failure(
                DiaryNetworkErrors.toNetworkUnavailable(e, "Нет соединения с сервером «Моей школы».")
            )
        }
    }

    override suspend fun refreshAccessToken(current: DiaryOAuthTokens): DiaryAuthExchangeResult =
        withContext(Dispatchers.IO) {
            refreshMutex.withLock {
                val clientId = configuredClientId()
                if (clientId.isBlank()) {
                    return@withLock DiaryAuthExchangeResult.Failure(
                        DiaryProviderError.AuthNotRegistered(providerId, availabilityExplanation(), officialPortalUrl)
                    )
                }
                var transientError: DiaryProviderError? = null
                val refreshTok = current.effectiveMeshRefreshToken().ifBlank { current.refreshToken }
                if (refreshTok.isNotBlank()) {
                    val v3Req = Request.Builder()
                        .url("${authBaseUrl.trimEnd('/')}/v3/token/refresh")
                        .post(FormBody.Builder().add("refresh_token", refreshTok).build())
                        .header("Accept", "application/json")
                        .build()
                    val v3Res = try {
                        http.newCall(v3Req).execute().use { resp ->
                            val raw = resp.body?.string().orEmpty()
                            when {
                                resp.isSuccessful -> {
                                    val parsed = MeshOAuthAuthenticator.parseMeshAuthResponse(raw)
                                    if (parsed.accessToken.isNotBlank()) {
                                        val now = System.currentTimeMillis()
                                        val jwtExp = DiaryTokenUtils.extractExpiryEpochMs(parsed.accessToken)
                                        DiaryAuthExchangeResult.Success(
                                            current.copy(
                                                accessToken = parsed.accessToken,
                                                refreshToken = parsed.refreshToken.ifBlank { refreshTok },
                                                meshRefreshToken = parsed.refreshToken.ifBlank { refreshTok },
                                                expiresAtEpochMs = jwtExp ?: (now + 7200_000L),
                                                issuedAtEpochMs = now
                                            )
                                        )
                                    } else {
                                        transientError = DiaryProviderError.ServiceUnavailable(
                                            "Сервер «Моей школы» вернул пустой ответ.",
                                            502
                                        )
                                        null
                                    }
                                }
                                resp.code == 429 -> {
                                    transientError = DiaryProviderError.RateLimited(
                                        "«Моя школа» временно ограничила частоту запросов.",
                                        60
                                    )
                                    null
                                }
                                resp.code in 500..599 -> {
                                    transientError = DiaryProviderError.ServiceUnavailable(
                                        "Сервер «Моей школы» временно недоступен. Попробуйте позже.",
                                        resp.code
                                    )
                                    null
                                }
                                else -> null
                            }
                        }
                    } catch (e: IOException) {
                        return@withLock DiaryAuthExchangeResult.Failure(
                            DiaryNetworkErrors.toNetworkUnavailable(e, "Нет соединения для обновления токена «Моей школы».")
                        )
                    }
                    if (v3Res != null) return@withLock v3Res
                }

                val req = Request.Builder()
                    .url("${authBaseUrl.trimEnd('/')}/v2/token/refresh")
                    .header("Authorization", "Bearer ${current.accessToken}")
                    .get()
                    .build()
                try {
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val err = when {
                                resp.code == 429 -> DiaryProviderError.RateLimited(
                                    "«Моя школа» временно ограничила частоту запросов.",
                                    60
                                )
                                resp.code in 500..599 -> DiaryProviderError.ServiceUnavailable(
                                    "Сервер «Моей школы» временно недоступен. Попробуйте позже.",
                                    resp.code
                                )
                                resp.code == 401 -> DiaryProviderError.Unauthorized("Сессия «Моей школы» истекла. Войдите снова.")
                                resp.code == 400 && MeshOAuthAuthenticator.isTerminalAupdBody(runCatching { resp.body?.string().orEmpty() }.getOrDefault("")) ->
                                    DiaryProviderError.Unauthorized("Сессия «Моей школы» истекла. Войдите снова.")
                                transientError != null -> transientError!!
                                else -> DiaryProviderError.ServiceUnavailable("Не удалось обновить сессию «Моей школы». Попробуйте позже.", resp.code)
                            }
                            return@withLock DiaryAuthExchangeResult.Failure(err)
                        }
                        val raw = resp.body?.string().orEmpty().trim().trim('"')
                        if (raw.isBlank()) {
                            return@withLock DiaryAuthExchangeResult.Failure(
                                DiaryProviderError.ServiceUnavailable("Не удалось разобрать обновлённый токен «Моей школы».", 502)
                            )
                        }
                        val now = System.currentTimeMillis()
                        DiaryAuthExchangeResult.Success(
                            current.copy(
                                accessToken = raw,
                                expiresAtEpochMs = DiaryTokenUtils.extractExpiryEpochMs(raw) ?: (now + 7200_000L),
                                issuedAtEpochMs = now
                            )
                        )
                    }
                } catch (e: IOException) {
                    DiaryAuthExchangeResult.Failure(
                        DiaryNetworkErrors.toNetworkUnavailable(e, "Нет соединения для обновления токена «Моей школы».")
                    )
                }
            }
        }

    override suspend fun fetchVerifiedProfile(tokens: DiaryOAuthTokens): DiaryVerifiedProfile? =
        withContext(Dispatchers.IO) {
            resolveMesVerifiedProfile(http, json, authBaseUrl.trimEnd('/'), tokens)
        }
}

/**
 * Shared profile activation & identity lookup for МЭШ and «Моя школа» REST gateways.
 *
 * Adapted from `MeshRepository` in MESH Expressive (MIT License, Copyright (c) 2026 ametistik1337):
 * 1. Calls `GET /api/ej/acl/v1/mod-acl/users/profile_info` with `Partner-Source-Id: MOBILE` to activate
 *    newly issued LMS tokens and discover `Profile-Id` + Student/Parent role (`X-Mes-RoleId`).
 * 2. Calls `GET /api/family/mobile/v1/profile` (falling back to `/api/family/web/v1/profile`) with full
 *    standard mobile headers to read student display name, class, school, and `contingent_guid`.
 */
internal fun resolveMesVerifiedProfile(
    http: OkHttpClient,
    json: Json,
    baseUrl: String,
    tokens: DiaryOAuthTokens
): DiaryVerifiedProfile? {
    var profileId = tokens.profileId
    var roleId = tokens.roleId.ifBlank { "1" }

    val isCollege = tokens.isCollege
    val aclPath = if (isCollege) "api/profeducation/acl/v1/mod-acl/users/profile_info" else "api/ej/acl/v1/mod-acl/users/profile_info"
    val mobileSubsystem = if (isCollege) "familypom" else "familymp"
    val familyPrefix = if (isCollege) "api/profeducation/family" else "api/family"

    // Step A: Activate token & resolve Profile-Id + Role via mod-acl/users/profile_info
    runCatching {
        val infoReq = Request.Builder()
            .url("$baseUrl/$aclPath")
            .header("Authorization", "Bearer ${tokens.accessToken}")
            .header("Auth-Token", tokens.accessToken)
            .header("Partner-Source-Id", "MOBILE")
            .header("X-Mes-Subsystem", mobileSubsystem)
            .header("Accept", "application/json")
            .get()
            .build()
        http.newCall(infoReq).execute().use { resp ->
            if (resp.isSuccessful) {
                val arr = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonArray
                val candidates = arr.orEmpty().mapNotNull { it as? JsonObject }.sortedBy { item ->
                    when {
                        item.str("type").equals("StudentProfile", ignoreCase = true) -> 0
                        item.str("type").equals("ParentProfile", ignoreCase = true) -> 1
                        else -> 2
                    }
                }
                val best = candidates.firstOrNull()
                if (best != null) {
                    val resolvedId = best.str("id")
                    if (resolvedId.isNotBlank() && resolvedId != "0") profileId = resolvedId
                    val type = best.str("type")
                    when {
                        type.equals("ParentProfile", ignoreCase = true) -> roleId = "2"
                        type.equals("StudentProfile", ignoreCase = true) -> roleId = if (isCollege) "32" else "1"
                    }
                }
            }
        }
    }

    // Step B: Read student profile from mobile endpoint, falling back to web endpoint
    val endpoints = listOf(
        "$baseUrl/$familyPrefix/mobile/v1/profile" to mobileSubsystem,
        "$baseUrl/$familyPrefix/web/v1/profile" to "familyweb"
    )
    for ((url, subsystem) in endpoints) {
        val parsed = runCatching {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${tokens.accessToken}")
                .header("Auth-Token", tokens.accessToken)
                .header("X-Mes-Subsystem", subsystem)
                .header("client-type", "diary-mobile")
                .header("X-Mes-RoleId", roleId)
                .header("Accept", "application/json")
                .header("Accept-Language", "ru")
                .get()
            if (profileId.isNotBlank()) {
                reqBuilder.header("Profile-Id", profileId)
            }
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
            }
        }.getOrNull() ?: continue

        val child = (parsed["children"] as? JsonArray)?.firstOrNull() as? JsonObject
        val profileObj = parsed["profile"] as? JsonObject
        val resolvedProfileId = profileId.ifBlank { profileObj?.str("id").orEmpty() }
        val studentId = child?.str("id").orEmpty().ifBlank { resolvedProfileId }
        val personGuid = child?.str("contingent_guid").orEmpty()
            .ifBlank { DiaryTokenUtils.extractPersonGuid(tokens.accessToken).orEmpty() }
        val fullName = listOf(
            child?.str("last_name").orEmpty().ifBlank { profileObj?.str("last_name").orEmpty() },
            child?.str("first_name").orEmpty().ifBlank { profileObj?.str("first_name").orEmpty() }
        ).filter { it.isNotBlank() }.joinToString(" ")
        val schoolName = (child?.get("school") as? JsonObject)?.let { s ->
            s.str("short_name").ifBlank { s.str("name") }
        }.orEmpty()
        if (studentId.isNotBlank() || fullName.isNotBlank()) {
            return DiaryVerifiedProfile(
                profileId = resolvedProfileId,
                roleId = roleId,
                externalStudentId = studentId,
                personGuid = personGuid,
                displayName = fullName,
                className = child?.str("class_name").orEmpty(),
                schoolName = schoolName
            )
        }
    }
    return if (profileId.isNotBlank()) {
        DiaryVerifiedProfile(profileId = profileId, roleId = roleId, externalStudentId = profileId)
    } else null
}

private fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim().orEmpty()

/**
 * Opens official authorization pages exclusively in Chrome Custom Tabs / external browser.
 *
 * Adapted with MIUI/HyperOS deep-link return resilience from MESH Expressive (MIT License):
 * - Always launches Custom Tabs with `FLAG_ACTIVITY_NEW_TASK` so MIUI/HyperOS ResolverActivity
 *   never drops the first `schoolflow://oauth/...` return deep link.
 * - Uses AMOLED dark toolbar styling (`#000000`) to blend cleanly with SchoolFlow's theme.
 * - Falls back gracefully to standard `ACTION_VIEW` browser Intent if no Custom Tabs provider exists.
 * - NEVER uses embedded WebView or intercepts credentials/cookies.
 */
object DiaryCustomTabsLauncher {
    fun isCustomTabsSupported(context: Context): Boolean = runCatching {
        !CustomTabsClient.getPackageName(context, null).isNullOrBlank()
    }.getOrDefault(false)

    fun openOfficialPage(context: Context, url: String): Boolean = runCatching {
        val uri = Uri.parse(url)
        val darkScheme = CustomTabColorSchemeParams.Builder()
            .setToolbarColor(Color.BLACK)
            .setNavigationBarColor(Color.BLACK)
            .build()
        val lightScheme = CustomTabColorSchemeParams.Builder()
            .setToolbarColor(Color.WHITE)
            .setNavigationBarColor(Color.WHITE)
            .build()
        val systemDark = (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val isDark = app.schoolflow.ui.readThemeMirror(context).let {
            when (it) {
                app.schoolflow.data.ThemeMode.LIGHT -> false
                app.schoolflow.data.ThemeMode.SYSTEM -> systemDark
                app.schoolflow.data.ThemeMode.AMOLED, app.schoolflow.data.ThemeMode.GRAPHITE -> true
            }
        }
        val customTabs = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
            .setColorScheme(if (isDark) CustomTabsIntent.COLOR_SCHEME_DARK else CustomTabsIntent.COLOR_SCHEME_LIGHT)
            .setColorSchemeParams(CustomTabsIntent.COLOR_SCHEME_DARK, darkScheme)
            .setColorSchemeParams(CustomTabsIntent.COLOR_SCHEME_LIGHT, lightScheme)
            .setDefaultColorSchemeParams(if (isDark) darkScheme else lightScheme)
            .build()
        // Separate task avoids first-redirect drop on MIUI/HyperOS while DiaryOAuthRedirectActivity
        // returns cleanly to MainActivity via FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP.
        customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        customTabs.launchUrl(context, uri)
        true
    }.getOrElse {
        runCatching {
            val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
            true
        }.getOrDefault(false)
    }
}
