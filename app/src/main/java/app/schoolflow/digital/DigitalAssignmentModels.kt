package app.schoolflow.digital

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class DigitalExecutionMode(val title: String, val subtitle: String) {
    SOLO(
        title = "Самостоятельно",
        subtitle = "Без подсказок и вмешательства ИИ"
    ),
    AI_HINTS(
        title = "С подсказками ИИ",
        subtitle = "Контекстная помощь по текущему вопросу"
    ),
    AI_FULL_REVIEW(
        title = "Полный разбор ИИ",
        subtitle = "Анализ, решения, перепроверка и объяснения"
    )
}

@Serializable
enum class DigitalSourceKind {
    OFFICIAL_LINK_ONLY,
    MESH_LIVE,
    NATIVE_STRUCTURED,
    DEMO_PRACTICE
}

/**
 * Distinct load / error states so network, auth, parse, unsupported format, and temporary
 * server errors are never disguised as «МЭШ не передал материалы».
 */
@Serializable
enum class DigitalMaterialLoadState {
    LOADING,
    READY,
    EMPTY_MATERIALS,
    NETWORK_ERROR,
    AUTH_ERROR,
    PARSE_ERROR,
    UNSUPPORTED_FORMAT,
    SERVICE_UNAVAILABLE
}

@Serializable
enum class DigitalQuestionType {
    SINGLE_CHOICE,
    MULTI_CHOICE,
    TEXT_INPUT,
    NUMERIC_INPUT,
    MATH_EXPRESSION,
    MATCHING,
    ORDERING,
    GROUPS,
    TABLE_INPUT,
    GRID_INPUT,
    INLINE_CHOICE,
    FILL_BLANKS,
    IMAGE_CONTENT,
    TABLE_CONTENT,
    INTERACTIVE_MATERIAL,
    UNSUPPORTED
}

@Serializable
enum class HintAction(val label: String) {
    EXPLAIN_CONDITION("Объяснить условие"),
    STEP_HINT("Пошаговая подсказка"),
    FORMULAS("Нужные формулы"),
    CHECK_ANSWER("Проверить мой ответ"),
    ANALYZE_ERROR("Разобрать ошибку"),
    SOLUTION_METHOD("Метод решения")
}

@Serializable
enum class HintDifficulty(val label: String) {
    SIMPLE("Проще"),
    STANDARD("Обычно"),
    DEEP("Глубже")
}

@Serializable
enum class DigitalAiStage(val label: String) {
    IDLE("Готово к анализу"),
    LOADING_ASSIGNMENT("Анализирую задание"),
    ANALYZING_STRUCTURE("Изучаю условия"),
    ANALYZING_CONTENT("Подбираю способ решения"),
    FORMING_SOLUTIONS("Решаю задание"),
    CHECKING_ANSWERS("Проверяю результат"),
    PREPARING_RESULTS("Готовлю объяснение"),
    REVIEW_AND_CONFIRM("Ответ готов"),
    CANCELLED("Обработка остановлена"),
    ERROR("Не удалось завершить разбор")
}

@Serializable
enum class DigitalAiVisibleStage(val label: String) {
    ANALYZE_ASSIGNMENT("Анализ задания"),
    STUDY_QUESTIONS("Изучение вопросов"),
    PREPARE_SOLUTIONS("Подготовка решений"),
    CHECK_ANSWERS("Проверка ответов"),
    DONE("Решение готово")
}

fun DigitalAiStage.toVisibleStage(): DigitalAiVisibleStage? = when (this) {
    DigitalAiStage.LOADING_ASSIGNMENT -> DigitalAiVisibleStage.ANALYZE_ASSIGNMENT
    DigitalAiStage.ANALYZING_STRUCTURE,
    DigitalAiStage.ANALYZING_CONTENT -> DigitalAiVisibleStage.STUDY_QUESTIONS
    DigitalAiStage.FORMING_SOLUTIONS -> DigitalAiVisibleStage.PREPARE_SOLUTIONS
    DigitalAiStage.CHECKING_ANSWERS,
    DigitalAiStage.PREPARING_RESULTS -> DigitalAiVisibleStage.CHECK_ANSWERS
    DigitalAiStage.REVIEW_AND_CONFIRM -> DigitalAiVisibleStage.DONE
    DigitalAiStage.IDLE,
    DigitalAiStage.CANCELLED,
    DigitalAiStage.ERROR -> null
}

