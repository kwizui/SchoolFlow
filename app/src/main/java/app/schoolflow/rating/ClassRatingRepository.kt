package app.schoolflow.rating

import android.content.Context
import app.schoolflow.ai.AiPreferences
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.auth.CloudSessionManager
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.DiaryOAuthManager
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.net.URLEncoder
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local-cached, single-flight class rating repository combining:
 * 1. Authorized МЭШ class ranking (`api/ej/rating/v1/`) — cached locally for offline use & TTL reuse.
 * 2. On-demand local МЭШ identity correlation for the Named tab (adapted from MESH Expressive):
 *    uses the caller's own authorized МЭШ session against `gamification/v1` + `persondata/v1`,
 *    caches confirmed/high names strictly locally under hashed `anon:<hex>` slot IDs, and NEVER
 *    uploads classmate data or raw GUIDs to the SchoolFlow backend.
 * 3. Voluntary opt-in SchoolFlow named class rating (`/v1/class-rating`) — strictly default OFF,
 *    never uploads classmate data, and lets opted-in classmates share names across accounts.
 */
@Singleton
class ClassRatingRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val meshClient: MeshRatingClient,
    private val cloudSession: CloudSessionManager,
    private val aiPreferences: AiPreferences,
    oauthManager: DiaryOAuthManager
) {
    init {
        meshClient.oauthManager = oauthManager
    }
    private val cacheFile = File(context.filesDir, "class_rating_cache_v1.json")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
    private val fileMutex = Mutex()
    private val inFlightMutex = Mutex()
    private val repoScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<LoadResult>>()
    private val namedInFlight = ConcurrentHashMap<String, Deferred<NamedResolutionResult>>()
    private val profileMetaCache = ConcurrentHashMap<String, Pair<Long, MeshRatingClient.ProfileMeta>>()
    private val rosterCache = ConcurrentHashMap<String, Pair<Long, List<ClassRosterEntry>>>()
    private val negativeLookupCache = ConcurrentHashMap<String, Long>()
    private val selfGamifIdsCache = ConcurrentHashMap<String, Pair<Long, Pair<Long, String>>>()

    @Volatile
    private var memoryCache: ClassRatingCachePayload? = null

    data class LoadResult(
        val snapshot: ClassRatingSnapshot?,
        val subjects: List<ClassRatingSubjectOption>,
        val optIn: ClassRatingOptInState,
        val optInEntries: List<OptInRatingEntry>,
        val resolvedIdentities: Map<String, ResolvedClassmateIdentity> = emptyMap(),
        val hiddenState: ClassRatingHiddenState = ClassRatingHiddenState(),
        val hiddenSlotHashes: Set<String> = emptySet(),
        val revealedHiddenSlotHashes: Set<String> = emptySet(),
        val hiddenSlotIds: Set<String> = emptySet(),
        val revealedHiddenSlotIds: Set<String> = emptySet(),
        val offlineFallback: Boolean = false,
        val errorMessage: String? = null,
        val myDisplayName: String = "",
        val myAvatarUrl: String = ""
    )

    data class NamedResolutionResult(
        val identitiesBySlot: Map<String, ResolvedClassmateIdentity>,
        val stats: NamedRatingStats,
        val hiddenState: ClassRatingHiddenState = ClassRatingHiddenState(),
        val hiddenSlotIds: Set<String> = emptySet(),
        val revealedHiddenSlotIds: Set<String> = emptySet(),
        val refreshedSnapshot: ClassRatingSnapshot? = null,
        val errorMessage: String? = null
    )

    companion object {
        const val CACHE_TTL_MS = 30 * 60_000L
        private const val PROFILE_META_TTL_MS = 60 * 60_000L
        private const val ROSTER_TTL_MS = 30 * 60_000L
        private const val NEGATIVE_LOOKUP_TTL_MS = 15 * 60_000L
    }

    private fun snapshotKey(owner: String, accountId: String, subjectId: Long?, period: RatingPeriodMode): String =
        "$owner|$accountId|${subjectId?.takeIf { it > 0L } ?: "all"}|${period.wireKey}"

    private fun optInKey(scopeHash: String, subjectId: Long?, period: RatingPeriodMode): String =
        "$scopeHash|${subjectId?.takeIf { it > 0L } ?: "all"}|${period.wireKey}"

    private suspend fun readCache(): ClassRatingCachePayload = fileMutex.withLock {
        memoryCache?.let { return@withLock it }
        val loaded = withContext(Dispatchers.IO) {
            if (!cacheFile.isFile) ClassRatingCachePayload()
            else runCatching { json.decodeFromString<ClassRatingCachePayload>(cacheFile.readText(Charsets.UTF_8)) }
                .getOrElse { ClassRatingCachePayload() }
        }
        memoryCache = loaded
        loaded
    }

    private suspend fun updateCache(transform: (ClassRatingCachePayload) -> ClassRatingCachePayload): ClassRatingCachePayload =
        fileMutex.withLock {
            val base = memoryCache ?: withContext(Dispatchers.IO) {
                if (!cacheFile.isFile) ClassRatingCachePayload()
                else runCatching { json.decodeFromString<ClassRatingCachePayload>(cacheFile.readText(Charsets.UTF_8)) }
                    .getOrElse { ClassRatingCachePayload() }
            }
            val next = transform(base)
            memoryCache = next
            withContext(Dispatchers.IO) {
                cacheFile.parentFile?.mkdirs()
                val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
                tmp.writeText(json.encodeToString(next), Charsets.UTF_8)
                if (!tmp.renameTo(cacheFile)) {
                    cacheFile.writeText(json.encodeToString(next), Charsets.UTF_8)
                    tmp.delete()
                }
            }
            next
        }

    suspend fun loadCachedOnly(
        ownerKey: String,
        accountId: String,
        subjectId: Long?,
        period: RatingPeriodMode
    ): LoadResult {
        val cache = readCache()
        val snap = cache.snapshots[snapshotKey(ownerKey, accountId, subjectId, period)]
        val subjects = cache.subjectsByAccount[accountId].orEmpty()
        val optIn = cache.optInByOwner[ownerKey] ?: ClassRatingOptInState()
        val scope = snap?.classScopeHash ?: cache.classScopeByAccount[accountId].orEmpty()
        val entries = if (scope.isNotBlank()) cache.optInEntriesByKey[optInKey(scope, subjectId, period)].orEmpty() else emptyList()
        val resolved = if (scope.isNotBlank()) cache.resolvedIdentitiesByScope[scope].orEmpty() else emptyMap()
        val hiddenState = cache.myHiddenByOwner[ownerKey] ?: ClassRatingHiddenState()
        val hiddenHashes = if (scope.isNotBlank()) cache.hiddenSlotHashesByScope[scope].orEmpty() else emptySet()
        val revealedHashes = if (scope.isNotBlank()) cache.developerRevealedSlotHashesByScope[scope].orEmpty() else emptySet()
        val slotGuids = meshClient.getTransientGuids(accountId, snap?.subjectKey ?: "all")
        val hiddenIds = computeHiddenSlotIds(scope, hiddenHashes, slotGuids)
        val revealedIds = computeHiddenSlotIds(scope, revealedHashes, slotGuids)
        return LoadResult(
            snapshot = snap,
            subjects = subjects,
            optIn = optIn,
            optInEntries = entries,
            resolvedIdentities = resolved,
            hiddenState = hiddenState,
            hiddenSlotHashes = hiddenHashes,
            revealedHiddenSlotHashes = revealedHashes,
            hiddenSlotIds = hiddenIds,
            revealedHiddenSlotIds = revealedIds
        )
    }

    private fun computeHiddenSlotIds(
        classScopeHash: String,
        hiddenHashes: Set<String>,
        slotGuids: Map<String, String>
    ): Set<String> {
        if (classScopeHash.isBlank() || hiddenHashes.isEmpty() || slotGuids.isEmpty()) return emptySet()
        return slotGuids.entries
            .filter { (_, guid) -> guid.isNotBlank() && hiddenSlotHash(classScopeHash, guid) in hiddenHashes }
            .map { it.key }
            .toSet()
    }

    suspend fun loadCachedIdentities(classScopeHash: String): Map<String, ResolvedClassmateIdentity> {
        if (classScopeHash.isBlank()) return emptyMap()
        return readCache().resolvedIdentitiesByScope[classScopeHash].orEmpty()
    }

    /**
     * Resolves classmate names locally for the Named tab using the MESH Expressive multi-stage
     * pipeline (`gamification/v1` roster + profiles -> `persondata/v1` fallback -> deterministic
     * 1-to-1 correlation). Cached strictly under hashed `anon:<hex>` slot IDs.
     */
    suspend fun resolveNamedRating(
        ownerKey: String,
        account: DiaryAccountEntity,
        snapshot: ClassRatingSnapshot,
        myDisplayName: String = "",
        forceRefresh: Boolean = false,
        today: LocalDate = LocalDate.now()
    ): NamedResolutionResult {
        val flightKey = "${account.id}|${snapshot.classScopeHash}|${snapshot.subjectKey}|${if (forceRefresh) "f" else "c"}"
        lateinit var deferred: Deferred<NamedResolutionResult>
        deferred = inFlightMutex.withLock {
            val existing = namedInFlight[flightKey]?.takeIf { it.isActive }
            if (existing != null) existing else {
                val created = kotlinx.coroutines.CompletableDeferred<NamedResolutionResult>()
                namedInFlight[flightKey] = created
                repoScope.async {
                    try {
                        val res = performNamedResolution(ownerKey, account, snapshot, myDisplayName, forceRefresh, today)
                        created.complete(res)
                        res
                    } catch (t: Throwable) {
                        created.completeExceptionally(t)
                        throw t
                    } finally {
                        namedInFlight.remove(flightKey, created)
                    }
                }
                created
            }
        }
        return deferred.await()
    }

    private suspend fun performNamedResolution(
        ownerKey: String,
        account: DiaryAccountEntity,
        snapshot: ClassRatingSnapshot,
        myDisplayName: String,
        forceRefresh: Boolean,
        today: LocalDate
    ): NamedResolutionResult {
        val now = System.currentTimeMillis()
        val scope = snapshot.classScopeHash
        var activeSnapshot = snapshot
        var effectiveMyName = myDisplayName.ifBlank { account.displayName }

        if (forceRefresh) {
            negativeLookupCache.keys.removeIf { it.startsWith("$scope|") }
            rosterCache.remove(scope)
        }

        val cacheSnap = readCache()
        val cachedIdentities = cacheSnap.resolvedIdentitiesByScope[scope].orEmpty()
        var hiddenHashes = cacheSnap.hiddenSlotHashesByScope[scope].orEmpty()
        var revealedHashes = cacheSnap.developerRevealedSlotHashesByScope[scope].orEmpty()
        var myHidden = cacheSnap.myHiddenByOwner[ownerKey] ?: ClassRatingHiddenState()

        if (aiPreferences.snapshot().account.signedIn && scope.length >= 32) {
            val encScope = URLEncoder.encode(scope, Charsets.UTF_8.name())
            when (val hRes = cloudSession.authorizedJsonRequest("GET", "/v1/class-rating/hidden?classScopeHash=$encScope")) {
                is CloudApiResult.Success -> {
                    val parsed = parseHiddenResponse(hRes.data)
                    hiddenHashes = parsed.hiddenHashes
                    revealedHashes = parsed.revealedHashes
                    myHidden = parsed.state
                    updateCache { prev ->
                        prev.copy(
                            hiddenSlotHashesByScope = prev.hiddenSlotHashesByScope + (scope to hiddenHashes),
                            developerRevealedSlotHashesByScope = prev.developerRevealedSlotHashesByScope + (scope to revealedHashes),
                            myHiddenByOwner = prev.myHiddenByOwner + (ownerKey to myHidden)
                        )
                    }
                }
                is CloudApiResult.Error -> Unit
            }
        }

        val freshCached = cachedIdentities.filterValues { entry ->
            entry.confidence in setOf(IdentityConfidence.CONFIRMED, IdentityConfidence.HIGH) &&
                ClassmateIdentityCorrelator.isRealName(entry.displayName) &&
                (entry.resolvedAtMs <= 0L || (now - entry.resolvedAtMs) < ClassmateIdentityCorrelator.IDENTITY_CACHE_TTL_MS)
        }

        val otherMembers = activeSnapshot.members.filter { !it.isCurrentUser }
        if (otherMembers.isEmpty()) {
            val corr = ClassmateIdentityCorrelator.correlate(
                members = activeSnapshot.members,
                lookupResults = emptyMap(),
                cachedIdentities = freshCached,
                myDisplayName = effectiveMyName,
                nowMs = now
            )
            return NamedResolutionResult(
                identitiesBySlot = corr.identitiesBySlot,
                stats = corr.stats,
                hiddenState = myHidden,
                hiddenSlotIds = emptySet()
            )
        }

        // If forceRefresh or no valid cached entries exist for some classmates, ensure transient GUIDs exist.
        var slotGuids = meshClient.getTransientGuids(account.id, activeSnapshot.subjectKey)
        var hiddenSlotIds = computeHiddenSlotIds(scope, hiddenHashes, slotGuids)
        var revealedHiddenSlotIds = computeHiddenSlotIds(scope, revealedHashes, slotGuids)
        val slotsMissingFromCache = otherMembers.filter {
            it.anonymousSlotId !in hiddenSlotIds && (forceRefresh || it.anonymousSlotId !in freshCached)
        }
        if (!forceRefresh && slotsMissingFromCache.isEmpty() && ((hiddenHashes.isEmpty() && revealedHashes.isEmpty()) || slotGuids.isNotEmpty())) {
            val safeCache = freshCached.filterKeys { it !in hiddenSlotIds }
            val corr = ClassmateIdentityCorrelator.correlate(
                members = activeSnapshot.members,
                lookupResults = emptyMap(),
                cachedIdentities = safeCache,
                roster = rosterCache[scope]?.second.orEmpty(),
                myDisplayName = effectiveMyName,
                allowBijectionElimination = false,
                hiddenSlotIds = hiddenSlotIds,
                nowMs = now
            )
            return NamedResolutionResult(
                identitiesBySlot = corr.identitiesBySlot,
                stats = corr.stats,
                hiddenState = myHidden,
                hiddenSlotIds = hiddenSlotIds,
                revealedHiddenSlotIds = revealedHiddenSlotIds
            )
        }
        var refreshedSnapshot: ClassRatingSnapshot? = null

        val meta = try {
            profileMetaCache[account.id]?.takeIf { !forceRefresh && now - it.first < PROFILE_META_TTL_MS }?.second
                ?: meshClient.fetchProfileMeta(account).also {
                    profileMetaCache[account.id] = now to it
                }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val corr = ClassmateIdentityCorrelator.correlate(
                members = activeSnapshot.members,
                lookupResults = emptyMap(),
                cachedIdentities = freshCached,
                myDisplayName = effectiveMyName,
                statusNote = "Нет связи с МЭШ — показаны сохранённые имена.",
                nowMs = now
            )
            return NamedResolutionResult(
                identitiesBySlot = corr.identitiesBySlot,
                stats = corr.stats,
                errorMessage = if (corr.stats.resolvedCount <= 1) "Не удалось обновить имена из МЭШ." else null
            )
        }

        effectiveMyName = meta.myDisplayName.ifBlank { effectiveMyName }

        if (slotsMissingFromCache.isNotEmpty() && slotGuids.isEmpty()) {
            // Cold app start with cached snapshot: refresh rank/class once to repopulate in-memory GUIDs.
            val subjectId = activeSnapshot.subjectKey.toLongOrNull()?.takeIf { it > 0L }
            val refreshed = try {
                meshClient.fetchRating(
                    ownerKey = ownerKey,
                    account = account,
                    subjectId = subjectId,
                    periodMode = activeSnapshot.periodMode,
                    today = today,
                    cachedMeta = meta
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (refreshed != null) {
                activeSnapshot = refreshed.snapshot
                refreshedSnapshot = refreshed.snapshot
                slotGuids = meshClient.getTransientGuids(account.id, activeSnapshot.subjectKey)
                val sKey = snapshotKey(ownerKey, account.id, subjectId, activeSnapshot.periodMode)
                updateCache { prev ->
                    prev.copy(
                        snapshots = prev.snapshots + (sKey to refreshed.snapshot),
                        subjectsByAccount = if (refreshed.subjects.isNotEmpty()) prev.subjectsByAccount + (account.id to refreshed.subjects) else prev.subjectsByAccount,
                        classScopeByAccount = prev.classScopeByAccount + (account.id to refreshed.snapshot.classScopeHash)
                    )
                }
            }
        }

        val currentOthers = activeSnapshot.members.filter { !it.isCurrentUser }
        hiddenSlotIds = computeHiddenSlotIds(scope, hiddenHashes, slotGuids)
        revealedHiddenSlotIds = computeHiddenSlotIds(scope, revealedHashes, slotGuids)
        val needLookupSlots = currentOthers
            .filter { m ->
                if (m.anonymousSlotId in hiddenSlotIds) return@filter false
                if (m.anonymousSlotId !in slotGuids) return@filter false
                if (!forceRefresh && m.anonymousSlotId in freshCached) return@filter false
                val negTs = negativeLookupCache["$scope|${m.anonymousSlotId}"]
                forceRefresh || negTs == null || (now - negTs) >= NEGATIVE_LOOKUP_TTL_MS
            }
            .map { it.anonymousSlotId }

        // Fetch merged class roster (cached in memory 30 min per classScopeHash).
        var gamificationAvailable = true
        var personDataAvailable = true
        var rateLimited = false
        val notes = mutableListOf<String>()

        val selfIds = if (!rateLimited) {
            selfGamifIdsCache[account.id]?.takeIf { !forceRefresh && now - it.first < ROSTER_TTL_MS }?.second
                ?: try {
                    meshClient.fetchSelfGamificationIds(account, meta).also {
                        if (it.first > 0L || it.second.isNotBlank()) {
                            selfGamifIdsCache[account.id] = now to it
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    0L to ""
                }
        } else {
            0L to ""
        }

        val cachedRoster = rosterCache[scope]?.takeIf { !forceRefresh && now - it.first < ROSTER_TTL_MS }?.second
        val expectedSize = if (activeSnapshot.subjectKey == "all") activeSnapshot.members.size else 0
        val roster: List<ClassRosterEntry> = if (cachedRoster != null && (expectedSize <= 0 || cachedRoster.size >= expectedSize)) {
            cachedRoster
        } else {
            val rosterRes = meshClient.fetchClassRoster(
                account = account,
                meta = meta,
                today = today,
                expectedClassSize = expectedSize,
                myGamificationProfileId = selfIds.first
            )
            if (rosterRes.resolvedClassUid.isNotBlank() && meta.classUid.isBlank()) {
                profileMetaCache[account.id] = now to meta.copy(classUid = rosterRes.resolvedClassUid)
            }
            gamificationAvailable = rosterRes.gamificationAvailable
            rateLimited = rateLimited || rosterRes.rateLimited
            rosterRes.statusNote?.let { notes += it }
            val merged = if (cachedRoster != null) {
                ClassmateIdentityCorrelator.mergeRoster(cachedRoster, rosterRes.entries)
            } else {
                rosterRes.entries
            }
            if (merged.isNotEmpty() || !rosterRes.gamificationAvailable) {
                rosterCache[scope] = now to merged
            }
            merged
        }

        val lookupRes = if (needLookupSlots.isNotEmpty() && !rateLimited) {
            meshClient.resolveClassmateLookups(
                account = account,
                meta = meta,
                slotGuids = slotGuids,
                targetSlots = needLookupSlots,
                roster = roster,
                skipGamification = !gamificationAvailable,
                skipPersonData = false,
                skipSlotIds = hiddenSlotIds
            )
        } else {
            MeshRatingClient.LookupBatchResult(
                outcomes = emptyMap(),
                failedSlots = emptySet(),
                gamificationAvailable = gamificationAvailable,
                personDataAvailable = true,
                rateLimited = rateLimited
            )
        }

        gamificationAvailable = lookupRes.gamificationAvailable && gamificationAvailable
        personDataAvailable = lookupRes.personDataAvailable
        rateLimited = rateLimited || lookupRes.rateLimited
        lookupRes.statusNote?.let { if (it !in notes) notes += it }

        if (!rateLimited) {
            lookupRes.failedSlots.forEach { slotId ->
                negativeLookupCache["$scope|$slotId"] = now
            }
            lookupRes.outcomes.keys.forEach { slotId ->
                negativeLookupCache.remove("$scope|$slotId")
            }
        }

        val corr = ClassmateIdentityCorrelator.correlate(
            members = activeSnapshot.members,
            lookupResults = lookupRes.outcomes,
            cachedIdentities = freshCached.filterKeys { it !in hiddenSlotIds },
            roster = roster,
            myDisplayName = effectiveMyName,
            myProfileId = selfIds.first,
            myGamificationId = selfIds.second,
            allowBijectionElimination = (activeSnapshot.subjectKey == "all"),
            hiddenSlotIds = hiddenSlotIds,
            gamificationAvailable = gamificationAvailable,
            personDataAvailable = personDataAvailable,
            rateLimited = rateLimited,
            statusNote = notes.firstOrNull(),
            nowMs = now
        )

        // Persist ONLY CONFIRMED & HIGH non-hidden entries; evict any previously cached hidden slots.
        val toPersist = corr.identitiesBySlot.filterValues { entry ->
            entry.source != IdentitySource.SELF &&
                entry.source != IdentitySource.HIDDEN &&
                entry.source != IdentitySource.UNRESOLVED &&
                entry.confidence in setOf(IdentityConfidence.CONFIRMED, IdentityConfidence.HIGH) &&
                ClassmateIdentityCorrelator.isRealName(entry.displayName)
        }
        if (toPersist.isNotEmpty() || hiddenSlotIds.isNotEmpty()) {
            updateCache { prev ->
                val mergedScope = (prev.resolvedIdentitiesByScope[scope].orEmpty() - hiddenSlotIds) + toPersist
                prev.copy(resolvedIdentitiesByScope = prev.resolvedIdentitiesByScope + (scope to mergedScope))
            }
        }

        return NamedResolutionResult(
            identitiesBySlot = corr.identitiesBySlot,
            stats = corr.stats,
            hiddenState = myHidden,
            hiddenSlotIds = hiddenSlotIds,
            revealedHiddenSlotIds = revealedHiddenSlotIds,
            refreshedSnapshot = refreshedSnapshot
        )
    }

    suspend fun loadRating(
        ownerKey: String,
        account: DiaryAccountEntity,
        subjectId: Long?,
        period: RatingPeriodMode,
        forceRefresh: Boolean = false,
        today: LocalDate = LocalDate.now()
    ): LoadResult {
        val key = snapshotKey(ownerKey, account.id, subjectId, period)
        val cached = loadCachedOnly(ownerKey, account.id, subjectId, period)
        val now = System.currentTimeMillis()
        if (!forceRefresh && cached.snapshot != null && (now - cached.snapshot.fetchedAtMs) < CACHE_TTL_MS) {
            return cached
        }

        // Single-flight deduplication on repoScope so cancelling one screen never aborts another caller.
        val deferred = inFlightMutex.withLock {
            val existing = inFlight[key]?.takeIf { it.isActive }
            if (existing != null) existing else {
                val created = kotlinx.coroutines.CompletableDeferred<LoadResult>()
                inFlight[key] = created
                repoScope.async {
                    try {
                        val res = performFetch(ownerKey, account, subjectId, period, today, cached)
                        created.complete(res)
                        res
                    } catch (t: Throwable) {
                        created.completeExceptionally(t)
                        throw t
                    } finally {
                        inFlight.remove(key, created)
                    }
                }
                created
            }
        }
        return deferred.await()
    }

    private suspend fun performFetch(
        ownerKey: String,
        account: DiaryAccountEntity,
        subjectId: Long?,
        period: RatingPeriodMode,
        today: LocalDate,
        fallback: LoadResult
    ): LoadResult {
        val now = System.currentTimeMillis()
        val meta = profileMetaCache[account.id]?.takeIf { now - it.first < PROFILE_META_TTL_MS }?.second
            ?: runCatching { meshClient.fetchProfileMeta(account) }.getOrNull()?.also {
                profileMetaCache[account.id] = now to it
            }

        val remote = try {
            meshClient.fetchRating(
                ownerKey = ownerKey,
                account = account,
                subjectId = subjectId,
                periodMode = period,
                today = today,
                cachedMeta = meta,
                knownSubjects = fallback.subjects
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val optInFallback = fallback.optIn
            return fallback.copy(
                offlineFallback = fallback.snapshot != null,
                errorMessage = if (fallback.snapshot == null) {
                    "Не удалось загрузить рейтинг МЭШ. Проверьте подключение."
                } else null,
                optIn = optInFallback
            )
        }

        val scopeHash = remote.snapshot.classScopeHash
        var nextOptIn = fallback.optIn
        var nextEntries = fallback.optInEntries
        var nextHiddenState = fallback.hiddenState
        var nextHiddenHashes = fallback.hiddenSlotHashes
        var nextRevealedHashes = fallback.revealedHiddenSlotHashes

        if (aiPreferences.snapshot().account.signedIn && scopeHash.length >= 32) {
            val sKey = subjectId?.takeIf { it > 0L }?.toString() ?: "all"
            val encScope = URLEncoder.encode(scopeHash, Charsets.UTF_8.name())
            val encSubj = URLEncoder.encode(sKey, Charsets.UTF_8.name())
            val encPeriod = URLEncoder.encode(period.wireKey, Charsets.UTF_8.name())
            when (val res = cloudSession.authorizedJsonRequest("GET", "/v1/class-rating?classScopeHash=$encScope&subjectKey=$encSubj&periodKey=$encPeriod")) {
                is CloudApiResult.Success -> {
                    val parsed = parseOptInResponse(res.data)
                    nextOptIn = parsed.first
                    nextEntries = parsed.second
                }
                is CloudApiResult.Error -> Unit
            }
            when (val hRes = cloudSession.authorizedJsonRequest("GET", "/v1/class-rating/hidden?classScopeHash=$encScope")) {
                is CloudApiResult.Success -> {
                    val parsed = parseHiddenResponse(hRes.data)
                    nextHiddenHashes = parsed.hiddenHashes
                    nextRevealedHashes = parsed.revealedHashes
                    nextHiddenState = parsed.state
                }
                is CloudApiResult.Error -> Unit
            }
        }

        val sCacheKey = snapshotKey(ownerKey, account.id, subjectId, period)
        val eCacheKey = optInKey(scopeHash, subjectId, period)
        val transientGuids = meshClient.getTransientGuids(account.id, remote.snapshot.subjectKey)
        val hiddenIds = computeHiddenSlotIds(scopeHash, nextHiddenHashes, transientGuids)
        val revealedIds = computeHiddenSlotIds(scopeHash, nextRevealedHashes, transientGuids)
        updateCache { prev ->
            prev.copy(
                snapshots = prev.snapshots + (sCacheKey to remote.snapshot),
                subjectsByAccount = if (remote.subjects.isNotEmpty()) prev.subjectsByAccount + (account.id to remote.subjects) else prev.subjectsByAccount,
                classScopeByAccount = prev.classScopeByAccount + (account.id to scopeHash),
                optInByOwner = prev.optInByOwner + (ownerKey to nextOptIn),
                optInEntriesByKey = prev.optInEntriesByKey + (eCacheKey to nextEntries),
                hiddenSlotHashesByScope = prev.hiddenSlotHashesByScope + (scopeHash to nextHiddenHashes),
                developerRevealedSlotHashesByScope = prev.developerRevealedSlotHashesByScope + (scopeHash to nextRevealedHashes),
                myHiddenByOwner = prev.myHiddenByOwner + (ownerKey to nextHiddenState),
                resolvedIdentitiesByScope = if (hiddenIds.isNotEmpty()) {
                    val cleaned = prev.resolvedIdentitiesByScope[scopeHash].orEmpty() - hiddenIds
                    prev.resolvedIdentitiesByScope + (scopeHash to cleaned)
                } else prev.resolvedIdentitiesByScope
            )
        }

        return LoadResult(
            snapshot = remote.snapshot,
            subjects = remote.subjects.ifEmpty { fallback.subjects },
            optIn = nextOptIn,
            optInEntries = nextEntries,
            resolvedIdentities = readCache().resolvedIdentitiesByScope[scopeHash].orEmpty() - hiddenIds,
            hiddenState = nextHiddenState,
            hiddenSlotHashes = nextHiddenHashes,
            revealedHiddenSlotHashes = nextRevealedHashes,
            hiddenSlotIds = hiddenIds,
            revealedHiddenSlotIds = revealedIds,
            offlineFallback = false,
            errorMessage = null,
            myDisplayName = remote.myDisplayName,
            myAvatarUrl = remote.myAvatarUrl
        )
    }

    suspend fun enableOptIn(
        ownerKey: String,
        accountId: String,
        snapshot: ClassRatingSnapshot,
        displayName: String,
        avatarUrl: String = ""
    ): Result<Pair<ClassRatingOptInState, List<OptInRatingEntry>>> {
        if (!aiPreferences.snapshot().account.signedIn) {
            return Result.failure(IllegalStateException("Войдите в аккаунт SchoolFlow, чтобы настроить видимость в рейтинге."))
        }
        val cleanName = displayName.trim().take(80)
        if (cleanName.isBlank()) {
            return Result.failure(IllegalArgumentException("Укажите имя для отображения."))
        }
        val safeAvatar = avatarUrl.trim().takeIf { it.startsWith("https://", ignoreCase = true) }.orEmpty()
        val body = buildJsonObject {
            put("classScopeHash", snapshot.classScopeHash)
            put("subjectKey", snapshot.subjectKey)
            put("periodKey", snapshot.periodMode.wireKey)
            put("displayName", cleanName)
            put("avatarUrl", safeAvatar)
            put("rankPlace", snapshot.myRankPlace)
            put("averageMark", snapshot.myAverageMark)
            put("rankStatus", snapshot.myTrend.name.lowercase())
        }
        return when (val res = cloudSession.authorizedJsonRequest("PUT", "/v1/class-rating/entry", body)) {
            is CloudApiResult.Error -> Result.failure(IllegalStateException(res.message))
            is CloudApiResult.Success -> {
                val parsed = parseOptInResponse(res.data)
                val eKey = "${snapshot.classScopeHash}|${snapshot.subjectKey}|${snapshot.periodMode.wireKey}"
                updateCache { prev ->
                    prev.copy(
                        optInByOwner = prev.optInByOwner + (ownerKey to parsed.first),
                        optInEntriesByKey = prev.optInEntriesByKey + (eKey to parsed.second),
                        classScopeByAccount = prev.classScopeByAccount + (accountId to snapshot.classScopeHash)
                    )
                }
                Result.success(parsed)
            }
        }
    }

    suspend fun disableOptIn(ownerKey: String): Result<ClassRatingOptInState> {
        if (!aiPreferences.snapshot().account.signedIn) {
            return Result.failure(IllegalStateException("Войдите в аккаунт SchoolFlow."))
        }
        return when (val res = cloudSession.authorizedJsonRequest("DELETE", "/v1/class-rating/entry")) {
            is CloudApiResult.Error -> Result.failure(IllegalStateException(res.message))
            is CloudApiResult.Success -> {
                val off = ClassRatingOptInState(enabled = false)
                updateCache { prev ->
                    val ownerScopes = prev.snapshots.values
                        .filter { it.ownerKey == ownerKey }
                        .map { it.classScopeHash }
                        .toSet()
                    prev.copy(
                        optInByOwner = prev.optInByOwner + (ownerKey to off),
                        optInEntriesByKey = prev.optInEntriesByKey.filterKeys { k ->
                            ownerScopes.none { scope -> scope.isNotBlank() && k.startsWith("$scope|") }
                        }
                    )
                }
                Result.success(off)
            }
        }
    }

    suspend fun setHiddenSelf(
        ownerKey: String,
        account: DiaryAccountEntity,
        classScopeHash: String,
        hidden: Boolean
    ): Result<Pair<ClassRatingHiddenState, Set<String>>> {
        if (!aiPreferences.snapshot().account.signedIn) {
            return Result.failure(IllegalStateException("Войдите в аккаунт SchoolFlow."))
        }
        val meta = runCatching {
            profileMetaCache[account.id]?.second ?: meshClient.fetchProfileMeta(account).also {
                profileMetaCache[account.id] = System.currentTimeMillis() to it
            }
        }.getOrElse {
            return Result.failure(IllegalStateException("Не удалось определить профиль МЭШ."))
        }
        if (hidden && meta.personGuid.isBlank()) {
            return Result.failure(IllegalStateException("Не удалось определить идентификатор профиля МЭШ."))
        }
        val body = buildJsonObject {
            put("classScopeHash", classScopeHash)
            put("hidden", hidden)
            if (hidden) {
                put("hiddenSlotHash", hiddenSlotHash(classScopeHash, meta.personGuid))
            }
        }
        return when (val res = cloudSession.authorizedJsonRequest("PUT", "/v1/class-rating/hide", body)) {
            is CloudApiResult.Error -> Result.failure(IllegalStateException(res.message))
            is CloudApiResult.Success -> {
                val parsed = parseHiddenResponse(res.data)
                updateCache { prev ->
                    prev.copy(
                        hiddenSlotHashesByScope = prev.hiddenSlotHashesByScope + (classScopeHash to parsed.hiddenHashes),
                        developerRevealedSlotHashesByScope = prev.developerRevealedSlotHashesByScope + (classScopeHash to parsed.revealedHashes),
                        myHiddenByOwner = prev.myHiddenByOwner + (ownerKey to parsed.state),
                        optInByOwner = if (hidden) prev.optInByOwner + (ownerKey to ClassRatingOptInState(enabled = false)) else prev.optInByOwner
                    )
                }
                Result.success(parsed.state to parsed.hiddenHashes)
            }
        }
    }

    private data class HiddenSlotsPayload(
        val hiddenHashes: Set<String>,
        val revealedHashes: Set<String>,
        val state: ClassRatingHiddenState
    )

    private fun parseHiddenResponse(obj: JsonObject): HiddenSlotsPayload {
        val arr = obj["hiddenSlotHashes"] as? JsonArray
        val hashes = arr.orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
            .filter { it.length == 64 }
            .toSet()
        val revArr = obj["developerRevealedSlotHashes"] as? JsonArray
        val revealed = revArr.orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
            .filter { it.length == 64 }
            .toSet()
        val mineObj = obj["myHidden"] as? JsonObject
        val state = ClassRatingHiddenState(
            enabled = (mineObj?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true,
            canHide = (mineObj?.get("canHide") as? JsonPrimitive)?.booleanOrNull == true,
            tier = (mineObj?.get("tier") as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "FREE" },
            updatedAtMs = (mineObj?.get("updatedAtMs") as? JsonPrimitive)?.longOrNull ?: 0L
        )
        return HiddenSlotsPayload(hiddenHashes = hashes, revealedHashes = revealed, state = state)
    }

    private fun parseOptInResponse(obj: JsonObject): Pair<ClassRatingOptInState, List<OptInRatingEntry>> {
        val optObj = obj["optIn"] as? JsonObject
        val optIn = ClassRatingOptInState(
            enabled = (optObj?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true,
            displayName = (optObj?.get("displayName") as? JsonPrimitive)?.contentOrNull.orEmpty(),
            avatarUrl = (optObj?.get("avatarUrl") as? JsonPrimitive)?.contentOrNull.orEmpty(),
            updatedAtMs = (optObj?.get("updatedAtMs") as? JsonPrimitive)?.longOrNull ?: 0L
        )
        val arr = obj["entries"] as? JsonArray
        val entries = arr.orEmpty().mapNotNull { el ->
            val e = el as? JsonObject ?: return@mapNotNull null
            val name = (e["displayName"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.isBlank()) return@mapNotNull null
            OptInRatingEntry(
                isCurrentUser = (e["isCurrentUser"] as? JsonPrimitive)?.booleanOrNull == true,
                displayName = name,
                avatarUrl = (e["avatarUrl"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                rankPlace = (e["rankPlace"] as? JsonPrimitive)?.intOrNull ?: 0,
                averageMark = (e["averageMark"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
                trend = RankTrend.parse((e["rankStatus"] as? JsonPrimitive)?.contentOrNull),
                updatedAtMs = (e["updatedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L
            )
        }
        return optIn to ClassRatingGrouper.sortOptInEntries(entries)
    }

    suspend fun clearForAccount(ownerKey: String, accountId: String) {
        val snapPrefix = "$ownerKey|$accountId|"
        profileMetaCache.remove(accountId)
        rosterCache.keys.removeIf { it.startsWith("$accountId|") }
        negativeLookupCache.keys.removeIf { it.startsWith("$accountId|") }
        selfGamifIdsCache.remove(accountId)
        meshClient.clearTransientGuids(accountId)
        updateCache { prev ->
            val removedScopes = prev.snapshots.filterKeys { it.startsWith(snapPrefix) }.values.map { it.classScopeHash }.toSet() +
                listOfNotNull(prev.classScopeByAccount[accountId])
            val remainingSnapshots = prev.snapshots.filterKeys { !it.startsWith(snapPrefix) }
            val stillUsedScopes = remainingSnapshots.values.map { it.classScopeHash }.toSet()
            val staleScopes = removedScopes.filter { it.isNotBlank() && it !in stillUsedScopes }.toSet()
            prev.copy(
                snapshots = remainingSnapshots,
                subjectsByAccount = prev.subjectsByAccount - accountId,
                classScopeByAccount = prev.classScopeByAccount - accountId,
                optInEntriesByKey = prev.optInEntriesByKey.filterKeys { k -> staleScopes.none { k.startsWith("$it|") } },
                resolvedIdentitiesByScope = prev.resolvedIdentitiesByScope - staleScopes,
                hiddenSlotHashesByScope = prev.hiddenSlotHashesByScope - staleScopes,
                developerRevealedSlotHashesByScope = prev.developerRevealedSlotHashesByScope - staleScopes
            )
        }
    }

    suspend fun clearForOwner(ownerKey: String) {
        val snapPrefix = "$ownerKey|"
        val accountIds = readCache().snapshots.keys
            .filter { it.startsWith(snapPrefix) }
            .map { it.substringAfter('|').substringBefore('|') }
            .toSet()
        accountIds.forEach { accId ->
            profileMetaCache.remove(accId)
            rosterCache.keys.removeIf { it.startsWith("$accId|") }
            negativeLookupCache.keys.removeIf { it.startsWith("$accId|") }
            selfGamifIdsCache.remove(accId)
            meshClient.clearTransientGuids(accId)
        }
        updateCache { prev ->
            val removedScopes = prev.snapshots.filterKeys { it.startsWith(snapPrefix) }.values.map { it.classScopeHash }.toSet()
            val remainingSnapshots = prev.snapshots.filterKeys { !it.startsWith(snapPrefix) }
            val stillUsedScopes = remainingSnapshots.values.map { it.classScopeHash }.toSet()
            val staleScopes = removedScopes.filter { it.isNotBlank() && it !in stillUsedScopes }.toSet()
            prev.copy(
                snapshots = remainingSnapshots,
                subjectsByAccount = prev.subjectsByAccount - accountIds,
                classScopeByAccount = prev.classScopeByAccount - accountIds,
                optInByOwner = prev.optInByOwner - ownerKey,
                myHiddenByOwner = prev.myHiddenByOwner - ownerKey,
                optInEntriesByKey = prev.optInEntriesByKey.filterKeys { k -> staleScopes.none { k.startsWith("$it|") } },
                resolvedIdentitiesByScope = prev.resolvedIdentitiesByScope - staleScopes,
                hiddenSlotHashesByScope = prev.hiddenSlotHashesByScope - staleScopes,
                developerRevealedSlotHashesByScope = prev.developerRevealedSlotHashesByScope - staleScopes
            )
        }
    }
}
