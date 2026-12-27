package app.schoolflow.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class StoredSessionTokens(
    val accessToken: String = "",
    val accessTokenExpiresAtMs: Long = 0L,
    val refreshToken: String = "",
    val refreshTokenExpiresAtMs: Long = 0L,
    val sessionId: String = "",
    val sessionFamilyId: String = "",
    val userId: String = "",
    val googleSub: String = "",
    val deviceId: String = ""
) {
    val hasTokens: Boolean get() = accessToken.isNotBlank() && refreshToken.isNotBlank() && userId.isNotBlank()
    /** Stable per-login call ownership key that survives JWT access-token refresh rotations. */
    val callOwnerKey: String get() = if (sessionFamilyId.isNotBlank()) "$userId:$sessionFamilyId" else "$userId:$deviceId"
}

interface SessionTokenStorage {
    fun load(): StoredSessionTokens?
    fun save(tokens: StoredSessionTokens)
    fun clear()
    fun getOrCreateDeviceId(): String
}

/**
 * Hardware/OS-backed Android Keystore (AES-256-GCM) token store for School Flow 1.8.
 * Works natively on Android 9 through Android 17 (API 28–37) with zero deprecated libraries.
 * Access & refresh tokens are NEVER persisted in plaintext or logged.
 */
@Singleton
class SecureTokenStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) : SessionTokenStorage {
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override fun load(): StoredSessionTokens? = synchronized(this) {
        val encoded = prefs.getString(KEY_SESSION_BLOB, null) ?: return null
        val decrypted = runCatching { decrypt(encoded) }.getOrNull() ?: return null
        runCatching { json.decodeFromString<StoredSessionTokens>(decrypted) }.getOrNull()
    }

    override fun save(tokens: StoredSessionTokens) = synchronized(this) {
        val raw = json.encodeToString(tokens)
        val encrypted = encrypt(raw)
        prefs.edit().putString(KEY_SESSION_BLOB, encrypted).commit()
        Unit
    }

    override fun clear() = synchronized(this) {
        prefs.edit().remove(KEY_SESSION_BLOB).commit()
        Unit
    }

    override fun getOrCreateDeviceId(): String = synchronized(this) {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "sf-android-${UUID.randomUUID()}"
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        created
    }

    internal fun readEncryptedValue(slot: String): String? = synchronized(this) {
        prefs.getString("vault_$slot", null)?.let { runCatching { decrypt(it) }.getOrNull() }
    }

    internal fun writeEncryptedValue(slot: String, value: String): Boolean = synchronized(this) {
        prefs.edit().putString("vault_$slot", encrypt(value)).commit()
    }

    internal fun removeEncryptedValue(slot: String) = synchronized(this) {
        prefs.edit().remove("vault_$slot").apply()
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

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "schoolflow_session_master_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS_NAME = "schoolflow_secure_session_v1"
        const val KEY_SESSION_BLOB = "enc_session_blob"
        const val KEY_DEVICE_ID = "device_id"
    }
}
