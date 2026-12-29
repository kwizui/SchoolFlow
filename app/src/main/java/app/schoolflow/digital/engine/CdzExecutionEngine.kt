package app.schoolflow.digital.engine

import app.schoolflow.digital.DelayedSubmitTimer
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalAssignmentValidator
import app.schoolflow.digital.DigitalExecutionMode
import app.schoolflow.digital.DigitalHistoryEntry
import app.schoolflow.digital.DigitalOfficialAttemptSummary
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.MeshCdzAuthRequiredException
import app.schoolflow.digital.MeshCdzEmptyMaterialsException
import app.schoolflow.digital.MeshCdzInvalidLaunchLinkException
import app.schoolflow.digital.MeshCdzNetworkException
import app.schoolflow.digital.MeshCdzParseException
import app.schoolflow.digital.MeshCdzServerLockedException
import app.schoolflow.digital.MeshCdzServiceUnavailableException
import app.schoolflow.digital.MeshCdzUnsupportedExternalException
import app.schoolflow.digital.isProvided
import app.schoolflow.digital.isSupportedInteractive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * Explicit machine-readable error taxonomy returned by [CdzExecutionEngine].
 * Never collapses auth, network, server-lock, parse, or verification failures into success or empty.
 */
enum class CdzErrorCode {
    NONE,
    NETWORK_TIMEOUT,
    NETWORK_ERROR,
    RATE_LIMITED,
    SESSION_EXPIRED,
    ACCESS_FORBIDDEN,
    SERVER_DEADLINE_LOCKED,
    ATTEMPTS_EXHAUSTED,
    ATTEMPT_CONFLICT,
    INVALID_LAUNCH_LINK,
    EMPTY_ASSIGNMENT,
    UNSUPPORTED_FORMAT,
    PARSE_ERROR,
    VALIDATION_ERROR,
    ANSWER_SUBMIT_FAILED,
    DUPLICATE_SUBMISSION_GUARDED,
    COMPLETE_FAILED,
    VERIFICATION_FAILED,
    SERVER_UNAVAILABLE,
    UNEXPECTED
}

/** Explicit origin of each resolved answer inside a run report. */
enum class CdzAnswerOrigin {
    NONE,
    SERVER_SAVED,
    LOCAL_DRAFT,
    REFERENCE_DETERMINISTIC,
    FALLBACK_PROVIDER
}

/** Input session context passed into [CdzExecutionEngine.execute]. */
data class CdzSessionContext(
    val ownerKey: String,
    val sessionEpoch: Long = 0L,
    val expectedAttemptId: Long? = null,
    val isOverdue: Boolean = false,
    val allowResume: Boolean = true,
    val autoVerifyStatus: Boolean = true,
    val maxTransientRetries: Int = 2,
    val retryBaseDelayMs: Long = 350L,
    val verifyRetries: Int = 3,
    val verifyDelayMs: Long = 500L,
    val timeoutMs: Long = 90_000L
)

/** Snapshot of authoritative server-side assignment/attempt status (before or after a run). */
data class CdzServerStatusSnapshot(
    val challengeId: String = "",
    val attemptId: Long? = null,
    val attemptCount: Int = 0,
    val allowedTries: Int = 0,
    val completedAt: String? = null,
    val scoreText: String? = null,
    val percent: Int? = null,
    val verified: Boolean = false,
    val source: String = "",
    val httpCode: Int = 0,
    val serverCode: String = ""
) {
    val hasCompletionSignal: Boolean
        get() = !completedAt.isNullOrBlank() || !scoreText.isNullOrBlank() || percent != null
}

/** Per-question lossless execution & validation progress entry. */
data class CdzQuestionStepStatus(
    val index: Int,
    val questionId: String,
    val rawType: String,
    val category: CdzQuestionCategory,
    val parsedOk: Boolean,
    val supported: Boolean,
    val answerProvided: Boolean,
    val answerOrigin: CdzAnswerOrigin,
    val validationOk: Boolean,
    val syncedToServer: Boolean,
    val errorCode: CdzErrorCode = CdzErrorCode.NONE,
    val retries: Int = 0
)

/** Result of resolving an answer for a single question. */
data class CdzResolvedAnswer(
    val answer: DigitalAnswer,
    val origin: CdzAnswerOrigin
)

/** Pluggable answer resolution strategy (deterministic server/reference first, fallback second). */
fun interface CdzAnswerProvider {
    suspend fun resolveAnswer(
        assignment: DigitalAssignment,
        question: DigitalQuestion,
        session: DigitalAssignmentSession?,
        mode: DigitalExecutionMode
    ): CdzResolvedAnswer?
}

/**
 * Deterministic-first answer provider:
 * 1. Reuses legitimately present `serverSavedAnswer` from the active attempt.
 * 2. Uses persisted local draft answers from [session].
 * 3. Uses `question.referenceAnswer` only when explicitly present in structured payload.
 * 4. Delegates to [fallback] (e.g. caller/UI/AI gateway proposal).
 * Never fabricates answers or bypasses platform controls.
 */
