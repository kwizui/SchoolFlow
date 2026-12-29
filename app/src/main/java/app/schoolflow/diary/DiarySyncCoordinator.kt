package app.schoolflow.diary

import android.content.ContentResolver
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import androidx.room.withTransaction
import androidx.work.*
import app.schoolflow.ai.AiPreferences
import app.schoolflow.data.*
import app.schoolflow.domain.MAX_LESSONS
import app.schoolflow.widget.BackgroundUpdates
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import app.schoolflow.domain.isActiveMesh
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

data class DiaryUiSnapshot(
    val ownerKey: String? = null,
    val accounts: List<DiaryAccountEntity> = emptyList(),
    val attendance: List<AttendanceRecordEntity> = emptyList(),
    val periodFinalGrades: List<PeriodFinalGradeEntity> = emptyList(),
    val studyMaterials: List<StudyMaterialEntity> = emptyList(),
    val syncingAccountIds: Set<String> = emptySet(),
    val lastOutcome: DiarySyncOutcome? = null,
    val lastBannerMessage: String? = null,
    val isBannerError: Boolean = false,
    val authFlowState: DiaryAuthFlowState = DiaryAuthFlowState.Idle,
    val sessionState: DiarySessionState = DiarySessionState.Initializing,
    val isRefreshingSession: Boolean = false
)

/**
 * Coordinates official OAuth callbacks, incremental transactional synchronization from any
 * [SchoolDataProvider], deduplication, offline caching, background WorkManager updates,
 * network-reconnect auto-sync, notifications, widget updates, and full personal-data deletion.
 */
