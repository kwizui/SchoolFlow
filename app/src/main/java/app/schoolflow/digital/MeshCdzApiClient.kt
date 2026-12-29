package app.schoolflow.digital

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

open class MeshCdzException(message: String, cause: Throwable? = null) : Exception(message, cause)
class MeshCdzAuthRequiredException(message: String, cause: Throwable? = null) : MeshCdzException(message, cause)
class MeshCdzServerLockedException(val httpCode: Int, val serverCode: String, message: String) : MeshCdzException(message)
class MeshCdzInvalidLaunchLinkException(message: String) : MeshCdzException(message)
class MeshCdzNetworkException(message: String, cause: Throwable? = null) : MeshCdzException(message, cause)
class MeshCdzServiceUnavailableException(val httpCode: Int, message: String, cause: Throwable? = null) : MeshCdzException(message, cause)
class MeshCdzParseException(message: String, cause: Throwable? = null) : MeshCdzException(message, cause)
class MeshCdzEmptyMaterialsException(message: String) : MeshCdzException(message)
class MeshCdzUnsupportedExternalException(message: String, val externalUrl: String) : MeshCdzException(message)

/**
 * Authorized МЭШ ЦДЗ API client (`uchebnik.mos.ru/webtests/exam/rest/secure/...`).
 *
 * Adapted under MIT License from `CdzSolveClient` and `CdzReadApi` in MESH Expressive
 * (Copyright (c) 2026 ametistik1337), rewritten on OkHttp and `kotlinx.serialization`.
 * Zero anti-fraud spoofing, zero logging of auth tokens/cookies/query secrets, and
 * `completeAttempt` is only ever called after explicit user confirmation in the UI.
 */