class DeterministicFallbackAnswerProvider(
    private val validator: CdzAnswerValidator = CdzAnswerValidator.default,
    private val fallback: CdzAnswerProvider? = null
) : CdzAnswerProvider {
    override suspend fun resolveAnswer(
        assignment: DigitalAssignment,
        question: DigitalQuestion,
        session: DigitalAssignmentSession?,
        mode: DigitalExecutionMode
    ): CdzResolvedAnswer? {
        val serverAns = question.serverSavedAnswer
        if (serverAns != null && serverAns.isProvided() && validator.validateFormat(question, serverAns).isValid) {
            return CdzResolvedAnswer(serverAns, CdzAnswerOrigin.SERVER_SAVED)
        }
        val localAns = session?.progress?.answers?.get(question.id)
        if (localAns != null && localAns.isProvided() && validator.validateFormat(question, localAns).isValid) {
            return CdzResolvedAnswer(localAns, CdzAnswerOrigin.LOCAL_DRAFT)
        }
        val refAns = question.referenceAnswer
        if (refAns != null && refAns.isProvided() && validator.validateFormat(question, refAns).isValid) {
            return CdzResolvedAnswer(refAns, CdzAnswerOrigin.REFERENCE_DETERMINISTIC)
        }
        return fallback?.resolveAnswer(assignment, question, session, mode)
    }
}

/** Full input contract for one isolated CDZ engine run. */
data class CdzRunRequest(
    val assignment: DigitalAssignment,
    val context: CdzSessionContext,
    val mode: DigitalExecutionMode = DigitalExecutionMode.SOLO,
    val answerProvider: CdzAnswerProvider = DeterministicFallbackAnswerProvider(),
    val submitAndFinish: Boolean = true
)

/** Full structured output contract returned by [CdzExecutionEngine.execute]. */
data class CdzRunResult(
    val success: Boolean,
    val assignmentId: String,
    val attemptId: Long? = null,
    val errorCode: CdzErrorCode = CdzErrorCode.NONE,
    val failureReason: String? = null,
    val statusBefore: CdzServerStatusSnapshot? = null,
    val statusAfter: CdzServerStatusSnapshot? = null,
    val serverVerifiedCompleted: Boolean = false,
    val totalQuestions: Int = 0,
    val parsedQuestions: Int = 0,
    val unsupportedQuestions: Int = 0,
    val questionProgress: List<CdzQuestionStepStatus> = emptyList(),
    val retriesCount: Int = 0,
    val durationMs: Long = 0L,
    val isOverdueAssignment: Boolean = false
)

/**
 * Decoupled platform I/O contract allowing [CdzExecutionEngine] to run both against live МЭШ
 * (via [app.schoolflow.digital.DigitalAssignmentRepository]) and against pure JVM fakes in tests.
 */
