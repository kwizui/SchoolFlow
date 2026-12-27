package app.schoolflow.rating

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.DiaryAuthExchangeResult
import app.schoolflow.diary.DiaryOAuthManager
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.DiaryTokenUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authorized client for official МЭШ class rating and classmate identity endpoints:
 * - `api/ej/rating/v1/` (`rank/class`, `rank/subjects`, `rank/rankShort`)
 * - `api/family/mobile/v1/profile`
 * - On-demand (for the Named tab only): `api/gamification/v1/` (`profiles`, `persons/rating`,
 *   `persons/search`, `classes/search`) and `api/persondata/v1/persons/{personId}`
 *
 * Adapted from MESH Expressive (`MeshRatingApi` / `MeshRepository.kt` / `MeshExtendedApi.kt`),
 * MIT License, Copyright (c) 2026 ametistik1337.
 *
 * Privacy & safety guarantees:
 * - `fetchRating(...)` (used by the anonymous МЭШ tab) calls ONLY official rating endpoints
 *   and immediately hashes classmate `personId` GUIDs into opaque `anon:<hex>` tokens in snapshots.
 * - Raw classmate GUIDs are kept strictly in a bounded in-memory map for on-demand local
 *   resolution in the Named tab; they are NEVER persisted to disk, logged, or uploaded to the
 *   Skull Flow backend.
 * - All requests pass through `RequestCoordinator.shared` with bounded concurrency and circuit
 *   breakers for `400 D001`, `401`, `403`, `404`, and `429`.
 */
