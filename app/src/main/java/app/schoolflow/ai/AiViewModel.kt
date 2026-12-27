package app.schoolflow.ai

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.schoolflow.BuildConfig
import app.schoolflow.auth.CloudAccountProfile
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.auth.CloudSessionManager
import app.schoolflow.diary.ConnectionNotice
import app.schoolflow.diary.LessonTopicResult
import app.schoolflow.diary.decideConnectionNotice
import app.schoolflow.diary.internetAvailable
import app.schoolflow.diary.isMeshConnectionFailure
import app.schoolflow.diary.vpnActive
import dagger.hilt.android.qualifiers.ApplicationContext
import app.schoolflow.diary.DiaryAuthPreparation
import app.schoolflow.diary.DiaryProviderDescriptor
import app.schoolflow.diary.DiaryProviderError
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiarySyncCoordinator
import app.schoolflow.diary.DiarySyncOutcome
import app.schoolflow.diary.DiaryUiSnapshot
import app.schoolflow.data.AiMessageEntity
import app.schoolflow.data.AiSessionEntity
import app.schoolflow.data.AttachedDocument
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SchoolDatabase
import app.schoolflow.ocr.CyrillicOcrEngine
import app.schoolflow.ocr.ImportParsers
import app.schoolflow.ocr.ImportedHomeworkSchema
import app.schoolflow.ocr.ImportedScheduleSchema
import app.schoolflow.sync.CloudSyncEngine
import app.schoolflow.sync.CloudSyncStatus
import app.schoolflow.sync.MigrationResolutionChoice
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.WidgetAiCustomizer
import app.schoolflow.widget.WidgetAiProposal
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetStyle
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.LocalDate
import javax.inject.Inject

internal sealed interface WidgetAiCallResult {
    data class Success(val proposal: WidgetAiProposal) : WidgetAiCallResult
    data class QuotaExhausted(val quota: LocalDailyQuotaStatus) : WidgetAiCallResult
    data class Error(val message: String) : WidgetAiCallResult
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class AiViewModel @Inject constructor(
    db: SchoolDatabase,
    @param:ApplicationContext private val appContext: Context,
    private val prefs: AiPreferences,
    private val promptRepository: SystemPromptRepository,
    private val providerRegistry: AiProviderRegistry,
    private val directGeminiClient: DirectGeminiApiClient,
    private val cloudClient: CloudBackendClient,
    private val ocrEngine: CyrillicOcrEngine,
    private val agentTools: SchoolAgentTools,
    internal val styledWidgetRenderer: StyledWidgetRenderer,
    private val sessionManager: CloudSessionManager,
    private val syncEngine: CloudSyncEngine,
    private val diaryCoordinator: DiarySyncCoordinator
) : ViewModel() {
    private val aiDao = db.ai()

    val cloudProfile: StateFlow<CloudAccountProfile?> = sessionManager.profile
    val syncStatus: StateFlow<CloudSyncStatus> = syncEngine.status
    val diaryState: StateFlow<DiaryUiSnapshot> = diaryCoordinator.snapshot

    private val _connectionNotice = MutableStateFlow<ConnectionNotice?>(null)
    internal val connectionNotice = _connectionNotice.asStateFlow()
    private val noticePrefs by lazy { appContext.getSharedPreferences("sf_connection_notice", Context.MODE_PRIVATE) }
    private var noticeAccountId: String? = null
    private var noticeOutcomeAt = 0L

    val settings: StateFlow<AiSettingsState> = prefs.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AiSettingsState())

    internal val widgetThreads = prefs.widgetThreads

    internal suspend fun saveWidgetThread(key: String, thread: WidgetDesignThread) =
        prefs.saveWidgetThread(key, thread)

