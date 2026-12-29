package app.schoolflow.diary

import android.content.ContentResolver
import android.net.Uri
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.domain.meshScheduleZone
import app.schoolflow.digital.MeshCdzApiClient
import app.schoolflow.digital.MeshCdzSessionManager
import app.schoolflow.data.SchoolRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Independent provider contract for acquiring normalized school data.
 * Decoupled from authorization ([DiaryAuthProvider]) and local Room/Cloud persistence.
 *
 * Adding a new electronic diary in the future (e.g. Дневник.ру, Сетевой город, ЭлЖур)
 * only requires implementing [SchoolDataProvider] and registering it in [DiaryProviderRegistry].
 */
interface SchoolDataProvider {
    val descriptor: DiaryProviderDescriptor
    val authProvider: DiaryAuthProvider?
    suspend fun fetchBundle(
        account: DiaryAccountEntity,
        range: DiaryDateRange
    ): DiaryFetchResult
}

/**
 * Shared REST execution helper for МЭШ and «Моя школа» family/mobile/v1 & eventcalendar/v1 endpoints.
 * Strictly requires an authorized OAuth token stored in [DiaryTokenStorage].
 *
 * Enhanced in 1.8.2 with MIT-attributed patterns from MESH Expressive (Copyright (c) 2026 ametistik1337):
 * - Automatic token activation & role discovery via `api/ej/acl/v1/mod-acl/users/profile_info`
 * - Full mobile headers (`Authorization: Bearer`, `Auth-Token`, `Profile-Id`, `X-Mes-RoleId`, `client-type`)
 * - Reactive single-retry refresh on mid-session `HTTP 401`
 * - `family/web/v1/profile` fallback & VPN `EPERM` socket diagnostics
 */