enum class DigitalPipelineStep {
    ANALYZE_CONDITION,
    DETECT_TYPE,
    SOLVE,
    RECHECK,
    VALIDATE_FORMAT,
    BUILD_EXPLANATION,
    READY_FOR_USER
}

/**
 * UTF-16 character range style descriptor from МЭШ `text_styles`.
 */
@Serializable
data class DigitalTextSpan(
    val start: Int,
    val end: Int,
    val tokens: Set<String> = emptySet()
)

@Serializable
sealed interface DigitalContentBlock {
    @Serializable
    @SerialName("text")
    data class TextBlock(
        val text: String,
        val spans: List<DigitalTextSpan> = emptyList()
    ) : DigitalContentBlock

    @Serializable
    @SerialName("formula")
    data class FormulaBlock(val latex: String, val caption: String = "") : DigitalContentBlock

    @Serializable
    @SerialName("image")
    data class ImageBlock(val url: String, val caption: String = "", val altText: String = "") : DigitalContentBlock

    @Serializable
    @SerialName("table")
    data class TableBlock(val headers: List<String>, val rows: List<List<String>>) : DigitalContentBlock

    @Serializable
    @SerialName("audio")
    data class AudioBlock(val url: String, val title: String = "", val materialId: String = "") : DigitalContentBlock

    @Serializable
    @SerialName("video")
    data class VideoBlock(val url: String, val title: String = "", val materialId: String = "") : DigitalContentBlock

    @Serializable
    @SerialName("link")
    data class LinkBlock(val title: String, val url: String, val note: String = "") : DigitalContentBlock
}

@Serializable
data class DigitalQuestionOption(
    val id: String,
    val text: String,
    val formula: String? = null,
    val imageUrl: String = "",
    val description: String = "",
    val textSpans: List<DigitalTextSpan> = emptyList(),
    val groupId: String = "",
    val isSource: Boolean = false,
    val isGroupHeader: Boolean = false,
    val imagePosition: DigitalImagePosition? = null
)

@Serializable
data class DigitalImagePosition(
    val xPercent: Float,
    val yPercent: Float,
    val optionIds: List<String>,
    val maxSelections: Int
)

@Serializable
data class DigitalMatchingPair(
    val leftId: String,
    val leftText: String,
    val rightId: String,
    val rightText: String
)

@Serializable
data class DigitalBlankSlot(
    val id: String,
    val placeholder: String = "___",
    val choices: List<String> = emptyList(),
    val choiceIds: List<String> = emptyList(),
    val textId: String = "",
    val position: Int = -1,
    val hint: String = ""
)

@Serializable
data class DigitalOrderGroup(
    val groupId: String,
    val label: String = "",
    val items: List<DigitalQuestionOption> = emptyList()
)

@Serializable
data class DigitalTableSchema(
    val rows: Int,
    val columns: Int,
    val columnHeaders: Boolean = false,
    val rowHeaders: Boolean = false,
    val cells: Map<String, String> = emptyMap(), // "row:col" -> text
    val inputCells: Set<String> = emptySet()     // "row:col"
) {
    fun valueAt(row: Int, col: Int): String = cells["$row:$col"].orEmpty()
    fun isInput(row: Int, col: Int): Boolean = "$row:$col" in inputCells
}

@Serializable
data class DigitalGridCell(
    val row: Int,
    val column: Int,
    val isHeader: Boolean = false,
    val isInput: Boolean = false,
    val inputType: String = "",
    val text: String = "",
    val textSpans: List<DigitalTextSpan> = emptyList(),
    val imageUrl: String = "",
    val imageDescription: String = "",
    val options: List<DigitalQuestionOption> = emptyList()
) {
    val isManualInput: Boolean get() = isInput && options.isEmpty()
    val isMultiple: Boolean get() =
        inputType.contains("multi", ignoreCase = true) || inputType.contains("multiple", ignoreCase = true)
}

@Serializable
data class DigitalGridSchema(
    val rows: List<Int> = emptyList(),
    val columns: List<Int> = emptyList(),
    val cells: Map<String, DigitalGridCell> = emptyMap() // "row:col" -> cell
) {
    fun cellAt(row: Int, col: Int): DigitalGridCell? = cells["$row:$col"]
}