interface CdzPlatformGateway {
    suspend fun loadCurrentSession(ownerKey: String, assignmentId: String): DigitalAssignmentSession?
    suspend fun refreshMetadata(ownerKey: String, assignment: DigitalAssignment): Result<Pair<DigitalAssignment, DigitalAssignmentSession>>
    suspend fun startOrResumeAttempt(ownerKey: String, assignment: DigitalAssignment): Result<Pair<DigitalAssignment, DigitalAssignmentSession>>
    suspend fun saveDraftAnswer(
        ownerKey: String,
        assignmentId: String,
        questionId: String,
        answer: DigitalAnswer,
        expectedSessionEpoch: Long,
        expectedAttemptId: Long
    ): DigitalAssignmentSession
    suspend fun submitAnswer(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long,
        question: DigitalQuestion,
        answer: DigitalAnswer,
        expectedSessionEpoch: Long
    ): Result<DigitalAssignmentSession>
    suspend fun completeAttempt(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long,
        attemptKey: String
    ): Result<Pair<DigitalOfficialAttemptSummary?, DigitalAssignmentSession>>
    suspend fun fetchOfficialResult(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long
    ): Result<DigitalOfficialAttemptSummary>
    suspend fun fetchAttemptHistory(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<List<DigitalHistoryEntry>>
    suspend fun recordCompletionVerified(
        ownerKey: String,
        assignment: DigitalAssignment,
        official: DigitalOfficialAttemptSummary?
    ) = Unit
}

/**
 * Standalone, zero-UI, fault-tolerant CDZ execution engine.
 *
 * Enforces the complete lifecycle:
 * 1. In-flight double-submit guard per assignment.
 * 2. Metadata & server availability check (`statusBefore`, deadline/tries/session verification).
 * 3. Start or resume official attempt (bounded retries on transient faults).
 * 4. Lossless question parse verification (surfaces unsupported types explicitly).
 * 5. Answer resolution (deterministic-first + fallback) & strict format validation.
 * 6. Intermediate draft persistence + idempotent step-by-step upload with bounded backoff.
 * 7. Finalize (`completeAttempt`) with honest HTTP 403/409/422/429/5xx classification.
 * 8. Follow-up server status verification (`statusAfter`, `serverVerifiedCompleted`).
 *
 * Logs strictly redacted structured diagnostics via [CdzDiagnostics]; never leaks PII or tokens.
 */
class CdzExecutionEngine(
    private val gateway: CdzPlatformGateway,
    private val validator: CdzAnswerValidator = CdzAnswerValidator.default,
    private val registry: CdzTypeRegistry = CdzTypeRegistry.default,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) }
) {
    private val activeRuns = ConcurrentHashMap<String, Boolean>()

    suspend fun execute(request: CdzRunRequest): CdzRunResult {
        val startedAt = clockMs()
        val assignment = request.assignment
        val ctx = request.context
        val safeOwner = ctx.ownerKey.ifBlank { "local" }
        val isOverdue = ctx.isOverdue || isDueInPast(assignment.dueEpochDay)
        val runKey = "$safeOwner|${assignment.id}"
        var totalRetries = 0

        if (activeRuns.putIfAbsent(runKey, true) != null) {
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.SESSION,
                code = "ENGINE_DUPLICATE_RUN_BLOCKED",
                detail = "overdue=$isOverdue",
                assignmentId = assignment.id
            )
            return CdzRunResult(
                success = false,
                assignmentId = assignment.id,
                errorCode = CdzErrorCode.DUPLICATE_SUBMISSION_GUARDED,
                failureReason = "Задание уже выполняется — повторный запуск заблокирован.",
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }

        CdzDiagnostics.record(
            stage = CdzDiagnosticStage.SESSION,
            code = "ENGINE_START",
            detail = "mode=${request.mode.name} overdue=$isOverdue submit=${request.submitAndFinish}",
            assignmentId = assignment.id
        )

        try {
            return withTimeout(ctx.timeoutMs.coerceIn(5_000L, 300_000L)) {
                executeInternal(
                    safeOwner = safeOwner,
                    request = request,
                    isOverdue = isOverdue,
                    startedAt = startedAt,
                    onRetry = { totalRetries++ },
                    retriesProvider = { totalRetries }
                )
            }
        } catch (timeout: TimeoutCancellationException) {
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.ERROR,
                code = "ENGINE_TIMEOUT",
                detail = "limitMs=${ctx.timeoutMs}",
                assignmentId = assignment.id
            )
            return CdzRunResult(
                success = false,
                assignmentId = assignment.id,
                errorCode = CdzErrorCode.NETWORK_TIMEOUT,
                failureReason = "Превышено время ожидания ответа от МЭШ. Прогресс сохранён локально.",
                retriesCount = totalRetries,
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (unexpected: Throwable) {
            val code = mapThrowableToErrorCode(unexpected)
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.ERROR,
                code = "ENGINE_UNEXPECTED_${code.name}",
                detail = unexpected::class.simpleName.orEmpty(),
                assignmentId = assignment.id
            )
            return CdzRunResult(
                success = false,
                assignmentId = assignment.id,
                errorCode = code,
                failureReason = sanitizeReason(unexpected, "Не удалось выполнить задание."),
                retriesCount = totalRetries,
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        } finally {
            activeRuns.remove(runKey)
        }
    }

    private suspend fun executeInternal(
        safeOwner: String,
        request: CdzRunRequest,
        isOverdue: Boolean,
        startedAt: Long,
        onRetry: () -> Unit,
        retriesProvider: () -> Int
    ): CdzRunResult {
        val ctx = request.context
        var workingAssignment = request.assignment

        // Step 1: Refresh live metadata & capture statusBefore (without auto-starting any attempt).
        val metaRes = executeWithRetry(
            assignmentId = workingAssignment.id,
            stage = "metadata",
            maxRetries = ctx.maxTransientRetries,
            baseDelayMs = ctx.retryBaseDelayMs,
            onRetry = onRetry
        ) {
            gateway.refreshMetadata(safeOwner, workingAssignment)
        }
        if (metaRes.isFailure) {
            val err = metaRes.exceptionOrNull()!!
            val code = mapThrowableToErrorCode(err)
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                errorCode = code,
                failureReason = sanitizeReason(err, "Не удалось проверить доступность задания."),
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }
        val (liveMeta, metaSession) = metaRes.getOrThrow()
        workingAssignment = liveMeta
        var currentSession: DigitalAssignmentSession = metaSession

        val statusBefore = CdzServerStatusSnapshot(
            challengeId = workingAssignment.challengeId,
            attemptId = workingAssignment.lastAttemptId ?: currentSession.meshAttemptId,
            attemptCount = workingAssignment.attemptCount,
            allowedTries = workingAssignment.allowedTries,
            completedAt = workingAssignment.officialAttempt?.completedAt,
            scoreText = workingAssignment.officialAttempt?.scoreText,
            percent = officialPercentOf(workingAssignment.officialAttempt) ?: workingAssignment.declaredResultPercent,
            verified = workingAssignment.officialAttempt != null || workingAssignment.officialCompleted,
            source = "metadata"
        )

        if (workingAssignment.requiresEomAuth) {
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                errorCode = CdzErrorCode.SESSION_EXPIRED,
                failureReason = workingAssignment.providerNote.ifBlank { "Сессия МЭШ истекла. Повторите вход." },
                statusBefore = statusBefore,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }
        if (workingAssignment.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY) {
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                errorCode = CdzErrorCode.UNSUPPORTED_FORMAT,
                failureReason = workingAssignment.providerNote.ifBlank { "Формат материала не поддерживается нативно." },
                statusBefore = statusBefore,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }
        if (workingAssignment.declaredQuestionCount == 0 && workingAssignment.questions.isEmpty()) {
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                errorCode = CdzErrorCode.EMPTY_ASSIGNMENT,
                failureReason = "В этом задании нет интерактивных вопросов.",
                statusBefore = statusBefore,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }
        if (workingAssignment.allowedTries > 0 &&
            workingAssignment.attemptCount >= workingAssignment.allowedTries &&
            !(ctx.allowResume && (currentSession.meshAttemptId ?: 0L) > 0L && !currentSession.progress.localCompleted)
        ) {
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                attemptId = workingAssignment.lastAttemptId,
                errorCode = CdzErrorCode.ATTEMPTS_EXHAUSTED,
                failureReason = "Исчерпаны доступные попытки (${workingAssignment.attemptCount}/${workingAssignment.allowedTries}).",
                statusBefore = statusBefore,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }

        // Step 2: Start or resume attempt cleanly.
        val hasResumable = ctx.allowResume &&
            workingAssignment.questions.isNotEmpty() &&
            (currentSession.meshAttemptId ?: 0L) > 0L &&
            !currentSession.progress.localCompleted
        val attemptId: Long
        val attemptEpoch: Long
        if (hasResumable) {
            attemptId = currentSession.meshAttemptId!!
            attemptEpoch = currentSession.sessionEpoch
        } else {
            val startRes = executeWithRetry(
                assignmentId = workingAssignment.id,
                stage = "start_attempt",
                maxRetries = ctx.maxTransientRetries,
                baseDelayMs = ctx.retryBaseDelayMs,
                onRetry = onRetry
            ) {
                gateway.startOrResumeAttempt(safeOwner, workingAssignment)
            }
            if (startRes.isFailure) {
                val err = startRes.exceptionOrNull()!!
                return CdzRunResult(
                    success = false,
                    assignmentId = workingAssignment.id,
                    errorCode = mapThrowableToErrorCode(err),
                    failureReason = sanitizeReason(err, "Не удалось открыть попытку задания."),
                    statusBefore = statusBefore,
                    retriesCount = retriesProvider(),
                    durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                    isOverdueAssignment = isOverdue
                )
            }
            val (startedAssignment, startedSession) = startRes.getOrThrow()
            workingAssignment = startedAssignment
            currentSession = startedSession
            attemptId = startedSession.meshAttemptId ?: startedAssignment.attemptId ?: 0L
            attemptEpoch = startedSession.sessionEpoch
        }

        if (attemptId <= 0L) {
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                errorCode = CdzErrorCode.PARSE_ERROR,
                failureReason = "Сервер МЭШ не вернул идентификатор попытки.",
                statusBefore = statusBefore,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }

        // Step 3: Lossless parse & support audit across ALL questions.
        val questions = workingAssignment.questions
        if (questions.isEmpty()) {
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                attemptId = attemptId,
                errorCode = CdzErrorCode.EMPTY_ASSIGNMENT,
                failureReason = "В попытке ЦДЗ отсутствуют вопросы.",
                statusBefore = statusBefore,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }
        val unsupportedQuestions = questions.filterNot { it.isSupportedInteractive() }
        if (unsupportedQuestions.size == questions.size) {
            val rawTypes = unsupportedQuestions.mapNotNull { it.meshAnswerType.ifBlank { it.rawTypeName }.takeIf(String::isNotBlank) }.distinct()
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                attemptId = attemptId,
                errorCode = CdzErrorCode.UNSUPPORTED_FORMAT,
                failureReason = "Все вопросы имеют неподдерживаемый формат (${rawTypes.joinToString(", ").ifBlank { "неизвестный" }}).",
                statusBefore = statusBefore,
                totalQuestions = questions.size,
                parsedQuestions = questions.size,
                unsupportedQuestions = unsupportedQuestions.size,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }

        CdzDiagnostics.record(
            stage = CdzDiagnosticStage.PARSER,
            code = "ENGINE_QUESTIONS_AUDITED",
            detail = "total=${questions.size} unsupported=${unsupportedQuestions.size} overdue=$isOverdue",
            assignmentId = workingAssignment.id
        )

        // Step 4: Resolve, validate, persist draft, and submit each question step-by-step.
        val steps = mutableListOf<CdzQuestionStepStatus>()
        val syncedIds = currentSession.serverSyncedQuestionIds.toMutableSet()
        val resolvedAnswers = linkedMapOf<String, DigitalAnswer>()
        var firstBlockingError: Pair<CdzErrorCode, String>? = null

        for (q in questions) {
            val rawType = q.meshAnswerType.ifBlank { q.rawTypeName }.ifBlank { q.type.name }
            val category = registry.mapCategory(rawType)
            val supported = q.isSupportedInteractive()
            if (!supported) {
                steps += CdzQuestionStepStatus(
                    index = q.index,
                    questionId = q.id,
                    rawType = rawType,
                    category = category,
                    parsedOk = true,
                    supported = false,
                    answerProvided = false,
                    answerOrigin = CdzAnswerOrigin.NONE,
                    validationOk = false,
                    syncedToServer = false,
                    errorCode = CdzErrorCode.UNSUPPORTED_FORMAT
                )
                continue
            }

            val resolved = request.answerProvider.resolveAnswer(workingAssignment, q, currentSession, request.mode)
            if (resolved == null || !resolved.answer.isProvided()) {
                steps += CdzQuestionStepStatus(
                    index = q.index,
                    questionId = q.id,
                    rawType = rawType,
                    category = category,
                    parsedOk = true,
                    supported = true,
                    answerProvided = false,
                    answerOrigin = CdzAnswerOrigin.NONE,
                    validationOk = false,
                    syncedToServer = q.id in syncedIds,
                    errorCode = CdzErrorCode.VALIDATION_ERROR
                )
                if (firstBlockingError == null) {
                    firstBlockingError = CdzErrorCode.VALIDATION_ERROR to "Не получен ответ на вопрос ${q.index + 1}."
                }
                continue
            }

            val fmt = validator.validateFormat(q, resolved.answer)
            if (!fmt.isValid) {
                steps += CdzQuestionStepStatus(
                    index = q.index,
                    questionId = q.id,
                    rawType = rawType,
                    category = category,
                    parsedOk = true,
                    supported = true,
                    answerProvided = true,
                    answerOrigin = resolved.origin,
                    validationOk = false,
                    syncedToServer = q.id in syncedIds,
                    errorCode = CdzErrorCode.VALIDATION_ERROR
                )
                if (firstBlockingError == null) {
                    firstBlockingError = CdzErrorCode.VALIDATION_ERROR to (fmt.reason ?: "Некорректный формат ответа на вопрос ${q.index + 1}.")
                }
                continue
            }

            resolvedAnswers[q.id] = resolved.answer
            val alreadySynced = q.id in syncedIds &&
                currentSession.progress.answers[q.id] == resolved.answer

            // Always persist intermediate draft before remote submission.
            if (currentSession.progress.answers[q.id] != resolved.answer) {
                currentSession = gateway.saveDraftAnswer(
                    ownerKey = safeOwner,
                    assignmentId = workingAssignment.id,
                    questionId = q.id,
                    answer = resolved.answer,
                    expectedSessionEpoch = attemptEpoch,
                    expectedAttemptId = attemptId
                )
            }

            if (!request.submitAndFinish || alreadySynced) {
                steps += CdzQuestionStepStatus(
                    index = q.index,
                    questionId = q.id,
                    rawType = rawType,
                    category = category,
                    parsedOk = true,
                    supported = true,
                    answerProvided = true,
                    answerOrigin = resolved.origin,
                    validationOk = true,
                    syncedToServer = alreadySynced,
                    errorCode = CdzErrorCode.NONE
                )
                continue
            }

            var stepRetries = 0
            val sendRes = executeWithRetry(
                assignmentId = workingAssignment.id,
                stage = "answer_q${q.index + 1}",
                maxRetries = ctx.maxTransientRetries,
                baseDelayMs = ctx.retryBaseDelayMs,
                onRetry = {
                    stepRetries++
                    onRetry()
                }
            ) {
                gateway.submitAnswer(safeOwner, workingAssignment, attemptId, q, resolved.answer, attemptEpoch)
            }
            if (sendRes.isSuccess) {
                currentSession = sendRes.getOrThrow()
                syncedIds += q.id
                steps += CdzQuestionStepStatus(
                    index = q.index,
                    questionId = q.id,
                    rawType = rawType,
                    category = category,
                    parsedOk = true,
                    supported = true,
                    answerProvided = true,
                    answerOrigin = resolved.origin,
                    validationOk = true,
                    syncedToServer = true,
                    errorCode = CdzErrorCode.NONE,
                    retries = stepRetries
                )
            } else {
                val err = sendRes.exceptionOrNull()!!
                val code = mapThrowableToErrorCode(err).let {
                    if (it == CdzErrorCode.UNEXPECTED) CdzErrorCode.ANSWER_SUBMIT_FAILED else it
                }
                steps += CdzQuestionStepStatus(
                    index = q.index,
                    questionId = q.id,
                    rawType = rawType,
                    category = category,
                    parsedOk = true,
                    supported = true,
                    answerProvided = true,
                    answerOrigin = resolved.origin,
                    validationOk = true,
                    syncedToServer = false,
                    errorCode = code,
                    retries = stepRetries
                )
                if (firstBlockingError == null) {
                    firstBlockingError = code to sanitizeReason(err, "Не удалось сохранить ответ на вопрос ${q.index + 1}.")
                }
                // Stop immediately on terminal auth/lock/rate-limit faults rather than hammering server.
                if (code in setOf(
                        CdzErrorCode.SESSION_EXPIRED,
                        CdzErrorCode.ACCESS_FORBIDDEN,
                        CdzErrorCode.SERVER_DEADLINE_LOCKED,
                        CdzErrorCode.RATE_LIMITED,
                        CdzErrorCode.ATTEMPT_CONFLICT
                    )
                ) {
                    break
                }
            }
        }

        if (!request.submitAndFinish) {
            return CdzRunResult(
                success = firstBlockingError == null,
                assignmentId = workingAssignment.id,
                attemptId = attemptId,
                errorCode = firstBlockingError?.first ?: CdzErrorCode.NONE,
                failureReason = firstBlockingError?.second,
                statusBefore = statusBefore,
                totalQuestions = questions.size,
                parsedQuestions = questions.size,
                unsupportedQuestions = unsupportedQuestions.size,
                questionProgress = steps,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }

        val supportedQuestions = questions.filter { it.isSupportedInteractive() }
        val allSupportedSynced = supportedQuestions.all { it.id in syncedIds }
        if (!allSupportedSynced || firstBlockingError != null) {
            val (errCode, reason) = firstBlockingError ?: (
                CdzErrorCode.ANSWER_SUBMIT_FAILED to
                    "Не все ответы подтверждены сервером (${supportedQuestions.count { it.id in syncedIds }}/${supportedQuestions.size})."
                )
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                attemptId = attemptId,
                errorCode = errCode,
                failureReason = reason,
                statusBefore = statusBefore,
                totalQuestions = questions.size,
                parsedQuestions = questions.size,
                unsupportedQuestions = unsupportedQuestions.size,
                questionProgress = steps,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }

        // Step 5: Idempotent completion with double-submit guard.
        val idempotencyKey = computeSubmissionKey(workingAssignment.id, attemptId, resolvedAnswers)
        if (idempotencyKey in currentSession.submissionKeys) {
            val statusAfter = if (ctx.autoVerifyStatus) {
                verifyCompletionOnServer(safeOwner, workingAssignment, attemptId, ctx, onRetry)
            } else null
            return CdzRunResult(
                success = true,
                assignmentId = workingAssignment.id,
                attemptId = attemptId,
                errorCode = CdzErrorCode.NONE,
                statusBefore = statusBefore,
                statusAfter = statusAfter,
                serverVerifiedCompleted = statusAfter?.verified == true,
                totalQuestions = questions.size,
                parsedQuestions = questions.size,
                unsupportedQuestions = unsupportedQuestions.size,
                questionProgress = steps,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }

        val completeRes = gateway.completeAttempt(safeOwner, workingAssignment, attemptId, idempotencyKey)
        if (completeRes.isFailure) {
            val err = completeRes.exceptionOrNull()!!
            val code = mapThrowableToErrorCode(err).let {
                if (it == CdzErrorCode.UNEXPECTED) CdzErrorCode.COMPLETE_FAILED else it
            }
            // If server returned ambiguous conflict or 5xx, check server status before failing hard.
            val probed = if (code in setOf(CdzErrorCode.ATTEMPT_CONFLICT, CdzErrorCode.SERVER_UNAVAILABLE, CdzErrorCode.NETWORK_ERROR)) {
                verifyCompletionOnServer(safeOwner, workingAssignment, attemptId, ctx.copy(verifyRetries = 1), onRetry)
            } else null
            if (probed?.hasCompletionSignal == true && probed.verified) {
                CdzDiagnostics.record(
                    stage = CdzDiagnosticStage.SESSION,
                    code = "ENGINE_COMPLETE_RECOVERED_BY_VERIFY",
                    detail = "attempt=$attemptId",
                    assignmentId = workingAssignment.id
                )
                return CdzRunResult(
                    success = true,
                    assignmentId = workingAssignment.id,
                    attemptId = attemptId,
                    errorCode = CdzErrorCode.NONE,
                    statusBefore = statusBefore,
                    statusAfter = probed,
                    serverVerifiedCompleted = true,
                    totalQuestions = questions.size,
                    parsedQuestions = questions.size,
                    unsupportedQuestions = unsupportedQuestions.size,
                    questionProgress = steps,
                    retriesCount = retriesProvider(),
                    durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                    isOverdueAssignment = isOverdue
                )
            }
            return CdzRunResult(
                success = false,
                assignmentId = workingAssignment.id,
                attemptId = attemptId,
                errorCode = code,
                failureReason = sanitizeReason(err, "Не удалось завершить попытку на сервере МЭШ."),
                statusBefore = statusBefore,
                statusAfter = probed,
                serverVerifiedCompleted = false,
                totalQuestions = questions.size,
                parsedQuestions = questions.size,
                unsupportedQuestions = unsupportedQuestions.size,
                questionProgress = steps,
                retriesCount = retriesProvider(),
                durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                isOverdueAssignment = isOverdue
            )
        }

        val (inlineOfficial, _) = completeRes.getOrThrow()

        // Step 6: Mandatory follow-up server status verification!
        val statusAfter = if (ctx.autoVerifyStatus) {
            if (inlineOfficial != null && !inlineOfficial.completedAt.isNullOrBlank()) {
                gateway.recordCompletionVerified(safeOwner, workingAssignment, inlineOfficial)
                CdzServerStatusSnapshot(
                    challengeId = workingAssignment.challengeId,
                    attemptId = attemptId,
                    attemptCount = maxOf(workingAssignment.attemptCount, 1),
                    allowedTries = workingAssignment.allowedTries,
                    completedAt = inlineOfficial.completedAt,
                    scoreText = inlineOfficial.scoreText,
                    percent = officialPercentOf(inlineOfficial),
                    verified = true,
                    source = "result_api"
                )
            } else {
                verifyCompletionOnServer(safeOwner, workingAssignment, attemptId, ctx, onRetry)
            }
        } else null

        val verified = !ctx.autoVerifyStatus || (statusAfter?.verified == true)
        CdzDiagnostics.record(
            stage = CdzDiagnosticStage.SESSION,
            code = if (verified) "ENGINE_COMPLETED_VERIFIED" else "ENGINE_COMPLETED_UNVERIFIED",
            detail = "overdue=$isOverdue q=${questions.size} retries=${retriesProvider()} src=${statusAfter?.source.orEmpty()}",
            assignmentId = workingAssignment.id
        )

        return CdzRunResult(
            success = verified,
            assignmentId = workingAssignment.id,
            attemptId = attemptId,
            errorCode = if (verified) CdzErrorCode.NONE else CdzErrorCode.VERIFICATION_FAILED,
            failureReason = if (verified) null else "Завершение отправлено, но сервер ещё не подтвердил финальный статус попытки.",
            statusBefore = statusBefore,
            statusAfter = statusAfter,
            serverVerifiedCompleted = statusAfter?.verified == true,
            totalQuestions = questions.size,
            parsedQuestions = questions.size,
            unsupportedQuestions = unsupportedQuestions.size,
            questionProgress = steps,
            retriesCount = retriesProvider(),
            durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
            isOverdueAssignment = isOverdue
        )
    }

    private suspend fun verifyCompletionOnServer(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long,
        ctx: CdzSessionContext,
        onRetry: () -> Unit
    ): CdzServerStatusSnapshot {
        val attempts = ctx.verifyRetries.coerceIn(1, 5)
        for (i in 0 until attempts) {
            val resultRes = gateway.fetchOfficialResult(ownerKey, assignment, attemptId)
            if (resultRes.isSuccess) {
                val summary = resultRes.getOrThrow()
                val pct = officialPercentOf(summary)
                if (!summary.completedAt.isNullOrBlank() || !summary.scoreText.isNullOrBlank() || pct != null) {
                    gateway.recordCompletionVerified(ownerKey, assignment, summary)
                    return CdzServerStatusSnapshot(
                        challengeId = assignment.challengeId,
                        attemptId = attemptId,
                        attemptCount = maxOf(assignment.attemptCount, 1),
                        allowedTries = assignment.allowedTries,
                        completedAt = summary.completedAt,
                        scoreText = summary.scoreText,
                        percent = pct,
                        verified = true,
                        source = "result_api"
                    )
                }
            }
            val histRes = gateway.fetchAttemptHistory(ownerKey, assignment)
            if (histRes.isSuccess) {
                val list = histRes.getOrThrow()
                val entry = list.firstOrNull { it.attemptId == attemptId }
                    ?: list.firstOrNull { it.completedAt.isNotBlank() || it.score != null }
                if (entry != null && (entry.completedAt.isNotBlank() || entry.score != null)) {
                    val pct = if (entry.score != null && entry.maxScore != null && entry.maxScore > 0.0) {
                        ((entry.score / entry.maxScore) * 100.0).toInt().coerceIn(0, 100)
                    } else null
                    val scoreText = if (entry.score != null && entry.maxScore != null) {
                        "${entry.score}/${entry.maxScore}"
                    } else entry.score?.toString()
                    gateway.recordCompletionVerified(ownerKey, assignment, null)
                    return CdzServerStatusSnapshot(
                        challengeId = assignment.challengeId,
                        attemptId = entry.attemptId.takeIf { it > 0L } ?: attemptId,
                        attemptCount = maxOf(assignment.attemptCount, list.size),
                        allowedTries = assignment.allowedTries,
                        completedAt = entry.completedAt.ifBlank { null },
                        scoreText = scoreText,
                        percent = pct,
                        verified = true,
                        source = "history_api"
                    )
                }
            }
            if (i + 1 < attempts) {
                onRetry()
                delayFn(ctx.verifyDelayMs * (i + 1))
            }
        }
        return CdzServerStatusSnapshot(
            challengeId = assignment.challengeId,
            attemptId = attemptId,
            attemptCount = assignment.attemptCount,
            allowedTries = assignment.allowedTries,
            verified = false,
            source = "unconfirmed"
        )
    }

    private suspend fun <T> executeWithRetry(
        assignmentId: String,
        stage: String,
        maxRetries: Int,
        baseDelayMs: Long,
        onRetry: () -> Unit,
        block: suspend () -> Result<T>
    ): Result<T> {
        var attempt = 0
        while (true) {
            val res = try {
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (res.isSuccess) return res
            val err = res.exceptionOrNull() ?: return res
            val code = mapThrowableToErrorCode(err)
            val retryable = code in setOf(CdzErrorCode.NETWORK_ERROR, CdzErrorCode.NETWORK_TIMEOUT, CdzErrorCode.SERVER_UNAVAILABLE)
            if (!retryable || attempt >= maxRetries) return Result.failure(err)
            val waitMs = baseDelayMs * (1L shl attempt)
            onRetry()
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.NETWORK,
                code = "ENGINE_RETRY_${stage.uppercase()}_${attempt + 1}",
                detail = "err=${code.name} waitMs=$waitMs",
                assignmentId = assignmentId
            )
            delayFn(waitMs)
            attempt++
        }
    }

    private fun sanitizeReason(err: Throwable, fallback: String): String =
        DelayedSubmitTimer.sanitizeUserMessage(err.message, fallback)

    companion object {
        fun officialPercentOf(summary: DigitalOfficialAttemptSummary?): Int? {
            if (summary == null) return null
            val got = summary.gotScore ?: return null
            val max = summary.maxScore?.takeIf { it > 0.0 } ?: return null
            return ((got / max) * 100.0).toInt().coerceIn(0, 100)
        }

        fun isDueInPast(dueEpochDay: Long?, todayEpochDay: Long = LocalDate.now().toEpochDay()): Boolean =
            dueEpochDay != null && dueEpochDay in 1L until todayEpochDay

        fun computeSubmissionKey(
            assignmentId: String,
            attemptId: Long,
            answers: Map<String, DigitalAnswer>
        ): String {
            val serialized = answers.entries.sortedBy { it.key }.joinToString("|") { "${it.key}=${it.value}" }
            return MessageDigest.getInstance("SHA-256")
                .digest("$assignmentId|attempt:$attemptId|$serialized".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(24)
        }

        fun mapThrowableToErrorCode(err: Throwable): CdzErrorCode = when (err) {
            is SocketTimeoutException, is TimeoutCancellationException -> CdzErrorCode.NETWORK_TIMEOUT
            is MeshCdzAuthRequiredException -> CdzErrorCode.SESSION_EXPIRED
            is MeshCdzServerLockedException -> when (err.httpCode) {
                409 -> CdzErrorCode.ATTEMPT_CONFLICT
                422, 423 -> CdzErrorCode.SERVER_DEADLINE_LOCKED
                403 -> if (err.serverCode.contains("deadline", true) || err.serverCode.contains("expired", true)) {
                    CdzErrorCode.SERVER_DEADLINE_LOCKED
                } else if (err.serverCode.contains("tries", true) || err.serverCode.contains("attempt", true)) {
                    CdzErrorCode.ATTEMPTS_EXHAUSTED
                } else {
                    CdzErrorCode.ACCESS_FORBIDDEN
                }
                else -> CdzErrorCode.ACCESS_FORBIDDEN
            }
            is MeshCdzServiceUnavailableException ->
                if (err.httpCode == 429) CdzErrorCode.RATE_LIMITED else CdzErrorCode.SERVER_UNAVAILABLE
            is MeshCdzInvalidLaunchLinkException -> CdzErrorCode.INVALID_LAUNCH_LINK
            is MeshCdzEmptyMaterialsException -> CdzErrorCode.EMPTY_ASSIGNMENT
            is MeshCdzUnsupportedExternalException -> CdzErrorCode.UNSUPPORTED_FORMAT
            is MeshCdzParseException -> CdzErrorCode.PARSE_ERROR
            is MeshCdzNetworkException, is IOException -> CdzErrorCode.NETWORK_ERROR
            else -> CdzErrorCode.UNEXPECTED
        }
    }
}
