package app.schoolflow.diary

import app.schoolflow.data.StudyMaterialEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal const val meshAttachmentCacheName = "mesh_homework"
private const val maxFileBytes = 32L * 1024 * 1024
private const val maxCacheBytes = 96L * 1024 * 1024
private const val maxCacheAgeMs = 7L * 24 * 60 * 60 * 1000
private val schoolOrigin = "https://school.mos.ru/".toHttpUrl()

data class CachedMeshAttachment(val file: File, val mimeType: String?)

internal fun meshAttachmentUrl(raw: String, base: HttpUrl = schoolOrigin): HttpUrl? =
    raw.trim().takeIf(String::isNotEmpty)?.let(base::resolve)?.takeIf {
        it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
            (it.host == "mos.ru" || it.host.endsWith(".mos.ru"))
    }

internal fun meshAttachmentRequest(url: HttpUrl, tokens: DiaryOAuthTokens?): Request =
    Request.Builder().url(url).header("Accept", "*/*").apply {
        if (url.host == schoolOrigin.host && tokens != null) {
            header("Authorization", "Bearer ${tokens.accessToken}")
            header("Auth-Token", tokens.accessToken)
            if (tokens.profileId.isNotBlank()) header("Profile-Id", tokens.profileId)
        }
    }.build()

private fun cacheKey(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal class MeshHomeworkAttachmentCache(private val cacheDir: File) {
    private val cacheLock = Mutex()

    suspend fun load(
        material: StudyMaterialEntity,
        client: OkHttpClient,
        tokens: suspend (unauthorizedToken: String?) -> DiaryOAuthTokens?
    ): CachedMeshAttachment = cacheLock.withLock {
        val root = File(cacheDir, meshAttachmentCacheName)
        val account = File(root, cacheKey("${material.ownerKey}\n${material.accountId}"))
        // Link signatures may rotate, while the attachment ID stays stable.
        val source = meshAttachmentUrl(material.url)
        val directory = File(account, cacheKey("${material.externalId}\n${source?.host.orEmpty()}\n${source?.encodedPath.orEmpty()}"))
        val name = material.title.substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it != '\u007f' }.trim().take(120)
            .takeUnless { it.isBlank() || it == "." || it == ".." || it.startsWith(".") } ?: "Вложение"
        val file = File(directory, name)
        val mimeFile = File(directory, ".mime")
        val now = System.currentTimeMillis()
        if (file.isFile && now - file.lastModified() <= maxCacheAgeMs) {
            return@withLock CachedMeshAttachment(file, mimeFile.takeIf(File::isFile)?.readText()?.ifBlank { null })
        }
        var url = source ?: throw IOException("Ссылка на файл недоступна")
        var credentials = if (url.host == schoolOrigin.host) tokens(null) else null
        var authAllowed = url.host == schoolOrigin.host
        var refreshed = false
        for (attempt in 0..6) {
            val request = meshAttachmentRequest(url, credentials.takeIf { authAllowed })
            var refresh = false
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 401 && authAllowed && credentials != null && !refreshed -> refresh = true
                    response.code in 300..399 -> {
                        val target = response.header("Location")?.let { meshAttachmentUrl(it, url) }
                            ?: throw IOException("Ссылка на файл недоступна")
                        authAllowed = authAllowed && target.host == url.host
                        url = target
                    }
                    !response.isSuccessful -> throw IOException("Файл недоступен")
                    else -> {
                        val body = response.body ?: throw IOException("Файл недоступен")
                        val mime = body.contentType()?.let { "${it.type}/${it.subtype}" }
                        if (mime == "text/html" || mime == "application/xhtml+xml" ||
                            body.contentLength() > maxFileBytes) throw IOException("Файл недоступен")
                        directory.mkdirs()
                        val temp = File.createTempFile(".part-", null, directory)
                        try {
                            var size = 0L
                            body.byteStream().use { input ->
                                temp.outputStream().use { output ->
                                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        size += count
                                        if (size > maxFileBytes) throw IOException("Файл превышает лимит 32 МБ")
                                        output.write(buffer, 0, count)
                                    }
                                }
                            }
                            if (size == 0L || !temp.renameTo(file)) throw IOException("Не удалось сохранить файл")
                            runCatching { mimeFile.writeText(mime.orEmpty()) }
                            prune(root, directory, now)
                            return@withLock CachedMeshAttachment(file, mime)
                        } finally {
                            temp.delete()
                        }
                    }
                }
            }
            if (refresh) {
                refreshed = true
                credentials = tokens(credentials?.accessToken) ?: throw IOException("Вход в МЭШ необходим")
            }
        }
        throw IOException("Ссылка на файл недоступна")
    }

    private fun prune(root: File, current: File, now: Long) {
        val directories = root.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }
            .filterNot { it == current }.sortedByDescending { it.lastModified() }
        var remaining = maxCacheBytes - current.listFiles().orEmpty().sumOf { it.length() }
        for (directory in directories) {
            val size = directory.listFiles().orEmpty().sumOf { it.length() }
            if (now - directory.lastModified() > maxCacheAgeMs || size > remaining) directory.deleteRecursively()
            else remaining -= size
        }
    }
}


internal fun StudyMaterialEntity.isMeshHomeworkAttachment(): Boolean =
    homeworkId != null && materialType == StudyMaterialType.ATTACHMENT.name

internal fun StudyMaterialEntity.isMeshHomeworkResource(): Boolean = isMeshHomeworkAttachment() ||
    homeworkId != null && app.schoolflow.digital.DigitalAssignmentMapper.isDigitalMaterial(this)
