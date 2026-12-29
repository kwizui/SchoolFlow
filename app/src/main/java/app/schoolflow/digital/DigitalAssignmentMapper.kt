package app.schoolflow.digital

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.domain.meshHomeworkBody
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Pure mapper translating existing Skull Flow homework & diary materials into typed
 * [DigitalAssignment] / [DigitalAssignmentSummary] models. Distinguishes honestly between
 * `MESH_LIVE` (real authorized `uchebnik.mos.ru` ЦДЗ), `OFFICIAL_LINK_ONLY` (external/unsupported),
 * and `DEMO_PRACTICE` (synthetic local preview fixtures).
 */
object DigitalAssignmentMapper {

    private val tolerantJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val questionCountRegex = Regex("""(\d+)\s*(?:задан(?:ий|ия|ие)|вопрос(?:ов|а)?)""", RegexOption.IGNORE_CASE)
    private val explicitZeroQuestionRegex = Regex("""(?<!\d)0\s*(?:задан(?:ий|ия|ие)|вопрос(?:ов|а)?)""", RegexOption.IGNORE_CASE)
    private val resultPercentRegex = Regex("""(\d{1,3})\s*%""")

    fun isDigitalMaterial(material: StudyMaterialEntity): Boolean {
        if (material.materialType == StudyMaterialType.ATTACHMENT.name) return false
        if (material.materialType == StudyMaterialType.CDZ.name ||
            material.materialType == StudyMaterialType.TEST.name ||
            material.externalId.startsWith("assigned:")
        ) return true
        val url = material.url.trim()
        return url.isNotBlank() && (
            MeshCdzApiClient.isResolvableNativeUrl(url) ||
                MeshCdzApiClient.isFizikonUrl(url)
            )
    }

    private fun isDigitalActivityKind(rawKind: String?): Boolean {
        val kind = rawKind?.lowercase(Locale.ROOT).orEmpty()
        if (kind.isBlank()) return false
        return kind.contains("cdz") ||
            kind.contains("digital_homework") ||
            kind.contains("test_spec") ||
            kind.contains("homework_test") ||
            kind == "test" ||
            kind == "quiz" ||
            kind == "exam"
    }

    /**
     * Strictly checks structured metadata and attached materials — NEVER relies on homework
     * description/title keywords (eliminating false positives and missed silent-text ЦДЗ).
     */
    fun isDigitalHomework(task: HomeworkEntity, materials: List<StudyMaterialEntity>): Boolean {
        if (materials.any(::isDigitalMaterial)) return true
        return isDigitalActivityKind(task.diaryActivityKind)
    }

    /**
     * Returns all unique digital materials attached to a homework in deterministic priority order:
     * confirmed/question-rich entries first, then assigned materials, CDZ, TEST, resolvable URLs.
     * Deduplicates by canonical challengeId, base launch URL, normalized title (e.g. duplicate
     * "Conditionals 2, 3" rows where one lacks question metadata), or externalId.
     */
    fun digitalMaterialsFor(materials: List<StudyMaterialEntity>): List<StudyMaterialEntity> {
        val candidates = materials.filter(::isDigitalMaterial)
            .sortedWith(
                compareByDescending<StudyMaterialEntity> { (parseQuestionCount(it.status) ?: 0) > 0 }
                    .thenByDescending { !MeshCdzApiClient.challengeOf(MeshCdzApiClient.derivePageUrl(it.url) ?: it.url).isNullOrBlank() }
                    .thenByDescending { it.externalId.startsWith("assigned:") }
                    .thenByDescending { it.materialType == StudyMaterialType.CDZ.name }
                    .thenByDescending { it.materialType == StudyMaterialType.TEST.name }
                    .thenByDescending { it.url.isNotBlank() }
                    .thenBy { it.title }
            )
        val seenKeys = hashSetOf<String>()
        val seenGenericTitles = hashSetOf<String>()
        return candidates.filter { mat ->
            val key = canonicalMaterialKey(mat)
            if (!seenKeys.add(key)) return@filter false
            val hasDistinctIdentity = !MeshCdzApiClient.challengeOf(MeshCdzApiClient.derivePageUrl(mat.url) ?: mat.url).isNullOrBlank() ||
                mat.url.isNotBlank() || mat.externalId.isNotBlank()
            if (!hasDistinctIdentity) {
                val normTitle = normalizeTitleKey(mat.title)
                if (normTitle.isNotBlank() && !seenGenericTitles.add(normTitle)) return@filter false
            }
            true
        }
    }

    private fun normalizeTitleKey(title: String): String =
        title.trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ")