@Serializable
data class DigitalGridCellValue(
    val optionIds: List<String> = emptyList(),
    val manual: String = ""
)

@Serializable
data class DigitalQuestion(
    val id: String,
    val index: Int = 0,
    val type: DigitalQuestionType = DigitalQuestionType.UNSUPPORTED,
    val prompt: String = "",
    val promptSpans: List<DigitalTextSpan> = emptyList(),
    val blocks: List<DigitalContentBlock> = emptyList(),
    val options: List<DigitalQuestionOption> = emptyList(),
    val matchingPairs: List<DigitalMatchingPair> = emptyList(),
    val matchingSources: List<DigitalQuestionOption> = emptyList(),
    val matchingTargets: List<DigitalQuestionOption> = emptyList(),
    val orderingItems: List<DigitalQuestionOption> = emptyList(),
    val orderGroups: List<DigitalOrderGroup> = emptyList(),
    val groupHeaders: List<DigitalQuestionOption> = emptyList(),
    val tableSchema: DigitalTableSchema? = null,
    val gridSchema: DigitalGridSchema? = null,
    val blankTemplate: String = "",
    val blankSlots: List<DigitalBlankSlot> = emptyList(),
    val blankTemplateReplacesPrompt: Boolean = true,
    val expectedHint: String = "",
    val referenceAnswer: DigitalAnswer? = null,
    val numericTolerance: Double = 0.001,
    val externalUrl: String? = null,
    val rawTypeName: String = "",
    val meshTaskId: Long? = null,
    val meshGroupNum: Int? = null,
    val meshOrder: Int? = null,
    val meshAnswerType: String = "",
    val serverSavedAnswer: DigitalAnswer? = null
)

fun DigitalQuestion.isSupportedInteractive(): Boolean =
    app.schoolflow.digital.engine.CdzTypeRegistry.default.isSupportedInteractive(this)

@Serializable
sealed interface DigitalAnswer {
    @Serializable
    @SerialName("empty")
    data object Empty : DigitalAnswer

    @Serializable
    @SerialName("single")
    data class SingleChoice(val optionId: String) : DigitalAnswer

    @Serializable
    @SerialName("multi")
    data class MultiChoice(val optionIds: Set<String>) : DigitalAnswer

    @Serializable
    @SerialName("text")
    data class Text(val value: String) : DigitalAnswer

    @Serializable
    @SerialName("numeric")
    data class Numeric(val rawValue: String) : DigitalAnswer

    @Serializable
    @SerialName("math")
    data class MathExpr(val expression: String) : DigitalAnswer

    @Serializable
    @SerialName("matching")
    data class Matching(val pairs: Map<String, String>) : DigitalAnswer

    @Serializable
    @SerialName("ordering")
    data class Ordering(val orderedIds: List<String>) : DigitalAnswer

    @Serializable
    @SerialName("order_multiple")
    data class OrderMultiple(val groupedOrderedIds: Map<String, List<String>>) : DigitalAnswer

    @Serializable
    @SerialName("groups")
    data class Groups(val assignments: Map<String, Set<String>>) : DigitalAnswer

    @Serializable
    @SerialName("table_cells")
    data class TableCells(val values: Map<String, String>) : DigitalAnswer // "row:col" -> text

    @Serializable
    @SerialName("grid_cells")
    data class GridCells(val values: Map<String, DigitalGridCellValue>) : DigitalAnswer // "row:col" -> value

    @Serializable
    @SerialName("blanks")
    data class FillBlanks(val values: Map<String, String>) : DigitalAnswer
}

fun DigitalAnswer.isProvided(): Boolean = when (this) {
    DigitalAnswer.Empty -> false
    is DigitalAnswer.SingleChoice -> optionId.isNotBlank()
    is DigitalAnswer.MultiChoice -> optionIds.isNotEmpty()
    is DigitalAnswer.Text -> value.isNotBlank()
    is DigitalAnswer.Numeric -> rawValue.isNotBlank()
    is DigitalAnswer.MathExpr -> expression.isNotBlank()
    is DigitalAnswer.Matching -> pairs.isNotEmpty()
    is DigitalAnswer.Ordering -> orderedIds.isNotEmpty()
    is DigitalAnswer.OrderMultiple -> groupedOrderedIds.values.any { it.isNotEmpty() }
    is DigitalAnswer.Groups -> assignments.values.any { it.isNotEmpty() }
    is DigitalAnswer.TableCells -> values.values.any { it.isNotBlank() }
    is DigitalAnswer.GridCells -> values.values.any { it.optionIds.isNotEmpty() || it.manual.isNotBlank() }
    is DigitalAnswer.FillBlanks -> values.values.any { it.isNotBlank() }
}

