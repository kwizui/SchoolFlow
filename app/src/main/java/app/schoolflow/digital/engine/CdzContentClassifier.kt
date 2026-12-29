package app.schoolflow.digital.engine

import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.RequestGateResult
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalContentBlock
import app.schoolflow.digital.DigitalEducationFlags
import app.schoolflow.digital.DigitalMaterialLoadState
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionAvailability
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.MeshCdzApiClient
import app.schoolflow.digital.MeshCdzAuthRequiredException
import app.schoolflow.digital.MeshCdzNetworkException
import app.schoolflow.digital.MeshCdzParseException
import app.schoolflow.digital.MeshCdzServiceUnavailableException
import app.schoolflow.digital.MeshCdzUnsupportedExternalException
import app.schoolflow.digital.isSupportedInteractive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Serializable
enum class CdzClassificationErrorKind {
    NETWORK,
    AUTH_EXPIRED,
    RATE_LIMITED,
    PARSE_ERROR,
    SERVICE_UNAVAILABLE,
    UNEXPECTED
}

/**
 * Single typed classification result shared across Homework, Lesson, TaskDetailSheet, and
 * Universal CDZ Engine screens.
 *
 * Core invariants:
 * - Only [Interactive] and [Mixed] (with verified interactive questions > 0) unlock «Пройти ЦДЗ».
 * - [ViewOnly] NEVER shows «Пройти ЦДЗ», mode selection, or passage progress.
 * - [Loading], [Unsupported], and [Error] are NEVER disguised as [ViewOnly] or empty tasks.
 */
@Serializable
sealed interface CdzContentClassification {
    val contentFingerprint: String get() = ""
    val canLaunchCdz: Boolean get() = false
    val hasViewableContent: Boolean get() = false

    @Serializable
    @SerialName("interactive")
    data class Interactive(
        val questionCount: Int,
        val parsedQuestions: List<CdzQuestion> = emptyList(),
        val challengeId: String = "",
        val sourceUrl: String = "",
        override val contentFingerprint: String = ""
    ) : CdzContentClassification {
        override val canLaunchCdz: Boolean get() = questionCount > 0
        override val hasViewableContent: Boolean get() = false
    }

    @Serializable
    @SerialName("view_only")
    data class ViewOnly(
        val reason: String = "Учебный материал для просмотра — интерактивные вопросы отсутствуют.",
        val materialKind: CdzMaterialKind = CdzMaterialKind.INFORMATIONAL_MATERIAL,
        val contentUrl: String = "",
        val hasVideo: Boolean = false,
        val hasPresentation: Boolean = false,
        val hasDocument: Boolean = false,
        val hasImage: Boolean = false,
        override val contentFingerprint: String = ""
    ) : CdzContentClassification {
        override val canLaunchCdz: Boolean get() = false
        override val hasViewableContent: Boolean get() = true
    }

    @Serializable
    @SerialName("mixed")
    data class Mixed(
        val questionCount: Int,
        val theoryBlocks: List<CdzContent> = emptyList(),
        val parsedQuestions: List<CdzQuestion> = emptyList(),
        val challengeId: String = "",
        val sourceUrl: String = "",
        val contentUrl: String = "",
        override val contentFingerprint: String = ""
    ) : CdzContentClassification {
        override val canLaunchCdz: Boolean get() = questionCount > 0
        override val hasViewableContent: Boolean get() = true
    }

    @Serializable
    @SerialName("loading")
    data class Loading(
        val stage: String = "Проверяем содержимое…",
        override val contentFingerprint: String = ""
    ) : CdzContentClassification

    @Serializable
    @SerialName("unsupported")
    data class Unsupported(
        val reason: String = "Формат материала пока не поддерживается нативно.",
        val externalUrl: String = "",
        val rawType: String = "",
        override val contentFingerprint: String = ""
    ) : CdzContentClassification {
        override val hasViewableContent: Boolean get() = externalUrl.isNotBlank()
    }

    @Serializable
    @SerialName("error")
    data class Error(
        val kind: CdzClassificationErrorKind,
        val message: String,
        val retryable: Boolean,
        override val contentFingerprint: String = ""
    ) : CdzContentClassification
}

/**
 * Helper projections so existing Homework / Detail / Lesson views remain driven by the single
 * [CdzContentClassification] contract without scattered Compose-level heuristics.
 */
fun CdzContentClassification.toQuestionAvailability(): DigitalQuestionAvailability = when (this) {
    is CdzContentClassification.Interactive ->
        if (questionCount > 0) DigitalQuestionAvailability.QUESTIONS_PRESENT else DigitalQuestionAvailability.QUESTIONS_ABSENT
    is CdzContentClassification.Mixed ->
        if (questionCount > 0) DigitalQuestionAvailability.QUESTIONS_PRESENT else DigitalQuestionAvailability.QUESTIONS_ABSENT
    is CdzContentClassification.ViewOnly -> DigitalQuestionAvailability.QUESTIONS_ABSENT
    is CdzContentClassification.Loading -> DigitalQuestionAvailability.LOADING
    is CdzContentClassification.Unsupported -> DigitalQuestionAvailability.UNSUPPORTED_FORMAT
    is CdzContentClassification.Error -> DigitalQuestionAvailability.LOAD_ERROR
}

fun CdzContentClassification.toAvailabilityState(): DigitalAvailabilityState = when (this) {
    is CdzContentClassification.Interactive ->
        if (questionCount > 0) DigitalAvailabilityState.CONFIRMED else DigitalAvailabilityState.EMPTY
    is CdzContentClassification.Mixed ->
        if (questionCount > 0) DigitalAvailabilityState.CONFIRMED else DigitalAvailabilityState.EMPTY
    is CdzContentClassification.ViewOnly -> DigitalAvailabilityState.UNSUPPORTED
    is CdzContentClassification.Loading -> DigitalAvailabilityState.LOADING
    is CdzContentClassification.Unsupported ->
        if (rawType in setOf("challenge_ref", "test_spec_ref")) DigitalAvailabilityState.UNVERIFIED
        else DigitalAvailabilityState.UNSUPPORTED
    is CdzContentClassification.Error -> DigitalAvailabilityState.TRANSIENT_ERROR
}

