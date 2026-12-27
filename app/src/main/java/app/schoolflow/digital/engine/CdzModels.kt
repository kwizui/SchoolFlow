package app.schoolflow.digital.engine

import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentProgress
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalBlankSlot
import app.schoolflow.digital.DigitalCheckFeedback
import app.schoolflow.digital.DigitalContentBlock
import app.schoolflow.digital.DigitalExecutionMode
import app.schoolflow.digital.DigitalGridSchema
import app.schoolflow.digital.DigitalHistoryEntry
import app.schoolflow.digital.DigitalMatchingPair
import app.schoolflow.digital.DigitalOfficialAttemptSummary
import app.schoolflow.digital.DigitalOrderGroup
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.DigitalTableSchema
import app.schoolflow.digital.DigitalTextSpan
import app.schoolflow.digital.isProvided
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Classifies a digital material by real capability rather than conflating study materials
 * («Изучить») with graded interactive tests («Пройти»).
 */
@Serializable
enum class CdzMaterialKind {
    INTERACTIVE_CHALLENGE,
    CMS_INTERACTIVE,
    INFORMATIONAL_MATERIAL,
    EXTERNAL_PLATFORM,
    ATTACHMENT,
    UNKNOWN
}

/** Honest support level reported by [CdzTypeRegistry] and technical documentation. */
@Serializable
enum class CdzFormatSupportLevel {
    CONFIRMED,
    PARTIAL,
    INFORMATIONAL,
    UNSUPPORTED
}

/** Normalized question categories decoupled from raw provider wire strings. */
@Serializable
enum class CdzQuestionCategory {
    SINGLE_CHOICE,
    MULTI_CHOICE,
    TEXT_INPUT,
    NUMERIC_INPUT,
    MATCHING,
    ORDERING,
    GROUPS,
    TABLE_INPUT,
    GRID_INPUT,
    INLINE_CHOICE,
    FILL_BLANKS,
    MATH_EXPRESSION,
    COMPOUND,
    INFORMATIONAL,
    UNKNOWN
}

/** Provider-specific metadata isolated from UI rendering models. */
@Serializable
data class CdzExternalMeta(
    val provider: String = "mesh",
    val meshTaskId: Long? = null,
    val meshGroupNum: Int? = null,
    val meshOrder: Int? = null,
    val rawAnswerType: String = "",
    val challengeId: String = "",
    val materialUuid: String = "",
    val homeworkEntryId: Long? = null,
    val homeworkEntryStudentId: Long? = null,
    val officialUrl: String = "",
    val resolvedLaunchUrl: String = "",
    val requiresEomAuth: Boolean = false,
    val isFizikonExternal: Boolean = false
)

/** Normalized immutable content blocks inside a question (including embedded tables & compound groups). */
@Serializable
sealed interface CdzContent {
    @Serializable
    @SerialName("text")
    data class Text(
        val value: String,
        val spans: List<DigitalTextSpan> = emptyList()
    ) : CdzContent

    @Serializable
    @SerialName("formula")
    data class Formula(
        val latex: String,
        val caption: String = ""
    ) : CdzContent

    @Serializable
    @SerialName("image")
    data class Image(
        val url: String,
        val caption: String = "",
        val altText: String = ""
    ) : CdzContent

    @Serializable
    @SerialName("table")
    data class Table(
        val headers: List<String>,
        val rows: List<List<String>>
    ) : CdzContent

    @Serializable
    @SerialName("audio")
    data class Audio(
        val url: String,
        val title: String = "",
        val materialId: String = ""
    ) : CdzContent

    @Serializable
    @SerialName("video")
    data class Video(
        val url: String,
        val title: String = "",
        val materialId: String = ""
    ) : CdzContent

    @Serializable
    @SerialName("link")
    data class Link(
        val title: String,
        val url: String,
        val note: String = ""
    ) : CdzContent

    @Serializable
    @SerialName("compound")
    data class Compound(
        val children: List<CdzContent>
    ) : CdzContent
}

/** Normalized question model owned by Universal CDZ Engine. */
@Serializable
data class CdzQuestion(
    val id: String,
    val index: Int = 0,
    val category: CdzQuestionCategory = CdzQuestionCategory.UNKNOWN,
    val supportLevel: CdzFormatSupportLevel = CdzFormatSupportLevel.UNSUPPORTED,
    val required: Boolean = true,
    val prompt: String = "",
    val promptSpans: List<DigitalTextSpan> = emptyList(),
    val contents: List<CdzContent> = emptyList(),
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
    val serverSavedAnswer: DigitalAnswer? = null,
    val externalMeta: CdzExternalMeta = CdzExternalMeta()
) {
    val isInteractive: Boolean
        get() = CdzTypeRegistry.default.isSupportedInteractive(toLegacyQuestion())
}