@Singleton
class DiarySyncCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val db: SchoolDatabase,
    private val repository: SchoolRepository,
    private val registry: DiaryProviderRegistry,
    private val tokenStorage: DiaryTokenStorage,
    private val oauthManager: DiaryOAuthManager,
    private val aiPreferences: AiPreferences,
    private val backgroundUpdates: BackgroundUpdates,
    private val notifications: DiaryNotificationHelper
) {
    private val diaryDao = db.diary()
    private val syncMutex = Mutex()
    private val authPersistMutex = Mutex()
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        runCatching {
            android.util.Log.w("DiarySync", "Isolated background failure: ${throwable.javaClass.simpleName}")
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)

    private val inFlightSyncs = ConcurrentHashMap<String, Deferred<DiarySyncOutcome>>()
    private val recentlySyncedWeeks = ConcurrentHashMap<Pair<String, LocalDate>, Long>()
    private val lastSyncAllAtMs = AtomicLong(0L)
    private val networkWasLost = AtomicBoolean(false)
    private val networkRegistered = AtomicBoolean(false)
    @Volatile var onDiarySynced: (() -> Unit)? = null
    @Volatile var onAccountPersonalDataDeleted: (suspend (ownerKey: String, accountId: String) -> Unit)? = null

    private val _syncing = MutableStateFlow<Set<String>>(emptySet())
    private val _lastOutcome = MutableStateFlow<DiarySyncOutcome?>(null)
    private val _banner = MutableStateFlow<Pair<String?, Boolean>>(null to false)

    val authFlowState: StateFlow<DiaryAuthFlowState> = oauthManager.flowState
    val sessionState: StateFlow<DiarySessionState> = oauthManager.sessionState

    private data class DiaryMetaState(
        val syncing: Set<String>,
        val lastOutcome: DiarySyncOutcome?,
        val banner: Pair<String?, Boolean>,
        val authFlowState: DiaryAuthFlowState,
        val sessionState: DiarySessionState,
        val isRefreshingSession: Boolean
    )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val snapshot: StateFlow<DiaryUiSnapshot> = aiPreferences.settings
        .map { it.currentOwnerKey }
        .distinctUntilChanged()
        .flatMapLatest { owner ->
            combine(
                diaryDao.observeAccounts(owner),
                diaryDao.observeAttendance(owner),
                diaryDao.observePeriodFinalGrades(owner),
                diaryDao.observeStudyMaterials(owner),
                combine(
                    combine(_syncing, _lastOutcome, _banner) { s, o, b -> Triple(s, o, b) },
                    oauthManager.flowState,
                    oauthManager.sessionState,
                    oauthManager.isRefreshingSession
                ) { (s, o, b), authState, sessState, refreshing ->
                    DiaryMetaState(s, o, b, authState, sessState, refreshing)
                }
            ) { accounts, attendance, finals, materials, meta ->
                DiaryUiSnapshot(
                    ownerKey = owner,
                    accounts = accounts,
                    attendance = attendance,
                    periodFinalGrades = finals,
                    studyMaterials = materials,
                    syncingAccountIds = meta.syncing,
                    lastOutcome = meta.lastOutcome,
                    lastBannerMessage = meta.banner.first,
                    isBannerError = meta.banner.second,
                    authFlowState = meta.authFlowState,
                    sessionState = meta.sessionState,
                    isRefreshingSession = meta.isRefreshingSession
                )
            }
        }
        .catch { e ->
            runCatching {
                android.util.Log.w("DiarySync", "Diary snapshot stream error: ${e.javaClass.simpleName}")
            }
            emit(DiaryUiSnapshot())
        }
        .stateIn(scope, SharingStarted.Eagerly, DiaryUiSnapshot())

    init {
        registry.mesh.authProvider.bindRuntimeDependencies(context, tokenStorage)
        registry.all().filterIsInstance<AuthorizedMesRestProvider>().forEach { it.oauthManager = oauthManager }
        registerReconnectObserver()
    }

    fun providerDescriptors(): List<DiaryProviderDescriptor> = registry.all().map { it.descriptor }

    fun descriptorFor(id: DiaryProviderId): DiaryProviderDescriptor = registry.get(id).descriptor

    fun clearBanner() {
        _banner.value = null to false
    }

    fun markOAuthCallbackArriving() = oauthManager.markCallbackArriving()

    fun isAuthenticationInProgress(): Boolean {
        val flow = oauthManager.flowState.value
        val sess = oauthManager.sessionState.value
        return flow is DiaryAuthFlowState.Authorizing ||
            flow is DiaryAuthFlowState.ConnectingAccount ||
            flow is DiaryAuthFlowState.InitialSyncing ||
            sess is DiarySessionState.Authenticating
    }

    fun onHostActivityResumed() = oauthManager.onHostActivityResumed()

    fun cancelAuthorization() = oauthManager.cancelAuthorization()

    fun resetAuthFlowState() = oauthManager.resetState()

    /**
     * Initiates official OAuth 2.0 PKCE authorization via Chrome Custom Tabs when registered.
     * NEVER collects external passwords directly.
     */
    fun beginOfficialAuthorization(activityContext: Context, providerId: DiaryProviderId): DiaryAuthPreparation =
        oauthManager.beginAuthorization(activityContext, providerId)

    /**
     * Starts MЭШ (with dynamic client registration from MESH Expressive) or «Моя школа» OAuth 2.0 PKCE.
     */
    suspend fun beginOfficialAuthorizationAsync(
        activityContext: Context,
        providerId: DiaryProviderId,
        isCollege: Boolean = false,
        launchBrowser: Boolean = true
    ): DiaryAuthPreparation = oauthManager.beginAuthorizationAsync(
        activityContext = activityContext,
        providerId = providerId,
        isCollege = isCollege,
        launchBrowser = launchBrowser
    )

    /**
     * Completes MЭШ QR login: persists the rotated `aupd_token` + cookie jar inside Keystore,
     * resolves the verified student profile, saves the diary account, and syncs immediately.
     */
    suspend fun completeMeshQrLogin(
        rawToken: String,
        cookieJar: Map<String, String>,
        isCollege: Boolean = false
    ): DiarySyncOutcome {
        val cleanToken = DiaryTokenUtils.normalizeRawToken(rawToken)
        if (cleanToken.isBlank()) {
            val err = DiaryProviderError.Unauthorized("МЭШ не вернул токен авторизации.")
            oauthManager.emitAuthError(DiaryProviderId.MESH, err.message, retryable = true)
            _banner.value = err.message to true
            return DiarySyncOutcome(accountId = "", providerId = DiaryProviderId.MESH, error = err)
        }
        oauthManager.emitConnecting(DiaryProviderId.MESH, "Подключение школьного аккаунта и загрузка профиля…")
        val cookiesJson = if (cookieJar.isNotEmpty()) MeshCookieRefresh.jarToJson(cookieJar) else ""
        val now = System.currentTimeMillis()
        val jwtExp = DiaryTokenUtils.extractExpiryEpochMs(cleanToken) ?: (now + 3600_000L)
        val jwtRoles = DiaryTokenUtils.extractRoleIds(cleanToken)
        val resolvedRole = when {
            isCollege -> "32"
            "1" in jwtRoles -> "1"
            "2" in jwtRoles -> "2"
            else -> "1"
        }
        val initialTokens = DiaryOAuthTokens(
            providerId = DiaryProviderId.MESH,
            accessToken = cleanToken,
            expiresAtEpochMs = jwtExp,
            issuedAtEpochMs = now,
            roleId = resolvedRole,
            authCookiesJson = cookiesJson,
            isCollege = isCollege
        )
        val profile = runCatching { registry.mesh.authProvider.fetchVerifiedProfile(initialTokens) }.getOrNull()
        val enrichedTokens = if (profile != null) {
            initialTokens.copy(
                externalUserId = profile.externalStudentId.ifBlank { initialTokens.externalUserId },
                profileId = profile.profileId.ifBlank { initialTokens.profileId },
                roleId = profile.roleId.ifBlank { initialTokens.roleId }
            )
        } else {
            initialTokens
        }
        return persistAndSyncConnectedAccount(
            providerId = DiaryProviderId.MESH,
            tokens = enrichedTokens,
            profile = profile
        )
    }

    /**
     * Handles `dnevnik-mes://oauth2redirect`, `diary-po://oauth2redirect`, `schoolflow://oauth/mesh`,
     * and `schoolflow://oauth/myschool` callback redirects.
     */
    suspend fun handleOAuthRedirectUri(uri: Uri): DiarySyncOutcome? {
        return when (val result = oauthManager.completeAuthorizationRedirect(uri)) {
            is DiaryOAuthManager.RedirectExchangeOutcome.Ignored -> null
            is DiaryOAuthManager.RedirectExchangeOutcome.Failed -> {
                _banner.value = result.error.message to true
                DiarySyncOutcome(accountId = "", providerId = result.providerId, error = result.error)
                    .also { _lastOutcome.value = it }
            }
            is DiaryOAuthManager.RedirectExchangeOutcome.Exchanged -> {
                persistAndSyncConnectedAccount(
                    providerId = result.providerId,
                    tokens = result.tokens,
                    profile = result.verifiedProfile
                )
            }
        }
    }

    private suspend fun persistAndSyncConnectedAccount(
        providerId: DiaryProviderId,
        tokens: DiaryOAuthTokens,
        profile: DiaryVerifiedProfile?
    ): DiarySyncOutcome = withContext(Dispatchers.IO) {
        val account = authPersistMutex.withLock {
            val owner = currentOwnerKey()
            val extStudentId = profile?.externalStudentId?.takeIf { it.isNotBlank() }
                ?: tokens.externalUserId.ifBlank { "primary" }
            val now = System.currentTimeMillis()
            try {
                // Reconcile existing exact vs "primary" account rows inside a transaction to prevent
                // UNIQUE(ownerKey, providerId, externalStudentId) SQLiteConstraintException collisions.
                val byExact = diaryDao.findAccount(owner, providerId.wireId, extStudentId)
                val byPrimary = if (extStudentId != "primary") {
                    diaryDao.findAccount(owner, providerId.wireId, "primary")
                } else null
                val existing = byExact ?: byPrimary
                val staleDuplicateId = if (byExact != null && byPrimary != null && byPrimary.id != byExact.id) {
                    byPrimary.id
                } else null

                val displayName = profile?.displayName?.takeIf { it.isNotBlank() }
                    ?: existing?.displayName?.takeIf { it.isNotBlank() }
                    ?: providerId.displayName
                val resolvedAccount = (existing ?: DiaryAccountEntity(
                    ownerKey = owner,
                    providerId = providerId.wireId,
                    externalStudentId = extStudentId,
                    displayName = displayName,
                    className = profile?.className.orEmpty(),
                    schoolName = profile?.schoolName.orEmpty(),
                    regionLabel = registry.get(providerId).descriptor.regionLabel,
                    active = true,
                    isSyntheticDemo = false,
                    autoSyncEnabled = true,
                    createdAt = now,
                    updatedAt = now
                )).copy(
                    externalStudentId = extStudentId,
                    displayName = displayName,
                    className = profile?.className?.takeIf { it.isNotBlank() } ?: existing?.className.orEmpty(),
                    schoolName = profile?.schoolName?.takeIf { it.isNotBlank() } ?: existing?.schoolName.orEmpty(),
                    active = true,
                    lastSyncStatus = "CONNECTING",
                    lastSyncError = null,
                    updatedAt = now
                )

                // CRITICAL PERSISTENCE ORDER:
                // 1. Commit encrypted tokens to Keystore BEFORE inserting the account row into Room,
                //    so UI observers / immediate syncs triggered by Room NEVER observe a tokenless account.
                tokenStorage.saveTokensAtomic(
                    accountId = resolvedAccount.id,
                    tokens = tokens,
                    allowVersionReset = true
                )
                db.withTransaction {
                    if (staleDuplicateId != null) {
                        diaryDao.deleteAccountById(staleDuplicateId)
                    }
                    diaryDao.putAccount(resolvedAccount)
                }
                if (staleDuplicateId != null) {
                    runCatching { tokenStorage.removeTokens(staleDuplicateId) }
                }
                registry.clearHttpCaches(resolvedAccount.id)
                clearRecentWeeksForAccount(resolvedAccount.id)
                oauthManager.clearAccountTracking(resolvedAccount.id)
                oauthManager.markAuthenticated(providerId, resolvedAccount.id, resolvedAccount.displayName)
                schedulePeriodicBackgroundSyncIfNeeded()
                resolvedAccount
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                runCatching {
                    android.util.Log.e("DiarySync", "Account persistence failed: ${e.javaClass.simpleName}")
                }
                val err = DiaryProviderError.ServiceUnavailable("Не удалось сохранить данные входа. Попробуйте ещё раз.")
                oauthManager.emitAuthError(providerId, err.message, retryable = true)
                _banner.value = err.message to true
                return@withContext DiarySyncOutcome(accountId = "", providerId = providerId, error = err)
            }
        }

        oauthManager.emitInitialSyncing(providerId, account.displayName)
        val outcome = syncAccount(account.id, notifyNew = false)
        // Record launch/resume sync watermark so MainActivity.onResume() -> syncAllIfSignedIn
        // does not trigger a colliding redundant sync immediately after initial login sync.
        lastSyncAllAtMs.set(System.currentTimeMillis())
        val refreshedAccount = diaryDao.accountById(account.id) ?: account
        when {
            outcome.isSuccess -> {
                oauthManager.emitConnected(providerId, account.id, refreshedAccount.displayName, outcome)
            }
            outcome.error is DiaryProviderError.Unauthorized -> {
                oauthManager.markReauthenticationRequired(
                    providerId = providerId,
                    accountId = account.id,
                    displayName = refreshedAccount.displayName,
                    reason = outcome.error.message
                )
            }
            outcome.error != null -> {
                // AUTH-018: Initial sync transient failure MUST NOT reset or discard the freshly authenticated account!
                // Complete the auth sheet cleanly and mark session TemporarilyUnavailable so cached/retry works.
                oauthManager.emitConnected(providerId, account.id, refreshedAccount.displayName, outcome)
                oauthManager.markTemporarilyUnavailable(
                    providerId = providerId,
                    accountId = account.id,
                    displayName = refreshedAccount.displayName,
                    reason = outcome.error.message,
                    isRateLimited = outcome.error is DiaryProviderError.RateLimited,
                    isOffline = outcome.error is DiaryProviderError.NetworkUnavailable
                )
            }
        }
        outcome
    }

    /**
     * Connects & immediately syncs the explicitly marked synthetic MockProvider for testing
     * full timetable, weighted grades, homework/ЦДЗ, attendance, finals, and widgets.
     */
    suspend fun connectAndSyncSyntheticDemo(): DiarySyncOutcome {
        val owner = currentOwnerKey()
        val existing = diaryDao.findAccount(owner, DiaryProviderId.MOCK.wireId, "mock-student-10a")
        val account = (existing ?: DiaryAccountEntity(
            ownerKey = owner,
            providerId = DiaryProviderId.MOCK.wireId,
            externalStudentId = "mock-student-10a",
            displayName = "Демо-ученик (синтетический профиль)",
            className = "10 «А»",
            schoolName = "Тестовая школа № 180",
            regionLabel = "Синтетический стенд",
            active = true,
            isSyntheticDemo = true,
            autoSyncEnabled = false
        )).copy(active = true, updatedAt = System.currentTimeMillis())
        diaryDao.putAccount(account)
        return syncAccount(account.id, notifyNew = false)
    }

    /**
     * Real offline file import (JSON exported from МЭШ / «Моя школа» / School Flow or structured CSV).
     */
    suspend fun importFromFile(
        resolver: ContentResolver,
        uri: Uri,
        sourceName: String = "Импорт файла"
    ): DiarySyncOutcome {
        return when (val parsed = registry.fileImport.parseFromContentResolver(resolver, uri, sourceName)) {
            is DiaryFetchResult.Failure -> {
                _banner.value = parsed.error.message to true
                DiarySyncOutcome(accountId = "", providerId = DiaryProviderId.FILE_IMPORT, error = parsed.error)
            }
            is DiaryFetchResult.Success -> ingestExternalBundle(parsed.bundle, notifyNew = false)
        }
    }

    suspend fun importFromRawText(
        rawText: String,
        sourceName: String = "Импорт файла"
    ): DiarySyncOutcome {
        return when (val parsed = registry.fileImport.parseFromText(rawText, sourceName)) {
            is DiaryFetchResult.Failure -> {
                _banner.value = parsed.error.message to true
                DiarySyncOutcome(accountId = "", providerId = DiaryProviderId.FILE_IMPORT, error = parsed.error)
            }
            is DiaryFetchResult.Success -> ingestExternalBundle(parsed.bundle, notifyNew = false)
        }
    }

    fun trimCaches() {
        registry.clearHttpCaches()
    }

    /**
     * Synchronizes a single connected account incrementally (deduplicated via external_entity_links).
     * Concurrent calls for the same [accountId] coalesce onto the single in-flight operation so
     * parallel UI / lifecycle triggers never emit duplicate network requests.
     */
    suspend fun syncAccount(accountId: String, notifyNew: Boolean = true): DiarySyncOutcome {
        // The shared sync runs in the coordinator's own scope: cancelling one UI caller (screen closed,
        // app backgrounded) neither aborts a half-finished sync nor poisons other callers awaiting it.
        val created = scope.async(start = CoroutineStart.LAZY) { syncAccountInternal(accountId, notifyNew) }
        val running = inFlightSyncs.putIfAbsent(accountId, created)
        if (running != null) {
            created.cancel()
            return running.await()
        }
        created.invokeOnCompletion { inFlightSyncs.remove(accountId, created) }
        created.start()
        return created.await()
    }

    private val scheduleRequests = ConcurrentHashMap<Pair<String, LocalDate>, Deferred<Boolean>>()

    private fun clearRecentWeeksForAccount(accountId: String) {
        recentlySyncedWeeks.keys.removeIf { it.first == accountId }
    }

    private fun markWeeksRecentlySynced(accountId: String, from: LocalDate, to: LocalDate, nowMs: Long = System.currentTimeMillis()) {
        var weekMonday = from.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val lastMonday = to.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        var guard = 0
        while (!weekMonday.isAfter(lastMonday) && guard < 12) {
            recentlySyncedWeeks[accountId to weekMonday] = nowMs
            weekMonday = weekMonday.plusWeeks(1)
            guard++
        }
    }

    internal suspend fun syncScheduleWeek(accountId: String, monday: LocalDate, force: Boolean = false): Boolean {
        val key = accountId to monday
        val nowMs = System.currentTimeMillis()
        if (!force) {
            val recentAt = recentlySyncedWeeks[key]
            if (recentAt != null && nowMs - recentAt in 0L until RECENT_WEEK_SYNC_TTL_MS) {
                return true
            }
        }
        val created = scope.async(start = CoroutineStart.LAZY) {
            syncMutex.withLock {
                if (!force) {
                    val recentAt = recentlySyncedWeeks[key]
                    if (recentAt != null && System.currentTimeMillis() - recentAt in 0L until RECENT_WEEK_SYNC_TTL_MS) {
                        return@withLock true
                    }
                }
                val account = diaryDao.accountById(accountId) ?: return@withLock false
                val owner = currentOwnerKey()
                if (!account.active || account.ownerKey != owner || account.providerId != DiaryProviderId.MESH.wireId) {
                    return@withLock false
                }
                if (!oauthManager.sessionManager.canIssueAutoRequest("school.mos.ru", account.id)) {
                    app.schoolflow.diary.session.SessionDiagnostics.record(
                        category = app.schoolflow.diary.session.SessionDiagnosticCategory.RATE_LIMIT,
                        code = "SCHEDULE_SYNC_DEFERRED",
                        accountId = account.id,
                        emitToLogcat = false
                    )
                    return@withLock false
                }
                try {
                    val result = withTimeoutOrNull(45_000L) {
                        registry.get(DiaryProviderId.MESH).fetchBundle(account, DiaryDateRange(monday, monday.plusDays(6), scheduleOnly = true))
                    }
                    if (owner != currentOwnerKey()) return@withLock false
                    when (result) {
                        is DiaryFetchResult.Success -> {
                            oauthManager.markAuthenticated(DiaryProviderId.MESH, account.id, account.displayName)
                            applyBundleLocked(account, result.bundle, notifyNew = false, updateAccount = false)
                            if (result.bundle.homeworkWindow != null) {
                                recentlySyncedWeeks[key] = System.currentTimeMillis()
                                true
                            } else {
                                false
                            }
                        }
                        is DiaryFetchResult.Failure -> {
                            if (result.error is DiaryProviderError.Unauthorized) {
                                diaryDao.putAccount(
                                    account.copy(
                                        lastSyncStatus = STATUS_SESSION_EXPIRED,
                                        lastSyncError = result.error.message,
                                        updatedAt = System.currentTimeMillis()
                                    )
                                )
                                oauthManager.markReauthenticationRequired(
                                    providerId = DiaryProviderId.MESH,
                                    accountId = account.id,
                                    displayName = account.displayName,
                                    reason = result.error.message
                                )
                            } else {
                                oauthManager.markTemporarilyUnavailable(
                                    providerId = DiaryProviderId.MESH,
                                    accountId = account.id,
                                    displayName = account.displayName,
                                    reason = result.error.message,
                                    isRateLimited = result.error is DiaryProviderError.RateLimited,
                                    isOffline = result.error is DiaryProviderError.NetworkUnavailable
                                )
                            }
                            false
                        }
                        null -> {
                            oauthManager.markTemporarilyUnavailable(
                                providerId = DiaryProviderId.MESH,
                                accountId = account.id,
                                displayName = account.displayName,
                                reason = "Время ожидания загрузки расписания истекло.",
                                isOffline = true
                            )
                            false
                        }
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    runCatching {
                        android.util.Log.e("DiarySync", "Schedule week sync failed: ${e.javaClass.simpleName}")
                    }
                    oauthManager.markTemporarilyUnavailable(
                        providerId = DiaryProviderId.MESH,
                        accountId = account.id,
                        displayName = account.displayName,
                        reason = "Не удалось обновить расписание. Сохранённые данные доступны офлайн."
                    )
                    false
                }
            }
        }
        val running = scheduleRequests.putIfAbsent(key, created)
        if (running != null) {
            created.cancel()
            return running.await()
        }
        created.invokeOnCompletion { scheduleRequests.remove(key, created) }
        created.start()
        return created.await()
    }

    internal suspend fun loadLessonTopic(accountId: String, lessonId: String, date: LocalDate): LessonTopicResult = withContext(Dispatchers.IO) {
        val owner = currentOwnerKey()
        val account = diaryDao.accountById(accountId)?.takeIf { it.isActiveMesh(owner) }
            ?: return@withContext LessonTopicResult.Failed()
        val links = diaryDao.linksForAccount(accountId)
        val lessonLink = links.firstOrNull {
            it.ownerKey == owner && it.entityType == "lesson" && it.localEntityId == lessonId
        } ?: return@withContext LessonTopicResult.Failed()
        val source = links.filter {
            it.ownerKey == owner && it.entityType == lessonTopicSourceLink && it.localEntityId == lessonId
        }.maxByOrNull { it.updatedAt } ?: lessonLink
        val externalId = meshLessonScheduleItemId(source.externalId)
        val detail = registry.mesh.fetchLessonDetail(account, externalId)

        syncMutex.withLock {
            if (owner != currentOwnerKey() || diaryDao.accountById(accountId)?.isActiveMesh(owner) != true ||
                diaryDao.linksForAccountAndType(accountId, "lesson").none {
                    it.ownerKey == owner && it.id == lessonLink.id && it.localEntityId == lessonId
                }) return@withLock LessonTopicResult.Failed()
            val payload = detail.payload ?: return@withLock detail.topic
            val state = repository.snapshot()
            val lesson = state.lessons.firstOrNull { it.id == lessonId }
                ?: return@withLock LessonTopicResult.Failed()
            val override = state.overrides.firstOrNull { it.id == lesson.overrideId }
            val model = (payload["lesson"] as? JsonObject) ?: payload
            val publishedDate = OctoDiaryCompatibleParser.meshScheduleDate(
                model.teacherField("begin_utc").ifBlank { model.teacherField("date") }, DiaryProviderId.MESH
            ) ?: model.teacherField("date").take(10).takeIf { it.isNotBlank() }
            if (publishedDate != null && publishedDate != date.toString()) return@withLock LessonTopicResult.Failed()
            if (override?.epochDay == date.toEpochDay()) {
                val subject = state.subject(lesson.subjectId)
                val subjectExternalId = links.firstOrNull { it.entityType == "subject" && it.localEntityId == lesson.subjectId &&
                    it.ownerKey == owner }?.externalId
                val teacher = meshTeacherSelection(model)
                val topic = (detail.topic as? LessonTopicResult.Loaded)?.topic
                repository.editFromDiary { data ->
                    val nextTeacher = if (lesson.teacher.isBlank() || teacher.hasReplacement) teacher.name.ifBlank { lesson.teacher } else lesson.teacher
                    val nextLessons = data.lessons.map {
                        if (it.id != lessonId) it else it.copy(
                            notes = topic ?: it.notes,
                            teacher = nextTeacher,
                            replaced = it.replaced || teacher.hasReplacement,
                            diaryTeacherRef = teacher.reference(model.teacherField("group_id").ifBlank { null }) ?: it.diaryTeacherRef
                        )
                    }
                    // Backfill previously saved grades linked to this lesson only when they lack a teacher name.
                    val cleanTeacher = nextTeacher.trim().take(160).takeIf { it.isNotBlank() && it.any(Char::isLetter) }
                    val nextGrades = if (cleanTeacher == null) data.grades else data.grades.map { g ->
                        val missing = g.teacherName.isNullOrBlank() ||
                            g.teacherName.equals("Преподаватель не указан", ignoreCase = true) ||
                            g.teacherName.equals(app.schoolflow.domain.UNKNOWN_GRADE_TEACHER_LABEL, ignoreCase = true)
                        if (g.lessonId == lessonId && g.subjectId == lesson.subjectId && missing) {
                            g.copy(teacherName = cleanTeacher)
                        } else g
                    }
                    data.copy(lessons = nextLessons, grades = nextGrades)
                }
                val responseSubjectId = model.meshSubjectId()
                if (subject != null && subjectExternalId != null && lesson.startMinute != null && lesson.endMinute != null &&
                    (responseSubjectId == null || responseSubjectId == subjectExternalId)) {
                    val bundle = OctoDiaryCompatibleParser.meshLessonDetailBundle(payload,
                        DiaryStudentProfile(account.externalStudentId, account.displayName), meshLessonScheduleItemId(lessonLink.externalId),
                        subjectExternalId, subject.name, date, lesson.startMinute, lesson.endMinute)
                    if (bundle.homework.isNotEmpty() || bundle.materials.isNotEmpty()) {
                        applyBundleLocked(account, bundle, notifyNew = false, updateAccount = false)
                    }
                }
            }
            detail.topic
        }
    }

    private suspend fun syncAccountInternal(accountId: String, notifyNew: Boolean): DiarySyncOutcome =
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                val account = diaryDao.accountById(accountId)
                    ?: return@withLock DiarySyncOutcome(
                        accountId = accountId,
                        providerId = DiaryProviderId.MANUAL,
                        error = DiaryProviderError.InvalidFormat("Аккаунт дневника не найден.")
                    )
                val providerId = DiaryProviderId.entries.firstOrNull { it.wireId == account.providerId } ?: DiaryProviderId.MANUAL
                if (providerId == DiaryProviderId.FILE_IMPORT || providerId == DiaryProviderId.MANUAL) {
                    return@withLock DiarySyncOutcome(accountId = accountId, providerId = providerId)
                }
                if (account.ownerKey != currentOwnerKey() || !account.active) {
                    return@withLock DiarySyncOutcome(accountId, providerId,
                        error = DiaryProviderError.Unauthorized("Этот дневник не принадлежит активному профилю."))
                }
                if ((providerId == DiaryProviderId.MESH || providerId == DiaryProviderId.MY_SCHOOL) &&
                    oauthManager.sessionManager.requestCoordinator.isBackoffActive(
                        if (providerId == DiaryProviderId.MESH) "school.mos.ru" else "authedu.mosreg.ru",
                        accountId = accountId
                    )
                ) {
                    val host = if (providerId == DiaryProviderId.MESH) "school.mos.ru" else "authedu.mosreg.ru"
                    val waitSec = oauthManager.sessionManager.requestCoordinator.remainingBackoffSeconds(host, accountId = accountId).coerceAtLeast(1)
                    val msg = "МЭШ временно ограничил запросы. Автоматическое обновление приостановлено ($waitSec с)."
                    return@withLock DiarySyncOutcome(
                        accountId = accountId,
                        providerId = providerId,
                        error = DiaryProviderError.RateLimited(msg, waitSec)
                    )
                }
                _syncing.update { it + accountId }
                try {
                    val today = LocalDate.now()
                    val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    val range = DiaryDateRange(from = monday.minusWeeks(1), to = monday.plusWeeks(2),
                        includeCurriculum = providerId == DiaryProviderId.MESH || providerId == DiaryProviderId.MY_SCHOOL)
                    val res = withTimeoutOrNull(45_000L) {
                        registry.get(providerId).fetchBundle(account, range)
                    } ?: DiaryFetchResult.Failure(
                        DiaryProviderError.NetworkUnavailable("Время ожидания ответа дневника истекло. Повторите попытку.")
                    )
                    if (account.ownerKey != currentOwnerKey()) {
                        return@withLock DiarySyncOutcome(accountId, providerId,
                            error = DiaryProviderError.Unauthorized("Активный профиль изменился во время синхронизации."))
                    }
                    when (res) {
                        is DiaryFetchResult.Failure -> {
                            val isExpired = res.error is DiaryProviderError.Unauthorized
                            diaryDao.putAccount(
                                account.copy(
                                    lastSyncStatus = if (isExpired) STATUS_SESSION_EXPIRED else STATUS_ERROR,
                                    lastSyncError = res.error.message,
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                            if (isExpired) {
                                oauthManager.markReauthenticationRequired(
                                    providerId = providerId,
                                    accountId = account.id,
                                    displayName = account.displayName,
                                    reason = res.error.message
                                )
                            } else {
                                oauthManager.markTemporarilyUnavailable(
                                    providerId = providerId,
                                    accountId = account.id,
                                    displayName = account.displayName,
                                    reason = res.error.message,
                                    isRateLimited = res.error is DiaryProviderError.RateLimited,
                                    isOffline = res.error is DiaryProviderError.NetworkUnavailable
                                )
                            }
                            _banner.value = res.error.message to true
                            DiarySyncOutcome(accountId = accountId, providerId = providerId, error = res.error)
                                .also { _lastOutcome.value = it }
                        }
                        is DiaryFetchResult.Success -> {
                            oauthManager.markAuthenticated(providerId, account.id, account.displayName)
                            val enrichedBundle = if (providerId == DiaryProviderId.MESH) {
                                val attFrom = today.minusDays(30)
                                val attTo = today.plusDays(14)
                                val (attOk, plannedRows) = (registry.get(providerId) as? MeshProvider)
                                    ?.fetchPlannedAttendance(account, attFrom, attTo)
                                    ?: (false to emptyList())
                                if (attOk) {
                                    res.bundle.copy(
                                        attendance = (res.bundle.attendance + plannedRows).distinctBy { it.externalId },
                                        attendanceWindow = DiaryDateRange(attFrom, attTo)
                                    )
                                } else res.bundle
                            } else res.bundle
                            applyBundleLocked(account, enrichedBundle, notifyNew = notifyNew)
                                .also { outcome ->
                                    if (providerId == DiaryProviderId.MESH && res.bundle.homeworkWindow != null) {
                                        markWeeksRecentlySynced(account.id, range.from, range.to)
                                    }
                                    _lastOutcome.value = outcome
                                    _banner.value = buildSuccessBanner(outcome) to false
                                }
                        }
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    runCatching {
                        android.util.Log.e("DiarySync", "Sync failed for ${providerId.wireId}: ${e.javaClass.simpleName}")
                    }
                    val err = DiaryProviderError.ServiceUnavailable("Не удалось сохранить данные дневника. Повторите попытку.")
                    runCatching {
                        diaryDao.putAccount(
                            account.copy(
                                lastSyncStatus = STATUS_ERROR,
                                lastSyncError = err.message,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                    oauthManager.markTemporarilyUnavailable(
                        providerId = providerId,
                        accountId = account.id,
                        displayName = account.displayName,
                        reason = err.message
                    )
                    _banner.value = err.message to true
                    DiarySyncOutcome(accountId = accountId, providerId = providerId, error = err)
                        .also { _lastOutcome.value = it }
                } finally {
                    _syncing.update { it - accountId }
                }
            }
        }

    /**
     * Reassigns diary accounts connected under `"local"` before signing into a Skull Flow Account
     * so MЭШ / MySchool profiles and automatic syncing remain immediately active after login.
     */
    suspend fun adoptLocalAccountsForCurrentOwner() = syncMutex.withLock {
        val owner = currentOwnerKey()
        if (owner == "local") return@withLock
        val localAccounts = diaryDao.accountsForOwner("local")
        if (localAccounts.isEmpty()) return@withLock
        db.withTransaction {
            for (acc in localAccounts) {
                val existing = diaryDao.findAccount(owner, acc.providerId, acc.externalStudentId)
                if (existing == null) {
                    diaryDao.reassignAccountOwner(acc.id, owner)
                    diaryDao.reassignLinksOwner(acc.id, owner)
                    diaryDao.reassignAttendanceOwner(acc.id, owner)
                    diaryDao.reassignFinalsOwner(acc.id, owner)
                    diaryDao.reassignMaterialsOwner(acc.id, owner)
                }
            }
        }
    }

    /**
     * Restores and validates external diary sessions on app launch without losing offline cache.
     * Proactively refreshes expiring tokens and surfaces [DiaryAuthFlowState.SessionExpired]
     * only when a session is genuinely expired/revoked (never on transient offline states).
     */
    suspend fun restoreDiarySessionsOnLaunch(
        minIntervalMs: Long = 0L,
        notifyNew: Boolean = true
    ): List<DiarySyncOutcome> = withContext(Dispatchers.IO) {
        if (isAuthenticationInProgress()) return@withContext emptyList()
        if (oauthManager.lifecycleState.value is app.schoolflow.diary.session.SessionState.AccountRestricted) {
            app.schoolflow.diary.session.SessionDiagnostics.record(
                category = app.schoolflow.diary.session.SessionDiagnosticCategory.ACCOUNT_RESTRICTION,
                code = "LAUNCH_SYNC_HALTED",
                emitToLogcat = false
            )
            return@withContext emptyList()
        }
        val now = System.currentTimeMillis()
        val prevStamp = lastSyncAllAtMs.get()
        if (minIntervalMs > 0L && prevStamp > 0L && now - prevStamp < minIntervalMs) return@withContext emptyList()
        adoptLocalAccountsForCurrentOwner()
        val owner = currentOwnerKey()
        val allOwnerOAuthAccounts = diaryDao.accountsForOwner(owner).filter { acc ->
            acc.active && (acc.providerId == DiaryProviderId.MESH.wireId || acc.providerId == DiaryProviderId.MY_SCHOOL.wireId)
        }
        if (allOwnerOAuthAccounts.isEmpty()) {
            if (!isAuthenticationInProgress()) {
                oauthManager.markUnauthenticated()
            }
            return@withContext emptyList()
        }
        if (!lastSyncAllAtMs.compareAndSet(prevStamp, now)) return@withContext emptyList()
        val outcomes = mutableListOf<DiarySyncOutcome>()
        for (acc in allOwnerOAuthAccounts) {
            val pid = DiaryProviderId.entries.firstOrNull { it.wireId == acc.providerId } ?: continue
            if (registry.authProviderFor(pid)?.availability() != DiaryAuthCapability.AUTHORIZED_READY) continue
            when (val loadRes = tokenStorage.loadTokensResult(acc.id)) {
                is DiaryTokenLoadResult.StorageError -> {
                    // Transient Keystore error MUST NEVER log out the user or wipe cached data!
                    oauthManager.markTemporarilyUnavailable(
                        providerId = pid,
                        accountId = acc.id,
                        displayName = acc.displayName,
                        reason = loadRes.reason
                    )
                    outcomes += DiarySyncOutcome(
                        accountId = acc.id,
                        providerId = pid,
                        error = DiaryProviderError.ServiceUnavailable(loadRes.reason, 503)
                    )
                    continue
                }
                DiaryTokenLoadResult.Missing -> {
                    val msg = "Сессия ${pid.shortLabel} отсутствует или завершена. Войдите снова для обновления данных."
                    diaryDao.putAccount(
                        acc.copy(
                            lastSyncStatus = STATUS_SESSION_EXPIRED,
                            lastSyncError = msg,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    oauthManager.markReauthenticationRequired(pid, acc.id, acc.displayName, msg)
                    continue
                }
                is DiaryTokenLoadResult.Loaded -> {
                    val tokens = loadRes.tokens
                    if (!tokens.isExpired()) {
                        // Restore Authenticated state immediately offline before any network round-trip
                        oauthManager.markAuthenticated(pid, acc.id, acc.displayName)
                        if (acc.lastSyncStatus == STATUS_SESSION_EXPIRED) {
                            diaryDao.putAccount(
                                acc.copy(
                                    lastSyncStatus = STATUS_OK,
                                    lastSyncError = null,
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                        }
                    } else {
                        when (val refreshed = oauthManager.refreshTokensSafely(acc.id, pid, acc.displayName, force = false)) {
                            is DiaryAuthExchangeResult.Failure -> {
                                if (refreshed.error is DiaryProviderError.Unauthorized) {
                                    diaryDao.putAccount(
                                        acc.copy(
                                            lastSyncStatus = STATUS_SESSION_EXPIRED,
                                            lastSyncError = refreshed.error.message,
                                            updatedAt = System.currentTimeMillis()
                                        )
                                    )
                                }
                                outcomes += DiarySyncOutcome(accountId = acc.id, providerId = pid, error = refreshed.error)
                                continue
                            }
                            is DiaryAuthExchangeResult.Success -> Unit
                        }
                    }
                    if (acc.autoSyncEnabled && oauthManager.sessionManager.canIssueAutoRequest(
                            if (pid == DiaryProviderId.MESH) "school.mos.ru" else "authedu.mosreg.ru",
                            accountId = acc.id
                        )
                    ) {
                        outcomes += syncAccount(acc.id, notifyNew = notifyNew)
                    }
                }
            }
        }
        outcomes
    }

    /**
     * Auto-syncs all active authorized accounts (called on reconnect and WorkManager).
     */
    suspend fun syncAllAuthorizedAccounts(notifyNew: Boolean = true): List<DiarySyncOutcome> {
        val owner = currentOwnerKey()
        val active = diaryDao.activeAutoSyncAccounts().filter { it.ownerKey == owner }
        if (active.isEmpty()) return emptyList()
        return active.mapNotNull { acc ->
            val pid = DiaryProviderId.entries.firstOrNull { it.wireId == acc.providerId } ?: return@mapNotNull null
            if (pid != DiaryProviderId.MESH && pid != DiaryProviderId.MY_SCHOOL) return@mapNotNull null
            if (registry.authProviderFor(pid)?.availability() != DiaryAuthCapability.AUTHORIZED_READY) return@mapNotNull null
            if (tokenStorage.loadTokens(acc.id) == null) return@mapNotNull null
            syncAccount(acc.id, notifyNew = notifyNew)
        }
    }

    suspend fun ingestExternalBundle(
        bundle: DiarySyncBundle,
        notifyNew: Boolean = false
    ): DiarySyncOutcome = syncMutex.withLock {
        val owner = currentOwnerKey()
        val extStudent = bundle.student.externalStudentId.ifBlank { "default" }
        val existing = diaryDao.findAccount(owner, bundle.providerId.wireId, extStudent)
        val now = System.currentTimeMillis()
        val account = (existing ?: DiaryAccountEntity(
            ownerKey = owner,
            providerId = bundle.providerId.wireId,
            externalStudentId = extStudent,
            displayName = bundle.student.displayName.ifBlank { bundle.providerId.displayName },
            className = bundle.student.className,
            schoolName = bundle.student.schoolName,
            regionLabel = bundle.student.regionLabel.ifBlank { registry.get(bundle.providerId).descriptor.regionLabel },
            active = true,
            isSyntheticDemo = bundle.isSyntheticDemo,
            autoSyncEnabled = bundle.providerId == DiaryProviderId.MESH || bundle.providerId == DiaryProviderId.MY_SCHOOL,
            createdAt = now,
            updatedAt = now
        )).copy(
            displayName = bundle.student.displayName.ifBlank { existing?.displayName ?: bundle.providerId.displayName },
            className = bundle.student.className.ifBlank { existing?.className.orEmpty() },
            schoolName = bundle.student.schoolName.ifBlank { existing?.schoolName.orEmpty() },
            active = true,
            updatedAt = now
        )
        diaryDao.putAccount(account)
        applyBundleLocked(account, bundle, notifyNew = notifyNew).also { outcome ->
            _lastOutcome.value = outcome
            _banner.value = buildSuccessBanner(outcome) to false
        }
    }

    suspend fun updateAccountPreferences(
        accountId: String,
        autoSync: Boolean? = null,
        notifyGrades: Boolean? = null,
        notifyHomework: Boolean? = null
    ) {
        val current = diaryDao.accountById(accountId) ?: return
        diaryDao.putAccount(
            current.copy(
                autoSyncEnabled = autoSync ?: current.autoSyncEnabled,
                notifyGrades = notifyGrades ?: current.notifyGrades,
                notifyHomework = notifyHomework ?: current.notifyHomework,
                updatedAt = System.currentTimeMillis()
            )
        )
        schedulePeriodicBackgroundSyncIfNeeded()
    }

    /**
     * Permanently removes all imported personal diary data for [accountId] (grades, homework,
     * schedule lessons linked to this account, attendance, period final grades, study materials,
     * and Keystore OAuth tokens) while preserving user account, subscriptions, manual data, and AI chat history.
     */
    suspend fun deleteImportedPersonalData(
        accountId: String,
        removeAccount: Boolean = true
    ): Unit = syncMutex.withLock {
        val account = diaryDao.accountById(accountId) ?: return@withLock
        if (account.ownerKey != currentOwnerKey()) return@withLock
        val links = diaryDao.linksForAccount(accountId)
        val linkedGradeIds = links.filter { it.entityType == "grade" }.mapTo(mutableSetOf()) { it.localEntityId }
        val linkedHomeworkIds = links.filter { it.entityType == "homework" }.mapTo(mutableSetOf()) { it.localEntityId }
        val linkedLessonIds = links.filter { it.entityType == "lesson" }.mapTo(mutableSetOf()) { it.localEntityId }
        val linkedOverrideIds = links.filter { it.entityType == "override" }.mapTo(mutableSetOf()) { it.localEntityId }
        val linkedPeriodIds = links.filter { it.entityType == "academic_period" }.mapTo(mutableSetOf()) { it.localEntityId }
        val linkedHolidayIds = links.filter { it.entityType == "holiday" }.mapTo(mutableSetOf()) { it.localEntityId }

        if (linkedGradeIds.isNotEmpty() || linkedHomeworkIds.isNotEmpty() || linkedLessonIds.isNotEmpty() ||
            linkedOverrideIds.isNotEmpty() || linkedPeriodIds.isNotEmpty() || linkedHolidayIds.isNotEmpty()
        ) {
            repository.editFromDiary { curr ->
                val remainingOverrides = curr.overrides.filterNot { it.id in linkedOverrideIds }
                val remainingOverrideIds = remainingOverrides.mapTo(mutableSetOf()) { it.id }
                val remainingLessons = curr.lessons.filterNot {
                    it.id in linkedLessonIds || (it.overrideId != null && it.overrideId !in remainingOverrideIds)
                }
                    .groupBy { it.overrideId to it.weekday }
                    .values
                    .flatMap { group ->
                        val sorted = group.sortedBy { it.startMinute ?: (it.position * 60) }
                        sorted.mapIndexed { i, lesson ->
                            val next = sorted.getOrNull(i + 1)
                            val validBreak = next != null && lesson.breakStartMinute != null && lesson.breakEndMinute != null &&
                                lesson.endMinute != null && next.startMinute != null &&
                                lesson.breakStartMinute >= lesson.endMinute && lesson.breakEndMinute <= next.startMinute
                            lesson.copy(
                                position = i + 1,
                                breakStartMinute = if (validBreak) lesson.breakStartMinute else null,
                                breakEndMinute = if (validBreak) lesson.breakEndMinute else null
                            )
                        }
                    }
                val remainingLessonIds = remainingLessons.mapTo(mutableSetOf()) { it.id }
                val remainingPeriods = curr.periods.filterNot { it.id in linkedPeriodIds }
                val remainingPeriodIds = remainingPeriods.mapTo(mutableSetOf()) { it.id }
                val remainingGrades = curr.grades.filterNot { it.id in linkedGradeIds }.map { g ->
                    val validLesson = g.lessonId?.takeIf { it in remainingLessonIds }
                    val validPeriod = g.periodId?.takeIf { it in remainingPeriodIds }
                    if (validLesson != g.lessonId || validPeriod != g.periodId) {
                        g.copy(lessonId = validLesson, periodId = validPeriod)
                    } else g
                }
                curr.copy(
                    overrides = remainingOverrides,
                    lessons = remainingLessons,
                    grades = remainingGrades,
                    periods = remainingPeriods,
                    holidays = curr.holidays.filterNot { it.id in linkedHolidayIds },
                    homework = curr.homework.filterNot { it.id in linkedHomeworkIds }
                )
            }
        }

        db.withTransaction {
            diaryDao.clearAttendanceForAccount(accountId)
            diaryDao.clearPeriodFinalGradesForAccount(accountId)
            diaryDao.clearStudyMaterialsForAccount(accountId)
            diaryDao.clearLinksForAccount(accountId)
            if (removeAccount) {
                diaryDao.deleteAccountById(accountId)
            } else {
                diaryDao.putAccount(
                    account.copy(
                        lastSyncedAtMs = 0L,
                        lastSyncStatus = "CLEARED",
                        lastSyncError = null,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
        registry.clearHttpCaches(accountId)
        clearRecentWeeksForAccount(accountId)
        oauthManager.clearAccountTracking(accountId)
        tokenStorage.removeTokens(accountId)
        runCatching { onAccountPersonalDataDeleted?.invoke(account.ownerKey, accountId) }
        val remainingOAuth = diaryDao.accountsForOwner(account.ownerKey).any { acc ->
            acc.active && (acc.providerId == DiaryProviderId.MESH.wireId || acc.providerId == DiaryProviderId.MY_SCHOOL.wireId)
        }
        if (!remainingOAuth) {
            val restored = restoreLocalScheduleBackupIfPresent()
            if (!restored) {
                runCatching {
                    repository.editFromDiary { curr ->
                        if (curr.scheduleSource == app.schoolflow.data.ScheduleSource.LOCAL &&
                            curr.config.scheduleSource == app.schoolflow.data.ScheduleSource.LOCAL
                        ) curr else curr.copy(
                            config = curr.config.copy(scheduleSource = app.schoolflow.data.ScheduleSource.LOCAL),
                            scheduleSource = app.schoolflow.data.ScheduleSource.LOCAL
                        )
                    }
                }
            }
            oauthManager.markUnauthenticated()
            oauthManager.resetState()
        }
        schedulePeriodicBackgroundSyncIfNeeded()
        backgroundUpdates.refresh(widgetsOnly = false, force = true)
        _banner.value = "Импортированные данные аккаунта «${account.displayName}» удалены." to false
    }

    fun schedulePeriodicBackgroundSyncIfNeeded() {
        scope.launch {
            runCatching {
                val activeAuthorized = diaryDao.activeAutoSyncAccounts().any { acc ->
                    val pid = DiaryProviderId.entries.firstOrNull { it.wireId == acc.providerId }
                    (pid == DiaryProviderId.MESH || pid == DiaryProviderId.MY_SCHOOL) &&
                        registry.authProviderFor(pid)?.availability() == DiaryAuthCapability.AUTHORIZED_READY &&
                        tokenStorage.loadTokens(acc.id) != null
                }
                val wm = WorkManager.getInstance(context)
                if (activeAuthorized) {
                    val constraints = Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build()
                    val work = PeriodicWorkRequestBuilder<DiaryBackgroundSyncWorker>(60, TimeUnit.MINUTES)
                        .setInitialDelay(60, TimeUnit.MINUTES)
                        .setConstraints(constraints)
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                        .build()
                    wm.enqueueUniquePeriodicWork(
                        WORK_NAME,
                        ExistingPeriodicWorkPolicy.KEEP,
                        work
                    )
                } else {
                    wm.cancelUniqueWork(WORK_NAME)
                }
            }
        }
    }

    private fun registerReconnectObserver() {
        if (!networkRegistered.compareAndSet(false, true)) return
        val registered = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    networkWasLost.set(true)
                }

                override fun onAvailable(network: Network) {
                    // Android invokes onAvailable immediately on callback registration when online;
                    // only trigger reconnect sync after an actual loss of connectivity.
                    if (!networkWasLost.compareAndSet(true, false)) return
                    scope.launch {
                        runCatching {
                            restoreDiarySessionsOnLaunch(
                                minIntervalMs = app.schoolflow.sync.CacheFreshnessPolicy.FREQUENT_RECONNECT_TTL_MS,
                                notifyNew = true
                            )
                        }
                    }
                }
            })
            true
        }.getOrDefault(false)
        if (!registered) networkRegistered.set(false)
    }

    private val homeworkAttachmentCache by lazy { MeshHomeworkAttachmentCache(context.cacheDir) }

    internal suspend fun loadHomeworkAttachment(id: String): CachedMeshAttachment = withContext(Dispatchers.IO) {
        val owner = currentOwnerKey()
        val material = diaryDao.studyMaterialById(id)
            ?.takeIf { it.ownerKey == owner && it.materialType == StudyMaterialType.ATTACHMENT.name }
            ?: throw java.io.IOException("Вложение недоступно")
        val account = diaryDao.accountById(material.accountId)?.takeIf { it.isActiveMesh(owner) }
            ?: throw java.io.IOException("Вход в МЭШ необходим")
        val targetType = if (material.homeworkId != null) "homework" else "lesson"
        val targetId = material.homeworkId ?: material.lessonId
        if (targetId == null || diaryDao.linksForAccountAndType(account.id, targetType).none {
                it.ownerKey == owner && it.localEntityId == targetId
            }) throw java.io.IOException("Вложение недоступно")
        val result = registry.mesh.loadHomeworkAttachment(homeworkAttachmentCache, account, material)
        if (owner != currentOwnerKey() || diaryDao.accountById(account.id)?.isActiveMesh(owner) != true) {
            throw java.io.IOException("Вложение недоступно")
        }
        result
    }

    private suspend fun currentOwnerKey(): String = aiPreferences.snapshot().currentOwnerKey

    private suspend fun applyBundleLocked(
        account: DiaryAccountEntity,
        bundle: DiarySyncBundle,
        notifyNew: Boolean,
        updateAccount: Boolean = true
    ): DiarySyncOutcome {
        val now = System.currentTimeMillis()
        val freshAccount = diaryDao.accountById(account.id) ?: account
        val existingLinks = diaryDao.linksForAccount(freshAccount.id)
        val existingAttendance = diaryDao.attendanceForAccount(freshAccount.id)
        val existingFinals = diaryDao.periodFinalGradesForAccount(freshAccount.id)
        val existingMaterials = diaryDao.studyMaterialsForAccount(freshAccount.id)

        val isBaselineSync = freshAccount.lastSyncedAtMs <= 0L ||
            freshAccount.lastSyncStatus == "NEVER" ||
            freshAccount.lastSyncStatus == "CLEARED" ||
            existingLinks.none { it.entityType == "grade" || it.entityType == "homework" }

        lateinit var merged: DiaryMergeResult
        // Single atomic transaction across SchoolData + diary links/tables prevents orphaned rows if interrupted.
        db.withTransaction {
            repository.editFromDiary { curr ->
                // Preserve manual LOCAL schedule once before the first full transition to MЭШ.
                val fullMeshTransition = bundle.providerId == DiaryProviderId.MESH &&
                    bundle.scheduleWindow == null &&
                    bundle.lessons.any { it.weekday in 1..7 } &&
                    curr.scheduleSource == app.schoolflow.data.ScheduleSource.LOCAL &&
                    curr.lessons.any { it.overrideId == null }
                if (fullMeshTransition) {
                    saveLocalScheduleBackupOnce(curr)
                }
                merged = DiaryBundleMerger.merge(
                    account = freshAccount,
                    bundle = bundle,
                    current = curr,
                    initialLinks = existingLinks,
                    existingAttendanceRows = existingAttendance,
                    existingFinalRows = existingFinals,
                    existingMaterialRows = existingMaterials,
                    now = now
                )
                merged.nextData
            }
            if (merged.removedLinks.isNotEmpty()) {
                merged.removedLinks.map { it.id }.chunked(400).forEach { diaryDao.deleteLinksByIds(it) }
            }
            if (merged.removedAttendanceIds.isNotEmpty()) {
                merged.removedAttendanceIds.chunked(400).forEach { diaryDao.deleteAttendanceByIds(it) }
            }
            if (merged.links.isNotEmpty()) diaryDao.putLinks(merged.links)
            if (merged.attendance.isNotEmpty()) diaryDao.putAttendance(merged.attendance)
            if (merged.periodFinalGrades.isNotEmpty()) diaryDao.putPeriodFinalGrades(merged.periodFinalGrades)
            if (merged.studyMaterials.isNotEmpty()) diaryDao.putStudyMaterials(merged.studyMaterials)
            bundle.homeworkWindow?.let { window ->
                val covered = existingLinks.filter { it.entityType == "homework_day" }.associateBy { it.externalId }
                val days = (window.from.toEpochDay()..window.to.toEpochDay()).map { it.toString() }
                diaryDao.putLinks(days.map { day ->
                    covered[day]?.copy(updatedAt = now) ?: ExternalEntityLinkEntity(
                        accountId = freshAccount.id, ownerKey = freshAccount.ownerKey,
                        providerId = freshAccount.providerId, entityType = "homework_day",
                        externalId = day, localEntityId = day, contentHash = "complete", updatedAt = now
                    )
                })
            }
            if (updateAccount) diaryDao.putAccount(
                freshAccount.copy(
                    displayName = bundle.student.displayName.ifBlank { freshAccount.displayName },
                    className = bundle.student.className.ifBlank { freshAccount.className },
                    schoolName = bundle.student.schoolName.ifBlank { freshAccount.schoolName },
                    lastSyncedAtMs = now,
                    lastSyncStatus = STATUS_OK,
                    lastSyncError = null,
                    updatedAt = now
                )
            )
        }

        // 6. Automatically refresh all School Flow Android widgets & reminders!
        runCatching { backgroundUpdates.refresh(widgetsOnly = false, force = true) }
        runCatching { onDiarySynced?.invoke() }

        // 7. Notify user only for genuinely new, unrecorded, recent events (never during baseline/initial sync).
        val gradeEntries = merged.outcome.newGradeEntries
        val hwEntries = merged.outcome.newHomeworkEntries
        if (gradeEntries.isNotEmpty() || hwEntries.isNotEmpty()) {
            val owner = freshAccount.ownerKey
            val gradeKeys = gradeEntries.map { it.first }
            val hwKeys = hwEntries.map { it.first }
            val seenGrades = if (gradeKeys.isNotEmpty()) {
                gradeKeys.chunked(400).flatMap { diaryDao.existingNotifiedKeys(owner, "diary_grade", it) }.toSet()
            } else emptySet()
            val seenHw = if (hwKeys.isNotEmpty()) {
                hwKeys.chunked(400).flatMap { diaryDao.existingNotifiedKeys(owner, "diary_hw", it) }.toSet()
            } else emptySet()

            val freshGrades = gradeEntries.filterNot { it.first in seenGrades }
            val freshHw = hwEntries.filterNot { it.first in seenHw }

            // Always seed the durable notification ledger even when notifyNew == false or during baseline sync
            // so future re-syncs / cloud restores never burst old historical items.
            val ledgerRows = buildList {
                freshGrades.forEach { (k, _) ->
                    add(app.schoolflow.data.NotificationLedgerEntity(owner, "diary_grade", k, now))
                }
                freshHw.forEach { (k, _) ->
                    add(app.schoolflow.data.NotificationLedgerEntity(owner, "diary_hw", k, now))
                }
            }
            if (ledgerRows.isNotEmpty()) {
                ledgerRows.chunked(400).forEach { diaryDao.recordNotifications(it) }
                diaryDao.pruneNotifications(owner, "diary_grade", now - 120L * 86_400_000L)
                diaryDao.pruneNotifications(owner, "diary_hw", now - 120L * 86_400_000L)
            }

            val shouldNotify = notifyNew && !isBaselineSync &&
                (freshGrades.isNotEmpty() || freshHw.isNotEmpty())
            if (shouldNotify) {
                val providerLabel = DiaryProviderId.entries.firstOrNull { it.wireId == freshAccount.providerId }?.shortLabel ?: "Дневник"
                runCatching {
                    notifications.notifyNewItems(
                        providerLabel = providerLabel,
                        newGrades = freshGrades.map { it.second },
                        newHomework = freshHw.map { it.second },
                        allowGrades = freshAccount.notifyGrades,
                        allowHomework = freshAccount.notifyHomework
                    )
                }
            }
        }

        return merged.outcome
    }

    private fun localScheduleBackupFile(): java.io.File =
        java.io.File(context.filesDir, "local_schedule_backup.json")

    @kotlinx.serialization.Serializable
    private data class LocalScheduleBackup(
        val subjects: List<app.schoolflow.data.SubjectEntity> = emptyList(),
        val overrides: List<app.schoolflow.data.ScheduleOverrideEntity> = emptyList(),
        val lessons: List<app.schoolflow.data.LessonEntity> = emptyList(),
        val studyDays: Set<Int> = setOf(1, 2, 3, 4, 5)
    )

    private fun saveLocalScheduleBackupOnce(current: app.schoolflow.data.SchoolData) {
        val file = localScheduleBackupFile()
        if (file.isFile) return
        val localLessons = current.lessons
        if (localLessons.isEmpty()) return
        runCatching {
            val payload = LocalScheduleBackup(
                subjects = current.subjects,
                overrides = current.overrides,
                lessons = localLessons,
                studyDays = current.config.studyDays
            )
            val tmp = java.io.File(context.filesDir, "local_schedule_backup.json.tmp")
            tmp.writeText(
                kotlinx.serialization.json.Json.encodeToString(LocalScheduleBackup.serializer(), payload),
                Charsets.UTF_8
            )
            if (!tmp.renameTo(file)) tmp.delete()
        }
    }

    private val backupJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    private suspend fun restoreLocalScheduleBackupIfPresent(): Boolean {
        val file = localScheduleBackupFile()
        if (!file.isFile) return false
        val backup = runCatching {
            backupJson
                .decodeFromString(LocalScheduleBackup.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return false
        return runCatching {
            repository.editFromDiary { curr ->
                val existingSubjIds = curr.subjects.mapTo(mutableSetOf()) { it.id }
                val restoredSubjects = curr.subjects + backup.subjects.filterNot { it.id in existingSubjIds }
                curr.copy(
                    subjects = restoredSubjects,
                    overrides = backup.overrides,
                    lessons = backup.lessons,
                    config = curr.config.copy(
                        studyDays = backup.studyDays.ifEmpty { setOf(1, 2, 3, 4, 5) },
                        scheduleSource = app.schoolflow.data.ScheduleSource.LOCAL
                    ),
                    scheduleSource = app.schoolflow.data.ScheduleSource.LOCAL
                )
            }
            file.delete()
            true
        }.getOrDefault(false)
    }

    private fun buildSuccessBanner(@Suppress("UNUSED_PARAMETER") o: DiarySyncOutcome): String =
        "Синхронизация выполнена успешно."

    private fun sha256(raw: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    internal companion object {
        const val WORK_NAME = "schoolflow_diary_periodic_sync"
        const val STATUS_OK = "OK"
        const val STATUS_ERROR = "ERROR"
        const val STATUS_SESSION_EXPIRED = "SESSION_EXPIRED"
        private const val RECENT_WEEK_SYNC_TTL_MS = app.schoolflow.sync.CacheFreshnessPolicy.PERIODIC_SCHEDULE_WEEK_TTL_MS
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface DiarySyncEntry {
    fun diaryCoordinator(): DiarySyncCoordinator
}

/**
 * Battery-friendly WorkManager background synchronization worker.
 * Respects provider rate limits with exponential backoff and only runs on connected networks.
 */
class DiaryBackgroundSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return try {
            val entry = EntryPointAccessors.fromApplication(applicationContext, DiarySyncEntry::class.java)
            val outcomes = entry.diaryCoordinator().syncAllAuthorizedAccounts(notifyNew = true)
            val restricted = outcomes.any {
                it.error?.message?.contains("аккаунта", ignoreCase = true) == true &&
                    it.error.message.contains("приостановлены", ignoreCase = true)
            }
            if (restricted) {
                app.schoolflow.diary.session.SessionDiagnostics.record(
                    category = app.schoolflow.diary.session.SessionDiagnosticCategory.ACCOUNT_RESTRICTION,
                    code = "BG_WORKER_STOPPED"
                )
                return Result.success()
            }
            val rateLimitedOrNet = outcomes.any {
                it.error is DiaryProviderError.RateLimited || it.error is DiaryProviderError.NetworkUnavailable
            }
            if (rateLimitedOrNet) Result.retry() else Result.success()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            runCatching {
                android.util.Log.w("DiarySync", "Background sync worker failed: ${e.javaClass.simpleName}")
            }
            Result.retry()
        }
    }
}