@Serializable
data class DigitalHistoryEntry(
    val attemptId: Long,
    val attemptNumber: Int = 0,
    val startedAt: String = "",
    val completedAt: String = "",
    val score: Double? = null,
    val maxScore: Double? = null
)

@Serializable
data class DigitalOfficialTaskResult(
    val taskId: Long,
    val number: Int,
    val promptPreview: String = "",
    val status: String = "",
    val scoreText: String? = null,
    val awaitingReview: Boolean = false,
    val userAnswerText: String = "",
    val correctAnswerText: String = "",
    val feedbackText: String = ""
)

@Serializable
data class DigitalOfficialAttemptSummary(
    val challengeId: String,
    val attemptId: Long,
    val scoreText: String? = null,
    val gotScore: Double? = null,
    val maxScore: Double? = null,
    val durationText: String? = null,
    val completedAt: String? = null,
    val attemptNum: Int? = null,
    val amountCorrect: Int? = null,
    val amountPartiallyCorrect: Int? = null,
    val amountWrong: Int? = null,
    val amountMissed: Int? = null,
    val amountWaiting: Int? = null,
    val tasks: List<DigitalOfficialTaskResult> = emptyList()
)

@Serializable
data class DigitalAssignment(
    val id: String,
    val homeworkId: String,
    val materialExternalId: String,
    val subjectId: String,
    val subjectName: String,
    val title: String,
    val description: String = "",
    val dueEpochDay: Long? = null,
    val sourceKind: DigitalSourceKind,
    val isGraded: Boolean = true,
    val officialUrl: String = "",
    val resolvedLaunchUrl: String = "",
    val challengeId: String = "",
    val materialUuid: String = "",
    val homeworkEntryId: Long? = null,
    val homeworkEntryStudentId: Long? = null,
    val attemptId: Long? = null,
    val attemptCount: Int = 0,
    val allowedTries: Int = 0,
    val lastAttemptId: Long? = null,
    val officialStatusText: String = "",
    val officialCompleted: Boolean = false,
    val declaredQuestionCount: Int? = null,
    val declaredResultPercent: Int? = null,
    val questions: List<DigitalQuestion> = emptyList(),
    val officialAttempt: DigitalOfficialAttemptSummary? = null,
    val attemptHistory: List<DigitalHistoryEntry> = emptyList(),
    val requiresEomAuth: Boolean = false,
    val isFizikonExternal: Boolean = false,
    val providerNote: String = ""
) {
    val totalQuestions: Int
        get() = if (questions.isNotEmpty()) questions.size else declaredQuestionCount ?: 0

    val supportedInteractiveQuestions: List<DigitalQuestion>
        get() = questions.filter { it.isSupportedInteractive() }

    val hasSupportedInteractiveQuestions: Boolean
        get() = questions.any { it.isSupportedInteractive() }

    val hasNativeQuestions: Boolean
        get() = questions.isNotEmpty()

    val needsQuestionRefresh: Boolean
        get() = questions.any {
            it.type == DigitalQuestionType.UNSUPPORTED &&
                MeshCdzParser.mapQuestionType(it.meshAnswerType) != DigitalQuestionType.UNSUPPORTED
        }
}

@Serializable
enum class DigitalQuestionAvailability {
    QUESTIONS_PRESENT,
    QUESTIONS_ABSENT,
    LOADING,
    LOAD_ERROR,
    UNSUPPORTED_FORMAT
}

@Serializable
enum class DigitalAvailabilityState {
    UNVERIFIED,
    LOADING,
    CONFIRMED,
    EMPTY,
    UNSUPPORTED,
    TRANSIENT_ERROR
}