    /**
     * Repository-level gate for native ЦДЗ entry points: allows confirmed native assignments,
     * retryable transient errors, and structured/assigned real МЭШ ЦДЗ whose summary omits a
     * literal "N вопросов" count. Never leaks empty, unsupported, or unconfirmed generic rows.
     */
    fun isAvailableForList(summary: DigitalAssignmentSummary): Boolean {
        if (summary.isInformationalMaterial) return false
        val cls = summary.classification
        if (cls != null) {
            return when (cls) {
                is app.schoolflow.digital.engine.CdzContentClassification.Interactive,
                is app.schoolflow.digital.engine.CdzContentClassification.Mixed -> cls.canLaunchCdz
                is app.schoolflow.digital.engine.CdzContentClassification.ViewOnly -> false
                is app.schoolflow.digital.engine.CdzContentClassification.Loading ->
                    summary.sourceKind == DigitalSourceKind.MESH_LIVE && (
                        summary.isAssignedMaterial ||
                            summary.hasStructuredDigitalFlag ||
                            summary.officialStatusText.lowercase(Locale.ROOT).let {
                                it.contains("execute") || it.contains("выполн")
                            }
                        )
                is app.schoolflow.digital.engine.CdzContentClassification.Error ->
                    summary.sourceKind == DigitalSourceKind.MESH_LIVE
                is app.schoolflow.digital.engine.CdzContentClassification.Unsupported ->
                    cls.rawType in setOf("challenge_ref", "test_spec_ref") && summary.sourceKind == DigitalSourceKind.MESH_LIVE
            }
        }
        if (summary.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY) return false
        if (summary.availabilityState == DigitalAvailabilityState.EMPTY ||
            summary.availabilityState == DigitalAvailabilityState.UNSUPPORTED
        ) return false
        if (summary.availabilityState == DigitalAvailabilityState.CONFIRMED) {
            return (summary.validatedQuestionCount ?: summary.totalQuestions ?: 0) > 0
        }
        if (summary.sourceKind != DigitalSourceKind.MESH_LIVE) return false
        if (summary.availabilityState == DigitalAvailabilityState.TRANSIENT_ERROR) return true
        if (summary.availabilityState == DigitalAvailabilityState.UNVERIFIED) {
            val statusLower = summary.officialStatusText.lowercase(Locale.ROOT)
            return summary.isAssignedMaterial ||
                summary.hasStructuredDigitalFlag ||
                statusLower.contains("execute") ||
                statusLower.contains("выполн")
        }
        return false
    }

    /**
     * Strict launch gate for «Пройти ЦДЗ» and the mode selector sheet: requires a non-external
     * assignment whose interactive questions are explicitly confirmed (> 0).
     */
    fun canLaunchPassage(summary: DigitalAssignmentSummary): Boolean {
        val cls = summary.classification
        if (cls != null) {
            return summary.sourceKind != DigitalSourceKind.OFFICIAL_LINK_ONLY && cls.canLaunchCdz
        }
        if (summary.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY) return false
        if (summary.availabilityState != DigitalAvailabilityState.CONFIRMED) return false
        return (summary.validatedQuestionCount ?: summary.totalQuestions ?: 0) > 0
    }

    /**
     * Actionable CDZ items surfaced on Homework cards & TaskDetailSheet without cluttering them
     * with ViewOnly/informational lesson materials. Includes confirmed tests plus real MESH_LIVE
     * `challenge_ref`/`test_spec_ref`, loading checks, and retryable errors so ЦДЗ never vanish silently.
     */
    fun isHomeworkActionableDigital(summary: DigitalAssignmentSummary): Boolean {
        if (canLaunchPassage(summary)) return true
        if (summary.isInformationalMaterial || summary.sourceKind != DigitalSourceKind.MESH_LIVE) return false
        val cls = summary.classification ?: return false
        return when (cls) {
            is app.schoolflow.digital.engine.CdzContentClassification.Unsupported ->
                cls.rawType in setOf("challenge_ref", "test_spec_ref")
            is app.schoolflow.digital.engine.CdzContentClassification.Error ->
                !(cls.kind == app.schoolflow.digital.engine.CdzClassificationErrorKind.AUTH_EXPIRED &&
                    summary.officialStatusText.trim().equals("Изучить", ignoreCase = true))
            is app.schoolflow.digital.engine.CdzContentClassification.Loading ->
                summary.isAssignedMaterial || summary.hasStructuredDigitalFlag ||
                    summary.officialStatusText.lowercase(Locale.ROOT).let {
                        it.contains("execute") || it.contains("пройти") || it.contains("выполн")
                    }
            else -> false
        }
    }

