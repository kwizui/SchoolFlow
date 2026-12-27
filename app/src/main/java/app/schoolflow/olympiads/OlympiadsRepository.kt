package app.schoolflow.olympiads

import android.content.Context
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.MeshAuthorizedHttp
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OlympiadsRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val http: MeshAuthorizedHttp,
    private val client: MeshOlympiadsClient
) {
    private val cacheFile = File(context.filesDir, "olympiads_cache_v2.json")
    private val fileMutex = Mutex()
    private val flightMutex = Mutex()
    private val repoScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<LoadResult>>()

    @Volatile
    private var memoryCache: OlympiadsCacheStore? = null

    data class LoadResult(
        val snapshot: OlympiadsSnapshot?,
        val offlineFallback: Boolean = false,
        val errorMessage: String? = null
    )

    private fun key(ownerKey: String, accountId: String): String = "$ownerKey|$accountId"

    private suspend fun readCache(): OlympiadsCacheStore = fileMutex.withLock {
        memoryCache?.let { return@withLock it }
        val loaded = withContext(Dispatchers.IO) {
            if (!cacheFile.isFile) OlympiadsCacheStore()
            else runCatching { http.json.decodeFromString<OlympiadsCacheStore>(cacheFile.readText(Charsets.UTF_8)) }
                .getOrElse { OlympiadsCacheStore() }
        }
        memoryCache = loaded
        loaded
    }

    private suspend fun updateCache(transform: (OlympiadsCacheStore) -> OlympiadsCacheStore) = fileMutex.withLock {
        val current = memoryCache ?: withContext(Dispatchers.IO) {
            if (!cacheFile.isFile) OlympiadsCacheStore()
            else runCatching { http.json.decodeFromString<OlympiadsCacheStore>(cacheFile.readText(Charsets.UTF_8)) }
                .getOrElse { OlympiadsCacheStore() }
        }
        val next = transform(current)
        memoryCache = next
        withContext(Dispatchers.IO) {
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tmp.writeText(http.json.encodeToString(next), Charsets.UTF_8)
            if (!tmp.renameTo(cacheFile)) {
                runCatching { tmp.copyTo(cacheFile, overwrite = true) }
                runCatching { tmp.delete() }
            }
        }
    }

    suspend fun loadCached(ownerKey: String, accountId: String): OlympiadsSnapshot? =
        readCache().snapshotsByKey[key(ownerKey, accountId)]

    suspend fun load(
        ownerKey: String,
        account: DiaryAccountEntity,
        forceRefresh: Boolean = false
    ): LoadResult {
        val k = key(ownerKey, account.id)
        val cached = readCache().snapshotsByKey[k]
        if (!forceRefresh && cached != null && System.currentTimeMillis() - cached.fetchedAtMs < CACHE_TTL_MS) {
            return LoadResult(snapshot = cached)
        }
        val deferred = flightMutex.withLock {
            val existing = inFlight[k]?.takeIf { it.isActive }
            if (existing != null) existing else {
                val created = kotlinx.coroutines.CompletableDeferred<LoadResult>()
                inFlight[k] = created
                repoScope.async {
                    try {
                        val fresh = client.fetchOlympiads(ownerKey, account)
                        updateCache { prev -> prev.copy(snapshotsByKey = prev.snapshotsByKey + (k to fresh)) }
                        val res = LoadResult(snapshot = fresh)
                        created.complete(res)
                        res
                    } catch (e: CancellationException) {
                        created.cancel(e)
                        throw e
                    } catch (e: Exception) {
                        val msg = if (e.message?.contains("войти", ignoreCase = true) == true) {
                            "Сессия МЭШ истекла. Выполните вход заново."
                        } else if (e.message?.contains("много запросов", ignoreCase = true) == true) {
                            "Слишком много запросов к МЭШ. Повторите через минуту."
                        } else {
                            "Не удалось загрузить список олимпиад."
                        }
                        val fallback = LoadResult(
                            snapshot = cached,
                            offlineFallback = cached != null,
                            errorMessage = if (cached == null) msg else null
                        )
                        created.complete(fallback)
                        fallback
                    } finally {
                        inFlight.remove(k, created)
                    }
                }
                created
            }
        }
        return deferred.await()
    }

    suspend fun clearForAccount(ownerKey: String, accountId: String) {
        val k = key(ownerKey, accountId)
        updateCache { prev -> prev.copy(snapshotsByKey = prev.snapshotsByKey - k) }
    }

    suspend fun clearForOwner(ownerKey: String) {
        val prefix = "$ownerKey|"
        updateCache { prev -> prev.copy(snapshotsByKey = prev.snapshotsByKey.filterKeys { !it.startsWith(prefix) }) }
    }

    companion object {
        private const val CACHE_TTL_MS = 30 * 60_000L
    }
}