@Singleton
class MeshCdzApiClient internal constructor(
    private val httpClient: OkHttpClient,
    private val sessionManager: MeshCdzSessionManager,
    private val eomBaseUrl: String = EOM_BASE,
    private val schoolBaseUrl: String = MeshCdzSessionManager.SCHOOL_BASE
) {
    @Inject
    constructor(
        sharedHttpClient: OkHttpClient,
        sessionManager: MeshCdzSessionManager
    ) : this(
        httpClient = sharedHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build(),
        sessionManager = sessionManager
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val secureBase: String get() = "${eomBaseUrl.trimEnd('/')}/webtests/exam/rest/secure"

    /**
     * Resolves a launcher / CMS / specification URL into a direct `/exam/challenge/{id}` URL
     * without starting any server attempt. Returns `null` if the URL cannot be resolved natively.
     */
    suspend fun resolveNativeTargetUrl(ownerKey: String, startUrl: String): String? = withContext(Dispatchers.IO) {
        val trimmedStart = startUrl.trim()
        if (trimmedStart.isBlank()) return@withContext null

        val derived = derivePageUrl(trimmedStart)
        val isLauncher = isLauncherUrl(trimmedStart)
        if (!isLauncher && challengeOf(trimmedStart) != null) return@withContext trimmedStart
        if (derived != null && challengeOf(derived) != null && (!isLauncher || hasFullLrsParams(derived))) {
            return@withContext derived
        }
        if (isFizikonUrl(trimmedStart) || (derived != null && isFizikonUrl(derived))) {
            return@withContext derived ?: trimmedStart
        }
        if (!isResolvableNativeUrl(trimmedStart)) return@withContext null

        val (account, initialTokens) = sessionManager.getSchoolToken(ownerKey, forceRefresh = false)

        var tokens = initialTokens
        // Pre-establish authorized EOM session before hitting uchebnik.mos.ru CMS/launch hops
        // so hop 0 sends Authorization/Profile/Session-Id-External instead of triggering avoidable 403s.
        var eomAuth: MeshCdzSessionAuth? = if (isEomHost(derived ?: trimmedStart)) {
            try {
                sessionManager.ensureSession(
                    ownerKey = ownerKey,
                    referer = "${eomBaseUrl.trimEnd('/')}/exam/",
                    sharingKey = queryParamFromUrl(derived ?: trimmedStart, "sharing_key"),
                    forceRefresh = false
                )
            } catch (err: MeshCdzNetworkException) {
                throw err
            } catch (err: MeshCdzServiceUnavailableException) {
                throw err
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } else null
        var refreshedSchool = false
        var refreshedEom = false
        var triedCmsApi = false
        var cmsConfirmedNonChallenge = false
        var lastHttpError: Int = 0
        var lastNetworkError: IOException? = null
        val visited = HashSet<String>()

        var currentUrl = when {
            isLauncher -> trimmedStart
            derived != null -> cmsMaterialLaunchCandidate(derived, eomBaseUrl) ?: previewEndpointForSpecOrTask(derived, secureBase) ?: derived
            else -> cmsMaterialLaunchCandidate(trimmedStart, eomBaseUrl) ?: previewEndpointForSpecOrTask(trimmedStart, secureBase) ?: trimmedStart
        }
        var lrsDonor = derived ?: trimmedStart

        fun updateDonor(candidate: String) {
            if ('?' in candidate) {
                lrsDonor = mergeQueryParamsIfMissing(candidate, lrsDonor)
            }
        }

        fun executeHop(
            targetUrl: String,
            tokenOverride: String? = null,
            profileIdOverride: String? = null
        ): Triple<Int, String?, String?> {
            val urlToCall = previewEndpointForSpecOrTask(targetUrl, secureBase) ?: targetUrl
            val isUchebnik = isEomHost(urlToCall)
            val cookieMap = sessionManager.buildSeededCookiesForUrl(eomAuth, tokens, account, urlToCall)
            val effectiveToken = tokenOverride?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
                ?: tokens.accessToken.removePrefix("Bearer ").trim()
            val effectivePid = profileIdOverride?.takeIf { it.isNotBlank() } ?: tokens.profileId
            val reqBuilder = Request.Builder()
                .url(urlToCall)
                .get()
                .header("User-Agent", MeshCdzSessionManager.STANDARD_USER_AGENT)
                .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
            val isAllowedMosTarget = isAllowedMosCredentialUrl(urlToCall)
            if (!isUchebnik && isAllowedMosTarget && effectiveToken.isNotBlank()) {
                reqBuilder
                    .header("Authorization", "Bearer $effectiveToken")
                    .header("Auth-Token", effectiveToken)
                    .header("x-mes-subsystem", if (tokens.isCollege) "familypom" else "familymp")
                    .header("client-type", "diary-mobile")
                    .header("x-mes-role", "student")
                if (effectivePid.isNotBlank()) reqBuilder.header("Profile-Id", effectivePid)
            }
            if (isUchebnik && isAllowedMosTarget) {
                reqBuilder
                    .header("Referer", "${eomBaseUrl.trimEnd('/')}/")
                    .header("Origin", eomBaseUrl.trimEnd('/'))
                if (urlToCall.contains("/webtests/exam/rest/secure/", ignoreCase = true)) {
                    reqBuilder.header("X-Mes-Subsystem", "testw")
                }
                eomAuth?.let { auth ->
                    if (auth.userId.isNotBlank()) reqBuilder.header("User-Id", auth.userId)
                    if (auth.profileId.isNotBlank()) reqBuilder.header("Profile-Id", auth.profileId)
                    reqBuilder.header("Profile", auth.profileJson)
                    reqBuilder.header("Authorization", "Bearer ${auth.accessTokenEom}")
                }
            }
            if (isAllowedMosTarget && cookieMap.isNotEmpty()) {
                reqBuilder.header("Cookie", MeshCdzSessionManager.cookieHeader(cookieMap))
            }
            return httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val code = resp.code
                val loc = resp.header("Location")?.trim()
                val retryAfter = resp.header("Retry-After")
                val body = if (code in 200..299) {
                    runCatching { resp.body?.string()?.take(200_000) }.getOrNull()
                } else {
                    if (code == 429) {
                        val backoff = app.schoolflow.diary.session.RequestCoordinator.shared.recordRateLimit(urlToCall, retryAfter)
                        throw MeshCdzServiceUnavailableException(429, backoff.reason)
                    }
                    if (code >= 400) logDiagnostic("hop HTTP $code on ${safePathForLog(urlToCall)}")
                    null
                }
                if (body != null && app.schoolflow.diary.session.AuthenticationErrorHandler.isAccountRestrictionResponse(code, body)) {
                    val backoff = app.schoolflow.diary.session.RequestCoordinator.shared.recordAccountRestriction(urlToCall, retryAfter)
                    throw MeshCdzServiceUnavailableException(429, backoff.reason)
                }
                Triple(code, loc, body)
            }
        }

        for (hop in 0 until 7) {
            if (isResolvedNativeTarget(currentUrl)) {
                return@withContext mergeQueryParamsIfMissing(currentUrl, lrsDonor)
            }
            if (!visited.add(currentUrl)) break

            val (code, loc, body) = try {
                executeHop(currentUrl)
            } catch (e: IOException) {
                lastNetworkError = e
                break
            }
            if (code >= 400) lastHttpError = code

            if (code in 300..399 && !loc.isNullOrBlank()) {
                val nextUrl = resolveRelativeUrl(currentUrl, loc) ?: break
                updateDonor(nextUrl)
                if (isResolvedNativeTarget(nextUrl)) {
                    return@withContext mergeQueryParamsIfMissing(nextUrl, lrsDonor)
                }
                val isAuthRedirect = nextUrl.contains("login.mos.ru", ignoreCase = true) ||
                    nextUrl.contains("/sudir", ignoreCase = true) ||
                    nextUrl.contains("/oauth", ignoreCase = true) ||
                    nextUrl.contains("/acl/api/", ignoreCase = true) ||
                    nextUrl.contains("/authenticate", ignoreCase = true)
                if (isAuthRedirect && !refreshedEom) {
                    refreshedEom = true
                    eomAuth = try {
                        sessionManager.ensureSession(ownerKey, referer = "${eomBaseUrl.trimEnd('/')}/exam/", forceRefresh = true)
                    } catch (err: MeshCdzNetworkException) {
                        throw err
                    } catch (err: MeshCdzServiceUnavailableException) {
                        throw err
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (eomAuth != null) {
                        visited.remove(currentUrl)
                        continue
                    }
                    lastHttpError = 401
                }
                currentUrl = cmsMaterialLaunchCandidate(nextUrl, eomBaseUrl) ?: nextUrl
                continue
            }

            // Only attempt auth refresh on HTTP 401 (NEVER force-rotate on HTTP 403 endpoint denials!).
            if (code == 401) {
                if (!isEomHost(currentUrl) && !refreshedSchool) {
                    refreshedSchool = true
                    val refreshed = try {
                        sessionManager.getSchoolToken(ownerKey, forceRefresh = true, failedToken = tokens.accessToken)
                    } catch (err: MeshCdzNetworkException) {
                        throw err
                    } catch (err: MeshCdzServiceUnavailableException) {
                        throw err
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (refreshed != null) {
                        tokens = refreshed.second
                        visited.remove(currentUrl)
                        continue
                    }
                } else if (isEomHost(currentUrl) && !refreshedEom) {
                    refreshedEom = true
                    eomAuth = try {
                        sessionManager.ensureSession(ownerKey, referer = "${eomBaseUrl.trimEnd('/')}/exam/", forceRefresh = true)
                    } catch (err: MeshCdzNetworkException) {
                        throw err
                    } catch (err: MeshCdzServiceUnavailableException) {
                        throw err
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (eomAuth != null) {
                        visited.remove(currentUrl)
                        continue
                    }
                }
            }

            val launchAttrs = body?.let(::extractActivityLaunchAttrs)
            val urlEndpoint = launcherUrlEndpoint(currentUrl)
            if (urlEndpoint != null) {
                val (urlCode, urlLoc, urlBody) = try {
                    executeHop(
                        targetUrl = urlEndpoint,
                        tokenOverride = launchAttrs?.authBearer,
                        profileIdOverride = launchAttrs?.profileId
                    )
                } catch (e: IOException) {
                    lastNetworkError = e
                    Triple(0, null, null)
                }
                if (urlCode >= 400) lastHttpError = urlCode
                val target = extractLauncherUrlEndpointTarget(urlLoc, urlBody, urlEndpoint, eomBaseUrl, secureBase)
                if (target != null) {
                    updateDonor(target)
                    if (isResolvedNativeTarget(target)) {
                        return@withContext mergeQueryParamsIfMissing(target, lrsDonor)
                    }
                    if (target != currentUrl) {
                        currentUrl = cmsMaterialLaunchCandidate(target, eomBaseUrl) ?: target
                        continue
                    }
                }
            }

            if (!body.isNullOrBlank()) {
                val bodyTarget = extractNativeTargetFromBody(body, currentUrl, eomBaseUrl, secureBase)
                if (bodyTarget != null) {
                    updateDonor(bodyTarget)
                    if (isResolvedNativeTarget(bodyTarget)) {
                        return@withContext mergeQueryParamsIfMissing(bodyTarget, lrsDonor)
                    }
                    if (bodyTarget != currentUrl) {
                        currentUrl = cmsMaterialLaunchCandidate(bodyTarget, eomBaseUrl) ?: bodyTarget
                        continue
                    }
                }
                if (currentUrl.contains("/cms/api/v5/materials/", ignoreCase = true) && code in 200..299) {
                    val metaObj = parseJsonObjectOrEmpty(body)
                    if (metaObj.isNotEmpty()) {
                        val summary = app.schoolflow.digital.engine.CdzNormalizer.extractCmsMaterialMeta(metaObj)
                        logDiagnostic(
                            "cms_v5_meta type=${summary.type.ifBlank { "none" }} " +
                                "hasChallenge=${summary.challengeId.isNotBlank()} " +
                                "hasSpec=${summary.testSpecificationId.isNotBlank()} " +
                                "isTest=${summary.isInteractiveTest} " +
                                "urls=${summary.candidateUrls.size} " +
                                "keys=${metaObj.keys.take(15).joinToString(",")}"
                        )
                        if (summary.challengeId.isNotBlank()) {
                            return@withContext mergeQueryParamsIfMissing(
                                "${eomBaseUrl.trimEnd('/')}/exam/challenge/${summary.challengeId}",
                                lrsDonor
                            )
                        }
                        if (summary.testSpecificationId.isNotBlank()) {
                            currentUrl = "$secureBase/challenge/specification/${summary.testSpecificationId}/preview?mode=default"
                            continue
                        }
                        val nextCandidate = summary.candidateUrls
                            .mapNotNull { resolveRelativeUrl(currentUrl, it) }
                            .firstOrNull { cand ->
                                cand !in visited &&
                                    isAllowedMosCredentialUrl(cand) &&
                                    (isResolvedNativeTarget(cand) || isResolvableNativeUrl(cand))
                            }
                        if (nextCandidate != null) {
                            updateDonor(nextCandidate)
                            if (isResolvedNativeTarget(nextCandidate)) {
                                return@withContext mergeQueryParamsIfMissing(nextCandidate, lrsDonor)
                            }
                            currentUrl = cmsMaterialLaunchCandidate(nextCandidate, eomBaseUrl) ?: nextCandidate
                            continue
                        }
                        if (!summary.isInteractiveTest) {
                            cmsConfirmedNonChallenge = true
                            break
                        }
                    }
                }
            }

            val cmsUuid = CMS_MATERIAL_UUID.find(currentUrl)?.groupValues?.getOrNull(1)
            if (!triedCmsApi && !cmsUuid.isNullOrBlank()) {
                triedCmsApi = true
                // Clear 403/404 from /launch before probing authorized CMS v5 metadata directly
                if (code == 403 || code == 404) {
                    lastHttpError = 0
                }
                currentUrl = "${eomBaseUrl.trimEnd('/')}/cms/api/v5/materials/$cmsUuid"
                continue
            }
            break
        }

        val fallbackDerived = derived?.takeIf { isResolvedNativeTarget(it) }?.let { mergeQueryParamsIfMissing(it, lrsDonor) }
        if (fallbackDerived != null) return@withContext fallbackDerived

        if (cmsConfirmedNonChallenge) {
            return@withContext null
        }

        // Propagate real cause instead of masking auth/network/server failures as "missing material"!
        if (lastNetworkError != null) {
            throw MeshCdzNetworkException(
                "Нет связи с сервером МЭШ. Проверьте подключение к интернету.",
                lastNetworkError
            )
        }
        when {
            lastHttpError == 401 ->
                throw MeshCdzAuthRequiredException("Доступ к Библиотеке МЭШ не подтверждён. Основная сессия сохранена.")
            lastHttpError == 403 ->
                throw MeshCdzUnsupportedExternalException("Доступ к материалу ограничен на стороне МЭШ. Откройте его в официальном браузере.", derived ?: trimmedStart)
            lastHttpError == 429 || lastHttpError >= 500 ->
                throw MeshCdzServiceUnavailableException(lastHttpError, "Сервис МЭШ временно недоступен. Попробуйте позже.")
        }
        null
    }

    /**
     * Fetches detailed homework materials from МЭШ `POST /api/family/materials/v1/additional_materials`
     * (adapted from `MeshRepositoryMaterials.kt` in MESH Expressive, MIT License).
     */
    suspend fun fetchAdditionalMaterials(
        ownerKey: String,
        refs: List<MaterialRef>
    ): List<DetailedMaterial> = withContext(Dispatchers.IO) {
        if (refs.isEmpty()) return@withContext emptyList()
        var (account, tokens) = sessionManager.getSchoolToken(ownerKey, forceRefresh = false)
        val url = "${schoolBaseUrl.trimEnd('/')}/api/family/materials/v1/additional_materials"
        val bodyStr = buildAdditionalMaterialsRequestJson(refs)

        fun executeOnceWith(curTokens: app.schoolflow.diary.DiaryOAuthTokens): HttpResult {
            val bearer = curTokens.accessToken.removePrefix("Bearer ").trim()
            val roleId = if (curTokens.isCollege) curTokens.roleId.ifBlank { "32" } else if (curTokens.roleId == "2") "2" else "1"
            val pid = curTokens.profileId.ifBlank { account.externalStudentId }
            val req = Request.Builder()
                .url(url)
                .post(bodyStr.toRequestBody("application/json".toMediaType()))
                .header("User-Agent", MeshCdzSessionManager.STANDARD_USER_AGENT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $bearer")
                .header("Auth-Token", bearer)
                .header("x-mes-subsystem", if (curTokens.isCollege) "familypom" else "familymp")
                .header("client-type", "diary-mobile")
                .header("x-mes-globalroleid", roleId)
                .apply {
                    if (pid.isNotBlank()) header("Profile-Id", pid)
                }
                .build()
            return executeOnce(req)
        }

        var res = executeOnceWith(tokens)
        if (res.code == 401) {
            val refreshed = sessionManager.getSchoolToken(ownerKey, forceRefresh = true, failedToken = tokens.accessToken)
            account = refreshed.first
            tokens = refreshed.second
            res = executeOnceWith(tokens)
        }
        if (res.code == 401) {
            throw MeshCdzAuthRequiredException("Сессия МЭШ истекла. Повторите вход.")
        }
        if (res.code == 403) {
            logDiagnostic("additional_materials HTTP 403")
            throw MeshCdzUnsupportedExternalException(
                "Доступ к дополнительным материалам ограничен на стороне МЭШ.",
                url
            )
        }
        if (res.code == 429 || res.code >= 500) {
            throw MeshCdzServiceUnavailableException(res.code, "Сервис материалов МЭШ временно недоступен. Попробуйте позже.")
        }
        if (res.code !in 200..299) {
            logDiagnostic("additional_materials HTTP ${res.code}")
            throw MeshCdzException("Не удалось получить список материалов. Попробуйте позже.")
        }
        parseAdditionalMaterialsResponseStrict(res.body)
    }

    /**
     * Fetches a signed launch URL from МЭШ `GET /api/{ej|profeducation}/partners/v1/homeworks/launch`.
     * Redirects are disabled so `Location`, JSON `url`/`link`, or plain-text URLs are extracted cleanly.
     */
    suspend fun fetchHomeworkLaunchUrl(
        ownerKey: String,
        materialUuid: String,
        homeworkEntryId: Long
    ): String? = withContext(Dispatchers.IO) {
        if (materialUuid.isBlank() || homeworkEntryId <= 0L) return@withContext null
        val (account, initialTokens) = sessionManager.getSchoolToken(ownerKey, forceRefresh = false)
        val encodedMat = URLEncoder.encode(materialUuid, "UTF-8")

        fun attempt(curTokens: app.schoolflow.diary.DiaryOAuthTokens): Triple<String?, Int, String> {
            val prefix = if (curTokens.isCollege) "api/profeducation" else "api/ej"
            val launchUrl = "${schoolBaseUrl.trimEnd('/')}/$prefix/partners/v1/homeworks/launch?material_id=$encodedMat&homework_entry_id=$homeworkEntryId"
            val bearer = curTokens.accessToken.removePrefix("Bearer ").trim()
            val pidCandidates = listOfNotNull(
                curTokens.profileId.takeIf { it.isNotBlank() },
                account.externalStudentId.takeIf { it.isNotBlank() && it.all(Char::isDigit) },
                extractJwtSub(bearer)
            ).distinct().ifEmpty { listOf("") }
            var lastCode = 0
            var lastBody = ""
            for (pid in pidCandidates) {
                val req = Request.Builder()
                    .url(launchUrl)
                    .get()
                    .header("User-Agent", MeshCdzSessionManager.STANDARD_USER_AGENT)
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $bearer")
                    .header("Auth-Token", bearer)
                    .header("x-mes-subsystem", if (curTokens.isCollege) "familypom" else "familymp")
                    .header("client-type", "diary-mobile")
                    .header("x-mes-role", "student")
                    .apply { if (pid.isNotBlank()) header("Profile-Id", pid) }
                    .build()
                try {
                    httpClient.newCall(req).execute().use { resp ->
                        lastCode = resp.code
                        val loc = resp.header("Location")?.trim()
                        val raw = resp.body?.string()?.trim().orEmpty()
                        lastBody = raw
                        val candidate = extractLaunchUrlCandidate(loc, raw, schoolBaseUrl)
                        if (!candidate.isNullOrBlank()) {
                            return Triple(candidate, lastCode, lastBody)
                        }
                        val retryableAuth = lastCode == 401 || lastCode == 403 || raw.contains("access_denied", ignoreCase = true)
                        if (!retryableAuth) return Triple(null, lastCode, lastBody)
                    }
                } catch (e: IOException) {
                    throw MeshCdzNetworkException("Нет связи с сервером МЭШ при получении ссылки ЦДЗ.", e)
                }
            }
            return Triple(null, lastCode, lastBody)
        }

        var (resolved, lastCode, _) = attempt(initialTokens)
        if (!resolved.isNullOrBlank()) return@withContext resolved
        if (lastCode == 401 || lastCode == 403) {
            val refreshed = sessionManager.getSchoolToken(ownerKey, forceRefresh = true, failedToken = initialTokens.accessToken)
            val second = attempt(refreshed.second)
            resolved = second.first
            lastCode = second.second
            if (!resolved.isNullOrBlank()) return@withContext resolved
        }
        logDiagnostic("partners/homeworks/launch HTTP $lastCode")
        when {
            lastCode == 401 || lastCode == 403 ->
                throw MeshCdzAuthRequiredException("Сессия МЭШ истекла или доступ к заданию ограничен.")
            lastCode == 429 || lastCode >= 500 ->
                throw MeshCdzServiceUnavailableException(lastCode, "Сервис МЭШ временно недоступен. Попробуйте позже.")
        }
        null
    }

    /**
     * End-to-end resolver for real МЭШ homework digital materials when a stored `StudyMaterialEntity`
     * lacks a signed launch URL (e.g., only UUID/metadata from `homeworks/short` or stale link).
     * Never returns fake/demo data and propagates typed errors cleanly.
     */
    suspend fun resolveHomeworkMaterialLaunchUrl(
        ownerKey: String,
        materialUuid: String,
        homeworkEntryId: Long? = null,
        homeworkEntryStudentId: Long? = null,
        officialUrl: String = "",
        dueEpochDay: Long? = null
    ): String? = withContext(Dispatchers.IO) {
        val baseUrl = schoolBaseUrl.trimEnd('/')
        var resolvedUuid = materialUuid.trim().takeIf(::isUuid)
            ?: extractMaterialUuidFromUrl(officialUrl)
        var resolvedEntryId = homeworkEntryId?.takeIf { it > 0L }
            ?: queryParamFromUrl(officialUrl, "homework_entry_id").toLongOrNull()?.takeIf { it > 0L }
        var fallbackCandidateUrl: String? = officialUrl.trim().takeIf { it.isNotBlank() && isResolvableNativeUrl(it) }

        // Step 1: If we already have UUID + homework_entry_id, request signed launch URL immediately.
        if (!resolvedUuid.isNullOrBlank() && resolvedEntryId != null && resolvedEntryId > 0L) {
            val signed = fetchHomeworkLaunchUrl(ownerKey, resolvedUuid, resolvedEntryId)
            if (!signed.isNullOrBlank()) return@withContext signed
        }

        // Step 2: Query family/web/v1/homeworks to discover missing homework_entry_id and material refs.
        val (account, tokens) = sessionManager.getSchoolToken(ownerKey, forceRefresh = false)
        val studentId = account.externalStudentId.takeIf { it.isNotBlank() } ?: tokens.profileId
        if (!tokens.isCollege && studentId.isNotBlank()) {
            val center = dueEpochDay?.takeIf { it > 0L }?.let { LocalDate.ofEpochDay(it) } ?: LocalDate.now()
            val fromStr = center.minusDays(30).toString()
            val toStr = center.plusDays(30).toString()
            val webHwUrl = "$baseUrl/api/family/web/v1/homeworks?student_id=$studentId&from=$fromStr&to=$toStr"
            val bearer = tokens.accessToken.removePrefix("Bearer ").trim()
            val webReq = Request.Builder()
                .url(webHwUrl)
                .get()
                .header("User-Agent", MeshCdzSessionManager.STANDARD_USER_AGENT)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $bearer")
                .header("Auth-Token", bearer)
                .header("x-mes-subsystem", "familyweb")
                .header("client-type", "web")
                .apply {
                    if (tokens.profileId.isNotBlank()) header("Profile-Id", tokens.profileId)
                }
                .build()
            val webRes = runCatching { executeOnce(webReq) }.getOrNull()
            if (webRes != null && webRes.code in 200..299) {
                val matched = findHomeworkMaterialRefInWebPayload(
                    rawBody = webRes.body,
                    targetUuid = resolvedUuid,
                    targetEntryStudentId = homeworkEntryStudentId,
                    targetEntryId = resolvedEntryId
                )
                if (matched != null) {
                    if (resolvedUuid.isNullOrBlank()) resolvedUuid = matched.uuid
                    if (resolvedEntryId == null) resolvedEntryId = matched.homeworkEntryId
                    val detailedList = runCatching {
                        fetchAdditionalMaterials(ownerKey, listOf(matched))
                    }.getOrElse { err ->
                        if (err is MeshCdzAuthRequiredException || err is MeshCdzNetworkException || err is MeshCdzServiceUnavailableException) {
                            throw err
                        }
                        emptyList()
                    }
                    val bestMat = detailedList.firstOrNull { mat ->
                        mat.uuid.equals(resolvedUuid, ignoreCase = true)
                    } ?: detailedList.firstOrNull()
                    if (bestMat != null) {
                        val direct = bestMat.bestLaunchUrl
                        if (!direct.isNullOrBlank()) fallbackCandidateUrl = direct
                    }
                    if (resolvedEntryId != null && resolvedEntryId > 0L) {
                        val signed = fetchHomeworkLaunchUrl(ownerKey, resolvedUuid, resolvedEntryId)
                        if (!signed.isNullOrBlank()) return@withContext signed
                    }
                }
            } else if (webRes != null && (webRes.code == 401 || webRes.code == 403)) {
                throw MeshCdzAuthRequiredException("Сессия МЭШ истекла. Повторите вход.")
            } else if (webRes != null && (webRes.code == 429 || webRes.code >= 500)) {
                throw MeshCdzServiceUnavailableException(webRes.code, "Сервис МЭШ временно недоступен. Попробуйте позже.")
            }
        }

        // Step 3: If we have a UUID without homework_entry_id, query additional_materials directly.
        if (resolvedUuid != null) {
            val detailedList = runCatching {
                fetchAdditionalMaterials(
                    ownerKey,
                    listOf(
                        MaterialRef(
                            uuid = resolvedUuid,
                            selectedMode = "execute",
                            purpose = "for_home",
                            homeworkEntryStudentId = homeworkEntryStudentId
                        )
                    )
                )
            }.getOrElse { err ->
                if (err is MeshCdzAuthRequiredException || err is MeshCdzNetworkException || err is MeshCdzServiceUnavailableException) {
                    throw err
                }
                emptyList()
            }
            val bestMat = detailedList.firstOrNull { it.uuid.equals(resolvedUuid, ignoreCase = true) }
                ?: detailedList.firstOrNull()
            if (bestMat?.bestLaunchUrl?.isNotBlank() == true) {
                fallbackCandidateUrl = bestMat.bestLaunchUrl
            }
            if (fallbackCandidateUrl.isNullOrBlank()) {
                fallbackCandidateUrl = "${eomBaseUrl.trimEnd('/')}/cms/materials/$resolvedUuid/launch"
            }
        }

        fallbackCandidateUrl
    }

    suspend fun ensureSession(ownerKey: String, pageUrl: String, forceRefresh: Boolean = false): MeshCdzSessionAuth =
        sessionManager.ensureSession(
            ownerKey = ownerKey,
            referer = pageUrl.ifBlank { "${eomBaseUrl.trimEnd('/')}/exam/" },
            sharingKey = queryParamFromUrl(pageUrl, "sharing_key"),
            forceRefresh = forceRefresh
        )

    /** Read-only specification preview for CMS materials exposing `test_specification_id`. */
    suspend fun fetchSpecPreview(ownerKey: String, specId: String): JsonObject =
        withContext(Dispatchers.IO) {
            if (specId.isBlank() || !specId.all(Char::isDigit)) {
                throw MeshCdzUnsupportedExternalException("Некорректный идентификатор спецификации.", "")
            }
            val pageUrl = "${eomBaseUrl.trimEnd('/')}/exam/"
            val url = "$secureBase/challenge/specification/$specId/preview?mode=default"
            val result = executeWithTransientRetry {
                executeWithSessionRetry(ownerKey, pageUrl) { auth ->
                    buildRequest(url, auth, pageUrl, contentType = "application/json")
                }
            }
            throwIfLockedOrAuthOrUnavailable(result.code, result.body, "specPreview")
            parseJsonObjectStrict(result.body, "спецификации ЦДЗ")
        }

    /** Non-fatal read-only challenge metadata (`last_attempt_id`, `number_of_attempt`, `allowed_tries`). */
    suspend fun challengeInfo(ownerKey: String, challenge: String, pageUrl: String): JsonObject =
        withContext(Dispatchers.IO) {
            val url = "$secureBase/challenge/$challenge/info"
            val result = executeWithTransientRetry {
                executeWithSessionRetry(ownerKey, pageUrl) { auth ->
                    buildRequest(url, auth, pageUrl, contentType = "application/json")
                }
            }
            throwIfLockedOrAuthOrUnavailable(result.code, result.body, "challengeInfo")
            val infoObj = parseJsonObjectStrict(result.body, "информации о ЦДЗ")
            val availUntil = (infoObj["available_until"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val taskTotal = (infoObj["task_total_count"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val numAtt = (infoObj["number_of_attempt"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val allowed = (infoObj["allowed_tries"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            logDiagnostic("challengeInfo total=$taskTotal attempts=$numAtt allowed=$allowed hasUntil=${availUntil.isNotBlank()} keys=${infoObj.keys.joinToString(",")}")
            infoObj
        }

    /** Starts or resumes an official attempt. MUST only be called after explicit user action. */
    suspend fun startAttempt(
        ownerKey: String,
        challenge: String,
        pageUrl: String,
        allowEmptyFallback: Boolean = true
    ): JsonObject = withContext(Dispatchers.IO) {
        val auth = ensureSession(ownerKey, pageUrl)
        val fetchOverrides = performFetchLaunchHandshake(pageUrl, auth)
        val personId = auth.personId.toLongOrNull()?.takeIf { it > 0L }
            ?: auth.userId.toLongOrNull()?.takeIf { it > 0L }
            ?: 0L
        val lrsObj = buildStartAttemptLrsJson(
            pageUrl = pageUrl,
            challenge = challenge,
            regionCode = 77,
            fallbackPersonId = personId,
            homePage = "https://school.mos.ru",
            eomBaseUrl = eomBaseUrl,
            overrides = fetchOverrides
        )
        val isCorrupted = (lrsObj?.get("contextCorrupted") as? JsonPrimitive)?.contentOrNull == "true"
        if (isCorrupted && !allowEmptyFallback) {
            throw MeshCdzInvalidLaunchLinkException(
                "Ссылка на задание устарела. Обновите расписание и домашние задания."
            )
        }
        val lrsBody = if (lrsObj != null && !isCorrupted) {
            lrsObj.toString().toRequestBody("application/json".toMediaType())
        } else {
            null
        }
        val emptyBody = "{}".toRequestBody("application/json".toMediaType())

        val url = "$secureBase/challenge/$challenge/start-attempt"
        val res = executeStartAttemptWithFallback(
            lrsBody = lrsBody,
            emptyBody = emptyBody,
            allowEmptyFallback = allowEmptyFallback
        ) { body, contentType ->
            executeWithSessionRetry(ownerKey, pageUrl) { curAuth ->
                buildRequest(url, curAuth, pageUrl, contentType = contentType) {
                    post(body)
                }
            }
        }
        res
    }

    /** Saves a single answer to МЭШ (`multipart/form-data` part `request`). */
    suspend fun sendAnswer(
        ownerKey: String,
        taskId: Long,
        attemptId: Long,
        answerPayload: JsonObject,
        pageUrl: String
    ) = withContext(Dispatchers.IO) {
        // Proactively refresh EOM token (15-minute TTL; server may respond 500 on stale token)
        ensureSession(ownerKey, pageUrl, forceRefresh = false)
        val requestJson = buildJsonObject {
            put("challenge_task_id", taskId)
            put("challenge_attempt_id", attemptId)
            put("answer", answerPayload)
        }.toString()
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("request", "blob", requestJson.toRequestBody("application/json".toMediaType()))
            .build()
        val url = "$secureBase/challenge/task/answer"
        val result = executeWithTransientRetry {
            executeWithSessionRetry(ownerKey, pageUrl) { auth ->
                buildRequest(url, auth, pageUrl, contentType = null) {
                    post(multipart)
                }
            }
        }
        throwIfLockedOrAuthOrUnavailable(result.code, result.body, "saveAnswer")
        if (result.code !in 200..299) {
            logDiagnostic("saveAnswer HTTP ${result.code}")
            throw MeshCdzException("Не удалось сохранить ответ (HTTP ${result.code}). Попробуйте ещё раз.")
        }
    }

    /**
     * Finalizes the official МЭШ attempt.
     * Callers MUST gate this behind an explicit user confirmation dialog.
     */
    suspend fun completeAttempt(ownerKey: String, challenge: String, pageUrl: String) = withContext(Dispatchers.IO) {
        ensureSession(ownerKey, pageUrl, forceRefresh = false)
        val bodyStr = buildJsonObject {
            put("challenge_id", challenge.toLongOrNull() ?: 0L)
        }.toString()
        val url = "$secureBase/challenge/$challenge/complete_attempt"
        // Never blindly retry complete_attempt on ambiguous network drop (double-submit safety).
        val result = executeWithSessionRetry(ownerKey, pageUrl) { auth ->
            buildRequest(url, auth, pageUrl, contentType = "application/json") {
                post(bodyStr.toRequestBody("application/json".toMediaType()))
            }
        }
        throwIfLockedOrAuthOrUnavailable(result.code, result.body, "completeAttempt")
        if (result.code !in 200..299) {
            logDiagnostic("completeAttempt HTTP ${result.code}")
            throw MeshCdzException("Не удалось завершить попытку (HTTP ${result.code}). Попробуйте ещё раз.")
        }
    }

    suspend fun attemptResult(ownerKey: String, challenge: String, attemptId: Long, pageUrl: String): JsonObject =
        withContext(Dispatchers.IO) {
            val url = "$secureBase/challenge/$challenge/attempt/$attemptId/result"
            val result = executeWithTransientRetry {
                executeWithSessionRetry(ownerKey, pageUrl) { auth ->
                    buildRequest(url, auth, pageUrl, contentType = "application/json")
                }
            }
            throwIfLockedOrAuthOrUnavailable(result.code, result.body, "attemptResult")
            if (result.code !in 200..299) {
                logDiagnostic("attemptResult HTTP ${result.code}")
                throw MeshCdzException("Не удалось загрузить результат (HTTP ${result.code}). Попробуйте позже.")
            }
            parseJsonObjectStrict(result.body, "официального результата")
        }

    suspend fun attemptHistory(ownerKey: String, challenge: String, pageUrl: String): JsonObject =
        withContext(Dispatchers.IO) {
            val mineUrl = "$secureBase/challenge/$challenge/assignments/my"
            val mine = executeWithTransientRetry {
                executeWithSessionRetry(ownerKey, pageUrl) { auth ->
                    buildRequest(mineUrl, auth, pageUrl, contentType = "application/json")
                }
            }
            throwIfLockedOrAuthOrUnavailable(mine.code, mine.body, "attemptHistory", allow500Fallback = true)
            if (mine.code !in 200..299) {
                if (mine.code == 404 || mine.code == 500) {
                    val info = runCatching { challengeInfo(ownerKey, challenge, pageUrl) }.getOrNull()
                    val lastId = (info?.get("last_attempt_id") as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
                    val count = (info?.get("number_of_attempt") as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
                    val fallbackAttempts = mutableListOf<JsonElement>()
                    if (lastId > 0L) {
                        val res = runCatching { attemptResult(ownerKey, challenge, lastId, pageUrl) }.getOrNull()
                        val attInfo = res?.get("attempt_info") as? JsonObject
                        if (attInfo != null) {
                            val merged = LinkedHashMap<String, JsonElement>(attInfo)
                            merged["attempt_id"] = JsonPrimitive(lastId)
                            fallbackAttempts += JsonObject(merged)
                        }
                    }
                    if (fallbackAttempts.isNotEmpty() || count == 0) {
                        return@withContext JsonObject(mapOf("attempts" to JsonArray(fallbackAttempts)))
                    }
                }
                logDiagnostic("attemptHistory HTTP ${mine.code}")
                throw MeshCdzException("Не удалось загрузить историю попыток. Попробуйте позже.")
            }
            val mineJson = parseJsonObjectOrEmpty(mine.body)
            val contextId = ((mineJson["assignment"] as? JsonObject)?.get("assignment_context_id") as? JsonPrimitive)
                ?.longOrNull ?: 0L
            val collected = mutableListOf<JsonElement>()
            if (contextId > 0L) {
                val ctxUrl = "$secureBase/challenge/assignment/context/$contextId/result"
                val ctxResp = executeWithSessionRetry(ownerKey, pageUrl) { auth ->
                    buildRequest(ctxUrl, auth, pageUrl, contentType = "application/json")
                }
                if (ctxResp.code in 200..299) {
                    val ctxJson = parseJsonObjectOrEmpty(ctxResp.body)
                    (ctxJson["user_results"] as? JsonArray)?.forEach { group ->
                        val gObj = group as? JsonObject ?: return@forEach
                        (gObj["attempts"] as? JsonArray)?.forEach { collected += it }
                    }
                }
            }
            val out = LinkedHashMap<String, JsonElement>(mineJson)
            out["attempts"] = JsonArray(collected)
            JsonObject(out)
        }

    suspend fun materialMetadata(ownerKey: String, materialId: String): JsonObject? =
        runCatching { materialMetadataStrict(ownerKey, materialId) }.getOrNull()

    /**
     * Strict variant of [materialMetadata] that preserves real error categories (401/403/429/5xx,
     * network, malformed JSON) so [CdzContentClassifier] never disguises failures as ViewOnly.
     */
    suspend fun materialMetadataStrict(ownerKey: String, materialId: String): JsonObject = withContext(Dispatchers.IO) {
        if (materialId.isBlank()) {
            throw MeshCdzUnsupportedExternalException("Отсутствует идентификатор материала.", "")
        }
        val url = "${eomBaseUrl.trimEnd('/')}/cms/api/v5/materials/$materialId"
        val res = executeWithSessionRetry(ownerKey, "${eomBaseUrl.trimEnd('/')}/material/$materialId") { auth ->
            buildRequest(url, auth, "${eomBaseUrl.trimEnd('/')}/material/$materialId", contentType = "application/json")
        }
        when {
            res.code == 401 ->
                throw MeshCdzAuthRequiredException("Доступ к Библиотеке МЭШ не подтверждён. Основная сессия сохранена.")
            res.code == 403 ->
                throw MeshCdzUnsupportedExternalException(
                    "Доступ к содержимому материала ограничен на стороне МЭШ.",
                    "${eomBaseUrl.trimEnd('/')}/cms/materials/$materialId/launch"
                )
            res.code == 404 ->
                throw MeshCdzUnsupportedExternalException(
                    "Метаданные материала не найдены на стороне МЭШ.",
                    "${eomBaseUrl.trimEnd('/')}/cms/materials/$materialId/launch"
                )
            res.code == 429 || res.code >= 500 ->
                throw MeshCdzServiceUnavailableException(res.code, "Сервис Библиотеки МЭШ временно недоступен.")
            res.code !in 200..299 ->
                throw MeshCdzServiceUnavailableException(res.code, "Не удалось получить структуру материала.")
        }
        val parsed = parseJsonObjectStrict(res.body, "материала МЭШ")
        if (parsed.isEmpty()) {
            throw MeshCdzParseException("Пустой ответ структуры материала МЭШ.")
        }
        val summary = app.schoolflow.digital.engine.CdzNormalizer.extractCmsMaterialMeta(parsed)
        val cmKeys = (parsed["custom_meta"] as? JsonObject)?.keys?.take(20)?.joinToString(",").orEmpty()
        val bt = (parsed["business_type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val ot = (parsed["opening_type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        logDiagnostic(
            "cms_v5_meta_strict type=${summary.type.ifBlank { "none" }} bt=$bt ot=$ot " +
                "hasChallenge=${summary.challengeId.isNotBlank()} " +
                "hasSpec=${summary.testSpecificationId.isNotBlank()} " +
                "isTest=${summary.isInteractiveTest} " +
                "urls=${summary.candidateUrls.size} " +
                "cmKeys=$cmKeys"
        )
        parsed
    }

    /** Downloads protected image bytes from allowed HTTPS `mos.ru` hosts with strict 8 MB limit. */
    suspend fun downloadAuthorizedImageBytes(ownerKey: String, rawUrl: String): ByteArray? = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (!DigitalAssignmentValidator.isSafeHttpsUrl(url)) return@withContext null
        val isMosHost = isAllowedMosCredentialUrl(url)
        val auth = if (isMosHost) runCatching { sessionManager.ensureSession(ownerKey, "${eomBaseUrl.trimEnd('/')}/exam/") }.getOrNull() else null
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", MeshCdzSessionManager.STANDARD_USER_AGENT)
            .header("Accept", "image/*,*/*;q=0.5")
        if (isMosHost && auth != null) {
            reqBuilder.header("Authorization", "Bearer ${auth.accessTokenEom}")
            reqBuilder.header("Referer", "${eomBaseUrl.trimEnd('/')}/")
            if (auth.cookies.isNotEmpty()) reqBuilder.header("Cookie", auth.cookieHeader())
        }
        runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                if (body.contentLength() > MAX_IMAGE_BYTES) return@use null
                val stream = body.byteStream()
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_IMAGE_BYTES) return@use null
                    out.write(buf, 0, n)
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) null else bytes
            }
        }.getOrNull()
    }

    internal data class HttpResult(val code: Int, val body: String)

    private suspend fun executeWithSessionRetry(
        ownerKey: String,
        pageUrl: String,
        requestFactory: (MeshCdzSessionAuth) -> Request
    ): HttpResult {
        var auth = ensureSession(ownerKey, pageUrl, forceRefresh = false)
        var result = executeOnce(requestFactory(auth))
        when (result.code) {
            // HARD ISOLATION: refresh EOM session at most once strictly on HTTP 401.
            // Never invalidate & force-rebootstrap OAuth on HTTP 403 (permissions) or HTTP 500 (server error).
            401 -> {
                auth = sessionManager.ensureSession(
                    ownerKey, referer = pageUrl.ifBlank { eomBaseUrl.trimEnd('/') + "/exam/" },
                    sharingKey = queryParamFromUrl(pageUrl, "sharing_key"),
                    forceRefresh = true, rejected = auth
                )
                result = executeOnce(requestFactory(auth))
                if (result.code == 401) sessionManager.discardRejected(ownerKey, auth)
            }
        }
        return result
    }

    private fun executeOnce(request: Request): HttpResult {
        when (val gate = app.schoolflow.diary.session.RequestCoordinator.shared.checkAllowed(request.url.toString())) {
            is app.schoolflow.diary.session.RequestGateResult.Blocked ->
                throw MeshCdzServiceUnavailableException(429, gate.backoff.reason)
            app.schoolflow.diary.session.RequestGateResult.Allowed -> Unit
        }
        return try {
            httpClient.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (app.schoolflow.diary.session.AuthenticationErrorHandler.isAccountRestrictionResponse(resp.code, raw)) {
                    val backoff = app.schoolflow.diary.session.RequestCoordinator.shared.recordAccountRestriction(
                        request.url.toString(), resp.header("Retry-After")
                    )
                    throw MeshCdzServiceUnavailableException(429, backoff.reason)
                }
                if (resp.code == 429) {
                    val backoff = app.schoolflow.diary.session.RequestCoordinator.shared.recordRateLimit(
                        request.url.toString(), resp.header("Retry-After")
                    )
                    throw MeshCdzServiceUnavailableException(429, backoff.reason)
                }
                HttpResult(resp.code, raw)
            }
        } catch (e: IOException) {
            throw MeshCdzNetworkException("Нет связи с сервером МЭШ. Проверьте интернет.", e)
        }
    }

    private fun buildRequest(
        url: String,
        auth: MeshCdzSessionAuth,
        referer: String,
        contentType: String? = "application/json",
        customize: Request.Builder.() -> Unit = { get() }
    ): Request = Request.Builder()
        .url(url)
        .header("User-Agent", MeshCdzSessionManager.STANDARD_USER_AGENT)
        .header("Accept", "application/json;charset=UTF-8")
        .header("X-Mes-Subsystem", "testw")
        .header("Origin", eomBaseUrl.trimEnd('/'))
        .header("Referer", referer.ifBlank { "${eomBaseUrl.trimEnd('/')}/exam/" })
        .header("Authorization", "Bearer ${auth.accessTokenEom}")
        .header("Profile", auth.profileJson)
        .apply {
            if (contentType != null) header("Content-Type", contentType)
            if (auth.userId.isNotBlank()) header("User-Id", auth.userId)
            if (auth.profileId.isNotBlank()) header("Profile-Id", auth.profileId)
            val sharingKey = queryParamFromUrl(referer, "sharing_key")
            if (sharingKey.isNotBlank()) header("Sharing-key", sharingKey)
            if (auth.cookies.isNotEmpty()) header("Cookie", auth.cookieHeader())
            customize()
        }
        .build()

    private fun isAllowedMosCredentialUrl(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (uri.rawUserInfo != null) return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        if (scheme == "https" && (uri.port == -1 || uri.port == 443) && (host == "mos.ru" || host.endsWith(".mos.ru"))) {
            return true
        }
        val baseUri = runCatching { URI(eomBaseUrl.trim()) }.getOrNull() ?: return false
        val isLocalOverride = baseUri.host.equals("127.0.0.1", ignoreCase = true) || baseUri.host.equals("localhost", ignoreCase = true)
        return isLocalOverride && scheme == baseUri.scheme?.lowercase() && host == baseUri.host?.lowercase() && uri.port == baseUri.port
    }

    private fun performFetchLaunchHandshake(pageUrl: String, auth: MeshCdzSessionAuth): Map<String, String> {
        val fetchUrl = queryParamFromUrl(pageUrl, "fetch").trim()
        if (!isAllowedMosCredentialUrl(fetchUrl)) {
            return emptyMap()
        }
        val elt = queryParamFromUrl(pageUrl, "elt").trim()
        val reqBuilder = Request.Builder()
            .url(fetchUrl)
            .post("".toRequestBody(null))
            .header("User-Agent", MeshCdzSessionManager.STANDARD_USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Origin", eomBaseUrl.trimEnd('/'))
            .header("Referer", pageUrl)
        val isUchebnik = isEomHost(fetchUrl)
        val isTokenFetch = isUchebnik && fetchUrl.contains("/token/fetch/", ignoreCase = true)
        if (!isTokenFetch) {
            val bearer = if (isUchebnik) auth.accessTokenEom else auth.schoolToken.ifBlank { auth.accessTokenEom }
            when {
                bearer.isNotBlank() -> reqBuilder.header("Authorization", "Bearer $bearer")
                elt.isNotBlank() -> reqBuilder.header("Authorization", "Basic $elt")
            }
            if (isUchebnik) {
                if (auth.userId.isNotBlank()) reqBuilder.header("User-Id", auth.userId)
                if (auth.profileId.isNotBlank()) reqBuilder.header("Profile-Id", auth.profileId)
                reqBuilder.header("Profile", auth.profileJson)
            }
            if (auth.cookies.isNotEmpty()) reqBuilder.header("Cookie", auth.cookieHeader())
        }
        return runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.isSuccessful) parseFetchLaunchResponse(resp.body?.string().orEmpty()) else emptyMap()
            }
        }.getOrDefault(emptyMap())
    }

    private suspend fun executeStartAttemptWithFallback(
        lrsBody: RequestBody?,
        emptyBody: RequestBody,
        allowEmptyFallback: Boolean,
        perform: suspend (body: RequestBody, contentType: String?) -> HttpResult
    ): JsonObject {
        var res = if (lrsBody != null) perform(lrsBody, "application/json") else perform(emptyBody, null)
        val firstCode = res.code
        val firstErr = if (res.code !in 200..299) res.body else ""

        if (res.code !in 200..299 && lrsBody != null && (res.code == 500 || (allowEmptyFallback && res.code == 422))) {
            res = perform(emptyBody, null)
        }
        if (res.code !in 200..299 &&
            (lrsBody == null || res.code == 500 || (allowEmptyFallback && res.code == 422)) &&
            (res.code == 422 || res.code == 500)
        ) {
            res = perform("{}".toRequestBody("application/json".toMediaType()), "application/json")
        }
        if (res.code == 401) {
            throw MeshCdzAuthRequiredException("Требуется повторный вход в МЭШ.")
        }
        val lockedStart = classifyLockedResponse(res.code, res.body.ifBlank { firstErr })
        if (lockedStart != null) {
            logDiagnostic("startAttempt locked HTTP ${res.code} code=${lockedStart.first}")
            throw MeshCdzServerLockedException(res.code, lockedStart.first, lockedStart.second)
        }
        if (res.code == 403) {
            throw MeshCdzAuthRequiredException("Доступ к запуску попытки МЭШ не подтверждён.")
        }
        if (res.code == 429 || res.code >= 500) {
            throw MeshCdzServiceUnavailableException(res.code, "Сервис МЭШ временно недоступен. Попробуйте позже.")
        }
        if (res.code !in 200..299) {
            val invalid = if (allowEmptyFallback && lrsBody != null) {
                isInvalidLaunchLink422(res.code, res.body)
            } else {
                isInvalidLaunchLink422(res.code, res.body.ifBlank { firstErr }) || isInvalidLaunchLink422(firstCode, firstErr)
            }
            if (invalid) {
                throw MeshCdzInvalidLaunchLinkException(
                    "Ссылка на задание устарела. Обновите домашнее задание и попробуйте снова."
                )
            }
            logDiagnostic("startAttempt HTTP ${res.code}")
            throw MeshCdzException("Не удалось начать попытку (HTTP ${res.code}). Попробуйте ещё раз.")
        }
        return parseJsonObjectStrict(res.body, "запуска попытки ЦДЗ")
    }

    private suspend fun executeWithTransientRetry(
        maxRetries: Int = 2,
        baseDelayMs: Long = 300L,
        block: suspend () -> HttpResult
    ): HttpResult {
        var attempt = 0
        while (true) {
            try {
                val res = block()
                if (res.code in 500..599 && attempt < maxRetries) {
                    logDiagnostic("transient HTTP ${res.code} retry=${attempt + 1}")
                    kotlinx.coroutines.delay(baseDelayMs * (1L shl attempt))
                    attempt++
                    continue
                }
                return res
            } catch (e: IOException) {
                if (attempt >= maxRetries) {
                    throw MeshCdzNetworkException("Нет связи с сервером МЭШ. Проверьте подключение.", e)
                }
                logDiagnostic("transient IO retry=${attempt + 1} err=${e.javaClass.simpleName}")
                kotlinx.coroutines.delay(baseDelayMs * (1L shl attempt))
                attempt++
            }
        }
    }

    private fun throwIfLockedOrAuthOrUnavailable(
        code: Int,
        body: String,
        op: String,
        allow500Fallback: Boolean = false
    ) {
        if (code == 401) {
            throw MeshCdzAuthRequiredException("Сессия Библиотеки МЭШ истекла. Повторите вход.")
        }
        val locked = classifyLockedResponse(code, body)
        if (locked != null) {
            logDiagnostic("$op locked HTTP $code code=${locked.first}")
            throw MeshCdzServerLockedException(code, locked.first, locked.second)
        }
        if (code == 403) {
            logDiagnostic("$op forbidden HTTP 403")
            throw MeshCdzServerLockedException(
                403,
                "forbidden",
                "Доступ к этому заданию ограничен на стороне МЭШ (HTTP 403)."
            )
        }
        if (code == 429) {
            throw MeshCdzServiceUnavailableException(429, "МЭШ временно ограничил частоту запросов. Попробуйте позже.")
        }
        if (!allow500Fallback && code >= 500) {
            throw MeshCdzServiceUnavailableException(code, "Библиотека МЭШ временно недоступна (HTTP $code). Попробуйте позже.")
        }
    }

    private fun isEomHost(url: String): Boolean = runCatching {
        val targetHost = URI(url).host.orEmpty().lowercase()
        val eomHost = URI(eomBaseUrl).host.orEmpty().lowercase()
        targetHost.contains("uchebnik.mos.ru") || (eomHost.isNotBlank() && targetHost == eomHost)
    }.getOrDefault(false)

    private fun parseJsonObjectStrict(raw: String, context: String): JsonObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw MeshCdzParseException("Получен пустой ответ при загрузке $context.")
        return try {
            json.parseToJsonElement(trimmed).jsonObject
        } catch (e: Exception) {
            throw MeshCdzParseException("Не удалось обработать ответ сервера при загрузке $context.", e)
        }
    }

    private fun parseJsonObjectOrEmpty(raw: String): JsonObject = runCatching {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) JsonObject(emptyMap())
        else json.parseToJsonElement(trimmed).jsonObject
    }.getOrDefault(JsonObject(emptyMap()))

    data class MaterialRef(
        val uuid: String,
        val selectedMode: String = "learn",
        val purpose: String = "for_home",
        val homeworkEntryStudentId: Long? = null,
        val homeworkEntryId: Long? = null
    )

    data class DetailedMaterial(
        val uuid: String,
        val title: String,
        val type: String,
        val typeName: String,
        val actionName: String,
        val actionId: Int?,
        val selectedMode: String,
        val isHomeworkGroup: Boolean,
        val homeworkEntryStudentId: Long?,
        val urls: List<Pair<String, String>> // (type, url)
    ) {
        val bestLaunchUrl: String?
            get() {
                for (pref in listOf("launch", "player", "view")) {
                    urls.firstOrNull { it.first.equals(pref, ignoreCase = true) && it.second.isNotBlank() }?.let { return it.second }
                }
                return urls.firstOrNull { it.second.isNotBlank() }?.second
            }

        val isDigitalTest: Boolean
            get() = isDigitalTestMaterial(
                isHomeworkMaterial = isHomeworkGroup,
                selectedMode = selectedMode,
                type = type,
                typeName = typeName,
                actionName = actionName,
                title = title,
                actionId = actionId
            )
    }

    internal data class ActivityLaunchAttrs(
        val authBearer: String? = null,
        val profileId: String? = null,
        val authorizeUrl: String? = null,
        val skipAuth: Boolean = false
    )

    companion object {
        const val EOM_BASE = "https://uchebnik.mos.ru"
        private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
        private val UUID_REGEX = Regex("""^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$""")
        private val UUID_IN_URL_REGEX = Regex("""(?:/cms/materials/|(?:material_id|materialId|uuid)=)([0-9a-fA-F-]{8,})""", RegexOption.IGNORE_CASE)

        internal fun isUuid(value: String): Boolean = UUID_REGEX.matches(value.trim())

        internal fun extractMaterialUuidFromUrl(url: String): String? {
            if (url.isBlank()) return null
            val decoded = runCatching { URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
            return UUID_IN_URL_REGEX.find(decoded)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
        }

        internal fun extractMaterialUuidFromExternalId(externalId: String): String? {
            val tail = externalId.substringAfterLast(':', "").trim()
            return tail.takeIf(::isUuid)
        }

        internal fun extractActivityLaunchAttrs(html: String): ActivityLaunchAttrs? {
            if (!html.contains("activity-launch", ignoreCase = true)) return null
            fun attr(name: String): String? =
                Regex("""(?is)$name\s*=\s*["']([^"']*)["']""").find(html)?.groupValues?.getOrNull(1)?.trim()
                    ?.takeIf { it.isNotBlank() }
            return ActivityLaunchAttrs(
                authBearer = attr("data-auth-bearer"),
                profileId = attr("data-profile-id"),
                authorizeUrl = attr("data-authorize-url")?.replace("&amp;", "&"),
                skipAuth = attr("data-skip-auth").equals("true", ignoreCase = true)
            )
        }

        internal fun isDigitalTestMaterial(
            isHomeworkMaterial: Boolean,
            selectedMode: String,
            type: String,
            typeName: String,
            actionName: String,
            title: String,
            actionId: Int? = null
        ): Boolean {
            val t = type.lowercase()
            val tn = typeName.lowercase()
            val an = actionName.lowercase()
            val ti = title.lowercase()
            val mode = selectedMode.lowercase()
            val explicitType = t in setOf(
                "test_specification", "homework_test", "digital_homework", "digital_task",
                "interactive_test", "game_app", "atomic_object", "quiz", "exam", "challenge", "cdz"
            ) || t.contains("test") || tn.contains("тест") || tn.contains("цдз") ||
                tn.contains("егэ") || tn.contains("огэ") || tn.contains("облако знаний") ||
                ti.contains("облако знаний") || actionId == 2
            if (!isHomeworkMaterial && mode != "execute") return false
            return explicitType ||
                mode == "execute" ||
                an.contains("пройти") ||
                an.contains("выполнить")
        }

        internal fun buildAdditionalMaterialsRequestJson(refs: List<MaterialRef>): String =
            buildJsonObject {
                put("materials", buildJsonArray {
                    refs.distinctBy { "${it.uuid.lowercase()}|${it.selectedMode}|${it.homeworkEntryStudentId ?: 0}" }.forEach { ref ->
                        addJsonObject {
                            put("uuid", ref.uuid)
                            put("selected_mode", ref.selectedMode.ifBlank { "learn" })
                            put("purpose", ref.purpose.ifBlank { "for_home" })
                            ref.homeworkEntryStudentId?.takeIf { it > 0L }?.let { put("homework_entry_student_id", it) }
                        }
                    }
                })
            }.toString()

        internal fun parseAdditionalMaterialsResponseStrict(rawJson: String): List<DetailedMaterial> {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return emptyList()
            val root = try {
                parseJson.parseToJsonElement(trimmed).jsonObject
            } catch (e: Exception) {
                throw MeshCdzParseException("Не удалось обработать список материалов.", e)
            }
            val out = mutableListOf<DetailedMaterial>()
            (root["additional_materials"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { wrapper ->
                val purpose = (wrapper["purpose"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val isHwGroup = !purpose.equals("for_lesson", ignoreCase = true)
                (wrapper["material_groups"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { group ->
                    val mode = (group["selected_mode"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val hesId = (group["homework_entry_student_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                    (group["materials"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { dMat ->
                        val uuid = (dMat["uuid"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (uuid.isBlank()) return@forEach
                        val urls = (dMat["urls"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { u ->
                            val uUrl = (u["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                            if (uUrl.isBlank()) null else ((u["type"] as? JsonPrimitive)?.contentOrNull.orEmpty() to uUrl)
                        }
                        out += DetailedMaterial(
                            uuid = uuid,
                            title = (dMat["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                            type = (dMat["type"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                            typeName = (dMat["type_name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                            actionName = (dMat["action_name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                            actionId = (dMat["action_id"] as? JsonPrimitive)?.intOrNull,
                            selectedMode = mode,
                            isHomeworkGroup = isHwGroup,
                            homeworkEntryStudentId = hesId,
                            urls = urls
                        )
                    }
                }
            }
            return out
        }

        internal fun extractMaterialRefsFromHomeworkObject(hw: JsonObject): List<MaterialRef> {
            val entryId = (hw["homework_entry_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0L }
            val entryStudentId = (hw["homework_entry_student_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0L }
            val refs = mutableListOf<MaterialRef>()
            (hw["materials_amount"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { bucket ->
                val mode = (bucket["selected_mode"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { "learn" }
                (bucket["uuids"] as? JsonArray).orEmpty().mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
                }.forEach { uuid ->
                    refs += MaterialRef(uuid, mode, "for_home", entryStudentId, entryId)
                }
            }
            listOf("materials", "additional_materials").forEach { key ->
                (hw[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { entry ->
                    val items = (entry["items"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: listOf(entry)
                    items.forEach { m ->
                        val uuid = (m["uuid"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                            .ifBlank { (entry["uuid"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty() }
                        if (uuid.isBlank()) return@forEach
                        val hasDirectUrl = listOf("url", "launch_url", "activity_url", "link").any {
                            !((m[it] as? JsonPrimitive)?.contentOrNull.isNullOrBlank())
                        } || !(m["urls"] as? JsonArray).isNullOrEmpty()
                        if (hasDirectUrl) return@forEach
                        val mode = (m["selected_mode"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                            .ifBlank { (entry["selected_mode"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty() }
                            .ifBlank { "learn" }
                        refs += MaterialRef(uuid, mode, "for_home", entryStudentId, entryId)
                    }
                }
            }
            return refs.distinctBy { "${it.uuid.lowercase()}|${it.selectedMode}" }
        }

        internal fun findHomeworkMaterialRefInWebPayload(
            rawBody: String,
            targetUuid: String?,
            targetEntryStudentId: Long?,
            targetEntryId: Long?
        ): MaterialRef? {
            val trimmed = rawBody.trim()
            if (trimmed.isEmpty()) return null
            val root = runCatching { parseJson.parseToJsonElement(trimmed) }.getOrNull() ?: return null
            val rows = when (root) {
                is JsonArray -> root.filterIsInstance<JsonObject>()
                is JsonObject -> ((root["payload"] as? JsonArray) ?: (root["items"] as? JsonArray) ?: JsonArray(emptyList())).filterIsInstance<JsonObject>()
                else -> emptyList()
            }
            for (hw in rows) {
                val eId = (hw["homework_entry_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0L }
                val esId = (hw["homework_entry_student_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0L }
                val hwRefs = extractMaterialRefsFromHomeworkObject(hw)
                if (!targetUuid.isNullOrBlank()) {
                    hwRefs.firstOrNull { it.uuid.equals(targetUuid, ignoreCase = true) }?.let { return it }
                    val listedMatch = listOf("materials", "additional_materials").any { key ->
                        (hw[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().any { m ->
                            (m["uuid"] as? JsonPrimitive)?.contentOrNull?.equals(targetUuid, ignoreCase = true) == true
                        }
                    }
                    if (listedMatch) {
                        return MaterialRef(targetUuid, "execute", "for_home", esId, eId)
                    }
                }
                if (targetEntryId != null && eId == targetEntryId && hwRefs.isNotEmpty()) {
                    return hwRefs.firstOrNull { it.selectedMode.equals("execute", ignoreCase = true) } ?: hwRefs.first()
                }
                if (targetEntryStudentId != null && esId == targetEntryStudentId && hwRefs.isNotEmpty()) {
                    return hwRefs.firstOrNull { it.selectedMode.equals("execute", ignoreCase = true) } ?: hwRefs.first()
                }
            }
            return null
        }

        internal fun extractLaunchUrlCandidate(location: String?, rawBody: String, baseSchoolUrl: String): String? {
            val base = baseSchoolUrl.trimEnd('/')
            fun normalize(c: String?): String? {
                val cleaned = c?.trim()?.removeSurrounding("\"")?.trim()?.takeIf(String::isNotBlank) ?: return null
                return when {
                    cleaned.startsWith("http://", ignoreCase = true) || cleaned.startsWith("https://", ignoreCase = true) -> cleaned
                    cleaned.startsWith("//") -> "https:$cleaned"
                    cleaned.startsWith("/") -> "$base$cleaned"
                    else -> null
                }
            }
            val bodyTrim = rawBody.trim()
            if (bodyTrim.startsWith("{")) {
                val obj = runCatching { parseJson.parseToJsonElement(bodyTrim).jsonObject }.getOrNull()
                if (obj != null) {
                    val jsonUrl = (obj["url"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["link"] as? JsonPrimitive)?.contentOrNull
                    normalize(jsonUrl)?.let { return it }
                }
            } else {
                normalize(bodyTrim)?.let { return it }
            }
            return normalize(location)
        }

        private fun extractJwtSub(jwt: String): String? {
            if (jwt.count { it == '.' } < 2) return null
            return runCatching {
                val part = jwt.split('.')[1]
                val padded = part + "=".repeat((4 - part.length % 4) % 4)
                val obj = parseJson.parseToJsonElement(String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)).jsonObject
                (obj["sub"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
            }.getOrNull()
        }

        internal fun safePathForLog(url: String): String =
            app.schoolflow.diary.session.SessionDiagnostics.safePath(url)

        private fun logDiagnostic(message: String) {
            app.schoolflow.diary.session.SessionDiagnostics.record(
                category = app.schoolflow.diary.session.SessionDiagnosticCategory.CDZ_ISOLATION,
                code = "CDZ_API",
                detail = message
            )
        }

        private val CHALLENGE_REGEX = Regex("""(?:/webtests)?(?:/exam)?/challenge/([0-9]+)""")
        private val SPEC_OR_TASK_REGEX = Regex("""/(specification|task)/([0-9]+)""")
        private val CMS_MATERIAL_UUID = Regex("""/cms/materials/([0-9a-fA-F-]{8,})(?:/(view|launch))?""")
        private val BODY_CHALLENGE_URL = Regex("""https?://[^\s"'<>]+(?:/webtests)?(?:/exam)?/challenge/[0-9]+[^\s"'<>]*""")
        private val BODY_REL_CHALLENGE_URL = Regex("""(?:/webtests)?(?:/exam)?/challenge/[0-9]+[^\s"'<>]*""")
        private val BODY_FIZIKON_URL = Regex(
            """https?://[^\s"'<>]*(?:fizikon|physicon|oblakoznanij|cloud\.fizikon)[^\s"'<>]*""",
            RegexOption.IGNORE_CASE
        )
        private val BODY_CMS_MATERIAL_URL = Regex("""https?://[^\s"'<>]+/cms/materials/[0-9a-fA-F-]{8,}(?:/(?:view|launch))?[^\s"'<>]*""")
        private val BODY_REL_CMS_MATERIAL_URL = Regex("""/cms/materials/[0-9a-fA-F-]{8,}(?:/(?:view|launch))?[^\s"'<>]*""")
        private val parseJson = Json { ignoreUnknownKeys = true; isLenient = true }

        fun isFizikonUrl(url: String): Boolean =
            url.contains("fizikon", ignoreCase = true) ||
                url.contains("physicon", ignoreCase = true) ||
                url.contains("oblakoznanij", ignoreCase = true)

        fun isLauncherUrl(url: String): Boolean =
            url.contains("/launcher/", ignoreCase = true)

        fun challengeOf(url: String): String? =
            CHALLENGE_REGEX.find(url)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

        fun derivePageUrl(startUrl: String): String? {
            val query = startUrl.substringAfter('?', "")
            if (query.isBlank()) return null
            val params = LinkedHashMap<String, String>()
            query.split('&').forEach { pair ->
                if (pair.isBlank()) return@forEach
                val key = runCatching { URLDecoder.decode(pair.substringBefore('='), "UTF-8") }.getOrNull()
                val value = runCatching { URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }.getOrNull()
                if (!key.isNullOrBlank() && value != null) params[key] = value
            }
            val activity = params.remove("activity_url")?.takeIf {
                it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
            } ?: return null
            val rest = params.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            if (rest.isBlank()) return activity
            val sep = if ('?' in activity) '&' else '?'
            return "$activity$sep$rest"
        }

        fun isResolvableNativeUrl(url: String): Boolean {
            if (url.isBlank()) return false
            val target = derivePageUrl(url) ?: url
            return challengeOf(url) != null ||
                challengeOf(target) != null ||
                isLauncherUrl(url) ||
                target.contains("/cms/materials/", ignoreCase = true) ||
                SPEC_OR_TASK_REGEX.containsMatchIn(target) ||
                target.contains("webtests/exam", ignoreCase = true) ||
                target.contains("/test_by_binding/", ignoreCase = true) ||
                target.contains("/task_by_binding/", ignoreCase = true)
        }

        internal fun isResolvedNativeTarget(url: String): Boolean =
            !isLauncherUrl(url) && (challengeOf(url) != null || isFizikonUrl(url))

        internal fun cmsMaterialLaunchCandidate(url: String, eomBaseUrl: String = EOM_BASE): String? {
            val m = CMS_MATERIAL_UUID.find(url) ?: return null
            val uuid = m.groupValues[1]
            val suffix = m.groupValues.getOrNull(2).orEmpty()
            if (suffix.equals("view", ignoreCase = true) || suffix.isEmpty()) {
                val query = url.substringAfter('?', "")
                val qSuffix = if (query.isNotBlank()) "?$query" else ""
                return "${eomBaseUrl.trimEnd('/')}/cms/materials/$uuid/launch$qSuffix"
            }
            return null
        }

        internal fun previewEndpointForSpecOrTask(
            url: String,
            secureBase: String = "$EOM_BASE/webtests/exam/rest/secure"
        ): String? {
            val m = SPEC_OR_TASK_REGEX.find(url) ?: return null
            val type = m.groupValues[1].lowercase()
            val id = m.groupValues[2]
            return "$secureBase/challenge/$type/$id/preview?mode=default"
        }

        internal fun launcherUrlEndpoint(launchUrl: String): String? = when {
            !isLauncherUrl(launchUrl) -> null
            launchUrl.contains("/v2/launch", ignoreCase = true) -> launchUrl.replace("/v2/launch", "/v2/url", ignoreCase = true)
            launchUrl.contains("/v1/launch", ignoreCase = true) -> launchUrl.replace("/v1/launch", "/v1/url", ignoreCase = true)
            else -> null
        }

        internal fun extractNativeTargetFromBody(
            body: String,
            currentUrl: String,
            eomBaseUrl: String = EOM_BASE,
            secureBase: String = "$EOM_BASE/webtests/exam/rest/secure"
        ): String? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("{")) {
                runCatching {
                    val obj = parseJson.parseToJsonElement(trimmed).jsonObject
                    for (key in listOf("challenge_running_url", "url", "link", "launch_url", "activity_url")) {
                        val candidate = (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()
                        if (!candidate.isNullOrBlank()) {
                            val abs = resolveRelativeUrl(currentUrl, candidate)
                            if (abs != null && (challengeOf(abs) != null || isFizikonUrl(abs) ||
                                    SPEC_OR_TASK_REGEX.containsMatchIn(abs) || abs.contains("/cms/materials/", ignoreCase = true))
                            ) {
                                return abs
                            }
                        }
                    }
                    val challengeId = (obj["challenge_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                    if (challengeId != null) return "${eomBaseUrl.trimEnd('/')}/exam/challenge/$challengeId"
                    val metaObj = obj["custom_meta"] as? JsonObject ?: obj
                    val specId = ((metaObj["test_specification_id"] ?: obj["test_specification_id"]) as? JsonPrimitive)
                        ?.contentOrNull?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                    if (specId != null) return "$secureBase/challenge/specification/$specId/preview?mode=default"
                }
            }
            BODY_CHALLENGE_URL.find(trimmed)?.value?.let { return it }
            BODY_FIZIKON_URL.find(trimmed)?.value?.let { return it }
            BODY_REL_CHALLENGE_URL.find(trimmed)?.value?.let { rel ->
                resolveRelativeUrl(currentUrl, rel)?.let { return it }
            }
            BODY_CMS_MATERIAL_URL.find(trimmed)?.value?.let { return it }
            BODY_REL_CMS_MATERIAL_URL.find(trimmed)?.value?.let { rel ->
                resolveRelativeUrl(currentUrl, rel)?.let { return it }
            }
            return null
        }

        internal fun extractLauncherUrlEndpointTarget(
            location: String?,
            body: String?,
            currentUrl: String,
            eomBaseUrl: String = EOM_BASE,
            secureBase: String = "$EOM_BASE/webtests/exam/rest/secure"
        ): String? {
            location?.trim()?.takeIf { it.isNotBlank() }?.let { return resolveRelativeUrl(currentUrl, it) }
            val trimmed = body?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            extractNativeTargetFromBody(trimmed, currentUrl, eomBaseUrl, secureBase)?.let { return it }
            val unquoted = trimmed.removeSurrounding("\"").trim()
            if (unquoted.startsWith("http://", ignoreCase = true) ||
                unquoted.startsWith("https://", ignoreCase = true) ||
                unquoted.startsWith("/")
            ) {
                return resolveRelativeUrl(currentUrl, unquoted)
            }
            return null
        }

        internal fun queryParamFromUrl(url: String, name: String): String {
            val query = url.substringAfter('?', "").substringBefore('#')
            val raw = query.split('&').firstOrNull { it.substringBefore('=') == name }?.substringAfter('=', "").orEmpty()
            return decodeQueryParam(raw)
        }

        internal fun decodeQueryParam(raw: String): String {
            if (raw.isEmpty()) return ""
            var current = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            val looksEncodedAgain = current.startsWith("%7B", ignoreCase = true) ||
                current.startsWith("%5B", ignoreCase = true) ||
                current.contains("%22", ignoreCase = true) ||
                current.startsWith("http%3A", ignoreCase = true) ||
                current.startsWith("https%3A", ignoreCase = true) ||
                current.contains("%25", ignoreCase = true)
            if (looksEncodedAgain) {
                current = runCatching { URLDecoder.decode(current.replace("+", "%2B"), "UTF-8") }.getOrDefault(current)
            }
            return current
        }

        internal fun materialUuidFromContextJwt(contextParam: String): String? {
            if (contextParam.count { it == '.' } < 2) return null
            return runCatching {
                val b64 = contextParam.split('.')[1]
                val jsonStr = String(Base64.getUrlDecoder().decode(b64), Charsets.UTF_8)
                val obj = parseJson.parseToJsonElement(jsonStr).jsonObject
                (obj["mi"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        internal fun buildStartAttemptLrsJson(
            pageUrl: String,
            challenge: String,
            regionCode: Int,
            fallbackPersonId: Long,
            homePage: String = "https://school.mos.ru",
            eomBaseUrl: String = EOM_BASE,
            overrides: Map<String, String> = emptyMap()
        ): JsonObject? {
            val rawActor = overrides["actor"]?.trim()?.takeIf { it.isNotBlank() } ?: queryParamFromUrl(pageUrl, "actor").trim()
            val rawActivityId = overrides["activityId"]?.trim()?.takeIf { it.isNotBlank() } ?: queryParamFromUrl(pageUrl, "activityId").trim()
            val regParam = overrides["registration"]?.trim()?.takeIf { it.isNotBlank() } ?: queryParamFromUrl(pageUrl, "registration").trim()
            val contextParam = overrides["context"]?.trim()?.takeIf { it.isNotBlank() } ?: queryParamFromUrl(pageUrl, "context").trim()
            if (rawActor.isBlank() && rawActivityId.isBlank() && regParam.isBlank() && contextParam.isBlank()) {
                return null
            }
            val normalizedHome = homePage.trim().trimEnd('/').ifBlank { "https://school.mos.ru" }
            val actorStr = rawActor.ifBlank {
                val contextPid = runCatching {
                    if (contextParam.count { it == '.' } < 2) null else {
                        val b64 = contextParam.split('.')[1]
                        val obj = parseJson.parseToJsonElement(String(Base64.getUrlDecoder().decode(b64), Charsets.UTF_8)).jsonObject
                        (obj["pid"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.length >= 32 && '-' in it }
                    }
                }.getOrNull()
                buildJsonObject {
                    put("objectType", "Agent")
                    put("account", buildJsonObject {
                        put("homePage", normalizedHome)
                        put("name", "$regionCode:${contextPid ?: fallbackPersonId}")
                    })
                }.toString()
            }
            val ctxMaterialUuid = materialUuidFromContextJwt(contextParam)
            val eom = eomBaseUrl.trimEnd('/')
            val activityIdParam = rawActivityId.ifBlank {
                if (!ctxMaterialUuid.isNullOrBlank()) "$eom/cms/materials/$ctxMaterialUuid/launch"
                else "$eom/exam/challenge/$challenge"
            }
            val isCorrupted = challenge.isBlank() || actorStr.isBlank() || regParam.isBlank() || activityIdParam.isBlank() || contextParam.isBlank()
            return buildJsonObject {
                put("actorParam", actorStr)
                put("registrationParam", regParam)
                put("activityIdParam", activityIdParam)
                put("resultOverviewUrl", "$eom/exam/challenge/$challenge/attempt/{attemptId}")
                put("resultManagementUrl", "$eom/exam/challenge/$challenge/context/{assignmentContextId}/attempt/{attemptId}")
                put("context", contextParam)
                put("contextCorrupted", isCorrupted)
            }
        }

        internal fun parseFetchLaunchResponse(raw: String): Map<String, String> {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return emptyMap()
            return runCatching {
                val obj = parseJson.parseToJsonElement(trimmed).jsonObject
                buildMap {
                    fun putFirst(outKey: String, vararg keys: String) {
                        for (k in keys) {
                            val el = obj[k] ?: continue
                            val value = when (el) {
                                is JsonPrimitive -> el.contentOrNull?.trim().orEmpty()
                                is JsonObject -> el.toString()
                                else -> ""
                            }
                            if (value.isNotBlank()) {
                                put(outKey, value)
                                return
                            }
                        }
                    }
                    putFirst("actor", "actor")
                    putFirst("activityId", "activityId", "activity_id")
                    putFirst("registration", "registration")
                    putFirst("context", "context")
                }
            }.getOrDefault(emptyMap())
        }

        internal fun mergeQueryParamsIfMissing(targetUrl: String, sourceUrl: String?): String {
            if (sourceUrl.isNullOrBlank()) return targetUrl
            val sourceQuery = sourceUrl.substringAfter('?', "")
            if (sourceQuery.isBlank()) return targetUrl
            val existingKeys = targetUrl.substringAfter('?', "")
                .split('&')
                .mapNotNull { it.substringBefore('=').takeIf(String::isNotBlank)?.lowercase() }
                .toSet()
            val toAppend = sourceQuery.split('&').filter { pair ->
                val key = pair.substringBefore('=').lowercase()
                key.isNotBlank() && key != "activity_url" && key !in existingKeys
            }
            if (toAppend.isEmpty()) return targetUrl
            val sep = if ('?' in targetUrl) '&' else '?'
            return "$targetUrl$sep${toAppend.joinToString("&")}"
        }

        internal fun isInvalidLaunchLink422(code: Int, rawError: String): Boolean =
            code == 422 && (
                rawError.contains("Ссылка", ignoreCase = true) ||
                    (rawError.contains("UnprocessableEntityException", ignoreCase = true) &&
                        rawError.contains("недействительн", ignoreCase = true))
                )

        internal fun classifyLockedResponse(code: Int, rawBody: String): Pair<String, String>? {
            if (code !in listOf(403, 409, 422, 423)) return null
            val low = rawBody.lowercase()
            val deadlineMarkers = listOf("deadline", "expired", "overdue", "срок", "истек", "истёк", "время вышло", "закрыт")
            val triesMarkers = listOf("allowed_tries", "no tries", "max attempt", "attempts exceeded", "попытк", "исчерп")
            val conflictMarkers = listOf("already completed", "already finished", "attempt closed", "завершен", "завершён", "конфликт")
            return when {
                code == 422 && isInvalidLaunchLink422(code, rawBody) -> null
                deadlineMarkers.any { it in low } ->
                    "deadline_locked" to "Срок сдачи задания истёк на стороне сервера МЭШ (HTTP $code)."
                triesMarkers.any { it in low } ->
                    "tries_exhausted" to "Исчерпаны доступные попытки на стороне МЭШ (HTTP $code)."
                code == 409 || conflictMarkers.any { it in low } ->
                    "attempt_conflict" to "Попытка уже завершена или заблокирована на стороне МЭШ (HTTP $code)."
                code == 423 ->
                    "locked" to "Задание заблокировано на стороне сервера МЭШ (HTTP 423)."
                else -> null
            }
        }

        private fun hasFullLrsParams(url: String): Boolean =
            url.contains("context=", ignoreCase = true) &&
                url.contains("registration=", ignoreCase = true) &&
                url.contains("actor=", ignoreCase = true) &&
                url.contains("activityId=", ignoreCase = true)

        private fun resolveRelativeUrl(baseUrl: String, candidate: String): String? = runCatching {
            val trimmed = candidate.trim()
            if (trimmed.isBlank()) return@runCatching null
            when {
                trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.startsWith("//") -> "https:$trimmed"
                else -> URL(URL(baseUrl), trimmed).toString()
            }
        }.getOrNull()

    }
}