fun CdzContentClassification.toLoadState(): DigitalMaterialLoadState = when (this) {
    is CdzContentClassification.Interactive,
    is CdzContentClassification.Mixed -> DigitalMaterialLoadState.READY
    is CdzContentClassification.ViewOnly -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
    is CdzContentClassification.Loading -> DigitalMaterialLoadState.LOADING
    is CdzContentClassification.Unsupported -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
    is CdzContentClassification.Error -> when (kind) {
        CdzClassificationErrorKind.NETWORK -> DigitalMaterialLoadState.NETWORK_ERROR
        CdzClassificationErrorKind.AUTH_EXPIRED -> DigitalMaterialLoadState.AUTH_ERROR
        CdzClassificationErrorKind.PARSE_ERROR -> DigitalMaterialLoadState.PARSE_ERROR
        CdzClassificationErrorKind.RATE_LIMITED,
        CdzClassificationErrorKind.SERVICE_UNAVAILABLE,
        CdzClassificationErrorKind.UNEXPECTED -> DigitalMaterialLoadState.SERVICE_UNAVAILABLE
    }
}

/**
 * Centralized content-driven classifier for Universal CDZ Engine.
 *
 * Inspects actual structured payloads (questions, nested elements, challenge groups, theory/media
 * blocks) rather than relying on links, IDs, or hardcoded title exclusions.
 */
object CdzContentClassifier {

    private val strictJson = Json { ignoreUnknownKeys = true }
    private val maxWalkDepth = 8

    private fun normalizeTypeToken(raw: String): String =
        raw.trim().lowercase(Locale.ROOT).replace("_", "").replace("-", "").replace(" ", "")

    private val viewOnlyCmsTypes = setOf(
        "lessonmaterial", "material", "presentation", "slides", "slideshow",
        "video", "audio", "document", "pdf", "doc", "docx", "pptx", "ppt",
        "image", "photo", "picture", "textbook", "book", "article", "theory",
        "lecture", "summary", "conspect", "handbook", "infographic", "script",
        "lessontemplate", "atomicobject", "scenario", "htmlmaterial", "link"
    )

    private val interactiveCmsTypes = setOf(
        "testspecification", "homeworktest", "digitalhomework", "digitaltask",
        "interactivetest", "quiz", "exam", "challenge", "cdz", "test", "exercise",
        "trainer", "simulator"
    )