    /** Maps summary metadata into the 5 distinct question availability states. */
    fun resolveQuestionAvailability(summary: DigitalAssignmentSummary): DigitalQuestionAvailability {
        summary.classification?.let { cls ->
            return when (cls) {
                is app.schoolflow.digital.engine.CdzContentClassification.Interactive,
                is app.schoolflow.digital.engine.CdzContentClassification.Mixed ->
                    if (cls.canLaunchCdz) DigitalQuestionAvailability.QUESTIONS_PRESENT else DigitalQuestionAvailability.QUESTIONS_ABSENT
                is app.schoolflow.digital.engine.CdzContentClassification.ViewOnly -> DigitalQuestionAvailability.QUESTIONS_ABSENT
                is app.schoolflow.digital.engine.CdzContentClassification.Loading -> DigitalQuestionAvailability.LOADING
                is app.schoolflow.digital.engine.CdzContentClassification.Unsupported -> DigitalQuestionAvailability.UNSUPPORTED_FORMAT
                is app.schoolflow.digital.engine.CdzContentClassification.Error -> DigitalQuestionAvailability.LOAD_ERROR
            }
        }
        return when {
            summary.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY -> DigitalQuestionAvailability.UNSUPPORTED_FORMAT
            summary.availabilityState == DigitalAvailabilityState.CONFIRMED &&
                (summary.validatedQuestionCount ?: summary.totalQuestions ?: 0) > 0 -> DigitalQuestionAvailability.QUESTIONS_PRESENT
            summary.availabilityState == DigitalAvailabilityState.EMPTY -> DigitalQuestionAvailability.QUESTIONS_ABSENT
            summary.availabilityState == DigitalAvailabilityState.UNSUPPORTED -> DigitalQuestionAvailability.UNSUPPORTED_FORMAT
            summary.availabilityState == DigitalAvailabilityState.TRANSIENT_ERROR -> DigitalQuestionAvailability.LOAD_ERROR
            summary.availabilityState == DigitalAvailabilityState.LOADING ||
                summary.availabilityState == DigitalAvailabilityState.UNVERIFIED -> DigitalQuestionAvailability.LOADING
            else -> DigitalQuestionAvailability.QUESTIONS_ABSENT
        }
    }

    /** External/unsupported digital entries that expose an official URL for "Открыть оригинал". */
    fun isOfficialOriginalOnly(summary: DigitalAssignmentSummary): Boolean {
        if (isAvailableForList(summary)) return false
        if (summary.isInformationalMaterial && summary.officialUrl.isNotBlank()) return true
        val cls = summary.classification
        if (cls is app.schoolflow.digital.engine.CdzContentClassification.ViewOnly) {
            return summary.officialUrl.isNotBlank()
        }
        if (cls is app.schoolflow.digital.engine.CdzContentClassification.Unsupported &&
            cls.rawType in setOf("challenge_ref", "test_spec_ref")
        ) {
            return false
        }
        return (summary.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY ||
            summary.availabilityState == DigitalAvailabilityState.UNSUPPORTED) &&
            summary.officialUrl.isNotBlank()
    }

    private fun canonicalMaterialKey(mat: StudyMaterialEntity): String {
        val rawUrl = mat.url.trim()
        if (rawUrl.isNotBlank()) {
            val derived = MeshCdzApiClient.derivePageUrl(rawUrl) ?: rawUrl
            MeshCdzApiClient.challengeOf(derived)?.let { return "challenge:$it" }
            val normalizedUrl = derived.substringBefore('?').substringBefore('#').trimEnd('/').lowercase(Locale.ROOT)
            if (normalizedUrl.contains("/cms/materials/") || normalizedUrl.contains("/specification/") ||
                normalizedUrl.contains("/task/") || normalizedUrl.contains("/launcher/")
            ) {
                return "url:$normalizedUrl"
            }
        }
        return "ext:${mat.externalId}"
    }