@Serializable
data class DigitalAssignmentSummary(
    val assignmentId: String,
    val homeworkId: String,
    val title: String,
    val subjectName: String,
    val dueEpochDay: Long?,
    val sourceKind: DigitalSourceKind,
    val officialUrl: String,
    val totalQuestions: Int?,
    val answeredQuestions: Int,
    val officialCompleted: Boolean,
    val officialResultPercent: Int?,
    val localCompleted: Boolean,
    val challengeId: String = "",
    val officialScoreText: String? = null,
    val availabilityState: DigitalAvailabilityState = DigitalAvailabilityState.UNVERIFIED,
    val validatedQuestionCount: Int? = null,
    val isAssignedMaterial: Boolean = false,
    val hasStructuredDigitalFlag: Boolean = false,
    val officialStatusText: String = "",
    val isInformationalMaterial: Boolean = false,
    val classification: app.schoolflow.digital.engine.CdzContentClassification? = null
) {
    val isNativeAvailable: Boolean
        get() = availabilityState == DigitalAvailabilityState.CONFIRMED

    val canLaunchPassage: Boolean
        get() = DigitalAssignmentMapper.canLaunchPassage(this)

    val questionAvailability: DigitalQuestionAvailability
        get() = DigitalAssignmentMapper.resolveQuestionAvailability(this)

    val isMixedMaterial: Boolean
        get() = classification is app.schoolflow.digital.engine.CdzContentClassification.Mixed

    val isViewOnlyMaterial: Boolean
        get() = classification is app.schoolflow.digital.engine.CdzContentClassification.ViewOnly ||
            (classification == null && isInformationalMaterial)
}

@Serializable
data class DigitalCheckFeedback(
    val isCorrect: Boolean,
    val message: String,
    val official: Boolean = false
)

@Serializable
enum class DigitalQuestionAiStatus(val label: String) {
    PENDING("Ожидает"),
    PROCESSING("Обработка"),
    VALIDATING("Проверка"),
    COMPLETED("Готово"),
    FAILED("Ошибка"),
    NEEDS_REVIEW("Проверить")
}

@Serializable
data class DigitalQuestionAnalysis(
    val questionId: String,
    val questionIndex: Int,
    val detectedType: DigitalQuestionType,
    val proposedAnswerText: String,
    val proposedAnswer: DigitalAnswer = DigitalAnswer.Empty,
    val explanation: String,
    val recheckSummary: String,
    val formatValid: Boolean,
    val needsReview: Boolean,
    val uncertaintyReason: String? = null,
    val completedSteps: List<String> = emptyList(),
    val userEdited: Boolean = false,
    val durationMs: Long = 0L,
    val status: DigitalQuestionAiStatus? = null
) {
    fun resolvedStatus(): DigitalQuestionAiStatus = status ?: when {
        !formatValid && !proposedAnswer.isProvided() -> DigitalQuestionAiStatus.FAILED
        needsReview || !formatValid -> DigitalQuestionAiStatus.NEEDS_REVIEW
        else -> DigitalQuestionAiStatus.COMPLETED
    }
}

@Serializable
data class DigitalAssignmentResult(
    val assignmentId: String,
    val analyses: List<DigitalQuestionAnalysis> = emptyList(),
    val totalElapsedMs: Long = 0L,
    val completedAtEpochMs: Long = 0L,
    val isOfficialGrade: Boolean = false,
    val officialResultPercent: Int? = null,
    val userConfirmedForReview: Boolean = false,
    val submissionAttemptId: String? = null,
    val attemptId: Long? = null
) {
    val needsReviewCount: Int get() = analyses.count { it.needsReview || !it.formatValid }
}

@Serializable
data class DigitalAttemptArchiveEntry(
    val attemptId: Long,
    val assignmentId: String,
    val ownerKey: String,
    val answeredCount: Int,
    val totalQuestions: Int,
    val archivedAtEpochMs: Long,
    val officialResult: DigitalOfficialAttemptSummary? = null,
    val answers: Map<String, DigitalAnswer> = emptyMap()
)

data class DigitalUnifiedAttemptSnapshot(
    val assignmentId: String,
    val attemptId: Long?,
    val totalQuestions: Int,
    val savedAnsweredCount: Int,
    val aiCompletedCount: Int,
    val aiMatchesCurrentAttempt: Boolean,
    val effectiveFilledCount: Int,
    val unsyncedCount: Int,
    val hasDiscrepancy: Boolean,
    val isAllFilled: Boolean
)

