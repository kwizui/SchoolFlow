package app.schoolflow.auth

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import app.schoolflow.BuildConfig
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

sealed interface GoogleCredentialResult {
    data class Success(
        val idToken: String,
        val displayName: String,
        val email: String,
        val avatarUrl: String
    ) : GoogleCredentialResult

    data object Cancelled : GoogleCredentialResult
    data class NotConfigured(val message: String) : GoogleCredentialResult
    data class Failed(val message: String) : GoogleCredentialResult
}

/**
 * Official Android Credential Manager integration for Google Account Sign-In.
 * Never requests or stores Google passwords directly; receives a signed ID token
 * bound to a server-issued SHA-256-hashed nonce.
 */
@Singleton
class GoogleAuthManager @Inject constructor() {

    fun configuredWebClientId(): String = BuildConfig.GOOGLE_WEB_CLIENT_ID.trim()

    fun isConfigured(): Boolean = configuredWebClientId().isNotBlank()

    suspend fun requestGoogleIdToken(
        activityContext: Context,
        serverNonce: String,
        filterByAuthorizedAccounts: Boolean = false
    ): GoogleCredentialResult {
        val webClientId = configuredWebClientId()
        if (webClientId.isBlank()) {
            return GoogleCredentialResult.NotConfigured(
                "Вход через Google временно недоступен в этой сборке."
            )
        }
        val hashedNonce = sha256Hex(serverNonce)
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(filterByAuthorizedAccounts)
            .setServerClientId(webClientId)
            .setAutoSelectEnabled(false)
            .setNonce(hashedNonce)
            .build()

        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()

        return try {
            val manager = CredentialManager.create(activityContext)
            val result = manager.getCredential(activityContext, request)
            val cred = result.credential
            if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val googleCred = GoogleIdTokenCredential.createFrom(cred.data)
                GoogleCredentialResult.Success(
                    idToken = googleCred.idToken,
                    displayName = googleCred.displayName.orEmpty(),
                    email = googleCred.id,
                    avatarUrl = googleCred.profilePictureUri?.toString().orEmpty()
                )
            } else {
                GoogleCredentialResult.Failed("Получены неподдерживаемые учётные данные.")
            }
        } catch (_: GetCredentialCancellationException) {
            GoogleCredentialResult.Cancelled
        } catch (_: NoCredentialException) {
            GoogleCredentialResult.Failed("На устройстве не найден Google-аккаунт. Добавьте Google-аккаунт в настройках Android и повторите попытку.")
        } catch (_: GetCredentialException) {
            GoogleCredentialResult.Failed("Не удалось выполнить вход через Google. Попробуйте ещё раз.")
        } catch (_: Exception) {
            GoogleCredentialResult.Failed("Не удалось выполнить вход через Google. Проверьте подключение и повторите попытку.")
        }
    }

    suspend fun clearCredentialState(context: Context) {
        runCatching {
            CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
        }
    }

    internal fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
