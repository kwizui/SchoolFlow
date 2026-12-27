package app.schoolflow.dev

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.auth.CloudSessionManager
import app.schoolflow.auth.SecureTokenStore
import app.schoolflow.auth.StoredSessionTokens
import app.schoolflow.sync.CloudSyncEngine
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface DeveloperServices {
    fun sessionManager(): CloudSessionManager
    fun secureTokenStore(): SecureTokenStore
    fun syncEngine(): CloudSyncEngine
}

@Composable
internal fun developerServices(): DeveloperServices {
    val context = LocalContext.current.applicationContext
    return remember(context) { EntryPointAccessors.fromApplication(context, DeveloperServices::class.java) }
}

internal fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true

@Serializable
internal data class DeveloperReturnSession(
    val serverUrl: String,
    val testUserId: String,
    val tokens: StoredSessionTokens
)

internal class DeveloperSessions(
    private val session: CloudSessionManager,
    private val vault: SecureTokenStore,
    private val sync: CloudSyncEngine
) {
    private val slot = "developer_return_session"

    suspend fun saved(): DeveloperReturnSession? = withContext(Dispatchers.IO) {
        vault.readEncryptedValue(slot)?.let { runCatching { Json.decodeFromString<DeveloperReturnSession>(it) }.getOrNull() }
    }

    suspend fun switchTo(userId: String): CloudApiResult<Unit> {
        val minted = session.authorizedJsonRequest(
            "POST", "/v1/dev/accounts/$userId/session", buildJsonObject {
                put("device", buildJsonObject {
                    put("deviceId", session.deviceId())
                    put("deviceName", "Skull Flow DEV")
                    put("platform", "android")
                })
            }
        )
        if (minted is CloudApiResult.Error) return minted
        val primary = session.currentTokens() ?: return CloudApiResult.Error("Сессия разработчика истекла.")
        val record = DeveloperReturnSession(session.baseUrl(), userId, primary)
        val stored = withContext(Dispatchers.IO) {
            runCatching { vault.writeEncryptedValue(slot, Json.encodeToString(record)) }.getOrDefault(false)
        }
        if (!stored) return CloudApiResult.Error("Не удалось сохранить сессию разработчика в Keystore.")
        return when (val adopted = sync.withSyncPausedForAccountChange {
            session.adoptSessionResponse((minted as CloudApiResult.Success).data)
        }) {
            is CloudApiResult.Error -> {
                vault.removeEncryptedValue(slot)
                adopted
            }
            is CloudApiResult.Success -> CloudApiResult.Success(Unit)
        }
    }

    suspend fun restorePrimary(): CloudApiResult<Unit> {
        val record = saved() ?: return CloudApiResult.Error("Сохранённая сессия разработчика отсутствует.")
        val currentId = session.currentTokens()?.userId
        if (record.serverUrl != session.baseUrl() || (currentId != null && currentId != record.testUserId)) {
            return CloudApiResult.Error("Сохранённая сессия привязана к другому аккаунту или серверу.")
        }
        return when (val restored = sync.withSyncPausedForAccountChange { session.restoreStoredSession(record.tokens) }) {
            is CloudApiResult.Error -> restored
            is CloudApiResult.Success -> {
                vault.removeEncryptedValue(slot)
                CloudApiResult.Success(Unit)
            }
        }
    }
}

internal suspend fun <T> safelyUseDeveloperApi(block: suspend () -> CloudApiResult<T>): CloudApiResult<T> =
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        CloudApiResult.Error("Не удалось завершить операцию Developer Edition.")
    }