@Singleton
class MeshRatingClient @Inject constructor(
    private val tokenStorage: DiaryTokenStorage,
    baseHttpClient: OkHttpClient
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val http = baseHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    // In-memory only: maps "<accountId>|<subjectKey>" -> ("anon:<hex>" -> raw personId GUID).
    // Never persisted to disk, never logged, never uploaded to Skull Flow backend.
    private val transientGuidsByKey = ConcurrentHashMap<String, Map<String, String>>()

    @Volatile
    internal var oauthManager: DiaryOAuthManager? = null

    @Volatile
    internal var baseUrlOverride: String? = null

    data class ProfileMeta(
        val personGuid: String,
        val profileId: String,
        val classUnitId: Long,
        val myDisplayName: String,
        val myAvatarUrl: String,
        val classUid: String = "",
        val globalSchoolId: Long = 0L,
        val className: String = "",
        val myGamificationId: String = ""
    )

    data class RemoteRatingResult(
        val snapshot: ClassRatingSnapshot,
        val subjects: List<ClassRatingSubjectOption>,
        val myDisplayName: String,
        val myAvatarUrl: String
    )

    data class HttpJsonResult(
        val statusCode: Int,
        val element: JsonElement?,
        val body: String,
        val retryAfter: String? = null,
        val blockedByGate: Boolean = false,
        val blockedReason: String? = null
    )

    data class RosterFetchResult(
        val entries: List<ClassRosterEntry>,
        val resolvedClassUid: String = "",
        val gamificationAvailable: Boolean = true,
        val rateLimited: Boolean = false,
        val statusNote: String? = null
    )

    data class LookupBatchResult(
        val outcomes: Map<String, ClassmateIdentityCorrelator.LookupOutcome>,
        val failedSlots: Set<String>,
        val gamificationAvailable: Boolean,
        val personDataAvailable: Boolean,
        val rateLimited: Boolean,
        val statusNote: String? = null
    )

    private fun baseUrl(): String = (baseUrlOverride ?: "https://school.mos.ru").trimEnd('/')

    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun guidCacheKey(accountId: String, subjectKey: String): String = "$accountId|$subjectKey"

    internal fun getTransientGuids(accountId: String, subjectKey: String): Map<String, String> =
        transientGuidsByKey[guidCacheKey(accountId, subjectKey)].orEmpty()

    internal fun clearTransientGuids(accountId: String? = null) {
        if (accountId == null) {
            transientGuidsByKey.clear()
        } else {
            val prefix = "$accountId|"
            transientGuidsByKey.keys.removeIf { it.startsWith(prefix) }
        }
    }

    private fun putTransientGuids(accountId: String, subjectKey: String, map: Map<String, String>) {
        if (transientGuidsByKey.size >= 32) {
            transientGuidsByKey.keys.firstOrNull()?.let { transientGuidsByKey.remove(it) }
        }
        if (map.isEmpty()) {
            transientGuidsByKey.remove(guidCacheKey(accountId, subjectKey))
        } else {
            transientGuidsByKey[guidCacheKey(accountId, subjectKey)] = map
        }
    }

    private fun JsonObject.str(key: String): String =
        (get(key) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.lng(key: String): Long? =
        (get(key) as? JsonPrimitive)?.longOrNull ?: str(key).toLongOrNull()

    private fun JsonObject.dbl(key: String): Double? =
        (get(key) as? JsonPrimitive)?.doubleOrNull ?: str(key).replace(',', '.').toDoubleOrNull()

    private fun JsonObject.intVal(key: String): Int? =
        (get(key) as? JsonPrimitive)?.intOrNull ?: str(key).toIntOrNull()

    private fun JsonObject.boolVal(key: String): Boolean =
        (get(key) as? JsonPrimitive)?.booleanOrNull == true

    private fun extractResponse(
        url: String,
        accessToken: String,
        profileId: String,
        method: String = "GET",
        jsonBody: String? = null,
        includeLegacyHeaders: Boolean = true
    ): Triple<Int, String, String?> {
        val clean = accessToken.removePrefix("Bearer ").removePrefix("bearer ").trim()
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $clean")
            .header("Accept", "application/json")
        if (includeLegacyHeaders) {
            reqBuilder
                .header("Auth-Token", clean)
                .header("X-Mes-Subsystem", "familymp")
                .header("client-type", "diary-mobile")
            if (profileId.isNotBlank() && profileId != "0") {
                reqBuilder.header("Profile-Id", profileId)
            }
        }
        if (method.equals("POST", ignoreCase = true)) {
            reqBuilder.post((jsonBody ?: "{}").toRequestBody(jsonMediaType))
        }
        http.newCall(reqBuilder.build()).execute().use { resp ->
            return Triple(resp.code, resp.body?.string().orEmpty(), resp.header("Retry-After"))
        }
    }

    private suspend fun requestJsonWithStatus(
        account: DiaryAccountEntity,
        url: String,
        profileId: String,
        method: String = "GET",
        jsonBody: String? = null,
        includeLegacyHeaders: Boolean = true,
        isSubServiceLookup: Boolean = false
    ): HttpJsonResult = withContext(Dispatchers.IO) {
        val gate = app.schoolflow.diary.session.RequestCoordinator.shared.checkAllowed(url)
        if (gate is app.schoolflow.diary.session.RequestGateResult.Blocked) {
            if (!isSubServiceLookup) {
                throw IOException(gate.backoff.reason)
            }
            return@withContext HttpJsonResult(
                statusCode = 429,
                element = null,
                body = "",
                blockedByGate = true,
                blockedReason = gate.backoff.reason
            )
        }
        val mgr = oauthManager
        val tokens = if (mgr != null) {
            val res = mgr.refreshTokensSafely(
                accountId = account.id,
                providerId = DiaryProviderId.MESH,
                accountDisplayName = account.displayName,
                force = false,
                allowGlobalLogout = false
            )
            (res as? DiaryAuthExchangeResult.Success)?.tokens
                ?: throw IOException((res as? DiaryAuthExchangeResult.Failure)?.error?.message ?: "Сессия МЭШ недоступна")
        } else {
            when (val loaded = tokenStorage.loadTokensResult(account.id)) {
                is app.schoolflow.diary.DiaryTokenLoadResult.Loaded -> loaded.tokens
                is app.schoolflow.diary.DiaryTokenLoadResult.StorageError -> throw IOException(loaded.reason)
                app.schoolflow.diary.DiaryTokenLoadResult.Missing -> throw IOException("Не выполнен вход в МЭШ")
            }
        }
        val effectiveProfileId = profileId.ifBlank { tokens.profileId }
        val (code, body, retryAfter) = app.schoolflow.diary.session.RequestCoordinator.shared.withHostPermit(url) {
            extractResponse(url, tokens.accessToken, effectiveProfileId, method, jsonBody, includeLegacyHeaders)
        }
        if (app.schoolflow.diary.session.AuthenticationErrorHandler.isAccountRestrictionResponse(code, body)) {
            val backoff = app.schoolflow.diary.session.RequestCoordinator.shared.recordAccountRestriction(url, retryAfter, accountId = account.id)
            if (!isSubServiceLookup) throw IOException(backoff.reason)
            return@withContext HttpJsonResult(code, null, body, retryAfter, blockedByGate = true, blockedReason = backoff.reason)
        }
        if (code == 429) {
            val backoff = app.schoolflow.diary.session.RequestCoordinator.shared.recordRateLimit(url, retryAfter, accountId = account.id)
            if (!isSubServiceLookup) throw IOException(backoff.reason)
            return@withContext HttpJsonResult(429, null, body, retryAfter, blockedByGate = true, blockedReason = backoff.reason)
        }
        if (code == 401 && mgr != null && !app.schoolflow.diary.session.SessionValidator.isAccessTokenStillUsable(tokens)) {
            val refreshRes = mgr.refreshTokensSafely(
                accountId = account.id,
                providerId = DiaryProviderId.MESH,
                accountDisplayName = account.displayName,
                force = true,
                failedAccessToken = tokens.accessToken,
                allowGlobalLogout = false
            )
            val refreshed = (refreshRes as? DiaryAuthExchangeResult.Success)?.tokens
                ?: return@withContext HttpJsonResult(401, null, body, retryAfter)
            val (retryCode, retryBody, retryAfter2) = app.schoolflow.diary.session.RequestCoordinator.shared.withHostPermit(url) {
                extractResponse(url, refreshed.accessToken, effectiveProfileId.ifBlank { refreshed.profileId }, method, jsonBody, includeLegacyHeaders)
            }
            if (retryCode == 429) {
                val backoff = app.schoolflow.diary.session.RequestCoordinator.shared.recordRateLimit(url, retryAfter2, accountId = account.id)
                if (!isSubServiceLookup) throw IOException(backoff.reason)
                return@withContext HttpJsonResult(429, null, retryBody, retryAfter2, blockedByGate = true, blockedReason = backoff.reason)
            }
            val parsedRetry = if (retryCode in 200..299 && retryBody.isNotBlank()) {
                runCatching { json.parseToJsonElement(retryBody) }.getOrNull()
            } else null
            return@withContext HttpJsonResult(retryCode, parsedRetry, retryBody, retryAfter2)
        }
        val parsed = if (code in 200..299 && body.isNotBlank()) {
            runCatching { json.parseToJsonElement(body) }.getOrNull()
        } else null
        HttpJsonResult(code, parsed, body, retryAfter)
    }

    private suspend fun getJson(account: DiaryAccountEntity, url: String, profileId: String): JsonElement? =
        requestJsonWithStatus(account, url, profileId).element

    suspend fun fetchProfileMeta(account: DiaryAccountEntity): ProfileMeta {
        val tokens = tokenStorage.loadTokens(account.id) ?: throw IOException("Не выполнен вход в МЭШ")
        val url = "${baseUrl()}/api/family/mobile/v1/profile"
        val root = getJson(account, url, tokens.profileId) as? JsonObject
            ?: return ProfileMeta(
                personGuid = DiaryTokenUtils.extractPersonGuid(tokens.accessToken).orEmpty(),
                profileId = tokens.profileId,
                classUnitId = 0L,
                myDisplayName = account.displayName,
                myAvatarUrl = "",
                className = account.className
            )
        val children = (root["children"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val child = children.firstOrNull {
            it.str("id") == account.externalStudentId || it.str("contingent_guid") == account.externalStudentId
        } ?: children.firstOrNull() ?: root
        val personGuid = child.str("contingent_guid")
            .ifBlank { DiaryTokenUtils.extractPersonGuid(tokens.accessToken).orEmpty() }
        val classUnitObj = child["class_unit"] as? JsonObject
        val classUnitId = child.lng("class_unit_id")
            ?: classUnitObj?.lng("id")
            ?: 0L
        val classUid = child.str("class_uid")
            .ifBlank { classUnitObj?.str("uid").orEmpty() }
        val schoolObj = child["school"] as? JsonObject
        val globalSchoolId = schoolObj?.lng("global_school_id")
            ?: schoolObj?.lng("id")
            ?: child.lng("school_id")
            ?: 0L
        val className = child.str("class_name")
            .ifBlank { classUnitObj?.str("name").orEmpty() }
            .ifBlank { account.className }
        val lastName = child.str("last_name")
        val firstName = child.str("first_name")
        val fullName = listOf(firstName, lastName).filter { it.isNotBlank() }.joinToString(" ")
            .ifBlank { account.displayName }
        val avatar = child.str("avatar_url").takeIf { it.startsWith("https://", ignoreCase = true) }.orEmpty()
        return ProfileMeta(
            personGuid = personGuid,
            profileId = child.str("id").ifBlank { tokens.profileId },
            classUnitId = classUnitId,
            myDisplayName = fullName,
            myAvatarUrl = avatar,
            classUid = classUid,
            globalSchoolId = globalSchoolId,
            className = className
        )
    }

    suspend fun fetchSubjects(account: DiaryAccountEntity, meta: ProfileMeta, dateIso: String): List<ClassRatingSubjectOption> {
        if (meta.personGuid.isBlank()) return emptyList()
        val url = "${baseUrl()}/api/ej/rating/v1/rank/subjects?personId=${enc(meta.personGuid)}&date=${enc(dateIso)}"
        val arr = getJson(account, url, meta.profileId) as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val sid = obj.lng("subjectId") ?: obj.lng("subject_id") ?: return@mapNotNull null
            val name = obj.str("subjectName").ifBlank { obj.str("subject_name") }.ifBlank { obj.str("name") }
            if (sid <= 0L || name.isBlank()) null else ClassRatingSubjectOption(sid, name)
        }.distinctBy { it.externalSubjectId }.sortedBy { it.name.lowercase() }
    }

    suspend fun fetchRating(
        ownerKey: String,
        account: DiaryAccountEntity,
        subjectId: Long?,
        periodMode: RatingPeriodMode,
        today: LocalDate = LocalDate.now(),
        cachedMeta: ProfileMeta? = null,
        knownSubjects: List<ClassRatingSubjectOption> = emptyList()
    ): RemoteRatingResult {
        val meta = cachedMeta ?: fetchProfileMeta(account)
        if (meta.personGuid.isBlank()) {
            throw IOException("Не удалось определить идентификатор профиля МЭШ")
        }
        val dateIso = today.toString()
        val subjects = knownSubjects.ifEmpty {
            runCatching { fetchSubjects(account, meta, dateIso) }.getOrDefault(emptyList())
        }
        val subjectQuery = subjectId?.takeIf { it > 0L }?.let { "&subjectId=$it" }.orEmpty()
        val classQuery = meta.classUnitId.takeIf { it > 0L }?.let { "&classUnitId=$it" }.orEmpty()
        var rankArr = getJson(
            account,
            "${baseUrl()}/api/ej/rating/v1/rank/class?personId=${enc(meta.personGuid)}$classQuery&date=${enc(dateIso)}$subjectQuery",
            meta.profileId
        ) as? JsonArray

        // Fallback without classUnitId for subgroup/profile subjects (matches MESH Expressive behavior).
        if (rankArr.isNullOrEmpty() && subjectId != null && subjectId > 0L && classQuery.isNotEmpty()) {
            rankArr = getJson(
                account,
                "${baseUrl()}/api/ej/rating/v1/rank/class?personId=${enc(meta.personGuid)}&date=${enc(dateIso)}$subjectQuery",
                meta.profileId
            ) as? JsonArray
        }

        val guidMap = linkedMapOf<String, String>()
        val members = parseClassRankArray(
            arr = rankArr,
            myGuid = meta.personGuid,
            myDisplayName = meta.myDisplayName,
            myAvatarUrl = meta.myAvatarUrl,
            outSlotGuids = guidMap
        ).ifEmpty {
            // Fallback: own summary via rank/subjects (for subgroup subjects) or rank/rankShort.
            if (subjectId != null && subjectId > 0L) {
                parseOwnSubjectFallback(account, meta, dateIso, subjectId)
            } else {
                parseRankShortFallback(account, meta, today)
            }
        }
        val subjectKey = subjectId?.takeIf { it > 0L }?.toString() ?: "all"
        putTransientGuids(account.id, subjectKey, guidMap)

        val me = members.firstOrNull { it.isCurrentUser }
        val myPlace = if (periodMode == RatingPeriodMode.MONTH) me?.rankPlace30 ?: 0 else me?.rankPlace ?: 0
        val myAvg = if (periodMode == RatingPeriodMode.MONTH) me?.averageMark30 ?: 0.0 else me?.averageMark ?: 0.0
        val myTrend = if (periodMode == RatingPeriodMode.MONTH) me?.trend30 ?: RankTrend.STABLE else me?.trend ?: RankTrend.STABLE
        val scopeHash = hashClassScope(account.providerId, meta.classUnitId.coerceAtLeast(0L))
        val snapshot = ClassRatingSnapshot(
            ownerKey = ownerKey,
            accountId = account.id,
            classScopeHash = scopeHash,
            subjectKey = subjectKey,
            periodMode = periodMode,
            members = members,
            myRankPlace = myPlace,
            myAverageMark = myAvg,
            myTrend = myTrend,
            totalInClass = members.size,
            sourceLabel = "МЭШ",
            fetchedAtMs = System.currentTimeMillis()
        )
        return RemoteRatingResult(
            snapshot = snapshot,
            subjects = subjects,
            myDisplayName = meta.myDisplayName,
            myAvatarUrl = meta.myAvatarUrl
        )
    }

    internal fun parseClassRankArray(
        arr: JsonArray?,
        myGuid: String,
        myDisplayName: String,
        myAvatarUrl: String,
        outSlotGuids: MutableMap<String, String>? = null
    ): List<ClassRatingMember> {
        if (arr == null || arr.isEmpty()) return emptyList()
        return arr.mapIndexedNotNull { idx, el ->
            val obj = el as? JsonObject ?: return@mapIndexedNotNull null
            val guid = obj.str("personId").ifBlank { obj.str("person_id") }
            val imageId = obj.intVal("imageId") ?: obj.intVal("image_id")
            val rankObj = obj["rank"] as? JsonObject ?: obj
            val isMe = myGuid.isNotBlank() && guid.equals(myGuid, ignoreCase = true)
            val slotId = if (isMe) "me" else anonymousSlotHash(guid, idx)
            if (!isMe && guid.isNotBlank()) {
                outSlotGuids?.put(slotId, guid)
            }
            ClassRatingMember(
                anonymousSlotId = slotId,
                rankPlace = (rankObj.intVal("rankPlace") ?: rankObj.intVal("rank_place") ?: 0).coerceAtLeast(0),
                averageMark = (rankObj.dbl("averageMarkFive") ?: rankObj.dbl("average_mark_five") ?: 0.0)
                    .takeIf { it.isFinite() && it in 0.0..5.0 } ?: 0.0,
                trend = RankTrend.parse(rankObj.str("rankStatus").ifBlank { rankObj.str("rank_status") }),
                rankPlace30 = (rankObj.intVal("rankPlace30") ?: rankObj.intVal("rank_place_30") ?: 0).coerceAtLeast(0),
                averageMark30 = (rankObj.dbl("averageMarkFive30") ?: rankObj.dbl("average_mark_five_30") ?: 0.0)
                    .takeIf { it.isFinite() && it in 0.0..5.0 } ?: 0.0,
                trend30 = RankTrend.parse(rankObj.str("rankStatus30").ifBlank { rankObj.str("rank_status_30") }),
                isCurrentUser = isMe,
                // Keep classmates strictly anonymous inside snapshots; Named tab resolves locally on demand.
                displayName = if (isMe) myDisplayName else "",
                avatarUrl = if (isMe) myAvatarUrl else "",
                imageId = imageId
            )
        }
    }

    /**
     * Fetches and merges the class roster from official МЭШ gamification endpoints:
     * 1. `persons/rating` (current month, paginated up to 5 pages)
     * 2. Academic-year `persons/rating` fallback when monthly roster is smaller than [expectedClassSize]
     * 3. `persons/search`
     * 4. Optional `profiles/{id}/rewards` peer extraction when [myGamificationProfileId] > 0
     *
     * All requests are strictly bounded by `RequestCoordinator.shared`.
     */
    suspend fun fetchClassRoster(
        account: DiaryAccountEntity,
        meta: ProfileMeta,
        today: LocalDate = LocalDate.now(),
        expectedClassSize: Int = 0,
        myGamificationProfileId: Long = 0L
    ): RosterFetchResult = withContext(Dispatchers.IO) {
        var effectiveClassUid = meta.classUid.trim()
        var gamificationAvailable = true

        // Optional fallback: resolve `classUid` via `classes/search` when profile omitted `class_uid`.
        if (effectiveClassUid.isBlank() && meta.globalSchoolId > 0L && meta.className.isNotBlank()) {
            val classesBody = buildJsonObject {
                put("filters", buildJsonObject {
                    put("organizationId", meta.globalSchoolId)
                })
            }.toString()
            val classesRes = requestJsonWithStatus(
                account = account,
                url = "${baseUrl()}/api/gamification/v1/classes/search",
                profileId = meta.profileId,
                method = "POST",
                jsonBody = classesBody,
                isSubServiceLookup = true
            )
            if (classesRes.blockedByGate) {
                return@withContext RosterFetchResult(
                    entries = emptyList(),
                    gamificationAvailable = true,
                    rateLimited = true,
                    statusNote = classesRes.blockedReason
                )
            }
            if (classesRes.statusCode == 400 && classesRes.body.contains("D001", ignoreCase = true)) {
                return@withContext RosterFetchResult(
                    entries = emptyList(),
                    gamificationAvailable = false,
                    statusNote = "Геймификация МЭШ недоступна для этого аккаунта."
                )
            }
            val arr = classesRes.element as? JsonArray
            val targetNorm = normalizeClassName(meta.className)
            val matched = arr.orEmpty().mapNotNull { it as? JsonObject }.filter { obj ->
                val uid = obj.str("uid")
                if (uid.isBlank()) return@filter false
                val name = obj.str("name").ifBlank {
                    listOfNotNull(obj.intVal("parallelId")?.toString(), obj.str("letter").takeIf { it.isNotBlank() }).joinToString("-")
                }
                normalizeClassName(name) == targetNorm
            }
            if (matched.size == 1) {
                effectiveClassUid = matched.single().str("uid")
            }
        }

        if (effectiveClassUid.isBlank()) {
            return@withContext RosterFetchResult(
                entries = emptyList(),
                resolvedClassUid = "",
                gamificationAvailable = true,
                statusNote = null
            )
        }

        suspend fun fetchRatingWindow(startedAt: String, endedAt: String, maxPages: Int): Triple<List<ClassRosterEntry>, Boolean, String?> {
            val collected = mutableListOf<ClassRosterEntry>()
            val pageSize = 100
            for (page in 1..maxPages) {
                val ratingBody = buildJsonObject {
                    put("filters", buildJsonObject {
                        put("classUid", effectiveClassUid)
                        put("startedAt", startedAt)
                        put("endedAt", endedAt)
                    })
                    put("pagination", buildJsonObject {
                        put("pageNumber", page)
                        put("pageSize", pageSize)
                    })
                    put("sorting", buildJsonObject {
                        put("orderBy", "rating")
                        put("direction", "ASC")
                    })
                }.toString()
                val res = requestJsonWithStatus(
                    account = account,
                    url = "${baseUrl()}/api/gamification/v1/persons/rating",
                    profileId = meta.profileId,
                    method = "POST",
                    jsonBody = ratingBody,
                    isSubServiceLookup = true
                )
                if (res.blockedByGate) {
                    return Triple(collected, true, res.blockedReason)
                }
                if (res.statusCode == 400 && res.body.contains("D001", ignoreCase = true)) {
                    gamificationAvailable = false
                    return Triple(collected, false, null)
                }
                val root = res.element as? JsonObject ?: break
                val pageItems = (root["content"] as? JsonArray).orEmpty().mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    ClassRosterEntry(
                        profileId = obj.lng("profileId") ?: obj.lng("id") ?: 0L,
                        gamificationId = obj.str("gamificationId"),
                        firstName = obj.str("firstName"),
                        lastName = obj.str("lastName")
                    )
                }
                if (pageItems.isEmpty()) break
                collected += pageItems
                val totalItems = root.intVal("totalItems") ?: 0
                if (pageItems.size < pageSize || (totalItems > 0 && collected.size >= totalItems)) break
            }
            return Triple(collected, false, null)
        }

        val startOfMonth = today.withDayOfMonth(1).toString()
        val endOfMonth = today.withDayOfMonth(today.lengthOfMonth()).toString()
        val (monthlyEntries, monthlyLimited, monthlyNote) = fetchRatingWindow(startOfMonth, endOfMonth, maxPages = 5)
        if (monthlyLimited) {
            return@withContext RosterFetchResult(
                entries = ClassmateIdentityCorrelator.mergeRoster(monthlyEntries, emptyList()),
                resolvedClassUid = effectiveClassUid,
                gamificationAvailable = true,
                rateLimited = true,
                statusNote = monthlyNote
            )
        }
        if (!gamificationAvailable) {
            return@withContext RosterFetchResult(
                entries = emptyList(),
                resolvedClassUid = effectiveClassUid,
                gamificationAvailable = false,
                statusNote = "Список класса в геймификации МЭШ отключён."
            )
        }

        var ratingEntries = monthlyEntries
        val academicYearStartYear = if (today.monthValue >= 9) today.year else today.year - 1
        val academicYearStart = LocalDate.of(academicYearStartYear, 9, 1).toString()
        val needsYearExpansion = monthlyEntries.isEmpty() ||
            (expectedClassSize > 0 && ClassmateIdentityCorrelator.mergeRoster(monthlyEntries, emptyList()).size < expectedClassSize)
        if (needsYearExpansion && academicYearStart < startOfMonth) {
            val (yearEntries, yearLimited, yearNote) = fetchRatingWindow(academicYearStart, today.toString(), maxPages = 3)
            ratingEntries = monthlyEntries + yearEntries
            if (yearLimited) {
                return@withContext RosterFetchResult(
                    entries = ClassmateIdentityCorrelator.mergeRoster(ratingEntries, emptyList()),
                    resolvedClassUid = effectiveClassUid,
                    gamificationAvailable = true,
                    rateLimited = true,
                    statusNote = yearNote
                )
            }
        }

        val searchBody = buildJsonObject {
            put("filters", buildJsonObject {
                put("classUid", effectiveClassUid)
            })
            put("sorting", buildJsonObject {
                put("orderBy", "firstName")
                put("direction", "ASC")
            })
        }.toString()
        val searchRes = requestJsonWithStatus(
            account = account,
            url = "${baseUrl()}/api/gamification/v1/persons/search",
            profileId = meta.profileId,
            method = "POST",
            jsonBody = searchBody,
            isSubServiceLookup = true
        )
        if (searchRes.blockedByGate) {
            return@withContext RosterFetchResult(
                entries = ClassmateIdentityCorrelator.mergeRoster(ratingEntries, emptyList()),
                resolvedClassUid = effectiveClassUid,
                gamificationAvailable = true,
                rateLimited = true,
                statusNote = searchRes.blockedReason
            )
        }
        if (searchRes.statusCode == 400 && searchRes.body.contains("D001", ignoreCase = true)) {
            gamificationAvailable = false
        }
        val searchEntries = (searchRes.element as? JsonArray)
            .orEmpty()
            .mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                ClassRosterEntry(
                    profileId = obj.lng("id") ?: obj.lng("profileId") ?: 0L,
                    gamificationId = obj.str("gamificationId"),
                    firstName = obj.str("firstName"),
                    lastName = obj.str("lastName"),
                    isBirthdayToday = obj.boolVal("isBirthdayToday")
                )
            }

        var rewardPeers = emptyList<ClassRosterEntry>()
        val preMerged = ClassmateIdentityCorrelator.mergeRoster(ratingEntries, searchEntries)
        if (gamificationAvailable && myGamificationProfileId > 0L &&
            (expectedClassSize <= 0 || preMerged.size < expectedClassSize)
        ) {
            val rewardsBody = buildJsonObject {
                put("pagination", buildJsonObject {
                    put("pageNumber", 1)
                    put("pageSize", 50)
                })
                put("sorting", buildJsonObject {
                    put("orderBy", "purchasedAt")
                    put("direction", "DESC")
                })
            }.toString()
            val rewardsRes = requestJsonWithStatus(
                account = account,
                url = "${baseUrl()}/api/gamification/v1/profiles/$myGamificationProfileId/rewards",
                profileId = meta.profileId,
                method = "POST",
                jsonBody = rewardsBody,
                isSubServiceLookup = true
            )
            if (rewardsRes.blockedByGate) {
                return@withContext RosterFetchResult(
                    entries = preMerged,
                    resolvedClassUid = effectiveClassUid,
                    gamificationAvailable = true,
                    rateLimited = true,
                    statusNote = rewardsRes.blockedReason
                )
            }
            val rootObj = rewardsRes.element as? JsonObject
            val arr = (rootObj?.get("data") as? JsonArray)
                ?: (rootObj?.get("content") as? JsonArray)
                ?: (rootObj?.get("items") as? JsonArray)
            rewardPeers = arr.orEmpty().flatMap { el ->
                val item = el as? JsonObject ?: return@flatMap emptyList()
                listOfNotNull(item["from"] as? JsonObject, item["to"] as? JsonObject).map { p ->
                    ClassRosterEntry(
                        profileId = p.lng("id") ?: p.lng("profileId") ?: 0L,
                        gamificationId = p.str("gamificationId"),
                        firstName = p.str("firstName"),
                        lastName = p.str("lastName")
                    )
                }
            }
        }

        val finalRoster = ClassmateIdentityCorrelator.mergeRoster(ratingEntries, searchEntries, rewardPeers)
        RosterFetchResult(
            entries = finalRoster,
            resolvedClassUid = effectiveClassUid,
            gamificationAvailable = gamificationAvailable,
            rateLimited = false,
            statusNote = if (!gamificationAvailable && finalRoster.isEmpty()) {
                "Список класса в геймификации МЭШ отключён."
            } else null
        )
    }

    /**
     * Resolves classmate names for [targetSlots] using:
     * 1. `gamification/profiles?personId={guid}` (primary)
     * 2. `gamification/persons?gamificationId={gid}` (if profile returned an ID missing from roster)
     * 3. `persondata/v1/persons/{personId}` (fallback)
     * with bounded concurrency, roster-aware short-circuiting, and circuit breakers.
     */
    suspend fun resolveClassmateLookups(
        account: DiaryAccountEntity,
        meta: ProfileMeta,
        slotGuids: Map<String, String>,
        targetSlots: List<String>,
        roster: List<ClassRosterEntry>,
        skipGamification: Boolean = false,
        skipPersonData: Boolean = false,
        skipSlotIds: Set<String> = emptySet()
    ): LookupBatchResult = coroutineScope {
        val activeTargets = targetSlots.filterNot { it in skipSlotIds }
        if (activeTargets.isEmpty()) {
            return@coroutineScope LookupBatchResult(
                outcomes = emptyMap(),
                failedSlots = emptySet(),
                gamificationAvailable = !skipGamification,
                personDataAvailable = !skipPersonData,
                rateLimited = false
            )
        }

        val rosterCompleteByPid = roster
            .filter { it.profileId > 0L && it.firstName.isNotBlank() && it.lastName.isNotBlank() && !ClassmateIdentityCorrelator.isAbbreviated(it.lastName) }
            .map { it.profileId }
            .toSet()
        val rosterCompleteByGamif = roster
            .filter { it.gamificationId.isNotBlank() && it.firstName.isNotBlank() && it.lastName.isNotBlank() && !ClassmateIdentityCorrelator.isAbbreviated(it.lastName) }
            .map { ClassmateIdentityCorrelator.normalizeGamifId(it.gamificationId) }
            .toSet()

        val gamifDisabled = AtomicBoolean(skipGamification)
        val gamifByIdDisabled = AtomicBoolean(skipGamification)
        val personDataDisabled = AtomicBoolean(skipPersonData)
        val rateLimited = AtomicBoolean(false)
        val gateNote = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val gamifAuthFails = AtomicInteger(0)
        val gamifD001Fails = AtomicInteger(0)
        val gamifByIdFails = AtomicInteger(0)
        val personDataFails = AtomicInteger(0)
        val semaphore = Semaphore(3)

        val outcomes = ConcurrentHashMap<String, ClassmateIdentityCorrelator.LookupOutcome>()
        val failedSlots = ConcurrentHashMap.newKeySet<String>()

        activeTargets.map { slotId ->
            async(Dispatchers.IO) {
                val guid = slotGuids[slotId] ?: return@async
                semaphore.withPermit {
                    if (rateLimited.get()) return@withPermit
                    try {
                        var outcome: ClassmateIdentityCorrelator.LookupOutcome = ClassmateIdentityCorrelator.LookupOutcome.None
                        var needPersonData = !personDataDisabled.get()

                        // Primary: GET /api/gamification/v1/profiles?personId={guid}
                        if (!gamifDisabled.get() && !rateLimited.get()) {
                            val res = requestJsonWithStatus(
                                account = account,
                                url = "${baseUrl()}/api/gamification/v1/profiles?personId=${enc(guid)}",
                                profileId = meta.profileId,
                                isSubServiceLookup = true
                            )
                            when {
                                res.blockedByGate -> {
                                    rateLimited.set(true)
                                    gateNote.compareAndSet(null, res.blockedReason)
                                    return@withPermit
                                }
                                res.statusCode in 200..299 && res.element is JsonObject -> {
                                    gamifAuthFails.set(0)
                                    val obj = res.element
                                    var pid = obj.lng("id") ?: obj.lng("profileId") ?: 0L
                                    val gamifId = obj.str("gamificationId")
                                    var fn = obj.str("firstName")
                                    var ln = obj.str("lastName")
                                    var hasCompleteDirect = fn.isNotBlank() && ln.isNotBlank() && !ClassmateIdentityCorrelator.isAbbreviated(ln)
                                    val hasCompleteRosterMatch = (pid > 0L && pid in rosterCompleteByPid) ||
                                        (gamifId.isNotBlank() && ClassmateIdentityCorrelator.normalizeGamifId(gamifId) in rosterCompleteByGamif)

                                    // Secondary lookup: GET /api/gamification/v1/persons?gamificationId={gid}
                                    if (!hasCompleteDirect && !hasCompleteRosterMatch && gamifId.isNotBlank() && !gamifByIdDisabled.get() && !rateLimited.get()) {
                                        val personRes = requestJsonWithStatus(
                                            account = account,
                                            url = "${baseUrl()}/api/gamification/v1/persons?gamificationId=${enc(gamifId.uppercase())}",
                                            profileId = meta.profileId,
                                            isSubServiceLookup = true
                                        )
                                        when {
                                            personRes.blockedByGate -> {
                                                rateLimited.set(true)
                                                gateNote.compareAndSet(null, personRes.blockedReason)
                                                return@withPermit
                                            }
                                            personRes.statusCode in 200..299 && personRes.element is JsonObject -> {
                                                gamifByIdFails.set(0)
                                                val pObj = personRes.element
                                                if (pid <= 0L) pid = pObj.lng("id") ?: pObj.lng("profileId") ?: 0L
                                                fn = ClassmateIdentityCorrelator.chooseFullerPart(fn, pObj.str("firstName"))
                                                ln = ClassmateIdentityCorrelator.chooseFullerPart(ln, pObj.str("lastName"))
                                                hasCompleteDirect = fn.isNotBlank() && ln.isNotBlank() && !ClassmateIdentityCorrelator.isAbbreviated(ln)
                                            }
                                            personRes.statusCode == 403 || personRes.statusCode == 404 -> {
                                                if (gamifByIdFails.incrementAndGet() >= 2) {
                                                    gamifByIdDisabled.set(true)
                                                }
                                            }
                                        }
                                    }

                                    outcome = ClassmateIdentityCorrelator.LookupOutcome.ProfileHit(
                                        profileId = pid,
                                        gamificationId = gamifId,
                                        firstName = fn,
                                        lastName = ln
                                    )
                                    if (hasCompleteDirect || hasCompleteRosterMatch) {
                                        needPersonData = false
                                    }
                                }
                                res.statusCode == 404 -> {
                                    gamifDisabled.set(true)
                                }
                                res.statusCode == 400 && res.body.contains("D001", ignoreCase = true) -> {
                                    if (gamifD001Fails.incrementAndGet() >= 2) {
                                        gamifDisabled.set(true)
                                    }
                                }
                                res.statusCode == 401 || res.statusCode == 403 -> {
                                    if (gamifAuthFails.incrementAndGet() >= 2) {
                                        gamifDisabled.set(true)
                                    }
                                }
                            }
                        }

                        // Fallback: GET /api/persondata/v1/persons/{personId}
                        if (needPersonData && !personDataDisabled.get() && !rateLimited.get()) {
                            val pdRes = requestJsonWithStatus(
                                account = account,
                                url = "${baseUrl()}/api/persondata/v1/persons/${enc(guid)}",
                                profileId = meta.profileId,
                                includeLegacyHeaders = false,
                                isSubServiceLookup = true
                            )
                            when {
                                pdRes.blockedByGate -> {
                                    rateLimited.set(true)
                                    gateNote.compareAndSet(null, pdRes.blockedReason)
                                    return@withPermit
                                }
                                pdRes.statusCode in 200..299 && pdRes.element != null -> {
                                    personDataFails.set(0)
                                    val parsed = ClassmateIdentityCorrelator.extractPersonNameFromJson(pdRes.element)
                                    if (parsed.isUseful) {
                                        outcome = ClassmateIdentityCorrelator.LookupOutcome.NameHit(
                                            parsed = parsed,
                                            source = IdentitySource.PERSON_DATA
                                        )
                                    }
                                }
                                pdRes.statusCode == 403 || pdRes.statusCode == 404 -> {
                                    if (personDataFails.incrementAndGet() >= 2) {
                                        personDataDisabled.set(true)
                                    }
                                }
                            }
                        }

                        if (outcome !is ClassmateIdentityCorrelator.LookupOutcome.None) {
                            outcomes[slotId] = outcome
                        } else {
                            failedSlots += slotId
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failedSlots += slotId
                    }
                }
            }
        }.awaitAll()

        val note = when {
            rateLimited.get() -> gateNote.get() ?: "МЭШ временно ограничил частоту запросов."
            gamifDisabled.get() && personDataDisabled.get() -> "МЭШ ограничил просмотр имён одноклассников для этого аккаунта."
            else -> null
        }
        LookupBatchResult(
            outcomes = outcomes,
            failedSlots = failedSlots,
            gamificationAvailable = !gamifDisabled.get(),
            personDataAvailable = !personDataDisabled.get(),
            rateLimited = rateLimited.get(),
            statusNote = note
        )
    }

    /**
     * Fetches own gamification profile (optional helper to obtain `myProfileId` / `myGamificationId`
     * for exact namesake-safe self matching in roster correlation).
     */
    suspend fun fetchSelfGamificationIds(account: DiaryAccountEntity, meta: ProfileMeta): Pair<Long, String> {
        if (meta.personGuid.isBlank()) return 0L to ""
        val res = requestJsonWithStatus(
            account = account,
            url = "${baseUrl()}/api/gamification/v1/profiles?personId=${enc(meta.personGuid)}",
            profileId = meta.profileId,
            isSubServiceLookup = true
        )
        val obj = res.element as? JsonObject ?: return 0L to ""
        return (obj.lng("id") ?: obj.lng("profileId") ?: 0L) to obj.str("gamificationId")
    }

    private fun normalizeClassName(raw: String): String =
        raw.trim().lowercase().replace('ё', 'е').replace(Regex("""[\s\-–—]+"""), "")

    private suspend fun parseOwnSubjectFallback(
        account: DiaryAccountEntity,
        meta: ProfileMeta,
        dateIso: String,
        subjectId: Long
    ): List<ClassRatingMember> {
        val arr = getJson(
            account,
            "${baseUrl()}/api/ej/rating/v1/rank/subjects?personId=${enc(meta.personGuid)}&date=${enc(dateIso)}",
            meta.profileId
        ) as? JsonArray ?: return emptyList()
        val matched = arr.filterIsInstance<JsonObject>().firstOrNull {
            (it.lng("subjectId") ?: it.lng("subject_id")) == subjectId
        } ?: return emptyList()
        val rankObj = matched["rank"] as? JsonObject ?: return emptyList()
        val place = (rankObj.intVal("rankPlace") ?: 0).coerceAtLeast(0)
        val avg = (rankObj.dbl("averageMarkFive") ?: 0.0).takeIf { it.isFinite() && it in 0.0..5.0 } ?: 0.0
        val place30 = (rankObj.intVal("rankPlace30") ?: 0).coerceAtLeast(0)
        val avg30 = (rankObj.dbl("averageMarkFive30") ?: 0.0).takeIf { it.isFinite() && it in 0.0..5.0 } ?: 0.0
        if (place == 0 && avg == 0.0 && place30 == 0 && avg30 == 0.0) return emptyList()
        return listOf(
            ClassRatingMember(
                anonymousSlotId = "me",
                rankPlace = place,
                averageMark = avg,
                trend = RankTrend.parse(rankObj.str("rankStatus")),
                rankPlace30 = place30,
                averageMark30 = avg30,
                trend30 = RankTrend.parse(rankObj.str("rankStatus30")),
                isCurrentUser = true,
                displayName = meta.myDisplayName,
                avatarUrl = meta.myAvatarUrl
            )
        )
    }

    private suspend fun parseRankShortFallback(
        account: DiaryAccountEntity,
        meta: ProfileMeta,
        today: LocalDate
    ): List<ClassRatingMember> {
        val begin = today.minusDays(30).toString()
        val end = today.toString()
        val obj = getJson(
            account,
            "${baseUrl()}/api/ej/rating/v1/rank/rankShort?personId=${enc(meta.personGuid)}&beginDate=${enc(begin)}&endDate=${enc(end)}",
            meta.profileId
        ) as? JsonObject ?: return emptyList()
        val place = (obj.intVal("rankPlace") ?: 0).coerceAtLeast(0)
        val score = (obj.dbl("score") ?: 0.0)
        val avg = if (score > 5.0) (score / 20.0).coerceIn(0.0, 5.0) else score.coerceIn(0.0, 5.0)
        if (place == 0 && avg == 0.0) return emptyList()
        return listOf(
            ClassRatingMember(
                anonymousSlotId = "me",
                rankPlace = place,
                averageMark = avg,
                trend = RankTrend.parse(obj.str("rankStatus")),
                rankPlace30 = place,
                averageMark30 = avg,
                trend30 = RankTrend.parse(obj.str("rankStatus")),
                isCurrentUser = true,
                displayName = meta.myDisplayName,
                avatarUrl = meta.myAvatarUrl
            )
        )
    }
}