    private val videoExtensions = setOf(".mp4", ".webm", ".mkv", ".mov", ".m3u8", ".avi")
    private val presentationExtensions = setOf(".ppt", ".pptx", ".key", ".odp")
    private val documentExtensions = setOf(".pdf", ".doc", ".docx", ".txt", ".rtf", ".odt", ".xls", ".xlsx")
    private val imageExtensions = setOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".bmp")

    private val questionCountRegex = Regex("""(\d+)\s*(?:задан(?:ий|ия|ие)|вопрос(?:ов|а)?)""", RegexOption.IGNORE_CASE)
    private val explicitZeroRegex = Regex("""(?<!\d)0\s*(?:задан(?:ий|ия|ие)|вопрос(?:ов|а)?)""", RegexOption.IGNORE_CASE)

    /** Deterministic fingerprint of material metadata so cached classifications auto-invalidate on changes. */
    fun fingerprint(material: StudyMaterialEntity): String {
        val raw = listOf(
            "cls-v5",
            material.externalId.trim(),
            material.materialType.trim(),
            material.url.trim(),
            material.status.trim(),
            material.title.trim()
        ).joinToString("|")
        return CdzDiagnostics.hashTag(raw)
    }

    /** Canonical deduplication key across Homework and Lesson screens so identical materials share one result. */
    fun canonicalKey(material: StudyMaterialEntity): String {
        val url = material.url.trim()
        if (url.isNotBlank()) {
            val derived = MeshCdzApiClient.derivePageUrl(url) ?: url
            MeshCdzApiClient.challengeOf(derived)?.let { return "challenge:$it" }
            val uuid = MeshCdzApiClient.extractMaterialUuidFromUrl(derived)
            if (!uuid.isNullOrBlank()) return "cms:${uuid.lowercase(Locale.ROOT)}"
            val clean = derived.substringBefore('?').substringBefore('#').trimEnd('/').lowercase(Locale.ROOT)
            if (clean.isNotBlank()) return "url:$clean"
        }
        val extUuid = MeshCdzApiClient.extractMaterialUuidFromExternalId(material.externalId)
        if (!extUuid.isNullOrBlank()) return "cms:${extUuid.lowercase(Locale.ROOT)}"
        return if (material.externalId.isNotBlank()) "ext:${material.externalId}" else "mat:${material.id}"
    }

    /** Parses raw JSON text strictly, returning [CdzContentClassification.Error] on malformed input. */
    fun classifyRawJson(
        rawJson: String,
        sourceUrl: String = "",
        fallbackStatus: String = "",
        contentFingerprint: String = ""
    ): CdzContentClassification {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return CdzContentClassification.Error(
                kind = CdzClassificationErrorKind.PARSE_ERROR,
                message = "Получен пустой ответ от сервера МЭШ.",
                retryable = false,
                contentFingerprint = contentFingerprint
            )
        }
        val parsedObj = try {
            strictJson.parseToJsonElement(trimmed).jsonObject
        } catch (err: Exception) {
            return CdzContentClassification.Error(
                kind = CdzClassificationErrorKind.PARSE_ERROR,
                message = "Не удалось разобрать структуру материала.",
                retryable = false,
                contentFingerprint = contentFingerprint
            )
        }
        return classifyJsonPayload(
            json = parsedObj,
            sourceUrl = sourceUrl,
            fallbackStatus = fallbackStatus,
            contentFingerprint = contentFingerprint
        )
    }

    /**
     * Deeply inspects a structured JSON payload (CMS v5 material metadata, attempt payload, or
     * challenge info) and decides type strictly from actual content elements.
     */
    fun classifyJsonPayload(
        json: JsonObject,
        sourceUrl: String = "",
        fallbackStatus: String = "",
        contentFingerprint: String = "",
        parser: CdzParser = CdzParser.default,
        registry: CdzTypeRegistry = CdzTypeRegistry.default
    ): CdzContentClassification {
        // 1. Native attempt payload (`challenge_test_groups`): parse real questions directly.
        if (json.containsKey("challenge_test_groups")) {
            return when (val parsed = parser.parseAttempt(json, fallbackLaunchUrl = sourceUrl)) {
                is CdzParseResult.Success -> classifyParsedQuestions(
                    questions = parsed.questions,
                    sourceUrl = sourceUrl,
                    challengeId = MeshCdzApiClient.challengeOf(sourceUrl).orEmpty(),
                    extraTheoryBlocks = emptyList(),
                    contentFingerprint = contentFingerprint,
                    registry = registry
                )
                is CdzParseResult.Empty -> CdzContentClassification.ViewOnly(
                    reason = "Интерактивные вопросы отсутствуют.",
                    contentUrl = sourceUrl,
                    contentFingerprint = contentFingerprint
                )
                is CdzParseResult.Failure -> CdzContentClassification.Error(
                    kind = CdzClassificationErrorKind.PARSE_ERROR,
                    message = parsed.error.userMessage,
                    retryable = false,
                    contentFingerprint = contentFingerprint
                )
            }
        }

        // 2. Recursive structural inspection of nested items, theory blocks, media, and exercises.
        val scan = StructuralScan()
        walkElement(json, depth = 0, scan = scan, parser = parser, registry = registry)

        val challengeId = json.strField("challenge_id")
            .takeIf { it.isNotBlank() && it.all(Char::isDigit) }
            ?: MeshCdzApiClient.challengeOf(sourceUrl).orEmpty()
        val reportedCount = listOf(
            "task_total_count", "tasks_count", "task_count",
            "questions_count", "question_count", "amount_tasks",
            "total_tasks", "total_questions"
        )
            .firstNotNullOfOrNull { k -> (json[k] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 } }
        val resolvedUrl = scan.candidateUrls.firstOrNull { MeshCdzApiClient.isFizikonUrl(it) }
            ?: sourceUrl.takeIf { MeshCdzApiClient.isFizikonUrl(it) }
            ?: scan.candidateUrls.firstOrNull()
            ?: sourceUrl

        if (resolvedUrl.isNotBlank() && MeshCdzApiClient.isFizikonUrl(resolvedUrl) && scan.interactiveQuestions.isEmpty()) {
            return CdzContentClassification.Unsupported(
                reason = "Внешний интерактивный модуль «Облако знаний» (Fizikon) не поддерживается нативно.",
                externalUrl = resolvedUrl,
                rawType = "fizikon",
                contentFingerprint = contentFingerprint
            )
        }

        val rawType = json.strField("type").lowercase(Locale.ROOT)
        val rawTypeNormalized = normalizeTypeToken(rawType)
        val rawTypeName = json.strField("type_name").lowercase(Locale.ROOT)
        if (rawTypeNormalized.contains("fizikon") && scan.interactiveQuestions.isEmpty()) {
            return CdzContentClassification.Unsupported(
                reason = "Внешний интерактивный модуль «Облако знаний» (Fizikon) не поддерживается нативно.",
                externalUrl = resolvedUrl,
                rawType = "fizikon",
                contentFingerprint = contentFingerprint
            )
        }
        val customMeta = json["custom_meta"] as? JsonObject
        val specId = (customMeta?.strField("test_specification_id").orEmpty())
            .ifBlank { json.strField("test_specification_id") }
            .takeIf { it.isNotBlank() && it.all(Char::isDigit) }
            .orEmpty()

        val interactiveCount = scan.interactiveQuestions.size.takeIf { it > 0 }
            ?: scan.embeddedQuestionCount.takeIf { it > 0 }
            ?: reportedCount?.takeIf { it > 0 }
            ?: 0

        val hasTheory = scan.theoryBlocks.isNotEmpty() || scan.hasVideo || scan.hasPresentation || scan.hasDocument || scan.hasImage

        if (interactiveCount > 0) {
            return if (hasTheory) {
                CdzContentClassification.Mixed(
                    questionCount = interactiveCount,
                    theoryBlocks = scan.theoryBlocks.distinct(),
                    parsedQuestions = scan.interactiveQuestions,
                    challengeId = challengeId,
                    sourceUrl = sourceUrl.ifBlank { resolvedUrl },
                    contentUrl = resolvedUrl,
                    contentFingerprint = contentFingerprint
                )
            } else {
                CdzContentClassification.Interactive(
                    questionCount = interactiveCount,
                    parsedQuestions = scan.interactiveQuestions,
                    challengeId = challengeId,
                    sourceUrl = sourceUrl.ifBlank { resolvedUrl },
                    contentFingerprint = contentFingerprint
                )
            }
        }

        // Explicitly reported 0 interactive tasks on challenge info.
        if (reportedCount == 0) {
            return CdzContentClassification.ViewOnly(
                reason = "Интерактивные вопросы в материале отсутствуют.",
                contentUrl = resolvedUrl,
                hasVideo = scan.hasVideo,
                hasPresentation = scan.hasPresentation,
                hasDocument = scan.hasDocument,
                hasImage = scan.hasImage,
                contentFingerprint = contentFingerprint
            )
        }

        // Unresolved challenge/spec reference without inline questions yet: DO NOT guess ViewOnly!
        if (challengeId.isNotBlank() || specId.isNotBlank()) {
            return CdzContentClassification.Unsupported(
                reason = "Интерактивные вопросы ещё не загружены или требуют проверки попытки.",
                externalUrl = resolvedUrl,
                rawType = if (challengeId.isNotBlank()) "challenge_ref" else "test_spec_ref",
                contentFingerprint = contentFingerprint
            )
        }

        // Unsupported interactive questions present without any supported interactive handler.
        if (scan.unsupportedQuestionCount > 0) {
            return CdzContentClassification.Unsupported(
                reason = "Обнаружены задания, формат которых пока не поддерживается нативно.",
                externalUrl = resolvedUrl,
                rawType = scan.unsupportedRawTypes.joinToString(","),
                contentFingerprint = contentFingerprint
            )
        }

        val explicitViewType = rawTypeNormalized in viewOnlyCmsTypes ||
            rawTypeName.contains("материал") ||
            rawTypeName.contains("презентац") ||
            rawTypeName.contains("видео") ||
            rawTypeName.contains("аудио") ||
            rawTypeName.contains("документ") ||
            rawTypeName.contains("учебник") ||
            rawTypeName.contains("конспект") ||
            rawTypeName.contains("теория") ||
            rawTypeName.contains("сценарий") ||
            rawTypeName.contains("изображен") ||
            rawTypeName.contains("инфограф")

        val explicitInteractiveType = rawTypeNormalized in interactiveCmsTypes ||
            rawTypeNormalized.contains("test") ||
            rawTypeName.contains("тест") ||
            rawTypeName.contains("цдз") ||
            rawTypeName.contains("тренажер") ||
            rawTypeName.contains("тренажёр")

        if (explicitInteractiveType && !hasTheory) {
            return CdzContentClassification.Unsupported(
                reason = "Не удалось извлечь интерактивные вопросы из этого формата материала.",
                externalUrl = resolvedUrl,
                rawType = rawType.ifBlank { rawTypeName },
                contentFingerprint = contentFingerprint
            )
        }

        if (explicitViewType || hasTheory) {
            return CdzContentClassification.ViewOnly(
                reason = buildViewOnlyReason(scan, rawTypeName),
                materialKind = CdzMaterialKind.INFORMATIONAL_MATERIAL,
                contentUrl = resolvedUrl,
                hasVideo = scan.hasVideo,
                hasPresentation = scan.hasPresentation,
                hasDocument = scan.hasDocument,
                hasImage = scan.hasImage,
                contentFingerprint = contentFingerprint
            )
        }

        // Unknown structure without confirmed questions or confirmed media/theory.
        return CdzContentClassification.Unsupported(
            reason = "Неизвестный формат материала — требуется просмотр в официальном ресурсе.",
            externalUrl = resolvedUrl,
            rawType = rawType.ifBlank { fallbackStatus },
            contentFingerprint = contentFingerprint
        )
    }

    /** Classifies already-parsed [CdzQuestion] items (e.g., from attempt load or demo fixtures). */
    fun classifyParsedQuestions(
        questions: List<CdzQuestion>,
        sourceUrl: String = "",
        challengeId: String = "",
        extraTheoryBlocks: List<CdzContent> = emptyList(),
        contentFingerprint: String = "",
        registry: CdzTypeRegistry = CdzTypeRegistry.default
    ): CdzContentClassification {
        if (questions.isEmpty()) {
            return CdzContentClassification.ViewOnly(
                reason = "Интерактивные вопросы отсутствуют.",
                contentUrl = sourceUrl,
                contentFingerprint = contentFingerprint
            )
        }
        val interactive = questions.filter { q ->
            q.category != CdzQuestionCategory.INFORMATIONAL &&
                q.category != CdzQuestionCategory.UNKNOWN &&
                registry.isSupportedInteractive(q.toLegacyQuestion())
        }
        val infoBlocks = buildList {
            addAll(extraTheoryBlocks)
            questions.filter { it.category == CdzQuestionCategory.INFORMATIONAL }.forEach { q ->
                if (q.prompt.isNotBlank()) add(CdzContent.Text(q.prompt, q.promptSpans))
                addAll(q.contents)
            }
        }
        val hasEmbeddedMedia = questions.any { q ->
            q.category == CdzQuestionCategory.INFORMATIONAL ||
                q.contents.any { it is CdzContent.Video || it is CdzContent.Audio || it is CdzContent.Link }
        }
        return when {
            interactive.isNotEmpty() && (infoBlocks.isNotEmpty() || hasEmbeddedMedia) ->
                CdzContentClassification.Mixed(
                    questionCount = interactive.size,
                    theoryBlocks = infoBlocks,
                    parsedQuestions = questions,
                    challengeId = challengeId,
                    sourceUrl = sourceUrl,
                    contentUrl = sourceUrl,
                    contentFingerprint = contentFingerprint
                )
            interactive.isNotEmpty() ->
                CdzContentClassification.Interactive(
                    questionCount = interactive.size,
                    parsedQuestions = questions,
                    challengeId = challengeId,
                    sourceUrl = sourceUrl,
                    contentFingerprint = contentFingerprint
                )
            infoBlocks.isNotEmpty() ->
                CdzContentClassification.ViewOnly(
                    reason = "Материал содержит только теорию или информационные блоки.",
                    contentUrl = sourceUrl,
                    hasVideo = infoBlocks.any { it is CdzContent.Video },
                    hasImage = infoBlocks.any { it is CdzContent.Image },
                    contentFingerprint = contentFingerprint
                )
            else -> {
                val unknownRaw = questions
                    .mapNotNull { it.externalMeta.rawAnswerType.takeIf(String::isNotBlank) }
                    .distinct()
                    .joinToString(",")
                CdzContentClassification.Unsupported(
                    reason = "Формат вопросов пока не поддерживается нативно.",
                    externalUrl = sourceUrl,
                    rawType = unknownRaw,
                    contentFingerprint = contentFingerprint
                )
            }
        }
    }

    /**
     * Classifies a [StudyMaterialEntity] locally using cached session data and strict structural
     * hints without making network requests.
     *
     * Note: Unverified CMS/challenge links return [CdzContentClassification.Loading] (never guessing
     * [Interactive] or [ViewOnly] from link/status alone!) until remote content inspection completes.
     */
    fun classifyLocal(
        material: StudyMaterialEntity,
        session: DigitalAssignmentSession? = null,
        demoQuestions: List<DigitalQuestion> = emptyList(),
        cachedRemote: CdzContentClassification? = null
    ): CdzContentClassification {
        val fp = fingerprint(material)
        val url = material.url.trim()
        val type = StudyMaterialType.entries.firstOrNull { it.name == material.materialType }

        // 1. Reuse matching cached remote classification (no redundant network work!).
        if (cachedRemote != null &&
            cachedRemote !is CdzContentClassification.Loading &&
            (cachedRemote.contentFingerprint.isBlank() || cachedRemote.contentFingerprint == fp)
        ) {
            return cachedRemote
        }
        val sessionCached = session?.cachedClassification
        if (sessionCached != null &&
            sessionCached !is CdzContentClassification.Loading &&
            session.cachedClassificationFingerprint == fp
        ) {
            return sessionCached
        }

        // 2. Demo practice fixtures: inspect actual demo questions!
        if (material.externalId.startsWith("mock-mat-cdz-")) {
            return classifyParsedQuestions(
                questions = demoQuestions.map { it.toCdzQuestion() },
                sourceUrl = url,
                contentFingerprint = fp
            )
        }

        // 3. Explicit non-interactive attachment / document / video / textbook / plain link
        // (unless the URL itself is a resolvable МЭШ CMS/challenge/Fizikon link whose content must be checked!).
        val isResolvableOrExternal = MeshCdzApiClient.isResolvableNativeUrl(url) || MeshCdzApiClient.isFizikonUrl(url)
        if (type == StudyMaterialType.ATTACHMENT ||
            (!isResolvableOrExternal && (
                type == StudyMaterialType.VIDEO ||
                    type == StudyMaterialType.DOCUMENT ||
                    type == StudyMaterialType.TEXTBOOK ||
                    type == StudyMaterialType.LINK
                ))
        ) {
            val lowerUrl = url.lowercase(Locale.ROOT)
            val lowerTitle = material.title.lowercase(Locale.ROOT)
            val isVideo = type == StudyMaterialType.VIDEO || videoExtensions.any { lowerUrl.endsWith(it) || lowerTitle.endsWith(it) }
            val isPresentation = presentationExtensions.any { lowerUrl.endsWith(it) || lowerTitle.endsWith(it) }
            val isDoc = type == StudyMaterialType.DOCUMENT || type == StudyMaterialType.TEXTBOOK ||
                documentExtensions.any { lowerUrl.endsWith(it) || lowerTitle.endsWith(it) }
            val isImg = imageExtensions.any { lowerUrl.endsWith(it) || lowerTitle.endsWith(it) }
            return CdzContentClassification.ViewOnly(
                reason = when {
                    isVideo -> "Видеоматериал для просмотра."
                    isPresentation -> "Презентация для просмотра."
                    isDoc -> "Документ для чтения."
                    isImg -> "Изображение для просмотра."
                    else -> "Учебный материал для просмотра."
                },
                materialKind = if (type == StudyMaterialType.ATTACHMENT) CdzMaterialKind.ATTACHMENT else CdzMaterialKind.INFORMATIONAL_MATERIAL,
                contentUrl = url,
                hasVideo = isVideo,
                hasPresentation = isPresentation,
                hasDocument = isDoc,
                hasImage = isImg,
                contentFingerprint = fp
            )
        }

        // 4. External Fizikon («Облако знаний»).
        if (url.isNotBlank() && MeshCdzApiClient.isFizikonUrl(url)) {
            return CdzContentClassification.Unsupported(
                reason = "Внешний интерактивный модуль «Облако знаний» (Fizikon) не поддерживается нативно.",
                externalUrl = url,
                rawType = "fizikon",
                contentFingerprint = fp
            )
        }

        // 5. Existing cached parsed questions inside the session: classify from actual questions!
        val cachedQuestions = session?.cachedAssignment?.questions.orEmpty()
        if (cachedQuestions.isNotEmpty()) {
            return classifyParsedQuestions(
                questions = cachedQuestions.map { it.toCdzQuestion() },
                sourceUrl = session?.cachedAssignment?.resolvedLaunchUrl.orEmpty().ifBlank { url },
                challengeId = session?.cachedAssignment?.challengeId.orEmpty(),
                contentFingerprint = fp
            )
        }

        // 6. Explicit zero questions reported in server status text.
        if (explicitZeroRegex.containsMatchIn(material.status)) {
            return CdzContentClassification.ViewOnly(
                reason = "Интерактивные вопросы в материале отсутствуют.",
                contentUrl = url,
                contentFingerprint = fp
            )
        }

        // 7. Confirmed informational study material (status="Изучить" on CMS without challenge ID).
        val derivedUrl = MeshCdzApiClient.derivePageUrl(url) ?: url
        val challengeId = MeshCdzApiClient.challengeOf(derivedUrl).orEmpty()
        val statusLower = material.status.trim().lowercase(Locale.ROOT)
        val hasLearnStatus = statusLower == "изучить" || statusLower.contains("mode:learn") || statusLower == "learn"
        val hasRemoteInspectionTarget = DigitalEducationFlags.LIVE_MESH_CDZ_ENABLED &&
            (MeshCdzApiClient.isResolvableNativeUrl(url) ||
                MeshCdzApiClient.extractMaterialUuidFromUrl(url) != null ||
                MeshCdzApiClient.extractMaterialUuidFromExternalId(material.externalId) != null)

        if (hasLearnStatus && challengeId.isBlank() && !hasRemoteInspectionTarget) {
            return CdzContentClassification.ViewOnly(
                reason = "Учебный материал для изучения — интерактивный тест отсутствует.",
                materialKind = CdzMaterialKind.INFORMATIONAL_MATERIAL,
                contentUrl = url,
                contentFingerprint = fp
            )
        }

        // 8. Previous session availability states (without overwriting transient errors).
        if (session?.lastAvailabilityState == DigitalAvailabilityState.TRANSIENT_ERROR) {
            return CdzContentClassification.Error(
                kind = CdzClassificationErrorKind.NETWORK,
                message = "Не удалось проверить содержимое материала.",
                retryable = true,
                contentFingerprint = fp
            )
        }

        // 9. Explicit question count reported by МЭШ on a resolvable challenge URL (no guess on bare link!).
        val declaredCount = questionCountRegex.find(material.status)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..200 }
        if (declaredCount != null && challengeId.isNotBlank() && !hasLearnStatus) {
            return CdzContentClassification.Interactive(
                questionCount = declaredCount,
                challengeId = challengeId,
                sourceUrl = derivedUrl,
                contentFingerprint = fp
            )
        }

        // 10. If material is resolvable remotely, remain in Loading until actual content is inspected.
        if (hasRemoteInspectionTarget) {
            return CdzContentClassification.Loading(
                stage = if (hasLearnStatus) "Проверяем материал…" else "Проверяем содержимое…",
                contentFingerprint = fp
            )
        }

        // 11. Fallback for non-resolvable generic entries.
        return if (hasLearnStatus) {
            CdzContentClassification.ViewOnly(
                reason = "Учебный материал для изучения — интерактивный тест отсутствует.",
                materialKind = CdzMaterialKind.INFORMATIONAL_MATERIAL,
                contentUrl = url,
                contentFingerprint = fp
            )
        } else {
            CdzContentClassification.Unsupported(
                reason = "Не удалось подтвердить наличие интерактивных вопросов.",
                externalUrl = url,
                rawType = material.materialType,
                contentFingerprint = fp
            )
        }
    }

    /** Maps exceptions strictly without turning auth/network/rate-limit/parse faults into [ViewOnly]. */
    fun classifyError(err: Throwable, contentFingerprint: String = ""): CdzContentClassification.Error = when (err) {
        is MeshCdzAuthRequiredException -> CdzContentClassification.Error(
            kind = CdzClassificationErrorKind.AUTH_EXPIRED,
            message = err.message ?: "Сессия МЭШ истекла или доступ ограничен.",
            retryable = false,
            contentFingerprint = contentFingerprint
        )
        is MeshCdzParseException -> CdzContentClassification.Error(
            kind = CdzClassificationErrorKind.PARSE_ERROR,
            message = err.message ?: "Не удалось разобрать структуру материала.",
            retryable = false,
            contentFingerprint = contentFingerprint
        )
        is MeshCdzServiceUnavailableException -> CdzContentClassification.Error(
            kind = if (err.httpCode == 429) CdzClassificationErrorKind.RATE_LIMITED else CdzClassificationErrorKind.SERVICE_UNAVAILABLE,
            message = err.message ?: "Сервис МЭШ временно недоступен.",
            retryable = err.httpCode in 500..599,
            contentFingerprint = contentFingerprint
        )
        is MeshCdzNetworkException, is IOException -> CdzContentClassification.Error(
            kind = CdzClassificationErrorKind.NETWORK,
            message = err.message ?: "Ошибка сети при проверке материала.",
            retryable = true,
            contentFingerprint = contentFingerprint
        )
        else -> CdzContentClassification.Error(
            kind = CdzClassificationErrorKind.UNEXPECTED,
            message = err.message ?: "Не удалось проверить материал.",
            retryable = false,
            contentFingerprint = contentFingerprint
        )
    }

    private class StructuralScan {
        val interactiveQuestions = mutableListOf<CdzQuestion>()
        var embeddedQuestionCount = 0
        var unsupportedQuestionCount = 0
        val unsupportedRawTypes = linkedSetOf<String>()
        val theoryBlocks = mutableListOf<CdzContent>()
        val candidateUrls = linkedSetOf<String>()
        var hasVideo = false
        var hasPresentation = false
        var hasDocument = false
        var hasImage = false
    }

    private fun walkElement(
        element: JsonElement,
        depth: Int,
        scan: StructuralScan,
        parser: CdzParser,
        registry: CdzTypeRegistry
    ) {
        if (depth > maxWalkDepth) return
        when (element) {
            is JsonArray -> element.forEach { walkElement(it, depth + 1, scan, parser, registry) }
            is JsonObject -> {
                if (element.containsKey("challenge_test_groups")) {
                    val res = parser.parseAttempt(element)
                    if (res is CdzParseResult.Success) {
                        res.questions.forEach { q ->
                            when {
                                q.category == CdzQuestionCategory.INFORMATIONAL -> {
                                    if (q.prompt.isNotBlank()) scan.theoryBlocks += CdzContent.Text(q.prompt, q.promptSpans)
                                    scan.theoryBlocks += q.contents
                                }
                                q.category == CdzQuestionCategory.UNKNOWN -> {
                                    scan.unsupportedQuestionCount++
                                    q.externalMeta.rawAnswerType.takeIf(String::isNotBlank)?.let(scan.unsupportedRawTypes::add)
                                }
                                q.isInteractive -> scan.interactiveQuestions += q
                                else -> scan.unsupportedQuestionCount++
                            }
                        }
                    }
                    return
                }

                // Detect individual structured question objects (`answer` + `question_elements` / `answer.type`).
                val answerObj = element["answer"] as? JsonObject
                val rawAnswerType = answerObj?.strField("answer.type")?.ifBlank { answerObj.strField("type") }.orEmpty()
                    .ifBlank { element.strField("answer_type") }
                if (rawAnswerType.startsWith("answer/") || element.containsKey("question_elements")) {
                    val mapped = registry.mapCategory(rawAnswerType)
                    if (mapped != CdzQuestionCategory.UNKNOWN && mapped != CdzQuestionCategory.INFORMATIONAL) {
                        scan.embeddedQuestionCount++
                    } else if (rawAnswerType.isNotBlank()) {
                        scan.unsupportedQuestionCount++
                        scan.unsupportedRawTypes += rawAnswerType
                    }
                }

                // Detect URLs and media extensions.
                listOf("url", "link", "launch_url", "activity_url", "challenge_running_url", "file_url", "download_url").forEach { key ->
                    val u = element.strField(key)
                    if (u.startsWith("http://") || u.startsWith("https://")) {
                        scan.candidateUrls += u
                        val lower = u.substringBefore('?').lowercase(Locale.ROOT)
                        if (videoExtensions.any { lower.endsWith(it) }) scan.hasVideo = true
                        if (presentationExtensions.any { lower.endsWith(it) }) scan.hasPresentation = true
                        if (documentExtensions.any { lower.endsWith(it) }) scan.hasDocument = true
                        if (imageExtensions.any { lower.endsWith(it) }) scan.hasImage = true
                    }
                }

                // Detect content / media node types.
                val typeStr = element.strField("type").lowercase(Locale.ROOT)
                val mimeStr = element.strField("mime_type").ifBlank { element.strField("content_type") }.lowercase(Locale.ROOT)
                when {
                    mimeStr.startsWith("video/") || typeStr in setOf("video", "content/video") -> {
                        scan.hasVideo = true
                        val u = element.strField("url").ifBlank { element.strField("file_url") }
                        if (u.isNotBlank()) scan.theoryBlocks += CdzContent.Video(u, element.strField("title"))
                    }
                    mimeStr.startsWith("image/") || typeStr in setOf("image", "content/image", "photo") -> {
                        scan.hasImage = true
                        val u = element.strField("url").ifBlank { element.strField("file_url") }
                        if (u.isNotBlank()) scan.theoryBlocks += CdzContent.Image(u, element.strField("title"))
                    }
                    mimeStr.contains("presentation") || mimeStr.contains("powerpoint") || typeStr in setOf("presentation", "slides", "slideshow") -> {
                        scan.hasPresentation = true
                    }
                    mimeStr.contains("pdf") || mimeStr.contains("word") || mimeStr.contains("document") ||
                        typeStr in setOf("document", "pdf", "textbook", "article", "lecture", "theory", "content/text", "conspect") -> {
                        scan.hasDocument = true
                        val txt = element.strField("text").ifBlank { element.strField("content") }.ifBlank { element.strField("description") }
                        if (txt.isNotBlank()) scan.theoryBlocks += CdzContent.Text(txt)
                    }
                    typeStr == "content/table" -> {
                        scan.hasDocument = true
                    }
                    element.containsKey("slides") -> {
                        scan.hasPresentation = true
                    }
                }

                // Detect top-level plain theory text inside `content`/`body`/`theory`/`description` if non-empty.
                if (depth == 0 || normalizeTypeToken(typeStr) in viewOnlyCmsTypes) {
                    listOf("theory", "body", "html", "text").forEach { key ->
                        val t = element.strField(key)
                        if (t.length >= 16) scan.theoryBlocks += CdzContent.Text(t.take(600))
                    }
                }

                // Recurse into known container keys (avoids wasting time on scalar metadata).
                val containerKeys = listOf(
                    "materials", "children", "elements", "contents", "blocks",
                    "questions", "tasks", "exercises", "items", "slides", "pages",
                    "attachments", "urls", "modules", "sections", "parts", "data"
                )
                containerKeys.forEach { key ->
                    element[key]?.let { walkElement(it, depth + 1, scan, parser, registry) }
                }
            }
            else -> Unit
        }
    }

    private fun buildViewOnlyReason(scan: StructuralScan, rawTypeName: String): String = when {
        scan.hasPresentation || rawTypeName.contains("презентац") -> "Презентация для просмотра — интерактивные вопросы отсутствуют."
        scan.hasVideo || rawTypeName.contains("видео") -> "Видеоматериал для просмотра — интерактивные вопросы отсутствуют."
        scan.hasDocument || rawTypeName.contains("документ") || rawTypeName.contains("учебник") -> "Учебный документ для просмотра — интерактивные вопросы отсутствуют."
        scan.hasImage || rawTypeName.contains("изображен") -> "Изображение для просмотра — интерактивные вопросы отсутствуют."
        else -> "Учебный материал для изучения — интерактивные вопросы отсутствуют."
    }

    private fun JsonObject.strField(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
}