abstract class AuthorizedMesRestProvider(
    protected val tokenStorage: DiaryTokenStorage,
    baseHttpClient: OkHttpClient
) : SchoolDataProvider {
    protected val json = Json { ignoreUnknownKeys = true; isLenient = true }
    protected val http: OkHttpClient = baseHttpClient.newBuilder()
        .callTimeout(25, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private data class CachedResponse(
        val etag: String?,
        val element: JsonElement,
        val storedAtMs: Long
    )

    private data class CachedProfile(
        val profileObj: JsonObject,
        val storedAtMs: Long
    )

    // Bounded in-memory LRU HTTP response cache (ETag / 304 Not Modified + TTL for semi-static endpoints)
    private val responseCache = object : LinkedHashMap<String, CachedResponse>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedResponse>?): Boolean = size > 48
    }
    private val profileCache = ConcurrentHashMap<String, CachedProfile>()
    private val accountRefreshMutexes = ConcurrentHashMap<String, Mutex>()
    private val activatedTokens = ConcurrentHashMap<String, String>()
    private val lastSyncRequests = AtomicInteger(0)

    @Volatile
    internal var oauthManager: DiaryOAuthManager? = null

    internal val lastSyncNetworkRequestCount: Int get() = lastSyncRequests.get()

    internal fun clearResponseCache(accountId: String? = null) {
        if (accountId == null) {
            synchronized(responseCache) { responseCache.clear() }
            profileCache.clear()
            activatedTokens.clear()
        } else {
            profileCache.remove(accountId)
            activatedTokens.remove(accountId)
            val prefix = "$accountId|"
            synchronized(responseCache) {
                responseCache.keys.removeAll { it.startsWith(prefix) }
            }
        }
    }

    /**
     * Unified single-flight token acquisition across every REST sync, lesson detail, and attachment
     * caller. Delegates to [DiaryOAuthManager] when bound so the whole app shares one per-account
     * lock and one session state machine; falls back to a per-account mutex in standalone tests.
     */
    protected suspend fun acquireValidTokens(
        account: DiaryAccountEntity,
        forceRefresh: Boolean = false,
        failedAccessToken: String? = null
    ): DiaryAuthExchangeResult {
        val manager = oauthManager
        if (manager != null) {
            return manager.refreshTokensSafely(
                accountId = account.id,
                providerId = descriptor.id,
                accountDisplayName = account.displayName,
                force = forceRefresh,
                failedAccessToken = failedAccessToken
            )
        }
        val auth = authProvider ?: return DiaryAuthExchangeResult.Failure(
            DiaryProviderError.AuthNotRegistered(
                descriptor.id,
                descriptor.availabilityNote,
                descriptor.officialAuthPageUrl.orEmpty()
            )
        )
        val mutex = accountRefreshMutexes.getOrPut(account.id) { Mutex() }
        return mutex.withLock {
            val current = when (val loaded = tokenStorage.loadTokensResult(account.id)) {
                is DiaryTokenLoadResult.Loaded -> loaded.tokens
                is DiaryTokenLoadResult.StorageError -> return@withLock DiaryAuthExchangeResult.Failure(
                    DiaryProviderError.ServiceUnavailable(loaded.reason, 503)
                )
                DiaryTokenLoadResult.Missing -> return@withLock DiaryAuthExchangeResult.Failure(
                    DiaryProviderError.Unauthorized("Токен доступа отсутствует. Повторите вход через официальную страницу сервиса.")
                )
            }
            val now = System.currentTimeMillis()
            if (failedAccessToken != null &&
                current.accessToken.isNotBlank() &&
                current.accessToken != failedAccessToken &&
                !current.isExpired(now)
            ) {
                return@withLock DiaryAuthExchangeResult.Success(current)
            }
            if (!forceRefresh && !current.isExpired(now)) {
                return@withLock DiaryAuthExchangeResult.Success(current)
            }
            when (val refreshed = auth.refreshAccessToken(current)) {
                is DiaryAuthExchangeResult.Success -> {
                    val saved = tokenStorage.saveTokensAtomic(
                        accountId = account.id,
                        tokens = refreshed.tokens,
                        expectedMinVersion = current.tokenVersion,
                        allowVersionReset = false
                    )
                    DiaryAuthExchangeResult.Success(saved)
                }
                is DiaryAuthExchangeResult.Failure -> refreshed
            }
        }
    }

    protected fun ensureAclActivated(accountId: String, tokens: DiaryOAuthTokens, subsystem: String) {
        if (activatedTokens[accountId] == tokens.accessToken) return
        val aclPath = if (tokens.isCollege) "api/profeducation/acl/v1/mod-acl/users/profile_info" else "api/ej/acl/v1/mod-acl/users/profile_info"
        val res = getJson(
            url = "$secondaryBaseUrl/$aclPath",
            tokens = tokens,
            subsystem = subsystem,
            includeRoleHeader = false
        )
        if (res is RestCallResult.Ok) {
            activatedTokens[accountId] = tokens.accessToken
        }
    }

    protected abstract val schoolApiBaseUrl: String
    protected abstract val secondaryBaseUrl: String
    protected abstract val supportsVisitsEndpoint: Boolean

    override suspend fun fetchBundle(
        account: DiaryAccountEntity,
        range: DiaryDateRange
    ): DiaryFetchResult = withContext(Dispatchers.IO) {
        val requestCounter = AtomicInteger(0)
        val auth = authProvider
            ?: return@withContext DiaryFetchResult.Failure(
                DiaryProviderError.AuthNotRegistered(descriptor.id, descriptor.availabilityNote, descriptor.officialAuthPageUrl.orEmpty())
            )
        if (auth.availability() != DiaryAuthCapability.AUTHORIZED_READY) {
            return@withContext DiaryFetchResult.Failure(
                DiaryProviderError.AuthNotRegistered(descriptor.id, auth.availabilityExplanation(), auth.officialPortalUrl)
            )
        }
        val initialLoad = tokenStorage.loadTokensResult(account.id)
        val preloaded = when (initialLoad) {
            is DiaryTokenLoadResult.Loaded -> initialLoad.tokens
            is DiaryTokenLoadResult.StorageError -> return@withContext DiaryFetchResult.Failure(
                DiaryProviderError.ServiceUnavailable(initialLoad.reason, 503)
            )
            DiaryTokenLoadResult.Missing -> return@withContext DiaryFetchResult.Failure(
                DiaryProviderError.Unauthorized("Токен доступа отсутствует. Повторите вход через официальную страницу сервиса.")
            )
        }
        var tokens = if (preloaded.isExpired()) {
            when (val acquired = acquireValidTokens(account, forceRefresh = false)) {
                is DiaryAuthExchangeResult.Success -> acquired.tokens
                is DiaryAuthExchangeResult.Failure -> return@withContext DiaryFetchResult.Failure(acquired.error)
            }
        } else {
            preloaded
        }
        val localStateMutex = Mutex()
        val activationMutex = Mutex()
        val refreshedInitially = tokens.accessToken != preloaded.accessToken

        suspend fun currentTokensSnapshot(): DiaryOAuthTokens = localStateMutex.withLock { tokens }

        val isCollege = tokens.isCollege
        val familyApiBase = if (isCollege) "$secondaryBaseUrl/api/profeducation" else schoolApiBaseUrl
        val aclPath = if (isCollege) "api/profeducation/acl/v1/mod-acl/users/profile_info" else "api/ej/acl/v1/mod-acl/users/profile_info"
        val aclSubsystem = if (isCollege) "familypom" else "familymp"
        val defaultSubsystem = if (isCollege) "familypom" else "familymp"
        val eventsPrefix = if (isCollege) "api/profeducation/eventcalendar" else "api/eventcalendar"
        val visitsUrlBase = if (isCollege) "$secondaryBaseUrl/api/profeducation/family/ispp/v1/visits" else "$schoolApiBaseUrl/family/mobile/v1/visits"

        suspend fun activateTokenIfNeeded(targetTokens: DiaryOAuthTokens, force: Boolean = false): DiaryOAuthTokens =
            activationMutex.withLock {
                val tokKey = targetTokens.accessToken
                if (!force && activatedTokens[account.id] == tokKey) {
                    return@withLock currentTokensSnapshot()
                }
                val infoRes = getJson(
                    url = "$secondaryBaseUrl/$aclPath",
                    tokens = targetTokens,
                    subsystem = aclSubsystem,
                    includeRoleHeader = false,
                    requestCounter = requestCounter
                )
                if (infoRes is RestCallResult.Ok) {
                    activatedTokens[account.id] = tokKey
                    val arr = infoRes.element as? JsonArray
                    val best = arr.orEmpty().mapNotNull { it as? JsonObject }.sortedBy { item ->
                        when {
                            item.scalar("type").equals("StudentProfile", ignoreCase = true) -> 0
                            item.scalar("type").equals("ParentProfile", ignoreCase = true) -> 1
                            else -> 2
                        }
                    }.firstOrNull()
                    val pid = best.scalar("id").orEmpty()
                    if (pid.isNotBlank() && pid != "0") {
                        val resolvedRole = when {
                            best.scalar("type").equals("ParentProfile", ignoreCase = true) -> "2"
                            isCollege -> "32"
                            else -> "1"
                        }
                        localStateMutex.withLock {
                            val latest = runCatching { tokenStorage.loadTokens(account.id) }.getOrNull() ?: tokens
                            if (latest.profileId != pid || latest.roleId != resolvedRole) {
                                val updated = latest.copy(profileId = pid, roleId = resolvedRole)
                                tokens = runCatching {
                                    tokenStorage.saveTokensAtomic(
                                        accountId = account.id,
                                        tokens = updated,
                                        expectedMinVersion = latest.tokenVersion,
                                        allowVersionReset = false
                                    )
                                }.getOrElse { updated }
                            } else {
                                tokens = latest
                            }
                        }
                    }
                }
                currentTokensSnapshot()
            }

        suspend fun executeWith401Retry(
            url: String,
            subsystem: String = "familymp",
            includeRoleHeader: Boolean = true,
            includeEventRole: Boolean = false,
            noCache: Boolean = false,
            clientType: String = "diary-mobile",
            cacheTtlMs: Long = 0L,
            callTimeoutMs: Long = 0L,
            allowReauthOnFailure: Boolean = true,
            cacheOnlyIfValid: ((JsonElement) -> Boolean)? = null
        ): RestCallResult {
            val cacheKey = "${account.id}|$url"
            val nowMs = System.currentTimeMillis()
            val cached = synchronized(responseCache) { responseCache.get(cacheKey) }
            if (cacheTtlMs > 0L && cached != null && (nowMs - cached.storedAtMs) < cacheTtlMs) {
                return RestCallResult.Ok(cached.element)
            }
            if (MeshAntiFraudGuard.isRateLimited(nowMs, host = url, accountId = account.id)) {
                return RestCallResult.Err(
                    DiaryProviderError.RateLimited("Превышен лимит запросов сервиса. Повторите позже.", 60)
                )
            }

            val tok1 = currentTokensSnapshot()
            val first = getJson(
                url = url,
                tokens = tok1,
                subsystem = subsystem,
                includeRoleHeader = includeRoleHeader,
                includeEventRole = includeEventRole,
                noCache = noCache,
                clientType = clientType,
                cached = cached,
                cacheKey = cacheKey,
                requestCounter = requestCounter,
                callTimeoutMs = callTimeoutMs,
                cacheOnlyIfValid = cacheOnlyIfValid
            )
            if (first is RestCallResult.Err && first.isHttp401) {
                // Optional enrichment/fallback endpoints (e.g. familyweb, per-lesson details, visits)
                // MUST NEVER force token rotation, wipe refresh tokens, or log the user out while the
                // current JWT is still unexpired and accepted by core endpoints.
                if (!allowReauthOnFailure && !tok1.isExpired(nowMs) &&
                    DiaryTokenUtils.isTokenValidAndNotExpired(tok1.accessToken, nowMs)
                ) {
                    return RestCallResult.Err(
                        DiaryProviderError.ServiceUnavailable(
                            "Сервер временно отклонил запрос к дополнительному разделу (HTTP 401).",
                            401
                        ),
                        isHttp401 = false
                    )
                }
                when (
                    val refreshed = acquireValidTokens(
                        account = account,
                        forceRefresh = allowReauthOnFailure,
                        failedAccessToken = tok1.accessToken
                    )
                ) {
                    is DiaryAuthExchangeResult.Success -> {
                        var freshTok = refreshed.tokens
                        localStateMutex.withLock { tokens = freshTok }
                        if (freshTok.accessToken != tok1.accessToken) {
                            freshTok = activateTokenIfNeeded(freshTok, force = true)
                        }
                        val retry = getJson(
                            url = url,
                            tokens = freshTok,
                            subsystem = subsystem,
                            includeRoleHeader = includeRoleHeader,
                            includeEventRole = includeEventRole,
                            noCache = noCache,
                            clientType = clientType,
                            cached = cached,
                            cacheKey = cacheKey,
                            requestCounter = requestCounter,
                            callTimeoutMs = callTimeoutMs,
                            cacheOnlyIfValid = cacheOnlyIfValid
                        )
                        // If a brand-new valid JWT still receives 401 on a specific endpoint, treat it as a
                        // transient endpoint rejection rather than forcing a global logout.
                        if (retry is RestCallResult.Err && retry.isHttp401 &&
                            (!allowReauthOnFailure || DiaryTokenUtils.isTokenValidAndNotExpired(freshTok.accessToken))
                        ) {
                            return RestCallResult.Err(
                                DiaryProviderError.ServiceUnavailable(
                                    "Сервер временно отклонил запрос к разделу (HTTP 401).",
                                    401
                                ),
                                isHttp401 = false
                            )
                        }
                        return retry
                    }
                    is DiaryAuthExchangeResult.Failure -> {
                        if (!allowReauthOnFailure && refreshed.error is DiaryProviderError.Unauthorized) {
                            return RestCallResult.Err(
                                DiaryProviderError.ServiceUnavailable(
                                    "Сервер временно отклонил запрос к дополнительному разделу (HTTP 401).",
                                    401
                                ),
                                isHttp401 = false
                            )
                        }
                        return RestCallResult.Err(
                            refreshed.error,
                            isHttp401 = allowReauthOnFailure && refreshed.error is DiaryProviderError.Unauthorized
                        )
                    }
                }
            }
            return first
        }

        // 0. Activate token via mod-acl/users/profile_info when Profile-Id is missing OR right after a proactive refresh
        if (currentTokensSnapshot().profileId.isBlank() || refreshedInitially) {
            activateTokenIfNeeded(currentTokensSnapshot(), force = refreshedInitially)
        }

        // Compute full academic ranges matching MESH Expressive so login immediately imports ALL grades, homework & schedule
        val today = if (descriptor.id == DiaryProviderId.MESH) LocalDate.now(meshScheduleZone) else LocalDate.now()
        val academicStartYear = if (today.monthValue >= 8) today.year else today.year - 1
        val marksFromStr = "$academicStartYear-08-01"
        val marksToStr = "${academicStartYear + 1}-08-31"
        val hwFromStr = (if (range.scheduleOnly) range.from else today.minusDays(60)).toString()
        val hwToStr = (if (range.scheduleOnly) range.to else today.plusDays(45)).toString()
        val visitsFromStr = today.minusDays(30).toString()
        val visitsToStr = today.toString()
        val fromStr = range.from.toString()
        val toStr = range.to.toString()

        // 1. Fetch profile (cached for 6 hours per account so routine syncs skip redundant /profile hits)
        val cachedProfile = profileCache[account.id]?.takeIf {
            (System.currentTimeMillis() - it.storedAtMs) < PROFILE_CACHE_TTL_MS
        }
        val profileObj = cachedProfile?.profileObj ?: run {
            var profileAttempt = executeWith401Retry("$familyApiBase/family/mobile/v1/profile", subsystem = defaultSubsystem)
            if (profileAttempt is RestCallResult.Err && (profileAttempt.isHttp401 || profileAttempt.isHttp403)) {
                activateTokenIfNeeded(currentTokensSnapshot(), force = true)
                profileAttempt = executeWith401Retry("$familyApiBase/family/mobile/v1/profile", subsystem = defaultSubsystem)
            }
            val resolvedProfile = when (val res = profileAttempt) {
                is RestCallResult.Ok -> {
                    val obj = res.element as? JsonObject
                    val hasBody = obj != null && (obj["children"] != null || obj["profile"] != null)
                    if (hasBody) obj
                    else (executeWith401Retry("$familyApiBase/family/web/v1/profile", subsystem = "familyweb", clientType = "web") as? RestCallResult.Ok)?.element as? JsonObject ?: obj
                }
                is RestCallResult.Err -> {
                    if (res.isHttp401 || res.error is DiaryProviderError.RateLimited || res.error is DiaryProviderError.NetworkUnavailable) {
                        lastSyncRequests.set(requestCounter.get())
                        return@withContext DiaryFetchResult.Failure(res.error)
                    }
                    when (val webRes = executeWith401Retry("$familyApiBase/family/web/v1/profile", subsystem = "familyweb", clientType = "web")) {
                        is RestCallResult.Ok -> webRes.element as? JsonObject
                        is RestCallResult.Err -> {
                            lastSyncRequests.set(requestCounter.get())
                            return@withContext DiaryFetchResult.Failure(webRes.error)
                        }
                    }
                }
            } ?: run {
                lastSyncRequests.set(requestCounter.get())
                return@withContext DiaryFetchResult.Failure(DiaryProviderError.InvalidFormat("Некорректный ответ профиля."))
            }
            profileCache[account.id] = CachedProfile(resolvedProfile, System.currentTimeMillis())
            resolvedProfile
        }

        val children = (profileObj["children"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val rootProfile = profileObj["profile"] as? JsonObject
        val child = children.firstOrNull { it.scalar("id") == account.externalStudentId }
            ?: children.singleOrNull()?.takeIf {
                account.externalStudentId == "primary" || account.externalStudentId == rootProfile.scalar("id") ||
                    account.externalStudentId == currentTokensSnapshot().profileId
            }
        if (children.isNotEmpty() && child == null) {
            return@withContext DiaryFetchResult.Failure(
                DiaryProviderError.InvalidFormat("Профиль ученика не найден в ответе дневника.")
            )
        }
        val studentId = child.scalar("id").orEmpty()
            .ifBlank { rootProfile.scalar("id").orEmpty() }
            .ifBlank { currentTokensSnapshot().profileId }
            .ifBlank { account.externalStudentId }
        val personId = child.scalar("contingent_guid").orEmpty()
            .ifBlank { DiaryTokenUtils.extractPersonGuid(currentTokensSnapshot().accessToken).orEmpty() }
        val contractId = child.scalar("contract_id").orEmpty()
        val displayName = listOf(
            child.scalar("last_name").orEmpty().ifBlank { rootProfile.scalar("last_name").orEmpty() },
            child.scalar("first_name").orEmpty().ifBlank { rootProfile.scalar("first_name").orEmpty() }
        ).filter { it.isNotBlank() }.joinToString(" ").ifBlank { account.displayName }

        val student = DiaryStudentProfile(
            externalStudentId = studentId.ifBlank { account.externalStudentId },
            displayName = displayName.ifBlank { descriptor.displayName },
            className = child.scalar("class_name").orEmpty(),
            schoolName = (child?.get("school") as? JsonObject).scalar("short_name").orEmpty(),
            regionLabel = descriptor.regionLabel
        )

        class MarksFeed(
            val result: RestCallResult,
            val rows: List<JsonElement>,
            val declaredTotal: Int?,
            val exhaustive: Boolean
        )

        class SubjectFeed(
            val result: RestCallResult,
            val rows: List<JsonElement>,
            val complete: Boolean,
            val triedWeb: Boolean = false
        )

        val fetchDeadlineMs = System.currentTimeMillis() + FETCH_SOFT_DEADLINE_MS
        fun gradeRequestTimeoutMs() = (fetchDeadlineMs - System.currentTimeMillis()).coerceIn(1L, 15_000L)

        // Follows server pagination. `exhaustive` is true only if every page succeeded, metadata was consistent
        // and no continuation (next / has_more) is left; anything else must never be used to delete cached marks.
        suspend fun fetchMarksFeed(
            firstUrl: String,
            subsystem: String,
            clientType: String,
            allowReauthOnFailure: Boolean = true
        ): MarksFeed {
            val origin = firstUrl.toHttpUrlOrNull()
            val rows = mutableListOf<JsonElement>()
            val visited = hashSetOf<String>()
            var firstResult: RestCallResult? = null
            var declaredTotal: Int? = null
            var exhaustive = false
            var url: String? = firstUrl
            var pages = 0
            while (url != null && pages < MAX_MARK_PAGES && System.currentTimeMillis() < fetchDeadlineMs && visited.add(url)) {
                pages++
                val res = executeWith401Retry(
                    url,
                    subsystem = subsystem,
                    noCache = true,
                    clientType = clientType,
                    allowReauthOnFailure = allowReauthOnFailure,
                    callTimeoutMs = gradeRequestTimeoutMs(),
                    cacheOnlyIfValid = { el -> readMeshGradePage(el)?.validMetadata == true }
                )
                if (firstResult == null) firstResult = res
                if (res !is RestCallResult.Ok) {
                    if (pages == 1) return MarksFeed(res, emptyList(), null, false)
                    break
                }
                val page = readMeshGradePage(res.element) ?: break
                rows.addAll(page.rows)
                if (!page.validMetadata) break
                if (page.total != null) {
                    if (declaredTotal != null && page.total != declaredTotal) break
                    declaredTotal = page.total
                }
                val next = page.next
                if (next != null) {
                    url = origin?.let { meshContinuation(it, next) }?.toString()
                    continue
                }
                if (page.hasMore == true) break
                val distinctIds = rows.mapNotNullTo(hashSetOf()) { (it as? JsonObject)?.meshMarkId() }
                exhaustive = (declaredTotal == null || declaredTotal == rows.size) && distinctIds.size == rows.size
                url = null
            }
            return MarksFeed(
                firstResult ?: RestCallResult.Ok(JsonArray(emptyList())),
                rows,
                declaredTotal,
                exhaustive
            )
        }

        suspend fun fetchSubjectPages(
            firstUrl: String,
            subsystem: String,
            clientType: String,
            gradeSummary: Boolean = false
        ): SubjectFeed {
            val origin = firstUrl.toHttpUrlOrNull()
            val visited = hashSetOf<String>()
            val rows = mutableListOf<JsonElement>()
            var firstResult: RestCallResult? = null
            var complete = false
            var declaredTotal: Int? = null
            var url: String? = firstUrl
            while (url != null && visited.size < MAX_MARK_PAGES && visited.add(url)) {
                if (gradeSummary && System.currentTimeMillis() >= fetchDeadlineMs) break
                val response = executeWith401Retry(
                    url,
                    subsystem = subsystem,
                    clientType = clientType,
                    noCache = gradeSummary,
                    allowReauthOnFailure = false,
                    callTimeoutMs = if (gradeSummary) gradeRequestTimeoutMs() else 0L,
                    cacheOnlyIfValid = { el ->
                        if (gradeSummary) readMeshGradePage(el, "subjects")?.validMetadata == true
                        else meshSubjectPage(el) != null
                    }
                )
                if (firstResult == null) firstResult = response
                if (response !is RestCallResult.Ok) {
                    return SubjectFeed(response, rows, false)
                }
                val page = if (gradeSummary) readMeshGradePage(response.element, "subjects")
                else meshSubjectPage(response.element)?.let { MeshGradePage(it.rows, null, it.next, null, true) }
                if (page == null) break
                rows.addAll(page.rows)
                if (!page.validMetadata) break
                if (page.total != null) {
                    if (declaredTotal != null && declaredTotal != page.total) break
                    declaredTotal = page.total
                }
                if (page.next == null) {
                    complete = page.hasMore != true && (declaredTotal == null || declaredTotal == rows.size)
                    break
                }
                url = origin?.let { meshSubjectContinuation(it, page.next) }?.toString()
            }
            val result = if (rows.isEmpty()) (firstResult ?: RestCallResult.Ok(JsonArray(emptyList())))
            else RestCallResult.Ok(JsonArray(rows))
            return SubjectFeed(result, rows, complete)
        }

        // 2–6. Fetch events, full-year marks, subject_marks/short, homeworks/short (expanding web ONLY if materials/ЦДЗ require it),
        //      academic periods & holidays (12h cached), and visits (30m cached) IN PARALLEL!
        val tokenBeforeParallel = currentTokensSnapshot().accessToken
        val parallelResult = coroutineScope {
            val eventsDef = async {
                if (personId.isBlank()) RestCallResult.Ok(JsonArray(emptyList()))
                else executeWith401Retry(
                    url = "$secondaryBaseUrl/$eventsPrefix/v1/api/events?person_ids=$personId&begin_date=$fromStr&end_date=$toStr&expand=homework,marks",
                    subsystem = defaultSubsystem,
                    includeEventRole = true
                )
            }
            val marksDef = async {
                if (range.scheduleOnly || studentId.isBlank()) {
                    MarksFeed(RestCallResult.Ok(JsonArray(emptyList())), emptyList(), null, false) to true
                } else {
                    val mobile = fetchMarksFeed(
                        "$familyApiBase/family/mobile/v1/marks?student_id=$studentId&from=$marksFromStr&to=$marksToStr",
                        defaultSubsystem, "diary-mobile"
                    )
                    val mobileResult = mobile.result
                    if (mobile.exhaustive) {
                        mobile to false
                    } else if (mobileResult is RestCallResult.Err && (mobileResult.isHttp401 || mobileResult.error is DiaryProviderError.RateLimited)) {
                        mobile to false
                    } else {
                        val web = fetchMarksFeed(
                            "$familyApiBase/family/web/v1/marks?student_id=$studentId&from=$marksFromStr&to=$marksToStr",
                            "familyweb", "web",
                            allowReauthOnFailure = false
                        )
                        val webIds = web.rows.mapNotNullTo(hashSetOf()) { (it as? JsonObject)?.meshMarkId() }
                        val chosen = when {
                            web.result !is RestCallResult.Ok -> mobile
                            web.exhaustive && mobile.rows.all { (it as? JsonObject)?.meshMarkId() in webIds } -> MarksFeed(
                                web.result,
                                mergeMarkArrays(JsonArray(mobile.rows), JsonArray(web.rows)),
                                web.declaredTotal,
                                true
                            )
                            else -> MarksFeed(
                                web.result,
                                mergeMarkArrays(JsonArray(mobile.rows), JsonArray(web.rows)),
                                null,
                                false
                            )
                        }
                        chosen to true
                    }
                }
            }
            val curriculumDef = async {
                if (!range.includeCurriculum || range.scheduleOnly || studentId.isBlank()) JsonArray(emptyList())
                else {
                    val feed = fetchSubjectPages("$familyApiBase/family/mobile/v1/subjects/list?student_id=$studentId",
                        defaultSubsystem, "diary-mobile")
                    JsonArray(feed.rows)
                }
            }
            suspend fun fetchSubjectMarksFeed(skipMobile: Boolean = false): SubjectFeed {
                val mobile = if (skipMobile) {
                    SubjectFeed(RestCallResult.Ok(JsonArray(emptyList())), emptyList(), false)
                } else {
                    fetchSubjectPages("$familyApiBase/family/mobile/v1/subject_marks/short?student_id=$studentId",
                        defaultSubsystem, "diary-mobile", gradeSummary = true)
                }
                if (!skipMobile && mobile.complete) return mobile
                val web = fetchSubjectPages("$familyApiBase/family/web/v1/subject_marks/short?student_id=$studentId",
                    "familyweb", "web", gradeSummary = true)
                if (mobile.rows.isEmpty() && web.result is RestCallResult.Ok) return SubjectFeed(web.result, web.rows, web.complete, triedWeb = true)
                if (web.rows.isEmpty()) return SubjectFeed(mobile.result, mobile.rows, mobile.complete, triedWeb = true)
                val mergedRows = mergeSubjectMarksArrays(JsonArray(mobile.rows), JsonArray(web.rows))
                return SubjectFeed(web.result, mergedRows, false, triedWeb = true)
            }
            val subjectMarksDef = async {
                if (range.scheduleOnly || studentId.isBlank()) SubjectFeed(RestCallResult.Ok(JsonArray(emptyList())), emptyList(), true, triedWeb = true)
                else fetchSubjectMarksFeed()
            }
            val homeworksShortDef = async {
                if (studentId.isBlank()) RestCallResult.Ok(JsonArray(emptyList()))
                else {
                    val mobile = executeWith401Retry(
                        url = "$familyApiBase/family/mobile/v1/homeworks/short?student_id=$studentId&from=$hwFromStr&to=$hwToStr&sort_column=date&sort_direction=asc",
                        subsystem = defaultSubsystem
                    )
                    if (mobile is RestCallResult.Ok && meshListPayload(mobile.element) != null) mobile
                    else executeWith401Retry(
                        url = "$familyApiBase/family/web/v1/homeworks/short?student_id=$studentId&from=$hwFromStr&to=$hwToStr&sort_column=date&sort_direction=asc",
                        subsystem = "familyweb",
                        clientType = "web",
                        allowReauthOnFailure = false
                    )
                }
            }
            suspend fun fetchPeriodsResult(): RestCallResult {
                val primary = executeWith401Retry(
                    url = "$familyApiBase/family/mobile/v1/periods_schedules?student_id=$studentId",
                    subsystem = defaultSubsystem,
                    cacheTtlMs = CALENDAR_CACHE_TTL_MS,
                    allowReauthOnFailure = false,
                    cacheOnlyIfValid = { el -> hasDatedPeriodSchedule(el) }
                )
                val primaryValid = primary is RestCallResult.Ok && hasDatedPeriodSchedule(primary.element)
                val primaryCount = if (primary is RestCallResult.Ok) countNonVacationSchedulePeriods(primary.element) else 0
                val primaryHasExplicitAttestation = primary is RestCallResult.Ok && hasExplicitAttestationSchedule(primary.element)
                if (primaryValid && (primaryCount < 5 || primaryHasExplicitAttestation)) {
                    return primary
                }
                val ejPrefix = if (isCollege) "$secondaryBaseUrl/api/profeducation" else "$schoolApiBaseUrl/ej"
                val ejRes = executeWith401Retry(
                    url = "$ejPrefix/core/family/v1/periods_schedules?student_profile_id=$studentId",
                    subsystem = defaultSubsystem,
                    cacheTtlMs = CALENDAR_CACHE_TTL_MS,
                    allowReauthOnFailure = false,
                    cacheOnlyIfValid = { el -> hasDatedPeriodSchedule(el) }
                )
                if (ejRes is RestCallResult.Ok && hasDatedPeriodSchedule(ejRes.element)) {
                    if (!primaryValid) return ejRes
                    val ejCount = countNonVacationSchedulePeriods(ejRes.element)
                    val ejHasExplicit = hasExplicitAttestationSchedule(ejRes.element)
                    if (ejHasExplicit || (ejCount in 2..4 && primaryCount >= 5)) {
                        return RestCallResult.Ok(
                            mergeAttestationAndVacations(ejRes.element, primary.element)
                        )
                    }
                }
                return primary
            }
            val periodsDef = async {
                if (range.scheduleOnly || studentId.isBlank()) RestCallResult.Ok(JsonArray(emptyList()))
                else fetchPeriodsResult()
            }
            val visitsDef = async {
                if (range.scheduleOnly || !supportsVisitsEndpoint || contractId.isBlank()) RestCallResult.Ok(JsonArray(emptyList()))
                else executeWith401Retry(
                    url = "$visitsUrlBase?contract_id=$contractId&from=$visitsFromStr&to=$visitsToStr",
                    subsystem = defaultSubsystem,
                    cacheTtlMs = VISITS_CACHE_TTL_MS,
                    allowReauthOnFailure = false
                )
            }

            val eventsRes = eventsDef.await()
            var (marksFeed, marksTriedWeb) = marksDef.await()
            var marksRes = marksFeed.result
            var subjectMarksFeed = subjectMarksDef.await()
            var subjectMarksRes = subjectMarksFeed.result
            var curriculum = curriculumDef.await()
            val hwShortRes = homeworksShortDef.await()
            var periodsRes = periodsDef.await()
            var visitsRes = visitsDef.await()

            // If a core endpoint rotated/refreshed the JWT during the parallel batch, retry optional endpoints
            // that failed with HTTP 401 on the stale token instead of silently returning empty grades/periods/visits.
            if (currentTokensSnapshot().accessToken != tokenBeforeParallel && !range.scheduleOnly && studentId.isNotBlank()) {
                val subject401 = (subjectMarksRes as? RestCallResult.Err)?.error?.let {
                    it is DiaryProviderError.Unauthorized || (it is DiaryProviderError.ServiceUnavailable && it.httpCode == 401)
                } == true
                if (subject401) {
                    subjectMarksFeed = fetchSubjectMarksFeed()
                    subjectMarksRes = subjectMarksFeed.result
                }
                val periods401 = (periodsRes as? RestCallResult.Err)?.error?.let {
                    it is DiaryProviderError.Unauthorized || (it is DiaryProviderError.ServiceUnavailable && it.httpCode == 401)
                } == true
                if (periods401) {
                    periodsRes = fetchPeriodsResult()
                }
                if (range.includeCurriculum && curriculum.isEmpty()) {
                    val retriedFeed = fetchSubjectPages(
                        "$familyApiBase/family/mobile/v1/subjects/list?student_id=$studentId",
                        defaultSubsystem,
                        "diary-mobile"
                    )
                    if (retriedFeed.rows.isNotEmpty()) curriculum = JsonArray(retriedFeed.rows)
                }
                val visits401 = (visitsRes as? RestCallResult.Err)?.error?.let {
                    it is DiaryProviderError.Unauthorized || (it is DiaryProviderError.ServiceUnavailable && it.httpCode == 401)
                } == true
                if (visits401 && supportsVisitsEndpoint && contractId.isNotBlank()) {
                    visitsRes = executeWith401Retry(
                        url = "$visitsUrlBase?contract_id=$contractId&from=$visitsFromStr&to=$visitsToStr",
                        subsystem = defaultSubsystem,
                        cacheTtlMs = VISITS_CACHE_TTL_MS,
                        allowReauthOnFailure = false
                    )
                }
            }

            val coreResults = listOf(eventsRes, marksRes, subjectMarksRes, hwShortRes)
            val coreErrors = coreResults.filterIsInstance<RestCallResult.Err>()
            if (coreErrors.size == coreResults.size) {
                val firstErr = coreErrors.firstOrNull { it.error is DiaryProviderError.Unauthorized } ?: coreErrors.first()
                return@coroutineScope Result.failure<ParallelFetchPayload>(DiaryFetchAbortException(firstErr.error))
            }
            listOf(eventsRes, marksRes).forEach { r ->
                if (r is RestCallResult.Err && (r.error is DiaryProviderError.Unauthorized || r.error is DiaryProviderError.RateLimited)) {
                    return@coroutineScope Result.failure<ParallelFetchPayload>(
                        DiaryFetchAbortException(r.error)
                    )
                }
            }

            val eventPayload = (eventsRes as? RestCallResult.Ok)?.element?.let { meshListPayload(it, requireComplete = range.scheduleOnly) }
            val eventsArray = eventPayload ?: JsonArray(emptyList())
            // If mobile subject_marks/short returned empty [] while /marks has grades, check web subject_marks/short too.
            if (!range.scheduleOnly && studentId.isNotBlank() && !subjectMarksFeed.triedWeb &&
                subjectMarksFeed.rows.isEmpty() && marksFeed.rows.isNotEmpty() &&
                System.currentTimeMillis() < fetchDeadlineMs
            ) {
                val webSubjects = fetchSubjectMarksFeed(skipMobile = true)
                if (webSubjects.rows.isNotEmpty()) {
                    subjectMarksFeed = webSubjects
                    subjectMarksRes = webSubjects.result
                }
            }
            val rawSubjectMarks = JsonArray(subjectMarksFeed.rows)
            val mobileMarkIdsBySubject = marksFeed.rows.filterIsInstance<JsonObject>()
                .filter { it.meshStudentMatches(studentId) && (it["value"] as? JsonPrimitive).meshMarkValue() != null }
                .groupBy { it.meshSubjectId() }
                .mapValues { (_, rows) -> rows.mapNotNull { it.meshMarkId() }.toSet() }
            val mobileAllMarkIds = mobileMarkIdsBySubject.values.flatten().toSet()
            val subjectMarksShowMissingMarks = rawSubjectMarks.any { el ->
                val o = el as? JsonObject ?: return@any false
                if (!o.meshStudentMatches(studentId)) return@any false
                val sid = o.meshSubjectId()
                val rawIds = sid?.let { mobileMarkIdsBySubject[it] }.orEmpty()
                val declared = o.scalar("count")?.toIntOrNull() ?: 0
                val periodSum = periodDeclaredSum(o)
                val summaryIds = meshSubjectMarkIds(JsonArray(listOf(o)), studentId, Long.MIN_VALUE..Long.MAX_VALUE)
                declared > rawIds.size || periodSum > rawIds.size || !mobileAllMarkIds.containsAll(summaryIds)
            }
            if (!range.scheduleOnly && studentId.isNotBlank() && !marksTriedWeb &&
                System.currentTimeMillis() < fetchDeadlineMs && subjectMarksShowMissingMarks
            ) {
                val webMarks = fetchMarksFeed(
                    "$familyApiBase/family/web/v1/marks?student_id=$studentId&from=$marksFromStr&to=$marksToStr",
                    "familyweb", "web",
                    allowReauthOnFailure = false
                )
                if (webMarks.result is RestCallResult.Ok && webMarks.rows.isNotEmpty()) {
                    val webIds = webMarks.rows.mapNotNullTo(hashSetOf()) { (it as? JsonObject)?.meshMarkId() }
                    val mergedMarks = mergeMarkArrays(JsonArray(marksFeed.rows), JsonArray(webMarks.rows))
                    val webCoversMobile = marksFeed.rows.all { (it as? JsonObject)?.meshMarkId() in webIds }
                    marksFeed = if (webMarks.exhaustive && webCoversMobile) {
                        MarksFeed(webMarks.result, mergedMarks, webMarks.declaredTotal, true)
                    } else {
                        MarksFeed(webMarks.result, mergedMarks, null, false)
                    }
                    marksRes = webMarks.result
                }
            }
            val marksArray = JsonArray(marksFeed.rows)
            val expandedGrades = async {
                // Enrich any subjects where subject_marks/short truncated marks or omitted periods (matching MESH Expressive)
                var allExpandedOk = true
                val subjectMarksArray = if (studentId.isNotBlank() && rawSubjectMarks.isNotEmpty()) {
                    val rawIdsBySubject = marksArray.filterIsInstance<JsonObject>()
                        .filter { it.meshStudentMatches(studentId) && (it["value"] as? JsonPrimitive).meshMarkValue() != null }
                        .groupBy { it.meshSubjectId() }
                        .mapValues { (_, rows) -> rows.mapNotNull { it.meshMarkId() }.toSet() }
                    fun subjectCount(obj: JsonObject): Int = obj.scalar("count")?.toIntOrNull() ?: 0
                    fun knownMarkCount(obj: JsonObject, sid: String): Int =
                        (rawIdsBySubject[sid].orEmpty() + meshSubjectMarkIds(
                            JsonArray(listOf(obj)), studentId, Long.MIN_VALUE..Long.MAX_VALUE
                        )).size
                    val idsToExpand = rawSubjectMarks.mapNotNull { el ->
                        val obj = el as? JsonObject ?: return@mapNotNull null
                        if (!obj.meshStudentMatches(studentId)) return@mapNotNull null
                        val sid = obj.meshSubjectId().orEmpty()
                        if (sid.isBlank() || sid == "0") return@mapNotNull null
                        val declared = subjectCount(obj)
                        val shortCount = (obj["marks"] as? JsonArray)?.size ?: 0
                        val rawCount = rawIdsBySubject[sid]?.size ?: 0
                        val periodsArr = obj["periods"] as? JsonArray
                        val periodsEmpty = periodsArr.isNullOrEmpty()
                        val periodTruncated = periodsArr?.any { pEl ->
                            val p = pEl as? JsonObject ?: return@any false
                            val pDeclared = subjectCount(p)
                            val pMarks = (p["marks"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                                .mapNotNull { it.meshMarkId() }.distinct().size
                            pDeclared > pMarks
                        } == true
                        val hasAnyData = declared > 0 || shortCount > 0 || !periodsEmpty
                        val needsFull = declared > knownMarkCount(obj, sid) ||
                            periodTruncated ||
                            (isCollege && (shortCount >= 5 || periodsEmpty)) ||
                            (periodsEmpty && declared > 0) ||
                            (rawCount == 0 && (periodsArr?.size ?: 0) <= 1 && hasAnyData)
                        if (needsFull) sid else null
                    }.distinct()
                    if (idsToExpand.isEmpty()) rawSubjectMarks
                    else {
                        val shortBySubject = rawSubjectMarks.filterIsInstance<JsonObject>()
                            .filter { it.meshStudentMatches(studentId) }.groupBy { it.meshSubjectId() }
                        // No arbitrary cap: every subject that needs a full history is expanded (bounded concurrency).
                        val expandedMap = idsToExpand.chunked(SUBJECT_EXPAND_PARALLELISM).flatMap { chunk -> chunk.map { sid ->
                            async {
                                if (System.currentTimeMillis() >= fetchDeadlineMs) return@async null
                                fun validatedBody(result: RestCallResult) =
                                    (result as? RestCallResult.Ok)?.element?.let(::unwrapSubjectMarksObject)
                                        ?.takeIf { it.meshStudentMatches(studentId) && (it.meshSubjectId() ?: sid) == sid }
                                val originals = shortBySubject[sid].orEmpty()
                                fun enoughMarks(body: JsonObject) = originals.all { short ->
                                    val combined = mergeSubjectMarksObject(short, body)
                                    val expected = maxOf(
                                        subjectCount(short),
                                        subjectCount(body),
                                        periodDeclaredSum(short),
                                        periodDeclaredSum(body),
                                        periodDeclaredSum(combined)
                                    )
                                    knownMarkCount(combined, sid) >= expected
                                }
                                val mobile = executeWith401Retry(
                                    url = "$familyApiBase/family/mobile/v1/subject_marks/for_subject?student_id=$studentId&subject_id=$sid",
                                    subsystem = defaultSubsystem,
                                    noCache = true,
                                    callTimeoutMs = gradeRequestTimeoutMs(),
                                    cacheOnlyIfValid = { unwrapSubjectMarksObject(it) != null },
                                    allowReauthOnFailure = false
                                )
                                val mobileObj = validatedBody(mobile)
                                val mobileHasContent = mobileObj != null && (
                                    (mobileObj["marks"] as? JsonArray)?.isNotEmpty() == true ||
                                        (mobileObj["periods"] as? JsonArray)?.isNotEmpty() == true
                                    )
                                val resolvedObj = if ((mobileHasContent && enoughMarks(checkNotNull(mobileObj))) ||
                                    System.currentTimeMillis() >= fetchDeadlineMs
                                ) mobileObj else {
                                    val web = executeWith401Retry(
                                        url = "$familyApiBase/family/web/v1/subject_marks/for_subject?student_id=$studentId&subject_id=$sid",
                                        subsystem = "familyweb",
                                        noCache = true,
                                        clientType = "web",
                                        callTimeoutMs = gradeRequestTimeoutMs(),
                                        cacheOnlyIfValid = { unwrapSubjectMarksObject(it) != null },
                                        allowReauthOnFailure = false
                                    )
                                    val webObj = validatedBody(web)
                                    if (mobileObj != null && webObj != null) mergeSubjectMarksObject(mobileObj, webObj)
                                    else webObj ?: mobileObj
                                }
                                resolvedObj?.let { sid to (it to enoughMarks(it)) }
                            }
                        }.awaitAll() }.filterNotNull().toMap()
                        allExpandedOk = idsToExpand.all { expandedMap[it]?.second == true }
                        JsonArray(rawSubjectMarks.map { el ->
                            val obj = el as? JsonObject ?: return@map el
                            val sid = obj.meshSubjectId().orEmpty()
                            val expanded = expandedMap[sid]?.first ?: return@map obj
                            mergeSubjectMarksObject(obj, expanded)
                        })
                    }
                } else rawSubjectMarks
                subjectMarksArray to allExpandedOk
            }
            val shortHwBody = (hwShortRes as? RestCallResult.Ok)?.element
            val shortHwComplete = shortHwBody?.let { meshListPayload(it, requireComplete = true) }
            val shortHwArray = shortHwBody?.let { meshListPayload(it) } ?: JsonArray(emptyList())
            val visitsArray = (visitsRes as? RestCallResult.Ok)?.element?.let { (it as? JsonObject)?.get("payload") as? JsonArray } ?: JsonArray(emptyList())
            val periodsSchedulesArray = (periodsRes as? RestCallResult.Ok)?.element?.let(::unwrapPeriodsSchedules) ?: JsonArray(emptyList())

            // Fetch full web/v1/homeworks whenever short items indicate missing attachments/ЦДЗ materials or lack URLs.
            val needsFullWebHw = !isCollege && studentId.isNotBlank() && (
                (range.scheduleOnly && shortHwComplete.isNullOrEmpty()) || shortHwArray.any { el ->
                val obj = el as? JsonObject ?: return@any false
                val expectsMaterials = listOf(
                    "materials_amount", "materials_count", "additional_materials_count",
                    "tests_count", "cdz_count", "has_materials", "is_digital", "is_digital_homework",
                    "has_digital_homework", "has_test", "tests", "test_spec_binding", "is_cdz"
                ).any { field ->
                    val raw = obj[field]?.toString()?.trim()?.lowercase()
                    raw != null && raw !in setOf("{}", "[]", "null", "0", "false", "\"\"")
                }
                val hasUnresolvedFiles = !(obj["attachment_ids"] as? JsonArray).isNullOrEmpty() &&
                    (obj["attachments"] as? JsonArray).isNullOrEmpty()
                val shortMaterials = obj["materials"] as? JsonArray
                val materialMissingUrl = shortMaterials != null && shortMaterials.any { mEl ->
                    val m = mEl as? JsonObject ?: return@any false
                    val direct = listOf("url", "launch_url", "link", "activity_url").any { !m.scalar(it).isNullOrBlank() }
                    val inUrls = !(m["urls"] as? JsonArray).isNullOrEmpty()
                    !direct && !inUrls
                }
                val kindIsDigital = listOf("type", "homework_type").any { k ->
                    obj.scalar(k)?.lowercase()?.let { it.contains("test") || it.contains("cdz") || it.contains("digital") } == true
                }
                hasUnresolvedFiles || materialMissingUrl || ((expectsMaterials || kindIsDigital) && shortMaterials.isNullOrEmpty())
            })
            val fullHwBody = if (needsFullWebHw) {
                val webHwRes = executeWith401Retry(
                    url = "$familyApiBase/family/web/v1/homeworks?student_id=$studentId&from=$hwFromStr&to=$hwToStr",
                    subsystem = "familyweb",
                    clientType = "web",
                    allowReauthOnFailure = false
                )
                (webHwRes as? RestCallResult.Ok)?.element
            } else null
            val fullHwComplete = fullHwBody?.let { meshListPayload(it, requireComplete = true) }
            val webHwArray = fullHwBody?.let { meshListPayload(it) } ?: JsonArray(emptyList())

            // Calendar entries (especially for past dates) may omit teacher names or only include teacher_id / homework count.
            val eventsByDate = eventsArray.filterIsInstance<JsonObject>().groupBy { obj ->
                OctoDiaryCompatibleParser.meshScheduleDate(obj.scalar("start_at").orEmpty(), descriptor.id).orEmpty()
            }
            val datesToEnrich = if (studentId.isBlank()) emptyList() else eventsArray.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                if (obj.scalar("subject_name").isNullOrBlank() && obj.meshSubjectId() == null) return@mapNotNull null
                val homework = obj["homework"] as? JsonObject
                val needsAssignments = (homework?.scalar("total_count")?.toIntOrNull() ?: 0) > 0 &&
                    (homework?.get("entries") as? JsonArray).isNullOrEmpty()
                val needsClassification = range.scheduleOnly && descriptor.id == DiaryProviderId.MESH &&
                    OctoDiaryCompatibleParser.activityKind(obj) == null
                if (!needsAssignments && !needsClassification && OctoDiaryCompatibleParser.extractTeacherFullName(obj).isNotBlank()) {
                    return@mapNotNull null
                }
                OctoDiaryCompatibleParser.meshScheduleDate(obj.scalar("start_at").orEmpty(), descriptor.id)
            }.distinct()

            fun extractActivities(payload: JsonElement?, dateStr: String): List<JsonElement> {
                val rootObj = payload as? JsonObject
                val acts = (rootObj?.get("activities") as? JsonArray)
                    ?: ((rootObj?.get("payload") as? JsonObject)?.get("activities") as? JsonArray)
                    ?: payload?.let { meshListPayload(it) }
                return acts.orEmpty().map { OctoDiaryCompatibleParser.stampDateOnScheduleItem(it, dateStr) }
            }

            fun hasTeacherInfo(items: List<JsonElement>): Boolean = items.any { el ->
                val obj = el as? JsonObject ?: return@any false
                val lesson = (obj["lesson"] as? JsonObject) ?: obj
                OctoDiaryCompatibleParser.extractTeacherFullName(lesson).isNotBlank() ||
                    OctoDiaryCompatibleParser.extractTeacherFullName(obj).isNotBlank()
            }

            val enrichDeadlineMs = System.currentTimeMillis() + ENRICHMENT_TIME_BUDGET_MS
            val dailySchedule = run {
                if (datesToEnrich.isEmpty()) JsonArray(emptyList())
                else {
                    val fetchedItems = mutableListOf<JsonElement>()
                    for (dates in datesToEnrich.chunked(4)) {
                        if (System.currentTimeMillis() >= enrichDeadlineMs ||
                            (descriptor.id == DiaryProviderId.MESH && MeshAntiFraudGuard.isRateLimited())
                        ) break
                        fetchedItems += dates.map { dateStr ->
                            async {
                                val combined = mutableListOf<JsonElement>()
                                val dayEventsNeedingTeacher = eventsByDate[dateStr].orEmpty().count { ev ->
                                    (ev.scalar("subject_name")?.isNotBlank() == true || ev.meshSubjectId() != null) &&
                                        OctoDiaryCompatibleParser.extractTeacherFullName(ev).isBlank()
                                }
                                val mobileRes = executeWith401Retry(
                                    url = "$familyApiBase/family/mobile/v1/schedule?student_id=$studentId&date=$dateStr",
                                    subsystem = defaultSubsystem,
                                    cacheTtlMs = SCHEDULE_DETAIL_CACHE_TTL_MS,
                                    callTimeoutMs = 10_000L,
                                    allowReauthOnFailure = false,
                                    cacheOnlyIfValid = { el ->
                                        val acts = extractActivities(el, dateStr)
                                        acts.isNotEmpty() && (dayEventsNeedingTeacher == 0 || hasTeacherInfo(acts))
                                    }
                                )
                                val mobileItems = extractActivities((mobileRes as? RestCallResult.Ok)?.element, dateStr)
                                combined += mobileItems

                                // Fallback 1: Web schedule endpoint (often returns historical past-lesson teachers when mobile omits them)
                                val mobileResolvedTeachers = mobileItems.filterIsInstance<JsonObject>().count { item ->
                                    val lesson = (item["lesson"] as? JsonObject) ?: item
                                    OctoDiaryCompatibleParser.extractTeacherFullName(lesson).isNotBlank() ||
                                        OctoDiaryCompatibleParser.extractTeacherFullName(item).isNotBlank()
                                }
                                val needsFallback = dayEventsNeedingTeacher > 0 &&
                                    (mobileRes !is RestCallResult.Ok || mobileResolvedTeachers < dayEventsNeedingTeacher)
                                if (needsFallback && System.currentTimeMillis() < enrichDeadlineMs) {
                                    val webRes = executeWith401Retry(
                                        url = "$familyApiBase/family/web/v1/schedule?student_id=$studentId&date=$dateStr",
                                        subsystem = "familyweb",
                                        clientType = "web",
                                        cacheTtlMs = SCHEDULE_DETAIL_CACHE_TTL_MS,
                                        callTimeoutMs = 10_000L,
                                        allowReauthOnFailure = false,
                                        cacheOnlyIfValid = { el -> hasTeacherInfo(extractActivities(el, dateStr)) }
                                    )
                                    val webItems = extractActivities((webRes as? RestCallResult.Ok)?.element, dateStr)
                                    combined += webItems

                                    // Fallback 2: Dedicated lesson_schedule_items date listing for past/current/future МЭШ lessons
                                    val totalResolved = combined.filterIsInstance<JsonObject>().count { item ->
                                        val lesson = (item["lesson"] as? JsonObject) ?: item
                                        OctoDiaryCompatibleParser.extractTeacherFullName(lesson).isNotBlank() ||
                                            OctoDiaryCompatibleParser.extractTeacherFullName(item).isNotBlank()
                                    }
                                    if (descriptor.id == DiaryProviderId.MESH &&
                                        totalResolved < dayEventsNeedingTeacher &&
                                        System.currentTimeMillis() < enrichDeadlineMs
                                    ) {
                                        val personParam = if (personId.isNotBlank()) "&person_id=$personId" else ""
                                        val itemsRes = executeWith401Retry(
                                            url = "$familyApiBase/family/mobile/v1/lesson_schedule_items?student_id=$studentId$personParam&date=$dateStr",
                                            subsystem = defaultSubsystem,
                                            cacheTtlMs = SCHEDULE_DETAIL_CACHE_TTL_MS,
                                            callTimeoutMs = 10_000L,
                                            allowReauthOnFailure = false,
                                            cacheOnlyIfValid = { el -> hasTeacherInfo(extractActivities(el, dateStr)) }
                                        )
                                        combined += extractActivities((itemsRes as? RestCallResult.Ok)?.element, dateStr)
                                    }
                                }
                                combined
                            }
                        }.awaitAll().flatten()
                    }
                    JsonArray(fetchedItems)
                }
            }

            // Enrich any remaining teacherless lessons (past, current, and future uniformly) via per-item detail endpoints
            val detailedSchedule = if (descriptor.id == DiaryProviderId.MESH && studentId.isNotBlank()) {
                val namedIds = dailySchedule.filterIsInstance<JsonObject>().mapNotNull { item ->
                    val lesson = (item["lesson"] as? JsonObject) ?: item
                    val id = lesson.firstValidNumericId("schedule_item_id", "id")
                        ?: item.firstValidNumericId("schedule_item_id", "id")
                    id?.takeIf {
                        OctoDiaryCompatibleParser.extractTeacherFullName(lesson).isNotBlank() ||
                            OctoDiaryCompatibleParser.extractTeacherFullName(item).isNotBlank()
                    }
                }.toSet()
                val namedSlots = dailySchedule.filterIsInstance<JsonObject>().mapNotNull { item ->
                    val lesson = (item["lesson"] as? JsonObject) ?: item
                    val hasName = OctoDiaryCompatibleParser.extractTeacherFullName(lesson).isNotBlank() ||
                        OctoDiaryCompatibleParser.extractTeacherFullName(item).isNotBlank()
                    if (!hasName) return@mapNotNull null
                    val d = item.scalar("date").orEmpty().ifBlank { lesson.scalar("date").orEmpty() }
                    val t = item.scalar("begin_time").orEmpty().ifBlank { lesson.scalar("begin_time").orEmpty() }
                    val s = lesson.meshSubjectId() ?: item.meshSubjectId() ?: ""
                    if (d.isNotBlank() && t.isNotBlank()) "$d|$t|$s" else null
                }.toSet()
                data class DetailRequest(val itemId: String, val dateIso: String?, val startAt: String?)
                val needDetails = eventsArray.filterIsInstance<JsonObject>().mapNotNull { event ->
                    if (OctoDiaryCompatibleParser.extractTeacherFullName(event).isNotBlank()) return@mapNotNull null
                    val id = event.firstValidNumericId("schedule_item_id", "lesson_id", "source_id") ?: return@mapNotNull null
                    if (id in namedIds) return@mapNotNull null
                    val startAt = event.scalar("start_at")
                    val dateIso = OctoDiaryCompatibleParser.meshScheduleDate(startAt.orEmpty(), descriptor.id)
                    val subjId = event.meshSubjectId().orEmpty()
                    val hm = startAt?.substringAfter('T', "")?.take(5).orEmpty()
                    if (dateIso != null && hm.isNotBlank() && "$dateIso|$hm|$subjId" in namedSlots) return@mapNotNull null
                    DetailRequest(id, dateIso, startAt)
                }.distinctBy { it.itemId }

                val collectedDetails = mutableListOf<JsonObject>()
                for (chunk in needDetails.chunked(4)) {
                    if (System.currentTimeMillis() >= enrichDeadlineMs || MeshAntiFraudGuard.isRateLimited()) break
                    collectedDetails += chunk.map { req ->
                        async {
                            val id = req.itemId
                            fun extractValidLesson(res: RestCallResult): JsonObject? {
                                val root = (res as? RestCallResult.Ok)?.element as? JsonObject ?: return null
                                val lesson = (root["lesson"] as? JsonObject) ?: root
                                val returnedId = lesson.scalar("id")?.takeIf { it.isNotBlank() && it != "0" }
                                if (returnedId != null && returnedId != id) return null
                                if (!lesson.meshStudentMatches(studentId)) return null
                                val enriched = LinkedHashMap<String, JsonElement>(lesson)
                                enriched["schedule_item_id"] = JsonPrimitive(id)
                                if (req.dateIso != null && lesson.scalar("date").isNullOrBlank()) {
                                    enriched["date"] = JsonPrimitive(req.dateIso)
                                }
                                if (!req.startAt.isNullOrBlank() && lesson.scalar("start_at").isNullOrBlank()) {
                                    enriched["start_at"] = JsonPrimitive(req.startAt)
                                }
                                return JsonObject(enriched)
                            }

                            // Primary official МЭШ detail endpoint (verified in OctoDiary & MESH Expressive)
                            val primaryUrl = "$familyApiBase/family/mobile/v1/lesson_schedule_items/$id?student_id=$studentId&type=OO"
                            val primaryRes = executeWith401Retry(
                                url = primaryUrl,
                                subsystem = defaultSubsystem,
                                cacheTtlMs = SCHEDULE_DETAIL_CACHE_TTL_MS,
                                callTimeoutMs = 10_000L,
                                allowReauthOnFailure = false,
                                cacheOnlyIfValid = { el ->
                                    val obj = (el as? JsonObject) ?: return@executeWith401Retry false
                                    val l = (obj["lesson"] as? JsonObject) ?: obj
                                    OctoDiaryCompatibleParser.extractTeacherFullName(l).isNotBlank()
                                }
                            )
                            val primaryLesson = extractValidLesson(primaryRes)
                            if (primaryLesson != null && OctoDiaryCompatibleParser.extractTeacherFullName(primaryLesson).isNotBlank()) {
                                return@async primaryLesson
                            }
                            if (System.currentTimeMillis() >= enrichDeadlineMs) return@async primaryLesson

                            // Secondary legacy detail endpoint fallback
                            val legacyUrl = "$familyApiBase/family/mobile/v1/student/$studentId/lesson_schedule_item/$id"
                            val legacyRes = executeWith401Retry(
                                url = legacyUrl,
                                subsystem = defaultSubsystem,
                                cacheTtlMs = SCHEDULE_DETAIL_CACHE_TTL_MS,
                                callTimeoutMs = 10_000L,
                                allowReauthOnFailure = false,
                                cacheOnlyIfValid = { el ->
                                    val obj = (el as? JsonObject) ?: return@executeWith401Retry false
                                    val l = (obj["lesson"] as? JsonObject) ?: obj
                                    OctoDiaryCompatibleParser.extractTeacherFullName(l).isNotBlank()
                                }
                            )
                            extractValidLesson(legacyRes) ?: primaryLesson
                        }
                    }.awaitAll().filterNotNull()
                }
                collectedDetails
            } else emptyList()
            val scheduleItemsBase = dailySchedule + detailedSchedule
            // Enrich teachers for marks outside the current 2-week window ONLY when the mark explicitly references
            // a server lesson ID (preserving the 7-call cold sync budget and avoiding HTTP 429; unlinked past grades
            // fetch their exact week lazily on GradeDetailScreen via syncScheduleWeek).
            val gradeTeacherItems = if (descriptor.id == DiaryProviderId.MESH && !range.scheduleOnly &&
                studentId.isNotBlank() && marksArray.isNotEmpty() &&
                !MeshAntiFraudGuard.isRateLimited() && System.currentTimeMillis() < enrichDeadlineMs
            ) {
                val eventCoveredIds = eventsArray.filterIsInstance<JsonObject>().mapNotNull { ev ->
                    ev.firstValidNumericId("schedule_item_id", "lesson_id", "source_id")
                }.toSet() + scheduleItemsBase.filterIsInstance<JsonObject>().mapNotNull { item ->
                    val lesson = (item["lesson"] as? JsonObject) ?: item
                    val hasT = OctoDiaryCompatibleParser.extractTeacherFullName(lesson).isNotBlank() ||
                        OctoDiaryCompatibleParser.extractTeacherFullName(item).isNotBlank()
                    if (!hasT) null else lesson.firstValidNumericId("schedule_item_id", "id") ?: item.firstValidNumericId("schedule_item_id", "id")
                }.toSet()
                val markLessonRequests = marksArray.filterIsInstance<JsonObject>().mapNotNull { m ->
                    if (!m.meshStudentMatches(studentId) ||
                        (m["value"] as? JsonPrimitive).meshMarkValue() == null ||
                        OctoDiaryCompatibleParser.extractMarkTeacherFullName(m).isNotBlank()
                    ) return@mapNotNull null
                    val id = m.firstValidNumericId("lesson_schedule_item_id", "schedule_item_id", "lesson_id", "schedule_lesson_id")
                        ?.takeIf { it !in eventCoveredIds } ?: return@mapNotNull null
                    val dateIso = m.meshMarkDay()?.let(LocalDate::ofEpochDay)?.toString()
                    id to dateIso
                }.distinctBy { it.first }.take(MAX_GRADE_TEACHER_DETAILS)
                val collected = mutableListOf<JsonElement>()
                for (chunk in markLessonRequests.chunked(4)) {
                    if (System.currentTimeMillis() >= enrichDeadlineMs || MeshAntiFraudGuard.isRateLimited()) break
                    collected += chunk.map { (id, dateIso) ->
                        async {
                            val res = executeWith401Retry(
                                url = "$familyApiBase/family/mobile/v1/lesson_schedule_items/$id?student_id=$studentId&type=OO",
                                subsystem = defaultSubsystem,
                                cacheTtlMs = CALENDAR_CACHE_TTL_MS,
                                callTimeoutMs = 8_000L,
                                allowReauthOnFailure = false,
                                cacheOnlyIfValid = { el ->
                                    val obj = el as? JsonObject ?: return@executeWith401Retry false
                                    val l = (obj["lesson"] as? JsonObject) ?: obj
                                    OctoDiaryCompatibleParser.extractTeacherFullName(l).isNotBlank()
                                }
                            )
                            val root = (res as? RestCallResult.Ok)?.element as? JsonObject ?: return@async null
                            val lesson = (root["lesson"] as? JsonObject) ?: root
                            val returnedId = lesson.scalar("id")?.takeIf { it.isNotBlank() && it != "0" }
                            if (returnedId != null && returnedId != id) return@async null
                            if (!lesson.meshStudentMatches(studentId)) return@async null
                            if (OctoDiaryCompatibleParser.extractTeacherFullName(lesson).isBlank()) return@async null
                            val enriched = LinkedHashMap<String, JsonElement>(lesson)
                            enriched["schedule_item_id"] = JsonPrimitive(id)
                            if (dateIso != null && lesson.scalar("date").isNullOrBlank()) enriched["date"] = JsonPrimitive(dateIso)
                            JsonObject(enriched)
                        }
                    }.awaitAll().filterNotNull()
                }
                collected
            } else emptyList()
            val scheduleItemsArray = JsonArray(scheduleItemsBase + gradeTeacherItems)

            // Merge short & full web homeworks (preferring full web items when matching by id so materials/ЦДЗ stay intact)
            val mergedHw = if (webHwArray.isEmpty()) shortHwArray
            else if (shortHwArray.isEmpty()) webHwArray
            else {
                val map = linkedMapOf<String, JsonElement>()
                shortHwArray.forEachIndexed { idx, el ->
                    val obj = el as? JsonObject ?: return@forEachIndexed
                    val id = obj.scalar("homework_entry_student_id").orEmpty()
                        .ifBlank { obj.scalar("homework_entry_id").orEmpty() }
                        .ifBlank { obj.scalar("homework_id").orEmpty() }
                        .ifBlank { obj.scalar("id").orEmpty() }.ifBlank { "short-$idx" }
                    map[id] = obj
                }
                webHwArray.forEachIndexed { idx, el ->
                    val obj = el as? JsonObject ?: return@forEachIndexed
                    val id = obj.scalar("homework_entry_student_id").orEmpty()
                        .ifBlank { obj.scalar("homework_entry_id").orEmpty() }
                        .ifBlank { obj.scalar("homework_id").orEmpty() }
                        .ifBlank { obj.scalar("id").orEmpty() }.ifBlank { "web-$idx" }
                    val short = map[id] as? JsonObject
                    if (short == null) {
                        map[id] = obj
                    } else {
                        val merged = (short + obj.filterValues { it !is JsonNull }).toMutableMap()
                        for (field in listOf("attachments", "attachment_ids", "materials", "additional_materials")) {
                            val rows = ((short[field] as? JsonArray).orEmpty() + (obj[field] as? JsonArray).orEmpty()).distinct()
                            if (rows.isNotEmpty()) merged[field] = JsonArray(rows)
                        }
                        map[id] = JsonObject(merged)
                    }
                }
                JsonArray(map.values.toList())
            }

            // Enrich homework references (`materials_amount` / URL-less `materials`) via МЭШ `additional_materials`
            // and signed `partners/v1/homeworks/launch` URLs (matching official client & MESH Expressive).
            val enrichedHw = if (studentId.isNotBlank() && mergedHw.isNotEmpty() && !MeshAntiFraudGuard.isRateLimited() && System.currentTimeMillis() < fetchDeadlineMs) {
                val activeTokens = currentTokensSnapshot()
                runCatching {
                    enrichHomeworksWithAdditionalMaterials(
                        homeworks = mergedHw,
                        tokens = activeTokens,
                        isCollege = isCollege,
                        studentId = studentId,
                        requestCounter = requestCounter,
                        deadlineMs = fetchDeadlineMs
                    )
                }.getOrDefault(mergedHw)
            } else mergedHw

            val (subjectMarksArray, allExpandedOk) = expandedGrades.await()

            Result.success(
                ParallelFetchPayload(
                    eventsArray = eventsArray,
                    curriculum = curriculum,
                    marksArray = marksArray,
                    subjectMarksArray = subjectMarksArray,
                    marksExhaustive = marksFeed.exhaustive,
                    subjectMarksComplete = subjectMarksFeed.complete && allExpandedOk,
                    marksDeclaredTotal = marksFeed.declaredTotal,
                    homeworksArray = enrichedHw,
                    visitsArray = visitsArray,
                    periodsSchedulesArray = periodsSchedulesArray,
                    scheduleItemsArray = scheduleItemsArray,
                    scheduleAvailable = eventPayload != null && personId.isNotBlank(),
                    homeworkAvailable = studentId.isNotBlank() && (
                        shortHwComplete?.isNotEmpty() == true || fullHwComplete != null ||
                            shortHwComplete != null && !needsFullWebHw
                        )
                )
            )
        }

        lastSyncRequests.set(requestCounter.get())

        val payload = parallelResult.getOrElse { ex ->
            val err = (ex as? DiaryFetchAbortException)?.error
                ?: DiaryProviderError.ServiceUnavailable("Ошибка загрузки данных дневника.")
            return@withContext DiaryFetchResult.Failure(err)
        }

        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = descriptor.id,
            student = student,
            eventsArray = payload.eventsArray,
            curriculumArray = payload.curriculum,
            marksArray = payload.marksArray,
            subjectMarksArray = payload.subjectMarksArray,
            homeworksArray = payload.homeworksArray,
            visitsArray = payload.visitsArray,
            periodsSchedulesArray = payload.periodsSchedulesArray,
            scheduleItemsArray = payload.scheduleItemsArray
        )
        val proofFrom = LocalDate.parse(marksFromStr)
        val proofTo = LocalDate.parse(marksToStr)
        val completeFeed = if (!payload.marksExhaustive || !payload.subjectMarksComplete || studentId.isBlank()) null else completeMeshGradeFeed(
            rows = payload.marksArray,
            declaredTotal = payload.marksDeclaredTotal,
            studentId = studentId,
            from = proofFrom,
            to = proofTo,
            corroboratingIds = meshSubjectMarkIds(
                payload.subjectMarksArray, studentId, proofFrom.toEpochDay()..proofTo.toEpochDay()
            )
        )
        oauthManager?.markAuthenticated(descriptor.id, account.id, account.displayName)
        DiaryFetchResult.Success(bundle.copy(
            completeGradeFeed = completeFeed,
            liveGradeFeed = !range.scheduleOnly,
            lessons = if (!range.scheduleOnly || payload.scheduleAvailable) bundle.lessons else emptyList(),
            grades = if (range.scheduleOnly) emptyList() else bundle.grades,
            scheduleWindow = range.takeIf { range.scheduleOnly && payload.scheduleAvailable },
            homeworkWindow = range.takeIf { payload.scheduleAvailable && payload.homeworkAvailable }
        ))
    }

    private class DiaryFetchAbortException(val error: DiaryProviderError) : Exception(error.message)

    private data class ParallelFetchPayload(
        val eventsArray: JsonArray,
        val curriculum: JsonArray,
        val marksArray: JsonArray,
        val subjectMarksArray: JsonArray,
        val marksExhaustive: Boolean,
        val subjectMarksComplete: Boolean,
        val marksDeclaredTotal: Int?,
        val homeworksArray: JsonArray,
        val visitsArray: JsonArray,
        val periodsSchedulesArray: JsonArray,
        val scheduleItemsArray: JsonArray,
        val scheduleAvailable: Boolean,
        val homeworkAvailable: Boolean
    )

    private sealed interface RestCallResult {
        data class Ok(val element: JsonElement) : RestCallResult
        data class Err(
            val error: DiaryProviderError,
            val isHttp401: Boolean = false,
            val isHttp403: Boolean = false
        ) : RestCallResult
    }

    private fun JsonObject.firstValidNumericId(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            scalar(key)?.trim()?.takeIf { it.isNotBlank() && it != "0" && it.all(Char::isDigit) }
        }

    private fun enrichHomeworksWithAdditionalMaterials(
        homeworks: JsonArray,
        tokens: DiaryOAuthTokens,
        isCollege: Boolean,
        studentId: String,
        requestCounter: AtomicInteger,
        deadlineMs: Long = Long.MAX_VALUE
    ): JsonArray {
        val hwObjects = homeworks.filterIsInstance<JsonObject>()
        if (hwObjects.isEmpty()) return homeworks
        val allRefs = hwObjects.flatMap { MeshCdzApiClient.extractMaterialRefsFromHomeworkObject(it) }
            .distinctBy { "${it.uuid.lowercase()}|${it.selectedMode}|${it.homeworkEntryStudentId ?: 0}" }
        if (allRefs.isEmpty()) return homeworks

        val bearer = tokens.accessToken.removePrefix("Bearer ").trim()
        if (bearer.isBlank()) return homeworks
        val pid = tokens.profileId.ifBlank { studentId }
        val subsystem = if (isCollege) "familypom" else "familymp"
        val globalRoleId = if (isCollege) tokens.roleId.ifBlank { "32" } else if (tokens.roleId == "2") "2" else "1"
        val addMatUrl = "$schoolApiBaseUrl/family/materials/v1/additional_materials"
        val noRedirectHttp = http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        val detailedByUuid = LinkedHashMap<String, MeshCdzApiClient.DetailedMaterial>()
        for (chunk in allRefs.chunked(25)) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (MeshAntiFraudGuard.isRateLimited(host = addMatUrl) || remainingMs < 3_000L) break
            val reqBody = MeshCdzApiClient.buildAdditionalMaterialsRequestJson(chunk)
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url(addMatUrl)
                .post(reqBody)
                .header("Authorization", "Bearer $bearer")
                .header("Auth-Token", bearer)
                .header("X-Mes-Subsystem", subsystem)
                .header("client-type", "diary-mobile")
                .header("x-mes-globalroleid", globalRoleId)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .apply { if (pid.isNotBlank()) header("Profile-Id", pid) }
                .build()
            requestCounter.incrementAndGet()
            val parsed = runCatching {
                val call = http.newCall(req)
                call.timeout().timeout(remainingMs.coerceIn(1_000L, 10_000L), TimeUnit.MILLISECONDS)
                call.execute().use { resp ->
                    if (resp.code == 429) {
                        MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After"), host = addMatUrl)
                        app.schoolflow.diary.session.SessionDiagnostics.record(
                            category = app.schoolflow.diary.session.SessionDiagnosticCategory.CDZ_ISOLATION,
                            code = "ADD_MAT_HTTP_429"
                        )
                        return@use emptyList()
                    }
                    if (!resp.isSuccessful) {
                        app.schoolflow.diary.session.SessionDiagnostics.record(
                            category = app.schoolflow.diary.session.SessionDiagnosticCategory.CDZ_ISOLATION,
                            code = "ADD_MAT_HTTP_${resp.code}"
                        )
                        return@use emptyList()
                    }
                    MeshCdzApiClient.parseAdditionalMaterialsResponseStrict(resp.body?.string().orEmpty())
                }
            }.getOrElse { err ->
                app.schoolflow.diary.session.SessionDiagnostics.record(
                    category = app.schoolflow.diary.session.SessionDiagnosticCategory.CDZ_ISOLATION,
                    code = "ADD_MAT_ERR",
                    detail = err.javaClass.simpleName
                )
                emptyList()
            }
            parsed.forEach { dMat -> detailedByUuid[dMat.uuid.lowercase()] = dMat }
        }
        if (detailedByUuid.isEmpty()) return homeworks

        val launchPrefix = if (isCollege) "api/profeducation" else "api/ej"
        var launchLookups = 0
        val maxLaunchLookups = 45
        val launchCache = HashMap<String, String>()

        fun hasSignedParams(url: String): Boolean =
            url.contains("registration=", ignoreCase = true) || url.contains("context=", ignoreCase = true)

        fun resolveSignedLaunch(materialUuid: String, entryId: Long?): String? {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (entryId == null || entryId <= 0L || launchLookups >= maxLaunchLookups ||
                MeshAntiFraudGuard.isRateLimited(host = secondaryBaseUrl) || remainingMs < 2_000L
            ) return null
            val cacheKey = "${materialUuid.lowercase()}|$entryId"
            launchCache[cacheKey]?.let { return it }
            launchLookups++
            val encUuid = java.net.URLEncoder.encode(materialUuid, "UTF-8")
            val launchUrl = "$secondaryBaseUrl/$launchPrefix/partners/v1/homeworks/launch?material_id=$encUuid&homework_entry_id=$entryId"
            val req = Request.Builder()
                .url(launchUrl)
                .get()
                .header("Authorization", "Bearer $bearer")
                .header("Auth-Token", bearer)
                .header("X-Mes-Subsystem", subsystem)
                .header("client-type", "diary-mobile")
                .header("x-mes-role", "student")
                .header("Accept", "application/json")
                .apply { if (pid.isNotBlank()) header("Profile-Id", pid) }
                .build()
            requestCounter.incrementAndGet()
            val found = runCatching {
                val call = noRedirectHttp.newCall(req)
                call.timeout().timeout(remainingMs.coerceIn(1_000L, 6_000L), TimeUnit.MILLISECONDS)
                call.execute().use { resp ->
                    if (resp.code == 429) {
                        MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After"), host = launchUrl)
                        app.schoolflow.diary.session.SessionDiagnostics.record(
                            category = app.schoolflow.diary.session.SessionDiagnosticCategory.CDZ_ISOLATION,
                            code = "LAUNCH_HTTP_429"
                        )
                        return@use null
                    }
                    if (resp.code >= 400) {
                        app.schoolflow.diary.session.SessionDiagnostics.record(
                            category = app.schoolflow.diary.session.SessionDiagnosticCategory.CDZ_ISOLATION,
                            code = "LAUNCH_HTTP_${resp.code}"
                        )
                    }
                    MeshCdzApiClient.extractLaunchUrlCandidate(
                        location = resp.header("Location"),
                        rawBody = resp.body?.string().orEmpty(),
                        baseSchoolUrl = secondaryBaseUrl
                    )
                }
            }.getOrElse { err ->
                app.schoolflow.diary.session.SessionDiagnostics.record(
                    category = app.schoolflow.diary.session.SessionDiagnosticCategory.CDZ_ISOLATION,
                    code = "LAUNCH_ERR",
                    detail = err.javaClass.simpleName
                )
                null
            }
            if (!found.isNullOrBlank()) launchCache[cacheKey] = found
            return found
        }

        // Prioritize incomplete and most-recent past digital homeworks first so launch budget
        // is NEVER starved by older already-completed entries at the start of the sync window.
        val today = LocalDate.now(meshScheduleZone)
        val priorityOrder = homeworks.indices.sortedWith(
            compareBy<Int>(
                { idx ->
                    val hw = homeworks[idx] as? JsonObject
                    val done = hw?.scalar("is_done")?.equals("true", true) == true
                    if (done) 1 else 0
                },
                { idx ->
                    val hw = homeworks[idx] as? JsonObject
                    val d = hw?.scalar("date")?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                    if (d == null) Long.MAX_VALUE / 2 else kotlin.math.abs(java.time.temporal.ChronoUnit.DAYS.between(today, d))
                },
                { idx -> -idx }
            )
        )
        val updatedElements = homeworks.toMutableList()
        for (idx in priorityOrder) {
            val el = updatedElements[idx]
            val hw = el as? JsonObject ?: continue
            val hwRefs = MeshCdzApiClient.extractMaterialRefsFromHomeworkObject(hw)
            if (hwRefs.isEmpty()) continue
            val entryId = hw.scalar("homework_entry_id")?.toLongOrNull()?.takeIf { it > 0L }
            val existingMats = (hw["materials"] as? JsonArray).orEmpty().toMutableList()
            var changed = false
            hwRefs.forEach { ref ->
                val detailed = detailedByUuid[ref.uuid.lowercase()] ?: return@forEach
                val isDigital = detailed.isDigitalTest || ref.selectedMode.equals("execute", ignoreCase = true)
                val existingUrl = existingMats.filterIsInstance<JsonObject>()
                    .firstOrNull { it.scalar("uuid")?.equals(detailed.uuid, ignoreCase = true) == true }
                    ?.scalar("url").orEmpty()
                val alreadySigned = hasSignedParams(existingUrl) || hasSignedParams(detailed.bestLaunchUrl.orEmpty())
                val signedLaunch = if (isDigital && !alreadySigned) {
                    resolveSignedLaunch(detailed.uuid, ref.homeworkEntryId ?: entryId)
                } else null
                val finalUrl = signedLaunch
                    ?: existingUrl.takeIf(::hasSignedParams)
                    ?: detailed.bestLaunchUrl
                    ?: if (isDigital && MeshCdzApiClient.isUuid(detailed.uuid)) {
                        "${MeshCdzSessionManager.EOM_BASE}/cms/materials/${detailed.uuid}/launch"
                    } else ""
                val enrichedObj = buildJsonObject {
                    put("uuid", detailed.uuid)
                    put("title", detailed.title.ifBlank { detailed.typeName.ifBlank { if (isDigital) "Цифровое задание" else "Материал" } })
                    put("type", detailed.type)
                    put("type_name", detailed.typeName)
                    put("action_name", detailed.actionName)
                    put("selected_mode", detailed.selectedMode.ifBlank { ref.selectedMode })
                    put("for_home", true)
                    if (finalUrl.isNotBlank()) put("url", finalUrl)
                    if (detailed.urls.isNotEmpty()) {
                        put("urls", buildJsonArray {
                            detailed.urls.forEach { (uType, uUrl) ->
                                addJsonObject {
                                    put("type", uType)
                                    put("url", uUrl)
                                }
                            }
                        })
                    }
                }
                val replaceIdx = existingMats.indexOfFirst { mEl ->
                    (mEl as? JsonObject)?.scalar("uuid")?.equals(detailed.uuid, ignoreCase = true) == true
                }
                if (replaceIdx >= 0) {
                    val prev = existingMats[replaceIdx] as JsonObject
                    val merged = (prev + enrichedObj.filterValues { it !is JsonNull }).toMutableMap()
                    if (finalUrl.isNotBlank()) merged["url"] = JsonPrimitive(finalUrl)
                    existingMats[replaceIdx] = JsonObject(merged)
                } else {
                    existingMats += enrichedObj
                }
                changed = true
            }
            if (changed) {
                updatedElements[idx] = JsonObject(hw + ("materials" to JsonArray(existingMats)))
            }
        }
        return JsonArray(updatedElements)
    }

    private fun getJson(
        url: String,
        tokens: DiaryOAuthTokens,
        subsystem: String = "familymp",
        includeRoleHeader: Boolean = true,
        includeEventRole: Boolean = false,
        noCache: Boolean = false,
        clientType: String = "diary-mobile",
        cached: CachedResponse? = null,
        cacheKey: String = "",
        requestCounter: AtomicInteger? = null,
        callTimeoutMs: Long = 0L,
        cacheOnlyIfValid: ((JsonElement) -> Boolean)? = null
    ): RestCallResult {
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${tokens.accessToken}")
                .header("Auth-Token", tokens.accessToken)
                .header("X-Mes-Subsystem", subsystem)
                .header("client-type", clientType)
                .header("Accept", "application/json")
                .header("Accept-Language", "ru")
                .get()
            if (noCache) {
                reqBuilder.header("Cache-Control", "no-cache")
            }
            cached?.etag?.takeIf { it.isNotBlank() }?.let { etag ->
                reqBuilder.header("If-None-Match", etag)
            }
            if (url.contains("/mod-acl/")) {
                reqBuilder.header("Partner-Source-Id", "MOBILE")
            }
            if (tokens.profileId.isNotBlank()) {
                reqBuilder.header("Profile-Id", tokens.profileId)
            }
            if (includeRoleHeader && tokens.roleId.isNotBlank()) {
                reqBuilder.header("X-Mes-RoleId", tokens.roleId)
            }
            if (includeEventRole) {
                reqBuilder.header("X-Mes-Role", if (tokens.roleId == "2") "parent" else "student")
            }
            if (subsystem == "familyweb") {
                reqBuilder.header("Profile-Type", if (tokens.roleId == "2") "parent" else "student")
            }
            requestCounter?.incrementAndGet()
            val call = http.newCall(reqBuilder.build())
            if (callTimeoutMs > 0) call.timeout().timeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            call.execute().use { resp ->
                if (resp.code == 304 && cached != null) {
                    if (cacheKey.isNotBlank()) {
                        synchronized(responseCache) {
                            responseCache.put(cacheKey, cached.copy(storedAtMs = System.currentTimeMillis()))
                        }
                    }
                    return RestCallResult.Ok(cached.element)
                }
                val raw = resp.body?.string().orEmpty()
                when {
                    resp.code == 401 ->
                        RestCallResult.Err(
                            DiaryProviderError.Unauthorized("Сессия истекла. Повторите вход."),
                            isHttp401 = true
                        )
                    resp.code == 403 -> {
                        if (MeshAntiFraudGuard.isAccountRestricted(resp.code, raw)) {
                            val waitMs = MeshAntiFraudGuard.recordAccountRestriction(resp.header("Retry-After"), host = url)
                            val retry = (waitMs / 1000L).toInt().coerceAtLeast(30)
                            RestCallResult.Err(
                                DiaryProviderError.RateLimited(
                                    "МЭШ временно ограничил доступ для аккаунта. Автоматические запросы приостановлены.",
                                    retry
                                )
                            )
                        } else {
                            // HTTP 403 is endpoint/role restriction, NEVER a global session logout trigger!
                            RestCallResult.Err(
                                DiaryProviderError.ServiceUnavailable("Доступ к разделу временно ограничен.", 403),
                                isHttp401 = false,
                                isHttp403 = true
                            )
                        }
                    }
                    resp.code == 429 -> {
                        val waitMs = MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After"), host = url)
                        val retry = (waitMs / 1000L).toInt().coerceAtLeast(30)
                        RestCallResult.Err(DiaryProviderError.RateLimited("Превышен лимит запросов сервиса. Повторите через $retry с.", retry))
                    }
                    !resp.isSuccessful ->
                        RestCallResult.Err(DiaryProviderError.ServiceUnavailable("Сервис временно недоступен. Попробуйте позже.", resp.code))
                    else -> {
                        val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                        if (parsed != null) {
                            if (cacheKey.isNotBlank() && (cacheOnlyIfValid == null || cacheOnlyIfValid(parsed))) {
                                val etag = resp.header("ETag")
                                synchronized(responseCache) {
                                    responseCache.put(cacheKey, CachedResponse(etag, parsed, System.currentTimeMillis()))
                                }
                            }
                            RestCallResult.Ok(parsed)
                        } else {
                            RestCallResult.Err(DiaryProviderError.InvalidFormat("Не удалось обработать ответ сервера."))
                        }
                    }
                }
            }
        } catch (e: IOException) {
            RestCallResult.Err(
                DiaryNetworkErrors.toNetworkUnavailable(e, "Нет подключения к интернету или сервер временно недоступен.")
            )
        } catch (_: SecurityException) {
            RestCallResult.Err(
                DiaryProviderError.NetworkUnavailable("Сетевой запрос временно ограничен системой устройства.")
            )
        } catch (_: IllegalArgumentException) {
            RestCallResult.Err(
                DiaryProviderError.InvalidFormat("Некорректные параметры сетевого запроса дневника.")
            )
        }
    }

    private fun unwrapPeriodsSchedules(el: JsonElement): JsonArray = when (el) {
        is JsonArray -> el
        is JsonObject -> {
            val nested = listOf("payload", "periods", "attestation_periods", "academic_periods", "terms", "response", "data", "items", "schedules")
                .firstNotNullOfOrNull { key -> el[key] as? JsonArray }
            if (nested != null) nested
            else {
                val payloadObj = listOf("payload", "response", "data", "schedules", "items")
                    .firstNotNullOfOrNull { key -> el[key] as? JsonObject }
                if (payloadObj != null) unwrapPeriodsSchedules(payloadObj)
                else if (listOf("begin_date", "start_iso", "start_date", "begin", "start").any { it in el }) JsonArray(listOf(el))
                else JsonArray(emptyList())
            }
        }
        else -> JsonArray(emptyList())
    }

    private fun hasDatedPeriodSchedule(el: JsonElement): Boolean {
        fun isDated(obj: JsonObject): Boolean {
            val isVac = (obj["is_vacation"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true) ||
                (obj["is_holiday"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true)
            if (isVac) return false
            val day = listOf("begin_date", "start_iso", "start_date", "begin", "start").firstNotNullOfOrNull { key ->
                obj[key]?.let { JsonObject(mapOf("date" to it)).meshMarkDay() }
            }
            return day != null
        }
        return unwrapPeriodsSchedules(el).filterIsInstance<JsonObject>().any { item ->
            isDated(item) || listOf("periods", "attestation_periods", "academic_periods", "terms").any { key ->
                (item[key] as? JsonArray)?.filterIsInstance<JsonObject>()?.any(::isDated) == true
            }
        }
    }

    private fun countNonVacationSchedulePeriods(el: JsonElement): Int {
        fun isStudyPeriod(obj: JsonObject): Boolean {
            val isVac = (obj["is_vacation"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true) ||
                (obj["is_holiday"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true)
            if (isVac) return false
            val label = (obj.scalar("name").orEmpty() + " " + obj.scalar("title").orEmpty() + " " +
                obj.scalar("type").orEmpty() + " " + obj.scalar("period_type").orEmpty()).lowercase()
            if (label.contains("каникул") || label.contains("vacation") ||
                (label.contains("год") && !label.contains("полугод")) || label.contains("итог") || label.contains("year") || label.contains("final")
            ) return false
            return listOf("begin_date", "start_iso", "start_date", "begin", "start").any { key ->
                obj[key]?.let { JsonObject(mapOf("date" to it)).meshMarkDay() } != null
            }
        }
        return unwrapPeriodsSchedules(el).filterIsInstance<JsonObject>().sumOf { item ->
            val nested = listOf("periods", "attestation_periods", "academic_periods", "terms")
                .mapNotNull { key -> item[key] as? JsonArray }
            if (nested.isNotEmpty()) nested.sumOf { arr -> arr.filterIsInstance<JsonObject>().count(::isStudyPeriod) }
            else if (isStudyPeriod(item)) 1 else 0
        }
    }

    private fun hasExplicitAttestationSchedule(el: JsonElement): Boolean {
        fun looksAttestation(obj: JsonObject): Boolean {
            val label = (obj.scalar("name").orEmpty() + " " + obj.scalar("title").orEmpty() + " " +
                obj.scalar("type").orEmpty() + " " + obj.scalar("period_type").orEmpty()).lowercase()
            return label.contains("триместр") || label.contains("trimester") ||
                Regex("""четверт(?:ь|и|ью|ей|ям|ями|ях|н[а-яё]*)""").containsMatchIn(label) || label.contains("quarter") ||
                label.contains("полугод") || label.contains("семестр") ||
                label.contains("semester") || label.contains("аттестац") || label.contains("attestation")
        }
        return unwrapPeriodsSchedules(el).filterIsInstance<JsonObject>().any { item ->
            (item["attestation_periods"] as? JsonArray)?.isNotEmpty() == true ||
                looksAttestation(item) ||
                listOf("periods", "attestation_periods", "academic_periods", "terms").any { key ->
                    (item[key] as? JsonArray)?.filterIsInstance<JsonObject>()?.any(::looksAttestation) == true
                }
        }
    }

    private fun mergeAttestationAndVacations(attestation: JsonElement, modules: JsonElement): JsonArray {
        val base = unwrapPeriodsSchedules(attestation).toMutableList()
        val vacations = mutableListOf<JsonObject>()
        fun maybeAddVac(p: JsonObject) {
            val isVac = (p["is_vacation"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true) ||
                (p["is_holiday"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true) ||
                p.scalar("name").orEmpty().contains("каникул", ignoreCase = true) ||
                p.scalar("title").orEmpty().contains("каникул", ignoreCase = true)
            if (isVac) vacations += p
        }
        unwrapPeriodsSchedules(modules).filterIsInstance<JsonObject>().forEach { item ->
            maybeAddVac(item)
            listOf("vacations", "holidays", "days_off", "calendar_holidays").forEach { key ->
                (item[key] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { vacations += it }
            }
            listOf("periods", "academic_periods", "terms").forEach { key ->
                (item[key] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach(::maybeAddVac)
            }
        }
        if (vacations.isNotEmpty()) {
            base += buildJsonObject { put("vacations", JsonArray(vacations)) }
        }
        return JsonArray(base)
    }

    private fun periodDeclaredSum(obj: JsonObject): Int =
        (obj["periods"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().sumOf { p ->
            val label = (p.scalar("title").orEmpty() + " " + p.scalar("name").orEmpty() + " " +
                p.scalar("type").orEmpty() + " " + p.scalar("period_type").orEmpty()).lowercase()
            if ((label.contains("год") && !label.contains("полугод")) || label.contains("итог") || label.contains("year") || label.contains("final")) 0
            else (p.scalar("count")?.toIntOrNull()?.coerceAtLeast(0) ?: 0)
        }

    private fun unwrapSubjectMarksObject(el: JsonElement): JsonObject? = when (el) {
        is JsonObject -> if (el["marks"] is JsonArray || el["periods"] is JsonArray) el
            else listOf("payload", "response", "data", "items")
                .firstNotNullOfOrNull { key -> el[key]?.let(::unwrapSubjectMarksObject) }
        is JsonArray -> buildJsonObject { put("periods", el) }
        else -> null
    }

    internal companion object {
        const val MAX_MARK_PAGES = 25
        const val SUBJECT_EXPAND_PARALLELISM = 6
        const val MAX_GRADE_TEACHER_DETAILS = 24
        const val ENRICHMENT_TIME_BUDGET_MS = 22_000L
        const val FETCH_SOFT_DEADLINE_MS = 36_000L
        const val PROFILE_CACHE_TTL_MS = 6L * 60L * 60L * 1000L
        const val CALENDAR_CACHE_TTL_MS = 12L * 60L * 60L * 1000L
        const val SCHEDULE_DETAIL_CACHE_TTL_MS = 3L * 60L * 60L * 1000L
        const val VISITS_CACHE_TTL_MS = 30L * 60L * 1000L

        internal fun mergeMarkArrays(base: JsonArray?, expanded: JsonArray?): JsonArray {
            val baseList = base.orEmpty()
            val expList = expanded.orEmpty()
            if (baseList.isEmpty()) return JsonArray(expList)
            if (expList.isEmpty()) return JsonArray(baseList)
            val byId = LinkedHashMap<String, JsonElement>()
            val unnamed = mutableListOf<JsonElement>()
            fun ingest(el: JsonElement, preferIncoming: Boolean) {
                val obj = el as? JsonObject
                val id = obj?.meshMarkId()
                if (id == null) {
                    if (el !in unnamed) unnamed += el
                    return
                }
                val prev = byId[id] as? JsonObject
                if (prev == null) {
                    byId[id] = el
                } else {
                    val merged = LinkedHashMap<String, JsonElement>(if (preferIncoming) prev else obj)
                    val overlay = if (preferIncoming) obj else prev
                    overlay.forEach { (k, v) ->
                        if (v is JsonNull) return@forEach
                        if (v is JsonPrimitive && v.isString && v.content.isBlank() &&
                            (merged[k] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true) return@forEach
                        merged[k] = v
                    }
                    byId[id] = JsonObject(merged)
                }
            }
            baseList.forEach { ingest(it, preferIncoming = false) }
            expList.forEach { ingest(it, preferIncoming = true) }
            return JsonArray(byId.values.toList() + unnamed)
        }

        internal fun mergePeriodArrays(base: JsonArray?, expanded: JsonArray?): JsonArray {
            val result = base.orEmpty().filterIsInstance<JsonObject>().toMutableList()

            fun id(row: JsonObject): String? =
                listOf("id", "period_id", "attestation_period_id").firstNotNullOfOrNull { key ->
                    row.scalar(key)?.trim()?.takeIf { it.isNotBlank() && it != "0" }
                }
            fun day(row: JsonObject, vararg keys: String): Long? = keys.firstNotNullOfOrNull { key ->
                row[key]?.let { JsonObject(mapOf("date" to it)).meshMarkDay() }
            }
            fun title(row: JsonObject): String? =
                row.scalar("title").orEmpty().ifBlank { row.scalar("name").orEmpty() }
                    .trim().lowercase().takeIf(String::isNotEmpty)

            for (period in expanded.orEmpty().filterIsInstance<JsonObject>()) {
                val periodId = id(period)
                val from = day(period, "start_iso", "begin_date", "start_date", "begin", "start")
                val to = day(period, "end_iso", "end_date", "end")
                val compatible = result.indices.filter { index ->
                    val prior = result[index]
                    val priorFrom = day(prior, "start_iso", "begin_date", "start_date", "begin", "start")
                    val priorTo = day(prior, "end_iso", "end_date", "end")
                    (from == null || priorTo == null || from <= priorTo) &&
                        (to == null || priorFrom == null || to >= priorFrom)
                }
                val matchingIndex = compatible.singleOrNull { periodId != null && id(result[it]) == periodId }
                    ?: compatible.singleOrNull {
                        from != null && to != null &&
                            day(result[it], "start_iso", "begin_date", "start_date", "begin", "start") == from &&
                            day(result[it], "end_iso", "end_date", "end") == to
                    }
                    ?: compatible.singleOrNull { id(result[it]) == null && title(period) != null && title(result[it]) == title(period) }
                    ?: compatible.singleOrNull { from == null && to == null && title(period) != null && title(result[it]) == title(period) }
                if (matchingIndex == null) {
                    result += period
                } else {
                    val previous = result[matchingIndex]
                    val merged = LinkedHashMap<String, JsonElement>(previous)
                    for ((key, value) in period) {
                        if (value is JsonNull) continue
                        if (key == "marks" && value is JsonArray) {
                            merged[key] = mergeMarkArrays(previous[key] as? JsonArray, value)
                        } else if (value !is JsonPrimitive || !value.isString || value.content.isNotBlank() || key !in merged) {
                            merged[key] = value
                        }
                    }
                    result[matchingIndex] = JsonObject(merged)
                }
            }
            return JsonArray(result)
        }

        internal fun mergeSubjectMarksArrays(base: JsonArray?, expanded: JsonArray?): JsonArray {
            val baseList = base.orEmpty()
            val expList = expanded.orEmpty()
            if (baseList.isEmpty()) return JsonArray(expList)
            if (expList.isEmpty()) return JsonArray(baseList)
            val bySubject = LinkedHashMap<String, JsonElement>()
            val unnamed = mutableListOf<JsonElement>()
            fun ingest(el: JsonElement) {
                val obj = el as? JsonObject
                val sid = obj?.meshSubjectId()
                if (sid == null) {
                    if (el !in unnamed) unnamed += el
                    return
                }
                val prev = bySubject[sid] as? JsonObject
                bySubject[sid] = if (prev == null) obj else mergeSubjectMarksObject(prev, obj)
            }
            baseList.forEach(::ingest)
            expList.forEach(::ingest)
            return JsonArray(bySubject.values.toList() + unnamed)
        }

        internal fun mergeSubjectMarksObject(base: JsonObject, expanded: JsonObject): JsonObject {
            val merged = LinkedHashMap<String, JsonElement>(base)
            expanded.forEach { (k, v) ->
                if (v is JsonNull) return@forEach
                when (k) {
                    "marks" -> if (v is JsonArray) merged[k] = mergeMarkArrays(base["marks"] as? JsonArray, v)
                    "periods" -> if (v is JsonArray) merged[k] = mergePeriodArrays(base["periods"] as? JsonArray, v)
                    else -> {
                        if (v is JsonArray && v.isEmpty() && (merged[k] as? JsonArray)?.isNotEmpty() == true) return@forEach
                        if (v is JsonPrimitive && v.isString && v.content.isBlank() &&
                            (merged[k] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true) return@forEach
                        merged[k] = v
                    }
                }
            }
            return JsonObject(merged)
        }
    }
}

/**
 * 1. МЭШ Provider (Москва — school.mos.ru / dnevnik.mos.ru).
 */
@Singleton
class MeshProvider @Inject constructor(
    override val authProvider: MeshOAuthAuthenticator,
    tokenStorage: DiaryTokenStorage,
    baseHttpClient: OkHttpClient
) : AuthorizedMesRestProvider(tokenStorage, baseHttpClient) {
    internal var apiBaseOverride: String? = null
    internal var secondaryBaseOverride: String? = null

    override val schoolApiBaseUrl: String get() = (apiBaseOverride ?: "https://school.mos.ru/api").trimEnd('/')
    override val secondaryBaseUrl: String get() = (secondaryBaseOverride ?: "https://school.mos.ru").trimEnd('/')
    override val supportsVisitsEndpoint: Boolean = true

    private val attachmentHttp by lazy {
        http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    internal suspend fun fetchPlannedAttendance(
        account: DiaryAccountEntity,
        from: LocalDate,
        to: LocalDate
    ): Pair<Boolean, List<ExternalAttendance>> = withContext(Dispatchers.IO) {
        if (account.providerId != DiaryProviderId.MESH.wireId || account.externalStudentId.isBlank() || MeshAntiFraudGuard.isRateLimited()) {
            return@withContext false to emptyList()
        }
        val tokens = when (val res = acquireValidTokens(account, forceRefresh = false)) {
            is DiaryAuthExchangeResult.Success -> res.tokens
            is DiaryAuthExchangeResult.Failure -> return@withContext false to emptyList()
        }
        val familyApiBase = if (tokens.isCollege) "$secondaryBaseUrl/api/profeducation" else schoolApiBaseUrl
        val url = "$familyApiBase/family/web/v1/attendance?student_id=${account.externalStudentId}&from=$from&to=$to"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${tokens.accessToken}")
            .header("Auth-Token", tokens.accessToken)
            .header("X-Mes-Subsystem", "familyweb")
            .header("client-type", "web")
            .header("Accept", "application/json")
        if (tokens.profileId.isNotBlank() && tokens.profileId != "0") {
            reqBuilder.header("Profile-Id", tokens.profileId)
        }
        runCatching {
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 429) {
                    MeshAntiFraudGuard.recordRateLimit(resp.header("Retry-After"))
                    return@withContext false to emptyList()
                }
                if (!resp.isSuccessful) return@withContext false to emptyList()
                val raw = resp.body?.string().orEmpty()
                if (MeshAntiFraudGuard.isAccountRestricted(resp.code, raw)) {
                    MeshAntiFraudGuard.recordAccountRestriction(resp.header("Retry-After"))
                    return@withContext false to emptyList()
                }
                if (raw.isBlank()) return@withContext false to emptyList()
                val el = json.parseToJsonElement(raw)
                val arr = when (el) {
                    is JsonArray -> el
                    is JsonObject -> (el["attendance"] as? JsonArray) ?: (el["payload"] as? JsonArray) ?: return@withContext false to emptyList()
                    else -> return@withContext false to emptyList()
                }
                val parsed = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
                    providerId = DiaryProviderId.MESH,
                    student = DiaryStudentProfile(account.externalStudentId, account.displayName),
                    attendanceArray = arr
                )
                true to parsed.attendance
            }
        }.getOrDefault(false to emptyList())
    }

    internal suspend fun loadHomeworkAttachment(
        cache: MeshHomeworkAttachmentCache,
        account: DiaryAccountEntity,
        material: app.schoolflow.data.StudyMaterialEntity
    ): CachedMeshAttachment = cache.load(material, attachmentHttp) { unauthorizedToken ->
        val result = if (unauthorizedToken == null) {
            acquireValidTokens(account, forceRefresh = false)
        } else {
            acquireValidTokens(account, forceRefresh = true, failedAccessToken = unauthorizedToken)
        }
        (result as? DiaryAuthExchangeResult.Success)?.tokens
    }

    internal suspend fun fetchLessonTopic(account: DiaryAccountEntity, lessonExternalId: String): LessonTopicResult =
        fetchLessonDetail(account, lessonExternalId).topic

    internal suspend fun fetchLessonDetail(
        account: DiaryAccountEntity,
        lessonExternalId: String
    ): MeshLessonDetail = withContext(Dispatchers.IO) {
        if (account.providerId != DiaryProviderId.MESH.wireId || account.externalStudentId.isBlank() ||
            lessonExternalId.isBlank() || lessonExternalId in setOf(".", "..") ||
            account.externalStudentId in setOf(".", "..")
        ) return@withContext MeshLessonDetail(LessonTopicResult.Failed())
        try {
            val initialTokens = when (val res = acquireValidTokens(account, forceRefresh = false)) {
                is DiaryAuthExchangeResult.Success -> res.tokens
                is DiaryAuthExchangeResult.Failure -> {
                    val msg = if (res.error is DiaryProviderError.Unauthorized) "Войдите в МЭШ повторно" else res.error.message
                    return@withContext MeshLessonDetail(LessonTopicResult.Failed(msg))
                }
            }
            val base = if (initialTokens.isCollege) "$secondaryBaseUrl/api/profeducation" else schoolApiBaseUrl
            val subsystem = if (initialTokens.isCollege) "familypom" else "familymp"
            val primaryUrl = base.toHttpUrlOrNull()?.newBuilder()
                ?.addPathSegments("family/mobile/v1/student")
                ?.addPathSegment(account.externalStudentId)
                ?.addPathSegment("lesson_schedule_item")
                ?.addPathSegment(lessonExternalId)
                ?.build() ?: return@withContext MeshLessonDetail(LessonTopicResult.Failed())
            val altUrl = base.toHttpUrlOrNull()?.newBuilder()
                ?.addPathSegments("family/mobile/v1/lesson_schedule_items")
                ?.addPathSegment(lessonExternalId)
                ?.addQueryParameter("student_id", account.externalStudentId)
                ?.addQueryParameter("type", "OO")
                ?.build()

            fun buildReq(targetUrl: okhttp3.HttpUrl, tok: DiaryOAuthTokens): Request =
                Request.Builder().url(targetUrl)
                    .header("Authorization", "Bearer ${tok.accessToken}")
                    .header("Auth-Token", tok.accessToken)
                    .header("X-Mes-Subsystem", subsystem)
                    .header("client-type", "diary-mobile")
                    .header("Accept", "application/json")
                    .header("Accept-Language", "ru")
                    .apply {
                        if (tok.profileId.isNotBlank()) header("Profile-Id", tok.profileId)
                        if (tok.roleId.isNotBlank()) header("X-Mes-RoleId", tok.roleId)
                    }
                    .build()

            fun executeDetail(targetUrl: okhttp3.HttpUrl, tok: DiaryOAuthTokens): Pair<Int, MeshLessonDetail> {
                attachmentHttp.newCall(buildReq(targetUrl, tok)).execute().use { response ->
                    if (response.code == 429) {
                        MeshAntiFraudGuard.recordRateLimit(response.header("Retry-After"))
                    }
                    val detail = when (response.code) {
                        200 -> {
                            val payload = response.body?.string()?.let(json::parseToJsonElement) as? JsonObject
                            val topic = parseMeshLessonTopic(payload)
                            MeshLessonDetail(topic, payload.takeUnless { topic is LessonTopicResult.Failed })
                        }
                        401 -> MeshLessonDetail(LessonTopicResult.Failed("Войдите в МЭШ повторно"))
                        else -> MeshLessonDetail(LessonTopicResult.Failed())
                    }
                    return response.code to detail
                }
            }

            var activeTokens = initialTokens
            var (code, result) = executeDetail(primaryUrl, activeTokens)
            if (code == 401 && activeTokens.hasRefreshCapability()) {
                val refreshed = acquireValidTokens(account, forceRefresh = true, failedAccessToken = activeTokens.accessToken)
                if (refreshed is DiaryAuthExchangeResult.Success) {
                    activeTokens = refreshed.tokens
                    ensureAclActivated(account.id, activeTokens, subsystem)
                    val retried = executeDetail(primaryUrl, activeTokens)
                    code = retried.first
                    result = retried.second
                }
            }
            if (code == 404 && altUrl != null) {
                val fallback = executeDetail(altUrl, activeTokens)
                if (fallback.first == 200) return@withContext fallback.second
            }
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            MeshLessonDetail(LessonTopicResult.Failed(DiaryNetworkErrors.toNetworkUnavailable(e, "").message.ifBlank { null }))
        } catch (_: SecurityException) {
            MeshLessonDetail(LessonTopicResult.Failed())
        } catch (_: IllegalArgumentException) {
            MeshLessonDetail(LessonTopicResult.Failed())
        }
    }

    override val descriptor: DiaryProviderDescriptor
        get() = DiaryProviderDescriptor(
            id = DiaryProviderId.MESH,
            displayName = "МЭШ (Московская электронная школа)",
            subtitle = "Москва · school.mos.ru · OAuth 2.0 PKCE",
            regionLabel = "Москва",
            officialAuthPageUrl = authProvider.officialPortalUrl,
            authCapability = authProvider.availability(),
            availabilityNote = authProvider.availabilityExplanation(),
            capabilities = setOf(
                DiaryDataCapability.SCHEDULE,
                DiaryDataCapability.GRADES,
                DiaryDataCapability.WEIGHTED_AVERAGE,
                DiaryDataCapability.HOMEWORK,
                DiaryDataCapability.DIGITAL_HOMEWORK_CDZ,
                DiaryDataCapability.STUDY_MATERIALS,
                DiaryDataCapability.ATTENDANCE,
                DiaryDataCapability.PERIOD_FINAL_GRADES
            ),
            supportsBackgroundSync = true
        )
}

/**
 * 2. «Моя школа» Provider (ФГИС «Моя школа» / Моя школа МО — authedu.mosreg.ru / api.myschool.mosreg.ru).
 */
@Singleton
class MySchoolProvider @Inject constructor(
    override val authProvider: MySchoolOAuthAuthenticator,
    tokenStorage: DiaryTokenStorage,
    baseHttpClient: OkHttpClient
) : AuthorizedMesRestProvider(tokenStorage, baseHttpClient) {
    internal var apiBaseOverride: String? = null
    internal var secondaryBaseOverride: String? = null

    override val schoolApiBaseUrl: String get() = (apiBaseOverride ?: "https://authedu.mosreg.ru/api").trimEnd('/')
    override val secondaryBaseUrl: String get() = (secondaryBaseOverride ?: "https://authedu.mosreg.ru").trimEnd('/')
    // Per OctoDiary API audit: mobile visits endpoint is unavailable on mosreg.ru (attendance still parsed from missed lesson events)
    override val supportsVisitsEndpoint: Boolean = false

    override val descriptor: DiaryProviderDescriptor
        get() = DiaryProviderDescriptor(
            id = DiaryProviderId.MY_SCHOOL,
            displayName = "Моя школа (ФГИС / МО)",
            subtitle = "ЕСИА (Госуслуги) · myschool.mosreg.ru",
            regionLabel = "Регионы РФ / МО",
            officialAuthPageUrl = authProvider.officialPortalUrl,
            authCapability = authProvider.availability(),
            availabilityNote = authProvider.availabilityExplanation(),
            capabilities = setOf(
                DiaryDataCapability.SCHEDULE,
                DiaryDataCapability.GRADES,
                DiaryDataCapability.WEIGHTED_AVERAGE,
                DiaryDataCapability.HOMEWORK,
                DiaryDataCapability.DIGITAL_HOMEWORK_CDZ,
                DiaryDataCapability.STUDY_MATERIALS,
                DiaryDataCapability.PERIOD_FINAL_GRADES
            ),
            supportsBackgroundSync = true
        )
}

/**
 * 3. ManualProvider — exposes the user's manually curated local School Flow data through the unified interface.
 */
@Singleton
class ManualProvider @Inject constructor(
    private val repository: SchoolRepository
) : SchoolDataProvider {
    override val authProvider: DiaryAuthProvider? = null

    override val descriptor: DiaryProviderDescriptor = DiaryProviderDescriptor(
        id = DiaryProviderId.MANUAL,
        displayName = "Ручное расписание SchoolFlow",
        subtitle = "Локальное хранение без внешнего дневника",
        regionLabel = "Локально",
        officialAuthPageUrl = null,
        authCapability = DiaryAuthCapability.NO_AUTH_REQUIRED,
        availabilityNote = "Полностью автономный режим: расписание, оценки и задания редактируются вручную и работают офлайн.",
        capabilities = setOf(
            DiaryDataCapability.SCHEDULE,
            DiaryDataCapability.GRADES,
            DiaryDataCapability.WEIGHTED_AVERAGE,
            DiaryDataCapability.HOMEWORK
        ),
        supportsBackgroundSync = false
    )

    override suspend fun fetchBundle(account: DiaryAccountEntity, range: DiaryDateRange): DiaryFetchResult {
        val snap = repository.snapshot()
        val subjectMap = snap.subjects.associateBy { it.id }
        val monday = range.from.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val lessons = snap.lessons.filter { it.overrideId == null }.mapNotNull { l ->
            val start = l.startMinute ?: return@mapNotNull null
            val end = l.endMinute ?: return@mapNotNull null
            val d = monday.plusDays((l.weekday - 1).coerceIn(0, 6).toLong())
            ExternalLesson(
                externalId = l.id,
                subjectExternalId = l.subjectId,
                subjectName = subjectMap[l.subjectId]?.name ?: "Предмет",
                dateIso = d.toString(),
                weekday = l.weekday,
                position = l.position,
                startMinute = start,
                endMinute = end,
                breakStartMinute = l.breakStartMinute,
                breakEndMinute = l.breakEndMinute,
                room = l.room,
                teacher = l.teacher,
                topic = l.notes
            )
        }
        return DiaryFetchResult.Success(
            DiarySyncBundle(
                providerId = DiaryProviderId.MANUAL,
                student = DiaryStudentProfile(externalStudentId = "manual", displayName = "Локальный профиль"),
                subjects = snap.subjects.map { ExternalSubject(it.id, it.name) },
                lessons = lessons,
                grades = snap.grades.map { g ->
                    ExternalGrade(
                        externalId = g.id,
                        subjectExternalId = g.subjectId,
                        subjectName = subjectMap[g.subjectId]?.name ?: "Предмет",
                        value = g.value,
                        textValue = g.textValue,
                        workLabel = g.workLabel,
                        teacherName = g.teacherName,
                        lessonTopic = g.lessonTopic,
                        weight = g.weight,
                        dateIso = g.knownDate()?.toString().orEmpty(),
                        typeName = g.typeId,
                        comment = g.comment,
                        lessonExternalId = g.lessonId
                    )
                },
                homework = snap.homework.map { hw ->
                    ExternalHomework(
                        externalId = hw.id,
                        subjectExternalId = hw.subjectId,
                        subjectName = subjectMap[hw.subjectId]?.name ?: "Предмет",
                        title = hw.displayTitle,
                        description = hw.notes,
                        dueDateIso = LocalDate.ofEpochDay(hw.dueDay).toString(),
                        isDone = hw.done
                    )
                }
            )
        )
    }
}

/**
 * 4. FileImportProvider — real, immediately usable import of exported МЭШ / «Моя школа» JSON or CSV files.
 * Does NOT require external OAuth registration or network access.
 */
@Singleton
class FileImportProvider @Inject constructor() : SchoolDataProvider {
    override val authProvider: DiaryAuthProvider? = null

    override val descriptor: DiaryProviderDescriptor = DiaryProviderDescriptor(
        id = DiaryProviderId.FILE_IMPORT,
        displayName = "Импорт файла (JSON / CSV)",
        subtitle = "Выгрузка МЭШ, «Моей школы» или таблица CSV",
        regionLabel = "Офлайн-импорт",
        officialAuthPageUrl = null,
        authCapability = DiaryAuthCapability.NO_AUTH_REQUIRED,
        availabilityNote = "Загрузите экспортированный файл JSON (структура МЭШ / Моя школа / School Flow) или CSV — расписание, оценки, ДЗ, ЦДЗ, посещаемость и итоги импортируются автоматически.",
        capabilities = DiaryDataCapability.entries.toSet(),
        supportsBackgroundSync = false
    )

    fun parseFromContentResolver(
        resolver: ContentResolver,
        uri: Uri,
        sourceName: String = "Импорт дневника"
    ): DiaryFetchResult {
        val raw = runCatching {
            resolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val text = reader.readText()
                require(text.length <= 5_000_000) { "Файл слишком большой (максимум 5 МБ)." }
                text
            } ?: error("Не удалось открыть выбранный файл.")
        }.getOrElse {
            return DiaryFetchResult.Failure(DiaryProviderError.InvalidFormat(it.message ?: "Ошибка чтения файла."))
        }
        return parseFromText(raw, sourceName)
    }

    fun parseFromText(rawText: String, sourceName: String = "Импорт дневника"): DiaryFetchResult {
        return OctoDiaryCompatibleParser.parseImportedText(rawText, sourceName, DiaryProviderId.FILE_IMPORT).fold(
            onSuccess = { DiaryFetchResult.Success(it) },
            onFailure = { DiaryFetchResult.Failure(DiaryProviderError.InvalidFormat(it.message ?: "Неподдерживаемый формат файла.")) }
        )
    }

    override suspend fun fetchBundle(account: DiaryAccountEntity, range: DiaryDateRange): DiaryFetchResult =
        DiaryFetchResult.Failure(
            DiaryProviderError.InvalidFormat("Выберите файл резервной копии через диалог импорта.")
        )
}

/**
 * 5. MockProvider — rich, realistic synthetic Russian school data generator for testing & UI preview.
 * Explicitly labeled as synthetic demo data and NEVER presented as a real МЭШ or MySchool connection.
 */
@Singleton
class MockProvider @Inject constructor() : SchoolDataProvider {
    override val authProvider: DiaryAuthProvider? = null

    override val descriptor: DiaryProviderDescriptor = DiaryProviderDescriptor(
        id = DiaryProviderId.MOCK,
        displayName = "Демо-дневник (синтетические данные)",
        subtitle = "Тестовый набор расписания, оценок, ЦДЗ, посещаемости и итогов",
        regionLabel = "Тестовый стенд",
        officialAuthPageUrl = null,
        authCapability = DiaryAuthCapability.SYNTHETIC_DEMO_ONLY,
        availabilityNote = "Синтетический локальный набор данных для проверки автоматической синхронизации, виджетов, весов оценок, ЦДЗ и уведомлений без реального подключения к внешним серверам.",
        capabilities = DiaryDataCapability.entries.toSet(),
        supportsBackgroundSync = false
    )

    override suspend fun fetchBundle(account: DiaryAccountEntity, range: DiaryDateRange): DiaryFetchResult {
        val monday = range.from.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val subjects = listOf(
            ExternalSubject("mock-alg", "Алгебра"),
            ExternalSubject("mock-geom", "Геометрия"),
            ExternalSubject("mock-phys", "Физика"),
            ExternalSubject("mock-rus", "Русский язык"),
            ExternalSubject("mock-lit", "Литература"),
            ExternalSubject("mock-inf", "Информатика"),
            ExternalSubject("mock-eng", "Английский язык"),
            ExternalSubject("mock-hist", "История"),
            ExternalSubject("mock-chem", "Химия")
        )
        val subjById = subjects.associateBy { it.externalId }

        val slots = listOf(
            Triple(510, 555, 565), // 08:30-09:15 (break 10m -> 09:25)
            Triple(565, 610, 630), // 09:25-10:10 (big break 20m -> 10:30)
            Triple(630, 675, 695), // 10:30-11:15 (big break 20m -> 11:35)
            Triple(695, 740, 750), // 11:35-12:20 (break 10m -> 12:30)
            Triple(750, 795, 805), // 12:30-13:15 (break 10m -> 13:25)
            Triple(805, 850, null) // 13:25-14:10
        )
        val weeklyPlan = mapOf(
            1 to listOf("mock-alg" to "204", "mock-phys" to "301", "mock-rus" to "112", "mock-eng" to "218", "mock-hist" to "305"),
            2 to listOf("mock-geom" to "204", "mock-inf" to "402", "mock-inf" to "402", "mock-lit" to "112", "mock-chem" to "310"),
            3 to listOf("mock-alg" to "204", "mock-rus" to "112", "mock-phys" to "301", "mock-eng" to "218", "mock-hist" to "305", "mock-lit" to "112"),
            4 to listOf("mock-geom" to "204", "mock-chem" to "310", "mock-alg" to "204", "mock-eng" to "218", "mock-inf" to "402"),
            5 to listOf("mock-phys" to "301", "mock-rus" to "112", "mock-lit" to "112", "mock-alg" to "204", "mock-hist" to "305")
        )
        val lessons = mutableListOf<ExternalLesson>()
        weeklyPlan.forEach { (weekday, items) ->
            val date = monday.plusDays((weekday - 1).toLong())
            items.forEachIndexed { idx, (sid, room) ->
                val (start, end, nextStart) = slots[idx]
                val hasNext = idx + 1 < items.size && nextStart != null
                lessons += ExternalLesson(
                    externalId = "mock-lesson-$weekday-${idx + 1}",
                    subjectExternalId = sid,
                    subjectName = subjById.getValue(sid).name,
                    dateIso = date.toString(),
                    weekday = weekday,
                    position = idx + 1,
                    startMinute = start,
                    endMinute = end,
                    breakStartMinute = if (hasNext) end else null,
                    breakEndMinute = if (hasNext) nextStart else null,
                    room = room,
                    teacher = when (sid) {
                        "mock-alg", "mock-geom" -> "Смирнова Елена Викторовна"
                        "mock-phys" -> "Ковалёв Дмитрий Алексеевич"
                        "mock-inf" -> "Морозов Игорь Сергеевич"
                        else -> "Петрова Ольга Николаевна"
                    },
                    topic = "Учебное занятие по программе"
                )
            }
        }

        val today = LocalDate.now()
        val grades = listOf(
            ExternalGrade("mock-g1", "mock-alg", "Алгебра", 5, 2.0, today.minusDays(4).toString(), "exam", "Контрольная работа по логарифмам"),
            ExternalGrade("mock-g2", "mock-alg", "Алгебра", 4, 1.0, today.minusDays(2).toString(), "answer", "Устный ответ у доски"),
            ExternalGrade("mock-g3", "mock-phys", "Физика", 5, 1.5, today.minusDays(3).toString(), "laboratory", "Лабораторная работа №4"),
            ExternalGrade("mock-g4", "mock-inf", "Информатика", 5, 2.0, today.minusDays(1).toString(), "practical", "Алгоритмы на графах (Python)"),
            ExternalGrade("mock-g5", "mock-rus", "Русский язык", 4, 1.5, today.minusDays(2).toString(), "independent", "Сочинение-рассуждение"),
            ExternalGrade("mock-g6", "mock-eng", "Английский язык", 5, 1.0, today.toString(), "test", "Listening & Grammar Unit 5"),
            ExternalGrade("mock-g7", "mock-chem", "Химия", 4, 1.0, today.minusDays(5).toString(), "homework", "Уравнения реакций")
        )

        val cdzAlg = ExternalStudyMaterial(
            externalId = "mock-mat-cdz-1",
            subjectExternalId = "mock-alg",
            subjectName = "Алгебра",
            homeworkExternalId = "mock-hw-1",
            title = "ЦДЗ: Показательные и логарифмические уравнения",
            materialType = StudyMaterialType.CDZ,
            url = "https://uchebnik.mos.ru/",
            status = "Назначено (тест, 10 заданий)",
            dueDateIso = today.plusDays(1).toString()
        )
        val physDoc = ExternalStudyMaterial(
            externalId = "mock-mat-doc-2",
            subjectExternalId = "mock-phys",
            subjectName = "Физика",
            homeworkExternalId = "mock-hw-2",
            title = "Конспект: Законы электромагнитной индукции",
            materialType = StudyMaterialType.DOCUMENT,
            url = "https://uchebnik.mos.ru/",
            status = "Учебный материал к уроку",
            dueDateIso = today.plusDays(2).toString()
        )
        val infCdz = ExternalStudyMaterial(
            externalId = "mock-mat-cdz-3",
            subjectExternalId = "mock-inf",
            subjectName = "Информатика",
            homeworkExternalId = "mock-hw-3",
            title = "ЦДЗ: Рекурсия и динамическое программирование",
            materialType = StudyMaterialType.CDZ,
            url = "https://uchebnik.mos.ru/",
            status = "Выполнено · 95%",
            dueDateIso = today.plusDays(3).toString()
        )

        val homework = listOf(
            ExternalHomework(
                externalId = "mock-hw-1",
                subjectExternalId = "mock-alg",
                subjectName = "Алгебра",
                title = "ЦДЗ: Логарифмические уравнения (№ 412–418)",
                description = "Выполнить цифровое задание и записать решение в тетрадь",
                dueDateIso = today.plusDays(1).toString(),
                isDone = false,
                isDigitalCdz = true,
                materials = listOf(cdzAlg)
            ),
            ExternalHomework(
                externalId = "mock-hw-2",
                subjectExternalId = "mock-phys",
                subjectName = "Физика",
                title = "Параграф 24, задачи 1–4 в конце главы",
                description = "Повторить правило Ленца перед самостоятельной",
                dueDateIso = today.plusDays(2).toString(),
                isDone = false,
                isDigitalCdz = false,
                materials = listOf(physDoc)
            ),
            ExternalHomework(
                externalId = "mock-hw-3",
                subjectExternalId = "mock-inf",
                subjectName = "Информатика",
                title = "ЦДЗ: Задачи на динамическое программирование",
                description = "Решить тест в цифровой библиотеке",
                dueDateIso = today.plusDays(3).toString(),
                isDone = true,
                isDigitalCdz = true,
                materials = listOf(infCdz)
            )
        )

        val attendance = listOf(
            ExternalAttendance("mock-att-1", today.minusDays(4).toString(), status = AttendanceStatus.PRESENT, arrivalTime = "08:19", departureTime = "14:18", reason = "Вход по карте «Москвёнок»"),
            ExternalAttendance("mock-att-2", today.minusDays(3).toString(), status = AttendanceStatus.PRESENT, arrivalTime = "08:22", departureTime = "14:15", reason = "Вход по карте «Москвёнок»"),
            ExternalAttendance("mock-att-3", today.minusDays(2).toString(), status = AttendanceStatus.LATE, arrivalTime = "08:37", departureTime = "14:20", reason = "Опоздание 7 мин"),
            ExternalAttendance("mock-att-4", today.minusDays(1).toString(), subjectExternalId = "mock-hist", subjectName = "История", lessonNumber = 5, status = AttendanceStatus.EXCUSED, reason = "Олимпиада по информатике")
        )

        val periodGrades = listOf(
            ExternalPeriodGrade("mock-pg-alg-q1", "mock-alg", "Алгебра", "1 четверть", PeriodGradeKind.QUARTER, gradeValue = 5, weightedAverage = 4.72),
            ExternalPeriodGrade("mock-pg-alg-yr", "mock-alg", "Алгебра", "Годовая (прогноз)", PeriodGradeKind.YEAR, gradeValue = 5, weightedAverage = 4.67),
            ExternalPeriodGrade("mock-pg-phys-q1", "mock-phys", "Физика", "1 четверть", PeriodGradeKind.QUARTER, gradeValue = 5, weightedAverage = 4.85),
            ExternalPeriodGrade("mock-pg-inf-q1", "mock-inf", "Информатика", "1 четверть", PeriodGradeKind.QUARTER, gradeValue = 5, weightedAverage = 5.00),
            ExternalPeriodGrade("mock-pg-rus-q1", "mock-rus", "Русский язык", "1 четверть", PeriodGradeKind.QUARTER, gradeValue = 4, weightedAverage = 4.35),
            ExternalPeriodGrade("mock-pg-eng-q1", "mock-eng", "Английский язык", "1 четверть", PeriodGradeKind.QUARTER, gradeValue = 5, weightedAverage = 4.90)
        )

        return DiaryFetchResult.Success(
            DiarySyncBundle(
                providerId = DiaryProviderId.MOCK,
                student = DiaryStudentProfile(
                    externalStudentId = "mock-student-10a",
                    displayName = "Демо-ученик (синтетический профиль)",
                    className = "10 «А»",
                    schoolName = "Тестовая школа № 180",
                    regionLabel = "Синтетический стенд"
                ),
                subjects = subjects,
                lessons = lessons,
                grades = grades,
                homework = homework,
                materials = listOf(cdzAlg, physDoc, infCdz),
                attendance = attendance,
                periodFinalGrades = periodGrades,
                isSyntheticDemo = true
            )
        )
    }
}

/**
 * Extensible central registry for all [SchoolDataProvider] implementations.
 */
@Singleton
class DiaryProviderRegistry @Inject constructor(
    val mesh: MeshProvider,
    val mySchool: MySchoolProvider,
    val manual: ManualProvider,
    val fileImport: FileImportProvider,
    val mock: MockProvider
) {
    private val providers: List<SchoolDataProvider> = listOf(mesh, mySchool, fileImport, mock, manual)

    fun all(): List<SchoolDataProvider> = providers
    fun externalConnectable(): List<SchoolDataProvider> = listOf(mesh, mySchool, fileImport, mock)
    fun get(id: DiaryProviderId): SchoolDataProvider = providers.first { it.descriptor.id == id }
    fun authProviderFor(id: DiaryProviderId): DiaryAuthProvider? = get(id).authProvider
    fun clearHttpCaches(accountId: String? = null) {
        mesh.clearResponseCache(accountId)
        mySchool.clearResponseCache(accountId)
    }
}


private fun JsonObject?.scalar(key: String): String? = (this?.get(key) as? JsonPrimitive)?.contentOrNull