/** Normalized assignment model used across Solo, AI Hints, and AI Review modes. */
@Serializable
data class CdzAssignment(
    val id: String,
    val homeworkId: String,
    val materialExternalId: String,
    val subjectId: String,
    val subjectName: String,
    val title: String,
    val description: String = "",
    val dueEpochDay: Long? = null,
    val materialKind: CdzMaterialKind = CdzMaterialKind.UNKNOWN,
    val sourceKind: DigitalSourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
    val isGraded: Boolean = true,
    val officialStatusText: String = "",
    val officialCompleted: Boolean = false,
    val attemptId: Long? = null,
    val attemptCount: Int = 0,
    val allowedTries: Int = 0,
    val lastAttemptId: Long? = null,
    val declaredQuestionCount: Int? = null,
    val declaredResultPercent: Int? = null,
    val questions: List<CdzQuestion> = emptyList(),
    val materials: List<CdzContent> = emptyList(),
    val officialResult: CdzResult? = null,
    val attemptHistory: List<DigitalHistoryEntry> = emptyList(),
    val unsupportedRawTypes: Set<String> = emptySet(),
    val providerNote: String = "",
    val externalMeta: CdzExternalMeta = CdzExternalMeta()
) {
    val interactiveQuestions: List<CdzQuestion> get() = questions.filter { it.isInteractive }
    val hasInteractiveQuestions: Boolean get() = questions.any { it.isInteractive }
}

/** Normalized progress snapshot mapped cleanly to [DigitalAssignmentProgress]. */
@Serializable
data class CdzProgress(
    val assignmentId: String,
    val currentQuestionIndex: Int = 0,
    val answers: Map<String, DigitalAnswer> = emptyMap(),
    val syncedQuestionIds: Set<String> = emptySet(),
    val checkedFeedback: Map<String, DigitalCheckFeedback> = emptyMap(),
    val mode: DigitalExecutionMode = DigitalExecutionMode.SOLO,
    val localCompleted: Boolean = false,
    val updatedAtEpochMs: Long = 0L
) {
    val answeredCount: Int get() = answers.values.count { it.isProvided() }
}

/** Normalized official or local practice result. */
@Serializable
data class CdzResult(
    val assignmentId: String,
    val isOfficial: Boolean,
    val summary: DigitalOfficialAttemptSummary? = null,
    val scoreText: String? = null,
    val completedAt: String? = null
)

/** Normalized session state wrapper aligned with [CdzStateMachine]. */
@Serializable
data class CdzSessionState(
    val assignmentId: String,
    val ownerKey: String,
    val attemptId: Long? = null,
    val sessionEpoch: Long = 0L,
    val progress: CdzProgress,
    val active: Boolean = false,
    val minimized: Boolean = false
)

fun DigitalContentBlock.toCdzContent(): CdzContent = when (this) {
    is DigitalContentBlock.TextBlock -> CdzContent.Text(text, spans)
    is DigitalContentBlock.FormulaBlock -> CdzContent.Formula(latex, caption)
    is DigitalContentBlock.ImageBlock -> CdzContent.Image(url, caption, altText)
    is DigitalContentBlock.TableBlock -> CdzContent.Table(headers, rows)
    is DigitalContentBlock.AudioBlock -> CdzContent.Audio(url, title, materialId)
    is DigitalContentBlock.VideoBlock -> CdzContent.Video(url, title, materialId)
    is DigitalContentBlock.LinkBlock -> CdzContent.Link(title, url, note)
}

fun CdzContent.toLegacyBlock(): DigitalContentBlock? = when (this) {
    is CdzContent.Text -> DigitalContentBlock.TextBlock(value, spans)
    is CdzContent.Formula -> DigitalContentBlock.FormulaBlock(latex, caption)
    is CdzContent.Image -> DigitalContentBlock.ImageBlock(url, caption, altText)
    is CdzContent.Table -> DigitalContentBlock.TableBlock(headers, rows)
    is CdzContent.Audio -> DigitalContentBlock.AudioBlock(url, title, materialId)
    is CdzContent.Video -> DigitalContentBlock.VideoBlock(url, title, materialId)
    is CdzContent.Link -> DigitalContentBlock.LinkBlock(title, url, note)
    is CdzContent.Compound -> null
}

fun CdzContent.flattenLegacyBlocks(): List<DigitalContentBlock> = when (this) {
    is CdzContent.Compound -> children.flatMap { it.flattenLegacyBlocks() }
    else -> listOfNotNull(toLegacyBlock())
}