/**
 * Coordinates cached, coalesced, session-safe content classification shared between Lesson,
 * Homework, and CDZ Runner screens.
 *
 * Guarantees:
 * - Zero duplicate parallel network calls when two screens open the same material simultaneously.
 * - Zero repeated calls on Jetpack Compose recomposition when fingerprint is unchanged.
 * - Honors `RequestCoordinator.shared` backoff and stops immediately on `HTTP 429` / restriction.
 * - Single-material classification errors never terminate the global МЭШ session.
 */
class CdzClassificationCoordinator(
    private val sharedCoordinator: RequestCoordinator = RequestCoordinator.shared,
    private val maxTransientRetries: Int = 1,
    private val baseBackoffMs: Long = 400L,
    private val delayFn: suspend (Long) -> Unit = { ms -> kotlinx.coroutines.delay(ms) }
) {
    private val _classifications = MutableStateFlow<Map<String, CdzContentClassification>>(emptyMap())
    val classifications: StateFlow<Map<String, CdzContentClassification>> = _classifications.asStateFlow()

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<CdzContentClassification>>()

    fun get(key: String, ownerKey: String? = null): CdzContentClassification? =
        if (ownerKey != null) _classifications.value["$ownerKey|$key"]
        else _classifications.value[key]

    fun seed(key: String, classification: CdzContentClassification, ownerKey: String? = null) {
        if (key.isBlank()) return
        val mapKey = if (!ownerKey.isNullOrBlank()) "$ownerKey|$key" else key
        _classifications.update { current ->
            val prev = current[key]
            val prevScoped = current[mapKey]
            if (prevScoped == classification && (ownerKey.isNullOrBlank() || prev == classification)) current
            else if (ownerKey.isNullOrBlank()) current + (key to classification)
            else current + (mapKey to classification) + (key to classification)
        }
    }

    fun clear() {
        _classifications.value = emptyMap()
    }

    fun clearOwner(ownerKey: String) {
        val prefix = "$ownerKey|"
        _classifications.update { current ->
            val next = current.filterKeys { !it.startsWith(prefix) }
            // Reset unscoped UI aliases only when no other owner retains them; simplest safe wipe if active owner clears.
            val remainingOwners = next.keys.filter { '|' in it }.map { it.substringAfter('|') }.toSet()
            next.filterKeys { k -> '|' in k || k in remainingOwners }
        }
    }

    suspend fun classifyOnce(
        ownerKey: String,
        material: StudyMaterialEntity,
        forceRefresh: Boolean = false,
        fetcher: suspend () -> CdzContentClassification
    ): CdzContentClassification {
        val canonical = CdzContentClassifier.canonicalKey(material)
        val cacheKey = "$ownerKey|$canonical"
        val fp = CdzContentClassifier.fingerprint(material)

        if (!forceRefresh) {
            val cached = _classifications.value[cacheKey]
            if (cached != null &&
                cached !is CdzContentClassification.Loading &&
                cached !is CdzContentClassification.Error &&
                cached.contentFingerprint == fp
            ) {
                return cached
            }
        }

        // Respect 2.4.8 Alpha global rate-limit / AccountRestricted backoff!
        val host = material.url.ifBlank { "https://uchebnik.mos.ru" }
        when (val gate = sharedCoordinator.checkAllowed(host)) {
            is RequestGateResult.Blocked -> {
                val err = CdzContentClassification.Error(
                    kind = CdzClassificationErrorKind.RATE_LIMITED,
                    message = gate.backoff.reason.ifBlank { "Слишком много запросов. Повторите позже." },
                    retryable = false,
                    contentFingerprint = fp
                )
                seed(canonical, err, ownerKey = ownerKey)
                return err
            }
            RequestGateResult.Allowed -> Unit
        }

        while (true) {
            val existing = inFlight[cacheKey]
            if (existing != null) {
                return try {
                    existing.await()
                } catch (c: CancellationException) {
                    throw c
                }
            }
            val created = CompletableDeferred<CdzContentClassification>()
            if (inFlight.putIfAbsent(cacheKey, created) == null) {
                val previous = _classifications.value[cacheKey]
                if (previous == null || !previous.canLaunchCdz) {
                    seed(canonical, CdzContentClassification.Loading(contentFingerprint = fp), ownerKey = ownerKey)
                }
                return try {
                    var attempt = 0
                    var result: CdzContentClassification
                    while (true) {
                        val candidate = try {
                            fetcher()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            CdzContentClassifier.classifyError(t, contentFingerprint = fp)
                        }
                        if (candidate is CdzContentClassification.Error &&
                            candidate.retryable &&
                            attempt < maxTransientRetries &&
                            sharedCoordinator.checkAllowed(host) is RequestGateResult.Allowed
                        ) {
                            delayFn(baseBackoffMs * (1L shl attempt))
                            attempt++
                            continue
                        }
                        result = candidate
                        break
                    }
                    // Never wipe a previously confirmed Interactive/Mixed classification on transient error!
                    val effectiveResult = if (result is CdzContentClassification.Error &&
                        result.retryable && previous != null && previous.canLaunchCdz
                    ) previous else result
                    seed(canonical, effectiveResult, ownerKey = ownerKey)
                    created.complete(effectiveResult)
                    CdzDiagnostics.record(
                        stage = CdzDiagnosticStage.NORMALIZER,
                        code = "CLASSIFIED_${effectiveResult::class.simpleName?.uppercase(Locale.ROOT)}",
                        detail = "fp=$fp",
                        assignmentId = canonical,
                        emitToLogcat = false
                    )
                    effectiveResult
                } catch (c: CancellationException) {
                    created.cancel(c)
                    throw c
                } finally {
                    inFlight.remove(cacheKey, created)
                }
            }
        }
    }
}
