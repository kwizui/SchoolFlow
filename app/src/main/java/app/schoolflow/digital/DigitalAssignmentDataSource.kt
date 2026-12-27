package app.schoolflow.digital

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Abstraction for loading normalized digital assignments (ЦДЗ / interactive materials)
 * and executing authorized МЭШ ЦДЗ attempt lifecycle operations.
 */
interface DigitalAssignmentDataSource {
    suspend fun loadForHomework(
        task: HomeworkEntity,
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        targetAssignmentId: String? = null
    ): Result<DigitalAssignment>

    suspend fun loadLiveChallengeMetadata(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<DigitalAssignment> = Result.success(assignment)

    suspend fun startOrResumeAttempt(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<Pair<Long, List<DigitalQuestion>>> =
        Result.failure(UnsupportedOperationException("Онлайн-запуск недоступен для данного источника."))

    suspend fun submitTaskAnswer(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long,
        question: DigitalQuestion,
        answer: DigitalAnswer
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Отправка ответа недоступна."))

    suspend fun completeAttempt(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Завершение попытки недоступно."))

    suspend fun fetchOfficialResult(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long
    ): Result<DigitalOfficialAttemptSummary> =
        Result.failure(UnsupportedOperationException("Официальные результаты недоступны."))

    suspend fun fetchAttemptHistory(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<List<DigitalHistoryEntry>> = Result.success(emptyList())

    suspend fun downloadMediaBytes(ownerKey: String, url: String): ByteArray? = null

    suspend fun classifyMaterialContent(
        ownerKey: String,
        material: StudyMaterialEntity,
        session: DigitalAssignmentSession? = null
    ): app.schoolflow.digital.engine.CdzContentClassification =
        app.schoolflow.digital.engine.CdzContentClassifier.classifyLocal(material, session)

    fun summarizeAllGrouped(
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        sessions: Map<String, DigitalAssignmentSession>
    ): Map<String, List<DigitalAssignmentSummary>> =
        summarizeAll(data, materials, sessions).mapValues { listOf(it.value) }

    fun summarizeAll(
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        sessions: Map<String, DigitalAssignmentSession>
    ): Map<String, DigitalAssignmentSummary>
}

@Singleton
class DefaultDigitalAssignmentDataSource private constructor(
    private val meshClient: MeshCdzApiClient?,
    private val coordinator: app.schoolflow.digital.engine.CdzRequestCoordinator,
    @Suppress("UNUSED_PARAMETER") marker: Int
) : DigitalAssignmentDataSource {

    @Inject
    constructor(meshClient: MeshCdzApiClient) : this(
        meshClient = meshClient,
        coordinator = app.schoolflow.digital.engine.CdzRequestCoordinator(),
        marker = 0
    )

    // Secondary no-arg constructor kept for standalone JVM tests referencing 2.3.0 signature.
    constructor() : this(null, app.schoolflow.digital.engine.CdzRequestCoordinator(), 0)

    override suspend fun loadForHomework(
        task: HomeworkEntity,
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        targetAssignmentId: String?
    ): Result<DigitalAssignment> = runCatching {
        val linkedMaterials = materials.filter { it.homeworkId == task.id }
        DigitalAssignmentMapper.mapFromHomework(
            task = task,
            data = data,
            materials = linkedMaterials,
            targetAssignmentId = targetAssignmentId
        )
    }

    override suspend fun loadLiveChallengeMetadata(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<DigitalAssignment> {
        if (!DigitalEducationFlags.LIVE_MESH_CDZ_ENABLED) {
            return Result.success(assignment)
        }
        val client = meshClient ?: return Result.success(assignment)
        if (app.schoolflow.digital.engine.CdzNormalizer.isInformationalStudyMaterial(
                statusText = assignment.officialStatusText,
                url = assignment.resolvedLaunchUrl.ifBlank { assignment.officialUrl },
                challengeId = assignment.challengeId,
                isFizikonExternal = assignment.isFizikonExternal
            )
        ) {
            return Result.success(
                assignment.copy(
                    sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
                    providerNote = "Учебный материал для изучения — интерактивный тест отсутствует."
                )
            )
        }
        val canResolveLive = assignment.sourceKind == DigitalSourceKind.MESH_LIVE ||
            (assignment.sourceKind == DigitalSourceKind.OFFICIAL_LINK_ONLY &&
                !assignment.isFizikonExternal &&
                (assignment.materialUuid.isNotBlank() || assignment.officialUrl.isBlank() || assignment.homeworkEntryStudentId != null))
        if (!canResolveLive) {
            return Result.success(assignment)
        }
        val coalesceKey = "meta|$ownerKey|${assignment.id}"
        return coordinator.coalesce(coalesceKey, assignmentId = assignment.id) {
            coordinator.withTransientRetry(assignmentId = assignment.id, operation = "metadata") {
                loadLiveChallengeMetadataOnce(ownerKey, assignment, client)
            }
        }
    }

    private suspend fun loadLiveChallengeMetadataOnce(
        ownerKey: String,
        assignment: DigitalAssignment,
        client: MeshCdzApiClient
    ): Result<DigitalAssignment> {
        return try {
            var candidateUrl = assignment.resolvedLaunchUrl.ifBlank { assignment.officialUrl }
            if (candidateUrl.isBlank() || MeshCdzApiClient.challengeOf(candidateUrl) == null) {
                val discovered = client.resolveHomeworkMaterialLaunchUrl(
                    ownerKey = ownerKey,
                    materialUuid = assignment.materialUuid,
                    homeworkEntryId = assignment.homeworkEntryId,
                    homeworkEntryStudentId = assignment.homeworkEntryStudentId,
                    officialUrl = candidateUrl,
                    dueEpochDay = assignment.dueEpochDay
                )
                if (!discovered.isNullOrBlank()) {
                    candidateUrl = discovered
                }
            }
            if (candidateUrl.isBlank()) {
                return Result.failure(
                    MeshCdzUnsupportedExternalException(
                        "Ссылка запуска для этого материала пока недоступна. Попробуйте открыть его на официальном сайте МЭШ.",
                        assignment.officialUrl
                    )
                )
            }
            val resolvedUrl = if (MeshCdzApiClient.challengeOf(candidateUrl) != null &&
                !MeshCdzApiClient.isLauncherUrl(candidateUrl)
            ) {
                candidateUrl
            } else {
                client.resolveNativeTargetUrl(ownerKey, candidateUrl)
            }
            if (resolvedUrl.isNullOrBlank()) {
                // Never disguise unresolved CMS/study links as EMPTY_MATERIALS!
                val cmsUuid = assignment.materialUuid.ifBlank {
                    MeshCdzApiClient.extractMaterialUuidFromUrl(candidateUrl).orEmpty()
                }
                if (cmsUuid.isNotBlank()) {
                    val meta = client.materialMetadata(ownerKey, cmsUuid)
                    if (meta != null) {
                        val summary = app.schoolflow.digital.engine.CdzNormalizer.extractCmsMaterialMeta(meta)
                        if (summary.challengeId.isNotBlank()) {
                            return loadLiveChallengeMetadataOnce(
                                ownerKey,
                                assignment.copy(
                                    challengeId = summary.challengeId,
                                    resolvedLaunchUrl = "${MeshCdzSessionManager.EOM_BASE}/exam/challenge/${summary.challengeId}"
                                ),
                                client
                            )
                        }
                        if (!summary.isInteractiveTest) {
                            return Result.success(
                                assignment.copy(
                                    sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
                                    resolvedLaunchUrl = candidateUrl,
                                    officialUrl = assignment.officialUrl.ifBlank { candidateUrl },
                                    providerNote = "Учебный материал для изучения — интерактивный тест отсутствует."
                                )
                            )
                        }
                    }
                }
                return Result.failure(
                    MeshCdzUnsupportedExternalException(
                        "Не удалось определить нативный тест по этой ссылке. Откройте материал в SchoolFlow или официальном браузере.",
                        candidateUrl
                    )
                )
            }
            if (MeshCdzApiClient.isFizikonUrl(resolvedUrl)) {
                return Result.success(
                    assignment.copy(
                        sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
                        isFizikonExternal = true,
                        resolvedLaunchUrl = resolvedUrl,
                        officialUrl = assignment.officialUrl.ifBlank { resolvedUrl },
                        providerNote = "Внешний интерактивный модуль «Облако знаний» (Fizikon) не поддерживается нативно — откройте его во встроенном окне или официальном браузере."
                    )
                )
            }
            val challengeId = MeshCdzApiClient.challengeOf(resolvedUrl)
                ?: return Result.success(
                    assignment.copy(
                        sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
                        resolvedLaunchUrl = resolvedUrl,
                        officialUrl = assignment.officialUrl.ifBlank { resolvedUrl },
                        providerNote = "Формат материала не содержит нативного теста МЭШ. Откройте задание во встроенном окне или официальном браузере."
                    )
                )

            // Ensure authorized EOM session without auto-starting any server attempt!
            client.ensureSession(ownerKey, resolvedUrl)
            val info = client.challengeInfo(ownerKey, challengeId, resolvedUrl)
            val attemptCount = (info["number_of_attempt"] as? JsonPrimitive)?.intOrNull ?: 0
            val allowedTries = (info["allowed_tries"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0
            val lastAttemptId = (info["last_attempt_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0L }
                ?: (info["last_attempt_id"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
            val reportedQuestionCount = listOf("tasks_count", "task_count", "questions_count", "question_count", "amount_tasks")
                .firstNotNullOfOrNull { key ->
                    (info[key] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
                }
            val history = runCatching {
                MeshCdzParser.parseHistoryEntries(client.attemptHistory(ownerKey, challengeId, resolvedUrl))
            }.getOrDefault(emptyList())
            val officialSummary = if (lastAttemptId != null) {
                runCatching {
                    val raw = client.attemptResult(ownerKey, challengeId, lastAttemptId, resolvedUrl)
                    MeshCdzParser.parseOfficialAttemptResult(challengeId, lastAttemptId, raw)
                }.getOrNull()
            } else null

            Result.success(
                assignment.copy(
                    sourceKind = DigitalSourceKind.MESH_LIVE,
                    challengeId = challengeId,
                    resolvedLaunchUrl = resolvedUrl,
                    officialUrl = assignment.officialUrl.ifBlank { resolvedUrl },
                    attemptCount = attemptCount,
                    allowedTries = allowedTries,
                    lastAttemptId = lastAttemptId,
                    attemptHistory = history,
                    officialAttempt = officialSummary,
                    officialCompleted = assignment.officialCompleted || officialSummary?.completedAt != null,
                    declaredQuestionCount = reportedQuestionCount ?: assignment.declaredQuestionCount,
                    requiresEomAuth = false,
                    providerNote = "Задание готово к прохождению. Попытка начнётся только после вашего нажатия."
                )
            )
        } catch (authErr: MeshCdzAuthRequiredException) {
            Result.success(
                assignment.copy(
                    requiresEomAuth = true,
                    providerNote = authErr.message ?: "Требуется авторизация в Библиотеке МЭШ."
                )
            )
        } catch (err: Exception) {
            Result.failure(err)
        }
    }

    override suspend fun startOrResumeAttempt(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<Pair<Long, List<DigitalQuestion>>> {
        val client = meshClient
            ?: return Result.failure(MeshCdzException("Клиент МЭШ ЦДЗ недоступен."))
        val pageUrl = assignment.resolvedLaunchUrl.ifBlank { assignment.officialUrl }
        val challengeId = assignment.challengeId.ifBlank { MeshCdzApiClient.challengeOf(pageUrl).orEmpty() }
        if (challengeId.isBlank()) {
            return Result.failure(MeshCdzInvalidLaunchLinkException("Не удалось открыть задание. Обновите домашнее задание."))
        }
        return runCatching {
            val attemptJson = try {
                client.startAttempt(ownerKey, challengeId, pageUrl, allowEmptyFallback = true)
            } catch (stale: MeshCdzInvalidLaunchLinkException) {
                // Refresh signed launch URL once if link expired (matching MESH Expressive)
                val freshCandidate = client.resolveHomeworkMaterialLaunchUrl(
                    ownerKey = ownerKey,
                    materialUuid = assignment.materialUuid,
                    homeworkEntryId = assignment.homeworkEntryId,
                    homeworkEntryStudentId = assignment.homeworkEntryStudentId,
                    officialUrl = assignment.officialUrl,
                    dueEpochDay = assignment.dueEpochDay
                )
                val freshResolved = freshCandidate?.let { client.resolveNativeTargetUrl(ownerKey, it) }
                if (freshResolved.isNullOrBlank()) throw stale
                val freshChallenge = MeshCdzApiClient.challengeOf(freshResolved) ?: challengeId
                client.startAttempt(ownerKey, freshChallenge, freshResolved, allowEmptyFallback = true)
            }
            val attemptId = MeshCdzParser.extractAttemptId(attemptJson)
            if (attemptId <= 0L) throw MeshCdzParseException("Не удалось открыть попытку. Попробуйте ещё раз.")
            val questions = MeshCdzParser.parseAttemptTasks(attemptJson, fallbackLaunchUrl = pageUrl)
            if (questions.isEmpty()) throw MeshCdzEmptyMaterialsException("В попытке ЦДЗ нет доступных заданий.")
            if (questions.none { it.isSupportedInteractive() }) {
                throw MeshCdzUnsupportedExternalException("Формат задания пока не поддерживается.", pageUrl)
            }
            attemptId to questions
        }
    }

    override suspend fun submitTaskAnswer(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long,
        question: DigitalQuestion,
        answer: DigitalAnswer
    ): Result<Unit> {
        val client = meshClient
            ?: return Result.failure(MeshCdzException("Не удалось сохранить ответ. Попробуйте ещё раз."))
        val taskId = question.meshTaskId
            ?: return Result.failure(MeshCdzException("Не удалось отправить ответ для этого вопроса."))
        val payload = MeshCdzParser.serializeAnswer(question, answer)
            ?: return Result.failure(MeshCdzException("Этот тип ответа пока нельзя отправить автоматически."))
        val pageUrl = assignment.resolvedLaunchUrl.ifBlank { assignment.officialUrl }
        return runCatching {
            client.sendAnswer(ownerKey, taskId, attemptId, payload, pageUrl)
        }
    }

    override suspend fun completeAttempt(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<Unit> {
        val client = meshClient
            ?: return Result.failure(MeshCdzException("Клиент МЭШ ЦДЗ недоступен."))
        val pageUrl = assignment.resolvedLaunchUrl.ifBlank { assignment.officialUrl }
        val challengeId = assignment.challengeId.ifBlank { MeshCdzApiClient.challengeOf(pageUrl).orEmpty() }
        if (challengeId.isBlank()) {
            return Result.failure(MeshCdzInvalidLaunchLinkException("Не удалось открыть задание. Обновите домашнее задание."))
        }
        return runCatching {
            client.completeAttempt(ownerKey, challengeId, pageUrl)
        }
    }

    override suspend fun fetchOfficialResult(
        ownerKey: String,
        assignment: DigitalAssignment,
        attemptId: Long
    ): Result<DigitalOfficialAttemptSummary> {
        val client = meshClient
            ?: return Result.failure(MeshCdzException("Клиент МЭШ ЦДЗ недоступен."))
        val pageUrl = assignment.resolvedLaunchUrl.ifBlank { assignment.officialUrl }
        val challengeId = assignment.challengeId.ifBlank { MeshCdzApiClient.challengeOf(pageUrl).orEmpty() }
        if (challengeId.isBlank() || attemptId <= 0L) {
            return Result.failure(MeshCdzException("Недостаточно данных для загрузки официального результата."))
        }
        return runCatching {
            val raw = client.attemptResult(ownerKey, challengeId, attemptId, pageUrl)
            MeshCdzParser.parseOfficialAttemptResult(challengeId, attemptId, raw)
        }
    }

    override suspend fun fetchAttemptHistory(
        ownerKey: String,
        assignment: DigitalAssignment
    ): Result<List<DigitalHistoryEntry>> {
        val client = meshClient
            ?: return Result.success(emptyList())
        val pageUrl = assignment.resolvedLaunchUrl.ifBlank { assignment.officialUrl }
        val challengeId = assignment.challengeId.ifBlank { MeshCdzApiClient.challengeOf(pageUrl).orEmpty() }
        if (challengeId.isBlank()) return Result.success(emptyList())
        return runCatching {
            MeshCdzParser.parseHistoryEntries(client.attemptHistory(ownerKey, challengeId, pageUrl))
        }
    }

    override suspend fun downloadMediaBytes(ownerKey: String, url: String): ByteArray? =
        meshClient?.downloadAuthorizedImageBytes(ownerKey, url)

    override suspend fun classifyMaterialContent(
        ownerKey: String,
        material: StudyMaterialEntity,
        session: DigitalAssignmentSession?
    ): app.schoolflow.digital.engine.CdzContentClassification {
        val fp = app.schoolflow.digital.engine.CdzContentClassifier.fingerprint(material)
        val local = app.schoolflow.digital.engine.CdzContentClassifier.classifyLocal(material, session)
        if (local !is app.schoolflow.digital.engine.CdzContentClassification.Loading) {
            return local
        }
        val client = meshClient ?: return local
        val url = material.url.trim()
        val derived = MeshCdzApiClient.derivePageUrl(url) ?: url
        val challengeId = MeshCdzApiClient.challengeOf(derived)
        val cmsUuid = MeshCdzApiClient.extractMaterialUuidFromUrl(derived)
            ?: MeshCdzApiClient.extractMaterialUuidFromExternalId(material.externalId)

        return try {
            // 1. Direct challenge URL: inspect read-only /info without starting any attempt.
            if (!challengeId.isNullOrBlank()) {
                client.ensureSession(ownerKey, derived)
                val info = client.challengeInfo(ownerKey, challengeId, derived)
                val res = app.schoolflow.digital.engine.CdzContentClassifier.classifyJsonPayload(
                    json = info,
                    sourceUrl = derived,
                    fallbackStatus = material.status,
                    contentFingerprint = fp
                )
                return res
            }

            // 2. CMS material UUID: inspect full structured metadata strictly via /cms/api/v5/materials/{uuid}.
            if (!cmsUuid.isNullOrBlank()) {
                val meta = client.materialMetadataStrict(ownerKey, cmsUuid)
                val classified = app.schoolflow.digital.engine.CdzContentClassifier.classifyJsonPayload(
                    json = meta,
                    sourceUrl = derived.ifBlank { url },
                    fallbackStatus = material.status,
                    contentFingerprint = fp
                )
                // If CMS metadata references a challenge ID without inline questions, fetch read-only /info.
                val refChallenge = when (classified) {
                    is app.schoolflow.digital.engine.CdzContentClassification.Unsupported ->
                        if (classified.rawType == "challenge_ref") {
                            app.schoolflow.digital.engine.CdzNormalizer.extractCmsMaterialMeta(meta).challengeId
                        } else ""
                    else -> ""
                }
                if (refChallenge.isNotBlank()) {
                    val chUrl = "${MeshCdzSessionManager.EOM_BASE}/exam/challenge/$refChallenge"
                    client.ensureSession(ownerKey, chUrl)
                    val info = client.challengeInfo(ownerKey, refChallenge, chUrl)
                    val chClass = app.schoolflow.digital.engine.CdzContentClassifier.classifyJsonPayload(
                        json = info,
                        sourceUrl = chUrl,
                        fallbackStatus = material.status,
                        contentFingerprint = fp
                    )
                    // Preserve theory if CMS metadata itself contained theory blocks + challenge ref.
                    if (chClass is app.schoolflow.digital.engine.CdzContentClassification.Interactive) {
                        val hasMetaTheory = meta.containsKey("description") || meta.containsKey("theory") ||
                            meta.containsKey("contents") || meta.containsKey("materials")
                        val metaSummary = app.schoolflow.digital.engine.CdzNormalizer.extractCmsMaterialMeta(meta)
                        if (hasMetaTheory && metaSummary.type !in setOf("test_specification", "homework_test", "challenge", "exam")) {
                            return app.schoolflow.digital.engine.CdzContentClassification.Mixed(
                                questionCount = chClass.questionCount,
                                parsedQuestions = chClass.parsedQuestions,
                                challengeId = refChallenge,
                                sourceUrl = chUrl,
                                contentUrl = url,
                                contentFingerprint = fp
                            )
                        }
                    }
                    return chClass
                }
                return classified
            }

            // 3. Fallback: try resolving native target URL cleanly without starting attempts.
            val resolved = if (url.isNotBlank()) client.resolveNativeTargetUrl(ownerKey, url) else null
            if (resolved.isNullOrBlank()) {
                return app.schoolflow.digital.engine.CdzContentClassification.Unsupported(
                    reason = "Не удалось определить структуру материала.",
                    externalUrl = url,
                    rawType = material.materialType,
                    contentFingerprint = fp
                )
            }
            if (MeshCdzApiClient.isFizikonUrl(resolved)) {
                return app.schoolflow.digital.engine.CdzContentClassification.Unsupported(
                    reason = "Внешний интерактивный модуль «Облако знаний» (Fizikon) не поддерживается нативно.",
                    externalUrl = resolved,
                    rawType = "fizikon",
                    contentFingerprint = fp
                )
            }
            val resolvedChallenge = MeshCdzApiClient.challengeOf(resolved)
            if (!resolvedChallenge.isNullOrBlank()) {
                client.ensureSession(ownerKey, resolved)
                val info = client.challengeInfo(ownerKey, resolvedChallenge, resolved)
                return app.schoolflow.digital.engine.CdzContentClassifier.classifyJsonPayload(
                    json = info,
                    sourceUrl = resolved,
                    fallbackStatus = material.status,
                    contentFingerprint = fp
                )
            }
            app.schoolflow.digital.engine.CdzContentClassification.Unsupported(
                reason = "Формат материала не содержит поддерживаемых интерактивных заданий.",
                externalUrl = resolved,
                rawType = material.materialType,
                contentFingerprint = fp
            )
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (unsup: MeshCdzUnsupportedExternalException) {
            app.schoolflow.digital.engine.CdzContentClassification.Unsupported(
                reason = unsup.message ?: "Формат материала не поддерживается нативно.",
                externalUrl = unsup.externalUrl.ifBlank { url },
                rawType = material.materialType,
                contentFingerprint = fp
            )
        } catch (err: Throwable) {
            app.schoolflow.digital.engine.CdzContentClassifier.classifyError(err, contentFingerprint = fp)
        }
    }

    override fun summarizeAllGrouped(
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        sessions: Map<String, DigitalAssignmentSession>
    ): Map<String, List<DigitalAssignmentSummary>> {
        val grouped = materials.filter { it.homeworkId != null }.groupBy { it.homeworkId!! }
        val result = linkedMapOf<String, List<DigitalAssignmentSummary>>()
        for (task in data.homework) {
            if (task.archived) continue
            val taskMaterials = grouped[task.id].orEmpty()
            val summaries = DigitalAssignmentMapper.buildSummaries(
                task = task,
                subjectName = data.subject(task.subjectId)?.name.orEmpty(),
                materials = taskMaterials,
                sessions = sessions
            ).filter(DigitalAssignmentMapper::isAvailableForList)
            if (summaries.isNotEmpty()) {
                result[task.id] = summaries
            }
        }
        return result
    }

    override fun summarizeAll(
        data: SchoolData,
        materials: List<StudyMaterialEntity>,
        sessions: Map<String, DigitalAssignmentSession>
    ): Map<String, DigitalAssignmentSummary> =
        summarizeAllGrouped(data, materials, sessions).mapNotNull { (k, v) -> v.firstOrNull()?.let { k to it } }.toMap()
}
