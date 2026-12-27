package app.schoolflow.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.room.withTransaction
import app.schoolflow.ai.AiMode
import app.schoolflow.ai.AiPreferences
import app.schoolflow.ai.ReasoningLevel
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.auth.CloudSessionManager
import app.schoolflow.data.*
import app.schoolflow.widget.*
import dagger.hilt.android.qualifiers.ApplicationContext
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import javax.inject.Inject
import javax.inject.Singleton

enum class SyncPhase {
    SIGNED_OUT,
    IDLE,
    SYNCING,
    RETRYING,
    SYNCED,
    OFFLINE,
    ERROR;

    val isWorking: Boolean get() = this == SYNCING || this == RETRYING
}

enum class MigrationPromptMode {
    UPLOAD_LOCAL_TO_EMPTY_CLOUD,
    RESOLVE_BOTH_EXIST
}

enum class MigrationResolutionChoice {
    UPLOAD_LOCAL,
    MERGE,
    USE_CLOUD,
    KEEP_LOCAL_ONLY
}

enum class CloudSyncCategory(val title: String, val snapshotFields: Set<String>) {
    SCHEDULE("Расписание", setOf("subjects", "schedules", "lessons", "breaks")),
    GRADES("Оценки", setOf("subjects", "grades")),
    HOMEWORK("Задания", setOf("subjects", "homework")),
    WIDGETS("Виджеты", setOf("widgetConfigs")),
    SETTINGS("Настройки", setOf("userSettings"))
}

data class MigrationPromptState(
    val mode: MigrationPromptMode,
    val localSubjects: Int,
    val localLessons: Int,
    val localGrades: Int,
    val localHomework: Int,
    val localChats: Int
)

data class CloudSyncStatus(
    val phase: SyncPhase = SyncPhase.SIGNED_OUT,
    val lastSyncedAtMs: Long = 0L,
    val pendingCount: Int = 0,
    val lastConflictsCount: Int = 0,
    val lastMessage: String? = null,
    val migrationPrompt: MigrationPromptState? = null
)

/**
 * Bidirectional incremental Cloud Synchronization Engine for School Flow 1.8.
 *
 * - Tracks entity-level diffs into Room `sync_outbox` (NEVER uploads entire DB on small edits).
 * - Preserves full offline autonomy when disconnected or VPS is unreachable.
 * - Automatically flushes pending outbox changes when network returns.
 * - Synchronizes: subjects, schedules/overrides/years/periods/holidays/gradeTypes, lessons,
 *   breaks, grades, homework, app/AI settings, widget configurations, and cloud AI chats/messages.
 * - Respects local private AI chat privacy (never uploads `mode == LOCAL` without explicit consent).
 */
