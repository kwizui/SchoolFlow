package app.schoolflow.diary

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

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
    private val memoryCache = ConcurrentHashMap<String, DiaryOAuthTokens>()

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
                // Recovered cleanly from backup after interrupted/corrupted primary write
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
        prefs.edit().remove(KEY_PENDING_HANDSHAKE).commit()
        if (fresh && parsed.state == state) parsed else null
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
