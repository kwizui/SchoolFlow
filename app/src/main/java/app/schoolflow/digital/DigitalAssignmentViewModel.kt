package app.schoolflow.digital

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

private data class ActiveRunToken(
    val ownerKey: String,
    val assignmentId: String,
    val attemptId: Long?,
    val sessionEpoch: Long,
    val runId: Long
)

enum class DigitalScreenPhase {
    ATTEMPT_CHOICE,
    RUNNER,
    AI_ASSISTANT,
    OFFICIAL_RESULT
}

data class DigitalAssignmentUiState(
    val loading: Boolean = false,
    val serverBusy: Boolean = false,
    val assignment: DigitalAssignment? = null,
    val session: DigitalAssignmentSession? = null,
    val phase: DigitalScreenPhase = DigitalScreenPhase.RUNNER,
    val requestedMode: DigitalExecutionMode = DigitalExecutionMode.SOLO,
    val aiRunState: DigitalAiRunState = DigitalAiRunState(),
    val hintBusy: Boolean = false,
    val hintError: String? = null,
    val adHocAiResponse: String? = null,
    val historyLoading: Boolean = false,
    val historyEntries: List<DigitalHistoryEntry> = emptyList(),
    val loadState: DigitalMaterialLoadState = DigitalMaterialLoadState.READY,
    val loadMessage: String = "",
    val notice: String? = null,
    val error: String? = null,
    val ownerKey: String = "local"
) {
    val needsMeshLogin: Boolean
        get() = assignment != null && loadState == DigitalMaterialLoadState.AUTH_ERROR

    internal fun afterLiveFailure(err: Throwable, fallback: String): DigitalAssignmentUiState {
        val safeMessage = DelayedSubmitTimer.sanitizeUserMessage(err.message, fallback)
        if (err !is MeshCdzAuthRequiredException) return copy(notice = safeMessage)
        return copy(
            assignment = assignment?.copy(requiresEomAuth = true),
            loadState = DigitalMaterialLoadState.AUTH_ERROR,
            loadMessage = safeMessage,
            notice = safeMessage
        )
    }

    val activeMode: DigitalExecutionMode
        get() = session?.progress?.mode ?: requestedMode

    val currentQuestion: DigitalQuestion?
        get() {
            val list = assignment?.questions ?: return null
            val idx = session?.progress?.currentQuestionIndex ?: 0
            return list.getOrNull(idx.coerceIn(0, (list.size - 1).coerceAtLeast(0)))
        }

    val isCurrentSynced: Boolean
        get() {
            val qId = currentQuestion?.id ?: return false
            return qId in (session?.serverSyncedQuestionIds.orEmpty())
        }

    val unsyncedCount: Int
        get() {
            val qs = assignment?.questions.orEmpty()
            val s = session ?: return 0
            return s.computeUnifiedSnapshot(qs).unsyncedCount
        }

    val unifiedSnapshot: DigitalUnifiedAttemptSnapshot?
        get() {
            val a = assignment ?: return null
            val s = session ?: return null
            return s.computeUnifiedSnapshot(a.questions)
        }
}

