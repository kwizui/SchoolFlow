package app.schoolflow.diary

import app.schoolflow.diary.session.SessionDiagnostics
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Exchanges a saved QR/cookie jar for a fresh `aupd_token` without another QR scan.
 * Ported under MIT License from `CookieRefresh` in MESH Expressive (Copyright (c) 2026 ametistik1337),
 * rewritten on `kotlinx.serialization` for full JVM + Android compatibility.
 */
internal object MeshCookieRefresh {
    private const val SCHOOL = "https://school.mos.ru"
    private val UA: String
        get() = MeshAntiFraudGuard.browserUserAgent
    private const val HTML_ACCEPT =
        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

    private const val MAX_REDIRECT_HOPS = 8
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val CALLBACK_MARK = "/v3/auth/sudir/callback?code="
    private val OAUTH_URL = Regex("https://login\\.mos\\.ru/sps/oauth/ae[^\"'<>\\s]*")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    internal fun isAllowedAuthUrl(url: String, schoolBaseUrl: String = SCHOOL): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (uri.rawUserInfo != null) return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        if (host.isBlank()) return false
        if (scheme == "https" && (uri.port == -1 || uri.port == 443) && (host == "mos.ru" || host.endsWith(".mos.ru"))) {
            return true
        }
        val baseUri = runCatching { URI(schoolBaseUrl.trim()) }.getOrNull() ?: return false
        val isTestOverride = schoolBaseUrl.trimEnd('/') != SCHOOL &&
            (baseUri.host.equals("127.0.0.1", ignoreCase = true) || baseUri.host.equals("localhost", ignoreCase = true))
        return isTestOverride && scheme == baseUri.scheme?.lowercase() && host == baseUri.host?.lowercase() && uri.port == baseUri.port
    }

    private fun readBoundedText(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < MAX_RESPONSE_BYTES) {
                val n = input.read(buf, 0, minOf(buf.size, MAX_RESPONSE_BYTES - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    data class Result(val token: String, val jar: Map<String, String>)

    sealed interface Outcome {
        data class Refreshed(val result: Result) : Outcome
        data class RateLimited(val retryAfterSeconds: Int) : Outcome
        data class AccountRestricted(val retryAfterSeconds: Int) : Outcome
        data class NetworkError(val cause: IOException) : Outcome
        data class ServerError(val httpCode: Int) : Outcome
        data object CooldownBlocked : Outcome
        data object SessionRevoked : Outcome
    }

    internal fun defaultCookies(
        isCollege: Boolean = false,
        roleCookie: String = ""
    ): List<Pair<String, String>> {
        val subsystemId = if (isCollege) "59" else "2"
        val defaultRole = roleCookie.takeIf { it.isNotBlank() }
            ?: if (isCollege) "59:32" else "2:1"
        return listOf(
            "auth_flag" to "main",
            "subsystem_id" to subsystemId,
            "aupd_current_role" to defaultRole
        )
    }

    internal fun cookieHeader(
        jar: Map<String, String>,
        isCollege: Boolean = false,
        roleCookie: String = ""
    ): String {
        val all = LinkedHashMap(jar)
        defaultCookies(isCollege = isCollege, roleCookie = roleCookie).forEach { (key, value) ->
            if (!all.containsKey(key)) all[key] = value
        }
        return all.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    internal fun hasRefreshableSessionCookies(jar: Map<String, String>): Boolean {
        if (jar.isEmpty()) return false
        return !jar["aupd_token"].isNullOrBlank() ||
            !jar["Ltpatoken2"].isNullOrBlank() ||
            !jar["session-cookie"].isNullOrBlank()
    }

    internal fun oauthUrlFromHtml(html: String): String? =
        OAUTH_URL.find(html)?.value?.replace("&amp;", "&")

    internal fun isCallbackUrl(url: String): Boolean = url.contains(CALLBACK_MARK)

    fun parseJar(raw: String?): Map<String, String> {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return emptyMap()
        if (text.startsWith("[")) {
            return runCatching {
                val array = json.parseToJsonElement(text) as? JsonArray ?: return emptyMap()
                buildMap {
                    for (item in array) {
                        val obj = item as? JsonObject ?: continue
                        val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        val value = (obj["value"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (name.isNotEmpty() && value.isNotEmpty()) put(name, value)
                    }
                }
            }.getOrDefault(emptyMap())
        }
        if (text.startsWith("{")) {
            return runCatching {
                val obj = json.parseToJsonElement(text) as? JsonObject ?: return emptyMap()
                buildMap {
                    obj.forEach { (key, element) ->
                        val value = (element as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (key.isNotBlank() && value.isNotEmpty()) put(key, value)
                    }
                }
            }.getOrDefault(emptyMap())
        }
        return text.split(';').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            val name = part.substring(0, idx).trim()
            val value = part.substring(idx + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) name to value else null
        }.toMap()
    }

    fun jarToJson(jar: Map<String, String>): String =
        buildJsonObject {
            jar.forEach { (key, value) -> put(key, value) }
        }.toString()

    fun refresh(
        jar: Map<String, String>,
        isCollege: Boolean = false,
        roleCookie: String = ""
    ): Result? = (refreshDetailed(jar = jar, isCollege = isCollege, roleCookie = roleCookie) as? Outcome.Refreshed)?.result

    fun refreshDetailed(
        jar: Map<String, String>,
        isCollege: Boolean = false,
        roleCookie: String = "",
        schoolBaseUrl: String = SCHOOL
    ): Outcome {
        if (!hasRefreshableSessionCookies(jar)) return Outcome.SessionRevoked
        if (MeshAntiFraudGuard.isRateLimited()) {
            val waitSec = MeshAntiFraudGuard.remainingRateLimitSeconds().coerceAtLeast(30)
            return Outcome.RateLimited(waitSec)
        }
        if (!MeshAntiFraudGuard.canAttemptCookieRefresh()) return Outcome.CooldownBlocked
        val base = schoolBaseUrl.trimEnd('/')
        return try {
            val cookies = LinkedHashMap(jar)
            val old = cookies["aupd_token"]

            var response = get("$base/v3/auth/sudir/login", "$base/", cookies, isCollege, roleCookie, base)
            classifyTransientHttp(response)?.let { return it }
            if (response.code == 403 || response.code in 400..499 && response.code != 401) {
                return Outcome.ServerError(response.code)
            }
            var nextUrl = response.location?.let { resolve(response.url, it) }
                ?: oauthUrlFromHtml(response.body)
                ?: run {
                    MeshAntiFraudGuard.recordCookieRefreshFailure(hardBlock = false)
                    return if (response.code == 401) Outcome.SessionRevoked else Outcome.ServerError(response.code.coerceAtLeast(502))
                }

            var referer = "$base/"
            var hops = 0
            while (!isCallbackUrl(nextUrl) && hops < MAX_REDIRECT_HOPS) {
                if (!isAllowedAuthUrl(nextUrl, base)) {
                    SessionDiagnostics.record(
                        app.schoolflow.diary.session.SessionDiagnosticCategory.SESSION_END,
                        "COOKIE_REFRESH_BLOCKED_REDIRECT",
                        SessionDiagnostics.safePath(nextUrl)
                    )
                    return Outcome.ServerError(502)
                }
                response = get(nextUrl, referer, cookies, isCollege, roleCookie, base)
                classifyTransientHttp(response)?.let { return it }
                if (response.code == 403) return Outcome.ServerError(403)
                referer = response.url
                nextUrl = response.location?.let { resolve(response.url, it) }
                    ?: oauthUrlFromHtml(response.body)
                    ?: break
                hops++
            }
            if (!isCallbackUrl(nextUrl)) {
                MeshAntiFraudGuard.recordCookieRefreshFailure(hardBlock = false)
                val looksLikeLoginPage = response.code == 401 ||
                    response.location?.contains("login.mos.ru", ignoreCase = true) == true ||
                    response.url.contains("login.mos.ru", ignoreCase = true)
                return if (looksLikeLoginPage) Outcome.SessionRevoked else Outcome.ServerError(response.code.coerceAtLeast(502))
            }

            var callbackUrl: String? = nextUrl
            var callbackReferer = referer
            var callbackHops = 0
            while (callbackUrl != null && callbackHops < 3) {
                if (!isAllowedAuthUrl(callbackUrl, base)) return Outcome.ServerError(502)
                val cbResp = get(callbackUrl, callbackReferer, cookies, isCollege, roleCookie, base)
                classifyTransientHttp(cbResp)?.let { return it }
                if (cbResp.code == 403) return Outcome.ServerError(403)
                val loc = cbResp.location?.let { resolve(cbResp.url, it) }
                if (loc != null && loc != callbackUrl && (cookies["aupd_token"].isNullOrBlank() || cookies["aupd_token"] == old)) {
                    callbackReferer = cbResp.url
                    callbackUrl = loc
                    callbackHops++
                } else {
                    break
                }
            }

            val fresh = cookies["aupd_token"]?.takeIf { candidate ->
                candidate.isNotBlank() && ((old != null && candidate != old) || DiaryTokenUtils.isTokenValidAndNotExpired(candidate))
            } ?: run {
                MeshAntiFraudGuard.recordCookieRefreshFailure(hardBlock = false)
                return Outcome.SessionRevoked
            }
            MeshAntiFraudGuard.recordCookieRefreshSuccess()
            Outcome.Refreshed(Result(fresh, cookies))
        } catch (e: IOException) {
            Outcome.NetworkError(e)
        } catch (_: Exception) {
            Outcome.ServerError(502)
        }
    }

    private fun classifyTransientHttp(response: Http): Outcome? {
        if (MeshAntiFraudGuard.isAccountRestricted(response.code, response.body)) {
            val waitMs = MeshAntiFraudGuard.recordAccountRestriction(response.retryAfter)
            return Outcome.AccountRestricted((waitMs / 1000L).toInt().coerceAtLeast(30))
        }
        if (response.code == 429) {
            val waitMs = MeshAntiFraudGuard.recordRateLimit(response.retryAfter)
            MeshAntiFraudGuard.recordCookieRefreshFailure(hardBlock = true)
            return Outcome.RateLimited((waitMs / 1000L).toInt().coerceAtLeast(30))
        }
        if (response.code in 500..599) {
            return Outcome.ServerError(response.code)
        }
        if (MeshAntiFraudGuard.isSuspiciousOrBlocked(response.code, response.body)) {
            val waitMs = MeshAntiFraudGuard.recordRateLimit(response.retryAfter)
            MeshAntiFraudGuard.recordCookieRefreshFailure(hardBlock = true)
            return Outcome.RateLimited((waitMs / 1000L).toInt().coerceAtLeast(30))
        }
        return null
    }

    private class Http(
        val url: String,
        val code: Int,
        val location: String?,
        val body: String,
        val retryAfter: String?
    )

    private fun get(
        url: String,
        referer: String,
        cookies: MutableMap<String, String>,
        isCollege: Boolean,
        roleCookie: String,
        schoolBaseUrl: String
    ): Http {
        if (!isAllowedAuthUrl(url, schoolBaseUrl)) {
            throw IOException("Blocked disallowed МЭШ auth redirect host")
        }
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 20_000
            instanceFollowRedirects = false
            useCaches = false
            runCatching { setRequestProperty("User-Agent", UA) }
            runCatching { setRequestProperty("Accept", HTML_ACCEPT) }
            runCatching { setRequestProperty("Accept-Language", MeshAntiFraudGuard.ACCEPT_LANGUAGE_RU) }
            if (isAllowedAuthUrl(referer, schoolBaseUrl)) {
                runCatching { setRequestProperty("Referer", referer) }
            }
            runCatching {
                setRequestProperty(
                    "Cookie",
                    cookieHeader(cookies, isCollege = isCollege, roleCookie = roleCookie)
                )
            }
        }
        try {
            val code = connection.responseCode
            storeCookies(connection, cookies)
            val location = connection.getHeaderField("Location")
            val retryAfter = connection.getHeaderField("Retry-After")
            val stream = runCatching { connection.inputStream }.getOrNull() ?: connection.errorStream
            val body = readBoundedText(stream)
            return Http(url, code, location, body, retryAfter)
        } finally {
            connection.disconnect()
        }
    }

    private fun storeCookies(connection: HttpURLConnection, cookies: MutableMap<String, String>) {
        val fields = runCatching { connection.headerFields }.getOrNull() ?: return
        for ((key, values) in fields) {
            if (key == null || !key.equals("Set-Cookie", ignoreCase = true)) continue
            for (raw in values) {
                val pair = raw.substringBefore(';').trim()
                val idx = pair.indexOf('=')
                if (idx <= 0) continue
                val name = pair.substring(0, idx).trim()
                val value = pair.substring(idx + 1).trim()
                if (name.isEmpty()) continue
                val deleted = value.isEmpty() ||
                    Regex("""(?i)\bmax-age\s*=\s*0(?:\D|$)""").containsMatchIn(raw)
                if (deleted) cookies.remove(name) else cookies[name] = value
            }
        }
    }

    private fun resolve(base: String, location: String): String = try {
        URL(URL(base), location).toString()
    } catch (_: Exception) {
        location
    }
}
