package app.schoolflow.diary

import app.schoolflow.diary.session.SessionDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Native port of the headless mos.ru QR login client from MESH Expressive
 * (https://github.com/ametistik1337/mesh_expressive, MIT License, Copyright (c) 2026 ametistik1337).
 *
 * Flow: opens the OAuth entry, polls `qrCode/pull`, waits for confirmation on an authorized
 * МЭШ device, completes optional email 2FA and device trust prompts, then extracts `aupd_token`
 * and the rotated cookie jar.
 */
class MeshQrLoginException(message: String) : Exception(message)

internal class MeshQrLoginClient {
    private val cookies = LinkedHashMap<String, String>()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun authUrl(): String = QR_LOGIN + "/sps/oauth/ae?" + listOf(
        "response_type" to "code",
        "access_type" to "offline",
        "client_id" to QR_CLIENT_ID,
        "scope" to QR_SCOPE,
        "redirect_uri" to QR_REDIRECT_URI
    ).joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }

    private fun cookieHeader(): String =
        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private fun storeCookies(connection: HttpURLConnection) {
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
                val deleted = value.isEmpty() || MAX_AGE_ZERO_REGEX.containsMatchIn(raw)
                if (deleted) cookies.remove(name) else cookies[name] = value
            }
        }
    }

    private fun readBoundedText(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < MAX_QR_BODY_BYTES) {
                val n = input.read(buf, 0, minOf(buf.size, MAX_QR_BODY_BYTES - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    private fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String>? = null
    ): QrHttpResponse {
        if (!MeshCookieRefresh.isAllowedAuthUrl(url)) {
            throw MeshQrLoginException("Заблокирован небезопасный переход при QR-входе.")
        }
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 20_000
            instanceFollowRedirects = false
            useCaches = false
            runCatching { setRequestProperty("User-Agent", MeshAntiFraudGuard.browserUserAgent) }
            runCatching { setRequestProperty("Accept-Language", MeshAntiFraudGuard.ACCEPT_LANGUAGE_RU) }
            if (cookies.isNotEmpty()) runCatching { setRequestProperty("Cookie", cookieHeader()) }
        }
        try {
            for ((key, value) in headers) runCatching { connection.setRequestProperty(key, value) }
            if (form != null) {
                val body = form.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                runCatching { connection.setFixedLengthStreamingMode(bytes.size) }
                runCatching { connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded") }
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            storeCookies(connection)
            val location = connection.getHeaderField("Location")
            val contentType = connection.contentType
            val retryAfter = connection.getHeaderField("Retry-After")
            val stream = if (status in 200..299) {
                runCatching { connection.inputStream }.getOrNull()
            } else {
                runCatching { connection.errorStream }.getOrNull()
            }
            val body = readBoundedText(stream)
            if (MeshAntiFraudGuard.isAccountRestricted(status, body)) {
                MeshAntiFraudGuard.recordAccountRestriction(retryAfter)
                throw MeshQrLoginException("МЭШ временно ограничил доступ. Повторите вход позже.")
            }
            if (status == 429) {
                val waitSec = (MeshAntiFraudGuard.recordRateLimit(retryAfter) / 1000L).coerceAtLeast(30)
                throw MeshQrLoginException("МЭШ ограничил частоту запросов. Повторите через $waitSec с.")
            }
            return QrHttpResponse(url, status, location, body, contentType)
        } finally {
            connection.disconnect()
        }
    }

    private fun resolve(base: String, location: String): String = try {
        URL(URL(base), location).toString()
    } catch (_: Exception) {
        location
    }

    private fun isRedirect(response: QrHttpResponse): Boolean =
        response.status in 300..399 && !response.location.isNullOrBlank()

    private fun openAuth(): String {
        var response = request(
            "GET", authUrl(),
            headers = mapOf(
                "Accept" to QR_HTML_ACCEPT,
                "Referer" to "$QR_SCHOOL/",
                "Sec-Fetch-Dest" to "document",
                "Sec-Fetch-Mode" to "navigate",
                "Sec-Fetch-Site" to "same-site"
            )
        )
        var hops = 0
        while (isRedirect(response) && hops < 10) {
            val loc = response.location ?: break
            val next = resolve(response.url, loc)
            hops++
            if (next.startsWith(QR_SCHOOL)) return next
            response = request(
                "GET", next,
                headers = mapOf(
                    "Accept" to QR_HTML_ACCEPT,
                    "Sec-Fetch-Dest" to "document",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "same-site"
                )
            )
        }
        return response.url
    }

    private fun getPage(url: String, referer: String?): QrHttpResponse = request(
        "GET", url,
        headers = mapOf(
            "Accept" to QR_HTML_ACCEPT,
            "Referer" to (referer ?: url),
            "Sec-Fetch-Dest" to "document",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to if (url.startsWith(QR_SCHOOL)) "cross-site" else "same-site",
            "Upgrade-Insecure-Requests" to "1"
        )
    )

    private fun postPage(url: String, data: Map<String, String>, referer: String): QrHttpResponse =
        request(
            "POST", url, form = data,
            headers = mapOf(
                "Accept" to QR_HTML_ACCEPT,
                "Referer" to referer,
                "Origin" to QR_LOGIN,
                "Sec-Fetch-Dest" to "document",
                "Sec-Fetch-Mode" to "navigate",
                "Sec-Fetch-Site" to "same-origin",
                "Upgrade-Insecure-Requests" to "1"
            )
        )

    private fun parseJsonObject(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun pull(pageUrl: String): JsonObject? {
        val url = "$QR_LOGIN/sps/login/methods/headless/qrCode/pull?_=${System.currentTimeMillis()}"
        val response = request(
            "GET", url,
            headers = mapOf(
                "Accept" to QR_JSON_ACCEPT,
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to pageUrl
            )
        )
        return parseJsonObject(response.body)
    }

    private fun refreshQr(pageUrl: String): JsonObject? {
        val response = request(
            "POST", "$QR_LOGIN/sps/login/methods/headless/qrCode/refresh",
            form = emptyMap(),
            headers = mapOf(
                "Accept" to QR_JSON_ACCEPT,
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to pageUrl,
                "Origin" to QR_LOGIN
            )
        )
        return parseJsonObject(response.body)
    }

    private fun completeQr(pageUrl: String): QrHttpResponse = request(
        "POST", "$QR_LOGIN/sps/login/methods/qrCode/complete",
        form = emptyMap(),
        headers = mapOf(
            "Accept" to QR_HTML_ACCEPT,
            "Referer" to pageUrl,
            "Origin" to QR_LOGIN,
            "Sec-Fetch-Dest" to "document",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin",
            "Upgrade-Insecure-Requests" to "1"
        )
    )

    private fun htmlUnescape(value: String): String = value
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    private fun formAction(html: String, formId: String, fallback: String): String {
        val formRegex = Regex(
            "<form\\b[^>]*\\bid=\"${Regex.escape(formId)}\"[^>]*>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val tag = formRegex.find(html)?.value ?: html
        val action = Regex(
            "\\baction=\"([^\"]*)\"",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(tag)?.groupValues?.getOrNull(1)
        return if (!action.isNullOrBlank()) resolve(QR_LOGIN, htmlUnescape(action)) else fallback
    }

    private fun hasToken(): Boolean = !cookies["aupd_token"].isNullOrBlank()

    fun snapshotCookies(): Map<String, String> = cookies.toMap()

    suspend fun run(
        timeoutMs: Long = 300_000L,
        onLink: (String) -> Unit,
        onStatus: (String) -> Unit,
        onEmailCodeRequired: suspend () -> String?,
        onToken: (String, Map<String, String>) -> Unit
    ) {
        val page = withContext(Dispatchers.IO) { openAuth() }
        if (page.startsWith(QR_SCHOOL)) {
            withContext(Dispatchers.IO) { follow(page) }
        } else {
            val pageUrl = page.ifBlank { "$QR_LOGIN/sps/login/methods/password" }
            val confirmed = poll(pageUrl, timeoutMs, onLink, onStatus)
            if (!confirmed) throw MeshQrLoginException("Время подтверждения QR истекло")
            finish(pageUrl, onStatus, onEmailCodeRequired)
        }
        val token = cookies["aupd_token"]
        if (token.isNullOrBlank()) {
            throw MeshQrLoginException("МЭШ не выдал токен. Проверьте вход и попробуйте снова")
        }
        currentCoroutineContext().ensureActive()
        onToken(token, snapshotCookies())
    }

    private fun follow(url: String) {
        var response = getPage(url, null)
        var hops = 0
        while (isRedirect(response) && hops < 25) {
            val loc = response.location ?: break
            val next = resolve(response.url, loc)
            hops++
            response = getPage(next, response.url)
        }
    }

    private suspend fun poll(
        pageUrl: String,
        timeoutMs: Long,
        onLink: (String) -> Unit,
        onStatus: (String) -> Unit
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastCommand = ""
        var lastLink = ""
        var lastRefresh = 0L
        var failures = 0
        var unexpected = 0
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val started = System.currentTimeMillis()
            val data = withContext(Dispatchers.IO) {
                try {
                    pull(pageUrl)
                } catch (e: MeshQrLoginException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            if (data == null) {
                failures++
                if (failures >= 15 && lastLink.isBlank()) {
                    throw MeshQrLoginException("МЭШ не вернул QR-ссылку. Попробуйте ещё раз")
                }
            } else {
                failures = 0
            }
            if (data != null) {
                val command = data.str("command")
                val known = command == "showQRCode" || command == "askForConfirm" ||
                    command == "needComplete" || command == "needRefresh"
                if (!known) {
                    unexpected++
                    if (unexpected >= 5 && lastLink.isBlank()) {
                        val reason = data.str("inquire").ifBlank { command.ifBlank { "неизвестный ответ" } }
                        throw MeshQrLoginException("QR-вход недоступен: $reason")
                    }
                } else {
                    unexpected = 0
                }
                when (command) {
                    "showQRCode" -> {
                        val link = data.str("link")
                        if (link.isNotBlank() && link != lastLink) {
                            lastLink = link
                            onLink(link)
                            onStatus("Отсканируйте QR или откройте ссылку и подтвердите вход в МЭШ")
                        }
                    }
                    "askForConfirm" -> if (lastCommand != command) {
                        onStatus("Код отсканирован. Подтвердите вход в приложении МЭШ")
                    }
                    "needComplete" -> {
                        onStatus("Вход подтверждён, получаем токен…")
                        return true
                    }
                    "needRefresh" -> {
                        if (System.currentTimeMillis() - lastRefresh >= 3_000) {
                            lastRefresh = System.currentTimeMillis()
                            onStatus("Ссылка устарела, запрашиваем новую…")
                            withContext(Dispatchers.IO) { runCatching { refreshQr(pageUrl) } }
                        }
                    }
                }
                if (command.isNotBlank()) lastCommand = command
            }
            val elapsed = System.currentTimeMillis() - started
            if (elapsed < 1_000) delay(1_000 - elapsed)
        }
        return false
    }

    private suspend fun finish(
        pageUrl: String,
        onStatus: (String) -> Unit,
        onEmailCodeRequired: suspend () -> String?
    ) {
        var response = withContext(Dispatchers.IO) { completeQr(pageUrl) }
        if (response.contentType?.contains("json", ignoreCase = true) == true) {
            throw MeshQrLoginException("Вход не подтверждён. Попробуйте снова")
        }
        var trustDone = false
        for (hop in 0 until 40) {
            if (isRedirect(response)) {
                val loc = response.location ?: break
                val next = resolve(response.url, loc)
                response = withContext(Dispatchers.IO) { getPage(next, response.url) }
                continue
            }
            if (hasToken()) return

            val html = response.body
            if (html.contains("verifyDiv") || html.contains("email-code")) {
                onStatus("Введите код из письма МЭШ")
                val code = onEmailCodeRequired()
                if (code.isNullOrBlank()) throw MeshQrLoginException("Ввод кода отменён")
                val action = formAction(html, "verifyDiv", "$QR_LOGIN/sps/login/methods/email")
                response = withContext(Dispatchers.IO) {
                    postPage(action, mapOf("email-code" to code.trim()), response.url)
                }
                continue
            }
            if (response.url.contains("askToTrust") || html.contains("id=\"decision\"")) {
                if (trustDone) throw MeshQrLoginException("Браузер отклонил доверие")
                trustDone = true
                onStatus("Авторизуем устройство…")
                val action = formAction(html, "decision", "$QR_LOGIN/sps/login/ur/askToTrust")
                response = withContext(Dispatchers.IO) {
                    postPage(action, mapOf("action" to "trust"), response.url)
                }
                continue
            }
            if (response.url.startsWith(QR_SCHOOL)) {
                throw MeshQrLoginException("school.mos.ru не выдал токен")
            }
            throw MeshQrLoginException("Неожиданная страница МЭШ: ${SessionDiagnostics.safePath(response.url)}")
        }
        if (hasToken()) return
        throw MeshQrLoginException("Не удалось завершить QR-вход")
    }

    private class QrHttpResponse(
        val url: String,
        val status: Int,
        val location: String?,
        val body: String,
        val contentType: String?
    )

    companion object {
        private const val MAX_QR_BODY_BYTES = 2 * 1024 * 1024
        private val MAX_AGE_ZERO_REGEX = Regex("""(?i)\bmax-age\s*=\s*0(?:\D|$)""")
        private const val QR_LOGIN = "https://login.mos.ru"
        private const val QR_SCHOOL = "https://school.mos.ru"
        private const val QR_REDIRECT_URI = "$QR_SCHOOL/v3/auth/sudir/callback"
        private const val QR_CLIENT_ID = "dnevnik.mos.ru"
        private const val QR_SCOPE =
            "openid profile birthday contacts snils blitz_user_rights blitz_change_password offline_access"
        private const val QR_HTML_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        private const val QR_JSON_ACCEPT = "application/json, text/javascript, */*; q=0.01"
    }
}