@HiltViewModel
class DigitalAssignmentViewModel @Inject constructor(
    private val repository: DigitalAssignmentRepository,
    private val aiAssistant: DigitalAssignmentAiAssistant
) : ViewModel() {

    val sessions: StateFlow<Map<String, DigitalAssignmentSession>> = repository.sessions
    val lastDelayDurationSeconds: StateFlow<Int> = repository.lastDelayDurationSeconds
    val classifications: StateFlow<Map<String, app.schoolflow.digital.engine.CdzContentClassification>> =
        repository.classifications

    private val cdzStateStore = app.schoolflow.digital.engine.CdzStateStore()
    val cdzState: StateFlow<app.schoolflow.digital.engine.CdzState> = cdzStateStore.state
    private val progressManager = app.schoolflow.digital.engine.CdzProgressManager(repository)
    private val cdzSessionManager = app.schoolflow.digital.engine.CdzSessionManager(repository, cdzStateStore)

    fun classifyMaterials(
        ownerKey: String,
        materials: List<StudyMaterialEntity>,
        forceRefresh: Boolean = false
    ) {
        val safeOwner = ownerKey.ifBlank { "local" }
        val unique = materials.distinctBy { app.schoolflow.digital.engine.CdzContentClassifier.canonicalKey(it) }
        if (unique.isEmpty()) return
        viewModelScope.launch {
            unique.forEach { mat ->
                launch {
                    repository.classifyMaterial(safeOwner, mat, forceRefresh = forceRefresh)
                }
            }
        }
    }

    fun classifyMaterialSync(
        material: StudyMaterialEntity,
        classificationsMap: Map<String, app.schoolflow.digital.engine.CdzContentClassification> = classifications.value
    ): app.schoolflow.digital.engine.CdzContentClassification {
        val canonical = app.schoolflow.digital.engine.CdzContentClassifier.canonicalKey(material)
        val session = sessions.value["cdz:${material.id}"]
        return app.schoolflow.digital.engine.CdzContentClassifier.classifyLocal(
            material = material,
            session = session,
            cachedRemote = classificationsMap[canonical]
        )
    }

    private val _uiState = MutableStateFlow(DigitalAssignmentUiState())
    val uiState: StateFlow<DigitalAssignmentUiState> = _uiState.asStateFlow()

    private val activeAiJobs = ConcurrentHashMap<String, Pair<ActiveRunToken, Job>>()
    private val latestRunTokenByAssignment = ConcurrentHashMap<String, AtomicReference<ActiveRunToken?>>()
    private val runIdCounter = AtomicLong(0L)
    private var openJob: Job? = null
    private var metadataJob: Job? = null
    private val aiSaveMutex = Mutex()
    private val startingAttemptGuard = AtomicBoolean(false)
    private val completingAttemptGuard = AtomicBoolean(false)
    private val imageMemoryCache = object : android.util.LruCache<String, ByteArray>(10 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size.coerceAtLeast(1)
    }

    fun ensureSessionsLoaded(ownerKey: String) {
        viewModelScope.launch {
            repository.ensureLoaded(ownerKey)
        }
    }

    fun summarizeAllGrouped(
        data: SchoolData,
        materials: List<StudyMaterialEntity>
    ): Map<String, List<DigitalAssignmentSummary>> =
        repository.summarizeAllGrouped(data, materials)

    fun summarizeForHomeworkUiGrouped(
        data: SchoolData,
        materials: List<StudyMaterialEntity>
    ): Map<String, List<DigitalAssignmentSummary>> =
        repository.summarizeForHomeworkUiGrouped(data, materials)

    fun summarizeAll(data: SchoolData, materials: List<StudyMaterialEntity>): Map<String, DigitalAssignmentSummary> =
        repository.summarizeAll(data, materials)

    suspend fun loadAuthorizedImageBytes(url: String): ByteArray? {
        val key = "${_uiState.value.ownerKey}|$url"
        imageMemoryCache.get(key)?.let { return it }
        val loaded = repository.loadAuthorizedMedia(_uiState.value.ownerKey, url) ?: return null
        if (loaded.size <= 4 * 1024 * 1024) {
            imageMemoryCache.put(key, loaded)
        }
        return loaded
    }

    private fun tokenRefFor(assignmentId: String): AtomicReference<ActiveRunToken?> =
        latestRunTokenByAssignment.getOrPut(assignmentId) { AtomicReference(null) }

    private fun isTokenCurrentForUi(token: ActiveRunToken): Boolean {
        if (tokenRefFor(token.assignmentId).get() != token) return false
        val cur = _uiState.value
        return cur.ownerKey == token.ownerKey &&
            cur.assignment?.id == token.assignmentId &&
            (cur.session?.sessionEpoch ?: token.sessionEpoch) == token.sessionEpoch &&
            (cur.session?.meshAttemptId == token.attemptId)
    }

    private fun activeJobFor(assignmentId: String): Job? =
        activeAiJobs[assignmentId]?.second?.takeIf { it.isActive }

    fun openAssignment(
        ownerKey: String,
        task: HomeworkEntity,
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        mode: DigitalExecutionMode,
        targetAssignmentId: String? = null,
        delayedSubmitDurationSeconds: Int? = null,
        preserveExistingMode: Boolean = false
    ) {
        val safeOwner = ownerKey.ifBlank { "local" }
        val existingState = _uiState.value
        val existingId = existingState.assignment?.id
        val isOwnerSwitch = existingState.ownerKey != safeOwner && existingState.assignment != null
        if (isOwnerSwitch) {
            imageMemoryCache.evictAll()
        }
        val isReturningToSame = existingState.ownerKey == safeOwner &&
            existingId != null &&
            (targetAssignmentId == null || targetAssignmentId == existingId) &&
            (existingState.assignment.homeworkId == task.id)
        if (isReturningToSame) {
            val running = activeJobFor(existingId) != null || existingState.aiRunState.isRunning
            val hasSessionState = running ||
                existingState.session?.sessionActive == true ||
                existingState.session?.matchingAiResultForCurrentAttempt() != null ||
                (existingState.session?.delayedSubmitReadyAtEpochMs ?: 0L) > 0L ||
                (existingState.session?.progress?.answeredCount ?: 0) > 0
            if (hasSessionState && existingState.session?.isCurrentAttemptFinished(existingState.assignment) != true) {
                viewModelScope.launch {
                    val refreshed = repository.setSessionMinimizedState(
                        ownerKey = safeOwner,
                        assignmentId = existingId,
                        sessionActive = true,
                        isMinimized = false,
                        statusText = existingState.session?.sessionStatusText.orEmpty(),
                        processedCount = existingState.aiRunState.completedCount,
                        totalCount = existingState.assignment.questions.size,
                        isRunning = running,
                        cachedAssignmentSnapshot = existingState.assignment
                    )
                    _uiState.update { it.copy(session = refreshed) }
                }
                if (delayedSubmitDurationSeconds != null && delayedSubmitDurationSeconds != existingState.session?.delayedSubmitDurationSeconds) {
                    setDelayedSubmitDuration(delayedSubmitDurationSeconds)
                }
                if (mode == DigitalExecutionMode.AI_FULL_REVIEW && existingState.phase != DigitalScreenPhase.AI_ASSISTANT && existingState.assignment.hasSupportedInteractiveQuestions) {
                    switchMode(mode, delayedSubmitDurationSeconds)
                }
                return
            }
        }
        // Never kill an active minimized assignment's AI job when inspecting another assignment!
        openJob?.cancel()
        metadataJob?.cancel()
        cdzStateStore.dispatch(
            app.schoolflow.digital.engine.CdzEvent.LoadStarted(
                assignmentId = targetAssignmentId ?: task.id,
                sessionEpoch = 0L
            )
        )
        _uiState.value = DigitalAssignmentUiState(
            loading = true,
            requestedMode = mode,
            ownerKey = safeOwner
        )
        openJob = viewModelScope.launch {
            val loaded = repository.loadAssignment(safeOwner, task, data, materials, targetAssignmentId)
            loaded.onSuccess { (baseAssignment, existingSession) ->
                val isRunningHere = activeJobFor(baseAssignment.id) != null
                val effectiveMode = if (preserveExistingMode && existingSession.hasUnfinishedSession(baseAssignment.officialCompleted)) {
                    existingSession.progress.mode
                } else {
                    mode
                }
                var updatedSession = repository.updateProgress(safeOwner, baseAssignment.id) { p ->
                    p.copy(
                        mode = effectiveMode,
                        currentQuestionIndex = if (baseAssignment.questions.isEmpty()) 0
                        else p.currentQuestionIndex.coerceIn(0, baseAssignment.questions.lastIndex)
                    )
                }
                updatedSession = repository.setSessionMinimizedState(
                    ownerKey = safeOwner,
                    assignmentId = baseAssignment.id,
                    sessionActive = true,
                    isMinimized = false,
                    statusText = updatedSession.sessionStatusText,
                    processedCount = updatedSession.activeRunProcessedCount,
                    totalCount = baseAssignment.questions.size,
                    isRunning = isRunningHere,
                    cachedAssignmentSnapshot = baseAssignment
                )
                val matchingAi = updatedSession.matchingAiResultForCurrentAttempt()
                if (effectiveMode == DigitalExecutionMode.AI_FULL_REVIEW && delayedSubmitDurationSeconds != null) {
                    val hasExistingResult = matchingAi != null
                    updatedSession = repository.setDelayedSubmitPreference(
                        ownerKey = safeOwner,
                        assignmentId = baseAssignment.id,
                        durationSeconds = delayedSubmitDurationSeconds,
                        startCountdownNow = hasExistingResult && delayedSubmitDurationSeconds > 0
                    )
                }

                when (baseAssignment.sourceKind) {
                    DigitalSourceKind.DEMO_PRACTICE -> {
                        val hasSupported = baseAssignment.hasSupportedInteractiveQuestions
                        val hasExistingResult = matchingAi != null
                        val phase = if (hasSupported && effectiveMode == DigitalExecutionMode.AI_FULL_REVIEW) {
                            DigitalScreenPhase.AI_ASSISTANT
                        } else {
                            DigitalScreenPhase.RUNNER
                        }
                        val loadState = when {
                            hasSupported -> DigitalMaterialLoadState.READY
                            baseAssignment.questions.isEmpty() -> DigitalMaterialLoadState.EMPTY_MATERIALS
                            else -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
                        }
                        _uiState.value = DigitalAssignmentUiState(
                            loading = false,
                            assignment = baseAssignment,
                            session = updatedSession,
                            phase = phase,
                            requestedMode = effectiveMode,
                            loadState = loadState,
                            loadMessage = when (loadState) {
                                DigitalMaterialLoadState.EMPTY_MATERIALS -> "В этом задании нет интерактивных вопросов."
                                DigitalMaterialLoadState.UNSUPPORTED_FORMAT -> "Формат задания пока не поддерживается."
                                else -> ""
                            },
                            aiRunState = if (hasExistingResult && phase == DigitalScreenPhase.AI_ASSISTANT) {
                                DigitalAiRunState.fromSnapshot(baseAssignment.questions, matchingAi)
                            } else DigitalAiRunState(),
                            ownerKey = safeOwner
                        )
                        if (hasSupported) {
                            cdzStateStore.dispatch(
                                app.schoolflow.digital.engine.CdzEvent.LoadedReady(
                                    baseAssignment.id,
                                    updatedSession.sessionEpoch,
                                    interactiveCount = baseAssignment.questions.count { it.isSupportedInteractive() },
                                    answeredCount = updatedSession.progress.answeredCount
                                )
                            )
                        }
                        if (phase == DigitalScreenPhase.AI_ASSISTANT && !hasExistingResult && !isRunningHere) {
                            startFullAiReview()
                        }
                    }
                    DigitalSourceKind.MESH_LIVE -> {
                        val hasCachedQuestions = updatedSession.canResumeMeshAttempt(baseAssignment) &&
                            !baseAssignment.needsQuestionRefresh
                        val cachedCls = updatedSession.cachedClassification
                        val isResolvableRef = baseAssignment.challengeId.isNotBlank() ||
                            (cachedCls is app.schoolflow.digital.engine.CdzContentClassification.Unsupported &&
                                cachedCls.rawType in setOf("challenge_ref", "test_spec_ref"))
                        val isKnownEmpty = !hasCachedQuestions && (
                            baseAssignment.declaredQuestionCount == 0 ||
                                updatedSession.lastAvailabilityState == DigitalAvailabilityState.EMPTY
                            )
                        val isKnownUnsupported = !hasCachedQuestions && !isResolvableRef && (
                            updatedSession.lastAvailabilityState == DigitalAvailabilityState.UNSUPPORTED ||
                                (baseAssignment.questions.isNotEmpty() && !baseAssignment.hasSupportedInteractiveQuestions)
                            )
                        val initialPhase = when {
                            isKnownEmpty || isKnownUnsupported -> DigitalScreenPhase.RUNNER
                            hasCachedQuestions && effectiveMode == DigitalExecutionMode.AI_FULL_REVIEW -> DigitalScreenPhase.AI_ASSISTANT
                            hasCachedQuestions -> DigitalScreenPhase.RUNNER
                            else -> DigitalScreenPhase.ATTEMPT_CHOICE
                        }
                        val initialLoadState = when {
                            isKnownEmpty -> DigitalMaterialLoadState.EMPTY_MATERIALS
                            isKnownUnsupported -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
                            hasCachedQuestions -> DigitalMaterialLoadState.READY
                            else -> DigitalMaterialLoadState.LOADING
                        }
                        val initialLoadMessage = when {
                            isKnownEmpty -> "В этом задании нет интерактивных вопросов."
                            isKnownUnsupported -> "Формат задания пока не поддерживается."
                            else -> ""
                        }
                        _uiState.value = DigitalAssignmentUiState(
                            loading = false,
                            serverBusy = !isKnownEmpty && !isKnownUnsupported,
                            assignment = baseAssignment,
                            session = updatedSession,
                            phase = initialPhase,
                            requestedMode = effectiveMode,
                            historyEntries = baseAssignment.attemptHistory,
                            loadState = initialLoadState,
                            loadMessage = initialLoadMessage,
                            aiRunState = if (matchingAi != null && initialPhase == DigitalScreenPhase.AI_ASSISTANT) {
                                DigitalAiRunState.fromSnapshot(baseAssignment.questions, matchingAi)
                            } else DigitalAiRunState(),
                            ownerKey = safeOwner
                        )
                        if (hasCachedQuestions) {
                            cdzStateStore.dispatch(
                                app.schoolflow.digital.engine.CdzEvent.LoadedReady(
                                    baseAssignment.id,
                                    updatedSession.sessionEpoch,
                                    interactiveCount = baseAssignment.questions.count { it.isSupportedInteractive() },
                                    answeredCount = updatedSession.progress.answeredCount
                                )
                            )
                        }
                        if (!isKnownEmpty && !isKnownUnsupported) {
                            metadataJob = launch {
                                refreshLiveMetadataInternal(
                                    safeOwner,
                                    baseAssignment,
                                    startReviewIfNeeded = initialPhase == DigitalScreenPhase.AI_ASSISTANT && matchingAi == null && !isRunningHere
                                )
                            }
                        }
                    }
                    DigitalSourceKind.OFFICIAL_LINK_ONLY -> {
                        val isInfo = app.schoolflow.digital.engine.CdzNormalizer.isInformationalStudyMaterial(
                            statusText = baseAssignment.officialStatusText,
                            url = baseAssignment.resolvedLaunchUrl.ifBlank { baseAssignment.officialUrl },
                            challengeId = baseAssignment.challengeId,
                            isFizikonExternal = baseAssignment.isFizikonExternal
                        ) || baseAssignment.providerNote.startsWith("Учебный материал")
                        val shouldAttemptLiveResolve = !isInfo &&
                            DigitalEducationFlags.LIVE_MESH_CDZ_ENABLED &&
                            !baseAssignment.isFizikonExternal &&
                            (baseAssignment.materialUuid.isNotBlank() || baseAssignment.officialUrl.isBlank() || baseAssignment.homeworkEntryStudentId != null)
                        val resolvedLoadState = when {
                            shouldAttemptLiveResolve -> DigitalMaterialLoadState.LOADING
                            isInfo || baseAssignment.isFizikonExternal || baseAssignment.officialUrl.isNotBlank() -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
                            else -> DigitalMaterialLoadState.EMPTY_MATERIALS
                        }
                        val resolvedLoadMsg = when {
                            shouldAttemptLiveResolve -> ""
                            isInfo -> "Этот материал предназначен для изучения. Интерактивный тест отсутствует."
                            else -> baseAssignment.providerNote
                        }
                        _uiState.value = DigitalAssignmentUiState(
                            loading = false,
                            serverBusy = shouldAttemptLiveResolve,
                            assignment = baseAssignment,
                            session = updatedSession,
                            phase = DigitalScreenPhase.RUNNER,
                            requestedMode = mode,
                            loadState = resolvedLoadState,
                            loadMessage = resolvedLoadMsg,
                            ownerKey = safeOwner
                        )
                        if (isInfo) {
                            cdzStateStore.dispatch(
                                app.schoolflow.digital.engine.CdzEvent.LoadFailed(
                                    baseAssignment.id,
                                    updatedSession.sessionEpoch,
                                    app.schoolflow.digital.engine.CdzError.InformationalOnly(resolvedLoadMsg)
                                )
                            )
                        }
                        if (shouldAttemptLiveResolve) {
                            metadataJob = launch {
                                refreshLiveMetadataInternal(safeOwner, baseAssignment)
                            }
                        }
                    }
                    else -> {
                        val hasSupported = baseAssignment.hasSupportedInteractiveQuestions
                        val loadState = when {
                            hasSupported -> DigitalMaterialLoadState.READY
                            baseAssignment.questions.isEmpty() -> DigitalMaterialLoadState.EMPTY_MATERIALS
                            else -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
                        }
                        _uiState.value = DigitalAssignmentUiState(
                            loading = false,
                            assignment = baseAssignment,
                            session = updatedSession,
                            phase = DigitalScreenPhase.RUNNER,
                            requestedMode = mode,
                            loadState = loadState,
                            loadMessage = when (loadState) {
                                DigitalMaterialLoadState.EMPTY_MATERIALS -> "В этом задании нет интерактивных вопросов."
                                DigitalMaterialLoadState.UNSUPPORTED_FORMAT -> "Формат задания пока не поддерживается."
                                else -> ""
                            },
                            ownerKey = safeOwner
                        )
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _uiState.value = DigitalAssignmentUiState(
                    loading = false,
                    error = DelayedSubmitTimer.sanitizeUserMessage(err.message, "Не удалось открыть задание"),
                    ownerKey = safeOwner
                )
            }
        }
    }

    /**
     * Switches between Solo / AI Hints / Full AI Assistant seamlessly.
     * Preserves ALL entered answers, current question index, hints, and server attempt ID.
     * NEVER creates a new server attempt.
     */
    fun switchMode(newMode: DigitalExecutionMode, delayedSubmitDurationSeconds: Int? = null) {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        if (assignment.sourceKind == DigitalSourceKind.MESH_LIVE && state.session?.isCurrentAttemptFinished(assignment) == true) return
        val currentMode = state.activeMode
        val samePhase = (newMode == DigitalExecutionMode.AI_FULL_REVIEW) == (state.phase == DigitalScreenPhase.AI_ASSISTANT)
        if (currentMode == newMode && samePhase && delayedSubmitDurationSeconds == null) {
            return
        }
        viewModelScope.launch {
            var updatedSession = repository.updateProgress(state.ownerKey, assignment.id) { p ->
                p.copy(mode = newMode)
            }
            if (newMode == DigitalExecutionMode.AI_FULL_REVIEW && delayedSubmitDurationSeconds != null) {
                val alreadySolved = updatedSession.aiResult != null && !_uiState.value.aiRunState.isRunning
                updatedSession = repository.setDelayedSubmitPreference(
                    ownerKey = state.ownerKey,
                    assignmentId = assignment.id,
                    durationSeconds = delayedSubmitDurationSeconds,
                    startCountdownNow = alreadySolved && delayedSubmitDurationSeconds > 0
                )
            }
            val blockedNoQuestions = state.loadState == DigitalMaterialLoadState.EMPTY_MATERIALS ||
                state.loadState == DigitalMaterialLoadState.UNSUPPORTED_FORMAT
            val nextPhase = when (newMode) {
                DigitalExecutionMode.AI_FULL_REVIEW -> {
                    when {
                        assignment.hasSupportedInteractiveQuestions -> DigitalScreenPhase.AI_ASSISTANT
                        blockedNoQuestions -> DigitalScreenPhase.RUNNER
                        assignment.sourceKind == DigitalSourceKind.MESH_LIVE -> DigitalScreenPhase.ATTEMPT_CHOICE
                        else -> DigitalScreenPhase.RUNNER
                    }
                }
                DigitalExecutionMode.SOLO,
                DigitalExecutionMode.AI_HINTS -> {
                    if (assignment.hasSupportedInteractiveQuestions || blockedNoQuestions || assignment.sourceKind != DigitalSourceKind.MESH_LIVE) {
                        DigitalScreenPhase.RUNNER
                    } else {
                        DigitalScreenPhase.ATTEMPT_CHOICE
                    }
                }
            }
            val needsAutoStart = newMode == DigitalExecutionMode.AI_FULL_REVIEW &&
                assignment.hasSupportedInteractiveQuestions &&
                updatedSession.aiResult == null &&
                !_uiState.value.aiRunState.isRunning

            val nextRunState = if (newMode == DigitalExecutionMode.AI_FULL_REVIEW && updatedSession.aiResult != null && !_uiState.value.aiRunState.isRunning) {
                DigitalAiRunState.fromSnapshot(assignment.questions, updatedSession.aiResult)
            } else {
                _uiState.value.aiRunState
            }

            _uiState.update {
                it.copy(
                    session = updatedSession,
                    requestedMode = newMode,
                    phase = nextPhase,
                    aiRunState = nextRunState,
                    notice = if (newMode == DigitalExecutionMode.AI_FULL_REVIEW && !assignment.hasSupportedInteractiveQuestions && !blockedNoQuestions && assignment.sourceKind == DigitalSourceKind.MESH_LIVE) {
                        "Сначала начните попытку, чтобы загрузить вопросы для ИИ-ассистента."
                    } else null
                )
            }
            if (needsAutoStart) {
                startFullAiReview()
            }
        }
    }

    private fun classifyError(err: Throwable): DigitalMaterialLoadState {
        val cdzErr = app.schoolflow.digital.engine.CdzErrorHandler.classify(err)
        app.schoolflow.digital.engine.CdzErrorHandler.recordDiagnostic(cdzErr, _uiState.value.assignment?.id)
        return app.schoolflow.digital.engine.CdzErrorHandler.toLoadState(cdzErr)
    }

    private suspend fun refreshLiveMetadataInternal(
        ownerKey: String,
        assignment: DigitalAssignment,
        startReviewIfNeeded: Boolean = false
    ) {
        val metaRes = repository.refreshLiveMetadata(ownerKey, assignment)
        val current = _uiState.value
        if (current.ownerKey != ownerKey || current.assignment?.id != assignment.id) return
        metaRes.onSuccess { (live, session) ->
            val unsupportedQuestionsOnly = live.questions.isNotEmpty() && !live.hasSupportedInteractiveQuestions &&
                !live.needsQuestionRefresh
            val explicitEmpty = !live.hasSupportedInteractiveQuestions && live.declaredQuestionCount == 0
            val resolvedState = when {
                live.requiresEomAuth -> DigitalMaterialLoadState.AUTH_ERROR
                live.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY || unsupportedQuestionsOnly -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
                explicitEmpty -> DigitalMaterialLoadState.EMPTY_MATERIALS
                else -> DigitalMaterialLoadState.READY
            }
            val resolvedMessage = when {
                resolvedState == DigitalMaterialLoadState.EMPTY_MATERIALS -> "В этом задании нет интерактивных вопросов."
                resolvedState == DigitalMaterialLoadState.UNSUPPORTED_FORMAT && unsupportedQuestionsOnly -> "Формат задания пока не поддерживается."
                resolvedState != DigitalMaterialLoadState.READY -> live.providerNote
                else -> ""
            }
            _uiState.update { cur ->
                val targetPhase = when {
                    live.requiresEomAuth && !session.canResumeMeshAttempt(live) -> DigitalScreenPhase.ATTEMPT_CHOICE
                    live.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY ||
                        unsupportedQuestionsOnly ||
                        explicitEmpty -> DigitalScreenPhase.RUNNER
                    live.sourceKind == DigitalSourceKind.MESH_LIVE && !session.canResumeMeshAttempt(live) -> DigitalScreenPhase.ATTEMPT_CHOICE
                    else -> cur.phase
                }
                cur.copy(
                    serverBusy = false,
                    assignment = live,
                    session = session,
                    phase = targetPhase,
                    historyEntries = live.attemptHistory,
                    loadState = resolvedState,
                    loadMessage = resolvedMessage,
                    notice = if (live.requiresEomAuth) live.providerNote else cur.notice
                )
            }
            val cdzEpoch = session.sessionEpoch
            when {
                live.requiresEomAuth -> cdzStateStore.dispatch(
                    app.schoolflow.digital.engine.CdzEvent.LoadFailed(
                        live.id, cdzEpoch,
                        app.schoolflow.digital.engine.CdzError.SessionExpired(live.providerNote.ifBlank { "Сессия МЭШ истекла или доступ ограничен." })
                    )
                )
                live.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY && live.officialStatusText.equals("Изучить", ignoreCase = true) -> cdzStateStore.dispatch(
                    app.schoolflow.digital.engine.CdzEvent.LoadFailed(
                        live.id, cdzEpoch,
                        app.schoolflow.digital.engine.CdzError.InformationalOnly(resolvedMessage.ifBlank { "Учебный материал для изучения — интерактивный тест отсутствует." })
                    )
                )
                live.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY || unsupportedQuestionsOnly -> cdzStateStore.dispatch(
                    app.schoolflow.digital.engine.CdzEvent.LoadFailed(
                        live.id, cdzEpoch,
                        app.schoolflow.digital.engine.CdzError.UnsupportedFormat(live.officialUrl, userMessage = resolvedMessage.ifBlank { "Формат задания пока не поддерживается нативно." })
                    )
                )
                explicitEmpty -> cdzStateStore.dispatch(
                    app.schoolflow.digital.engine.CdzEvent.LoadFailed(
                        live.id, cdzEpoch,
                        app.schoolflow.digital.engine.CdzError.EmptyAssignment(resolvedMessage)
                    )
                )
                live.hasSupportedInteractiveQuestions -> cdzStateStore.dispatch(
                    app.schoolflow.digital.engine.CdzEvent.LoadedReady(
                        live.id, cdzEpoch,
                        interactiveCount = live.questions.count { it.isSupportedInteractive() },
                        answeredCount = session.progress.answeredCount
                    )
                )
                else -> cdzStateStore.dispatch(
                    app.schoolflow.digital.engine.CdzEvent.LoadedReady(
                        live.id, cdzEpoch,
                        interactiveCount = (live.declaredQuestionCount ?: 1).coerceAtLeast(1),
                        answeredCount = 0
                    )
                )
            }
            if (startReviewIfNeeded && !live.requiresEomAuth && session.canResumeMeshAttempt(live)) {
                startFullAiReview()
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            val classified = classifyError(err)
            val errMsg = DelayedSubmitTimer.sanitizeUserMessage(
                err.message,
                when (classified) {
                    DigitalMaterialLoadState.NETWORK_ERROR -> "Ошибка сети. Проверьте подключение и повторите попытку."
                    DigitalMaterialLoadState.AUTH_ERROR -> "Сессия МЭШ истекла или доступ ограничен."
                    DigitalMaterialLoadState.PARSE_ERROR -> "Не удалось загрузить данные задания."
                    DigitalMaterialLoadState.EMPTY_MATERIALS -> "Материалы для этого задания не найдены."
                    DigitalMaterialLoadState.UNSUPPORTED_FORMAT -> "Формат задания не поддерживается."
                    else -> "Сервис МЭШ временно недоступен."
                }
            )
            val availability = when (classified) {
                DigitalMaterialLoadState.EMPTY_MATERIALS -> DigitalAvailabilityState.EMPTY
                DigitalMaterialLoadState.UNSUPPORTED_FORMAT -> DigitalAvailabilityState.UNSUPPORTED
                DigitalMaterialLoadState.NETWORK_ERROR,
                DigitalMaterialLoadState.SERVICE_UNAVAILABLE,
                DigitalMaterialLoadState.AUTH_ERROR,
                DigitalMaterialLoadState.PARSE_ERROR -> DigitalAvailabilityState.TRANSIENT_ERROR
                else -> DigitalAvailabilityState.UNVERIFIED
            }
            if (_uiState.value.assignment?.hasSupportedInteractiveQuestions != true) {
                repository.updateAvailability(ownerKey, assignment.id, availability)
            }
            val cdzErr = app.schoolflow.digital.engine.CdzErrorHandler.classify(err)
            cdzStateStore.dispatch(
                app.schoolflow.digital.engine.CdzEvent.LoadFailed(
                    assignmentId = assignment.id,
                    sessionEpoch = _uiState.value.session?.sessionEpoch ?: 0L,
                    error = cdzErr,
                    preserveInProgress = _uiState.value.assignment?.hasSupportedInteractiveQuestions == true,
                    answeredCount = _uiState.value.session?.progress?.answeredCount ?: 0,
                    totalCount = _uiState.value.assignment?.questions?.count { it.isSupportedInteractive() } ?: 0
                )
            )
            _uiState.update { cur ->
                val cachedReady = cur.session?.canResumeMeshAttempt(assignment) == true
                cur.copy(
                    serverBusy = false,
                    assignment = cur.assignment?.copy(requiresEomAuth = classified == DigitalMaterialLoadState.AUTH_ERROR),
                    phase = if (!cachedReady && (classified == DigitalMaterialLoadState.EMPTY_MATERIALS || classified == DigitalMaterialLoadState.UNSUPPORTED_FORMAT)) {
                        DigitalScreenPhase.RUNNER
                    } else cur.phase,
                    loadState = if (cachedReady && classified != DigitalMaterialLoadState.AUTH_ERROR) DigitalMaterialLoadState.READY else classified,
                    loadMessage = if (cachedReady && classified != DigitalMaterialLoadState.AUTH_ERROR) "" else errMsg,
                    notice = if (cachedReady && classified != DigitalMaterialLoadState.AUTH_ERROR) {
                        "Офлайн-режим: показаны сохранённые вопросы и черновики."
                    } else {
                        errMsg
                    }
                )
            }
        }
    }

    fun retryLiveMetadata() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        if (state.serverBusy) return
        _uiState.update {
            it.copy(
                serverBusy = true,
                loadState = DigitalMaterialLoadState.LOADING,
                loadMessage = "",
                notice = null
            )
        }
        metadataJob?.cancel()
        metadataJob = viewModelScope.launch {
            refreshLiveMetadataInternal(state.ownerKey, assignment)
        }
    }

    fun startOrResumeLiveAttempt() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        if (state.serverBusy ||
            assignment.sourceKind != DigitalSourceKind.MESH_LIVE ||
            state.loadState == DigitalMaterialLoadState.LOADING ||
            state.needsMeshLogin ||
            state.loadState == DigitalMaterialLoadState.EMPTY_MATERIALS ||
            state.loadState == DigitalMaterialLoadState.UNSUPPORTED_FORMAT ||
            assignment.declaredQuestionCount == 0 ||
            (assignment.questions.isNotEmpty() && !assignment.hasSupportedInteractiveQuestions && !assignment.needsQuestionRefresh)
        ) return
        // Double-tap guard: never issue parallel start-attempt calls!
        if (!startingAttemptGuard.compareAndSet(false, true)) return
        _uiState.update { it.copy(serverBusy = true, notice = null) }
        viewModelScope.launch {
            try {
                val res = repository.startOrResumeLiveAttempt(state.ownerKey, assignment)
                res.onSuccess { (updatedAssignment, session) ->
                    val oldAttemptId = state.session?.meshAttemptId
                    val newAttemptId = session.meshAttemptId
                    val startedFreshAttempt = oldAttemptId != null && oldAttemptId > 0L && oldAttemptId != newAttemptId
                    if (startedFreshAttempt) {
                        // Immediately invalidate any running/stale AI job from the earlier attempt!
                        cancelAiAnalysis(assignment.id)
                        aiAssistant.clearCacheForAttempt(state.ownerKey, assignment.id, newAttemptId)
                    }
                    val hasSupported = updatedAssignment.hasSupportedInteractiveQuestions
                    val startPhase = if (hasSupported && state.activeMode == DigitalExecutionMode.AI_FULL_REVIEW) {
                        DigitalScreenPhase.AI_ASSISTANT
                    } else {
                        DigitalScreenPhase.RUNNER
                    }
                    val nextLoadState = when {
                        hasSupported -> DigitalMaterialLoadState.READY
                        updatedAssignment.questions.isEmpty() -> DigitalMaterialLoadState.EMPTY_MATERIALS
                        else -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
                    }
                    val nextLoadMessage = when (nextLoadState) {
                        DigitalMaterialLoadState.EMPTY_MATERIALS -> "В этом задании нет интерактивных вопросов."
                        DigitalMaterialLoadState.UNSUPPORTED_FORMAT -> "Формат задания пока не поддерживается."
                        else -> ""
                    }
                    val matchingAi = session.matchingAiResultForCurrentAttempt()
                    _uiState.update {
                        it.copy(
                            serverBusy = false,
                            assignment = updatedAssignment,
                            session = session,
                            phase = startPhase,
                            loadState = nextLoadState,
                            loadMessage = nextLoadMessage,
                            aiRunState = if (startedFreshAttempt) {
                                DigitalAiRunState(totalCount = updatedAssignment.questions.size)
                            } else if (matchingAi != null) {
                                DigitalAiRunState.fromSnapshot(updatedAssignment.questions, matchingAi)
                            } else {
                                it.aiRunState
                            },
                            notice = if (!hasSupported) null else if (startedFreshAttempt) {
                                "Начата новая попытка: ${updatedAssignment.questions.size} ${_questionWord(updatedAssignment.questions.size)}."
                            } else {
                                "Загружено ${updatedAssignment.questions.size} ${_questionWord(updatedAssignment.questions.size)} из МЭШ."
                            }
                        )
                    }
                    if (startPhase == DigitalScreenPhase.AI_ASSISTANT && (startedFreshAttempt || matchingAi == null)) {
                        startFullAiReview()
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    val classified = classifyError(err)
                    val availability = when (classified) {
                        DigitalMaterialLoadState.EMPTY_MATERIALS -> DigitalAvailabilityState.EMPTY
                        DigitalMaterialLoadState.UNSUPPORTED_FORMAT -> DigitalAvailabilityState.UNSUPPORTED
                        DigitalMaterialLoadState.NETWORK_ERROR,
                        DigitalMaterialLoadState.SERVICE_UNAVAILABLE,
                        DigitalMaterialLoadState.AUTH_ERROR,
                        DigitalMaterialLoadState.PARSE_ERROR -> DigitalAvailabilityState.TRANSIENT_ERROR
                        else -> DigitalAvailabilityState.UNVERIFIED
                    }
                    if (!assignment.hasSupportedInteractiveQuestions) {
                        repository.updateAvailability(state.ownerKey, assignment.id, availability)
                    }
                    val safeMsg = DelayedSubmitTimer.sanitizeUserMessage(err.message, "Не удалось начать попытку.")
                    _uiState.update { cur ->
                        val needsAuth = classified == DigitalMaterialLoadState.AUTH_ERROR
                        cur.copy(
                            serverBusy = false,
                            assignment = cur.assignment?.copy(requiresEomAuth = needsAuth),
                            phase = if (classified == DigitalMaterialLoadState.EMPTY_MATERIALS || classified == DigitalMaterialLoadState.UNSUPPORTED_FORMAT) {
                                DigitalScreenPhase.RUNNER
                            } else cur.phase,
                            loadState = classified,
                            loadMessage = safeMsg,
                            notice = safeMsg
                        )
                    }
                }
            } finally {
                startingAttemptGuard.set(false)
            }
        }
    }

    fun loadAttemptHistory() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        if (state.historyLoading) return
        _uiState.update { it.copy(historyLoading = true) }
        viewModelScope.launch {
            val res = repository.loadAttemptHistory(state.ownerKey, assignment)
            res.onSuccess { entries ->
                _uiState.update { it.copy(historyLoading = false, historyEntries = entries) }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _uiState.update {
                    it.copy(historyLoading = false).afterLiveFailure(err, "Не удалось загрузить историю попыток.")
                }
            }
        }
    }

    fun openOfficialAttemptResult(attemptId: Long) {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        if (state.serverBusy) return
        val cached = state.session?.officialResult?.takeIf { it.attemptId == attemptId }
        if (cached != null) {
            _uiState.update { it.copy(phase = DigitalScreenPhase.OFFICIAL_RESULT, notice = null) }
            return
        }
        _uiState.update { it.copy(serverBusy = true, notice = null) }
        viewModelScope.launch {
            val res = repository.loadOfficialResult(state.ownerKey, assignment, attemptId)
            res.onSuccess { (_, session) ->
                _uiState.update {
                    it.copy(
                        serverBusy = false,
                        session = session,
                        phase = DigitalScreenPhase.OFFICIAL_RESULT
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _uiState.update {
                    it.copy(serverBusy = false).afterLiveFailure(err, "Не удалось загрузить официальный результат.")
                }
            }
        }
    }

    fun setPhase(phase: DigitalScreenPhase) {
        _uiState.update { it.copy(phase = phase, notice = null) }
    }

    fun navigateToQuestion(index: Int) {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        if (assignment.questions.isEmpty()) return
        val clamped = index.coerceIn(0, assignment.questions.lastIndex)
        viewModelScope.launch {
            val next = progressManager.saveCurrentQuestionIndex(
                ownerKey = state.ownerKey,
                assignmentId = assignment.id,
                index = index,
                questionCount = assignment.questions.size
            )
            _uiState.update { it.copy(session = next, hintError = null) }
        }
    }

    private val answerDraftSeq = java.util.concurrent.atomic.AtomicLong(0L)

    fun updateAnswer(questionId: String, answer: DigitalAnswer) {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val seq = answerDraftSeq.incrementAndGet()
        // Update in-memory UI state SYNCHRONOUSLY so fast typing never loses/scrambles characters
        // behind async JSON disk writes.
        val optimisticSession = state.session?.let { cur ->
            val updated = cur.copy(
                serverSyncedQuestionIds = cur.serverSyncedQuestionIds - questionId,
                progress = cur.progress.copy(
                    answers = cur.progress.answers + (questionId to answer),
                    checkedFeedback = cur.progress.checkedFeedback - questionId,
                    updatedAtEpochMs = System.currentTimeMillis()
                )
            )
            _uiState.update { it.copy(session = updated) }
            cdzStateStore.dispatch(
                app.schoolflow.digital.engine.CdzEvent.ProgressChanged(
                    assignmentId = assignment.id,
                    sessionEpoch = updated.sessionEpoch,
                    answeredCount = progressManager.computeAnsweredCount(updated, assignment.questions),
                    totalCount = assignment.questions.size
                )
            )
            updated
        }
        viewModelScope.launch {
            val next = progressManager.saveAnswerDraft(
                ownerKey = state.ownerKey,
                assignmentId = assignment.id,
                questionId = questionId,
                answer = answer
            )
            // Never let an older async disk write overwrite a newer in-memory keystroke!
            if (answerDraftSeq.get() == seq) {
                _uiState.update { it.copy(session = next) }
                if (optimisticSession == null) {
                    cdzStateStore.dispatch(
                        app.schoolflow.digital.engine.CdzEvent.ProgressChanged(
                            assignmentId = assignment.id,
                            sessionEpoch = next.sessionEpoch,
                            answeredCount = progressManager.computeAnsweredCount(next, assignment.questions),
                            totalCount = assignment.questions.size
                        )
                    )
                }
            }
        }
    }

    fun checkCurrentAnswer() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val question = state.currentQuestion ?: return
        val answer = state.session?.progress?.answers?.get(question.id) ?: DigitalAnswer.Empty
        val feedback = DigitalAssignmentValidator.checkAgainstReference(question, answer)
            ?: run {
                val fmt = DigitalAssignmentValidator.validateAnswerFormat(question, answer)
                DigitalCheckFeedback(
                    isCorrect = fmt.isValid,
                    message = fmt.reason ?: "Формат ответа корректен. Сохраните его и завершите попытку для проверки.",
                    official = false
                )
            }
        viewModelScope.launch {
            val next = repository.updateProgress(state.ownerKey, assignment.id) { progress ->
                progress.copy(checkedFeedback = progress.checkedFeedback + (question.id to feedback))
            }
            _uiState.update { it.copy(session = next) }
        }
    }

    fun saveCurrentAnswerToServer() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        if (state.session?.isCurrentAttemptFinished(assignment) == true) return
        val question = state.currentQuestion ?: return
        val attemptId = state.session?.meshAttemptId ?: assignment.attemptId ?: return
        if (assignment.sourceKind != DigitalSourceKind.MESH_LIVE || state.serverBusy) return
        val rawAnswer = state.session?.progress?.answers?.get(question.id) ?: DigitalAnswer.Empty
        // If user keeps the default order shown in ORDERING, allow Save directly without requiring a dummy swap.
        val answer = if (rawAnswer is DigitalAnswer.Empty &&
            question.type == DigitalQuestionType.ORDERING &&
            question.orderingItems.isNotEmpty() &&
            question.orderGroups.isEmpty()
        ) {
            DigitalAnswer.Ordering(question.orderingItems.map { it.id })
        } else {
            rawAnswer
        }
        val fmt = DigitalAssignmentValidator.validateAnswerFormat(question, answer)
        if (!fmt.isValid) {
            _uiState.update { it.copy(notice = fmt.reason ?: "Введите корректный ответ перед сохранением.") }
            return
        }
        _uiState.update { it.copy(serverBusy = true, notice = null) }
        viewModelScope.launch {
            val res = repository.syncAnswerToServer(state.ownerKey, assignment, attemptId, question, answer)
            res.onSuccess { session ->
                _uiState.update {
                    it.copy(
                        serverBusy = false,
                        session = session,
                        notice = "Ответ сохранён в МЭШ."
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _uiState.update {
                    it.copy(serverBusy = false).afterLiveFailure(err, "Не удалось сохранить ответ. Черновик остаётся на устройстве.")
                }
            }
        }
    }

    /**
     * Finalizes an official МЭШ attempt strictly after explicit user confirmation.
     * Single source of truth: re-reads authoritative repository session, promotes validated
     * matching-attempt AI proposals into progress.answers when missing, uploads every valid
     * unsynced answer for THIS attempt, verifies completeness, and NEVER deletes answers on failure.
     */
    fun finishOfficialAttempt() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val authoritativeSession = repository.getCurrentSession(state.ownerKey, assignment.id) ?: state.session ?: return
        if (authoritativeSession.isCurrentAttemptFinished(assignment)) return
        val attemptId = authoritativeSession.meshAttemptId ?: assignment.attemptId ?: return
        val attemptEpoch = authoritativeSession.sessionEpoch
        if (assignment.sourceKind != DigitalSourceKind.MESH_LIVE || !DigitalEducationFlags.OFFICIAL_RESULT_SUBMIT_ENABLED) return
        if (!completingAttemptGuard.compareAndSet(false, true)) return
        _uiState.update { it.copy(serverBusy = true, notice = null) }
        viewModelScope.launch {
            try {
                cancelAiAnalysis(assignment.id)
                val doneRes = repository.finalizeAttemptFromUnifiedState(
                    ownerKey = state.ownerKey,
                    assignment = assignment,
                    attemptId = attemptId,
                    attemptEpoch = attemptEpoch
                )
                doneRes.onSuccess { (official, session) ->
                    cdzStateStore.dispatch(
                        app.schoolflow.digital.engine.CdzEvent.SubmitSucceeded(
                            assignmentId = assignment.id,
                            sessionEpoch = session.sessionEpoch,
                            isOfficial = true,
                            scoreText = official?.scoreText
                        )
                    )
                    _uiState.update {
                        it.copy(
                            serverBusy = false,
                            assignment = session.cachedAssignment ?: assignment.copy(officialCompleted = true, officialAttempt = official),
                            session = session,
                            phase = if (official != null) DigitalScreenPhase.OFFICIAL_RESULT else DigitalScreenPhase.ATTEMPT_CHOICE,
                            notice = if (official != null) "Попытка завершена. Получен официальный результат МЭШ."
                            else "Попытка завершена. Результат появится в истории."
                        )
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    val refreshed = repository.getCurrentSession(state.ownerKey, assignment.id) ?: authoritativeSession
                    cdzStateStore.dispatch(
                        app.schoolflow.digital.engine.CdzEvent.SubmitFailed(
                            assignmentId = assignment.id,
                            sessionEpoch = refreshed.sessionEpoch,
                            error = app.schoolflow.digital.engine.CdzErrorHandler.classify(err),
                            answeredCount = progressManager.computeAnsweredCount(refreshed, assignment.questions),
                            totalCount = assignment.questions.size
                        )
                    )
                    _uiState.update {
                        it.copy(serverBusy = false, session = refreshed).afterLiveFailure(
                            err, "МЭШ не подтвердила завершение. Проверьте историю попыток перед повторной отправкой."
                        )
                    }
                }
            } finally {
                completingAttemptGuard.set(false)
            }
        }
    }

    fun requestHint(
        action: HintAction,
        difficulty: HintDifficulty,
        customQuestion: String = "",
        imagePaths: List<String> = emptyList()
    ) {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val question = state.currentQuestion ?: return
        val answer = state.session?.progress?.answers?.get(question.id) ?: DigitalAnswer.Empty
        _uiState.update { it.copy(hintBusy = true, hintError = null) }
        viewModelScope.launch {
            val result = aiAssistant.requestHint(
                subjectName = assignment.subjectName,
                question = question,
                action = action,
                difficulty = difficulty,
                userAnswer = answer,
                customQuestion = customQuestion,
                imagePaths = imagePaths
            )
            result.onSuccess { text ->
                val entry = DigitalHintEntry(
                    id = UUID.randomUUID().toString(),
                    questionId = question.id,
                    action = action,
                    difficulty = difficulty,
                    responseText = text,
                    createdAtEpochMs = System.currentTimeMillis()
                )
                val updated = repository.appendHint(state.ownerKey, assignment.id, entry)
                _uiState.update { it.copy(session = updated, hintBusy = false) }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _uiState.update {
                    it.copy(
                        hintBusy = false,
                        hintError = DelayedSubmitTimer.sanitizeUserMessage(err.message, "Не удалось получить подсказку")
                    )
                }
            }
        }
    }

    fun askAdHocQuestion(rawText: String, imagePaths: List<String> = emptyList()) {
        val state = _uiState.value
        val subjectName = state.assignment?.subjectName ?: "Предмет"
        _uiState.update { it.copy(hintBusy = true, hintError = null) }
        viewModelScope.launch {
            aiAssistant.analyzeAdHocText(subjectName, rawText, imagePaths)
                .onSuccess { text -> _uiState.update { it.copy(adHocAiResponse = text, hintBusy = false) } }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    _uiState.update { it.copy(hintBusy = false, hintError = DelayedSubmitTimer.sanitizeUserMessage(err.message, "Не удалось выполнить разбор")) }
                }
        }
    }

    fun startFullAiReview() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val session = repository.getCurrentSession(state.ownerKey, assignment.id) ?: state.session ?: return
        if (!DigitalEducationFlags.AI_FULL_REVIEW_ENABLED) return
        if (!assignment.hasSupportedInteractiveQuestions) {
            val blocked = state.loadState == DigitalMaterialLoadState.EMPTY_MATERIALS ||
                state.loadState == DigitalMaterialLoadState.UNSUPPORTED_FORMAT
            _uiState.update {
                it.copy(
                    phase = if (!blocked && assignment.sourceKind == DigitalSourceKind.MESH_LIVE) DigitalScreenPhase.ATTEMPT_CHOICE else DigitalScreenPhase.RUNNER,
                    notice = when {
                        blocked -> it.notice
                        assignment.sourceKind == DigitalSourceKind.MESH_LIVE -> "Сначала начните попытку, чтобы загрузить реальные вопросы МЭШ."
                        else -> "У этого материала нет загруженного списка вопросов — вставьте текст вопроса."
                    }
                )
            }
            return
        }
        if (activeJobFor(assignment.id) != null) return
        val token = ActiveRunToken(
            ownerKey = state.ownerKey,
            assignmentId = assignment.id,
            attemptId = session.meshAttemptId,
            sessionEpoch = session.sessionEpoch,
            runId = runIdCounter.incrementAndGet()
        )
        tokenRefFor(assignment.id).set(token)
        val initialStatuses = assignment.questions.associate { it.id to DigitalQuestionAiStatus.PENDING }
        _uiState.update {
            it.copy(
                phase = DigitalScreenPhase.AI_ASSISTANT,
                aiRunState = DigitalAiRunState(
                    stage = DigitalAiStage.LOADING_ASSIGNMENT,
                    totalCount = assignment.questions.size,
                    questionStatuses = initialStatuses
                )
            )
        }
        val job = viewModelScope.launch {
            try {
                val completedFlag = AtomicBoolean(false)
                val res = aiAssistant.analyzeAssignment(
                    assignment = assignment,
                    ownerKey = token.ownerKey,
                    attemptId = token.attemptId,
                    onQuestionResult = { partialResult ->
                        viewModelScope.launch {
                            aiSaveMutex.withLock {
                                if (!completedFlag.get() && tokenRefFor(token.assignmentId).get() == token) {
                                    val doneCount = partialResult.analyses.count { it.resolvedStatus() == DigitalQuestionAiStatus.COMPLETED }
                                    val updated = repository.saveAiResult(
                                        ownerKey = token.ownerKey,
                                        assignmentId = token.assignmentId,
                                        result = partialResult.copy(attemptId = token.attemptId),
                                        expectedSessionEpoch = token.sessionEpoch,
                                        expectedAttemptId = token.attemptId,
                                        activeRunRunning = true,
                                        activeRunProcessedCount = doneCount,
                                        activeRunQuestionCount = assignment.questions.size,
                                        sessionStatusText = "Обработано $doneCount из ${assignment.questions.size}"
                                    )
                                    if (isTokenCurrentForUi(token)) {
                                        _uiState.update { it.copy(session = updated) }
                                    }
                                }
                            }
                        }
                    },
                    imageFileLoader = { url -> repository.loadAuthorizedMediaFilePath(token.ownerKey, url) },
                    onProgress = { progress ->
                        if (!completedFlag.get() && isTokenCurrentForUi(token)) {
                            _uiState.update { it.copy(aiRunState = progress) }
                        }
                    }
                )
                completedFlag.set(true)
                res.onSuccess { finalResult ->
                    val stamped = finalResult.copy(attemptId = token.attemptId)
                    val finalRunState = DigitalAiRunState.fromSnapshot(assignment.questions, stamped)
                    val updated = aiSaveMutex.withLock {
                        if (tokenRefFor(token.assignmentId).get() == token) {
                            repository.saveAiResult(
                                ownerKey = token.ownerKey,
                                assignmentId = token.assignmentId,
                                result = stamped,
                                startDelayCountdownFromMs = System.currentTimeMillis(),
                                expectedSessionEpoch = token.sessionEpoch,
                                expectedAttemptId = token.attemptId,
                                activeRunRunning = false,
                                activeRunProcessedCount = finalRunState.completedCount,
                                activeRunQuestionCount = assignment.questions.size,
                                sessionStatusText = finalRunState.summaryBannerText(assignment.questions.size)
                            )
                        } else {
                            null
                        }
                    }
                    if (isTokenCurrentForUi(token) && updated != null) {
                        _uiState.update {
                            it.copy(
                                session = updated,
                                phase = DigitalScreenPhase.AI_ASSISTANT,
                                aiRunState = finalRunState
                            )
                        }
                    }
                }.onFailure { err ->
                    if (tokenRefFor(token.assignmentId).get() == token) {
                        val failedState = DigitalAiRunState.fromSnapshot(
                            questions = assignment.questions,
                            result = repository.getCurrentSession(token.ownerKey, token.assignmentId)?.matchingAiResultForCurrentAttempt(),
                            stageOverride = DigitalAiStage.ERROR,
                            errorMessage = DelayedSubmitTimer.sanitizeUserMessage(err.message, "Не удалось завершить разбор")
                        )
                        repository.setSessionMinimizedState(
                            ownerKey = token.ownerKey,
                            assignmentId = token.assignmentId,
                            sessionActive = true,
                            isMinimized = repository.getCurrentSession(token.ownerKey, token.assignmentId)?.isMinimized ?: false,
                            statusText = failedState.summaryBannerText(assignment.questions.size),
                            processedCount = failedState.completedCount,
                            totalCount = assignment.questions.size,
                            isRunning = false
                        )
                        if (isTokenCurrentForUi(token)) {
                            _uiState.update { it.copy(aiRunState = failedState) }
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (tokenRefFor(token.assignmentId).get() == token) {
                    val existing = repository.getCurrentSession(token.ownerKey, token.assignmentId)
                    val cancelledState = DigitalAiRunState.fromSnapshot(
                        questions = assignment.questions,
                        result = existing?.matchingAiResultForCurrentAttempt(),
                        stageOverride = DigitalAiStage.CANCELLED
                    ).copy(currentQuestionStep = "Обработка остановлена")
                    if (isTokenCurrentForUi(token)) {
                        _uiState.update { it.copy(aiRunState = cancelledState) }
                    }
                }
            } finally {
                if (activeAiJobs[token.assignmentId]?.first == token) {
                    activeAiJobs.remove(token.assignmentId)
                }
            }
        }
        activeAiJobs[assignment.id] = token to job
    }

    /** Re-runs AI analysis ONLY for FAILED / NEEDS_REVIEW / PENDING questions, preserving COMPLETED answers. */
    fun retryProblemQuestions() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val session = repository.getCurrentSession(state.ownerKey, assignment.id) ?: state.session ?: return
        if (activeJobFor(assignment.id) != null || state.aiRunState.isRunning) return
        val existingAnalyses = session.matchingAiResultForCurrentAttempt()?.analyses.orEmpty()
        val byId = existingAnalyses.associateBy { it.questionId }
        val problemIds = assignment.questions
            .filter { q -> byId[q.id]?.resolvedStatus() != DigitalQuestionAiStatus.COMPLETED }
            .mapTo(linkedSetOf()) { it.id }
        if (problemIds.isEmpty()) return

        val token = ActiveRunToken(
            ownerKey = state.ownerKey,
            assignmentId = assignment.id,
            attemptId = session.meshAttemptId,
            sessionEpoch = session.sessionEpoch,
            runId = runIdCounter.incrementAndGet()
        )
        tokenRefFor(assignment.id).set(token)
        val job = viewModelScope.launch {
            try {
                val completedFlag = AtomicBoolean(false)
                val res = aiAssistant.analyzeSubset(
                    assignment = assignment,
                    targetQuestionIds = problemIds,
                    existingAnalyses = existingAnalyses,
                    ownerKey = token.ownerKey,
                    attemptId = token.attemptId,
                    onQuestionResult = { partialResult ->
                        viewModelScope.launch {
                            aiSaveMutex.withLock {
                                if (!completedFlag.get() && tokenRefFor(token.assignmentId).get() == token) {
                                    val doneCount = partialResult.analyses.count { it.resolvedStatus() == DigitalQuestionAiStatus.COMPLETED }
                                    val updated = repository.saveAiResult(
                                        ownerKey = token.ownerKey,
                                        assignmentId = token.assignmentId,
                                        result = partialResult.copy(attemptId = token.attemptId),
                                        expectedSessionEpoch = token.sessionEpoch,
                                        expectedAttemptId = token.attemptId,
                                        activeRunRunning = true,
                                        activeRunProcessedCount = doneCount,
                                        activeRunQuestionCount = assignment.questions.size,
                                        sessionStatusText = "Обработано $doneCount из ${assignment.questions.size}"
                                    )
                                    if (isTokenCurrentForUi(token)) {
                                        _uiState.update { it.copy(session = updated) }
                                    }
                                }
                            }
                        }
                    },
                    imageFileLoader = { url -> repository.loadAuthorizedMediaFilePath(token.ownerKey, url) },
                    onProgress = { progress ->
                        if (!completedFlag.get() && isTokenCurrentForUi(token)) {
                            _uiState.update { it.copy(aiRunState = progress) }
                        }
                    }
                )
                completedFlag.set(true)
                res.onSuccess { finalResult ->
                    val stamped = finalResult.copy(attemptId = token.attemptId)
                    val finalRunState = DigitalAiRunState.fromSnapshot(assignment.questions, stamped)
                    val updated = aiSaveMutex.withLock {
                        if (tokenRefFor(token.assignmentId).get() == token) {
                            repository.saveAiResult(
                                ownerKey = token.ownerKey,
                                assignmentId = token.assignmentId,
                                result = stamped,
                                expectedSessionEpoch = token.sessionEpoch,
                                expectedAttemptId = token.attemptId,
                                activeRunRunning = false,
                                activeRunProcessedCount = finalRunState.completedCount,
                                activeRunQuestionCount = assignment.questions.size,
                                sessionStatusText = finalRunState.summaryBannerText(assignment.questions.size)
                            )
                        } else {
                            null
                        }
                    }
                    if (isTokenCurrentForUi(token) && updated != null) {
                        _uiState.update {
                            it.copy(
                                session = updated,
                                aiRunState = finalRunState
                            )
                        }
                    }
                }.onFailure { err ->
                    if (isTokenCurrentForUi(token)) {
                        _uiState.update {
                            it.copy(
                                aiRunState = DigitalAiRunState.fromSnapshot(
                                    questions = assignment.questions,
                                    result = it.session?.matchingAiResultForCurrentAttempt(),
                                    stageOverride = DigitalAiStage.ERROR,
                                    errorMessage = DelayedSubmitTimer.sanitizeUserMessage(err.message, "Не удалось повторить проблемные вопросы")
                                )
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (isTokenCurrentForUi(token)) {
                    _uiState.update {
                        it.copy(
                            aiRunState = DigitalAiRunState.fromSnapshot(
                                questions = assignment.questions,
                                result = it.session?.matchingAiResultForCurrentAttempt(),
                                stageOverride = DigitalAiStage.CANCELLED
                            ).copy(currentQuestionStep = "Обработка остановлена")
                        )
                    }
                }
            } finally {
                if (activeAiJobs[token.assignmentId]?.first == token) {
                    activeAiJobs.remove(token.assignmentId)
                }
            }
        }
        activeAiJobs[assignment.id] = token to job
    }

    /** Re-runs AI analysis for a single question without touching other answers or user edits. */
    fun retrySingleAiQuestion(questionId: String) {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val session = repository.getCurrentSession(state.ownerKey, assignment.id) ?: state.session ?: return
        val question = assignment.questions.firstOrNull { it.id == questionId } ?: return
        if (questionId in state.aiRunState.retryingQuestionIds || state.aiRunState.isRunning) return
        val expectedEpoch = session.sessionEpoch
        val expectedAttempt = session.meshAttemptId
        _uiState.update {
            it.copy(
                aiRunState = it.aiRunState.copy(
                    retryingQuestionIds = it.aiRunState.retryingQuestionIds + questionId
                )
            )
        }
        viewModelScope.launch {
            try {
                val fresh = aiAssistant.retrySingleQuestion(
                    subjectName = assignment.subjectName,
                    question = question,
                    imageFileLoader = { url -> repository.loadAuthorizedMediaFilePath(state.ownerKey, url) },
                    ownerKey = state.ownerKey,
                    assignmentId = assignment.id,
                    attemptId = expectedAttempt
                )
                val currentSession = repository.getCurrentSession(state.ownerKey, assignment.id)
                if (currentSession == null || currentSession.sessionEpoch != expectedEpoch || currentSession.meshAttemptId != expectedAttempt) {
                    return@launch
                }
                val existing = currentSession.matchingAiResultForCurrentAttempt() ?: DigitalAssignmentResult(assignment.id, attemptId = expectedAttempt)
                val replaced = if (existing.analyses.any { it.questionId == questionId }) {
                    existing.analyses.map { if (it.questionId == questionId) fresh else it }
                } else {
                    (existing.analyses + fresh).sortedBy { it.questionIndex }
                }
                val updatedResult = existing.copy(analyses = replaced, attemptId = expectedAttempt)
                val updatedSession = repository.saveAiResult(
                    ownerKey = state.ownerKey,
                    assignmentId = assignment.id,
                    result = updatedResult,
                    expectedSessionEpoch = expectedEpoch,
                    expectedAttemptId = expectedAttempt
                )
                val nextRun = DigitalAiRunState.fromSnapshot(
                    questions = assignment.questions,
                    result = updatedResult,
                    retryingQuestionIds = _uiState.value.aiRunState.retryingQuestionIds - questionId
                )
                if (_uiState.value.assignment?.id == assignment.id && _uiState.value.ownerKey == state.ownerKey) {
                    _uiState.update {
                        it.copy(
                            session = updatedSession,
                            aiRunState = nextRun
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                _uiState.update {
                    it.copy(
                        aiRunState = it.aiRunState.copy(
                            retryingQuestionIds = it.aiRunState.retryingQuestionIds - questionId
                        ),
                        notice = DelayedSubmitTimer.sanitizeUserMessage(err.message, "Не удалось повторить разбор вопроса.")
                    )
                }
            }
        }
    }

    fun cancelAiAnalysis(assignmentId: String? = _uiState.value.assignment?.id) {
        if (assignmentId == null) {
            activeAiJobs.keys.toList().forEach { id ->
                latestRunTokenByAssignment[id]?.set(null)
                activeAiJobs.remove(id)?.second?.cancel()
            }
            return
        }
        tokenRefFor(assignmentId).set(null)
        activeAiJobs.remove(assignmentId)?.second?.cancel()
    }

    fun updateProposedAnswer(questionId: String, newText: String, typedAnswer: DigitalAnswer) {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val existing = state.session?.aiResult ?: return
        val updatedAnalyses = existing.analyses.map { a ->
            if (a.questionId != questionId) a else {
                val q = assignment.questions.firstOrNull { it.id == questionId }
                val valid = q?.let { DigitalAssignmentValidator.validateAnswerFormat(it, typedAnswer).isValid } ?: newText.isNotBlank()
                a.copy(
                    proposedAnswerText = newText,
                    proposedAnswer = typedAnswer,
                    formatValid = valid,
                    needsReview = !valid,
                    uncertaintyReason = if (valid) null else "Проверьте формат исправленного ответа",
                    userEdited = true,
                    status = if (valid) DigitalQuestionAiStatus.COMPLETED else DigitalQuestionAiStatus.NEEDS_REVIEW
                )
            }
        }
        val nextResult = existing.copy(analyses = updatedAnalyses)
        viewModelScope.launch {
            val session = repository.saveAiResult(state.ownerKey, assignment.id, nextResult)
            val nextRun = DigitalAiRunState.fromSnapshot(assignment.questions, nextResult)
            _uiState.update { it.copy(session = session, aiRunState = nextRun) }
        }
    }

    /** Copies validated AI proposals as LOCAL drafts only (never auto-submits to МЭШ). */
    fun applyProposalsToDrafts() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val aiResult = state.session?.aiResult ?: return
        if (!DigitalEducationFlags.PRACTICE_AUTO_APPLY_ENABLED) return
        viewModelScope.launch {
            var applied = 0
            val next = repository.updateProgress(state.ownerKey, assignment.id) { progress ->
                val merged = progress.answers.toMutableMap()
                aiResult.analyses.forEach { a ->
                    if (a.proposedAnswer.isProvided() && a.formatValid) {
                        merged[a.questionId] = a.proposedAnswer
                        applied++
                    }
                }
                progress.copy(answers = merged, mode = DigitalExecutionMode.SOLO)
            }
            _uiState.update {
                it.copy(
                    session = next,
                    requestedMode = DigitalExecutionMode.SOLO,
                    phase = DigitalScreenPhase.RUNNER,
                    notice = if (assignment.sourceKind == DigitalSourceKind.MESH_LIVE) {
                        "Черновики ($applied) перенесены. Проверьте и сохраните ответы."
                    } else {
                        "Ответы ($applied) перенесены в задание."
                    }
                )
            }
        }
    }

    fun confirmReviewedDraftLocally() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val answersHash = state.session?.progress?.answers?.entries
            ?.sortedBy { it.key }
            ?.joinToString("|") { "${it.key}=${it.value}" }
            .orEmpty()
        val aiHash = state.session?.aiResult?.analyses
            ?.joinToString("|") { "${it.questionId}=${it.proposedAnswerText}" }
            .orEmpty()
        val attemptKey = MessageDigest.getInstance("SHA-256")
            .digest("${assignment.id}|$answersHash|$aiHash".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        viewModelScope.launch {
            val recorded = repository.recordConfirmedReviewAttempt(state.ownerKey, assignment.id, attemptKey)
            val refreshed = repository.sessions.value[assignment.id]
            _uiState.update {
                it.copy(
                    session = refreshed,
                    notice = if (recorded) "Проверенный черновик сохранён локально."
                    else "Этот вариант уже был подтверждён ранее."
                )
            }
        }
    }

    fun setDelayedSubmitDuration(durationSeconds: Int) {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val startNow = state.session?.aiResult != null && !state.aiRunState.isRunning && durationSeconds > 0
        viewModelScope.launch {
            val updated = repository.setDelayedSubmitPreference(
                ownerKey = state.ownerKey,
                assignmentId = assignment.id,
                durationSeconds = durationSeconds,
                startCountdownNow = startNow
            )
            _uiState.update { it.copy(session = updated) }
        }
    }

    fun cancelDelayedSubmitTimer() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        viewModelScope.launch {
            val updated = repository.cancelDelayedSubmitTimer(state.ownerKey, assignment.id)
            _uiState.update { it.copy(session = updated) }
        }
    }

    /**
     * Minimizes the active session WITHOUT cancelling any running AI processing or countdown timer.
     * Persists sessionActive/isMinimized metadata so the Tasks banner shows live progress & survives restarts.
     */
    fun minimizeCurrentSession() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        val session = state.session ?: return
        if (session.isCurrentAttemptFinished(assignment)) return
        val running = activeJobFor(assignment.id) != null || state.aiRunState.isRunning
        val snapshot = session.computeUnifiedSnapshot(assignment.questions)
        val processed = if (running || state.aiRunState.completedCount > 0) {
            state.aiRunState.completedCount
        } else {
            snapshot.effectiveFilledCount
        }
        val statusText = when {
            running -> "Идёт обработка"
            (session.delayedSubmitReadyAtEpochMs ?: 0L) > System.currentTimeMillis() -> "Ожидает отправки"
            snapshot.isAllFilled -> "Готово к отправке"
            snapshot.effectiveFilledCount > 0 -> "Черновик"
            else -> "Открыто"
        }
        viewModelScope.launch {
            val updated = cdzSessionManager.minimize(
                ownerKey = state.ownerKey,
                assignment = assignment,
                statusText = statusText,
                processedCount = processed,
                isRunning = running
            )
            if (_uiState.value.assignment?.id == assignment.id && _uiState.value.ownerKey == state.ownerKey) {
                _uiState.update { it.copy(session = updated) }
            }
        }
    }

    /**
     * Stops running AI processing and cancels countdown timer immediately while fixing all current answers
     * in storage so the user can choose to submit current answers or keep the draft.
     */
    fun stopProcessingAndTimerForClose() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        cancelAiAnalysis(assignment.id)
        metadataJob?.cancel()
        viewModelScope.launch {
            val updated = repository.cancelDelayedSubmitTimer(state.ownerKey, assignment.id)
            val saved = repository.setSessionMinimizedState(
                ownerKey = state.ownerKey,
                assignmentId = assignment.id,
                sessionActive = true,
                isMinimized = false,
                statusText = "Остановлено",
                processedCount = updated.computeUnifiedSnapshot(assignment.questions).effectiveFilledCount,
                totalCount = assignment.questions.size,
                isRunning = false
            )
            if (_uiState.value.assignment?.id == assignment.id && _uiState.value.ownerKey == state.ownerKey) {
                _uiState.update {
                    it.copy(
                        session = saved,
                        aiRunState = DigitalAiRunState.fromSnapshot(
                            questions = assignment.questions,
                            result = saved.matchingAiResultForCurrentAttempt(),
                            stageOverride = if (it.aiRunState.isRunning) DigitalAiStage.CANCELLED else it.aiRunState.stage.takeIf { s -> s != DigitalAiStage.IDLE }
                        )
                    )
                }
            }
        }
    }

    /** Closes the assignment as a saved draft: stops processing & timer, clears minimized banner, preserves answers. */
    fun closeAndCancel() {
        val state = _uiState.value
        val assignment = state.assignment ?: return
        cancelAiAnalysis(assignment.id)
        metadataJob?.cancel()
        viewModelScope.launch {
            val updated = cdzSessionManager.closeDraft(state.ownerKey, assignment.id)
            if (_uiState.value.assignment?.id == assignment.id && _uiState.value.ownerKey == state.ownerKey) {
                _uiState.update { it.copy(session = updated) }
            }
        }
    }

    fun clearNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    override fun onCleared() {
        openJob?.cancel()
        metadataJob?.cancel()
        cancelAiAnalysis(null)
        imageMemoryCache.evictAll()
        super.onCleared()
    }
}