    fun parseQuestionCount(statusText: String): Int? =
        questionCountRegex.find(statusText)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..200 }

    fun parseExplicitZeroQuestions(statusText: String): Boolean =
        explicitZeroQuestionRegex.containsMatchIn(statusText)

    fun parseResultPercent(statusText: String): Int? =
        resultPercentRegex.find(statusText)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..100 }

    fun primaryMaterial(materials: List<StudyMaterialEntity>): StudyMaterialEntity? =
        digitalMaterialsFor(materials).firstOrNull()

    fun buildSummaries(
        task: HomeworkEntity,
        subjectName: String,
        materials: List<StudyMaterialEntity>,
        sessions: Map<String, DigitalAssignmentSession>,
        classifications: Map<String, app.schoolflow.digital.engine.CdzContentClassification> = emptyMap()
    ): List<DigitalAssignmentSummary> {
        val digitalMats = digitalMaterialsFor(materials)
        if (digitalMats.isEmpty()) {
            return if (isDigitalHomework(task, materials)) {
                listOf(buildSingleSummary(task, subjectName, null, sessions[assignmentIdFor(task.id, null)], null))
            } else {
                emptyList()
            }
        }
        return digitalMats.map { mat ->
            val assignmentId = assignmentIdFor(task.id, mat)
            val cachedRemote = classifications[app.schoolflow.digital.engine.CdzContentClassifier.canonicalKey(mat)]
            buildSingleSummary(task, subjectName, mat, sessions[assignmentId], cachedRemote)
        }
    }

    fun buildSummary(
        task: HomeworkEntity,
        subjectName: String,
        materials: List<StudyMaterialEntity>,
        session: DigitalAssignmentSession?,
        cachedRemote: app.schoolflow.digital.engine.CdzContentClassification? = null
    ): DigitalAssignmentSummary? {
        val map = if (session != null) mapOf(session.assignmentId to session) else emptyMap()
        val classMap = if (cachedRemote != null) {
            val mat = primaryMaterial(materials)
            if (mat != null) mapOf(app.schoolflow.digital.engine.CdzContentClassifier.canonicalKey(mat) to cachedRemote) else emptyMap()
        } else emptyMap()
        return buildSummaries(task, subjectName, materials, map, classMap).firstOrNull()
    }

    private fun buildSingleSummary(
        task: HomeworkEntity,
        subjectName: String,
        material: StudyMaterialEntity?,
        session: DigitalAssignmentSession?,
        cachedRemote: app.schoolflow.digital.engine.CdzContentClassification?
    ): DigitalAssignmentSummary {
        val assignmentId = assignmentIdFor(task.id, material)
        val status = material?.status.orEmpty()
        val url = material?.url.orEmpty()
        val isDemo = material?.externalId?.startsWith("mock-mat-cdz-") == true
        val materialUuid = material?.let { extractMaterialUuid(it) }.orEmpty()
        val isMeshResolvable = !isDemo && DigitalEducationFlags.LIVE_MESH_CDZ_ENABLED &&
            !MeshCdzApiClient.isFizikonUrl(url) &&
            (MeshCdzApiClient.isResolvableNativeUrl(url) || materialUuid.isNotBlank())
        val challengeId = session?.cachedAssignment?.challengeId?.takeIf { it.isNotBlank() }
            ?: MeshCdzApiClient.challengeOf(MeshCdzApiClient.derivePageUrl(url) ?: url).orEmpty()
        val demoList = if (isDemo) demoPracticeQuestions(assignmentId, material.title.ifBlank { task.title }) else emptyList()
        val demoQuestions = demoList.size.takeIf { isDemo }
        val classification = if (material != null) {
            app.schoolflow.digital.engine.CdzContentClassifier.classifyLocal(
                material = material,
                session = session,
                demoQuestions = demoList,
                cachedRemote = cachedRemote
            )
        } else null
        val isInformational = !isDemo && (
            classification is app.schoolflow.digital.engine.CdzContentClassification.ViewOnly ||
                ((classification == null || classification is app.schoolflow.digital.engine.CdzContentClassification.Loading) &&
                    app.schoolflow.digital.engine.CdzNormalizer.isInformationalStudyMaterial(
                        statusText = status,
                        url = url,
                        challengeId = challengeId,
                        isFizikonExternal = MeshCdzApiClient.isFizikonUrl(url)
                    ))
            )
        val cachedQuestionsList = session?.cachedAssignment?.questions.orEmpty()
        val supportedCachedCount = cachedQuestionsList.count { it.isSupportedInteractive() }
        val cachedQuestions = cachedQuestionsList.size.takeIf { supportedCachedCount > 0 }
        val hasExplicitZero = parseExplicitZeroQuestions(status)
        val declaredQuestionCount = parseQuestionCount(status)
        val classifiedCount = when (classification) {
            is app.schoolflow.digital.engine.CdzContentClassification.Interactive -> classification.questionCount
            is app.schoolflow.digital.engine.CdzContentClassification.Mixed -> classification.questionCount
            is app.schoolflow.digital.engine.CdzContentClassification.ViewOnly -> 0
            else -> null
        }
        val declaredCount = cachedQuestions ?: classifiedCount ?: declaredQuestionCount ?: if (hasExplicitZero) 0 else demoQuestions
        val declaredPercent = parseResultPercent(status)
        val officialScoreText = session?.officialResult?.scoreText
        val officialDone = task.isCompleted ||
            status.contains("выполнен", ignoreCase = true) ||
            declaredPercent != null ||
            session?.officialResult?.completedAt != null
        val availabilityState = when {
            isDemo -> DigitalAvailabilityState.CONFIRMED
            classification is app.schoolflow.digital.engine.CdzContentClassification.Interactive ||
                classification is app.schoolflow.digital.engine.CdzContentClassification.Mixed ->
                if (classification.canLaunchCdz) DigitalAvailabilityState.CONFIRMED else DigitalAvailabilityState.EMPTY
            classification is app.schoolflow.digital.engine.CdzContentClassification.ViewOnly ->
                if (hasExplicitZero) DigitalAvailabilityState.EMPTY else DigitalAvailabilityState.UNSUPPORTED
            classification is app.schoolflow.digital.engine.CdzContentClassification.Unsupported ->
                DigitalAvailabilityState.UNSUPPORTED
            classification is app.schoolflow.digital.engine.CdzContentClassification.Error ->
                DigitalAvailabilityState.TRANSIENT_ERROR
            isInformational -> DigitalAvailabilityState.UNSUPPORTED
            MeshCdzApiClient.isFizikonUrl(url) -> DigitalAvailabilityState.UNSUPPORTED
            !isMeshResolvable && session?.cachedAssignment?.sourceKind != DigitalSourceKind.MESH_LIVE -> DigitalAvailabilityState.UNSUPPORTED
            supportedCachedCount > 0 -> DigitalAvailabilityState.CONFIRMED
            cachedQuestionsList.isNotEmpty() && supportedCachedCount == 0 -> DigitalAvailabilityState.UNSUPPORTED
            session?.lastAvailabilityState == DigitalAvailabilityState.EMPTY -> DigitalAvailabilityState.EMPTY
            session?.lastAvailabilityState == DigitalAvailabilityState.UNSUPPORTED -> DigitalAvailabilityState.UNSUPPORTED
            session?.lastAvailabilityState == DigitalAvailabilityState.TRANSIENT_ERROR -> DigitalAvailabilityState.TRANSIENT_ERROR
            hasExplicitZero -> DigitalAvailabilityState.EMPTY
            isMeshResolvable && (declaredQuestionCount ?: 0) > 0 && (challengeId.isNotBlank() || materialUuid.isNotBlank() || url.isNotBlank()) ->
                DigitalAvailabilityState.CONFIRMED
            else -> DigitalAvailabilityState.UNVERIFIED
        }
        return DigitalAssignmentSummary(
            assignmentId = assignmentId,
            homeworkId = task.id,
            title = material?.title?.ifBlank { task.displayTitle.ifBlank { "Цифровое задание" } }
                ?: task.displayTitle.ifBlank { "Цифровое задание" },
            subjectName = subjectName.ifBlank { material?.subjectName.orEmpty() },
            dueEpochDay = task.dueDay.takeIf { it > 0L },
            sourceKind = when {
                isDemo -> DigitalSourceKind.DEMO_PRACTICE
                classification is app.schoolflow.digital.engine.CdzContentClassification.ViewOnly -> DigitalSourceKind.OFFICIAL_LINK_ONLY
                classification is app.schoolflow.digital.engine.CdzContentClassification.Interactive ||
                    classification is app.schoolflow.digital.engine.CdzContentClassification.Mixed ->
                    if (isMeshResolvable || classification.canLaunchCdz) DigitalSourceKind.MESH_LIVE else DigitalSourceKind.OFFICIAL_LINK_ONLY
                isInformational -> DigitalSourceKind.OFFICIAL_LINK_ONLY
                isMeshResolvable || session?.cachedAssignment?.sourceKind == DigitalSourceKind.MESH_LIVE -> DigitalSourceKind.MESH_LIVE
                else -> DigitalSourceKind.OFFICIAL_LINK_ONLY
            },
            officialUrl = url,
            totalQuestions = declaredCount,
            answeredQuestions = session?.progress?.answeredCount ?: 0,
            officialCompleted = officialDone,
            officialResultPercent = declaredPercent,
            localCompleted = session?.progress?.localCompleted ?: false,
            challengeId = when (classification) {
                is app.schoolflow.digital.engine.CdzContentClassification.Interactive -> classification.challengeId.ifBlank { challengeId }
                is app.schoolflow.digital.engine.CdzContentClassification.Mixed -> classification.challengeId.ifBlank { challengeId }
                else -> challengeId
            },
            officialScoreText = officialScoreText,
            availabilityState = availabilityState,
            validatedQuestionCount = when {
                isDemo -> demoQuestions
                classification is app.schoolflow.digital.engine.CdzContentClassification.Interactive -> classification.questionCount.takeIf { it > 0 }
                classification is app.schoolflow.digital.engine.CdzContentClassification.Mixed -> classification.questionCount.takeIf { it > 0 }
                else -> supportedCachedCount.takeIf { it > 0 }
            },
            isAssignedMaterial = material?.externalId?.startsWith("assigned:") == true,
            hasStructuredDigitalFlag = isDigitalActivityKind(task.diaryActivityKind),
            officialStatusText = status,
            isInformationalMaterial = isInformational,
            classification = classification
        )
    }

    fun assignmentIdFor(homeworkId: String, material: StudyMaterialEntity?): String =
        material?.let { "cdz:${it.id}" } ?: "cdz-hw:$homeworkId"

    fun mapFromHomework(
        task: HomeworkEntity,
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        targetAssignmentId: String? = null
    ): DigitalAssignment {
        val digitalMats = digitalMaterialsFor(materials)
        val material = targetAssignmentId?.let { target ->
            digitalMats.firstOrNull { assignmentIdFor(task.id, it) == target }
        } ?: digitalMats.firstOrNull()
        val id = assignmentIdFor(task.id, material)
        val subjectName = data.subject(task.subjectId)?.name
            ?: material?.subjectName?.takeIf { it.isNotBlank() }
            ?: "Предмет"
        val status = material?.status.orEmpty()
        val url = material?.url.orEmpty()
        val isDemo = material?.externalId?.startsWith("mock-mat-cdz-") == true
        val isFizikon = !isDemo && MeshCdzApiClient.isFizikonUrl(url)
        val challengeId = MeshCdzApiClient.challengeOf(MeshCdzApiClient.derivePageUrl(url) ?: url).orEmpty()
        val isInformational = !isDemo && app.schoolflow.digital.engine.CdzNormalizer.isInformationalStudyMaterial(
            statusText = status,
            url = url,
            challengeId = challengeId,
            isFizikonExternal = isFizikon
        )
        val materialUuid = material?.let { extractMaterialUuid(it) }.orEmpty()
        val hwEntryId = MeshCdzApiClient.queryParamFromUrl(url, "homework_entry_id").toLongOrNull()?.takeIf { it > 0L }
        val hwEntryStudentId = extractHomeworkEntryStudentId(material?.externalId.orEmpty())
        val isMeshResolvable = !isDemo && !isFizikon && !isInformational && DigitalEducationFlags.LIVE_MESH_CDZ_ENABLED &&
            (MeshCdzApiClient.isResolvableNativeUrl(url) || materialUuid.isNotBlank())
        val declaredCount = parseQuestionCount(status) ?: if (parseExplicitZeroQuestions(status)) 0 else null
        val declaredPercent = parseResultPercent(status)
        val officialDone = task.isCompleted || status.contains("выполнен", ignoreCase = true) || declaredPercent != null

        return when {
            isDemo -> {
                val questions = demoPracticeQuestions(id, material.title)
                DigitalAssignment(
                    id = id,
                    homeworkId = task.id,
                    materialExternalId = material.externalId,
                    subjectId = task.subjectId,
                    subjectName = subjectName,
                    title = material.title.ifBlank { task.displayTitle },
                    description = task.displayDescription.ifBlank { task.meshHomeworkBody() },
                    dueEpochDay = task.dueDay.takeIf { it > 0L },
                    sourceKind = DigitalSourceKind.DEMO_PRACTICE,
                    isGraded = false,
                    officialUrl = url,
                    officialStatusText = status,
                    officialCompleted = officialDone,
                    declaredQuestionCount = declaredCount ?: questions.size,
                    declaredResultPercent = declaredPercent,
                    questions = questions,
                    providerNote = "Демонстрационный интерактивный тренажёр (тренировочный режим, без отправки в МЭШ)."
                )
            }
            isFizikon -> DigitalAssignment(
                id = id,
                homeworkId = task.id,
                materialExternalId = material?.externalId.orEmpty(),
                subjectId = task.subjectId,
                subjectName = subjectName,
                title = material?.title?.ifBlank { task.displayTitle } ?: task.displayTitle,
                description = task.meshHomeworkBody(),
                dueEpochDay = task.dueDay.takeIf { it > 0L },
                sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
                isGraded = true,
                officialUrl = url,
                officialStatusText = status,
                officialCompleted = officialDone,
                declaredQuestionCount = declaredCount,
                declaredResultPercent = declaredPercent,
                isFizikonExternal = true,
                providerNote = "Внешний интерактивный модуль «Облако знаний» (Fizikon) не оценивается локально — откройте его во встроенном окне или официальном браузере."
            )
            isMeshResolvable -> DigitalAssignment(
                id = id,
                homeworkId = task.id,
                materialExternalId = material?.externalId.orEmpty(),
                subjectId = task.subjectId,
                subjectName = subjectName,
                title = material?.title?.ifBlank { task.displayTitle } ?: task.displayTitle,
                description = task.meshHomeworkBody(),
                dueEpochDay = task.dueDay.takeIf { it > 0L },
                sourceKind = DigitalSourceKind.MESH_LIVE,
                isGraded = true,
                officialUrl = url,
                resolvedLaunchUrl = if (challengeId.isNotBlank()) MeshCdzApiClient.derivePageUrl(url) ?: url else "",
                challengeId = challengeId,
                materialUuid = materialUuid,
                homeworkEntryId = hwEntryId,
                homeworkEntryStudentId = hwEntryStudentId,
                officialStatusText = status,
                officialCompleted = officialDone,
                declaredQuestionCount = declaredCount,
                declaredResultPercent = declaredPercent,
                providerNote = "Задание готово к прохождению. Попытка начнётся только после вашего нажатия."
            )
            else -> DigitalAssignment(
                id = id,
                homeworkId = task.id,
                materialExternalId = material?.externalId.orEmpty(),
                subjectId = task.subjectId,
                subjectName = subjectName,
                title = material?.title?.ifBlank { task.displayTitle } ?: task.displayTitle,
                description = task.meshHomeworkBody(),
                dueEpochDay = task.dueDay.takeIf { it > 0L },
                sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
                isGraded = true,
                officialUrl = url,
                materialUuid = materialUuid,
                homeworkEntryId = hwEntryId,
                homeworkEntryStudentId = hwEntryStudentId,
                officialStatusText = status,
                officialCompleted = officialDone,
                declaredQuestionCount = declaredCount,
                declaredResultPercent = declaredPercent,
                providerNote = when {
                    isInformational -> "Учебный материал для изучения — интерактивный тест отсутствует."
                    url.isBlank() -> "Ссылка запуска для этого материала пока не получена. Нажмите «Повторить загрузку», чтобы запросить материалы из МЭШ."
                    else -> "Этот формат не поддерживается нативно. Откройте задание во встроенном окне или официальном браузере."
                }
            )
        }
    }

    internal fun extractMaterialUuid(material: StudyMaterialEntity): String? =
        MeshCdzApiClient.extractMaterialUuidFromUrl(material.url)
            ?: MeshCdzApiClient.extractMaterialUuidFromExternalId(material.externalId)

    internal fun extractHomeworkEntryStudentId(externalId: String): Long? {
        val parts = externalId.split(':')
        if (parts.size < 3) return null
        return parts[1].toLongOrNull()?.takeIf { it > 0L }
    }

    /** Safely decodes a structured native assignment JSON payload (unknown question types become UNSUPPORTED). */
    fun parseStructuredAssignmentJson(rawJson: String): Result<DigitalAssignment> = runCatching {
        val decoded = tolerantJson.decodeFromString<DigitalAssignment>(rawJson)
        decoded.copy(
            questions = decoded.questions.mapIndexed { idx, q -> q.copy(index = idx) }
        )
    }

    internal fun demoPracticeQuestions(assignmentId: String, title: String): List<DigitalQuestion> {
        val isInformatics = title.contains("программир", ignoreCase = true) ||
            title.contains("рекур", ignoreCase = true)
        return if (isInformatics) listOf(
            DigitalQuestion(
                id = "$assignmentId-q1", index = 0, type = DigitalQuestionType.SINGLE_CHOICE,
                prompt = "Какая сложность по времени у классической мемоизированной функции Фибоначчи F(n)?",
                options = listOf(
                    DigitalQuestionOption("a", "O(1)"),
                    DigitalQuestionOption("b", "O(log n)"),
                    DigitalQuestionOption("c", "O(n)"),
                    DigitalQuestionOption("d", "O(2^n)")
                ),
                referenceAnswer = DigitalAnswer.SingleChoice("c")
            ),
            DigitalQuestion(
                id = "$assignmentId-q2", index = 1, type = DigitalQuestionType.MULTI_CHOICE,
                prompt = "Выберите все обязательные составляющие корректной рекурсивной функции:",
                options = listOf(
                    DigitalQuestionOption("base", "Базовый случай (условие остановки)"),
                    DigitalQuestionOption("step", "Рекурсивный шаг к базовому случаю"),
                    DigitalQuestionOption("global", "Глобальная переменная"),
                    DigitalQuestionOption("loop", "Бесконечный цикл while")
                ),
                referenceAnswer = DigitalAnswer.MultiChoice(setOf("base", "step"))
            ),
            DigitalQuestion(
                id = "$assignmentId-q3", index = 2, type = DigitalQuestionType.NUMERIC_INPUT,
                prompt = "Чему равно количество способов подняться на 4 ступеньки, делая шаг 1 или 2 ступеньки?",
                blocks = listOf(
                    DigitalContentBlock.TableBlock(
                        headers = listOf("n", "1", "2", "3", "4"),
                        rows = listOf(listOf("ways(n)", "1", "2", "3", "?"))
                    )
                ),
                referenceAnswer = DigitalAnswer.Numeric("5"),
                numericTolerance = 0.0
            ),
            DigitalQuestion(
                id = "$assignmentId-q4", index = 3, type = DigitalQuestionType.ORDERING,
                prompt = "Восстановите порядок этапов разработки решения методом динамического программирования:",
                orderingItems = listOf(
                    DigitalQuestionOption("state", "Определить состояние dp[i]"),
                    DigitalQuestionOption("base", "Задать базовые значения"),
                    DigitalQuestionOption("trans", "Вывести формулу перехода"),
                    DigitalQuestionOption("ans", "Прочитать итоговый ответ")
                ),
                referenceAnswer = DigitalAnswer.Ordering(listOf("state", "base", "trans", "ans"))
            )
        ) else listOf(
            DigitalQuestion(
                id = "$assignmentId-q1", index = 0, type = DigitalQuestionType.SINGLE_CHOICE,
                prompt = "Решите уравнение и выберите корень:",
                blocks = listOf(DigitalContentBlock.FormulaBlock("\\log_2(x - 1) = 3", "ОДЗ: x > 1")),
                options = listOf(
                    DigitalQuestionOption("a", "x = 7"),
                    DigitalQuestionOption("b", "x = 8"),
                    DigitalQuestionOption("c", "x = 9"),
                    DigitalQuestionOption("d", "x = 10")
                ),
                referenceAnswer = DigitalAnswer.SingleChoice("c")
            ),
            DigitalQuestion(
                id = "$assignmentId-q2", index = 1, type = DigitalQuestionType.MULTI_CHOICE,
                prompt = "Выберите все верные свойства логарифмов (при a > 0, a ≠ 1, b > 0, c > 0):",
                options = listOf(
                    DigitalQuestionOption("p1", "log_a(b · c) = log_a(b) + log_a(c)"),
                    DigitalQuestionOption("p2", "log_a(b / c) = log_a(b) - log_a(c)"),
                    DigitalQuestionOption("p3", "log_a(b + c) = log_a(b) · log_a(c)"),
                    DigitalQuestionOption("p4", "log_a(1) = 0")
                ),
                referenceAnswer = DigitalAnswer.MultiChoice(setOf("p1", "p2", "p4"))
            ),
            DigitalQuestion(
                id = "$assignmentId-q3", index = 2, type = DigitalQuestionType.NUMERIC_INPUT,
                prompt = "Найдите значение выражения:",
                blocks = listOf(DigitalContentBlock.FormulaBlock("2^3 + \\log_3(9)")),
                referenceAnswer = DigitalAnswer.Numeric("10"),
                numericTolerance = 0.0
            ),
            DigitalQuestion(
                id = "$assignmentId-q4", index = 3, type = DigitalQuestionType.MATH_EXPRESSION,
                prompt = "Запишите равносильное показательное выражение для уравнения log_a(x) = b:",
                referenceAnswer = DigitalAnswer.MathExpr("x=a^b")
            ),
            DigitalQuestion(
                id = "$assignmentId-q5", index = 4, type = DigitalQuestionType.MATCHING,
                prompt = "Установите соответствие между выражением и его значением:",
                matchingPairs = listOf(
                    DigitalMatchingPair("l1", "log_2(8)", "r1", "3"),
                    DigitalMatchingPair("l2", "log_5(25)", "r2", "2"),
                    DigitalMatchingPair("l3", "log_10(10)", "r3", "1")
                ),
                referenceAnswer = DigitalAnswer.Matching(mapOf("l1" to "r1", "l2" to "r2", "l3" to "r3"))
            ),
            DigitalQuestion(
                id = "$assignmentId-q6", index = 5, type = DigitalQuestionType.ORDERING,
                prompt = "Расположите числа в порядке возрастания:",
                orderingItems = listOf(
                    DigitalQuestionOption("o2", "log_2(4)"),
                    DigitalQuestionOption("o1", "log_2(2)"),
                    DigitalQuestionOption("o3", "log_2(8)")
                ),
                referenceAnswer = DigitalAnswer.Ordering(listOf("o1", "o2", "o3"))
            ),
            DigitalQuestion(
                id = "$assignmentId-q7", index = 6, type = DigitalQuestionType.FILL_BLANKS,
                prompt = "Заполните пропуски в определении логарифма:",
                blankTemplate = "Логарифмом числа b по основанию a называют {b1}, в который нужно возвести {b2}, чтобы получить b.",
                blankSlots = listOf(
                    DigitalBlankSlot("b1", "выбрать", listOf("показатель степени", "множитель")),
                    DigitalBlankSlot("b2", "выбрать", listOf("основание a", "число 1"))
                ),
                referenceAnswer = DigitalAnswer.FillBlanks(mapOf("b1" to "показатель степени", "b2" to "основание a"))
            ),
            DigitalQuestion(
                id = "$assignmentId-q8", index = 7, type = DigitalQuestionType.TEXT_INPUT,
                prompt = "Кратко укажите область допустимых значений (ОДЗ) для функции y = log_3(x):",
                blocks = listOf(
                    DigitalContentBlock.TableBlock(
                        headers = listOf("Функция", "Аргумент"),
                        rows = listOf(listOf("y = log_3(x)", "x > 0"))
                    )
                ),
                referenceAnswer = DigitalAnswer.Text("x > 0")
            )
        )
    }
}