fun DigitalQuestionType.toCdzCategory(): CdzQuestionCategory = when (this) {
    DigitalQuestionType.SINGLE_CHOICE -> CdzQuestionCategory.SINGLE_CHOICE
    DigitalQuestionType.MULTI_CHOICE -> CdzQuestionCategory.MULTI_CHOICE
    DigitalQuestionType.TEXT_INPUT -> CdzQuestionCategory.TEXT_INPUT
    DigitalQuestionType.NUMERIC_INPUT -> CdzQuestionCategory.NUMERIC_INPUT
    DigitalQuestionType.MATH_EXPRESSION -> CdzQuestionCategory.MATH_EXPRESSION
    DigitalQuestionType.MATCHING -> CdzQuestionCategory.MATCHING
    DigitalQuestionType.ORDERING -> CdzQuestionCategory.ORDERING
    DigitalQuestionType.GROUPS -> CdzQuestionCategory.GROUPS
    DigitalQuestionType.TABLE_INPUT -> CdzQuestionCategory.TABLE_INPUT
    DigitalQuestionType.GRID_INPUT -> CdzQuestionCategory.GRID_INPUT
    DigitalQuestionType.INLINE_CHOICE -> CdzQuestionCategory.INLINE_CHOICE
    DigitalQuestionType.FILL_BLANKS -> CdzQuestionCategory.FILL_BLANKS
    DigitalQuestionType.IMAGE_CONTENT,
    DigitalQuestionType.TABLE_CONTENT,
    DigitalQuestionType.INTERACTIVE_MATERIAL -> CdzQuestionCategory.INFORMATIONAL
    DigitalQuestionType.UNSUPPORTED -> CdzQuestionCategory.UNKNOWN
}

fun CdzQuestionCategory.toLegacyQuestionType(): DigitalQuestionType = when (this) {
    CdzQuestionCategory.SINGLE_CHOICE -> DigitalQuestionType.SINGLE_CHOICE
    CdzQuestionCategory.MULTI_CHOICE -> DigitalQuestionType.MULTI_CHOICE
    CdzQuestionCategory.TEXT_INPUT -> DigitalQuestionType.TEXT_INPUT
    CdzQuestionCategory.NUMERIC_INPUT -> DigitalQuestionType.NUMERIC_INPUT
    CdzQuestionCategory.MATH_EXPRESSION -> DigitalQuestionType.MATH_EXPRESSION
    CdzQuestionCategory.MATCHING -> DigitalQuestionType.MATCHING
    CdzQuestionCategory.ORDERING -> DigitalQuestionType.ORDERING
    CdzQuestionCategory.GROUPS -> DigitalQuestionType.GROUPS
    CdzQuestionCategory.TABLE_INPUT -> DigitalQuestionType.TABLE_INPUT
    CdzQuestionCategory.GRID_INPUT -> DigitalQuestionType.GRID_INPUT
    CdzQuestionCategory.INLINE_CHOICE -> DigitalQuestionType.INLINE_CHOICE
    CdzQuestionCategory.FILL_BLANKS -> DigitalQuestionType.FILL_BLANKS
    CdzQuestionCategory.COMPOUND,
    CdzQuestionCategory.INFORMATIONAL -> DigitalQuestionType.INTERACTIVE_MATERIAL
    CdzQuestionCategory.UNKNOWN -> DigitalQuestionType.UNSUPPORTED
}

fun DigitalQuestion.toCdzQuestion(): CdzQuestion {
    val cat = type.toCdzCategory()
    val handler = CdzTypeRegistry.default.handlerForRawType(meshAnswerType.ifBlank { rawTypeName })
        ?: CdzTypeRegistry.default.handlerForCategory(cat)
    return CdzQuestion(
        id = id,
        index = index,
        category = cat,
        supportLevel = handler?.supportLevel ?: CdzFormatSupportLevel.UNSUPPORTED,
        prompt = prompt,
        promptSpans = promptSpans,
        contents = blocks.map { it.toCdzContent() },
        options = options,
        matchingPairs = matchingPairs,
        matchingSources = matchingSources,
        matchingTargets = matchingTargets,
        orderingItems = orderingItems,
        orderGroups = orderGroups,
        groupHeaders = groupHeaders,
        tableSchema = tableSchema,
        gridSchema = gridSchema,
        blankTemplate = blankTemplate,
        blankSlots = blankSlots,
        blankTemplateReplacesPrompt = blankTemplateReplacesPrompt,
        expectedHint = expectedHint,
        referenceAnswer = referenceAnswer,
        numericTolerance = numericTolerance,
        serverSavedAnswer = serverSavedAnswer,
        externalMeta = CdzExternalMeta(
            provider = if (meshTaskId != null) "mesh" else "local",
            meshTaskId = meshTaskId,
            meshGroupNum = meshGroupNum,
            meshOrder = meshOrder,
            rawAnswerType = meshAnswerType.ifBlank { rawTypeName },
            officialUrl = externalUrl.orEmpty()
        )
    )
}