@Singleton
class CloudSyncEngine @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val db: SchoolDatabase,
    private val repository: SchoolRepository,
    private val widgetPreferences: WidgetPreferences,
    private val aiPreferences: AiPreferences,
    private val backgroundUpdates: BackgroundUpdates,
    private val sessionManager: CloudSessionManager
) {
    private val syncDao = db.sync()
    private val aiDao = db.ai()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val syncMutex = Mutex()
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        runCatching {
            Log.w("CloudSync", "Isolated background failure: ${throwable.javaClass.simpleName}")
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)

    private val flushRequests = Channel<Unit>(Channel.CONFLATED)
    private val networkWasLost = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lastAutoSyncAtMs = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var statusOwner: String? = null
    @Volatile private var deferredOwner: String? = null

    private val _status = MutableStateFlow(CloudSyncStatus())
    val status: StateFlow<CloudSyncStatus> = _status.asStateFlow()

    init {
        scope.launch {
            for (request in flushRequests) {
                delay(350)
                if (sessionManager.currentTokens()?.hasTokens != true) continue
                val owner = currentOwnerKey()
                if (owner == "local" || deferredOwner == owner || _status.value.migrationPrompt != null) continue
                if (syncDao.pendingCountForOwner(owner) > 0 || _status.value.phase == SyncPhase.OFFLINE) {
                    syncNow()
                }
            }
        }
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    networkWasLost.set(true)
                }

                override fun onAvailable(network: Network) {
                    // Skip the immediate initial onAvailable fired upon registration when already online.
                    if (networkWasLost.compareAndSet(true, false)) {
                        scheduleBackgroundFlush()
                    }
                }
            })
        }
    }

    private suspend fun currentOwnerKey(): String = aiPreferences.snapshot().currentOwnerKey

    internal suspend fun <T> withSyncPausedForAccountChange(change: suspend () -> T): T = syncMutex.withLock {
        val result = change()
        loadStatus()
        result
    }

    suspend fun refreshStatusFromLocal() = syncMutex.withLock { loadStatus() }

    private suspend fun loadStatus() {
        val owner = currentOwnerKey()
        if (owner == "local" || sessionManager.currentTokens()?.hasTokens != true) {
            statusOwner = null
            deferredOwner = null
            _status.value = CloudSyncStatus()
            return
        }
        if (statusOwner != owner) deferredOwner = null
        statusOwner = owner
        val state = syncDao.state(owner)
        val pending = syncDao.pendingCountForOwner(owner)
        val lastSynced = state?.lastSyncedAtMs ?: 0L
        _status.value = CloudSyncStatus(
            phase = if (lastSynced > 0 && pending == 0) SyncPhase.SYNCED else SyncPhase.IDLE,
            lastSyncedAtMs = lastSynced,
            pendingCount = pending
        )
    }

    // ======================== INCREMENTAL DIFF ENQUEUEING ========================

    suspend fun enqueueSchoolDataDiff(old: SchoolData, new: SchoolData, flush: Boolean = true) {
        val owner = currentOwnerKey()
        if (owner == "local") return

        val now = System.currentTimeMillis()
        val versions = loadVersions(owner)
        val items = mutableListOf<SyncOutboxEntity>()

        fun addUpsert(type: String, cid: String, payload: JsonObject) {
            items += SyncOutboxEntity(
                ownerKey = owner,
                entityType = type,
                entityClientId = cid,
                operation = "UPSERT",
                payloadJson = payload.toString(),
                clientVersion = versions["$type:$cid"] ?: 0,
                updatedAt = now
            )
        }

        fun addDelete(type: String, cid: String) {
            items += SyncOutboxEntity(
                ownerKey = owner,
                entityType = type,
                entityClientId = cid,
                operation = "DELETE",
                payloadJson = "{}",
                clientVersion = versions["$type:$cid"] ?: 0,
                updatedAt = now
            )
        }

        diffEntities(old.subjects, new.subjects, { it.id },
            onUpsert = { addUpsert("subject", it.id, subjectToJson(it)) },
            onDelete = { addDelete("subject", it.id) }
        )
        diffEntities(old.overrides, new.overrides, { it.id },
            onUpsert = { addUpsert("schedule", "ovr:${it.id}", overrideToJson(it)) },
            onDelete = { addDelete("schedule", "ovr:${it.id}") }
        )
        diffEntities(old.years, new.years, { it.id },
            onUpsert = { addUpsert("schedule", "yr:${it.id}", yearToJson(it)) },
            onDelete = { addDelete("schedule", "yr:${it.id}") }
        )
        diffEntities(old.periods, new.periods, { it.id },
            onUpsert = { addUpsert("schedule", "per:${it.id}", periodToJson(it)) },
            onDelete = { addDelete("schedule", "per:${it.id}") }
        )
        diffEntities(old.holidays, new.holidays, { it.id },
            onUpsert = { addUpsert("schedule", "hol:${it.id}", holidayToJson(it)) },
            onDelete = { addDelete("schedule", "hol:${it.id}") }
        )
        diffEntities(old.gradeTypes, new.gradeTypes, { it.id },
            onUpsert = { addUpsert("schedule", "gt:${it.id}", gradeTypeToJson(it)) },
            onDelete = { addDelete("schedule", "gt:${it.id}") }
        )
        diffEntities(old.lessons, new.lessons, { it.id },
            onUpsert = { lesson ->
                addUpsert("lesson", lesson.id, lessonToJson(lesson))
                val bs = lesson.breakStartMinute
                val be = lesson.breakEndMinute
                if (bs != null && be != null && be > bs) {
                    addUpsert("break", "brk:${lesson.id}", breakToJson(lesson.id, bs, be))
                } else {
                    val oldL = old.lessons.firstOrNull { it.id == lesson.id }
                    if (oldL?.breakStartMinute != null && oldL.breakEndMinute != null) {
                        addDelete("break", "brk:${lesson.id}")
                    }
                }
            },
            onDelete = { lesson ->
                addDelete("lesson", lesson.id)
                if (lesson.breakStartMinute != null && lesson.breakEndMinute != null) {
                    addDelete("break", "brk:${lesson.id}")
                }
            }
        )
        val restrictedGradeIds = db.diary().journalLinks()
            .filter { it.entityType == "grade" && it.ownerKey != owner }.mapTo(hashSetOf()) { it.localEntityId }
        diffEntities(old.grades.filter { it.numericValue != null && it.id !in restrictedGradeIds },
            new.grades.filter { it.numericValue != null && it.id !in restrictedGradeIds }, { it.id },
            onUpsert = { addUpsert("grade", it.id, gradeToJson(it)) },
            onDelete = { addDelete("grade", it.id) }
        )
        diffEntities(old.homework, new.homework, { it.id },
            onUpsert = { addUpsert("homework", it.id, homeworkToJson(it)) },
            onDelete = { addDelete("homework", it.id) }
        )
        if (old.config != new.config) {
            addUpsert("user_settings", "default", settingsToJson(new.config, aiPreferences.snapshot()))
        }

        if (items.isNotEmpty()) {
            putOutbox(owner, items)
            if (flush) scheduleBackgroundFlush()
        }
    }

    internal suspend fun enqueueWidgetLibraryDiff(old: WidgetLibrary, new: WidgetLibrary, flush: Boolean = true) {
        val owner = currentOwnerKey()
        if (owner == "local") return

        val now = System.currentTimeMillis()
        val versions = loadVersions(owner)
        val items = mutableListOf<SyncOutboxEntity>()

        fun putWidget(cid: String, scope: String, kind: String?, name: String, fav: Boolean, style: WidgetStyle) {
            val payload = buildJsonObject {
                put("scope", scope)
                if (kind != null) put("widgetKind", kind)
                put("name", name)
                put("favorite", fav)
                put("styleJson", WidgetStyleFormat.encodeStyle(style))
            }
            items += SyncOutboxEntity(
                ownerKey = owner,
                entityType = "widget_config",
                entityClientId = cid,
                operation = "UPSERT",
                payloadJson = payload.toString(),
                clientVersion = versions["widget_config:$cid"] ?: 0,
                updatedAt = now
            )
        }

        fun delWidget(cid: String) {
            items += SyncOutboxEntity(
                ownerKey = owner,
                entityType = "widget_config",
                entityClientId = cid,
                operation = "DELETE",
                payloadJson = "{}",
                clientVersion = versions["widget_config:$cid"] ?: 0,
                updatedAt = now
            )
        }

        if (old.default != new.default) {
            val style = new.default
            if (style != null) putWidget("default", "DEFAULT", null, "По умолчанию", false, style)
            else delWidget("default")
        }
        WidgetKind.entries.forEach { kind ->
            if (old.byKind[kind] != new.byKind[kind]) {
                val cid = "kind:${kind.name}"
                val style = new.byKind[kind]
                if (style != null) putWidget(cid, "KIND", kind.name, kind.name, false, style)
                else delWidget(cid)
            }
        }
        diffEntities(old.themes, new.themes, { it.id },
            onUpsert = { t -> putWidget("theme:${t.id}", "THEME", null, t.name, t.favorite, t.style) },
            onDelete = { t -> delWidget("theme:${t.id}") }
        )

        if (items.isNotEmpty()) {
            putOutbox(owner, items)
            if (flush) scheduleBackgroundFlush()
        }
    }

    suspend fun enqueueCloudChatUpsert(session: AiSessionEntity, flush: Boolean = true) {
        val s = aiPreferences.snapshot()
        val owner = s.currentOwnerKey
        if (owner == "local") return
        val isLocalMode = session.mode.equals(AiMode.LOCAL.name, ignoreCase = true)
        // Privacy guard (Section 7): never upload private local AI dialogs without explicit consent!
        if (isLocalMode && !s.cloudSyncLocalChatsConsent) return

        val versions = loadVersions(owner)
        val payload = buildJsonObject {
            put("title", session.title)
            put("mode", session.mode)
            put("modelId", session.modelId)
            put("reasoningLevel", session.reasoningLevel)
            session.taskId?.let { put("taskId", it) }
            put("cloudSyncEnabled", !isLocalMode || s.cloudSyncLocalChatsConsent)
            put("createdAt", session.createdAt)
        }
        putOutbox(
            owner,
            listOf(
                SyncOutboxEntity(
                    ownerKey = owner,
                    entityType = "chat",
                    entityClientId = session.id,
                    operation = "UPSERT",
                    payloadJson = payload.toString(),
                    clientVersion = versions["chat:${session.id}"] ?: 0,
                    updatedAt = session.updatedAt
                )
            )
        )
        if (flush) scheduleBackgroundFlush()
    }

    suspend fun enqueueCloudChatDelete(sessionId: String) {
        val owner = currentOwnerKey()
        if (owner == "local") return
        val versions = loadVersions(owner)
        putOutbox(
            owner,
            listOf(
                SyncOutboxEntity(
                    ownerKey = owner,
                    entityType = "chat",
                    entityClientId = sessionId,
                    operation = "DELETE",
                    payloadJson = "{}",
                    clientVersion = versions["chat:$sessionId"] ?: 0,
                    updatedAt = System.currentTimeMillis()
                )
            )
        )
        scheduleBackgroundFlush()
    }

    suspend fun enqueueCloudMessageUpsert(session: AiSessionEntity, message: AiMessageEntity, flush: Boolean = true) {
        val s = aiPreferences.snapshot()
        val owner = s.currentOwnerKey
        if (owner == "local") return
        val isLocalMode = session.mode.equals(AiMode.LOCAL.name, ignoreCase = true)
        if (isLocalMode && !s.cloudSyncLocalChatsConsent) return

        val versions = loadVersions(owner)
        val payload = buildJsonObject {
            put("sessionId", message.sessionId)
            put("role", message.role)
            put("content", message.content)
            put("authorLabel", message.authorLabel)
            put("attachmentsJson", message.attachmentsJson)
            put("inputTokens", message.inputTokens)
            put("outputTokens", message.outputTokens)
            put("createdAt", message.createdAt)
        }
        putOutbox(
            owner,
            listOf(
                SyncOutboxEntity(
                    ownerKey = owner,
                    entityType = "message",
                    entityClientId = message.id,
                    operation = "UPSERT",
                    payloadJson = payload.toString(),
                    clientVersion = versions["message:${message.id}"] ?: 0,
                    updatedAt = message.createdAt
                )
            )
        )
        if (flush) scheduleBackgroundFlush()
    }

    suspend fun enqueueAiSettingsChanged() {
        val owner = currentOwnerKey()
        if (owner == "local") return
        val config = repository.config()
        val versions = loadVersions(owner)
        putOutbox(
            owner,
            listOf(
                SyncOutboxEntity(
                    ownerKey = owner,
                    entityType = "user_settings",
                    entityClientId = "default",
                    operation = "UPSERT",
                    payloadJson = settingsToJson(config, aiPreferences.snapshot()).toString(),
                    clientVersion = versions["user_settings:default"] ?: 0,
                    updatedAt = System.currentTimeMillis()
                )
            )
        )
        scheduleBackgroundFlush()
    }

    // ======================== FIRST SIGN-IN MIGRATION (SECTION 5) ========================

    private suspend fun bootstrap(owner: String): CloudApiResult<Unit> {
        val state = when (val result = sessionManager.authorizedJsonRequest("GET", "/v1/sync/state")) {
            is CloudApiResult.Error -> return result
            is CloudApiResult.Success -> result.data
        }
        checkOwner(owner)
        val cloudHasData = (state["hasCloudData"] as? JsonPrimitive)?.booleanOrNull
            ?: return invalidResponse()
        val local = repository.snapshot()
        val widgets = widgetPreferences.snapshot()
        val chats = aiDao.sessionsForOwner("local")
        val localHasData = local.hasSchoolData() || local.config != AppConfig() ||
            widgets.byKind.isNotEmpty() || widgets.themes.isNotEmpty() || widgets.default != null || chats.isNotEmpty()
        if (localHasData) {
            _status.value = _status.value.copy(
                phase = SyncPhase.IDLE,
                lastMessage = null,
                migrationPrompt = MigrationPromptState(
                    if (cloudHasData) MigrationPromptMode.RESOLVE_BOTH_EXIST else MigrationPromptMode.UPLOAD_LOCAL_TO_EMPTY_CLOUD,
                    local.subjects.size, local.lessons.size, local.grades.size, local.homework.size, chats.size
                )
            )
            return CloudApiResult.Success(Unit)
        }
        return if (cloudHasData && syncDao.pendingCountForOwner(owner) == 0) {
            // Merge into the current local snapshot even on a new device. Edits can arrive while the request runs.
            restoreCloudSnapshot(owner, replaceLocal = false, category = null)
        } else {
            syncIncremental(owner)
        }
    }

    suspend fun resolveMigration(choice: MigrationResolutionChoice): CloudApiResult<Unit> =
        runOperation(manual = true, message = "Перенос данных…") { owner ->
            if (_status.value.migrationPrompt == null) {
                return@runOperation CloudApiResult.Error("Сначала проверьте состояние облачных данных.", 409)
            }
            when (choice) {
                MigrationResolutionChoice.KEEP_LOCAL_ONLY -> {
                    checkOwner(owner)
                    deferredOwner = owner
                    _status.value = _status.value.copy(phase = SyncPhase.IDLE, migrationPrompt = null, lastMessage = null)
                    CloudApiResult.Success(Unit)
                }
                MigrationResolutionChoice.USE_CLOUD -> {
                    restoreCloudSnapshot(owner, replaceLocal = true, category = null)
                }
                MigrationResolutionChoice.UPLOAD_LOCAL, MigrationResolutionChoice.MERGE -> {
                    if (choice == MigrationResolutionChoice.MERGE) {
                        val pulled = restoreCloudSnapshot(owner, replaceLocal = false, category = null, finish = false)
                        if (pulled is CloudApiResult.Error) return@runOperation pulled
                    }
                    checkOwner(owner)
                    // Stage the entire first upload and its approval together. After a restart a committed
                    // queue resumes, while an interrupted staging transaction leaves the consent prompt intact.
                    db.withTransaction {
                        stageFullLocalToOutbox(owner)
                        markMigrated(owner, 0)
                    }
                    _status.value = _status.value.copy(migrationPrompt = null)
                    syncIncremental(owner)
                }
            }
        }

    @Volatile private var pendingBackgroundResync = false

    suspend fun syncNow(manual: Boolean = false): CloudApiResult<Unit> {
        // Avoid queueing redundant back-to-back background syncs while a sync is already in progress,
        // but mark dirty so a single follow-up flush catches edits enqueued mid-sync.
        if (!manual && syncMutex.isLocked) {
            pendingBackgroundResync = true
            return CloudApiResult.Success(Unit)
        }
        val first = runOperation(manual, "Синхронизация с облаком…") { owner ->
            if (!manual && deferredOwner == owner) {
                CloudApiResult.Success(Unit)
            } else {
                if (manual) deferredOwner = null
                val now = System.currentTimeMillis()
                val persistedLastSynced = syncDao.state(owner)?.lastSyncedAtMs ?: 0L
                val lastEffectiveSync = maxOf(lastAutoSyncAtMs.get(), persistedLastSynced)
                val pendingCount = syncDao.pendingCountForOwner(owner)
                val recentlySynced = !CacheFreshnessPolicy.shouldAutoSyncCloud(
                    lastSyncedAtMs = lastEffectiveSync,
                    pendingOutboxCount = pendingCount,
                    manual = manual,
                    nowMs = now
                )
                if (recentlySynced) {
                    CloudApiResult.Success(Unit)
                } else {
                    val outcome = if (syncDao.state(owner)?.localDataMigrated == true) {
                        syncIncremental(owner)
                    } else {
                        bootstrap(owner)
                    }
                    if (outcome is CloudApiResult.Success) {
                        lastAutoSyncAtMs.set(System.currentTimeMillis())
                    }
                    outcome
                }
            }
        }
        if (pendingBackgroundResync && first is CloudApiResult.Success) {
            pendingBackgroundResync = false
            val owner = currentOwnerKey()
            if (owner != "local" && syncDao.pendingCountForOwner(owner) > 0) {
                return runOperation(manual = false, message = "Синхронизация с облаком…") { o ->
                    if (syncDao.state(o)?.localDataMigrated == true) syncIncremental(o) else bootstrap(o)
                }
            }
        } else {
            pendingBackgroundResync = false
        }
        return first
    }

    private suspend fun runOperation(
        manual: Boolean,
        message: String,
        operation: suspend (String) -> CloudApiResult<Unit>
    ): CloudApiResult<Unit> = syncMutex.withLock {
        val owner: String
        val tokens: app.schoolflow.auth.StoredSessionTokens?
        try {
            owner = currentOwnerKey()
            tokens = sessionManager.currentTokens()
            if (owner == "local" || tokens?.hasTokens != true || owner != "user:${tokens.userId}") {
                _status.value = CloudSyncStatus()
                return@withLock CloudApiResult.Error("Вы не вошли в аккаунт.", 401)
            }
            if (statusOwner != owner) loadStatus()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("CloudSync", "Sync setup failed: ${failure.javaClass.simpleName}")
            val err = CloudApiResult.Error("Не удалось запустить синхронизацию. Повторите попытку.", 0, "sync_init_error")
            _status.value = _status.value.copy(phase = SyncPhase.ERROR, lastMessage = err.message)
            return@withLock err
        }
        val retry = _status.value.phase in setOf(SyncPhase.ERROR, SyncPhase.OFFLINE)
        _status.value = _status.value.copy(
            phase = if (retry) SyncPhase.RETRYING else SyncPhase.SYNCING,
            lastMessage = if (retry) "Повторная попытка…" else message
        )

        val result = try {
            withTimeoutOrNull(90_000L) { operation(owner) }
                ?: CloudApiResult.Error("Время синхронизации истекло. Повторите попытку.", 408, "sync_timeout")
        } catch (cancelled: CancellationException) {
            if (_status.value.phase.isWorking) {
                _status.value = _status.value.copy(phase = SyncPhase.IDLE, lastMessage = null)
            }
            throw cancelled
        } catch (changed: SyncAccountChanged) {
            CloudApiResult.Error("Аккаунт изменился. Повторите синхронизацию.", 409, "account_changed")
        } catch (failure: Exception) {
            Log.w("CloudSync", "Sync failed: ${failure.javaClass.simpleName}")
            CloudApiResult.Error("Не удалось обработать облачные данные. Локальные изменения можно отправить повторно.", 422)
        }

        try {
            if (currentOwnerKey() != owner || sessionManager.currentTokens()?.sessionId != tokens.sessionId) {
                loadStatus()
            } else if (result is CloudApiResult.Error) {
                _status.value = _status.value.copy(
                    phase = if (result.httpCode == 0) SyncPhase.OFFLINE else SyncPhase.ERROR,
                    pendingCount = syncDao.pendingCountForOwner(owner),
                    lastMessage = result.message
                )
            } else if (_status.value.phase.isWorking) {
                _status.value = _status.value.copy(phase = SyncPhase.IDLE, lastMessage = null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("CloudSync", "Sync status refresh failed: ${failure.javaClass.simpleName}")
        }
        if (manual && result is CloudApiResult.Success && _status.value.migrationPrompt != null) {
            return@withLock CloudApiResult.Error("Выберите, как перенести данные устройства.", 409, "migration_choice")
        }
        result
    }

    private class SyncAccountChanged : IllegalStateException()

    private suspend fun checkOwner(owner: String) {
        if (currentOwnerKey() != owner || "user:${sessionManager.currentTokens()?.userId}" != owner) {
            throw SyncAccountChanged()
        }
    }

    private fun invalidResponse() = CloudApiResult.Error("Сервер вернул неполные данные синхронизации.", 502, "invalid_sync_response")

    private suspend fun syncIncremental(owner: String): CloudApiResult<Unit> {
        var totalConflicts = 0
        val versions = loadVersions(owner).toMutableMap()
        val before = syncDao.state(owner) ?: SyncStateEntity(ownerKey = owner)
        val deviceId = sessionManager.deviceId()

        // Process a fixed queue. Edits made during the upload have fresh IDs and stay pending for a later run.
        val queue = syncDao.pendingForOwner(owner, limit = 5_000)
        for (batch in queue.chunked(100)) {
            checkOwner(owner)
            val pushBody = buildJsonObject {
                put("deviceId", deviceId)
                put("changes", buildJsonArray {
                    batch.forEach { item ->
                        add(buildJsonObject {
                            put("entityType", item.entityType)
                            put("entityClientId", item.entityClientId)
                            put("operation", item.operation)
                            put("mutationId", item.id)
                            put("clientVersion", item.clientVersion)
                            put("updatedAtEpochMs", item.updatedAt)
                            put("payload", json.parseToJsonElement(item.payloadJson).jsonObject)
                        })
                    }
                })
            }
            val response = when (val result = sessionManager.authorizedJsonRequest("POST", "/v1/sync/push", pushBody)) {
                is CloudApiResult.Error -> return result
                is CloudApiResult.Success -> result.data
            }
            checkOwner(owner)
            val applied = response["applied"] as? JsonArray ?: return invalidResponse()
            val conflicts = response["conflicts"] as? JsonArray ?: return invalidResponse()
            val skipped = response["skipped"] as? JsonArray ?: JsonArray(emptyList())
            fun key(item: JsonElement) = item.jsonObject.let {
                it.getValue("entityType").jsonPrimitive.content to it.getValue("entityClientId").jsonPrimitive.content
            }
            if ((applied + conflicts + skipped).map(::key).toSet() != batch.map { it.entityType to it.entityClientId }.toSet()) {
                return invalidResponse()
            }
            for (item in applied + skipped) {
                val (type, id) = key(item)
                item.jsonObject["version"]?.jsonPrimitive?.intOrNull?.let { versions["$type:$id"] = it }
            }
            db.withTransaction {
                val liveConflicts = conflicts.filter { element ->
                    val (type, id) = key(element)
                    val sent = batch.first { it.entityType == type && it.entityClientId == id }
                    syncDao.findOutboxItem(owner, type, id)?.id == sent.id
                }
                if (liveConflicts.isNotEmpty()) applyConflictResolutions(owner, JsonArray(liveConflicts), versions)
                totalConflicts += conflicts.size
                syncDao.deleteOutboxByIds(batch.map { it.id })
                syncDao.putState(before.copy(entityVersionsJson = json.encodeToString(versions)))
            }
        }

        var cursor = before.lastServerSeq
        val remote = mutableListOf<JsonElement>()
        var pullIncomplete = false
        for (page in 1..100) {
            val payload = when (val result = sessionManager.authorizedJsonRequest("GET", "/v1/sync/pull?sinceSeq=$cursor&limit=200")) {
                is CloudApiResult.Error -> return result
                is CloudApiResult.Success -> result.data
            }
            checkOwner(owner)
            val changes = payload["changes"] as? JsonArray ?: return invalidResponse()
            val hasMore = (payload["hasMore"] as? JsonPrimitive)?.booleanOrNull ?: return invalidResponse()
            val next = (payload["nextSeq"] as? JsonPrimitive)?.longOrNull ?: return invalidResponse()
            val sequences = changes.map { it.jsonObject["seq"]?.jsonPrimitive?.longOrNull ?: return invalidResponse() }
            if (sequences.zipWithNext().any { (first, second) -> second <= first } ||
                sequences.firstOrNull()?.let { it <= cursor } == true || next != (sequences.lastOrNull() ?: cursor) ||
                hasMore && next <= cursor
            ) {
                return CloudApiResult.Error("Сервер не продвинул курсор синхронизации. Повторите попытку.", 502, "sync_cursor")
            }
            remote += changes.filter { it.jsonObject["deviceId"]?.jsonPrimitive?.content != deviceId }
            cursor = next
            pullIncomplete = hasMore
            if (!hasMore) break
        }

        checkOwner(owner)
        val remaining = db.withTransaction {
            val remoteToApply = remote.filter { change ->
                val row = change.jsonObject
                val type = row.getValue("entityType").jsonPrimitive.content
                val id = row.getValue("entityClientId").jsonPrimitive.content
                syncDao.findOutboxItem(owner, type, id) == null
            }
            if (remoteToApply.isNotEmpty()) applyDeltaBatch(owner, remoteToApply, versions)
            val pending = syncDao.pendingCountForOwner(owner)
            val now = if (pending == 0 && !pullIncomplete) System.currentTimeMillis() else before.lastSyncedAtMs
            syncDao.putState(SyncStateEntity(owner, cursor, now, true, json.encodeToString(versions)))
            pending
        }
        if (remote.isNotEmpty()) refreshWidgetsAfterSync()
        if (pullIncomplete) {
            return CloudApiResult.Error("Часть облачных изменений загружена. Повторите синхронизацию.", 409, "sync_pending")
        }
        if (remaining > 0) {
            // A new edit normally queued a background run already. For a very large stable queue
            // leave a visible pending state and let the next normal retry continue from the checkpoint.
            return CloudApiResult.Error("Часть изменений осталась в очереди. Повторите синхронизацию.", 409, "sync_pending")
        }
        publishSyncState(owner, totalConflicts)
        return CloudApiResult.Success(Unit)
    }

    private suspend fun publishSyncState(owner: String, conflicts: Int = 0, message: String? = null) {
        val state = syncDao.state(owner)
        val pending = syncDao.pendingCountForOwner(owner)
        val lastSynced = state?.lastSyncedAtMs ?: 0
        _status.value = _status.value.copy(
            phase = if (pending == 0 && lastSynced > 0) SyncPhase.SYNCED else SyncPhase.IDLE,
            lastSyncedAtMs = lastSynced,
            pendingCount = pending,
            lastConflictsCount = conflicts,
            migrationPrompt = if (state?.localDataMigrated == true) null else _status.value.migrationPrompt,
            lastMessage = message ?: if (pending > 0) null else if (conflicts > 0) {
                "Синхронизировано · разрешено конфликтов: $conflicts"
            } else "Все данные синхронизированы"
        )
    }

    private fun refreshWidgetsAfterSync() {
        scope.launch {
            try {
                withTimeoutOrNull(15_000L) { backgroundUpdates.refresh(widgetsOnly = false, force = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("CloudSync", "Widget refresh failed: ${failure.javaClass.simpleName}")
            }
        }
    }

    private fun SchoolData.hasSchoolData(): Boolean =
        subjects.isNotEmpty() || lessons.isNotEmpty() || grades.isNotEmpty() || homework.isNotEmpty() ||
            overrides.isNotEmpty() || years.isNotEmpty() || periods.isNotEmpty() || holidays.isNotEmpty() || gradeTypes.toSet() != standardTypes.toSet()

    /**
     * Restores all normalized entities (schedule, grades, homework, settings, widgets, AI chats)
     * from server snapshot. Used on new-device login, reinstall, or explicit widget/data restore.
     */
    suspend fun cloudCounts(): CloudApiResult<Map<String, Int>> =
        when (val result = sessionManager.authorizedJsonRequest("GET", "/v1/sync/state")) {
            is CloudApiResult.Error -> result
            is CloudApiResult.Success -> {
                val counts = result.data["counts"] as? JsonObject ?: buildJsonObject {}
                CloudApiResult.Success(counts.mapValues { (_, value) -> value.jsonPrimitive.intOrNull ?: 0 })
            }
        }

    suspend fun restoreFromCloudSnapshot(replaceLocal: Boolean): CloudApiResult<Unit> =
        runOperation(manual = false, message = "Восстановление данных из облака…") { owner ->
            restoreCloudSnapshot(owner, replaceLocal, category = null)
        }

    suspend fun restoreCloudCategory(category: CloudSyncCategory): CloudApiResult<Unit> =
        runOperation(manual = false, message = "Восстановление данных из облака…") { owner ->
            restoreCloudSnapshot(owner, replaceLocal = false, category)
        }

    private suspend fun restoreCloudSnapshot(
        owner: String,
        replaceLocal: Boolean,
        category: CloudSyncCategory?,
        finish: Boolean = true
    ): CloudApiResult<Unit> {
        val before = syncDao.state(owner)
        if (category != null && syncDao.pendingCountForOwner(owner) > 0) {
            return CloudApiResult.Error("Сначала синхронизируйте локальные изменения, затем повторите восстановление.", 409)
        }
        val payload = when (val result = sessionManager.authorizedJsonRequest("GET", "/v1/sync/snapshot")) {
            is CloudApiResult.Error -> return result
            is CloudApiResult.Success -> result.data
        }
        checkOwner(owner)
        val latestSeq = (payload["latestSeq"] as? JsonPrimitive)?.longOrNull ?: return invalidResponse()
        val snap = if (category == null) payload else JsonObject(payload.filterKeys { it in category.snapshotFields })
        val hasCloudSchoolData = setOf("subjects", "schedules", "lessons", "grades", "homework")
            .any { (snap[it] as? JsonArray)?.isNotEmpty() == true }
        val replaceSchool = replaceLocal && hasCloudSchoolData
        val versions = loadVersions(owner).toMutableMap()

        val restored = db.withTransaction {
            val local = repository.snapshot()
            if (replaceLocal && !hasCloudSchoolData && local.hasSchoolData()) return@withTransaction false
            val baseData = if (replaceSchool) SchoolData() else local
            val subjectsMap = baseData.subjects.associateBy { it.id }.toMutableMap()
            val overridesMap = baseData.overrides.associateBy { it.id }.toMutableMap()
            val yearsMap = baseData.years.associateBy { it.id }.toMutableMap()
            val periodsMap = baseData.periods.associateBy { it.id }.toMutableMap()
            val holidaysMap = baseData.holidays.associateBy { it.id }.toMutableMap()
            val gradeTypesMap = baseData.gradeTypes.associateBy { it.id }.toMutableMap()
            val lessonsMap = baseData.lessons.associateBy { it.id }.toMutableMap()
            val gradesMap = baseData.grades.associateBy { it.id }.toMutableMap()
            val hwMap = baseData.homework.associateBy { it.id }.toMutableMap()
            var nextConfig = baseData.config

            snap["userSettings"]?.takeIf { it !is JsonNull }?.jsonObject?.let { us ->
                nextConfig = applyUserSettingsJson(nextConfig, us)
                versions["user_settings:default"] = us["version"]?.jsonPrimitive?.intOrNull ?: 1
                applyAiSettingsFromUserSettings(us)
            }
            snap["subjects"]?.jsonArray?.forEach { el ->
                val o = el.jsonObject
                val entity = jsonToSubject(o)
                val importSubject = category == null || category == CloudSyncCategory.SCHEDULE || entity.id !in subjectsMap
                if (importSubject) {
                    subjectsMap[entity.id] = entity
                    versions["subject:${entity.id}"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
                }
            }
            snap["schedules"]?.jsonArray?.forEach { el ->
                val o = el.jsonObject
                val cid = o["clientId"]?.jsonPrimitive?.content.orEmpty()
                versions["schedule:$cid"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
                applyScheduleJson(o, overridesMap, yearsMap, periodsMap, holidaysMap, gradeTypesMap)
            }
            snap["lessons"]?.jsonArray?.forEach { el ->
                val o = el.jsonObject
                val entity = jsonToLesson(o)
                lessonsMap[entity.id] = entity
                versions["lesson:${entity.id}"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
            }
            snap["breaks"]?.jsonArray?.forEach { el ->
                val o = el.jsonObject
                val lid = o["lessonClientId"]?.jsonPrimitive?.content.orEmpty()
                val bs = o["startMinute"]?.jsonPrimitive?.intOrNull
                val be = o["endMinute"]?.jsonPrimitive?.intOrNull
                lessonsMap[lid]?.let { l -> lessonsMap[lid] = l.copy(breakStartMinute = bs, breakEndMinute = be) }
                val cid = o["clientId"]?.jsonPrimitive?.content.orEmpty()
                versions["break:$cid"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
            }
            val cachedGrades = local.grades.associateBy { it.id }
            (snap["grades"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val parsed = jsonToGrade(o) ?: return@forEach
                val entity = parsed.withCachedGradeDetails(cachedGrades[parsed.id])
                if (entity.subjectId in subjectsMap) {
                    gradesMap[entity.id] = entity
                }
                versions["grade:${entity.id}"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
            }
            snap["homework"]?.jsonArray?.forEach { el ->
                val o = el.jsonObject
                val entity = jsonToHomework(o)
                if (entity.subjectId in subjectsMap) {
                    hwMap[entity.id] = entity
                }
                versions["homework:${entity.id}"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
            }

            if (replaceSchool) {
                val knownTypeIds = gradeTypesMap.values.toList().ifEmpty { standardTypes }.mapTo(hashSetOf()) { it.id }
                local.grades.filter { it.textValue != null && it.subjectId in subjectsMap }.forEach { cached ->
                    gradesMap.putIfAbsent(cached.id, cached.copy(
                        lessonId = cached.lessonId?.takeIf { it in lessonsMap },
                        typeId = cached.typeId.takeIf { it in knownTypeIds } ?: "answer"
                    ))
                }
            }

            val restoredData = SchoolData(
                subjects = subjectsMap.values.toList(),
                overrides = overridesMap.values.toList(),
                lessons = lessonsMap.values.filter { it.subjectId in subjectsMap },
                gradeTypes = gradeTypesMap.values.toList().ifEmpty { standardTypes },
                grades = gradesMap.values.filter { it.subjectId in subjectsMap },
                years = yearsMap.values.toList(),
                periods = periodsMap.values.toList(),
                holidays = holidaysMap.values.toList(),
                homework = hwMap.values.filter { it.subjectId in subjectsMap },
                config = nextConfig
            )
            repository.restoreFromCloud(restoredData)

            // Restore widgets (ALL customization settings: themes, Liquid Glass, glow, scale, colors, opacity)
            val widgetArray = snap["widgetConfigs"]?.jsonArray.orEmpty()
            if (widgetArray.isNotEmpty()) {
                widgetPreferences.edit { current ->
                    var lib = if (replaceLocal) WidgetLibrary(legacyRead = true) else current
                    widgetArray.forEach { el ->
                        val o = el.jsonObject
                        val cid = o["clientId"]?.jsonPrimitive?.content.orEmpty()
                        versions["widget_config:$cid"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
                        lib = applyWidgetConfigJson(lib, o)
                    }
                    lib
                }
            }

            // Restore synced AI chats & messages strictly under current ownerKey
            if (replaceSchool && (snap["chats"] as? JsonArray)?.isNotEmpty() == true) {
                aiDao.clearSessionsForOwner(owner)
            }
            val validChatIds = mutableSetOf<String>()
            snap["chats"]?.jsonArray?.forEach { el ->
                val o = el.jsonObject
                val session = jsonToChat(o, owner)
                aiDao.putSession(session)
                validChatIds += session.id
                versions["chat:${session.id}"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
            }
            snap["messages"]?.jsonArray?.forEach { el ->
                val o = el.jsonObject
                val msg = jsonToMessage(o)
                if (msg.sessionId in validChatIds || aiDao.session(msg.sessionId) != null) {
                    aiDao.putMessage(msg)
                }
                versions["message:${msg.id}"] = o["version"]?.jsonPrimitive?.intOrNull ?: 1
            }
            val previous = before ?: SyncStateEntity(ownerKey = owner)
            val next = if (category == null) {
                previous.copy(
                    lastServerSeq = latestSeq,
                    lastSyncedAtMs = if (finish && syncDao.pendingCountForOwner(owner) == 0) System.currentTimeMillis()
                    else previous.lastSyncedAtMs,
                    localDataMigrated = finish || previous.localDataMigrated,
                    entityVersionsJson = json.encodeToString(versions)
                )
            } else {
                previous.copy(entityVersionsJson = json.encodeToString(versions))
            }
            syncDao.putState(next)
            true
        }
        if (!restored) {
            return CloudApiResult.Error("В облаке пока нет расписания и оценок. Локальные данные сохранены.", 409, "empty_cloud")
        }
        if (finish) {
            refreshWidgetsAfterSync()
            publishSyncState(owner, message = category?.let { "Данные восстановлены · ${it.title}" }
                ?: "Данные и виджеты восстановлены из облака")
        }
        return CloudApiResult.Success(Unit)
    }

    // ======================== HELPERS ========================

    private suspend fun stageFullLocalToOutbox(owner: String) {
        enqueueSchoolDataDiff(SchoolData(gradeTypes = emptyList()), repository.snapshot(), flush = false)
        enqueueWidgetLibraryDiff(WidgetLibrary(), widgetPreferences.snapshot(), flush = false)

        val prefs = aiPreferences.snapshot()
        for (session in aiDao.sessionsForOwner("local")) {
            val migrated = session.copy(ownerKey = owner)
            aiDao.putSession(migrated)
            if (!session.mode.equals(AiMode.LOCAL.name, ignoreCase = true) || prefs.cloudSyncLocalChatsConsent) {
                enqueueCloudChatUpsert(migrated, flush = false)
                for (message in aiDao.messages(migrated.id)) {
                    enqueueCloudMessageUpsert(migrated, message, flush = false)
                }
            }
        }
    }

    private suspend fun applyConflictResolutions(
        owner: String,
        conflicts: JsonArray,
        versions: MutableMap<String, Int>
    ) {
        val syntheticDeltas = conflicts.map { el ->
            val o = el.jsonObject
            buildJsonObject {
                put("entityType", o["entityType"]?.jsonPrimitive?.content.orEmpty())
                put("entityClientId", o["entityClientId"]?.jsonPrimitive?.content.orEmpty())
                put("operation", if (o["serverDeleted"]?.jsonPrimitive?.booleanOrNull == true) "DELETE" else "UPSERT")
                put("version", o["serverVersion"]?.jsonPrimitive?.intOrNull ?: 1)
                put("payload", o["serverPayload"] ?: buildJsonObject {})
            }
        }
        applyDeltaBatch(owner, syntheticDeltas, versions)
    }

    private suspend fun applyDeltaBatch(
        owner: String,
        deltas: List<JsonElement>,
        versions: MutableMap<String, Int>
    ) {
        val current = repository.snapshot()
        val subjectsMap = current.subjects.associateBy { it.id }.toMutableMap()
        val overridesMap = current.overrides.associateBy { it.id }.toMutableMap()
        val yearsMap = current.years.associateBy { it.id }.toMutableMap()
        val periodsMap = current.periods.associateBy { it.id }.toMutableMap()
        val holidaysMap = current.holidays.associateBy { it.id }.toMutableMap()
        val gradeTypesMap = current.gradeTypes.associateBy { it.id }.toMutableMap()
        val lessonsMap = current.lessons.associateBy { it.id }.toMutableMap()
        val gradesMap = current.grades.associateBy { it.id }.toMutableMap()
        val hwMap = current.homework.associateBy { it.id }.toMutableMap()
        var nextConfig = current.config
        var schoolDirty = false
        val widgetDeltas = mutableListOf<Pair<String, JsonObject?>>()

        for (el in deltas) {
            val d = el.jsonObject
            val type = d["entityType"]?.jsonPrimitive?.content.orEmpty()
            val cid = d["entityClientId"]?.jsonPrimitive?.content.orEmpty()
            val op = d["operation"]?.jsonPrimitive?.content.orEmpty()
            val ver = d["version"]?.jsonPrimitive?.intOrNull ?: 1
            val payload = d["payload"]?.jsonObject ?: buildJsonObject {}
            versions["$type:$cid"] = ver

            when (type) {
                "user_settings" -> if (op == "UPSERT") {
                    nextConfig = applyUserSettingsJson(nextConfig, payload)
                    applyAiSettingsFromUserSettings(payload)
                    schoolDirty = true
                }
                "subject" -> {
                    if (op == "DELETE") subjectsMap.remove(cid) else subjectsMap[cid] = jsonToSubject(payload, cid)
                    schoolDirty = true
                }
                "schedule" -> {
                    if (op == "DELETE") {
                        when {
                            cid.startsWith("ovr:") -> overridesMap.remove(cid.removePrefix("ovr:"))
                            cid.startsWith("yr:") -> yearsMap.remove(cid.removePrefix("yr:"))
                            cid.startsWith("per:") -> periodsMap.remove(cid.removePrefix("per:"))
                            cid.startsWith("hol:") -> holidaysMap.remove(cid.removePrefix("hol:"))
                            cid.startsWith("gt:") -> gradeTypesMap.remove(cid.removePrefix("gt:"))
                        }
                    } else {
                        applyScheduleJson(payload, overridesMap, yearsMap, periodsMap, holidaysMap, gradeTypesMap, cid)
                    }
                    schoolDirty = true
                }
                "lesson" -> {
                    if (op == "DELETE") lessonsMap.remove(cid) else lessonsMap[cid] = jsonToLesson(payload, cid)
                    schoolDirty = true
                }
                "break" -> {
                    val lid = payload["lessonClientId"]?.jsonPrimitive?.content ?: cid.removePrefix("brk:")
                    lessonsMap[lid]?.let { l ->
                        lessonsMap[lid] = if (op == "DELETE") {
                            l.copy(breakStartMinute = null, breakEndMinute = null)
                        } else {
                            l.copy(
                                breakStartMinute = payload["startMinute"]?.jsonPrimitive?.intOrNull,
                                breakEndMinute = payload["endMinute"]?.jsonPrimitive?.intOrNull
                            )
                        }
                        schoolDirty = true
                    }
                }
                "grade" -> {
                    if (op == "DELETE") {
                        gradesMap.remove(cid)
                        schoolDirty = true
                    } else {
                        jsonToGrade(payload, cid)?.let {
                            gradesMap[cid] = it.withCachedGradeDetails(gradesMap[cid])
                            schoolDirty = true
                        }
                    }
                }
                "homework" -> {
                    if (op == "DELETE") hwMap.remove(cid) else hwMap[cid] = jsonToHomework(payload, cid)
                    schoolDirty = true
                }
                "widget_config" -> {
                    widgetDeltas += cid to (if (op == "DELETE") null else payload)
                }
                "chat" -> {
                    if (op == "DELETE") aiDao.deleteSessionForOwner(cid, owner)
                    else aiDao.putSession(jsonToChat(payload, owner, cid))
                }
                "message" -> {
                    if (op == "DELETE") aiDao.deleteMessageForOwner(cid, owner)
                    else {
                        val msg = jsonToMessage(payload, cid)
                        val parent = aiDao.session(msg.sessionId)
                        if (parent != null && parent.ownerKey == owner) aiDao.putMessage(msg)
                    }
                }
            }
        }

        if (schoolDirty) {
            repository.restoreFromCloud(
                SchoolData(
                    subjects = subjectsMap.values.toList(),
                    overrides = overridesMap.values.toList(),
                    lessons = lessonsMap.values.filter { it.subjectId in subjectsMap },
                    gradeTypes = gradeTypesMap.values.toList().ifEmpty { standardTypes },
                    grades = gradesMap.values.filter { it.subjectId in subjectsMap },
                    years = yearsMap.values.toList(),
                    periods = periodsMap.values.toList(),
                    holidays = holidaysMap.values.toList(),
                    homework = hwMap.values.filter { it.subjectId in subjectsMap },
                    config = nextConfig
                )
            )
        }
        if (widgetDeltas.isNotEmpty()) {
            widgetPreferences.edit { lib ->
                var next = lib
                for ((cid, p) in widgetDeltas) {
                    next = if (p == null) deleteWidgetConfig(next, cid) else applyWidgetConfigJson(next, p, cid)
                }
                next
            }
        }
    }

    private suspend fun putOutbox(owner: String, items: List<SyncOutboxEntity>) {
        syncDao.putOutbox(items)
        val pending = syncDao.pendingCountForOwner(owner)
        if (statusOwner == owner) {
            val old = _status.value
            _status.value = old.copy(
                pendingCount = pending,
                phase = if (pending > 0 && old.phase == SyncPhase.SYNCED) SyncPhase.IDLE else old.phase
            )
        }
    }

    private fun scheduleBackgroundFlush() {
        flushRequests.trySend(Unit)
    }

    private suspend fun loadVersions(owner: String): Map<String, Int> {
        val raw = syncDao.state(owner)?.entityVersionsJson ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, Int>>(raw) }.getOrDefault(emptyMap())
    }

    private suspend fun markMigrated(owner: String, seq: Long) {
        val existing = syncDao.state(owner)
        syncDao.putState(
            (existing ?: SyncStateEntity(ownerKey = owner)).copy(
                lastServerSeq = maxOf(existing?.lastServerSeq ?: 0L, seq),
                localDataMigrated = true
            )
        )
    }

    private fun <T, K> diffEntities(
        old: List<T>,
        new: List<T>,
        key: (T) -> K,
        onUpsert: (T) -> Unit,
        onDelete: (T) -> Unit
    ) {
        val oldMap = old.associateBy(key)
        val newMap = new.associateBy(key)
        for ((k, v) in newMap) {
            if (oldMap[k] != v) onUpsert(v)
        }
        for ((k, v) in oldMap) {
            if (k !in newMap) onDelete(v)
        }
    }

    // ======================== ENTITY JSON MAPPERS ========================

    private fun subjectToJson(s: SubjectEntity) = buildJsonObject {
        put("name", s.name); put("color", s.color); put("icon", s.icon)
        s.catalogId?.let { put("catalogId", it) }
    }

    private fun jsonToSubject(o: JsonObject, fallbackId: String = ""): SubjectEntity {
        val rawColor = o["color"]?.jsonPrimitive?.intOrNull ?: 0
        val safeColor = if (rawColor in SubjectCatalog.palette.indices) rawColor else 0
        val rawIcon = o["icon"]?.jsonPrimitive?.content ?: SubjectCatalog.DEFAULT_ICON
        val safeIcon = if (rawIcon in SubjectCatalog.icons) rawIcon else SubjectCatalog.DEFAULT_ICON
        return SubjectEntity(
            id = o["clientId"]?.jsonPrimitive?.content?.ifBlank { fallbackId } ?: fallbackId,
            name = o["name"]?.jsonPrimitive?.content.orEmpty(),
            color = safeColor,
            icon = safeIcon,
            catalogId = o["catalogId"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
        )
    }

    private fun overrideToJson(o: ScheduleOverrideEntity) = buildJsonObject {
        put("kind", "OVERRIDE"); put("epochDay", o.epochDay); put("dayOff", o.dayOff)
    }

    private fun yearToJson(y: AcademicYearEntity) = buildJsonObject {
        put("kind", "YEAR"); put("epochDay", y.startDay); put("endDay", y.endDay)
    }

    private fun periodToJson(p: AcademicPeriodEntity) = buildJsonObject {
        put("kind", "PERIOD"); put("epochDay", p.startDay); put("endDay", p.endDay)
        put("name", p.name); put("parentClientId", p.yearId)
        put("meta", buildJsonObject {
            put("periodKind", p.kind.name)
            if (p.externalId.isNotBlank()) put("externalId", p.externalId)
            if (p.isCurrent) put("isCurrent", true)
            if (p.orderIndex > 0) put("orderIndex", p.orderIndex)
        })
    }

    private fun holidayToJson(h: HolidayEntity) = buildJsonObject {
        put("kind", "HOLIDAY"); put("epochDay", h.startDay); put("endDay", h.endDay)
        put("name", h.name)
        put("meta", buildJsonObject { put("holidayKind", h.kind.name) })
    }

    private fun gradeTypeToJson(g: GradeTypeEntity) = buildJsonObject {
        put("kind", "GRADE_TYPE"); put("name", g.name)
        put("meta", buildJsonObject { put("standard", g.standard) })
    }

    private fun applyScheduleJson(
        o: JsonObject,
        overrides: MutableMap<String, ScheduleOverrideEntity>,
        years: MutableMap<String, AcademicYearEntity>,
        periods: MutableMap<String, AcademicPeriodEntity>,
        holidays: MutableMap<String, HolidayEntity>,
        gradeTypes: MutableMap<String, GradeTypeEntity>,
        fallbackCid: String = ""
    ) {
        val cid = o["clientId"]?.jsonPrimitive?.content?.ifBlank { fallbackCid } ?: fallbackCid
        val kind = o["kind"]?.jsonPrimitive?.content.orEmpty()
        val meta = o["meta"]?.takeIf { it !is JsonNull }?.jsonObject
        when (kind) {
            "OVERRIDE" -> {
                val id = cid.removePrefix("ovr:")
                overrides[id] = ScheduleOverrideEntity(
                    id = id,
                    epochDay = o["epochDay"]?.jsonPrimitive?.longOrNull ?: 0L,
                    dayOff = o["dayOff"]?.jsonPrimitive?.booleanOrNull ?: false
                )
            }
            "YEAR" -> {
                val id = cid.removePrefix("yr:")
                years[id] = AcademicYearEntity(
                    id = id,
                    startDay = o["epochDay"]?.jsonPrimitive?.longOrNull ?: 0L,
                    endDay = o["endDay"]?.jsonPrimitive?.longOrNull ?: 0L
                )
            }
            "PERIOD" -> {
                val id = cid.removePrefix("per:")
                val pk = runCatching { PeriodKind.valueOf(meta?.get("periodKind")?.jsonPrimitive?.content ?: "QUARTER") }.getOrDefault(PeriodKind.QUARTER)
                periods[id] = AcademicPeriodEntity(
                    id = id,
                    yearId = o["parentClientId"]?.jsonPrimitive?.content.orEmpty(),
                    kind = pk,
                    name = o["name"]?.jsonPrimitive?.content.orEmpty(),
                    startDay = o["epochDay"]?.jsonPrimitive?.longOrNull ?: 0L,
                    endDay = o["endDay"]?.jsonPrimitive?.longOrNull ?: 0L,
                    externalId = meta?.get("externalId")?.takeIf { it !is JsonNull }?.jsonPrimitive?.content.orEmpty(),
                    isCurrent = meta?.get("isCurrent")?.takeIf { it !is JsonNull }?.jsonPrimitive?.booleanOrNull ?: false,
                    orderIndex = meta?.get("orderIndex")?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull ?: 0
                )
            }
            "HOLIDAY" -> {
                val id = cid.removePrefix("hol:")
                val hk = runCatching { HolidayKind.valueOf(meta?.get("holidayKind")?.jsonPrimitive?.content ?: "VACATION") }.getOrDefault(HolidayKind.VACATION)
                holidays[id] = HolidayEntity(
                    id = id,
                    name = o["name"]?.jsonPrimitive?.content.orEmpty(),
                    startDay = o["epochDay"]?.jsonPrimitive?.longOrNull ?: 0L,
                    endDay = o["endDay"]?.jsonPrimitive?.longOrNull ?: 0L,
                    kind = hk
                )
            }
            "GRADE_TYPE" -> {
                val id = cid.removePrefix("gt:")
                gradeTypes[id] = GradeTypeEntity(
                    id = id,
                    name = o["name"]?.jsonPrimitive?.content.orEmpty(),
                    standard = meta?.get("standard")?.jsonPrimitive?.booleanOrNull ?: false
                )
            }
        }
    }

    private fun lessonToJson(l: LessonEntity) = buildJsonObject {
        put("subjectId", l.subjectId)
        l.overrideId?.let { put("overrideId", it) }
        put("weekday", l.weekday); put("position", l.position)
        put("room", l.room); put("teacher", l.teacher); put("notes", l.notes)
        l.startMinute?.let { put("startMinute", it) }
        l.endMinute?.let { put("endMinute", it) }
        if (l.replaced) put("replaced", true)
        if (l.replacementNote.isNotBlank()) put("replacementNote", l.replacementNote)
    }

    private fun jsonToLesson(o: JsonObject, fallbackId: String = "") = LessonEntity(
        id = o["clientId"]?.jsonPrimitive?.content?.ifBlank { fallbackId } ?: fallbackId,
        subjectId = o["subjectId"]?.jsonPrimitive?.content.orEmpty(),
        weekday = o["weekday"]?.jsonPrimitive?.intOrNull ?: 1,
        position = o["position"]?.jsonPrimitive?.intOrNull ?: 1,
        room = app.schoolflow.domain.RoomFormat.sanitizeRoom(o["room"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content),
        teacher = o["teacher"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content.orEmpty(),
        notes = o["notes"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content.orEmpty(),
        startMinute = o["startMinute"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull,
        endMinute = o["endMinute"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull,
        overrideId = o["overrideId"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content,
        replaced = o["replaced"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.booleanOrNull ?: false,
        replacementNote = o["replacementNote"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content.orEmpty()
    )

    private fun breakToJson(lessonId: String, startMin: Int, endMin: Int) = buildJsonObject {
        put("lessonClientId", lessonId)
        put("startMinute", startMin)
        put("endMinute", endMin)
        put("durationMinutes", (endMin - startMin).coerceAtLeast(0))
    }

    private fun gradeToJson(g: GradeEntity) = buildJsonObject {
        put("subjectId", g.subjectId); put("value", g.value); put("weight", g.weight)
        put("typeId", g.typeId); put("epochDay", g.epochDay); put("comment", g.comment)
        g.lessonId?.let { put("lessonId", it) }
        g.periodId?.let { put("periodId", it) }
        g.textValue?.let { put("textValue", it) }
        g.workLabel?.let { put("workLabel", it) }
        g.teacherName?.let { put("teacherName", it) }
        g.lessonTopic?.let { put("lessonTopic", it) }
        put("createdAt", g.createdAt)
    }

    private fun jsonToGrade(o: JsonObject, fallbackId: String = ""): GradeEntity? {
        fun field(key: String) = o[key] as? JsonPrimitive
        val id = field("clientId")?.contentOrNull?.takeIf { it.isNotBlank() } ?: fallbackId
        val subjectId = field("subjectId")?.contentOrNull.orEmpty()
        if (id.isBlank() || subjectId.isBlank()) return null
        val text = field("textValue")?.contentOrNull?.trim()?.take(40)?.takeIf { it.isNotBlank() }
        val value = if (text != null) 0 else field("value")?.intOrNull?.takeIf { it in 1..5 } ?: return null
        val created = field("createdAt")?.longOrNull ?: System.currentTimeMillis()
        return GradeEntity(
            id = id,
            subjectId = subjectId,
            value = value,
            weight = field("weight")?.doubleOrNull?.takeIf { it.isFinite() && it > 0 } ?: 1.0,
            typeId = field("typeId")?.contentOrNull ?: "answer",
            epochDay = field("epochDay")?.longOrNull?.takeIf { it in app.schoolflow.data.schoolDateRange }
                ?: app.schoolflow.data.UNKNOWN_GRADE_EPOCH_DAY,
            comment = field("comment")?.contentOrNull.orEmpty(),
            lessonId = field("lessonId")?.contentOrNull,
            createdAt = created,
            updatedAt = maxOf(created, field("updatedAtEpochMs")?.longOrNull ?: created),
            periodId = field("periodId")?.contentOrNull,
            textValue = text,
            workLabel = field("workLabel")?.contentOrNull,
            teacherName = field("teacherName")?.contentOrNull,
            lessonTopic = field("lessonTopic")?.contentOrNull
        )
    }

    private fun GradeEntity.withCachedGradeDetails(cached: GradeEntity?): GradeEntity {
        if (cached == null || cached.subjectId != subjectId) return this
        return copy(
            workLabel = workLabel ?: cached.workLabel,
            teacherName = teacherName ?: cached.teacherName,
            lessonTopic = lessonTopic ?: cached.lessonTopic,
            comment = comment.ifBlank { cached.comment },
            periodId = periodId ?: cached.periodId?.takeIf { cached.epochDay == epochDay }
        )
    }

    private fun homeworkToJson(h: HomeworkEntity) = buildJsonObject {
        put("subjectId", h.subjectId); put("title", h.title); put("text", h.text)
        put("dueDay", h.dueDay); put("notes", h.notes)
        put("done", h.done); put("status", h.status.name); put("archived", h.archived)
        put("subtasksJson", h.subtasksJson); put("attachmentsJson", h.attachmentsJson)
        put("createdAt", h.createdAt)
    }

    private fun jsonToHomework(o: JsonObject, fallbackId: String = ""): HomeworkEntity {
        val isDone = (o["done"]?.jsonPrimitive?.booleanOrNull == true) ||
            o["status"]?.jsonPrimitive?.content == TaskStatus.DONE.name
        return HomeworkEntity(
            id = o["clientId"]?.jsonPrimitive?.content?.ifBlank { fallbackId } ?: fallbackId,
            subjectId = o["subjectId"]?.jsonPrimitive?.content.orEmpty(),
            text = o["text"]?.jsonPrimitive?.content.orEmpty(),
            dueDay = o["dueDay"]?.jsonPrimitive?.longOrNull ?: 0L,
            notes = o["notes"]?.jsonPrimitive?.content.orEmpty(),
            done = isDone,
            title = o["title"]?.jsonPrimitive?.content.orEmpty(),
            status = if (isDone) TaskStatus.DONE else TaskStatus.NOT_STARTED,
            archived = o["archived"]?.jsonPrimitive?.booleanOrNull ?: false,
            attachmentsJson = o["attachmentsJson"]?.jsonPrimitive?.content ?: "[]",
            subtasksJson = o["subtasksJson"]?.jsonPrimitive?.content ?: "[]",
            createdAt = o["createdAt"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis(),
            updatedAt = o["updatedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        )
    }

    private fun settingsToJson(c: AppConfig, ai: app.schoolflow.ai.AiSettingsState) = buildJsonObject {
        put("studyDays", buildJsonArray { c.studyDays.sorted().forEach { add(it) } })
        put("weighted", c.weighted); put("subjectMean", c.subjectMean); put("decimals", c.decimals)
        put("thresholds", buildJsonArray { c.thresholds.forEach { add(it) } })
        put("theme", c.theme.name); put("accent", c.accent); put("glass", c.glass)
        put("animations", c.animations); put("haptics", c.haptics)
        put("lessonNotice", c.lessonNotice); put("breakNotice", c.breakNotice); put("homeworkNotice", c.homeworkNotice)
        put("sessionKind", c.sessionKind.name)
        put("extraConfig", buildJsonObject {
            put("hapticIntensity", c.hapticIntensity)
            put("hapticIntensityMode", c.hapticIntensityMode)
            put("hapticType", c.hapticType)
            c.academicSystem?.let { put("academicSystem", it.name) }
        })
        put("aiSettings", buildJsonObject {
            put("useAutoMode", ai.useAutoMode)
            put("selectedCloudProfileId", ai.selectedCloudProfileId)
            put("reasoningLevel", ai.reasoningLevel.name)
            put("cloudSyncLocalChatsConsent", ai.cloudSyncLocalChatsConsent)
        })
    }

    private fun applyUserSettingsJson(base: AppConfig, o: JsonObject): AppConfig {
        val days = o["studyDays"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }?.toSet()?.takeIf { it.isNotEmpty() } ?: base.studyDays
        val thresholds = o["thresholds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.doubleOrNull }?.takeIf { it.size == 4 } ?: base.thresholds
        val extra = o["extraConfig"]?.takeIf { it !is JsonNull }?.jsonObject
        return base.copy(
            studyDays = days,
            weighted = o["weighted"]?.jsonPrimitive?.booleanOrNull ?: base.weighted,
            subjectMean = o["subjectMean"]?.jsonPrimitive?.booleanOrNull ?: base.subjectMean,
            decimals = o["decimals"]?.jsonPrimitive?.intOrNull ?: base.decimals,
            thresholds = thresholds,
            theme = runCatching { ThemeMode.valueOf(o["theme"]?.jsonPrimitive?.content ?: base.theme.name) }.getOrDefault(base.theme),
            accent = o["accent"]?.jsonPrimitive?.intOrNull ?: base.accent,
            glass = o["glass"]?.jsonPrimitive?.intOrNull ?: base.glass,
            animations = o["animations"]?.jsonPrimitive?.booleanOrNull ?: base.animations,
            haptics = o["haptics"]?.jsonPrimitive?.booleanOrNull ?: base.haptics,
            hapticIntensity = (extra?.get("hapticIntensity")?.jsonPrimitive?.intOrNull ?: base.hapticIntensity).coerceIn(0, 100),
            hapticIntensityMode = extra?.get("hapticIntensityMode")?.jsonPrimitive?.content ?: base.hapticIntensityMode,
            hapticType = extra?.get("hapticType")?.jsonPrimitive?.content ?: base.hapticType,
            lessonNotice = o["lessonNotice"]?.jsonPrimitive?.intOrNull ?: base.lessonNotice,
            breakNotice = o["breakNotice"]?.jsonPrimitive?.intOrNull ?: base.breakNotice,
            homeworkNotice = o["homeworkNotice"]?.jsonPrimitive?.booleanOrNull ?: base.homeworkNotice,
            sessionKind = runCatching { SessionKind.valueOf(o["sessionKind"]?.jsonPrimitive?.content ?: base.sessionKind.name) }.getOrDefault(base.sessionKind),
            academicSystem = extra?.get("academicSystem")?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
                ?.let { raw -> runCatching { PeriodKind.valueOf(raw) }.getOrNull() } ?: base.academicSystem
        )
    }

    private suspend fun applyAiSettingsFromUserSettings(o: JsonObject) {
        val ai = o["aiSettings"]?.takeIf { it !is JsonNull }?.jsonObject ?: return
        aiPreferences.update { curr ->
            curr.copy(
                useAutoMode = ai["useAutoMode"]?.jsonPrimitive?.booleanOrNull ?: curr.useAutoMode,
                selectedCloudProfileId = ai["selectedCloudProfileId"]?.jsonPrimitive?.content ?: curr.selectedCloudProfileId,
                reasoningLevel = runCatching { ReasoningLevel.valueOf(ai["reasoningLevel"]?.jsonPrimitive?.content ?: curr.reasoningLevel.name) }.getOrDefault(curr.reasoningLevel),
                cloudSyncLocalChatsConsent = ai["cloudSyncLocalChatsConsent"]?.jsonPrimitive?.booleanOrNull ?: curr.cloudSyncLocalChatsConsent
            )
        }
    }

    private fun applyWidgetConfigJson(lib: WidgetLibrary, o: JsonObject, fallbackCid: String = ""): WidgetLibrary {
        val cid = o["clientId"]?.jsonPrimitive?.content?.ifBlank { fallbackCid } ?: fallbackCid
        val scope = o["scope"]?.jsonPrimitive?.content.orEmpty()
        val styleRaw = o["styleJson"]?.jsonPrimitive?.content ?: return lib
        val style = runCatching { WidgetStyleFormat.style(styleRaw) }.getOrNull() ?: return lib
        return when {
            scope == "DEFAULT" || cid == "default" -> lib.copy(default = style, legacyRead = true)
            scope == "KIND" || cid.startsWith("kind:") -> {
                val kindName = o["widgetKind"]?.jsonPrimitive?.content ?: cid.removePrefix("kind:")
                val kind = runCatching { WidgetKind.valueOf(kindName) }.getOrNull() ?: return lib
                lib.kind(kind, style).copy(legacyRead = true)
            }
            scope == "THEME" || cid.startsWith("theme:") -> {
                val tid = cid.removePrefix("theme:")
                val name = o["name"]?.jsonPrimitive?.content.orEmpty().ifBlank { "Сохранённая тема" }
                val fav = o["favorite"]?.jsonPrimitive?.booleanOrNull ?: false
                val theme = SavedWidgetTheme(id = tid, name = name, style = style, favorite = fav)
                lib.copy(themes = lib.themes.filterNot { it.id == tid } + theme, legacyRead = true)
            }
            else -> lib
        }
    }

    private fun deleteWidgetConfig(lib: WidgetLibrary, cid: String): WidgetLibrary = when {
        cid == "default" -> lib.copy(default = null, legacyRead = true)
        cid.startsWith("kind:") -> {
            val kind = runCatching { WidgetKind.valueOf(cid.removePrefix("kind:")) }.getOrNull()
            if (kind != null) lib.kind(kind, null).copy(legacyRead = true) else lib
        }
        cid.startsWith("theme:") -> {
            val tid = cid.removePrefix("theme:")
            lib.copy(themes = lib.themes.filterNot { it.id == tid }, legacyRead = true)
        }
        else -> lib
    }

    private fun jsonToChat(o: JsonObject, owner: String, fallbackId: String = "") = AiSessionEntity(
        id = o["clientId"]?.jsonPrimitive?.content?.ifBlank { fallbackId } ?: fallbackId,
        title = o["title"]?.jsonPrimitive?.content ?: "Чат",
        mode = o["mode"]?.jsonPrimitive?.content ?: "CLOUD",
        modelId = o["modelId"]?.jsonPrimitive?.content ?: "auto",
        reasoningLevel = o["reasoningLevel"]?.jsonPrimitive?.content ?: "HIGH",
        taskId = o["taskId"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content,
        ownerKey = owner,
        createdAt = o["createdAt"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis(),
        updatedAt = o["updatedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
    )

    private fun jsonToMessage(o: JsonObject, fallbackId: String = "") = AiMessageEntity(
        id = o["clientId"]?.jsonPrimitive?.content?.ifBlank { fallbackId } ?: fallbackId,
        sessionId = o["sessionId"]?.jsonPrimitive?.content.orEmpty(),
        role = o["role"]?.jsonPrimitive?.content ?: "user",
        content = o["content"]?.jsonPrimitive?.content.orEmpty(),
        authorLabel = o["authorLabel"]?.jsonPrimitive?.content.orEmpty(),
        attachmentsJson = o["attachmentsJson"]?.jsonPrimitive?.content ?: "[]",
        inputTokens = o["inputTokens"]?.jsonPrimitive?.intOrNull ?: 0,
        outputTokens = o["outputTokens"]?.jsonPrimitive?.intOrNull ?: 0,
        createdAt = o["createdAt"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
    )
}
