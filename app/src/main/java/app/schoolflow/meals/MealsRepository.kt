package app.schoolflow.meals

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
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MealsRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val http: MeshAuthorizedHttp,
    private val client: MeshMealsClient
) {
    private val cacheFile = File(context.filesDir, "meals_cache_v2.json")
    private val menuCacheFile = File(context.filesDir, "meals_menu_cache_v1.json")
    private val fileMutex = Mutex()
    private val menuFileMutex = Mutex()
    private val flightMutex = Mutex()
    private val repoScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<LoadResult>>()
    private val inFlightMenus = ConcurrentHashMap<String, Deferred<MealsDayMenu>>()
    private val loadedOrderWeeksByKey = ConcurrentHashMap<String, MutableSet<String>>()

    @Volatile
    private var memoryCache: MealsCacheStore? = null

    @Volatile
    private var menuMemoryCache: MealsMenuCacheStore? = null

    data class LoadResult(
        val snapshot: MealsSnapshot?,
        val offlineFallback: Boolean = false,
        val errorKind: MealsErrorKind = MealsErrorKind.NONE,
        val errorMessage: String? = null
    )

    private fun key(ownerKey: String, accountId: String): String = "$ownerKey|$accountId"
    private fun menuKey(ownerKey: String, accountId: String, dateIso: String, kind: MealMenuKind): String =
        "$ownerKey|$accountId|$dateIso|${kind.name}"

    private suspend fun readCache(): MealsCacheStore = fileMutex.withLock {
        memoryCache?.let { return@withLock it }
        val loaded = withContext(Dispatchers.IO) {
            if (!cacheFile.isFile) MealsCacheStore()
            else runCatching { http.json.decodeFromString<MealsCacheStore>(cacheFile.readText(Charsets.UTF_8)) }
                .getOrElse { MealsCacheStore() }
        }
        memoryCache = loaded
        loaded
    }

    private suspend fun updateCache(transform: (MealsCacheStore) -> MealsCacheStore) = fileMutex.withLock {
        val current = memoryCache ?: withContext(Dispatchers.IO) {
            if (!cacheFile.isFile) MealsCacheStore()
            else runCatching { http.json.decodeFromString<MealsCacheStore>(cacheFile.readText(Charsets.UTF_8)) }
                .getOrElse { MealsCacheStore() }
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

    private suspend fun readMenuCache(): MealsMenuCacheStore = menuFileMutex.withLock {
        menuMemoryCache?.let { return@withLock it }
        val loaded = withContext(Dispatchers.IO) {
            if (!menuCacheFile.isFile) MealsMenuCacheStore()
            else runCatching { http.json.decodeFromString<MealsMenuCacheStore>(menuCacheFile.readText(Charsets.UTF_8)) }
                .getOrElse { MealsMenuCacheStore() }
        }
        menuMemoryCache = loaded
        loaded
    }

    private suspend fun updateMenuCache(transform: (MealsMenuCacheStore) -> MealsMenuCacheStore) = menuFileMutex.withLock {
        val current = menuMemoryCache ?: withContext(Dispatchers.IO) {
            if (!menuCacheFile.isFile) MealsMenuCacheStore()
            else runCatching { http.json.decodeFromString<MealsMenuCacheStore>(menuCacheFile.readText(Charsets.UTF_8)) }
                .getOrElse { MealsMenuCacheStore() }
        }
        val next = transform(current)
        menuMemoryCache = next
        withContext(Dispatchers.IO) {
            val tmp = File(menuCacheFile.parentFile, "${menuCacheFile.name}.tmp")
            tmp.writeText(http.json.encodeToString(next), Charsets.UTF_8)
            if (!tmp.renameTo(menuCacheFile)) {
                runCatching { tmp.copyTo(menuCacheFile, overwrite = true) }
                runCatching { tmp.delete() }
            }
        }
    }

    suspend fun loadCached(ownerKey: String, accountId: String): MealsSnapshot? =
        readCache().snapshotsByKey[key(ownerKey, accountId)]

    suspend fun loadCachedMenu(ownerKey: String, accountId: String, dateIso: String, kind: MealMenuKind): MealsDayMenu? =
        readMenuCache().menusByKey[menuKey(ownerKey, accountId, dateIso, kind)]

    suspend fun load(
        ownerKey: String,
        account: DiaryAccountEntity,
        forceRefresh: Boolean = false
    ): LoadResult {
        val k = key(ownerKey, account.id)
        val cached = readCache().snapshotsByKey[k]
        if (!forceRefresh && cached != null && System.currentTimeMillis() - cached.fetchedAtMs < CACHE_TTL_MS &&
            cached.balanceError == MealsErrorKind.NONE && cached.ordersError == MealsErrorKind.NONE
        ) {
            return LoadResult(snapshot = cached)
        }
        val deferred = flightMutex.withLock {
            val existing = inFlight[k]?.takeIf { it.isActive }
            if (existing != null) existing else {
                val created = kotlinx.coroutines.CompletableDeferred<LoadResult>()
                inFlight[k] = created
                repoScope.async {
                    try {
                        val fresh = client.fetchSnapshot(ownerKey, account)
                        val effectiveError = when {
                            fresh.balanceError == MealsErrorKind.SESSION_EXPIRED || fresh.ordersError == MealsErrorKind.SESSION_EXPIRED ->
                                MealsErrorKind.SESSION_EXPIRED
                            fresh.balanceError == MealsErrorKind.RATE_LIMITED || fresh.ordersError == MealsErrorKind.RATE_LIMITED ->
                                MealsErrorKind.RATE_LIMITED
                            fresh.balanceError == MealsErrorKind.NETWORK_ERROR && fresh.ordersError == MealsErrorKind.NETWORK_ERROR ->
                                MealsErrorKind.NETWORK_ERROR
                            else -> MealsErrorKind.NONE
                        }
                        val res = if (fresh.hasAnyData || effectiveError == MealsErrorKind.NONE) {
                            updateCache { prev -> prev.copy(snapshotsByKey = prev.snapshotsByKey + (k to fresh)) }
                            // Seed covered weeks only for the actual contiguous initial range.
                            val initFrom = runCatching { LocalDate.parse(fresh.loadedOrdersFromIso) }.getOrNull()
                            val initTo = runCatching { LocalDate.parse(fresh.loadedOrdersToIso) }.getOrNull()
                            if (initFrom != null && initTo != null) {
                                val weeks = loadedOrderWeeksByKey.computeIfAbsent(k) { java.util.Collections.synchronizedSet(mutableSetOf()) }
                                weeks.clear()
                                var d = initFrom.minusDays((initFrom.dayOfWeek.value - 1).toLong())
                                while (!d.isAfter(initTo)) {
                                    weeks.add(d.toString())
                                    d = d.plusDays(7)
                                }
                            }
                            LoadResult(
                                snapshot = fresh,
                                offlineFallback = false,
                                errorKind = effectiveError,
                                errorMessage = errorMessageFor(effectiveError).takeIf { effectiveError != MealsErrorKind.NONE && !fresh.hasAnyData }
                            )
                        } else {
                            LoadResult(
                                snapshot = cached,
                                offlineFallback = cached != null,
                                errorKind = effectiveError,
                                errorMessage = if (cached == null) errorMessageFor(effectiveError) else null
                            )
                        }
                        created.complete(res)
                        res
                    } catch (e: CancellationException) {
                        created.cancel(e)
                        throw e
                    } catch (e: Exception) {
                        val kind = if (e.message?.contains("войти", ignoreCase = true) == true) {
                            MealsErrorKind.SESSION_EXPIRED
                        } else {
                            MealsErrorKind.NETWORK_ERROR
                        }
                        val fallback = LoadResult(
                            snapshot = cached,
                            offlineFallback = cached != null,
                            errorKind = kind,
                            errorMessage = if (cached == null) errorMessageFor(kind) else null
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

    /**
     * Loads and caches orders covering `[from..to]` when the user switches to a week
     * outside the initially fetched 60-day range, merging them into the account snapshot.
     */
    suspend fun ensureOrdersForDate(
        ownerKey: String,
        account: DiaryAccountEntity,
        date: LocalDate
    ): MealsSnapshot? {
        val k = key(ownerKey, account.id)
        val cached = readCache().snapshotsByKey[k] ?: return null
        val weekStart = date.minusDays((date.dayOfWeek.value - 1).toLong())
        val weekEnd = weekStart.plusDays(6)
        val weekKey = weekStart.toString()
        val weeks = loadedOrderWeeksByKey.computeIfAbsent(k) { java.util.Collections.synchronizedSet(mutableSetOf()) }
        if (weekKey in weeks) return cached
        val loadedFrom = runCatching { LocalDate.parse(cached.loadedOrdersFromIso) }.getOrNull()
        val loadedTo = runCatching { LocalDate.parse(cached.loadedOrdersToIso) }.getOrNull()
        if (loadedFrom != null && loadedTo != null && !weekStart.isBefore(loadedFrom) && !weekEnd.isAfter(loadedTo)) {
            weeks.add(weekKey)
            return cached
        }
        val (extra, err) = try {
            client.fetchOrdersForRange(account, weekStart, weekEnd)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return cached
        }
        if (err != MealsErrorKind.NONE) return cached.copy(ordersError = err)
        weeks.add(weekKey)
        val merged = (cached.transactions + extra)
            .distinctBy { it.id }
            .sortedWith(compareByDescending<MealTransaction> { it.dateIso }.thenByDescending { it.timeLabel })
        // Keep [loadedOrdersFromIso..loadedOrdersToIso] contiguous: expand ONLY when adjacent/overlapping!
        val nextFrom = when {
            loadedFrom == null -> weekStart.toString()
            !weekStart.isBefore(loadedFrom) -> cached.loadedOrdersFromIso
            !weekEnd.plusDays(1).isBefore(loadedFrom) -> weekStart.toString()
            else -> cached.loadedOrdersFromIso
        }
        val nextTo = when {
            loadedTo == null -> weekEnd.toString()
            !weekEnd.isAfter(loadedTo) -> cached.loadedOrdersToIso
            !weekStart.minusDays(1).isAfter(loadedTo) -> weekEnd.toString()
            else -> cached.loadedOrdersToIso
        }
        val updated = cached.copy(transactions = merged, ordersError = MealsErrorKind.NONE, loadedOrdersFromIso = nextFrom, loadedOrdersToIso = nextTo)
        updateCache { prev -> prev.copy(snapshotsByKey = prev.snapshotsByKey + (k to updated)) }
        return updated
    }

    suspend fun loadDayMenu(
        ownerKey: String,
        account: DiaryAccountEntity,
        date: LocalDate,
        menuKind: MealMenuKind,
        isHoliday: Boolean = false,
        forceRefresh: Boolean = false
    ): MealsDayMenu {
        val dateIso = date.toString()
        val mk = menuKey(ownerKey, account.id, dateIso, menuKind)
        val cached = readMenuCache().menusByKey[mk]
        if (!forceRefresh && cached != null && System.currentTimeMillis() - cached.fetchedAtMs < MENU_CACHE_TTL_MS &&
            cached.status in setOf(MealsMenuStatus.LOADED, MealsMenuStatus.WEEKEND_OR_HOLIDAY, MealsMenuStatus.EMPTY, MealsMenuStatus.NO_PREFERENTIAL, MealsMenuStatus.PARTIAL)
        ) {
            return cached
        }
        val deferred = flightMutex.withLock {
            val existing = inFlightMenus[mk]?.takeIf { it.isActive }
            if (existing != null) existing else {
                val created = kotlinx.coroutines.CompletableDeferred<MealsDayMenu>()
                inFlightMenus[mk] = created
                repoScope.async {
                    try {
                        val fresh = client.fetchDayMenu(account, date, menuKind, isHoliday = isHoliday)
                        val isPersistable = fresh.status !in setOf(MealsMenuStatus.NETWORK_ERROR, MealsMenuStatus.RATE_LIMITED, MealsMenuStatus.SESSION_EXPIRED)
                        val out = if (isPersistable) {
                            updateMenuCache { prev ->
                                val trimmed = if (prev.menusByKey.size > 160) {
                                    prev.menusByKey.entries.sortedByDescending { it.value.fetchedAtMs }.take(120).associate { it.key to it.value }
                                } else prev.menusByKey
                                prev.copy(menusByKey = trimmed + (mk to fresh))
                            }
                            fresh
                        } else {
                            cached ?: fresh
                        }
                        created.complete(out)
                        out
                    } catch (e: CancellationException) {
                        created.cancel(e)
                        throw e
                    } catch (_: Exception) {
                        val fallback = cached ?: MealsDayMenu(
                            dateIso = dateIso,
                            menuKind = menuKind,
                            status = MealsMenuStatus.NETWORK_ERROR,
                            fetchedAtMs = System.currentTimeMillis(),
                            diagnosticMessage = "Не удалось загрузить меню столовой."
                        )
                        created.complete(fallback)
                        fallback
                    } finally {
                        inFlightMenus.remove(mk, created)
                    }
                }
                created
            }
        }
        return deferred.await()
    }

    suspend fun clearForAccount(ownerKey: String, accountId: String) {
        val prefix = "$ownerKey|$accountId"
        loadedOrderWeeksByKey.remove(prefix)
        updateCache { prev -> prev.copy(snapshotsByKey = prev.snapshotsByKey.filterKeys { it != prefix }) }
        updateMenuCache { prev -> prev.copy(menusByKey = prev.menusByKey.filterKeys { !it.startsWith("$prefix|") }) }
    }

    suspend fun clearForOwner(ownerKey: String) {
        val prefix = "$ownerKey|"
        loadedOrderWeeksByKey.keys.removeIf { it.startsWith(prefix) }
        updateCache { prev -> prev.copy(snapshotsByKey = prev.snapshotsByKey.filterKeys { !it.startsWith(prefix) }) }
        updateMenuCache { prev -> prev.copy(menusByKey = prev.menusByKey.filterKeys { !it.startsWith(prefix) }) }
    }

    private fun errorMessageFor(kind: MealsErrorKind): String = when (kind) {
        MealsErrorKind.SESSION_EXPIRED -> "Сессия МЭШ истекла. Выполните вход заново."
        MealsErrorKind.RATE_LIMITED -> "Слишком много запросов к МЭШ. Повторите через минуту."
        MealsErrorKind.NO_PROFILE -> "Профиль учащегося МЭШ не найден."
        MealsErrorKind.NETWORK_ERROR, MealsErrorKind.NONE -> "Не удалось загрузить данные о питании."
    }

    companion object {
        private const val CACHE_TTL_MS = 15 * 60_000L
        private const val MENU_CACHE_TTL_MS = 30 * 60_000L
    }
}
