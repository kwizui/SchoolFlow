package app.schoolflow.digital

import android.content.Context
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SchoolRepository
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.digital.engine.toAvailabilityState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Isolated owner-scoped persistence for Digital Education sessions, cached live МЭШ questions,
 * drafts, server-synced question IDs, official results, hints, and AI reviews.
 * Stores state atomically via temp-file + rename under `filesDir/digital_education/` so Room v15
 * remains untouched and no answer is lost across restarts, offline periods, or cancellations.
 */
@Singleton
class DigitalAssignmentRepository internal constructor(
    private val storageRoot: File,
    private val dataSource: DigitalAssignmentDataSource,
    private val schoolRepository: SchoolRepository? = null
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        dataSource: DefaultDigitalAssignmentDataSource,
        schoolRepository: SchoolRepository
    ) : this(File(context.filesDir, "digital_education"), dataSource, schoolRepository)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    private val ioMutex = Mutex()
    private var loadedOwnerKey: String? = null
    private val _sessions = MutableStateFlow<Map<String, DigitalAssignmentSession>>(emptyMap())
    val sessions: StateFlow<Map<String, DigitalAssignmentSession>> = _sessions.asStateFlow()
    private val _lastDelayDurationSeconds = MutableStateFlow(0)
    val lastDelayDurationSeconds: StateFlow<Int> = _lastDelayDurationSeconds.asStateFlow()

    val classificationCoordinator = app.schoolflow.digital.engine.CdzClassificationCoordinator()
    val classifications: StateFlow<Map<String, app.schoolflow.digital.engine.CdzContentClassification>> =
        classificationCoordinator.classifications

    suspend fun ensureLoaded(ownerKey: String) {
        val safeOwner = ownerKey.ifBlank { "local" }
        ioMutex.withLock {
            ensureLoadedLocked(safeOwner)
        }
    }

    private suspend fun ensureLoadedLocked(safeOwner: String) {
        if (loadedOwnerKey == safeOwner) return
        val payload = withContext(Dispatchers.IO) { readPayload(safeOwner) }
        loadedOwnerKey = safeOwner
        _sessions.value = payload.sessions
        _lastDelayDurationSeconds.value = payload.lastDelayDurationSeconds.coerceIn(0, DelayedSubmitTimer.MAX_DURATION_SECONDS)
        // Seed centralized classifier cache from persisted session results (zero network calls on restart!).
        payload.sessions.values.forEach { session ->
            val cached = session.cachedClassification ?: return@forEach
            if (cached !is app.schoolflow.digital.engine.CdzContentClassification.Loading) {
                val url = session.cachedAssignment?.resolvedLaunchUrl.orEmpty()
                    .ifBlank { session.cachedAssignment?.officialUrl.orEmpty() }
                val key = session.cachedAssignment?.challengeId?.takeIf(String::isNotBlank)?.let { "challenge:$it" }
                    ?: MeshCdzApiClient.extractMaterialUuidFromUrl(url)?.let { "cms:${it.lowercase()}" }
                    ?: session.assignmentId
                classificationCoordinator.seed(key, cached, ownerKey = safeOwner)
            }
        }
    }

    suspend fun classifyMaterial(
        ownerKey: String,
        material: StudyMaterialEntity,
        forceRefresh: Boolean = false
    ): app.schoolflow.digital.engine.CdzContentClassification {
        val safeOwner = ownerKey.ifBlank { "local" }
        ensureLoaded(safeOwner)
        val fp = app.schoolflow.digital.engine.CdzContentClassifier.fingerprint(material)
        val canonical = app.schoolflow.digital.engine.CdzContentClassifier.canonicalKey(material)
        val matchingSession = _sessions.value.values.firstOrNull { s ->
            s.assignmentId == "cdz:${material.id}" ||
                (s.cachedAssignment?.materialUuid?.isNotBlank() == true &&
                    canonical == "cms:${s.cachedAssignment.materialUuid.lowercase()}") ||
                (s.cachedAssignment?.challengeId?.isNotBlank() == true &&
                    canonical == "challenge:${s.cachedAssignment.challengeId}")
        }
        val persisted = matchingSession?.cachedClassification
        val isStaleUnresolvedUnsupported = persisted is app.schoolflow.digital.engine.CdzContentClassification.Unsupported &&
            persisted.rawType in setOf("CDZ", "challenge_ref", "test_spec_ref") &&
            (System.currentTimeMillis() - (matchingSession.lastAvailabilityCheckedAtMs)) > 15L * 60L * 1000L
        if (!forceRefresh &&
            persisted != null &&
            persisted !is app.schoolflow.digital.engine.CdzContentClassification.Loading &&
            persisted !is app.schoolflow.digital.engine.CdzContentClassification.Error &&
            !isStaleUnresolvedUnsupported &&
            matchingSession.cachedClassificationFingerprint == fp
        ) {
            classificationCoordinator.seed(canonical, persisted, ownerKey = safeOwner)
            return persisted
        }
        val result = classificationCoordinator.classifyOnce(
            ownerKey = safeOwner,
            material = material,
            forceRefresh = forceRefresh
        ) {
            dataSource.classifyMaterialContent(safeOwner, material, matchingSession)
        }
        if (result !is app.schoolflow.digital.engine.CdzContentClassification.Loading &&
            result !is app.schoolflow.digital.engine.CdzContentClassification.Error
        ) {
            val targetId = matchingSession?.assignmentId ?: "cdz:${material.id}"
            mutateSession(safeOwner, targetId) { current ->
                current.copy(
                    cachedClassification = result,
                    cachedClassificationFingerprint = fp,
                    lastAvailabilityState = result.toAvailabilityState(),
                    lastAvailabilityCheckedAtMs = System.currentTimeMillis()
                )
            }
        }
        return result
    }

    suspend fun loadAssignment(
        ownerKey: String,
        task: HomeworkEntity,
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        targetAssignmentId: String? = null
    ): Result<Pair<DigitalAssignment, DigitalAssignmentSession>> {
        val safeOwner = ownerKey.ifBlank { "local" }
        ensureLoaded(safeOwner)
        val base = dataSource.loadForHomework(task, data, materials, targetAssignmentId).getOrElse { return Result.failure(it) }
        val existingSession = getOrCreateSession(safeOwner, base.id, base.officialStatusText)
        val merged = mergeWithCached(base, existingSession)
        return Result.success(merged to existingSession)
    }

    suspend fun refreshLiveMetadata(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<Pair<DigitalAssignment, DigitalAssignmentSession>> {
        val safeOwner = ownerKey.ifBlank { "local" }
        ensureLoaded(safeOwner)
        val res = dataSource.loadLiveChallengeMetadata(safeOwner, assignment)
        return res.map { live ->
            val session = mutateSession(safeOwner, assignment.id) { current ->
                val preservedQuestions = if (live.questions.isNotEmpty()) live.questions else current.cachedAssignment?.questions.orEmpty()
                val supportedCount = preservedQuestions.count { it.isSupportedInteractive() }
                val availability = when {
                    live.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY -> DigitalAvailabilityState.UNSUPPORTED
                    supportedCount > 0 -> DigitalAvailabilityState.CONFIRMED
                    preservedQuestions.isNotEmpty() -> DigitalAvailabilityState.UNSUPPORTED
                    live.declaredQuestionCount == 0 -> DigitalAvailabilityState.EMPTY
                    (live.declaredQuestionCount ?: 0) > 0 && live.challengeId.isNotBlank() -> DigitalAvailabilityState.CONFIRMED
                    else -> DigitalAvailabilityState.UNVERIFIED
                }
                val updatedAssignment = live.copy(
                    questions = preservedQuestions,
                    attemptId = current.meshAttemptId ?: live.attemptId
                )
                current.copy(
                    cachedAssignment = updatedAssignment,
                    officialResult = live.officialAttempt ?: current.officialResult,
                    lastAvailabilityState = availability,
                    lastAvailabilityCheckedAtMs = System.currentTimeMillis()
                )
            }
            (session.cachedAssignment ?: live) to session
        }
    }

    suspend fun startOrResumeLiveAttempt(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<Pair<DigitalAssignment, DigitalAssignmentSession>> {
        val safeOwner = ownerKey.ifBlank { "local" }
        ensureLoaded(safeOwner)
        val attemptRes = dataSource.startOrResumeAttempt(safeOwner, assignment)
        return attemptRes.map { (attemptId, questions) ->
            val updatedAssignment = assignment.copy(
                attemptId = attemptId,
                questions = questions,
                requiresEomAuth = false
            )
            val session = mutateSession(safeOwner, assignment.id) { current ->
                val isNewAttempt = (current.meshAttemptId != null && current.meshAttemptId > 0L && current.meshAttemptId != attemptId) ||
                    (current.progress.localCompleted && attemptId > 0L && current.meshAttemptId != attemptId)
                val updatedArchive = if (isNewAttempt && current.meshAttemptId != null && current.meshAttemptId > 0L) {
                    val snap = DigitalAttemptArchiveEntry(
                        attemptId = current.meshAttemptId,
                        assignmentId = current.assignmentId,
                        ownerKey = safeOwner,
                        answeredCount = current.progress.answeredCount,
                        totalQuestions = current.cachedAssignment?.questions?.size ?: questions.size,
                        archivedAtEpochMs = System.currentTimeMillis(),
                        officialResult = current.officialResult,
                        answers = current.progress.answers
                    )
                    (current.attemptHistorySnapshots.filterNot { it.attemptId == snap.attemptId } + snap).takeLast(20)
                } else {
                    current.attemptHistorySnapshots
                }

                // STRICT ATTEMPT ISOLATION: a new attempt starts completely clean — NEVER inherit
                // answers, synced question IDs, AI results, or timers from an earlier attempt.
                val mergedAnswers = if (isNewAttempt) mutableMapOf() else current.progress.answers.toMutableMap()
                val syncedIds = if (isNewAttempt) mutableSetOf() else current.serverSyncedQuestionIds.toMutableSet()
                questions.forEach { q ->
                    val serverAns = q.serverSavedAnswer
                    if (serverAns != null && serverAns.isProvided()) {
                        val existingDraft = mergedAnswers[q.id]
                        if (isNewAttempt || existingDraft == null || !existingDraft.isProvided()) {
                            mergedAnswers[q.id] = serverAns
                            syncedIds += q.id
                        }
                    }
                }
                val supportedCount = questions.count { it.isSupportedInteractive() }
                val availability = when {
                    questions.isEmpty() -> DigitalAvailabilityState.EMPTY
                    supportedCount == 0 -> DigitalAvailabilityState.UNSUPPORTED
                    else -> DigitalAvailabilityState.CONFIRMED
                }
                val nextEpoch = if (isNewAttempt) current.sessionEpoch + 1L else current.sessionEpoch
                val preservedAi = if (isNewAttempt) null else current.matchingAiResultForCurrentAttempt()
                current.copy(
                    meshAttemptId = attemptId,
                    cachedAssignment = updatedAssignment,
                    serverSyncedQuestionIds = syncedIds,
                    aiResult = preservedAi,
                    officialResult = if (isNewAttempt) null else current.officialResult,
                    delayedSubmitDurationSeconds = if (isNewAttempt) 0 else current.delayedSubmitDurationSeconds,
                    delayedSubmitReadyAtEpochMs = if (isNewAttempt) null else current.delayedSubmitReadyAtEpochMs,
                    lastAvailabilityState = availability,
                    lastAvailabilityCheckedAtMs = System.currentTimeMillis(),
                    sessionActive = true,
                    isMinimized = false,
                    activeRunRunning = if (isNewAttempt) false else current.activeRunRunning,
                    activeRunProcessedCount = if (isNewAttempt) 0 else current.activeRunProcessedCount,
                    activeRunQuestionCount = questions.size,
                    attemptHistorySnapshots = updatedArchive,
                    sessionEpoch = nextEpoch,
                    progress = if (isNewAttempt) {
                        DigitalAssignmentProgress(
                            currentQuestionIndex = 0,
                            answers = mergedAnswers,
                            checkedFeedback = emptyMap(),
                            mode = current.progress.mode,
                            localCompleted = false,
                            updatedAtEpochMs = System.currentTimeMillis()
                        )
                    } else {
                        current.progress.copy(
                            answers = mergedAnswers,
                            updatedAtEpochMs = System.currentTimeMillis()
                        )
                    }
                )
            }
            updatedAssignment to session
        }
    }

    suspend fun syncAnswerToServer(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long,
        question: DigitalQuestion,
        answer: DigitalAnswer,
        expectedSessionEpoch: Long? = null
    ): Result<DigitalAssignmentSession> {
        val safeOwner = ownerKey.ifBlank { "local" }
        ensureLoaded(safeOwner)
        val sendRes = dataSource.submitTaskAnswer(safeOwner, assignment, attemptId, question, answer)
        return sendRes.map {
            mutateSession(safeOwner, assignment.id) { current ->
                if ((current.meshAttemptId != null && current.meshAttemptId > 0L && current.meshAttemptId != attemptId) ||
                    (expectedSessionEpoch != null && current.sessionEpoch != expectedSessionEpoch)
                ) {
                    current
                } else {
                    current.copy(
                        serverSyncedQuestionIds = current.serverSyncedQuestionIds + question.id,
                        progress = current.progress.copy(
                            answers = current.progress.answers + (question.id to answer),
                            updatedAtEpochMs = System.currentTimeMillis()
                        )
                    )
                }
            }
        }
    }

    /**
     * Single-source-of-truth atomic submission pipeline:
     * 1. Reads authoritative session state for [ownerKey] and [assignment].
     * 2. Promotes validated matching-attempt AI proposals into persisted progress.answers if missing.
     * 3. Uploads every valid unsynced answer for THIS [attemptId] (never skips due to prior attempts).
     * 4. Verifies every expected answer is confirmed synced before finalizing.
     * 5. Preserves ALL answers and active session state on any failure.
     */
    suspend fun finalizeAttemptFromUnifiedState(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long,
        attemptEpoch: Long
    ): Result<Pair<DigitalOfficialAttemptSummary?, DigitalAssignmentSession>> {
        val safeOwner = ownerKey.ifBlank { "local" }
        ensureLoaded(safeOwner)
        val initial = getCurrentSession(safeOwner, assignment.id)
            ?: return Result.failure(IllegalStateException("Активная попытка не найдена."))
        if (initial.meshAttemptId != attemptId || initial.sessionEpoch != attemptEpoch) {
            return Result.failure(IllegalStateException("Активная попытка изменилась. Проверьте ответы перед отправкой."))
        }

        val matchingAi = initial.matchingAiResultForCurrentAttempt()
        val aiById = matchingAi?.analyses?.associateBy { it.questionId }.orEmpty()
        var latestSession = updateProgress(
            ownerKey = safeOwner,
            assignmentId = assignment.id,
            expectedSessionEpoch = attemptEpoch,
            expectedAttemptId = attemptId
        ) { progress ->
            val merged = progress.answers.toMutableMap()
            assignment.questions.forEach { q ->
                val existing = merged[q.id]
                val hasValidExisting = existing != null && existing.isProvided() &&
                    DigitalAssignmentValidator.validateAnswerFormat(q, existing).isValid
                if (!hasValidExisting) {
                    val ai = aiById[q.id]
                    if (ai != null && ai.resolvedStatus() == DigitalQuestionAiStatus.COMPLETED &&
                        ai.formatValid && ai.proposedAnswer.isProvided() &&
                        DigitalAssignmentValidator.validateAnswerFormat(q, ai.proposedAnswer).isValid
                    ) {
                        merged[q.id] = ai.proposedAnswer
                    }
                }
            }
            progress.copy(answers = merged)
        }

        if (latestSession.meshAttemptId != attemptId || latestSession.sessionEpoch != attemptEpoch) {
            return Result.failure(IllegalStateException("Активная попытка изменилась. Проверьте ответы перед отправкой."))
        }

        val expectedToUpload = assignment.questions.filter { q ->
            val ans = latestSession.progress.answers[q.id]
            ans != null && ans.isProvided() && DigitalAssignmentValidator.validateAnswerFormat(q, ans).isValid
        }
        if (expectedToUpload.isEmpty()) {
            return Result.failure(IllegalStateException("Нет заполненных ответов для отправки. Черновик сохранён."))
        }

        for (q in expectedToUpload) {
            val ans = latestSession.progress.answers[q.id] ?: continue
            if (q.id in latestSession.serverSyncedQuestionIds) continue
            val saveRes = syncAnswerToServer(
                ownerKey = safeOwner,
                assignment = assignment,
                attemptId = attemptId,
                question = q,
                answer = ans,
                expectedSessionEpoch = attemptEpoch
            )
            if (saveRes.isFailure) {
                return Result.failure(
                    IllegalStateException("Не удалось сохранить ответ ${q.index + 1}. Ответы остались на устройстве, попытка не завершена.")
                )
            }
            latestSession = saveRes.getOrThrow()
        }

        val missingSynced = expectedToUpload.filter { it.id !in latestSession.serverSyncedQuestionIds }
        if (missingSynced.isNotEmpty()) {
            return Result.failure(
                IllegalStateException("Не все заполненные ответы подтверждены сервером (${expectedToUpload.size - missingSynced.size} из ${expectedToUpload.size}). Повторите отправку.")
            )
        }

        val answersHash = expectedToUpload
            .sortedBy { it.id }
            .joinToString("|") { "${it.id}=${latestSession.progress.answers[it.id]}" }
        val attemptKey = MessageDigest.getInstance("SHA-256")
            .digest("${assignment.id}|attempt:$attemptId|$answersHash".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)

        return completeOfficialAttempt(safeOwner, assignment, attemptId, attemptKey)
    }

    suspend fun completeOfficialAttempt(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long,
        attemptKey: String
    ): Result<Pair<DigitalOfficialAttemptSummary?, DigitalAssignmentSession>> {
        val safeOwner = ownerKey.ifBlank { "local" }
        ensureLoaded(safeOwner)
        val existing = _sessions.value[assignment.id]
        if (attemptKey in (existing?.submissionKeys.orEmpty())) {
            val current = existing ?: DigitalAssignmentSession(assignment.id, safeOwner)
            return Result.success(current.officialResult to current)
        }
        val completeRes = dataSource.completeAttempt(safeOwner, assignment)
        if (completeRes.isFailure) return Result.failure(completeRes.exceptionOrNull()!!)

        // Bounded follow-up verification: МЭШ may take a short moment to finalize score/status.
        var official: DigitalOfficialAttemptSummary? = null
        var verifiedByHistory = false
        for (attemptIdx in 0 until 3) {
            val resAttempt = dataSource.fetchOfficialResult(ownerKey = safeOwner, assignment = assignment, attemptId = attemptId)
            if (resAttempt.isSuccess) {
                val candidate = resAttempt.getOrThrow()
                official = candidate
                if (!candidate.completedAt.isNullOrBlank() || candidate.gotScore != null || !candidate.scoreText.isNullOrBlank()) {
                    break
                }
            } else {
                app.schoolflow.digital.engine.CdzDiagnostics.record(
                    stage = app.schoolflow.digital.engine.CdzDiagnosticStage.NETWORK,
                    code = "VERIFY_RESULT_RETRY_${attemptIdx + 1}",
                    detail = resAttempt.exceptionOrNull()?.javaClass?.simpleName.orEmpty(),
                    assignmentId = assignment.id
                )
            }
            if (official == null || (official.completedAt.isNullOrBlank() && official.gotScore == null)) {
                val histRes = dataSource.fetchAttemptHistory(ownerKey = safeOwner, assignment = assignment)
                if (histRes.isSuccess) {
                    val match = histRes.getOrThrow().firstOrNull { it.attemptId == attemptId }
                    if (match != null && (match.completedAt.isNotBlank() || match.score != null)) {
                        verifiedByHistory = true
                        break
                    }
                }
            }
            if (attemptIdx < 2) {
                kotlinx.coroutines.delay(400L * (attemptIdx + 1))
            }
        }
        val serverConfirmed = verifiedByHistory ||
            (official != null && (!official.completedAt.isNullOrBlank() || official.gotScore != null || !official.scoreText.isNullOrBlank()))
        if (!serverConfirmed) {
            app.schoolflow.digital.engine.CdzDiagnostics.record(
                stage = app.schoolflow.digital.engine.CdzDiagnosticStage.SESSION,
                code = "COMPLETE_SERVER_CONFIRM_PENDING",
                detail = "attempt=$attemptId",
                assignmentId = assignment.id
            )
        }
        val session = mutateSession(safeOwner, assignment.id) { current ->
            val updatedAssignment = (current.cachedAssignment ?: assignment).copy(
                officialCompleted = serverConfirmed || current.cachedAssignment?.officialCompleted == true,
                lastAttemptId = attemptId,
                officialAttempt = official ?: current.officialResult
            )
            val snap = DigitalAttemptArchiveEntry(
                attemptId = attemptId,
                assignmentId = current.assignmentId,
                ownerKey = safeOwner,
                answeredCount = current.progress.answeredCount,
                totalQuestions = (current.cachedAssignment?.questions ?: assignment.questions).size,
                archivedAtEpochMs = System.currentTimeMillis(),
                officialResult = official ?: current.officialResult,
                answers = current.progress.answers
            )
            current.copy(
                officialResult = official ?: current.officialResult,
                cachedAssignment = updatedAssignment,
                submissionKeys = current.submissionKeys + attemptKey,
                sessionActive = false,
                isMinimized = false,
                activeRunRunning = false,
                sessionStatusText = if (serverConfirmed) "" else "Отправлено, ожидается подтверждение МЭШ",
                delayedSubmitReadyAtEpochMs = null,
                sessionEpoch = current.sessionEpoch + 1L,
                attemptHistorySnapshots = (current.attemptHistorySnapshots.filterNot { it.attemptId == snap.attemptId } + snap).takeLast(20),
                progress = current.progress.copy(
                    localCompleted = true,
                    updatedAtEpochMs = System.currentTimeMillis()
                )
            )
        }
        if (serverConfirmed && assignment.homeworkId.isNotBlank()) {
            runCatching { schoolRepository?.setHomeworkDone(assignment.homeworkId, true) }
        }
        return Result.success(official to session)
    }

    /** Creates a decoupled [app.schoolflow.digital.engine.CdzPlatformGateway] backed by this repository. */
    fun createPlatformGateway(): app.schoolflow.digital.engine.CdzPlatformGateway =
        object : app.schoolflow.digital.engine.CdzPlatformGateway {
            override suspend fun loadCurrentSession(ownerKey: String, assignmentId: String): DigitalAssignmentSession? {
                ensureLoaded(ownerKey)
                return getCurrentSession(ownerKey, assignmentId)
            }

            override suspend fun refreshMetadata(ownerKey: String, assignment: DigitalAssignment) =
                refreshLiveMetadata(ownerKey, assignment)

            override suspend fun startOrResumeAttempt(ownerKey: String, assignment: DigitalAssignment) =
                startOrResumeLiveAttempt(ownerKey, assignment)

            override suspend fun saveDraftAnswer(
                ownerKey: String,
                assignmentId: String,
                questionId: String,
                answer: DigitalAnswer,
                expectedSessionEpoch: Long,
                expectedAttemptId: Long
            ) = updateProgress(
                ownerKey = ownerKey,
                assignmentId = assignmentId,
                invalidateServerSyncedQuestionId = questionId,
                expectedSessionEpoch = expectedSessionEpoch,
                expectedAttemptId = expectedAttemptId
            ) { p ->
                p.copy(answers = p.answers + (questionId to answer), checkedFeedback = p.checkedFeedback - questionId)
            }

            override suspend fun submitAnswer(
                ownerKey: String,
                assignment: DigitalAssignment,
                attemptId: Long,
                question: DigitalQuestion,
                answer: DigitalAnswer,
                expectedSessionEpoch: Long
            ) = syncAnswerToServer(ownerKey, assignment, attemptId, question, answer, expectedSessionEpoch)

            override suspend fun completeAttempt(
                ownerKey: String,
                assignment: DigitalAssignment,
                attemptId: Long,
                attemptKey: String
            ) = completeOfficialAttempt(ownerKey, assignment, attemptId, attemptKey)

            override suspend fun fetchOfficialResult(ownerKey: String, assignment: DigitalAssignment, attemptId: Long) =
                dataSource.fetchOfficialResult(ownerKey, assignment, attemptId)

            override suspend fun fetchAttemptHistory(ownerKey: String, assignment: DigitalAssignment) =
                dataSource.fetchAttemptHistory(ownerKey, assignment)

            override suspend fun recordCompletionVerified(
                ownerKey: String,
                assignment: DigitalAssignment,
                official: DigitalOfficialAttemptSummary?
            ) {
                if (assignment.homeworkId.isNotBlank()) {
                    runCatching { schoolRepository?.setHomeworkDone(assignment.homeworkId, true) }
                }
            }
        }

    suspend fun loadOfficialResult(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long
    ): Result<Pair<DigitalOfficialAttemptSummary, DigitalAssignmentSession>> {
        val safeOwner = ownerKey.ifBlank { "local" }
        ensureLoaded(safeOwner)
        return dataSource.fetchOfficialResult(safeOwner, assignment, attemptId).map { official ->
            val session = mutateSession(safeOwner, assignment.id) { current ->
                current.copy(
                    officialResult = official,
                    cachedAssignment = (current.cachedAssignment ?: assignment).copy(officialAttempt = official)
                )
            }
            official to session
        }
    }

    suspend fun loadAttemptHistory(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<List<DigitalHistoryEntry>> =
        dataSource.fetchAttemptHistory(ownerKey.ifBlank { "local" }, assignment)

    suspend fun updateAvailability(
        ownerKey: String,
        assignmentId: String,
        state: DigitalAvailabilityState
    ): DigitalAssignmentSession = mutateSession(ownerKey, assignmentId) { current ->
        current.copy(
            lastAvailabilityState = state,
            lastAvailabilityCheckedAtMs = System.currentTimeMillis()
        )
    }

    suspend fun loadAuthorizedMediaFilePath(ownerKey: String, url: String): String? = withContext(Dispatchers.IO) {
        val safeUrl = url.trim()
        if (safeUrl.isBlank() || !DigitalAssignmentValidator.isSafeHttpsUrl(safeUrl)) return@withContext null
        val bytes = loadAuthorizedMedia(ownerKey, safeUrl) ?: return@withContext null
        if (bytes.isEmpty()) return@withContext null
        val cacheDir = File(storageRoot, "media_cache")
        val key = MessageDigest.getInstance("SHA-256")
            .digest("${ownerKey.ifBlank { "local" }}|$safeUrl".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val file = File(cacheDir, key)
        if (file.isFile) file.absolutePath else null
    }

    suspend fun loadAuthorizedMedia(ownerKey: String, url: String): ByteArray? = withContext(Dispatchers.IO) {
        val safeUrl = url.trim()
        if (safeUrl.isBlank() || !DigitalAssignmentValidator.isSafeHttpsUrl(safeUrl)) return@withContext null
        val cacheDir = File(storageRoot, "media_cache")
        val key = MessageDigest.getInstance("SHA-256")
            .digest("${ownerKey.ifBlank { "local" }}|$safeUrl".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val file = File(cacheDir, key)
        if (file.isFile && file.length() in 1L..8L * 1024L * 1024L) {
            return@withContext runCatching { file.readBytes() }.getOrNull()
        }
        val fetched = dataSource.downloadMediaBytes(ownerKey.ifBlank { "local" }, safeUrl) ?: return@withContext null
        if (fetched.isNotEmpty() && fetched.size <= 8 * 1024 * 1024) {
            runCatching {
                cacheDir.mkdirs()
                val tmp = File(cacheDir, "$key.tmp")
                tmp.writeBytes(fetched)
                if (!tmp.renameTo(file)) tmp.delete()
                pruneMediaCache(cacheDir, maxBytes = 24L * 1024L * 1024L)
            }
        }
        fetched
    }

    private fun pruneMediaCache(dir: File, maxBytes: Long) {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        files.sortedBy { it.lastModified() }.forEach { f ->
            if (total <= maxBytes) return
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    fun summarizeAllGrouped(
        data: SchoolData,
        materials: List<StudyMaterialEntity>
    ): Map<String, List<DigitalAssignmentSummary>> =
        dataSource.summarizeAllGrouped(data, materials, _sessions.value)
            .mapValues { (_, list) -> list.filter(DigitalAssignmentMapper::isAvailableForList) }
            .filterValues { it.isNotEmpty() }

    /** Includes both native ЦДЗ entry points and external/unsupported official links ("Открыть оригинал"). */
    fun summarizeForHomeworkUiGrouped(
        data: SchoolData,
        materials: List<StudyMaterialEntity>
    ): Map<String, List<DigitalAssignmentSummary>> {
        val grouped = materials.filter { it.homeworkId != null }.groupBy { it.homeworkId!! }
        val currentClassifications = classifications.value
        val result = linkedMapOf<String, List<DigitalAssignmentSummary>>()
        for (task in data.homework) {
            if (task.archived) continue
            val taskMaterials = grouped[task.id].orEmpty()
            val summaries = DigitalAssignmentMapper.buildSummaries(
                task = task,
                subjectName = data.subject(task.subjectId)?.name.orEmpty(),
                materials = taskMaterials,
                sessions = _sessions.value,
                classifications = currentClassifications
            ).filter {
                DigitalAssignmentMapper.isAvailableForList(it) ||
                    DigitalAssignmentMapper.isOfficialOriginalOnly(it)
            }
            if (summaries.isNotEmpty()) {
                result[task.id] = summaries
            }
        }
        return result
    }

    fun summarizeAll(
        data: SchoolData,
        materials: List<StudyMaterialEntity>
    ): Map<String, DigitalAssignmentSummary> =
        summarizeAllGrouped(data, materials).mapNotNull { (k, v) -> v.firstOrNull()?.let { k to it } }.toMap()

    suspend fun updateProgress(
        ownerKey: String,
        assignmentId: String,
        invalidateServerSyncedQuestionId: String? = null,
        expectedSessionEpoch: Long? = null,
        expectedAttemptId: Long? = null,
        transform: (DigitalAssignmentProgress) -> DigitalAssignmentProgress
    ): DigitalAssignmentSession = mutateSession(ownerKey, assignmentId) { current ->
        if ((expectedSessionEpoch != null && current.sessionEpoch != expectedSessionEpoch) ||
            (expectedAttemptId != null && current.meshAttemptId != expectedAttemptId)
        ) {
            return@mutateSession current
        }
        current.copy(
            serverSyncedQuestionIds = if (invalidateServerSyncedQuestionId != null) {
                current.serverSyncedQuestionIds - invalidateServerSyncedQuestionId
            } else {
                current.serverSyncedQuestionIds
            },
            progress = transform(current.progress).copy(updatedAtEpochMs = System.currentTimeMillis())
        )
    }

    suspend fun saveAiResult(
        ownerKey: String,
        assignmentId: String,
        result: DigitalAssignmentResult,
        startDelayCountdownFromMs: Long? = null,
        expectedSessionEpoch: Long? = null,
        expectedAttemptId: Long? = null,
        activeRunRunning: Boolean? = null,
        activeRunProcessedCount: Int? = null,
        activeRunQuestionCount: Int? = null,
        sessionStatusText: String? = null
    ): DigitalAssignmentSession = mutateSession(ownerKey, assignmentId) { current ->
        // Hard stale-async guard: never let a late response from an earlier attempt or closed session
        // overwrite the state of a newer attempt/session.
        if ((expectedSessionEpoch != null && current.sessionEpoch != expectedSessionEpoch) ||
            (expectedAttemptId != null && current.meshAttemptId != expectedAttemptId)
        ) {
            return@mutateSession current
        }
        val readyAt = if (startDelayCountdownFromMs != null && current.delayedSubmitDurationSeconds > 0) {
            startDelayCountdownFromMs + current.delayedSubmitDurationSeconds * 1000L
        } else {
            current.delayedSubmitReadyAtEpochMs
        }
        val stampedResult = result.copy(attemptId = result.attemptId ?: current.meshAttemptId)
        current.copy(
            aiResult = stampedResult,
            delayedSubmitReadyAtEpochMs = readyAt,
            activeRunRunning = activeRunRunning ?: current.activeRunRunning,
            activeRunProcessedCount = activeRunProcessedCount ?: current.activeRunProcessedCount,
            activeRunQuestionCount = activeRunQuestionCount ?: current.activeRunQuestionCount,
            sessionStatusText = sessionStatusText ?: current.sessionStatusText
        )
    }

    suspend fun setSessionMinimizedState(
        ownerKey: String,
        assignmentId: String,
        sessionActive: Boolean,
        isMinimized: Boolean,
        statusText: String = "",
        processedCount: Int = 0,
        totalCount: Int = 0,
        isRunning: Boolean = false,
        cachedAssignmentSnapshot: DigitalAssignment? = null
    ): DigitalAssignmentSession = mutateSession(ownerKey, assignmentId) { current ->
        val cached = current.cachedAssignment ?: cachedAssignmentSnapshot
        val finished = cached?.sourceKind == DigitalSourceKind.MESH_LIVE && current.isCurrentAttemptFinished(cached)
        current.copy(
            cachedAssignment = cached,
            sessionActive = sessionActive && !finished,
            isMinimized = isMinimized && !finished,
            sessionStatusText = statusText,
            activeRunProcessedCount = processedCount,
            activeRunQuestionCount = if (totalCount > 0) totalCount else current.activeRunQuestionCount,
            activeRunRunning = isRunning
        )
    }

    suspend fun closeDraftSession(
        ownerKey: String,
        assignmentId: String
    ): DigitalAssignmentSession = mutateSession(ownerKey, assignmentId) { current ->
        current.copy(
            sessionActive = false,
            isMinimized = false,
            activeRunRunning = false,
            sessionStatusText = "",
            delayedSubmitDurationSeconds = 0,
            delayedSubmitReadyAtEpochMs = null,
            sessionEpoch = current.sessionEpoch + 1L
        )
    }

    suspend fun setDelayedSubmitPreference(
        ownerKey: String,
        assignmentId: String,
        durationSeconds: Int,
        startCountdownNow: Boolean = false
    ): DigitalAssignmentSession {
        val safeOwner = ownerKey.ifBlank { "local" }
        val safeSeconds = durationSeconds.coerceIn(0, DelayedSubmitTimer.MAX_DURATION_SECONDS)
        return ioMutex.withLock {
            ensureLoadedLocked(safeOwner)
            val map = _sessions.value.toMutableMap()
            val current = map[assignmentId] ?: DigitalAssignmentSession(assignmentId, safeOwner)
            val readyAt = when {
                safeSeconds <= 0 -> null
                startCountdownNow -> System.currentTimeMillis() + safeSeconds * 1000L
                else -> null
            }
            val next = current.copy(
                delayedSubmitDurationSeconds = safeSeconds,
                delayedSubmitReadyAtEpochMs = readyAt
            )
            map[assignmentId] = next
            val nextLast = if (safeSeconds > 0) safeSeconds else _lastDelayDurationSeconds.value
            withContext(Dispatchers.IO) {
                writePayload(safeOwner, DigitalStorePayload(map, nextLast))
            }
            _sessions.value = map
            _lastDelayDurationSeconds.value = nextLast
            next
        }
    }

    suspend fun cancelDelayedSubmitTimer(
        ownerKey: String,
        assignmentId: String
    ): DigitalAssignmentSession = mutateSession(ownerKey, assignmentId) { current ->
        current.copy(
            delayedSubmitDurationSeconds = 0,
            delayedSubmitReadyAtEpochMs = null
        )
    }

    suspend fun appendHint(
        ownerKey: String,
        assignmentId: String,
        hint: DigitalHintEntry
    ): DigitalAssignmentSession = mutateSession(ownerKey, assignmentId) { current ->
        val existing = current.hintsByQuestion[hint.questionId].orEmpty()
        val updated = (existing + hint).takeLast(20)
        current.copy(hintsByQuestion = current.hintsByQuestion + (hint.questionId to updated))
    }

    /**
     * Records an idempotent local confirmation attempt key for demo/practice assignments.
     * Official МЭШ submissions use [completeOfficialAttempt].
     */
    suspend fun recordConfirmedReviewAttempt(
        ownerKey: String,
        assignmentId: String,
        attemptKey: String
    ): Boolean {
        val safeOwner = ownerKey.ifBlank { "local" }
        var recorded = false
        ioMutex.withLock {
            ensureLoadedLocked(safeOwner)
            val map = _sessions.value.toMutableMap()
            val current = map[assignmentId] ?: DigitalAssignmentSession(assignmentId, safeOwner)
            if (attemptKey in current.submissionKeys) {
                return@withLock
            }
            val next = current.copy(
                progress = current.progress.copy(localCompleted = true, updatedAtEpochMs = System.currentTimeMillis()),
                aiResult = current.aiResult?.copy(userConfirmedForReview = true, submissionAttemptId = attemptKey),
                submissionKeys = current.submissionKeys + attemptKey
            )
            map[assignmentId] = next
            withContext(Dispatchers.IO) { writePayload(safeOwner, DigitalStorePayload(map, _lastDelayDurationSeconds.value)) }
            _sessions.value = map
            recorded = true
        }
        return recorded
    }

    suspend fun clearOwner(ownerKey: String) {
        val safeOwner = ownerKey.ifBlank { "local" }
        ioMutex.withLock {
            withContext(Dispatchers.IO) { fileFor(safeOwner).delete() }
            classificationCoordinator.clearOwner(safeOwner)
            if (loadedOwnerKey == safeOwner) {
                _sessions.value = emptyMap()
                _lastDelayDurationSeconds.value = 0
                loadedOwnerKey = null
            }
        }
    }

    fun getCurrentSession(ownerKey: String, assignmentId: String): DigitalAssignmentSession? {
        val safeOwner = ownerKey.ifBlank { "local" }
        if (loadedOwnerKey != safeOwner) return null
        return _sessions.value[assignmentId]
    }

    private fun mergeWithCached(base: DigitalAssignment, session: DigitalAssignmentSession): DigitalAssignment {
        val cached = session.cachedAssignment ?: return base.copy(officialAttempt = session.officialResult)
        if (base.sourceKind == DigitalSourceKind.DEMO_PRACTICE) return base
        val baseIsInformational = app.schoolflow.digital.engine.CdzNormalizer.isInformationalStudyMaterial(
            statusText = base.officialStatusText,
            url = base.resolvedLaunchUrl.ifBlank { base.officialUrl },
            challengeId = base.challengeId,
            isFizikonExternal = base.isFizikonExternal
        )
        return base.copy(
            sourceKind = if (!baseIsInformational && cached.sourceKind == DigitalSourceKind.MESH_LIVE) {
                DigitalSourceKind.MESH_LIVE
            } else {
                base.sourceKind
            },
            challengeId = base.challengeId.ifBlank { cached.challengeId },
            materialUuid = base.materialUuid.ifBlank { cached.materialUuid },
            homeworkEntryId = base.homeworkEntryId ?: cached.homeworkEntryId,
            homeworkEntryStudentId = base.homeworkEntryStudentId ?: cached.homeworkEntryStudentId,
            officialUrl = base.officialUrl.ifBlank { cached.officialUrl },
            resolvedLaunchUrl = base.resolvedLaunchUrl.ifBlank { cached.resolvedLaunchUrl },
            attemptId = session.meshAttemptId ?: cached.attemptId,
            attemptCount = maxOf(base.attemptCount, cached.attemptCount),
            allowedTries = maxOf(base.allowedTries, cached.allowedTries),
            lastAttemptId = cached.lastAttemptId ?: base.lastAttemptId,
            questions = cached.questions.ifEmpty { base.questions },
            officialAttempt = session.officialResult ?: cached.officialAttempt,
            attemptHistory = cached.attemptHistory.ifEmpty { base.attemptHistory },
            officialCompleted = base.officialCompleted || cached.officialCompleted
        )
    }

    private suspend fun getOrCreateSession(
        ownerKey: String,
        assignmentId: String,
        officialStatus: String
    ): DigitalAssignmentSession = ioMutex.withLock {
        ensureLoadedLocked(ownerKey.ifBlank { "local" })
        val existing = _sessions.value[assignmentId]
        if (existing != null) {
            if (existing.lastSyncedOfficialStatus == officialStatus) return@withLock existing
            val updated = existing.copy(lastSyncedOfficialStatus = officialStatus)
            val map = _sessions.value.toMutableMap().apply { put(assignmentId, updated) }
            withContext(Dispatchers.IO) { writePayload(ownerKey, DigitalStorePayload(map, _lastDelayDurationSeconds.value)) }
            _sessions.value = map
            return@withLock updated
        }
        val created = DigitalAssignmentSession(
            assignmentId = assignmentId,
            ownerKey = ownerKey,
            lastSyncedOfficialStatus = officialStatus
        )
        val map = _sessions.value.toMutableMap().apply { put(assignmentId, created) }
        withContext(Dispatchers.IO) { writePayload(ownerKey, DigitalStorePayload(map, _lastDelayDurationSeconds.value)) }
        _sessions.value = map
        created
    }

    private suspend fun mutateSession(
        ownerKey: String,
        assignmentId: String,
        transform: (DigitalAssignmentSession) -> DigitalAssignmentSession
    ): DigitalAssignmentSession {
        val safeOwner = ownerKey.ifBlank { "local" }
        return ioMutex.withLock {
            ensureLoadedLocked(safeOwner)
            val map = _sessions.value.toMutableMap()
            val current = map[assignmentId] ?: DigitalAssignmentSession(assignmentId, safeOwner)
            val next = transform(current)
            if (next == current && assignmentId in map) {
                return@withLock current
            }
            map[assignmentId] = next
            withContext(Dispatchers.IO) { writePayload(safeOwner, DigitalStorePayload(map, _lastDelayDurationSeconds.value)) }
            _sessions.value = map
            next
        }
    }

    private fun fileFor(ownerKey: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(ownerKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(storageRoot, "sessions_$hash.json")
    }

    private fun readPayload(ownerKey: String): DigitalStorePayload {
        val file = fileFor(ownerKey)
        if (!file.isFile) return DigitalStorePayload()
        return runCatching {
            json.decodeFromString<DigitalStorePayload>(file.readText(Charsets.UTF_8))
        }.getOrDefault(DigitalStorePayload())
    }

    private fun writePayload(ownerKey: String, payload: DigitalStorePayload) {
        storageRoot.mkdirs()
        val target = fileFor(ownerKey)
        val tmp = File(storageRoot, "${target.name}.tmp")
        tmp.writeText(json.encodeToString(DigitalStorePayload.serializer(), payload), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