@Serializable
data class DigitalAssignmentProgress(
    val currentQuestionIndex: Int = 0,
    val answers: Map<String, DigitalAnswer> = emptyMap(),
    val checkedFeedback: Map<String, DigitalCheckFeedback> = emptyMap(),
    val mode: DigitalExecutionMode = DigitalExecutionMode.SOLO,
    val localCompleted: Boolean = false,
    val updatedAtEpochMs: Long = 0L
) {
    val answeredCount: Int get() = answers.values.count { it.isProvided() }
}

@Serializable
data class DigitalHintEntry(
    val id: String,
    val questionId: String,
    val action: HintAction,
    val difficulty: HintDifficulty,
    val responseText: String,
    val createdAtEpochMs: Long
)

@Serializable
data class DigitalAssignmentSession(
    val assignmentId: String,
    val ownerKey: String,
    val progress: DigitalAssignmentProgress = DigitalAssignmentProgress(),
    val aiResult: DigitalAssignmentResult? = null,
    val hintsByQuestion: Map<String, List<DigitalHintEntry>> = emptyMap(),
    val submissionKeys: Set<String> = emptySet(),
    val lastSyncedOfficialStatus: String = "",
    val meshAttemptId: Long? = null,
    val serverSyncedQuestionIds: Set<String> = emptySet(),
    val cachedAssignment: DigitalAssignment? = null,
    val officialResult: DigitalOfficialAttemptSummary? = null,
    val delayedSubmitDurationSeconds: Int = 0,
    val delayedSubmitReadyAtEpochMs: Long? = null,
    val lastAvailabilityState: DigitalAvailabilityState = DigitalAvailabilityState.UNVERIFIED,
    val lastAvailabilityCheckedAtMs: Long = 0L,
    val sessionActive: Boolean = false,
    val isMinimized: Boolean = false,
    val sessionStatusText: String = "",
    val activeRunQuestionCount: Int = 0,
    val activeRunProcessedCount: Int = 0,
    val activeRunRunning: Boolean = false,
    val attemptHistorySnapshots: List<DigitalAttemptArchiveEntry> = emptyList(),
    val sessionEpoch: Long = 0L,
    val cachedClassification: app.schoolflow.digital.engine.CdzContentClassification? = null,
    val cachedClassificationFingerprint: String = ""
) {
    // The diary may already be marked done while a second attempt is in progress.
    // Only completion evidence for this attempt closes the runner.
    fun isCurrentAttemptFinished(assignment: DigitalAssignment? = cachedAssignment): Boolean {
        if (progress.localCompleted) return true
        val id = meshAttemptId?.takeIf { it > 0L } ?: return false
        return officialResult?.attemptId == id || assignment?.officialAttempt?.attemptId == id ||
            assignment?.attemptHistory?.any {
                it.attemptId == id && it.completedAt.isNotBlank()
            } == true
    }

    fun canResumeMeshAttempt(assignment: DigitalAssignment): Boolean =
        assignment.id == assignmentId && assignment.sourceKind == DigitalSourceKind.MESH_LIVE &&
            (meshAttemptId ?: 0L) > 0L && !isCurrentAttemptFinished(assignment) &&
            assignment.hasSupportedInteractiveQuestions

    /**
     * Distinguishes an active unfinished local passage session from completed, unstarted, or
     * auth-level МЭШ sessions so reopening jumps straight back in without re-showing mode picker.
     */
    fun hasUnfinishedSession(officialCompleted: Boolean = false): Boolean {
        if (isCurrentAttemptFinished()) return false
        if ((meshAttemptId ?: 0L) > 0L) return true
        if (officialCompleted || officialResult?.completedAt != null) return false
        return sessionActive ||
            progress.answeredCount > 0 ||
            matchingAiResultForCurrentAttempt() != null ||
            (delayedSubmitReadyAtEpochMs ?: 0L) > 0L
    }

    fun matchingAiResultForCurrentAttempt(): DigitalAssignmentResult? {
        val ai = aiResult ?: return null
        val curAttempt = meshAttemptId
        if (curAttempt != null && curAttempt > 0L && ai.attemptId != null && ai.attemptId > 0L && ai.attemptId != curAttempt) {
            return null
        }
        return ai
    }

    /**
     * Single source of truth for answer counts and submission readiness across UI, close dialog,
     * minimized banner, and official attempt upload.
     */
    fun computeUnifiedSnapshot(questions: List<DigitalQuestion>): DigitalUnifiedAttemptSnapshot {
        val validSaved = questions.count { q ->
            val ans = progress.answers[q.id]
            ans != null && ans.isProvided() && DigitalAssignmentValidator.validateAnswerFormat(q, ans).isValid
        }
        val matchingAi = matchingAiResultForCurrentAttempt()
        val aiById = matchingAi?.analyses?.associateBy { it.questionId }.orEmpty()
        val aiCompleted = questions.count { q ->
            val a = aiById[q.id]
            a != null && a.resolvedStatus() == DigitalQuestionAiStatus.COMPLETED &&
                a.formatValid && a.proposedAnswer.isProvided() &&
                DigitalAssignmentValidator.validateAnswerFormat(q, a.proposedAnswer).isValid
        }
        val effectiveFilled = questions.count { q ->
            val saved = progress.answers[q.id]
            val hasSaved = saved != null && saved.isProvided() && DigitalAssignmentValidator.validateAnswerFormat(q, saved).isValid
            if (hasSaved) true else {
                val ai = aiById[q.id]
                ai != null && ai.resolvedStatus() == DigitalQuestionAiStatus.COMPLETED &&
                    ai.formatValid && ai.proposedAnswer.isProvided() &&
                    DigitalAssignmentValidator.validateAnswerFormat(q, ai.proposedAnswer).isValid
            }
        }
        val unsynced = questions.count { q ->
            val saved = progress.answers[q.id]
            val hasSaved = saved != null && saved.isProvided() && DigitalAssignmentValidator.validateAnswerFormat(q, saved).isValid
            val ai = aiById[q.id]
            val hasValidAi = ai != null && ai.resolvedStatus() == DigitalQuestionAiStatus.COMPLETED &&
                ai.formatValid && ai.proposedAnswer.isProvided() &&
                DigitalAssignmentValidator.validateAnswerFormat(q, ai.proposedAnswer).isValid
            (hasSaved && q.id !in serverSyncedQuestionIds) || (!hasSaved && hasValidAi)
        }
        val total = questions.size
        return DigitalUnifiedAttemptSnapshot(
            assignmentId = assignmentId,
            attemptId = meshAttemptId,
            totalQuestions = total,
            savedAnsweredCount = validSaved,
            aiCompletedCount = aiCompleted,
            aiMatchesCurrentAttempt = matchingAi != null,
            effectiveFilledCount = effectiveFilled,
            unsyncedCount = unsynced,
            hasDiscrepancy = matchingAi != null && aiCompleted != validSaved,
            isAllFilled = total > 0 && effectiveFilled == total
        )
    }
}