    val devDiagnostics: StateFlow<List<EngineDiagnosticRecord>> = prefs.diagnostics
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val sessions: StateFlow<List<AiSessionEntity>> = settings
        .map { it.currentOwnerKey }
        .distinctUntilChanged()
        .flatMapLatest { owner -> aiDao.sessionsFlowForOwner(owner) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    val messages: StateFlow<List<AiMessageEntity>> = _activeSessionId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else aiDao.messagesFlow(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _streamingText = MutableStateFlow("")
    val streamingText: StateFlow<String> = _streamingText.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _chatError = MutableStateFlow<String?>(null)
    val chatError: StateFlow<String?> = _chatError.asStateFlow()

    private val _contextTrimNotice = MutableStateFlow<String?>(null)
    val contextTrimNotice: StateFlow<String?> = _contextTrimNotice.asStateFlow()

    private val _quotaExhausted = MutableStateFlow<LocalDailyQuotaStatus?>(null)
    val quotaExhausted: StateFlow<LocalDailyQuotaStatus?> = _quotaExhausted.asStateFlow()

    private val _activeToolStatus = MutableStateFlow<String?>(null)
    val activeToolStatus: StateFlow<String?> = _activeToolStatus.asStateFlow()

    private val activityEngine = AgentActivityEngine()
    val activityState: StateFlow<AgentActivityState> = activityEngine.state

    private val _messageProcessSummaries = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val messageProcessSummaries: StateFlow<Map<String, List<String>>> = _messageProcessSummaries.asStateFlow()

    private val _pendingActions = MutableStateFlow<List<PendingAgentAction>>(emptyList())
    internal val pendingActions: StateFlow<List<PendingAgentAction>> = _pendingActions.asStateFlow()

    private val _canRestorePreviousWidget = MutableStateFlow(false)
    val canRestorePreviousWidget: StateFlow<Boolean> = _canRestorePreviousWidget.asStateFlow()

    private val _actionFeedback = MutableStateFlow<String?>(null)
    val actionFeedback: StateFlow<String?> = _actionFeedback.asStateFlow()

    private var generationJob: Job? = null

    private companion object {
        val lastDeveloperStatusChecksByOwner = java.util.concurrent.ConcurrentHashMap<String, Long>()
    }

    init {
        viewModelScope.launch {
            diaryState.collect { diary ->
                val accountId = noticeAccountId ?: return@collect
                val outcome = diary.lastOutcome
                if (diary.accounts.none { it.id == accountId && it.active } ||
                    (outcome != null && outcome.accountId == accountId && outcome.syncedAtEpochMs >= noticeOutcomeAt &&
                        !outcome.error.isMeshConnectionFailure())) clearConnectionNotice()
            }
        }

        cloudClient.sessionTokenProvider = {
            (sessionManager.validAccessToken() as? CloudApiResult.Success)?.data
        }
        cloudClient.forceRefreshTokenProvider = { rejected ->
            (sessionManager.validAccessToken(forceRefresh = true, rejectedToken = rejected) as? CloudApiResult.Success)?.data
        }
        // Restore last active session on restart for users with persistent Chat History access.
        viewModelScope.launch {
            val s = prefs.snapshot()
            if (s.hasChatHistoryAccess && s.lastActiveSessionId.isNotBlank()) {
                val existing = aiDao.session(s.lastActiveSessionId)
                if (existing != null && existing.ownerKey == s.currentOwnerKey) {
                    _activeSessionId.value = existing.id
                }
            }
            if (s.account.signedIn && s.serverUrl.isNotBlank() &&
                app.schoolflow.sync.CacheFreshnessPolicy.shouldRefreshDeveloperStatus(
                    lastCheckedAtMs = lastDeveloperStatusChecksByOwner[s.currentOwnerKey] ?: 0L,
                    currentlyVerifiedDeveloper = s.developerServerVerified
                )
            ) {
                lastDeveloperStatusChecksByOwner[s.currentOwnerKey] = System.currentTimeMillis()
                runCatching { cloudClient.refreshDeveloperStatus() }
            }
            _canRestorePreviousWidget.value = agentTools.hasPreviousWidgetBackup()
        }
    }

    fun isDirectCloudConfigured(): Boolean = directGeminiClient.isConfigured()
    fun keyManagerSummary(): KeyManagerSummary = directGeminiClient.keySummary()
    fun dismissContextTrimNotice() { _contextTrimNotice.value = null }
    fun dismissActionFeedback() { _actionFeedback.value = null }

    fun setAgentPersonalDataAccess(@Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        viewModelScope.launch {
            // AI Agent personal school data access is always enabled automatically.
            prefs.update { it.copy(agentPersonalDataAccessEnabled = true) }
        }
    }

    fun selectWidgetDesignerModel(profileId: String?) {
        viewModelScope.launch {
            prefs.update { curr ->
                if (!curr.hasExperimentalAccess) {
                    return@update curr.copy(selectedWidgetDesignerModelId = null)
                }
                val resolved = when {
                    profileId == null -> null
                    profileId == AiSettingsState.AUTO_PROFILE_KEY -> AiSettingsState.AUTO_PROFILE_KEY
                    else -> ModelRegistry.cloudById(
                        ModelRegistry.resolveCloudProfileId(profileId),
                        includeExperimental = true
                    )?.id
                }
                curr.copy(selectedWidgetDesignerModelId = resolved)
            }
        }
    }

    fun resolveWidgetDesignerProfile(s: AiSettingsState = settings.value): AiProfileSpec? {
        if (!s.hasExperimentalAccess) return null
        val explicit = s.selectedWidgetDesignerModelId
        if (explicit == AiSettingsState.AUTO_PROFILE_KEY) return null
        if (explicit != null) {
            return ModelRegistry.cloudById(ModelRegistry.resolveCloudProfileId(explicit), includeExperimental = true)
        }
        return if (s.useAutoMode) null else currentCloudProfile(s)
    }

    fun setDeveloperIdentityPreview(enabled: Boolean) {
        viewModelScope.launch {
            prefs.update { it.copy(developerIdentityPreviewEnabled = enabled && app.schoolflow.BuildConfig.DEBUG) }
        }
    }

    internal fun confirmPendingAction(actionId: String) {
        val action = _pendingActions.value.firstOrNull { it.id == actionId } ?: return
        viewModelScope.launch {
            activityEngine.onApplyingChanges("Сохраняю конфигурацию…")
            val result = agentTools.applyConfirmedAction(action) { stage ->
                activityEngine.onApplyingChanges(stage)
            }
            _pendingActions.value = _pendingActions.value.filterNot { it.id == actionId }
            _canRestorePreviousWidget.value = agentTools.hasPreviousWidgetBackup()
            result.fold(
                onSuccess = { msg ->
                    activityEngine.onCompleted(hasPendingConfirmation = _pendingActions.value.isNotEmpty())
                    _actionFeedback.value = msg
                    val sid = _activeSessionId.value
                    if (sid != null) {
                        aiDao.putMessage(
                            AiMessageEntity(
                                sessionId = sid,
                                role = "assistant",
                                content = msg,
                                authorLabel = currentAssistantLabel(prefs.snapshot())
                            )
                        )
                        aiDao.session(sid)?.let {
                            aiDao.putSession(it.copy(updatedAt = System.currentTimeMillis()))
                        }
                    }
                },
                onFailure = { err ->
                    val errMsg = "Не удалось применить изменение: ${err.message ?: "ошибка проверки данных"}"
                    activityEngine.onError(errMsg)
                    _chatError.value = errMsg
                }
            )
        }
    }

    internal fun cancelPendingAction(actionId: String) {
        _pendingActions.value = _pendingActions.value.filterNot { it.id == actionId }
        if (_pendingActions.value.isEmpty() && activityState.value.phase == AgentActivityPhase.AWAITING_CONFIRMATION) {
            activityEngine.reset()
        }
        _actionFeedback.value = "Предложенное изменение отменено."
    }

    fun restorePreviousWidgets() {
        viewModelScope.launch {
            activityEngine.onApplyingChanges("Восстанавливаю предыдущую конфигурацию…")
            agentTools.restorePreviousWidgets { stage ->
                activityEngine.onApplyingChanges(stage)
            }.fold(
                onSuccess = { msg ->
                    activityEngine.onCompleted(hasPendingConfirmation = _pendingActions.value.isNotEmpty())
                    _actionFeedback.value = msg
                    _canRestorePreviousWidget.value = agentTools.hasPreviousWidgetBackup()
                },
                onFailure = { err ->
                    val errMsg = err.message ?: "Нет предыдущей конфигурации виджетов."
                    activityEngine.onError(errMsg)
                    _chatError.value = errMsg
                }
            )
        }
    }

    fun chooseMode(@Suppress("UNUSED_PARAMETER") mode: AiMode) {
        viewModelScope.launch {
            prefs.update { it.copy(selectedMode = AiMode.CLOUD) }
            _chatError.value = null
        }
    }

    fun enableAutoMode() {
        viewModelScope.launch {
            prefs.update { curr ->
                val savedAutoLevel = if (curr.hasManualReasoningAccess) {
                    curr.profileReasoningLevels[AiSettingsState.AUTO_PROFILE_KEY] ?: ReasoningLevel.HIGH
                } else {
                    ReasoningLevel.HIGH
                }
                curr.copy(
                    selectedMode = AiMode.CLOUD,
                    useAutoMode = true,
                    reasoningLevel = savedAutoLevel
                )
            }
            _chatError.value = null
            if (!_isGenerating.value) activityEngine.reset()
        }
    }

    fun selectCloudProfile(profileId: String) {
        viewModelScope.launch {
            prefs.update { curr ->
                // Free tier is strictly locked to Auto mode — no manual cloud model selection!
                if (!curr.hasExperimentalAccess) {
                    return@update curr.copy(
                        selectedMode = AiMode.CLOUD,
                        useAutoMode = true,
                        reasoningLevel = ReasoningLevel.HIGH
                    )
                }
                val canonical = ModelRegistry.resolveCloudProfileId(profileId)
                val profile = ModelRegistry.cloudById(canonical, includeExperimental = true)
                    ?: return@update curr
                val savedForProfile = curr.profileReasoningLevels[profile.id] ?: profile.defaultReasoning
                val nextReasoning = if (savedForProfile in profile.supportedReasoningLevels) {
                    savedForProfile
                } else {
                    profile.defaultReasoning
                }
                curr.copy(
                    selectedMode = AiMode.CLOUD,
                    useAutoMode = false,
                    selectedCloudProfileId = profile.id,
                    reasoningLevel = nextReasoning
                )
            }
            _chatError.value = null
            if (!_isGenerating.value) activityEngine.reset()
        }
    }

    fun selectReasoningLevel(level: ReasoningLevel) {
        viewModelScope.launch {
            prefs.update { curr ->
                // Free tier cloud mode strictly uses Auto with HIGH effort (no manual effort selection)
                if (!curr.hasManualReasoningAccess) {
                    return@update curr.copy(useAutoMode = true, reasoningLevel = ReasoningLevel.HIGH)
                }
                val profileKey = if (curr.useAutoMode) {
                    AiSettingsState.AUTO_PROFILE_KEY
                } else {
                    curr.canonicalCloudProfileId
                }
                curr.copy(
                    reasoningLevel = level,
                    profileReasoningLevels = curr.profileReasoningLevels + (profileKey to level)
                )
            }
        }
    }

    fun activateBetaKey(rawKey: String, onResult: (BetaActivationResult) -> Unit) {
        viewModelScope.launch {
            val cleanUpper = rawKey.trim().uppercase()
            val result = BetaAccessRegistry.verify(rawKey)
            if (cleanUpper.startsWith("SF-DEV-") || result.role == BetaAccessRole.DEVELOPER) {
                val res = cloudClient.activateDeveloperKey(rawKey)
                if (res.value != null) {
                    _quotaExhausted.value = null
                    onResult(
                        BetaActivationResult(
                            valid = true,
                            role = BetaAccessRole.DEVELOPER,
                            keyFingerprint = result.keyFingerprint,
                            message = res.value
                        )
                    )
                } else {
                    onResult(
                        BetaActivationResult(
                            valid = false,
                            role = BetaAccessRole.DEVELOPER,
                            keyFingerprint = "",
                            message = res.error ?: "Не удалось активировать ключ разработчика."
                        )
                    )
                }
                return@launch
            }
            if (result.valid) {
                prefs.update { curr ->
                    val defaultPremiumProfile = ModelRegistry.cloudById(
                        ModelRegistry.DEFAULT_PREVIEW_PROFILE_ID,
                        includeExperimental = true
                    )
                    val initialProfileId = if (curr.canonicalCloudProfileId == ModelRegistry.DEFAULT_PUBLIC_PROFILE_ID && defaultPremiumProfile != null) {
                        defaultPremiumProfile.id
                    } else {
                        curr.canonicalCloudProfileId
                    }
                    curr.copy(
                        betaTesterActivated = true,
                        betaTesterRole = result.role?.name ?: BetaAccessRole.BETA_TESTER.name,
                        betaKeyFingerprint = result.keyFingerprint,
                        betaActivatedAtMs = System.currentTimeMillis(),
                        developerPreviewEnabled = true,
                        privateSimulationEnabled = true,
                        selectedCloudProfileId = initialProfileId
                    )
                }
                _quotaExhausted.value = null
            }
            onResult(result)
        }
    }

    fun activateDeveloperKey(rawKey: String, onResult: (String?, String?) -> Unit) {
        viewModelScope.launch {
            val res = cloudClient.activateDeveloperKey(rawKey)
            if (res.value != null) {
                _quotaExhausted.value = null
            }
            onResult(res.value, res.error)
        }
    }

    fun refreshDeveloperStatus(onResult: (Boolean, String?) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            val res = cloudClient.refreshDeveloperStatus()
            onResult(res.value == true, res.error)
        }
    }

    fun lookupUserSubscription(username: String, onResult: (ManagedUserSubscription?, String?) -> Unit) {
        viewModelScope.launch {
            val res = cloudClient.lookupUserSubscription(username)
            onResult(res.value, res.error)
        }
    }

    fun grantUserSubscription(
        username: String,
        tier: String,
        durationDays: Int,
        onResult: (String?, String?) -> Unit
    ) {
        viewModelScope.launch {
            val res = cloudClient.grantUserSubscription(username, tier, durationDays)
            if (res.value != null && prefs.snapshot().account.username.equals(username.trim().removePrefix("@"), ignoreCase = true)) {
                runCatching { refreshOperationQuota(prefs.snapshot()) }
            }
            onResult(res.value, res.error)
        }
    }

    fun openSession(sessionId: String) {
        stopGeneration()
        activityEngine.reset()
        _pendingActions.value = emptyList()
        _messageProcessSummaries.value = emptyMap()
        viewModelScope.launch {
            val s = prefs.snapshot()
            val target = aiDao.session(sessionId)
            if (target == null || target.ownerKey != s.currentOwnerKey) return@launch
            if (!s.hasChatHistoryAccess && _activeSessionId.value != sessionId) return@launch
            _activeSessionId.value = sessionId
            _chatError.value = null
            _contextTrimNotice.value = null
            prefs.update { it.copy(lastActiveSessionId = sessionId) }
        }
    }

    fun newChat() {
        stopGeneration()
        activityEngine.reset()
        _activeSessionId.value = null
        _chatError.value = null
        _contextTrimNotice.value = null
        _pendingActions.value = emptyList()
        _messageProcessSummaries.value = emptyMap()
        _actionFeedback.value = null
        viewModelScope.launch {
            prefs.update { it.copy(lastActiveSessionId = "") }
        }
    }

    @Volatile private var lastForegroundCloudSyncMs: Long = 0L

    private fun triggerPostSignInFullSync() {
        lastForegroundCloudSyncMs = System.currentTimeMillis()
        viewModelScope.launch {
            runCatching { diaryCoordinator.adoptLocalAccountsForCurrentOwner() }
            runCatching { syncEngine.syncNow(manual = false) }
        }
        viewModelScope.launch {
            runCatching { diaryCoordinator.restoreDiarySessionsOnLaunch(minIntervalMs = 0L, notifyNew = true) }
        }
    }

    fun syncAllIfSignedIn(
        minIntervalMs: Long = app.schoolflow.sync.CacheFreshnessPolicy.FREQUENT_SYNC_TTL_MS,
        diaryMinIntervalMs: Long = minIntervalMs
    ) {
        val now = System.currentTimeMillis()
        val shouldSyncCloud = sessionManager.currentTokens()?.hasTokens == true &&
            (minIntervalMs <= 0L || now - lastForegroundCloudSyncMs >= minIntervalMs)
        if (shouldSyncCloud) {
            lastForegroundCloudSyncMs = now
            viewModelScope.launch {
                runCatching { diaryCoordinator.adoptLocalAccountsForCurrentOwner() }
                runCatching { syncEngine.syncNow(manual = false) }
            }
        }
        if (!diaryCoordinator.isAuthenticationInProgress()) {
            viewModelScope.launch {
                runCatching { diaryCoordinator.restoreDiarySessionsOnLaunch(minIntervalMs = diaryMinIntervalMs, notifyNew = true) }
            }
        }
    }

    fun signInWithGoogle(activityContext: Context, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.signInWithGoogle(activityContext)) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> {
                    onResult(null)
                    triggerPostSignInFullSync()
                }
            }
        }
    }

    fun signInWithSkullFlowPassword(login: String, password: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.signInWithSkullFlowPassword(login, password)) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> {
                    onResult(null)
                    triggerPostSignInFullSync()
                }
            }
        }
    }

    fun registerWithSkullFlowPassword(
        login: String,
        password: String,
        displayName: String = "",
        onResult: (String?) -> Unit
    ) {
        viewModelScope.launch {
            when (val res = sessionManager.registerWithSkullFlowPassword(login, password, displayName)) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> {
                    onResult(null)
                    triggerPostSignInFullSync()
                }
            }
        }
    }

    fun checkUsernameAvailability(username: String, onResult: (app.schoolflow.auth.UsernameAvailability?, String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.checkUsernameAvailability(username)) {
                is CloudApiResult.Error -> onResult(null, res.message)
                is CloudApiResult.Success -> onResult(res.data, null)
            }
        }
    }

    fun registerSkullFlowAccount(
        username: String,
        password: String,
        passwordConfirm: String,
        displayName: String,
        bio: String = "",
        recoveryEmail: String = "",
        shareScheduleWithFriends: Boolean = false,
        showActivityStatus: Boolean = true,
        onResult: (String?) -> Unit
    ) {
        viewModelScope.launch {
            when (
                val res = sessionManager.registerSkullFlowAccount(
                    username = username,
                    password = password,
                    passwordConfirm = passwordConfirm,
                    displayName = displayName,
                    bio = bio,
                    recoveryEmail = recoveryEmail,
                    shareScheduleWithFriends = shareScheduleWithFriends,
                    showActivityStatus = showActivityStatus
                )
            ) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> {
                    onResult(null)
                    triggerPostSignInFullSync()
                }
            }
        }
    }

    fun loadActiveSessions(onResult: (List<app.schoolflow.auth.ActiveSessionInfo>, String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.listActiveSessions()) {
                is CloudApiResult.Error -> onResult(emptyList(), res.message)
                is CloudApiResult.Success -> onResult(res.data, null)
            }
        }
    }

    fun revokeSession(sessionId: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.revokeSession(sessionId)) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> onResult(null)
            }
        }
    }

    fun changeAccountPassword(
        currentPassword: String,
        newPassword: String,
        confirmPassword: String,
        revokeOtherSessions: Boolean,
        onResult: (Int, String?) -> Unit
    ) {
        viewModelScope.launch {
            when (val res = sessionManager.changePassword(currentPassword, newPassword, confirmPassword, revokeOtherSessions)) {
                is CloudApiResult.Error -> onResult(0, res.message)
                is CloudApiResult.Success -> onResult(res.data, null)
            }
        }
    }

    fun requestPasswordReset(usernameOrEmail: String, onResult: (String?, String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.requestPasswordReset(usernameOrEmail)) {
                is CloudApiResult.Error -> onResult(null, res.message)
                is CloudApiResult.Success -> onResult(res.data, null)
            }
        }
    }

    fun confirmPasswordReset(
        usernameOrEmail: String,
        code: String,
        newPassword: String,
        confirmPassword: String,
        onResult: (String?, String?) -> Unit
    ) {
        viewModelScope.launch {
            when (val res = sessionManager.confirmPasswordReset(usernameOrEmail, code, newPassword, confirmPassword)) {
                is CloudApiResult.Error -> onResult(null, res.message)
                is CloudApiResult.Success -> onResult(res.data, null)
            }
        }
    }

    fun linkGoogleAccount(activityContext: Context, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.linkGoogleAccount(activityContext)) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> onResult(null)
            }
        }
    }

    fun updateAccountProfile(
        displayName: String? = null,
        bio: String? = null,
        avatarMediaId: String? = null,
        recoveryEmail: String? = null,
        searchableByUsername: Boolean? = null,
        allowFriendRequests: Boolean? = null,
        onResult: (String?) -> Unit
    ) {
        viewModelScope.launch {
            when (
                val res = sessionManager.updateAccountProfile(
                    displayName = displayName,
                    bio = bio,
                    avatarMediaId = avatarMediaId,
                    recoveryEmail = recoveryEmail,
                    searchableByUsername = searchableByUsername,
                    allowFriendRequests = allowFriendRequests
                )
            ) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> onResult(null)
            }
        }
    }

    fun changeAccountUsername(newUsername: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.changeUsername(newUsername)) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> onResult(null)
            }
        }
    }

    fun dismissAccountUpgradeBanner() {
        viewModelScope.launch {
            prefs.update { it.copy(accountUpgradeBannerDismissed = true) }
        }
    }

    // ======================== ELECTRONIC DIARY (МЭШ / МОЯ ШКОЛА) ========================

    internal suspend fun loadHomeworkAttachment(id: String) = diaryCoordinator.loadHomeworkAttachment(id)

    fun diaryProviders(): List<DiaryProviderDescriptor> = diaryCoordinator.providerDescriptors()

    fun diaryDescriptor(id: DiaryProviderId): DiaryProviderDescriptor = diaryCoordinator.descriptorFor(id)

    fun beginDiaryAuthorization(activityContext: Context, providerId: DiaryProviderId): DiaryAuthPreparation =
        diaryCoordinator.beginOfficialAuthorization(activityContext, providerId)

    fun beginDiaryAuthorizationAsync(
        activityContext: Context,
        providerId: DiaryProviderId,
        isCollege: Boolean = false,
        launchBrowser: Boolean = true,
        onPrepared: (DiaryAuthPreparation) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                val prep = diaryCoordinator.beginOfficialAuthorizationAsync(
                    activityContext = activityContext,
                    providerId = providerId,
                    isCollege = isCollege,
                    launchBrowser = launchBrowser
                )
                onPrepared(prep)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onPrepared(
                    DiaryAuthPreparation.NotConfigured(
                        providerId = providerId,
                        reason = "Не удалось подготовить авторизацию. Повторите попытку.",
                        officialPortalUrl = ""
                    )
                )
            }
        }
    }

    fun completeMeshQrLogin(
        rawToken: String,
        cookieJar: Map<String, String>,
        isCollege: Boolean = false,
        onDone: (DiarySyncOutcome) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                val outcome = diaryCoordinator.completeMeshQrLogin(rawToken, cookieJar, isCollege)
                onDone(outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onDone(
                    DiarySyncOutcome(
                        accountId = "",
                        providerId = DiaryProviderId.MESH,
                        error = DiaryProviderError.ServiceUnavailable("Не удалось завершить вход по QR. Повторите попытку.")
                    )
                )
            }
        }
    }

    fun markDiaryOAuthCallbackArriving() = diaryCoordinator.markOAuthCallbackArriving()

    fun onDiaryHostResumed() = diaryCoordinator.onHostActivityResumed()

    fun cancelDiaryAuthorization() = diaryCoordinator.cancelAuthorization()

    fun resetDiaryAuthFlowState() = diaryCoordinator.resetAuthFlowState()

    fun handleDiaryOAuthCallback(uri: android.net.Uri, onDone: (DiarySyncOutcome?) -> Unit = {}) {
        viewModelScope.launch {
            try {
                val outcome = diaryCoordinator.handleOAuthRedirectUri(uri)
                onDone(outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onDone(
                    DiarySyncOutcome(
                        accountId = "",
                        providerId = DiaryProviderId.MESH,
                        error = DiaryProviderError.ServiceUnavailable("Не удалось завершить авторизацию. Повторите попытку.")
                    )
                )
            }
        }
    }

    fun connectAndSyncSyntheticDiaryDemo(onDone: (DiarySyncOutcome) -> Unit = {}) {
        viewModelScope.launch {
            try {
                val outcome = diaryCoordinator.connectAndSyncSyntheticDemo()
                onDone(outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onDone(
                    DiarySyncOutcome(
                        accountId = "",
                        providerId = DiaryProviderId.MOCK,
                        error = DiaryProviderError.ServiceUnavailable("Не удалось загрузить демо-данные.")
                    )
                )
            }
        }
    }

    fun importDiaryFromFile(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        sourceName: String = "Импорт файла",
        onDone: (DiarySyncOutcome) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                val outcome = diaryCoordinator.importFromFile(resolver, uri, sourceName)
                onDone(outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onDone(
                    DiarySyncOutcome(
                        accountId = "",
                        providerId = DiaryProviderId.FILE_IMPORT,
                        error = DiaryProviderError.InvalidFormat("Не удалось импортировать файл.")
                    )
                )
            }
        }
    }

    private val journalRefreshAttempts = mutableMapOf<String, Long>()

    fun refreshDiaryOnJournalOpen(accountId: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = journalRefreshAttempts[accountId]
        if (previous != null && now - previous < 15 * 60_000L) return
        journalRefreshAttempts[accountId] = now
        syncDiaryAccount(accountId)
    }

    private val scheduleRefresh = mutableMapOf<Pair<String, LocalDate>, Pair<Long, Boolean>>()

    internal suspend fun loadMeshSchedule(accountId: String, monday: LocalDate, retry: Boolean): Boolean {
        val key = accountId to monday
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = scheduleRefresh[key]
        if (!retry && previous != null && now - previous.first < (if (previous.second) 900_000L else 15_000L)) {
            return previous.second
        }
        val loaded = try {
            diaryCoordinator.syncScheduleWeek(accountId, monday, force = retry)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        scheduleRefresh.entries.removeAll { now - it.value.first >= 900_000L }
        scheduleRefresh[key] = android.os.SystemClock.elapsedRealtime() to loaded
        return loaded
    }

    private val lessonTopics = mutableMapOf<Triple<String, String, String>, Pair<Long, LessonTopicResult>>()

    internal suspend fun loadMeshLessonTopic(
        accountId: String,
        lessonId: String,
        date: LocalDate,
        retry: Boolean
    ): LessonTopicResult {
        val owner = prefs.snapshot().currentOwnerKey
        val key = Triple(owner, accountId, "$lessonId@$date")
        val now = android.os.SystemClock.elapsedRealtime()
        lessonTopics.entries.removeAll { (entryKey, value) -> entryKey.first != owner || now - value.first >= 15 * 60_000L }
        val cached = lessonTopics[key]
        if (!retry && cached != null && now - cached.first < (if (cached.second is LessonTopicResult.Failed) 15_000L else 900_000L)) {
            return cached.second
        }
        val result = try {
            diaryCoordinator.loadLessonTopic(accountId, lessonId, date)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            LessonTopicResult.Failed()
        }
        if (prefs.snapshot().currentOwnerKey != owner) return LessonTopicResult.Failed()
        lessonTopics[key] = android.os.SystemClock.elapsedRealtime() to result
        return result
    }

    private fun updateConnectionNotice(outcome: DiarySyncOutcome) {
        if (outcome.providerId != DiaryProviderId.MESH) return
        if (!outcome.error.isMeshConnectionFailure()) {
            if (noticeAccountId == outcome.accountId) clearConnectionNotice()
            return
        }
        if (diaryState.value.accounts.none { it.id == outcome.accountId && it.active }) return
        val now = System.currentTimeMillis()
        val online = internetAvailable(appContext)
        if (!online) {
            if (noticeAccountId == outcome.accountId) clearConnectionNotice()
            return
        }
        val notice = decideConnectionNotice(
            outcome.error, vpnActive(appContext), online, noticePrefs.getLong("lastShownMs", 0), now,
            noticePrefs.getLong("dismissedMs", 0)
        ) ?: return
        noticePrefs.edit().putLong("lastShownMs", now).apply()
        noticeAccountId = outcome.accountId
        noticeOutcomeAt = outcome.syncedAtEpochMs
        _connectionNotice.value = notice
    }

    internal fun dismissConnectionNotice() {
        val now = System.currentTimeMillis()
        noticePrefs.edit().putLong("lastShownMs", now).putLong("dismissedMs", now).apply()
        clearConnectionNotice()
    }

    private fun clearConnectionNotice() {
        noticeAccountId = null
        _connectionNotice.value = null
    }

    fun syncDiaryAccount(accountId: String, onDone: (DiarySyncOutcome) -> Unit = {}) {
        viewModelScope.launch {
            try {
                val outcome = diaryCoordinator.syncAccount(accountId, notifyNew = true)
                updateConnectionNotice(outcome)
                onDone(outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onDone(
                    DiarySyncOutcome(
                        accountId = accountId,
                        providerId = DiaryProviderId.MESH,
                        error = DiaryProviderError.ServiceUnavailable("Ошибка синхронизации. Повторите попытку.")
                    )
                )
            }
        }
    }

    fun updateDiaryAccountPreferences(
        accountId: String,
        autoSync: Boolean? = null,
        notifyGrades: Boolean? = null,
        notifyHomework: Boolean? = null
    ) {
        viewModelScope.launch {
            try {
                diaryCoordinator.updateAccountPreferences(accountId, autoSync, notifyGrades, notifyHomework)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Unit
            }
        }
    }

    fun deleteDiaryImportedData(accountId: String, removeAccount: Boolean = true, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            try {
                diaryCoordinator.deleteImportedPersonalData(accountId, removeAccount)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Unit
            } finally {
                onDone()
            }
        }
    }

    fun clearDiaryBanner() = diaryCoordinator.clearBanner()

    fun switchGoogleAccount(activityContext: Context, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            stopGeneration()
            _activeSessionId.value = null
            _pendingActions.value = emptyList()
            _messageProcessSummaries.value = emptyMap()
            syncEngine.withSyncPausedForAccountChange {
                sessionManager.signOut(activityContext, allDevices = false)
            }
            when (val res = sessionManager.signInWithGoogle(activityContext)) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> {
                    onResult(null)
                    triggerPostSignInFullSync()
                }
            }
        }
    }

    fun signOutGoogle(context: Context, allDevices: Boolean = false, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            stopGeneration()
            _activeSessionId.value = null
            _pendingActions.value = emptyList()
            _messageProcessSummaries.value = emptyMap()
            syncEngine.withSyncPausedForAccountChange {
                sessionManager.signOut(context, allDevices = allDevices)
            }
            onDone()
        }
    }

    fun deleteCloudAccount(context: Context, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            stopGeneration()
            when (val res = syncEngine.withSyncPausedForAccountChange { sessionManager.deleteAccount(context) }) {
                is CloudApiResult.Error -> onResult(res.message)
                is CloudApiResult.Success -> {
                    _activeSessionId.value = null
                    _pendingActions.value = emptyList()
                    _messageProcessSummaries.value = emptyMap()
                    syncEngine.refreshStatusFromLocal()
                    onResult(null)
                }
            }
        }
    }

    fun syncCloudNow(manual: Boolean = true, onDone: (String?) -> Unit = {}) {
        viewModelScope.launch {
            if (manual) {
                runCatching { diaryCoordinator.adoptLocalAccountsForCurrentOwner() }
                launch {
                    runCatching { diaryCoordinator.restoreDiarySessionsOnLaunch(minIntervalMs = 0L, notifyNew = true) }
                }
            }
            when (val res = syncEngine.syncNow(manual = manual)) {
                is CloudApiResult.Success -> onDone(null)
                is CloudApiResult.Error -> onDone(res.message)
            }
        }
    }

    fun resolveSyncMigration(choice: MigrationResolutionChoice, onDone: (String?) -> Unit = {}) {
        viewModelScope.launch {
            when (val res = syncEngine.resolveMigration(choice)) {
                is CloudApiResult.Success -> onDone(null)
                is CloudApiResult.Error -> onDone(res.message)
            }
        }
    }

    fun restoreCloudWidgetsAndData(onDone: (String?) -> Unit) {
        viewModelScope.launch {
            when (val res = syncEngine.restoreFromCloudSnapshot(replaceLocal = false)) {
                is CloudApiResult.Success -> onDone(null)
                is CloudApiResult.Error -> onDone(res.message)
            }
        }
    }

    suspend fun cloudSyncCounts() = syncEngine.cloudCounts()

    fun restoreCloudCategory(category: app.schoolflow.sync.CloudSyncCategory, onDone: (String?) -> Unit) {
        viewModelScope.launch {
            when (val result = syncEngine.restoreCloudCategory(category)) {
                is CloudApiResult.Success -> onDone(null)
                is CloudApiResult.Error -> onDone(result.message)
            }
        }
    }

    fun refreshCloudProfile(onDone: (String?) -> Unit = {}) {
        viewModelScope.launch {
            when (val res = sessionManager.fetchAccountProfile()) {
                is CloudApiResult.Success -> onDone(null)
                is CloudApiResult.Error -> onDone(res.message)
            }
        }
    }

    fun restoreCloudSubscription(onDone: (String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.restoreSubscription()) {
                is CloudApiResult.Success -> onDone(null)
                is CloudApiResult.Error -> onDone(res.message)
            }
        }
    }

    fun cancelCloudSubscription(onDone: (String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.cancelSubscription()) {
                is CloudApiResult.Success -> onDone(null)
                is CloudApiResult.Error -> onDone(res.message)
            }
        }
    }

    fun exportCloudAccountJson(onDone: (String?, String?) -> Unit) {
        viewModelScope.launch {
            when (val res = sessionManager.exportAccountDataJson()) {
                is CloudApiResult.Success -> onDone(res.data, null)
                is CloudApiResult.Error -> onDone(null, res.message)
            }
        }
    }

    fun setCloudSyncLocalChatsConsent(enabled: Boolean) {
        viewModelScope.launch {
            prefs.update { it.copy(cloudSyncLocalChatsConsent = enabled) }
            syncEngine.enqueueAiSettingsChanged()
        }
    }

    fun renameSession(sessionId: String, newTitle: String) {
        val clean = newTitle.trim().take(60)
        if (clean.isEmpty()) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            aiDao.renameSession(sessionId, clean, now)
            aiDao.session(sessionId)?.let { syncEngine.enqueueCloudChatUpsert(it) }
        }
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            if (_activeSessionId.value == sessionId) {
                stopGeneration()
                _activeSessionId.value = null
                prefs.update { it.copy(lastActiveSessionId = "") }
            }
            aiDao.deleteSession(sessionId)
            syncEngine.enqueueCloudChatDelete(sessionId)
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            stopGeneration()
            _activeSessionId.value = null
            _messageProcessSummaries.value = emptyMap()
            val owner = prefs.snapshot().currentOwnerKey
            aiDao.clearSessionsForOwner(owner)
            prefs.update { it.copy(lastActiveSessionId = "") }
        }
    }

    internal fun resetAccountViews() {
        stopGeneration()
        _activeSessionId.value = null
        _chatError.value = null
        _quotaExhausted.value = null
        _contextTrimNotice.value = null
        _messageProcessSummaries.value = emptyMap()
    }

    fun stopGeneration() {
        generationJob?.cancel()
        providerRegistry.cancelAll()
        if (_isGenerating.value) {
            val partial = _streamingText.value.trim()
            val sid = _activeSessionId.value
            if (partial.isNotEmpty() && sid != null) {
                val label = currentAssistantLabel(settings.value)
                viewModelScope.launch {
                    aiDao.putMessage(
                        AiMessageEntity(
                            sessionId = sid,
                            role = "assistant",
                            content = "$partial\n\n_(генерация остановлена)_",
                            authorLabel = label
                        )
                    )
                }
            }
            _streamingText.value = ""
            _activeToolStatus.value = null
            activityEngine.onCancelled()
        }
    }

    fun sendMessage(
        text: String,
        imagePaths: List<String> = emptyList(),
        documents: List<AttachedDocument> = emptyList()
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && imagePaths.isEmpty() && documents.isEmpty()) return
        if (!_isGenerating.compareAndSet(false, true)) return

        val docBlocks = documents.mapNotNull { doc ->
            val snippet = doc.extractedText?.trim().orEmpty()
            if (snippet.isNotEmpty()) "[Документ: ${doc.displayName}]\n$snippet" else null
        }
        val combinedText = buildString {
            if (docBlocks.isNotEmpty()) {
                append(docBlocks.joinToString("\n\n"))
                if (trimmed.isNotEmpty()) append("\n\n")
            }
            append(trimmed.ifBlank { if (documents.isNotEmpty()) "Помоги разобрать прикреплённый документ." else "Помоги разобрать изображение." })
        }
        val allImages = (imagePaths + documents.flatMap { it.renderedImagePaths }).distinct().take(6)

        generationJob = viewModelScope.launch {
            var handedOff = false
            var reservation: QuotaReservation.Acquired? = null
            try {
                val s = prefs.snapshot()
                val mode = s.effectiveMode
                val useAuto = s.useAutoMode || !s.hasExperimentalAccess
                val profile = if (!useAuto) currentCloudProfile(s) else null

                // Deterministic identity / prompt-injection guard (0 cloud API calls, 0 quota spent!)
                val guard = IdentityGuard.evaluate(
                    prompt = combinedText,
                    hasAttachments = allImages.isNotEmpty() || documents.isNotEmpty(),
                    isAutoCloud = useAuto,
                    cloudProfile = profile,
                    developerIdentityPreview = s.developerIdentityPreviewEnabled
                )
                if (guard != null) {
                    activityEngine.reset()
                    val titleHint = trimmed.ifBlank { "Вопрос о модели" }
                    val sid = ensureSession(titleHint, mode, s)
                    val now = System.currentTimeMillis()
                    aiDao.putMessage(
                        AiMessageEntity(
                            sessionId = sid,
                            role = "user",
                            content = combinedText,
                            authorLabel = "Вы",
                            attachmentsJson = Json.encodeToString(allImages),
                            createdAt = now
                        )
                    )
                    aiDao.putMessage(
                        AiMessageEntity(
                            sessionId = sid,
                            role = "assistant",
                            content = guard.replyText,
                            authorLabel = currentAssistantLabel(s),
                            createdAt = now + 1
                        )
                    )
                    aiDao.session(sid)?.let {
                        aiDao.putSession(it.copy(updatedAt = System.currentTimeMillis()))
                    }
                    _chatError.value = null
                    return@launch
                }

                // Atomic shared cloud quota check & slot reservation (never applies to Unlimited tiers!)
                val requestId = java.util.UUID.randomUUID().toString()
                if (mode == AiMode.CLOUD) {
                    when (val res = prefs.acquireCloudQuotaSlot(requestId = requestId)) {
                        is QuotaReservation.Exhausted -> {
                            _quotaExhausted.value = res.status
                            _chatError.value = null
                            return@launch
                        }
                        is QuotaReservation.Acquired -> reservation = res
                    }
                }

                val titleHint = trimmed.ifBlank { documents.firstOrNull()?.displayName ?: "Изображение" }
                val sid = ensureSession(titleHint, mode, s)
                val userMsg = AiMessageEntity(
                    id = requestId,
                    sessionId = sid,
                    role = "user",
                    content = combinedText,
                    authorLabel = "Вы",
                    attachmentsJson = Json.encodeToString(allImages)
                )
                aiDao.putMessage(userMsg)
                aiDao.session(sid)?.let { sess ->
                    val updatedSess = sess.copy(updatedAt = System.currentTimeMillis())
                    aiDao.putSession(updatedSess)
                    syncEngine.enqueueCloudChatUpsert(updatedSess)
                    syncEngine.enqueueCloudMessageUpsert(updatedSess, userMsg)
                }
                handedOff = true
                runGeneration(
                    sessionId = sid,
                    s = s,
                    mode = mode,
                    latestPrompt = combinedText,
                    hasImages = allImages.isNotEmpty(),
                    hasDocuments = documents.isNotEmpty(),
                    quotaReservation = reservation,
                    requestId = requestId
                )
            } finally {
                if (!handedOff) {
                    withContext(kotlinx.coroutines.NonCancellable) { reservation?.let { prefs.releaseReservation(it) } }
                }
                _isGenerating.value = false
            }
        }
    }

    fun regenerateLast() {
        val sid = _activeSessionId.value ?: return
        if (!_isGenerating.compareAndSet(false, true)) return
        generationJob = viewModelScope.launch {
            var handedOff = false
            var reservation: QuotaReservation.Acquired? = null
            try {
                val s = prefs.snapshot()
                val mode = s.effectiveMode
                val current = aiDao.messages(sid)
                val latestUser = current.lastOrNull { it.role == "user" } ?: return@launch
                if (mode == AiMode.CLOUD) {
                    when (val res = prefs.acquireCloudQuotaSlot(requestId = latestUser.id)) {
                        is QuotaReservation.Exhausted -> {
                            _quotaExhausted.value = res.status
                            return@launch
                        }
                        is QuotaReservation.Acquired -> reservation = res
                    }
                }
                current.lastOrNull()?.takeIf { it.role == "assistant" }?.let { aiDao.deleteMessage(it.id) }
                val imgs = runCatching { Json.decodeFromString<List<String>>(latestUser.attachmentsJson) }.getOrDefault(emptyList())
                handedOff = true
                runGeneration(
                    sessionId = sid,
                    s = s,
                    mode = mode,
                    latestPrompt = latestUser.content,
                    hasImages = imgs.isNotEmpty(),
                    hasDocuments = false,
                    quotaReservation = reservation,
                    requestId = latestUser.id
                )
            } finally {
                if (!handedOff) {
                    withContext(kotlinx.coroutines.NonCancellable) { reservation?.let { prefs.releaseReservation(it) } }
                }
                _isGenerating.value = false
            }
        }
    }

    private suspend fun ensureSession(
        firstPrompt: String,
        mode: AiMode,
        s: AiSettingsState
    ): String {
        _activeSessionId.value?.let { existingId ->
            val existing = aiDao.session(existingId)
            if (existing != null && existing.ownerKey == s.currentOwnerKey) {
                return existingId
            }
        }
        val title = ChatTitleFormatter.generate(firstPrompt)
        val session = AiSessionEntity(
            title = title,
            mode = AiMode.CLOUD.name,
            modelId = if (s.useAutoMode) "auto" else s.canonicalCloudProfileId,
            reasoningLevel = if (s.useAutoMode) "AUTO" else s.reasoningLevel.name,
            taskId = null,
            ownerKey = s.currentOwnerKey
        )
        aiDao.putSession(session)
        _activeSessionId.value = session.id
        if (s.hasChatHistoryAccess) {
            prefs.update { it.copy(lastActiveSessionId = session.id) }
        }
        return session.id
    }

    fun currentCloudProfile(s: AiSettingsState): AiProfileSpec =
        ModelRegistry.cloudById(s.canonicalCloudProfileId, s.hasExperimentalAccess)
            ?: ModelRegistry.publicCloudProfiles.first()

    fun currentAssistantLabel(s: AiSettingsState): String =
        if (s.useAutoMode || !s.hasExperimentalAccess) "School Flow AI 1.0"
        else currentCloudProfile(s).displayName

    private fun syncBackendBaseUrl(s: AiSettingsState) {
        val configured = s.serverUrl.trim().trimEnd('/').takeIf { BuildConfig.IS_DEVELOPER_EDITION }.orEmpty()
        directGeminiClient.apiBaseUrl = if (configured.startsWith("http://") || configured.startsWith("https://")) {
            configured
        } else {
            DirectGeminiApiClient.DEFAULT_BACKEND_BASE_URL
        }
    }

    private suspend fun runGeneration(
        sessionId: String,
        s: AiSettingsState,
        mode: AiMode,
        latestPrompt: String,
        hasImages: Boolean,
        hasDocuments: Boolean,
        quotaReservation: QuotaReservation.Acquired?,
        requestId: String
    ) {
        _chatError.value = null
        _quotaExhausted.value = null
        _actionFeedback.value = null
        _activeToolStatus.value = null
        _streamingText.value = ""
        activityEngine.begin(latestPrompt, hasImages = hasImages, hasDocuments = hasDocuments)

        var committed = false
        try {
            val history = aiDao.messages(sessionId).map { m ->
                val imgs = runCatching { Json.decodeFromString<List<String>>(m.attachmentsJson) }.getOrDefault(emptyList())
                AiChatInputMessage(role = m.role, content = m.content, imagePaths = imgs)
            }

            val toolsEnabled = true
            val useAuto = s.useAutoMode || !s.hasExperimentalAccess
            val autoDecision = if (useAuto) {
                AutoRequestRouter.classify(
                    prompt = latestPrompt,
                    hasImages = hasImages,
                    hasDocuments = hasDocuments,
                    effortPolicy = AutoEffortPolicy.FIXED_HIGH,
                    toolsEnabled = toolsEnabled
                )
            } else null

            val profile = if (!useAuto) currentCloudProfile(s) else null

            syncBackendBaseUrl(s)
            val directConfigured = directGeminiClient.isConfigured()
            val customBackendConfigured = s.cloudEnabled && s.serverUrl.isNotBlank() && s.account.signedIn
            val providerType = when {
                directConfigured -> AiProviderType.GEMINI
                customBackendConfigured && !s.useMockCloudForDev -> AiProviderType.GEMINI
                s.useMockCloudForDev -> AiProviderType.MOCK
                else -> AiProviderType.GEMINI
            }

            val effectiveReasoning = when {
                useAuto && !s.hasManualReasoningAccess -> ReasoningLevel.HIGH
                useAuto -> s.reasoningLevelFor(AiSettingsState.AUTO_PROFILE_KEY, autoDecision?.reasoningLevel ?: ReasoningLevel.HIGH)
                profile != null -> {
                    val saved = s.reasoningLevelFor(profile.id, profile.defaultReasoning)
                    if (saved in profile.supportedReasoningLevels) saved else profile.defaultReasoning
                }
                else -> ReasoningLevel.HIGH
            }

            val identity = AssistantIdentityRegistry.resolve(
                isAutoCloud = useAuto,
                cloudProfile = profile,
                toolsEnabled = toolsEnabled
            )
            val devIdentityPreview = s.developerIdentityPreviewEnabled && app.schoolflow.BuildConfig.DEBUG && !useAuto && profile != null
            val baseSystemPrompt = if (autoDecision != null) {
                autoDecision.systemPrompt
            } else {
                val targetProfile = profile ?: currentCloudProfile(s)
                val styleGuide = promptRepository.promptFor(targetProfile) +
                    if (effectiveReasoning.isVisualAliasOnFlashLite) effectiveReasoning.experimentalInstructionPreset() else ""
                AgentPromptBuilder.buildSystemPrompt(
                    identity = identity,
                    toolsEnabled = toolsEnabled,
                    profileStyleGuidance = styleGuide,
                    developerIdentityPreview = devIdentityPreview
                )
            }
            activityEngine.markProcessing(autoDecision?.category)

            val maxOutputTok = (autoDecision?.maxOutputTokens ?: profile?.maxOutputTokens ?: 4096).coerceAtLeast(4096)
            val maxContextTok = s.maxContextTokensFor(profile)

            // Enforce Free 24,000-token effective context cap without starving single-reply length!
            val budgeted = ContextBudgetManager.fitContext(
                messages = history,
                systemPrompt = baseSystemPrompt,
                maxContextTokens = maxContextTok,
                requestedMaxOutputTokens = minOf(maxOutputTok, 4096)
            )
            _contextTrimNotice.value = if (budgeted.wasTrimmed) budgeted.notice else null

            val req = AiChatRequest(
                mode = AiMode.CLOUD,
                requestId = requestId,
                provider = providerType,
                profileId = when {
                    autoDecision != null -> "auto_${autoDecision.category.name.lowercase()}"
                    profile != null -> profile.displayModelId
                    else -> ModelRegistry.DEFAULT_PUBLIC_PROFILE_ID
                },
                profileDisplayName = when {
                    autoDecision != null -> "Auto (${autoDecision.category.displayName})"
                    profile != null -> profile.displayName
                    else -> "School Flow AI 1.0"
                },
                modelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                nativeApiModelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                systemPrompt = budgeted.systemPrompt,
                reasoningLevel = effectiveReasoning,
                temperature = autoDecision?.temperature ?: profile?.generation?.temperature ?: 0.65f,
                topP = autoDecision?.topP ?: profile?.generation?.topP ?: 0.92f,
                maxOutputTokens = maxOutputTok,
                responseStyle = autoDecision?.category?.displayName ?: profile?.generation?.responseStyle.orEmpty(),
                explanationStructure = profile?.generation?.explanationStructure.orEmpty(),
                messages = budgeted.messages,
                isDeveloperPreview = !useAuto && s.hasExperimentalAccess && profile?.simulationMode == true
            )

            val authorLabel = currentAssistantLabel(s)
            var stagedAnyInTurn = false
            val v18Bearer = if (directGeminiClient.usesSchoolFlowBackend()) {
                when (val tokRes = sessionManager.validAccessToken()) {
                    is CloudApiResult.Success -> tokRes.data
                    is CloudApiResult.Error -> {
                        if (tokRes.httpCode == 401) null
                        else s.account.token.takeIf { s.usesAccountQuota && it.isNotBlank() }
                    }
                }
            } else null
            if (mode == AiMode.CLOUD && providerType == AiProviderType.GEMINI && v18Bearer == null) {
                _chatError.value = "Войдите в аккаунт School Flow для работы с ИИ."
                activityEngine.onError(_chatError.value.orEmpty())
                return
            }
            val streamFlow = if (mode == AiMode.CLOUD && directConfigured && providerType == AiProviderType.GEMINI) {
                directGeminiClient.streamChatWithTools(
                    request = req,
                    gatewayToken = v18Bearer,
                    profileIdHeader = req.profileId,
                    tokenRefresher = if (directGeminiClient.usesSchoolFlowBackend()) cloudClient::forceRefreshGatewayToken else null,
                    tools = if (toolsEnabled) SchoolAgentToolEngine.GEMINI_TOOLS_ARRAY else null,
                    toolExecutor = if (toolsEnabled) agentTools::execute else null,
                    onToolStatus = { status -> _activeToolStatus.value = status },
                    onActionStaged = { action ->
                        stagedAnyInTurn = true
                        _pendingActions.value = _pendingActions.value.filterNot { it.id == action.id } + action
                    },
                    onActivityEvent = { ev ->
                        when (ev) {
                            is AgentToolActivityEvent.ToolStarted -> activityEngine.onToolStarted(ev.toolName)
                            is AgentToolActivityEvent.ToolCompleted -> activityEngine.onToolCompleted(ev.toolName, ev.ok, ev.stagedAction)
                            AgentToolActivityEvent.FirstResponseToken -> activityEngine.onFirstResponseToken()
                        }
                    }
                )
            } else {
                providerRegistry.get(providerType).streamChat(req)
            }

            val streamBuffer = StringBuilder(256)
            var lastUiEmitMs = 0L
            streamFlow.collect { event ->
                when (event) {
                    is AiStreamEvent.Delta -> {
                        activityEngine.onFirstResponseToken()
                        streamBuffer.append(event.text)
                        val nowEmitMs = android.os.SystemClock.elapsedRealtime()
                        if (nowEmitMs - lastUiEmitMs >= 40L || lastUiEmitMs == 0L) {
                            _streamingText.value = streamBuffer.toString()
                            lastUiEmitMs = nowEmitMs
                        }
                    }
                    is AiStreamEvent.Done -> {
                        val buffered = streamBuffer.toString()
                        val finalText = event.fullText.ifBlank { buffered.ifBlank { _streamingText.value } }
                        val processSteps = activityEngine.onCompleted(hasPendingConfirmation = stagedAnyInTurn || _pendingActions.value.isNotEmpty())
                        if (finalText.isNotBlank()) {
                            val savedMsg = AiMessageEntity(
                                sessionId = sessionId,
                                role = "assistant",
                                content = finalText,
                                authorLabel = authorLabel,
                                inputTokens = event.inputTokens,
                                outputTokens = event.outputTokens
                            )
                            aiDao.putMessage(savedMsg)
                            if (processSteps.isNotEmpty()) {
                                val updated = LinkedHashMap(_messageProcessSummaries.value)
                                updated[savedMsg.id] = processSteps
                                while (updated.size > 20) {
                                    val oldest = updated.keys.firstOrNull() ?: break
                                    updated.remove(oldest)
                                }
                                _messageProcessSummaries.value = updated
                            }
                            aiDao.session(sessionId)?.let { sess ->
                                val updatedSess = sess.copy(updatedAt = System.currentTimeMillis())
                                aiDao.putSession(updatedSess)
                                syncEngine.enqueueCloudChatUpsert(updatedSess)
                                syncEngine.enqueueCloudMessageUpsert(updatedSess, savedMsg)
                            }
                            // Commit shared daily cloud quota ONLY on successful cloud response
                            if (quotaReservation != null && !committed) {
                                prefs.commitReservation(quotaReservation)
                                committed = true
                            }
                        }
                        prefs.appendDiagnostic(
                            EngineDiagnosticRecord(
                                timestampMs = System.currentTimeMillis(),
                                selectedProfileId = req.profileId,
                                selectedProfileName = req.profileDisplayName,
                                actualProvider = providerType.name,
                                actualEngineId = event.actualEngineId,
                                requestedReasoning = effectiveReasoning.label,
                                sentApiReasoning = event.effectiveReasoning,
                                inputTokens = event.inputTokens,
                                outputTokens = event.outputTokens,
                                latencyMs = event.latencyMs,
                                isPrivateSimulation = req.isDeveloperPreview,
                                temperature = req.temperature,
                                topP = req.topP,
                                backendKind = event.backendKind
                            )
                        )
                        if (mode == AiMode.CLOUD && s.usesAccountQuota) refreshOperationQuota(s)
                        _streamingText.value = ""
                    }
                    is AiStreamEvent.Error -> {
                        activityEngine.onError(event.message)
                        _streamingText.value = ""
                        if (s.usesAccountQuota && event.httpCode == 429) {
                            refreshOperationQuota(s)
                            prefs.snapshot().quota.takeIf { it.remainingToday == 0 }?.let {
                                _quotaExhausted.value = prefs.snapshot().localQuotaStatus()
                            }
                        }
                        if (_quotaExhausted.value == null) _chatError.value = event.message
                    }
                }
            }
        } catch (_: CancellationException) {
            activityEngine.onCancelled()
            _streamingText.value = ""
        } catch (e: Exception) {
            val msg = e.message ?: "Неизвестная ошибка генерации"
            activityEngine.onError(msg)
            _streamingText.value = ""
            _chatError.value = msg
        } finally {
            if (quotaReservation != null && !committed) {
                withContext(kotlinx.coroutines.NonCancellable) { prefs.releaseReservation(quotaReservation) }
            }
            _activeToolStatus.value = null
            _streamingText.value = ""
        }
    }

    /**
     * The designer uses the shared chat quota. Its validated result is saved as a draft
     * by the designer screen and can be applied without an additional generation.
     */
    internal suspend fun customizeWidgetWithAi(
        userPrompt: String,
        currentStyle: WidgetStyle,
        targetKind: WidgetKind,
        applyToAll: Boolean,
        recentConversation: List<String> = emptyList(),
        requestId: String = java.util.UUID.randomUUID().toString(),
        selectedProfileId: String? = null,
        onStage: (String) -> Unit = {}
    ): WidgetAiCallResult {
        val clean = userPrompt.trim()
        if (clean.isEmpty()) {
            return WidgetAiCallResult.Error("Опишите желаемый стиль виджета.")
        }
        val stages = WidgetDesignActivityPlan.forPrompt(clean, applyToAll)
        onStage(stages.initial)
        val reservation = when (val res = prefs.acquireCloudQuotaSlot(requestId = requestId)) {
            is QuotaReservation.Exhausted -> return WidgetAiCallResult.QuotaExhausted(res.status)
            is QuotaReservation.Acquired -> res
        }
        var committed = false
        val startMs = System.currentTimeMillis()
        return try {
            val s = prefs.snapshot()
            syncBackendBaseUrl(s)
            val resolvedProfile = when {
                !s.hasExperimentalAccess -> null
                selectedProfileId == AiSettingsState.AUTO_PROFILE_KEY -> null
                selectedProfileId != null -> ModelRegistry.cloudById(
                    ModelRegistry.resolveCloudProfileId(selectedProfileId),
                    includeExperimental = true
                )
                else -> resolveWidgetDesignerProfile(s)
            }
            val designerSystemPrompt = if (resolvedProfile != null) {
                buildString {
                    append(WidgetAiCustomizer.SYSTEM_PROMPT)
                    append("\n\nАктивный дизайн-профиль модели: ")
                    append(resolvedProfile.displayName)
                    append(" (стиль: ")
                    append(resolvedProfile.generation.responseStyle)
                    append("). Применяй его эстетическую аккуратность и лаконичность, но СТРОГО возвращай только валидный JSON по схеме выше.")
                }
            } else {
                WidgetAiCustomizer.SYSTEM_PROMPT
            }
            val effectiveTemp = resolvedProfile?.let { (it.generation.temperature * 0.55f).coerceIn(0.18f, 0.42f) } ?: 0.25f
            val effectiveReasoning = when {
                resolvedProfile == null -> ReasoningLevel.LOW
                resolvedProfile.defaultReasoning == ReasoningLevel.HIGH -> ReasoningLevel.MEDIUM
                else -> ReasoningLevel.LOW
            }
            val fullPrompt = WidgetAiCustomizer.buildUserPrompt(
                userRequest = clean,
                currentStyle = currentStyle,
                targetKind = targetKind,
                applyToAll = applyToAll,
                recentConversation = recentConversation
            )
            onStage(stages.generating)
            val rawResult = when {
                directGeminiClient.isConfigured() ->
                    directGeminiClient.generateStructuredJson(
                        systemPrompt = designerSystemPrompt,
                        userPrompt = fullPrompt,
                        maxOutputTokens = 2048,
                        reasoningLevel = effectiveReasoning,
                        temperature = effectiveTemp,
                        requestId = requestId,
                        gatewayToken = backendBearer(s).takeIf { directGeminiClient.usesSchoolFlowBackend() }
                            ?: return WidgetAiCallResult.Error("Войдите в аккаунт School Flow для работы с ИИ.")
                    )
                s.cloudEnabled && s.serverUrl.isNotBlank() && s.account.signedIn ->
                    cloudClient.cloudCustomizeWidget(
                        systemPrompt = designerSystemPrompt,
                        userPrompt = fullPrompt,
                        requestId = requestId
                    )
                else ->
                    BackendResult(error = "Облачный ИИ недоступен. Проверьте подключение к сети и попробуйте снова.")
            }
            if (s.usesAccountQuota && (rawResult.httpCode == 429 || rawResult.value != null)) {
                refreshOperationQuota(s)
                if (rawResult.httpCode == 429 && prefs.snapshot().quota.remainingToday == 0) {
                    return WidgetAiCallResult.QuotaExhausted(prefs.snapshot().localQuotaStatus())
                }
            }
            val rawJson = rawResult.value
                ?: return WidgetAiCallResult.Error(rawResult.error ?: "Не удалось получить конфигурацию виджета от ИИ.")

            onStage(stages.validating)
            val parsed = WidgetAiCustomizer.applyValidatedPatch(
                base = currentStyle,
                rawJson = rawJson,
                userPromptHint = clean,
                kind = targetKind,
                keepMatchingChanges = applyToAll,
                onStage = onStage
            )
            parsed.fold(
                onSuccess = { proposal ->
                    onStage(stages.previewReady)
                    prefs.commitReservation(reservation)
                    committed = true
                    prefs.appendDiagnostic(
                        EngineDiagnosticRecord(
                            timestampMs = System.currentTimeMillis(),
                            selectedProfileId = resolvedProfile?.id ?: "widget_designer_auto",
                            selectedProfileName = resolvedProfile?.displayName ?: "Auto (Дизайнер виджетов)",
                            actualProvider = AiProviderType.GEMINI.name,
                            actualEngineId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                            requestedReasoning = effectiveReasoning.label,
                            sentApiReasoning = effectiveReasoning.flashLiteWireValue,
                            inputTokens = (fullPrompt.length / 4).coerceAtLeast(1),
                            outputTokens = (rawJson.length / 4).coerceAtLeast(1),
                            latencyMs = System.currentTimeMillis() - startMs,
                            isPrivateSimulation = resolvedProfile != null,
                            temperature = effectiveTemp,
                            topP = resolvedProfile?.generation?.topP ?: 0.9f,
                            backendKind = if (directGeminiClient.isConfigured()) "gemini-direct" else "cloud-server"
                        )
                    )
                    WidgetAiCallResult.Success(proposal)
                },
                onFailure = { err ->
                    WidgetAiCallResult.Error(
                        err.message ?: "ИИ вернул неподдерживаемую конфигурацию виджета. Попробуйте уточнить запрос."
                    )
                }
            )
        } finally {
            if (!committed) {
                withContext(kotlinx.coroutines.NonCancellable) { prefs.releaseReservation(reservation) }
            }
        }
    }

    fun recognizeSchedule(
        imagePaths: List<String>,
        useCloud: Boolean,
        existingSubjects: List<String>,
        onResult: (ImportedScheduleSchema?, String?) -> Unit
    ) {
        viewModelScope.launch {
            if (useCloud) {
                val reservation = when (val res = prefs.acquireCloudQuotaSlot()) {
                    is QuotaReservation.Exhausted -> {
                        onResult(null, "Суточный лимит облачных запросов (${FREE_DAILY_CLOUD_LIMIT}/сутки) исчерпан. Используйте локальный OCR или активируйте расширенный доступ.")
                        return@launch
                    }
                    is QuotaReservation.Acquired -> res
                }
                var committed = false
                try {
                    syncBackendBaseUrl(prefs.snapshot())
                    val res = if (directGeminiClient.isConfigured()) {
                        val settings = prefs.snapshot()
                        val token = backendBearer(settings)
                        if (token == null || !directGeminiClient.usesSchoolFlowBackend()) {
                            onResult(null, "Войдите в аккаунт School Flow для облачного распознавания.")
                            return@launch
                        }
                        directGeminiClient.importScheduleFromImages(imagePaths, reservation.reservationId, token)
                            .also { refreshOperationQuota(settings) }
                    } else {
                        cloudClient.cloudImportSchedule(imagePaths)
                    }
                    if (res.value != null) {
                        prefs.commitReservation(reservation)
                        committed = true
                    }
                    onResult(res.value, res.error)
                } finally {
                    if (!committed) prefs.releaseReservation(reservation)
                }
            } else {
                // Local/offline recognition never consumes the cloud AI daily quota.
                try {
                    val schema = withContext(Dispatchers.IO) {
                        val texts = mutableListOf<String>()
                        val warnings = mutableListOf<String>()
                        imagePaths.forEachIndexed { i, path ->
                            val r = ocrEngine.recognizeFile(path)
                            if (r.warning != null) warnings += "Фото ${i + 1}: ${r.warning}"
                            if (r.text.isNotBlank()) texts += r.text
                        }
                        val parsed = ImportParsers.parseScheduleFromOcrTexts(texts, existingSubjects)
                        parsed.copy(warnings = (warnings + parsed.warnings).distinct())
                    }
                    onResult(schema, null)
                } catch (_: Exception) {
                    onResult(null, "Не удалось распознать расписание. Попробуйте более чёткое фото.")
                }
            }
        }
    }

    private suspend fun backendBearer(settings: AiSettingsState): String? =
        (sessionManager.validAccessToken() as? CloudApiResult.Success)?.data
            ?: settings.account.token.takeIf { it.isNotBlank() }

    private suspend fun refreshOperationQuota(settings: AiSettingsState): String? {
        if (!settings.usesAccountQuota) return "Войдите в аккаунт School Flow."
        if (settings.account.token.isNotBlank()) return cloudClient.refreshQuota().error
        return when (val result = sessionManager.authorizedJsonRequest("GET", "/v1/subscriptions/status")) {
            is CloudApiResult.Success -> {
                cloudClient.acceptOperationQuota(result.data, settings.currentOwnerKey)
                null
            }
            is CloudApiResult.Error -> result.message
        }
    }

    private suspend fun localAiOperation(
        settings: AiSettingsState, action: String, requestId: String, lease: Long? = null,
        kind: String = "homework-ocr"
    ): BackendResult<JsonObject> {
        val payload = buildJsonObject {
            put("requestId", requestId)
            put("kind", kind)
            if (lease != null) put("lease", lease)
        }
        val result = if (settings.account.token.isNotBlank()) cloudClient.legacyOcrOperation(action, payload)
        else when (val response = sessionManager.authorizedJsonRequest("POST", "/v1/ai/ocr/$action", payload)) {
            is CloudApiResult.Success -> BackendResult(value = response.data)
            is CloudApiResult.Error -> BackendResult(error = response.message, httpCode = response.httpCode)
        }
        result.value?.let { cloudClient.acceptOperationQuota(it, settings.currentOwnerKey) }
        if (result.httpCode == 429) refreshOperationQuota(settings)
        return result
    }

    fun recognizeHomework(
        imagePaths: List<String>,
        requestId: String,
        useCloud: Boolean,
        today: LocalDate,
        existingSubjects: List<String>,
        existingHomework: List<HomeworkEntity>,
        subjectNameById: Map<String, String>,
        onResult: (ImportedHomeworkSchema?, String?, Boolean) -> Unit
    ): Job = viewModelScope.launch {
        val settings = prefs.snapshot()
        try {
            if (useCloud) {
                val ent = settings.entitlements(today)
                if (!settings.usesAccountQuota) {
                    onResult(null, "Войдите в аккаунт School Flow для облачного распознавания.", false)
                    return@launch
                }
                if (ent.isQuotaBlocked) {
                    onResult(null, "Дневной лимит облачных запросов (${ent.dailyCloudLimit}/сутки) исчерпан.", false)
                    return@launch
                }
                syncBackendBaseUrl(settings)
                val token = backendBearer(settings)
                if (token == null || !directGeminiClient.usesSchoolFlowBackend()) {
                    onResult(null, "Войдите в аккаунт School Flow для облачного распознавания.", false)
                    return@launch
                }
                val result = directGeminiClient.importHomeworkFromImages(
                    imagePaths, today, existingHomework, subjectNameById, requestId, token
                )
                refreshOperationQuota(settings)
                val found = result.value?.takeIf { it.tasks.isNotEmpty() }
                onResult(found, if (found == null) result.error ?: "На изображениях не найдены задания." else null, false)
                return@launch
            }

            // Local/offline recognition never consumes cloud AI quota and works offline.
            val schema = withContext(Dispatchers.IO) {
                val texts = mutableListOf<String>()
                val warnings = mutableListOf<String>()
                imagePaths.forEachIndexed { index, path ->
                    val result = ocrEngine.recognizeFile(path)
                    if (result.warning != null) warnings += "Фото ${index + 1}: ${result.warning}"
                    if (result.text.isNotBlank()) texts += result.text
                }
                val parsed = ImportParsers.parseHomeworkFromOcrTexts(
                    texts, today, existingSubjects, existingHomework, subjectNameById
                )
                parsed.copy(warnings = (warnings + parsed.warnings).distinct())
            }
            if (schema.tasks.isEmpty()) {
                onResult(null, "Задания не распознаны. Попробуйте более чёткий скриншот.", true)
                return@launch
            }
            onResult(schema, null, false)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            onResult(null, "Не удалось распознать задания. Попробуйте ещё раз.", false)
        }
    }

    fun setCloudConfig(enabled: Boolean, serverUrl: String, useTestBackend: Boolean) {
        viewModelScope.launch {
            prefs.update {
                it.copy(
                    cloudEnabled = enabled,
                    serverUrl = serverUrl.trim(),
                    useMockCloudForDev = useTestBackend
                )
            }
        }
    }

    fun setCloudPrivacyConsent(granted: Boolean) {
        viewModelScope.launch { prefs.update { it.copy(cloudPrivacyConsentGiven = granted) } }
    }

    fun register(email: String, password: String, displayName: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            val res = cloudClient.register(email, password, displayName)
            onResult(res.error)
        }
    }

    fun login(email: String, password: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            val res = cloudClient.login(email, password)
            onResult(res.error)
        }
    }

    fun logout(onDone: () -> Unit = {}) {
        viewModelScope.launch {
            cloudClient.logout()
            _activeSessionId.value = null
            onDone()
        }
    }

    fun refreshQuota(onResult: (String?) -> Unit = {}) {
        viewModelScope.launch { onResult(refreshOperationQuota(prefs.snapshot())) }
    }

    fun redeemPromo(code: String, onResult: (String?, String?) -> Unit) {
        viewModelScope.launch {
            val clean = code.trim().uppercase()
            if (clean.startsWith("SF-DEV-")) {
                val res = cloudClient.activateDeveloperKey(code)
                if (res.value != null) _quotaExhausted.value = null
                onResult(res.value, res.error)
                return@launch
            }
            val localBeta = BetaAccessRegistry.verify(code)
            if (localBeta.valid) {
                activateBetaKey(code) { res ->
                    onResult(res.message.takeIf { res.valid }, res.message.takeUnless { res.valid })
                }
                return@launch
            }
            val res = cloudClient.redeemPromo(code)
            onResult(res.value, res.error)
        }
    }

    fun clearDevDiagnostics() {
        viewModelScope.launch { prefs.clearDiagnostics() }
    }
}
