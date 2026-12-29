package app.schoolflow.workbook

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.SchoolDatabase
import app.schoolflow.diary.MeshAuthorizedHttp
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for Electronic Notebooks:
 * - caches latest works, details, and mark-to-lesson mappings locally on device
 * - stores persistent file drafts in `filesDir/workbook_drafts/` so minimizing or restarting preserves them
 * - deduplicates concurrent reads & serializes uploads per lesson with duplicate-attach protection
 */
@Singleton
class WorkbookRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val http: MeshAuthorizedHttp,
    private val client: MeshWorkbookClient,
    private val db: SchoolDatabase
) {
    private val cacheFile = File(context.filesDir, "workbook_cache_v1.json")
    private val draftFile = File(context.filesDir, "workbook_drafts_v1.json")
    private val draftsDir = File(context.filesDir, "workbook_drafts")
    private val downloadsDir = File(context.cacheDir, "workbook_files")
    private val storeMutex = Mutex()
    private val uploadMutexByLesson = ConcurrentHashMap<String, Mutex>()
    private val inFlightDetail = ConcurrentHashMap<String, Deferred<WorkLoadOutcome>>()
    private val inFlightOverview = ConcurrentHashMap<String, Deferred<List<WorkbookWorkSummary>>>()
    private val inFlightSubjects = ConcurrentHashMap<String, Deferred<SubjectsLoadResult>>()
    private val inFlightSubjectWorks = ConcurrentHashMap<String, Deferred<SubjectWorksLoadResult>>()
    private val previewSemaphore = Semaphore(3)
    private val flightMutex = Mutex()

    /**
     * Repository-owned scope for single-flight network loads. Loads must NOT live in the caller's scope:
     * when the first caller (e.g. a screen's ViewModel job) is cancelled, every other caller awaiting the same
     * shared request would otherwise receive a spurious CancellationException and be stuck in "loading".
     * Failures are returned as values, so a plain SupervisorJob is sufficient.
     */
    private val loadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Starts [block] once per [key]; concurrent callers share the same Deferred (no duplicate requests). */
    private suspend fun <T> singleFlight(
        map: ConcurrentHashMap<String, Deferred<T>>,
        key: String,
        block: suspend () -> T
    ): T {
        val deferred = flightMutex.withLock {
            map[key]?.takeIf { it.isActive } ?: loadScope.async(start = CoroutineStart.LAZY) { block() }.also { d ->
                map[key] = d
                d.invokeOnCompletion { map.remove(key, d) }
                d.start()
            }
        }
        return deferred.await()
    }

    data class SubjectsLoadResult(
        val subjects: List<WorkbookSubject>,
        val periods: List<WorkbookPeriod> = emptyList(),
        val offlineFallback: Boolean = false,
        val errorKind: WorkbookErrorKind = WorkbookErrorKind.NONE,
        val errorMessage: String? = null
    )

    data class SubjectWorksLoadResult(
        val works: List<WorkbookWorkSummary>,
        val offlineFallback: Boolean = false,
        val errorKind: WorkbookErrorKind = WorkbookErrorKind.NONE,
        val errorMessage: String? = null
    )

    private fun accountScopeKey(ownerKey: String, accountId: String): String = "$ownerKey|$accountId"
    private fun subjectWorksKey(ownerKey: String, accountId: String, subjectId: Long, periodKey: String): String =
        "$ownerKey|$accountId|$subjectId|$periodKey"

    private fun scopedDownloadsDir(ownerKey: String, accountId: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$ownerKey|$accountId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return File(downloadsDir, digest)
    }

    @Volatile
    private var memoryCache: WorkbookCacheStore? = null

    @Volatile
    private var memoryDrafts: WorkbookDraftStore? = null

    private fun detailKey(accountId: String, lessonScheduleItemId: Long): String = "$accountId|$lessonScheduleItemId"
    private fun draftKey(ownerKey: String, accountId: String, lessonScheduleItemId: Long): String =
        "$ownerKey|$accountId|$lessonScheduleItemId"

    private suspend fun readCache(): WorkbookCacheStore = storeMutex.withLock {
        memoryCache?.let { return@withLock it }
        val loaded = loadCacheFromDisk()
        memoryCache = loaded
        loaded
    }

    /**
     * Reads the persisted cache and repairs it in place: a corrupt file is quarantined (not silently reused),
     * invalid/empty entries are dropped, legacy entries are kept as offline fallback but forced to refresh,
     * and obviously broken downloaded page files are purged. Runs once per process (under [storeMutex]).
     */
    private suspend fun loadCacheFromDisk(): WorkbookCacheStore = withContext(Dispatchers.IO) {
        val raw: WorkbookCacheStore? = if (!cacheFile.isFile) null else {
            runCatching { http.json.decodeFromString<WorkbookCacheStore>(cacheFile.readText(Charsets.UTF_8)) }
                .getOrElse {
                    runCatching { cacheFile.copyTo(File(cacheFile.parentFile, "${cacheFile.name}.corrupt"), overwrite = true) }
                    runCatching { cacheFile.delete() }
                    null
                }
        }
        val base = raw ?: WorkbookCacheStore(schemaVersion = WorkbookCacheSanitizer.CURRENT_SCHEMA)
        val repaired = WorkbookCacheSanitizer.sanitize(base)
        if (raw != null && repaired != raw) {
            runCatching { writeCacheFile(repaired) }
        }
        runCatching { purgeBrokenDownloads() }
        repaired
    }

    private fun writeCacheFile(store: WorkbookCacheStore) {
        val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
        tmp.writeText(http.json.encodeToString(store), Charsets.UTF_8)
        if (!tmp.renameTo(cacheFile)) {
            runCatching { tmp.copyTo(cacheFile, overwrite = true) }
            runCatching { tmp.delete() }
        }
    }

    /** Deletes zero-length, orphan `.part` and non-image/HTML payloads left by interrupted or failed downloads. */
    private fun purgeBrokenDownloads() {
        if (!downloadsDir.isDirectory) return
        val now = System.currentTimeMillis()
        downloadsDir.walkTopDown().filter { it.isFile }.forEach { f ->
            val broken = when {
                f.name.endsWith(".part") -> now - f.lastModified() > 60L * 60_000L
                else -> !WorkbookFileValidator.isPlausible(f, f.extension)
            }
            if (broken) runCatching { f.delete() }
        }
    }

    private suspend fun updateCache(transform: (WorkbookCacheStore) -> WorkbookCacheStore): WorkbookCacheStore =
        storeMutex.withLock {
            val current = memoryCache ?: loadCacheFromDisk()
            val next = transform(current).copy(schemaVersion = WorkbookCacheSanitizer.CURRENT_SCHEMA)
            memoryCache = next
            withContext(Dispatchers.IO) { writeCacheFile(next) }
            next
        }

    private suspend fun readDrafts(): WorkbookDraftStore = storeMutex.withLock {
        memoryDrafts?.let { return@withLock it }
        val loaded = withContext(Dispatchers.IO) {
            if (!draftFile.isFile) WorkbookDraftStore()
            else runCatching { http.json.decodeFromString<WorkbookDraftStore>(draftFile.readText(Charsets.UTF_8)) }
                .getOrElse { WorkbookDraftStore() }
        }
        memoryDrafts = loaded
        loaded
    }

    private suspend fun updateDrafts(transform: (WorkbookDraftStore) -> WorkbookDraftStore): WorkbookDraftStore =
        storeMutex.withLock {
            val current = memoryDrafts ?: withContext(Dispatchers.IO) {
                if (!draftFile.isFile) WorkbookDraftStore()
                else runCatching { http.json.decodeFromString<WorkbookDraftStore>(draftFile.readText(Charsets.UTF_8)) }
                    .getOrElse { WorkbookDraftStore() }
            }
            val next = transform(current)
            memoryDrafts = next
            withContext(Dispatchers.IO) {
                val tmp = File(draftFile.parentFile, "${draftFile.name}.tmp")
                tmp.writeText(http.json.encodeToString(next), Charsets.UTF_8)
                if (draftFile.exists()) draftFile.delete()
                tmp.renameTo(draftFile)
            }
            next
        }

    suspend fun getDraft(ownerKey: String, accountId: String, lessonScheduleItemId: Long): WorkbookDraft? =
        readDrafts().draftsByKey[draftKey(ownerKey, accountId, lessonScheduleItemId)]

    suspend fun getCachedWorkForLesson(accountId: String, lessonScheduleItemId: Long): WorkbookWorkDetail? =
        readCache().detailsByKey[detailKey(accountId, lessonScheduleItemId)]?.takeIf { WorkbookCacheSanitizer.isUsable(it) }

    suspend fun getCachedLatestWorks(accountId: String): List<WorkbookWorkSummary> =
        readCache().latestByAccount[accountId].orEmpty()

    /**
     * Resolves numeric МЭШ `lesson_schedule_item_id` directly from Room `external_entity_links`,
     * matching `DiarySyncCoordinator.loadLessonTopic` (`lesson_topic_source` preferred over `lesson`,
     * unwrapping `ovr:<date>:<id>`).
     */
    suspend fun resolveLessonScheduleItemId(ownerKey: String, accountId: String, localLessonId: String): Long? =
        withContext(Dispatchers.IO) {
            val links = db.diary().linksForAccount(accountId).filter { it.ownerKey == ownerKey }
            WorkbookLimits.resolveLessonScheduleItemId(localLessonId, links)
        }

    suspend fun loadLatestWorks(
        account: DiaryAccountEntity,
        forceRefresh: Boolean = false
    ): List<WorkbookWorkSummary> {
        val cache = readCache()
        val lastAt = cache.cachedAtByAccount[account.id] ?: 0L
        val cachedList = cache.latestByAccount[account.id].orEmpty()
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedList.isNotEmpty() && lastAt > 0L && (now - lastAt) in 0L until OVERVIEW_TTL_MS) {
            return cachedList
        }
        return singleFlight(inFlightOverview, account.id) {
            val fresh = WorkbookRetry.withBackoff {
                val ctx = http.resolveStudentContext(account)
                client.fetchLatestWorks(account, ctx)
            }
            if (fresh.isNotEmpty()) {
                updateCache { prev ->
                    val markMap = prev.markToLessonKey.toMutableMap()
                    fresh.forEach { w ->
                        val key = detailKey(account.id, w.lessonScheduleItemId)
                        w.marks.filter { it.id > 0L }.forEach { m ->
                            markMap["${account.id}|${m.id}"] = key
                        }
                    }
                    prev.copy(
                        latestByAccount = prev.latestByAccount + (account.id to fresh),
                        markToLessonKey = markMap,
                        cachedAtByAccount = prev.cachedAtByAccount + (account.id to System.currentTimeMillis())
                    )
                }
                fresh
            } else {
                cachedList
            }
        }
    }

    /**
     * Compatibility wrapper over [loadWorkResult]: returns the work (fresh, or the last good cached copy when the
     * server is temporarily unavailable), `null` when the work really does not exist, and throws on failure
     * when nothing is cached - so callers can show an error / "Повторить" instead of an empty page.
     */
    suspend fun loadWorkForLesson(
        account: DiaryAccountEntity,
        lessonScheduleItemId: Long,
        preferredType: WorkbookWorkType = WorkbookWorkType.INDEPENDENT_WORK,
        forceRefresh: Boolean = false,
        autoRetry: Boolean = true
    ): WorkbookWorkDetail? = when (val r = loadWorkResult(account, lessonScheduleItemId, preferredType, forceRefresh, autoRetry)) {
        is WorkLoadOutcome.Success -> r.detail
        WorkLoadOutcome.Empty -> null
        is WorkLoadOutcome.Error -> throw MeshWorkbookClient.WorkbookHttpException(r.kind, r.message)
    }

    /**
     * Single entry point for loading one work. States are explicit and a failure is never written to the cache:
     * - fresh cache hit -> Success
     * - 404 for every work type -> Empty (nothing cached)
     * - temporary failure -> up to [WorkbookRetry.DEFAULT_MAX_ATTEMPTS] attempts with exponential backoff, then
     *   Success(stale = true) if a previously loaded copy exists, otherwise Error(transient = true)
     * Concurrent callers for the same lesson share one request (see [singleFlight]).
     */
    internal suspend fun loadWorkResult(
        account: DiaryAccountEntity,
        lessonScheduleItemId: Long,
        preferredType: WorkbookWorkType = WorkbookWorkType.INDEPENDENT_WORK,
        forceRefresh: Boolean = false,
        autoRetry: Boolean = true
    ): WorkLoadOutcome {
        if (lessonScheduleItemId <= 0L) return WorkLoadOutcome.Empty
        val key = detailKey(account.id, lessonScheduleItemId)
        val cached = readCache().detailsByKey[key]?.takeIf { WorkbookCacheSanitizer.isUsable(it) }
        val now = System.currentTimeMillis()
        if (!forceRefresh && cached != null && cached.cachedAtMs > 0L &&
            (now - cached.cachedAtMs) in 0L until DETAIL_TTL_MS
        ) {
            return WorkLoadOutcome.Success(cached)
        }
        return singleFlight(inFlightDetail, key) {
            try {
                val fetched = WorkbookRetry.withBackoff(maxAttempts = if (autoRetry) WorkbookRetry.DEFAULT_MAX_ATTEMPTS else 1) {
                    val ctx = http.resolveStudentContext(account)
                    val primary = client.fetchWorkDetail(account, ctx, lessonScheduleItemId, preferredType)
                    val fallbackType = if (preferredType == WorkbookWorkType.INDEPENDENT_WORK) {
                        WorkbookWorkType.CONTROL_WORK
                    } else {
                        WorkbookWorkType.INDEPENDENT_WORK
                    }
                    primary ?: client.fetchWorkDetail(account, ctx, lessonScheduleItemId, fallbackType)
                }
                if (fetched != null) {
                    updateCache { prev ->
                        val markMap = prev.markToLessonKey.toMutableMap()
                        fetched.marks.filter { it.id > 0L }.forEach { m ->
                            markMap["${account.id}|${m.id}"] = key
                        }
                        prev.copy(
                            detailsByKey = prev.detailsByKey + (key to fetched),
                            markToLessonKey = markMap
                        )
                    }
                    WorkLoadOutcome.Success(fetched)
                } else if (cached != null) {
                    WorkLoadOutcome.Success(cached, stale = true)
                } else {
                    WorkLoadOutcome.Empty
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (cached != null) WorkLoadOutcome.Success(cached, stale = true)
                else WorkbookRetry.classify(t)
            }
        }
    }
    /**
     * Resolves an Electronic Notebook submission linked to a grade either by `lessonScheduleItemId`
     * or by `markId` from cached/fetched workbook overview. Returns null if no work is linked.
     */
    suspend fun findWorkForGrade(
        account: DiaryAccountEntity,
        lessonScheduleItemId: Long?,
        markId: Long?
    ): WorkbookWorkDetail? {
        if (lessonScheduleItemId != null && lessonScheduleItemId > 0L) {
            loadWorkForLesson(account, lessonScheduleItemId, forceRefresh = false)?.let { return it }
        }
        if (markId != null && markId > 0L) {
            val cache = readCache()
            val mappedKey = cache.markToLessonKey["${account.id}|$markId"]
            if (mappedKey != null) {
                val mappedLesson = mappedKey.substringAfter('|').toLongOrNull()
                if (mappedLesson != null && mappedLesson > 0L) {
                    return loadWorkForLesson(account, mappedLesson, forceRefresh = false)
                }
            }
            val latest = runCatching { loadLatestWorks(account, forceRefresh = false) }.getOrDefault(emptyList())
            val matched = latest.firstOrNull { work -> work.marks.any { it.id == markId } }
            if (matched != null && matched.lessonScheduleItemId > 0L) {
                return loadWorkForLesson(account, matched.lessonScheduleItemId, matched.workType, forceRefresh = false)
            }
        }
        return null
    }

    suspend fun addDraftUris(
        ownerKey: String,
        accountId: String,
        lessonScheduleItemId: Long,
        uris: List<Uri>
    ): Result<WorkbookDraft> = withContext(Dispatchers.IO) {
        runCatching {
            val key = draftKey(ownerKey, accountId, lessonScheduleItemId)
            val existing = readDrafts().draftsByKey[key] ?: WorkbookDraft(
                ownerKey = ownerKey,
                accountId = accountId,
                lessonScheduleItemId = lessonScheduleItemId
            )
            if (existing.files.size >= WorkbookLimits.MAX_FILES_PER_WORK) {
                throw IllegalStateException("Можно прикрепить не более ${WorkbookLimits.MAX_FILES_PER_WORK} файлов.")
            }
            val folder = File(draftsDir, "${accountScopeHash(ownerKey, accountId)}_$lessonScheduleItemId").apply { mkdirs() }
            val added = mutableListOf<WorkbookDraftFile>()
            val room = WorkbookLimits.MAX_FILES_PER_WORK - existing.files.size
            try {
                for (uri in uris.take(room)) {
                    val meta = resolveUriMetadata(uri)
                    val ext = meta.extension.lowercase()
                    if (ext !in WorkbookLimits.ALLOWED_EXTENSIONS) {
                        throw IllegalStateException("Формат файла «${meta.name}» не поддерживается.")
                    }
                    val localId = UUID.randomUUID().toString()
                    val safeName = meta.name.replace(Regex("""[^\w.\-а-яА-ЯёЁ ]+"""), "_").take(80).ifBlank { "file.$ext" }
                    val dest = File(folder, "${localId.take(8)}_$safeName")
                    val maxSize = WorkbookLimits.maxSizeFor(ext, meta.mimeType)
                    var copied = 0L
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Не удалось прочитать выбранный файл.")
                    input.use { src ->
                        dest.outputStream().use { out ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val n = src.read(buf)
                                if (n <= 0) break
                                copied += n
                                if (copied > maxSize) {
                                    dest.delete()
                                    val limitMb = maxSize / (1024L * 1024L)
                                    throw IllegalStateException("Размер файла превышает $limitMb МБ.")
                                }
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    if (copied <= 0L) {
                        dest.delete()
                        throw IllegalStateException("Выбран пустой файл.")
                    }
                    added += WorkbookDraftFile(
                        localId = localId,
                        localPath = dest.absolutePath,
                        fileName = safeName,
                        mimeType = meta.mimeType,
                        sizeBytes = copied,
                        extension = ext,
                        status = DraftFileStatus.PENDING
                    )
                }
            } catch (t: Throwable) {
                added.forEach { runCatching { File(it.localPath).delete() } }
                throw t
            }
            val updated = existing.copy(files = existing.files + added, updatedAtMs = System.currentTimeMillis())
            updateDrafts { prev -> prev.copy(draftsByKey = prev.draftsByKey + (key to updated)) }
            updated
        }
    }

    suspend fun removeDraftFile(
        ownerKey: String,
        accountId: String,
        lessonScheduleItemId: Long,
        localId: String
    ): WorkbookDraft? {
        val key = draftKey(ownerKey, accountId, lessonScheduleItemId)
        val current = readDrafts().draftsByKey[key] ?: return null
        val target = current.files.firstOrNull { it.localId == localId }
        if (target != null) {
            withContext(Dispatchers.IO) { runCatching { File(target.localPath).delete() } }
        }
        val remaining = current.files.filterNot { it.localId == localId }
        val next = if (remaining.isEmpty()) null else current.copy(files = remaining, updatedAtMs = System.currentTimeMillis())
        updateDrafts { prev ->
            if (next == null) prev.copy(draftsByKey = prev.draftsByKey - key)
            else prev.copy(draftsByKey = prev.draftsByKey + (key to next))
        }
        return next
    }

    suspend fun updateDraftVariant(
        ownerKey: String,
        accountId: String,
        lessonScheduleItemId: Long,
        variant: Int?
    ): WorkbookDraft? {
        val key = draftKey(ownerKey, accountId, lessonScheduleItemId)
        val current = readDrafts().draftsByKey[key] ?: return null
        val next = current.copy(variant = variant, updatedAtMs = System.currentTimeMillis())
        updateDrafts { prev -> prev.copy(draftsByKey = prev.draftsByKey + (key to next)) }
        return next
    }

    /**
     * Sends the draft to МЭШ using the verified 4-step `student_work` upload flow.
     * Protected against double-submission via per-lesson mutex and persisted `uploadedFileUuid`.
     */
    suspend fun submitDraft(
        ownerKey: String,
        account: DiaryAccountEntity,
        lessonScheduleItemId: Long,
        onProgress: (WorkbookUploadPhase, Int, Int) -> Unit = { _, _, _ -> }
    ): Result<WorkbookWorkDetail?> = withContext(Dispatchers.IO) {
        val key = draftKey(ownerKey, account.id, lessonScheduleItemId)
        val mutex = uploadMutexByLesson.computeIfAbsent(key) { Mutex() }
        if (!mutex.tryLock()) {
            return@withContext Result.failure(IllegalStateException("Работа уже отправляется."))
        }
        try {
            var draft = readDrafts().draftsByKey[key]
                ?: return@withContext Result.failure(IllegalStateException("Нет прикреплённых файлов."))
            if (draft.files.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("Нет прикреплённых файлов."))
            }
            onProgress(WorkbookUploadPhase.PREPARING, 0, draft.files.size)

            val ctx = http.resolveStudentContext(account)
            val workId = draft.studentWorkId ?: client.createStudentWork(
                account = account,
                ctx = ctx,
                lessonScheduleItemId = lessonScheduleItemId,
                workType = draft.workType,
                variant = draft.variant
            ).also { createdId ->
                draft = draft.copy(studentWorkId = createdId, updatedAtMs = System.currentTimeMillis())
                updateDrafts { prev -> prev.copy(draftsByKey = prev.draftsByKey + (key to draft)) }
            }
            if (draft.variant != null && draft.variant!! > 0) {
                runCatching { client.updateStudentWorkVariant(account, ctx, workId, draft.variant!!) }
            }

            val updatedFiles = draft.files.toMutableList()
            for (i in updatedFiles.indices) {
                val f = updatedFiles[i]
                if (!f.uploadedFileUuid.isNullOrBlank()) {
                    onProgress(WorkbookUploadPhase.UPLOADING, i + 1, updatedFiles.size)
                    continue
                }
                val fileObj = File(f.localPath)
                if (!fileObj.isFile) {
                    throw IOException("Один из файлов недоступен. Прикрепите его заново.")
                }
                val bytes = fileObj.readBytes()
                updatedFiles[i] = f.copy(status = DraftFileStatus.UPLOADING, errorText = null)
                draft = draft.copy(files = updatedFiles.toList(), updatedAtMs = System.currentTimeMillis())
                updateDrafts { prev -> prev.copy(draftsByKey = prev.draftsByKey + (key to draft)) }

                val access = client.requestStorageAccess(account, ctx, workId)
                client.uploadBytes(access, f.fileName, f.mimeType, bytes)
                updatedFiles[i] = f.copy(status = DraftFileStatus.UPLOADED, uploadedFileUuid = access.fileUuid, errorText = null)
                draft = draft.copy(files = updatedFiles.toList(), updatedAtMs = System.currentTimeMillis())
                updateDrafts { prev -> prev.copy(draftsByKey = prev.draftsByKey + (key to draft)) }
                onProgress(WorkbookUploadPhase.UPLOADING, i + 1, updatedFiles.size)
            }

            client.attachUploadedFiles(account, ctx, workId, updatedFiles)

            // Cleanup local draft after confirmed server attachment.
            updatedFiles.forEach { runCatching { File(it.localPath).delete() } }
            updateDrafts { prev -> prev.copy(draftsByKey = prev.draftsByKey - key) }

            val fresh = runCatching { loadWorkForLesson(account, lessonScheduleItemId, draft.workType, forceRefresh = true) }.getOrNull()
            onProgress(WorkbookUploadPhase.SENT, updatedFiles.size, updatedFiles.size)
            Result.success(fresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            val isOffline = e.message?.contains("подключ", ignoreCase = true) == true ||
                e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException
            if (isOffline) {
                onProgress(WorkbookUploadPhase.OFFLINE_SAVED, 0, 0)
                Result.failure(IOException("Нет подключения к интернету. Черновик сохранён."))
            } else {
                onProgress(WorkbookUploadPhase.ERROR, 0, 0)
                Result.failure(IOException(e.message?.takeIf { it.isNotBlank() } ?: "Не удалось отправить работу."))
            }
        } catch (e: Exception) {
            onProgress(WorkbookUploadPhase.ERROR, 0, 0)
            Result.failure(IllegalStateException(e.message?.takeIf { it.isNotBlank() } ?: "Не удалось отправить работу."))
        } finally {
            mutex.unlock()
        }
    }

    suspend fun downloadWorkFile(account: DiaryAccountEntity, file: WorkbookFile): Result<File> =
        downloadWorkFile(account.ownerKey, account, file)

    suspend fun downloadWorkFile(ownerKey: String, account: DiaryAccountEntity, file: WorkbookFile): Result<File> {
        val safeName = file.fileName.replace(Regex("""[^\w.\-а-яА-ЯёЁ ]+"""), "_").ifBlank { "work_${file.orderNumber}.${file.extension.ifBlank { "bin" }}" }
        val scopedDir = scopedDownloadsDir(ownerKey, account.id)
        val dest = File(scopedDir, "${file.fileUuid.ifBlank { file.hashCode().toString() }}_$safeName")
        val ext = file.extension.ifBlank { safeName.substringAfterLast('.', "") }

        // A previously stored copy is trusted only if it still looks like the expected file type.
        // Otherwise (HTML error page, truncated blob, zero bytes) it is deleted and downloaded again, so a single bad
        // response can never make a page "permanently unloadable".
        suspend fun cachedCopyOrNull(): File? = withContext(Dispatchers.IO) {
            if (!dest.isFile) return@withContext null
            if (WorkbookFileValidator.isPlausible(dest, ext)) dest
            else { runCatching { dest.delete() }; null }
        }
        cachedCopyOrNull()?.let { return Result.success(it) }
        return previewSemaphore.withPermit {
            cachedCopyOrNull()?.let { return@withPermit Result.success(it) }
            try {
                val result = WorkbookRetry.withBackoff(isTransient = ::isTransientDownloadFailure) {
                    val r = http.downloadToFile(account, file.fileLink, dest)
                    val f = r.getOrThrow()
                    if (!WorkbookFileValidator.isPlausible(f, ext)) {
                        runCatching { f.delete() }
                        throw IOException("Сервер вернул повреждённый файл. Повторите попытку.")
                    }
                    f
                }
                Result.success(result)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                runCatching { dest.delete() }
                Result.failure(t)
            }
        }
    }

    private fun isTransientDownloadFailure(t: Throwable): Boolean =
        WorkbookRetry.isTransientFailure(t) ||
            (t is IOException && t !is MeshWorkbookClient.WorkbookHttpException &&
                t.message?.let { m ->
                    !m.contains("Недопустимая ссылка") && !m.contains("слишком большой") && !m.contains("войти", ignoreCase = true)
                } != false)
    suspend fun loadCachedSubjects(ownerKey: String, accountId: String): Pair<List<WorkbookSubject>, List<WorkbookPeriod>> {
        val cache = readCache()
        val k = accountScopeKey(ownerKey, accountId)
        return cache.subjectsByAccount[k].orEmpty() to cache.periodsByAccount[k].orEmpty()
    }

    suspend fun loadSubjects(
        ownerKey: String,
        account: DiaryAccountEntity,
        forceRefresh: Boolean = false
    ): SubjectsLoadResult {
        val k = accountScopeKey(ownerKey, account.id)
        val cache = readCache()
        val cachedSubjects = cache.subjectsByAccount[k]?.takeIf { it.isNotEmpty() }
        val cachedPeriods = cache.periodsByAccount[k].orEmpty()
        val cachedAt = cache.subjectsCachedAtByAccount[k] ?: 0L
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedSubjects != null && cachedAt > 0L && (now - cachedAt) in 0L until OVERVIEW_TTL_MS) {
            return SubjectsLoadResult(subjects = cachedSubjects, periods = cachedPeriods)
        }
        return singleFlight(inFlightSubjects, k) {
            try {
                val (subjects, periods) = WorkbookRetry.withBackoff {
                    val ctx = http.resolveStudentContext(account)
                    val s = client.fetchSubjects(account, ctx)
                    val p = runCatching { client.fetchPeriods(account, ctx) }.getOrDefault(cachedPeriods)
                    s to p
                }
                // An empty answer is not remembered as "fresh": it is re-requested on the next open.
                if (subjects.isNotEmpty()) {
                    updateCache { prev ->
                        prev.copy(
                            subjectsByAccount = prev.subjectsByAccount + (k to subjects),
                            periodsByAccount = prev.periodsByAccount + (k to periods),
                            subjectsCachedAtByAccount = prev.subjectsCachedAtByAccount + (k to System.currentTimeMillis())
                        )
                    }
                }
                SubjectsLoadResult(subjects = subjects, periods = periods)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val err = WorkbookRetry.classify(t)
                SubjectsLoadResult(
                    subjects = cachedSubjects.orEmpty(),
                    periods = cachedPeriods,
                    offlineFallback = !cachedSubjects.isNullOrEmpty(),
                    errorKind = err.kind,
                    errorMessage = if (cachedSubjects.isNullOrEmpty()) {
                        if (err.kind == WorkbookErrorKind.NETWORK_ERROR) "Не удалось загрузить предметы электронных тетрадей."
                        else err.message
                    } else null
                )
            }
        }
    }
    suspend fun loadCachedSubjectWorks(
        ownerKey: String,
        accountId: String,
        subjectId: Long,
        periodKey: String
    ): List<WorkbookWorkSummary>? {
        val cache = readCache()
        return cache.worksBySubjectKey[subjectWorksKey(ownerKey, accountId, subjectId, periodKey)]?.takeIf { it.isNotEmpty() }
    }

    suspend fun loadSubjectWorks(
        ownerKey: String,
        account: DiaryAccountEntity,
        subjectId: Long,
        periodKey: String,
        startDate: String,
        endDate: String,
        forceRefresh: Boolean = false
    ): SubjectWorksLoadResult {
        val k = subjectWorksKey(ownerKey, account.id, subjectId, periodKey)
        val cache = readCache()
        val cached = cache.worksBySubjectKey[k]?.takeIf { it.isNotEmpty() }
        val cachedAt = cache.worksCachedAtBySubjectKey[k] ?: 0L
        val now = System.currentTimeMillis()
        if (!forceRefresh && cached != null && cachedAt > 0L && (now - cachedAt) in 0L until DETAIL_TTL_MS) {
            return SubjectWorksLoadResult(works = cached)
        }
        return singleFlight(inFlightSubjectWorks, k) {
            try {
                val works = WorkbookRetry.withBackoff {
                    val ctx = http.resolveStudentContext(account)
                    client.fetchSubjectWorks(account, ctx, subjectId, startDate, endDate)
                }
                if (works.isNotEmpty()) {
                    updateCache { prev ->
                        prev.copy(
                            worksBySubjectKey = prev.worksBySubjectKey + (k to works),
                            worksCachedAtBySubjectKey = prev.worksCachedAtBySubjectKey + (k to System.currentTimeMillis())
                        )
                    }
                }
                SubjectWorksLoadResult(works = works)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val err = WorkbookRetry.classify(t)
                SubjectWorksLoadResult(
                    works = cached.orEmpty(),
                    offlineFallback = cached != null,
                    errorKind = err.kind,
                    errorMessage = if (cached == null) {
                        if (err.kind == WorkbookErrorKind.NETWORK_ERROR) "Не удалось загрузить работы по предмету."
                        else err.message
                    } else null
                )
            }
        }
    }
    suspend fun loadWorkDetailForPreview(
        account: DiaryAccountEntity,
        lessonScheduleItemId: Long,
        workType: WorkbookWorkType
    ): WorkbookWorkDetail? = previewSemaphore.withPermit {
        runCatching { loadWorkForLesson(account, lessonScheduleItemId, workType, forceRefresh = false, autoRetry = false) }.getOrNull()
    }

    private fun accountScopeHash(ownerKey: String, accountId: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$ownerKey|$accountId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)

    suspend fun clearForAccount(ownerKey: String, accountId: String) {
        val scopedPrefix = accountScopeKey(ownerKey, accountId)
        val detailPrefix = "$accountId|"
        val scopeHash = accountScopeHash(ownerKey, accountId)
        val removedDraftFiles = readDrafts().draftsByKey
            .filterKeys { it.startsWith("$scopedPrefix|") }
            .values.flatMap { it.files.map { f -> f.localPath } }
        updateCache { prev ->
            prev.copy(
                latestByAccount = prev.latestByAccount - accountId,
                detailsByKey = prev.detailsByKey.filterKeys { !it.startsWith(detailPrefix) },
                markToLessonKey = prev.markToLessonKey.filterKeys { !it.startsWith(detailPrefix) },
                cachedAtByAccount = prev.cachedAtByAccount - accountId,
                subjectsByAccount = prev.subjectsByAccount - scopedPrefix,
                subjectsCachedAtByAccount = prev.subjectsCachedAtByAccount - scopedPrefix,
                periodsByAccount = prev.periodsByAccount - scopedPrefix,
                worksBySubjectKey = prev.worksBySubjectKey.filterKeys { !it.startsWith("$scopedPrefix|") },
                worksCachedAtBySubjectKey = prev.worksCachedAtBySubjectKey.filterKeys { !it.startsWith("$scopedPrefix|") }
            )
        }
        updateDrafts { prev ->
            prev.copy(draftsByKey = prev.draftsByKey.filterKeys { !it.startsWith("$scopedPrefix|") })
        }
        withContext(Dispatchers.IO) {
            removedDraftFiles.forEach { runCatching { File(it).delete() } }
            runCatching { scopedDownloadsDir(ownerKey, accountId).deleteRecursively() }
            draftsDir.listFiles()?.filter { it.name.startsWith("${scopeHash}_") || it.name.startsWith("${accountId}_") }
                ?.forEach { runCatching { it.deleteRecursively() } }
        }
    }

    suspend fun clearForOwner(ownerKey: String) {
        val prefix = "$ownerKey|"
        val cache = readCache()
        val drafts = readDrafts()
        val accountIds = buildSet {
            cache.subjectsByAccount.keys.filter { it.startsWith(prefix) }.forEach { add(it.substringAfter('|')) }
            cache.worksBySubjectKey.keys.filter { it.startsWith(prefix) }.forEach { add(it.substringAfter('|').substringBefore('|')) }
            drafts.draftsByKey.keys.filter { it.startsWith(prefix) }.forEach { add(it.substringAfter('|').substringBefore('|')) }
        }
        val removedDraftFiles = drafts.draftsByKey
            .filterKeys { it.startsWith(prefix) }
            .values.flatMap { it.files.map { f -> f.localPath } }
        updateCache { prev ->
            prev.copy(
                latestByAccount = prev.latestByAccount.filterKeys { it !in accountIds },
                detailsByKey = prev.detailsByKey.filterKeys { k -> accountIds.none { k.startsWith("$it|") } },
                markToLessonKey = prev.markToLessonKey.filterKeys { k -> accountIds.none { k.startsWith("$it|") } },
                cachedAtByAccount = prev.cachedAtByAccount.filterKeys { it !in accountIds },
                subjectsByAccount = prev.subjectsByAccount.filterKeys { !it.startsWith(prefix) },
                subjectsCachedAtByAccount = prev.subjectsCachedAtByAccount.filterKeys { !it.startsWith(prefix) },
                periodsByAccount = prev.periodsByAccount.filterKeys { !it.startsWith(prefix) },
                worksBySubjectKey = prev.worksBySubjectKey.filterKeys { !it.startsWith(prefix) },
                worksCachedAtBySubjectKey = prev.worksCachedAtBySubjectKey.filterKeys { !it.startsWith(prefix) }
            )
        }
        updateDrafts { prev -> prev.copy(draftsByKey = prev.draftsByKey.filterKeys { !it.startsWith(prefix) }) }
        withContext(Dispatchers.IO) {
            removedDraftFiles.forEach { runCatching { File(it).delete() } }
            accountIds.forEach { accId ->
                val scopeHash = accountScopeHash(ownerKey, accId)
                runCatching { scopedDownloadsDir(ownerKey, accId).deleteRecursively() }
                draftsDir.listFiles()?.filter { it.name.startsWith("${scopeHash}_") || it.name.startsWith("${accId}_") }
                    ?.forEach { runCatching { it.deleteRecursively() } }
            }
        }
    }

    private data class UriMeta(val name: String, val mimeType: String, val extension: String)

    private fun resolveUriMetadata(uri: Uri): UriMeta {
        var displayName = ""
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) displayName = c.getString(0).orEmpty()
        }
        val mime = context.contentResolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" }
        val extFromName = displayName.substringAfterLast('.', "").lowercase()
        val ext = extFromName.ifBlank {
            when (mime.lowercase()) {
                "image/jpeg", "image/jpg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/heic" -> "heic"
                "application/pdf" -> "pdf"
                "text/plain" -> "txt"
                "application/msword" -> "doc"
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
                "application/vnd.ms-excel" -> "xls"
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
                else -> "jpg"
            }
        }
        val finalName = displayName.ifBlank { "file_${System.currentTimeMillis() % 100_000}.$ext" }
        return UriMeta(finalName, mime, ext)
    }

    companion object {
        private const val OVERVIEW_TTL_MS = 15 * 60_000L
        private const val DETAIL_TTL_MS = 10 * 60_000L
    }
}