fun CdzQuestion.toLegacyQuestion(): DigitalQuestion = DigitalQuestion(
    id = id,
    index = index,
    type = when (category) {
        CdzQuestionCategory.INFORMATIONAL -> when {
            contents.any { it is CdzContent.Table } && contents.none { it is CdzContent.Image } -> DigitalQuestionType.TABLE_CONTENT
            contents.any { it is CdzContent.Image } -> DigitalQuestionType.IMAGE_CONTENT
            else -> DigitalQuestionType.INTERACTIVE_MATERIAL
        }
        else -> category.toLegacyQuestionType()
    },
    prompt = prompt,
    promptSpans = promptSpans,
    blocks = contents.flatMap { it.flattenLegacyBlocks() },
    options = options,
    matchingPairs = matchingPairs,
    matchingSources = matchingSources,
    matchingTargets = matchingTargets,
    orderingItems = orderingItems,
    orderGroups = orderGroups,
    groupHeaders = groupHeaders,
    tableSchema = tableSchema,
    gridSchema = gridSchema,
    blankTemplate = blankTemplate,
    blankSlots = blankSlots,
    blankTemplateReplacesPrompt = blankTemplateReplacesPrompt,
    expectedHint = expectedHint,
    referenceAnswer = referenceAnswer,
    numericTolerance = numericTolerance,
    externalUrl = externalMeta.officialUrl.ifBlank { externalMeta.resolvedLaunchUrl }.ifBlank { null },
    rawTypeName = externalMeta.rawAnswerType,
    meshTaskId = externalMeta.meshTaskId,
    meshGroupNum = externalMeta.meshGroupNum,
    meshOrder = externalMeta.meshOrder,
    meshAnswerType = externalMeta.rawAnswerType,
    serverSavedAnswer = serverSavedAnswer
)

fun DigitalAssignment.toCdzAssignment(): CdzAssignment {
    val kind = CdzNormalizer.classifyMaterialKind(
        statusText = officialStatusText,
        url = resolvedLaunchUrl.ifBlank { officialUrl },
        challengeId = challengeId,
        isFizikonExternal = isFizikonExternal,
        sourceKind = sourceKind
    )
    val unsupported = questions
        .filter { it.type == DigitalQuestionType.UNSUPPORTED && (it.rawTypeName.isNotBlank() || it.meshAnswerType.isNotBlank()) }
        .mapTo(linkedSetOf()) { it.rawTypeName.ifBlank { it.meshAnswerType } }
    return CdzAssignment(
        id = id,
        homeworkId = homeworkId,
        materialExternalId = materialExternalId,
        subjectId = subjectId,
        subjectName = subjectName,
        title = title,
        description = description,
        dueEpochDay = dueEpochDay,
        materialKind = kind,
        sourceKind = sourceKind,
        isGraded = isGraded,
        officialStatusText = officialStatusText,
        officialCompleted = officialCompleted,
        attemptId = attemptId,
        attemptCount = attemptCount,
        allowedTries = allowedTries,
        lastAttemptId = lastAttemptId,
        declaredQuestionCount = declaredQuestionCount,
        declaredResultPercent = declaredResultPercent,
        questions = questions.map { it.toCdzQuestion() },
        officialResult = officialAttempt?.let {
            CdzResult(
                assignmentId = id,
                isOfficial = true,
                summary = it,
                scoreText = it.scoreText,
                completedAt = it.completedAt
            )
        },
        attemptHistory = attemptHistory,
        unsupportedRawTypes = unsupported,
        providerNote = providerNote,
        externalMeta = CdzExternalMeta(
            provider = if (sourceKind == DigitalSourceKind.DEMO_PRACTICE) "demo" else "mesh",
            challengeId = challengeId,
            materialUuid = materialUuid,
            homeworkEntryId = homeworkEntryId,
            homeworkEntryStudentId = homeworkEntryStudentId,
            officialUrl = officialUrl,
            resolvedLaunchUrl = resolvedLaunchUrl,
            requiresEomAuth = requiresEomAuth,
            isFizikonExternal = isFizikonExternal
        )
    )
}

fun DigitalAssignmentSession.toCdzSessionState(): CdzSessionState = CdzSessionState(
    assignmentId = assignmentId,
    ownerKey = ownerKey,
    attemptId = meshAttemptId,
    sessionEpoch = sessionEpoch,
    progress = CdzProgress(
        assignmentId = assignmentId,
        currentQuestionIndex = progress.currentQuestionIndex,
        answers = progress.answers,
        syncedQuestionIds = serverSyncedQuestionIds,
        checkedFeedback = progress.checkedFeedback,
        mode = progress.mode,
        localCompleted = progress.localCompleted,
        updatedAtEpochMs = progress.updatedAtEpochMs
    ),
    active = sessionActive,
    minimized = isMinimized
)