@Serializable
data class DigitalStorePayload(
    val sessions: Map<String, DigitalAssignmentSession> = emptyMap(),
    val lastDelayDurationSeconds: Int = 0
)

data class DigitalAiRunState(
    val stage: DigitalAiStage = DigitalAiStage.IDLE,
    val currentQuestionIndex: Int = 0,
    val processedCount: Int = 0,
    val totalCount: Int = 0,
    val currentQuestionStep: String = "",
    val estimatedRemainingSeconds: Long? = null,
    val elapsedMs: Long = 0L,
    val errorMessage: String? = null,
    val retryingQuestionIds: Set<String> = emptySet(),
    val questionStatuses: Map<String, DigitalQuestionAiStatus> = emptyMap()
) {
    val isRunning: Boolean
        get() = stage in setOf(
            DigitalAiStage.LOADING_ASSIGNMENT,
            DigitalAiStage.ANALYZING_STRUCTURE,
            DigitalAiStage.ANALYZING_CONTENT,
            DigitalAiStage.FORMING_SOLUTIONS,
            DigitalAiStage.CHECKING_ANSWERS,
            DigitalAiStage.PREPARING_RESULTS
        )

    val completedCount: Int
        get() = questionStatuses.values.count { it == DigitalQuestionAiStatus.COMPLETED }

    val failedCount: Int
        get() = questionStatuses.values.count { it == DigitalQuestionAiStatus.FAILED }

    val needsReviewCount: Int
        get() = questionStatuses.values.count { it == DigitalQuestionAiStatus.NEEDS_REVIEW }

    val isAllCompletedAndValidated: Boolean
        get() = totalCount > 0 &&
            questionStatuses.size >= totalCount &&
            completedCount == totalCount &&
            failedCount == 0 &&
            needsReviewCount == 0

    val progressFraction: Float
        get() {
            if (totalCount <= 0) return 0f
            val settled = questionStatuses.values.count {
                it == DigitalQuestionAiStatus.COMPLETED ||
                    it == DigitalQuestionAiStatus.FAILED ||
                    it == DigitalQuestionAiStatus.NEEDS_REVIEW
            }
            val done = if (questionStatuses.isNotEmpty()) settled else processedCount
            return (done.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
        }

    fun summaryBannerText(expectedTotal: Int = totalCount): String {
        val total = maxOf(expectedTotal, totalCount)
        if (isRunning) {
            return when {
                stage == DigitalAiStage.CHECKING_ANSWERS || stage == DigitalAiStage.PREPARING_RESULTS ->
                    if (total > 0) "Проверка результатов · $completedCount из $total" else "Проверка результатов"
                total > 0 && completedCount > 0 -> "Подготовлено $completedCount из $total"
                else -> "Идёт обработка задания"
            }
        }
        if (stage == DigitalAiStage.CANCELLED) return "Обработка остановлена"
        if (total > 0 && isAllCompletedAndValidated && completedCount == total) {
            return "Все ответы готовы"
        }
        if (failedCount > 0) {
            return "Не удалось обработать $failedCount ${questionWordAccusative(failedCount)}"
        }
        if (stage == DigitalAiStage.ERROR) return "Не удалось завершить разбор"
        if (total > 0 && questionStatuses.isNotEmpty()) {
            return if (needsReviewCount == 1 && completedCount + needsReviewCount >= total) {
                "Необходима проверка одного вопроса"
            } else if (needsReviewCount > 1 && completedCount + needsReviewCount >= total) {
                "Подготовлено $completedCount из $total · нужна проверка: $needsReviewCount"
            } else {
                "Подготовлено $completedCount из $total ответов"
            }
        }
        return "Готово к анализу"
    }

    companion object {
        fun fromSnapshot(
            questions: List<DigitalQuestion>,
            result: DigitalAssignmentResult?,
            stageOverride: DigitalAiStage? = null,
            errorMessage: String? = null,
            retryingQuestionIds: Set<String> = emptySet()
        ): DigitalAiRunState {
            val byId = result?.analyses?.associateBy { it.questionId }.orEmpty()
            val statuses = linkedMapOf<String, DigitalQuestionAiStatus>()
            questions.forEach { q ->
                statuses[q.id] = byId[q.id]?.resolvedStatus() ?: DigitalQuestionAiStatus.PENDING
            }
            val completed = statuses.values.count { it == DigitalQuestionAiStatus.COMPLETED }
            val settled = statuses.values.count {
                it == DigitalQuestionAiStatus.COMPLETED ||
                    it == DigitalQuestionAiStatus.FAILED ||
                    it == DigitalQuestionAiStatus.NEEDS_REVIEW
            }
            val allDone = questions.isNotEmpty() && completed == questions.size
            val resolvedStage = stageOverride ?: when {
                result == null -> DigitalAiStage.IDLE
                allDone -> DigitalAiStage.REVIEW_AND_CONFIRM
                statuses.values.any { it == DigitalQuestionAiStatus.FAILED } -> DigitalAiStage.ERROR
                else -> DigitalAiStage.REVIEW_AND_CONFIRM
            }
            return DigitalAiRunState(
                stage = resolvedStage,
                processedCount = settled,
                totalCount = questions.size,
                elapsedMs = result?.totalElapsedMs ?: 0L,
                errorMessage = errorMessage,
                retryingQuestionIds = retryingQuestionIds,
                questionStatuses = statuses
            )
        }

        private fun questionWordAccusative(count: Int): String {
            val mod100 = count % 100
            val mod10 = count % 10
            return when {
                mod100 in 11..14 -> "вопросов"
                mod10 == 1 -> "вопрос"
                mod10 in 2..4 -> "вопроса"
                else -> "вопросов"
            }
        }
    }
}
