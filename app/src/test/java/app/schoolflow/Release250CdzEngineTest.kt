package app.schoolflow

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.SessionDiagnostics
import app.schoolflow.digital.DefaultDigitalAssignmentDataSource
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalContentBlock
import app.schoolflow.digital.DigitalMaterialLoadState
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.FormatValidationResult
import app.schoolflow.digital.MeshCdzApiClient
import app.schoolflow.digital.MeshCdzEmptyMaterialsException
import app.schoolflow.digital.MeshCdzNetworkException
import app.schoolflow.digital.MeshCdzServiceUnavailableException
import app.schoolflow.digital.MeshCdzSessionManager
import app.schoolflow.digital.MeshCdzTokenSource
import app.schoolflow.digital.MeshCdzUnsupportedExternalException
import app.schoolflow.digital.engine.CdzAnswerValidator
import app.schoolflow.digital.engine.CdzDiagnosticStage
import app.schoolflow.digital.engine.CdzDiagnostics
import app.schoolflow.digital.engine.CdzError
import app.schoolflow.digital.engine.CdzErrorHandler
import app.schoolflow.digital.engine.CdzEvent
import app.schoolflow.digital.engine.CdzFormatSupportLevel
import app.schoolflow.digital.engine.CdzMaterialKind
import app.schoolflow.digital.engine.CdzNormalizer
import app.schoolflow.digital.engine.CdzParseResult
import app.schoolflow.digital.engine.CdzParser
import app.schoolflow.digital.engine.CdzProgressManager
import app.schoolflow.digital.engine.CdzQuestionCategory
import app.schoolflow.digital.engine.CdzQuestionTypeHandler
import app.schoolflow.digital.engine.CdzRequestCoordinator
import app.schoolflow.digital.engine.CdzState
import app.schoolflow.digital.engine.CdzStateMachine
import app.schoolflow.digital.engine.CdzStateStore
import app.schoolflow.digital.engine.CdzTypeRegistry
import app.schoolflow.digital.engine.toCdzAssignment
import app.schoolflow.digital.engine.toLegacyQuestion
import app.schoolflow.digital.isSupportedInteractive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class Release250CdzEngineTest {

    @Before
    fun setUp() {
        SessionDiagnostics.clear()
        SessionDiagnostics.logcatEnabled = false
        RequestCoordinator.shared.clearRestrictionsForTests()
    }

    @Test
    fun versionIs25AlphaV83() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun parserReadsAnonymizedFixtureIncludingEmbeddedTableAndUnknownFormatWithoutCrash() {
        val raw = javaClass.classLoader!!.getResourceAsStream("cdz/attempt_mixed_anonymized.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val json = Json.parseToJsonElement(raw).jsonObject
        val result = CdzParser.default.parseAttempt(json, "https://uchebnik.mos.ru/exam/challenge/999", "cdz:test")
        assertTrue(result is CdzParseResult.Success)
        val ok = result as CdzParseResult.Success
        assertEquals(900001L, ok.attemptId)
        assertEquals(4, ok.questions.size)
        assertTrue("Unknown type must be recorded", "answer/future_experimental_widget" in ok.unsupportedRawTypes)

        // Single choice
        val q1 = ok.questions[0]
        assertEquals(CdzQuestionCategory.SINGLE_CHOICE, q1.category)
        assertEquals(2, q1.options.size)
        assertTrue(q1.isInteractive)

        // Numeric with embedded content/table inside question_elements
        val q2 = ok.questions[1]
        assertEquals(CdzQuestionCategory.NUMERIC_INPUT, q2.category)
        val legacyQ2 = q2.toLegacyQuestion()
        val table = legacyQ2.blocks.filterIsInstance<DigitalContentBlock.TableBlock>().singleOrNull()
        assertNotNull("Embedded content/table must be preserved", table)
        assertEquals(listOf("t", "s"), table!!.headers)
        assertEquals(listOf(listOf("2", "10")), table.rows)

        // Fill blanks keeps separate instruction prompt visible
        val q3 = ok.questions[2]
        assertEquals(CdzQuestionCategory.FILL_BLANKS, q3.category)
        assertFalse(q3.blankTemplateReplacesPrompt)
        assertEquals("Заполните пропуск в предложении:", q3.prompt)

        // Unknown format degrades gracefully
        val q4 = ok.questions[3]
        assertEquals(CdzQuestionCategory.UNKNOWN, q4.category)
        assertFalse(q4.isInteractive)
    }

    @Test
    fun typeRegistrySupportsExtensibilityWithoutModifyingEngine() {
        val customHandler = object : CdzQuestionTypeHandler {
            override val id = "custom_slider"
            override val category = CdzQuestionCategory.NUMERIC_INPUT
            override val legacyType = DigitalQuestionType.NUMERIC_INPUT
            override val rawTypeIds = setOf("answer/custom_slider")
            override val supportLevel = CdzFormatSupportLevel.CONFIRMED
            override fun isSupportedInteractive(question: DigitalQuestion) = true
            override fun validate(question: DigitalQuestion, answer: DigitalAnswer) = FormatValidationResult(true)
        }
        val extended = CdzTypeRegistry.default.register(customHandler)
        assertEquals(CdzQuestionCategory.UNKNOWN, CdzTypeRegistry.default.mapCategory("answer/custom_slider"))
        assertEquals(CdzQuestionCategory.NUMERIC_INPUT, extended.mapCategory("answer/custom_slider"))
        assertEquals(CdzFormatSupportLevel.CONFIRMED, extended.supportLevelForRawType("answer/custom_slider"))
        assertTrue(
            CdzAnswerValidator(extended).validateFormat(
                DigitalQuestion(id = "cs1", type = DigitalQuestionType.NUMERIC_INPUT, meshAnswerType = "answer/custom_slider"),
                DigitalAnswer.Numeric("42")
            ).isValid
        )
    }

    @Test
    fun normalizerDistinguishesInformationalLearnMaterialsFromInteractiveChallenges() {
        val hw = HomeworkEntity(
            id = "hw-hist", subjectId = "hist",
            dueDay = LocalDate.of(2026, 12, 24).toEpochDay(),
            text = "п. 16-17"
        )
        val learnMat = StudyMaterialEntity(
            id = "m-learn", accountId = "acc-1", ownerKey = "local",
            homeworkId = hw.id, subjectId = "hist", subjectName = "История",
            externalId = "assigned:10:learn", title = "Россия в конце XVI века",
            materialType = StudyMaterialType.CDZ.name, status = "Изучить",
            url = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch"
        )
        val challengeMat = learnMat.copy(
            id = "m-chal", externalId = "assigned:10:chal", title = "Тест по биологии",
            status = "Пройти",
            url = "https://uchebnik.mos.ru/exam/challenge/77777"
        )
        val learnSummary = DigitalAssignmentMapper.buildSummary(hw, "История", listOf(learnMat), null)!!
        assertTrue(learnSummary.isInformationalMaterial)
        assertEquals(DigitalSourceKind.OFFICIAL_LINK_ONLY, learnSummary.sourceKind)
        assertFalse(learnSummary.canLaunchPassage)
        assertFalse(DigitalAssignmentMapper.isAvailableForList(learnSummary))
        assertTrue(DigitalAssignmentMapper.isOfficialOriginalOnly(learnSummary))

        val challengeSummary = DigitalAssignmentMapper.buildSummary(hw, "Биология", listOf(challengeMat), null)!!
        assertFalse(challengeSummary.isInformationalMaterial)
        assertEquals(DigitalSourceKind.MESH_LIVE, challengeSummary.sourceKind)
        assertTrue(DigitalAssignmentMapper.isAvailableForList(challengeSummary))

        assertEquals(
            CdzMaterialKind.INFORMATIONAL_MATERIAL,
            CdzNormalizer.classifyMaterialKind("Изучить", learnMat.url)
        )
        assertEquals(
            CdzMaterialKind.INTERACTIVE_CHALLENGE,
            CdzNormalizer.classifyMaterialKind("Пройти", challengeMat.url)
        )
        assertEquals(
            CdzMaterialKind.CMS_INTERACTIVE,
            CdzNormalizer.classifyMaterialKind("Пройти", learnMat.url)
        )
    }

    @Test
    fun stateMachineEnforcesEpochGuardsDuplicateSubmitGuardAndNeverTurnsErrorsIntoEmpty() {
        val store = CdzStateStore()
        store.dispatch(CdzEvent.LoadStarted("cdz:1", sessionEpoch = 2L))
        assertTrue(store.state.value is CdzState.Loading)

        // Stale event from epoch 1 is ignored.
        store.dispatch(CdzEvent.LoadFailed("cdz:1", sessionEpoch = 1L, error = CdzError.Network()))
        assertTrue(store.state.value is CdzState.Loading)

        // Network error NEVER becomes EmptyAssignment.
        store.dispatch(CdzEvent.LoadFailed("cdz:1", sessionEpoch = 2L, error = CdzError.Network()))
        assertTrue(store.state.value is CdzState.NetworkError)
        assertEquals(DigitalMaterialLoadState.NETWORK_ERROR, CdzStateMachine.toLegacyLoadState(store.state.value))

        // Ready -> InProgress -> Validating -> duplicate SubmitStarted ignored -> SubmitFailed preserves InProgress.
        store.dispatch(CdzEvent.LoadedReady("cdz:1", sessionEpoch = 2L, interactiveCount = 5))
        assertTrue(store.state.value is CdzState.Ready)
        store.dispatch(CdzEvent.ProgressChanged("cdz:1", sessionEpoch = 2L, answeredCount = 3, totalCount = 5))
        assertTrue(store.state.value is CdzState.InProgress)
        store.dispatch(CdzEvent.SubmitStarted("cdz:1", sessionEpoch = 2L, totalCount = 5))
        assertTrue(store.state.value is CdzState.Validating)
        store.dispatch(CdzEvent.SubmitStarted("cdz:1", sessionEpoch = 2L, totalCount = 5))
        assertTrue(store.state.value is CdzState.Validating)
        store.dispatch(CdzEvent.SubmitFailed("cdz:1", sessionEpoch = 2L, error = CdzError.ServiceUnavailable(503), answeredCount = 3, totalCount = 5))
        val backToProgress = store.state.value as CdzState.InProgress
        assertEquals(3, backToProgress.answeredCount)

        // Transient error while in progress preserves InProgress state.
        store.dispatch(
            CdzEvent.LoadFailed("cdz:1", sessionEpoch = 2L, error = CdzError.Network(), preserveInProgress = true, answeredCount = 3, totalCount = 5)
        )
        assertTrue(store.state.value is CdzState.InProgress)
    }

    @Test
    fun requestCoordinatorCoalescesRetries5xxAndStopsImmediatelyOn429Or403() = runBlocking {
        val rc = RequestCoordinator()
        val coord = CdzRequestCoordinator(maxRetries = 2, baseBackoffMs = 1L, delayFn = {}, sharedCoordinator = rc)

        // Coalesce 5 parallel calls into 1 execution.
        val calls = AtomicInteger(0)
        val results = (1..5).map {
            async {
                coord.coalesce("meta|local|cdz:1") {
                    calls.incrementAndGet()
                    delay(40)
                    Result.success("ok")
                }
            }
        }.awaitAll()
        assertEquals(1, calls.get())
        assertTrue(results.all { it.getOrNull() == "ok" })

        // Transient 503 retries up to maxRetries then succeeds.
        val retryCalls = AtomicInteger(0)
        val retryRes = coord.withTransientRetry(assignmentId = "cdz:1") {
            if (retryCalls.incrementAndGet() < 3) Result.failure(MeshCdzServiceUnavailableException(503, "down"))
            else Result.success("recovered")
        }
        assertEquals("recovered", retryRes.getOrNull())
        assertEquals(3, retryCalls.get())

        // HTTP 429 is NOT retryable!
        assertFalse(CdzErrorHandler.isRetryable(MeshCdzServiceUnavailableException(429, "rate limited")))
        val rlCalls = AtomicInteger(0)
        val rlRes = coord.withTransientRetry<String>(assignmentId = "cdz:1") {
            rlCalls.incrementAndGet()
            Result.failure(MeshCdzServiceUnavailableException(429, "rate limited"))
        }
        assertTrue(rlRes.isFailure)
        assertEquals(1, rlCalls.get())

        // Active shared backoff blocks request immediately without invoking block.
        rc.recordRateLimit("uchebnik.mos.ru", "120")
        val blockedCalls = AtomicInteger(0)
        val blocked = coord.withTransientRetry<String>(assignmentId = "cdz:1", hostOrUrl = "https://uchebnik.mos.ru/exam/") {
            blockedCalls.incrementAndGet()
            Result.success("should-not-run")
        }
        assertTrue(blocked.isFailure)
        assertEquals(0, blockedCalls.get())

        // IOException is retryable up to maxRetries + 1.
        rc.clearRestrictionsForTests()
        val ioCalls = AtomicInteger(0)
        coord.withTransientRetry<String> {
            ioCalls.incrementAndGet()
            Result.failure(MeshCdzNetworkException("offline", IOException("reset")))
        }
        assertEquals(3, ioCalls.get())
    }

    @Test
    fun dataSourceNeverDisguisesUnresolvedCmsLinkAsEmptyAndResolvesInformationalCleanly() = runBlocking {
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val (code, body) = when {
                    path.contains("/acl/api/session/") -> 200 to """{"accessTokenEom":"eyJhbGciOiJIUzI1NiJ9.eyJ1c3IiOiIxIn0.sig12345678901234567890","profileId":"100"}"""
                    path.contains("/cms/materials/") -> 403 to "forbidden"
                    path.contains("/cms/api/v5/materials/") -> 200 to """{"title":"Конспект","type":"lesson_material","type_name":"Материал"}"""
                    else -> 404 to "{}"
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("M")
                    .body(body.toResponseBody()).build()
            }.build()
        val tokenSource = object : MeshCdzTokenSource {
            override suspend fun acquire(ownerKey: String, forceRefresh: Boolean, failedToken: String?) =
                Result.success(
                    app.schoolflow.data.DiaryAccountEntity(id = "a1", providerId = "mesh", displayName = "У", externalStudentId = "100") to
                        app.schoolflow.diary.DiaryOAuthTokens(app.schoolflow.diary.DiaryProviderId.MESH, "tok-12345678901234567890")
                )
        }
        val sessionMgr = MeshCdzSessionManager(http, tokenSource, "https://school.mos.ru", "https://uchebnik.mos.ru")
        val apiClient = MeshCdzApiClient(http, sessionMgr, "https://uchebnik.mos.ru", "https://school.mos.ru")
        val ds = DefaultDigitalAssignmentDataSource(apiClient)

        // 1. Informational 'Изучить' returns OFFICIAL_LINK_ONLY cleanly, never EMPTY.
        val learnAssign = DigitalAssignment(
            id = "cdz:learn", homeworkId = "hw1", materialExternalId = "assigned:1",
            subjectId = "hist", subjectName = "История", title = "Конспект",
            sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
            officialUrl = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch",
            materialUuid = "11111111-2222-3333-4444-555555555555",
            officialStatusText = "Изучить"
        )
        val learnRes = ds.loadLiveChallengeMetadata("local", learnAssign).getOrThrow()
        assertEquals(DigitalSourceKind.OFFICIAL_LINK_ONLY, learnRes.sourceKind)

        // 2. 'Пройти' CMS link where /cms/api/v5/materials returns non-test material -> informational, NOT EMPTY!
        val cmsRes = ds.loadLiveChallengeMetadata(
            "local",
            learnAssign.copy(id = "cdz:cms", sourceKind = DigitalSourceKind.MESH_LIVE, officialStatusText = "Пройти")
        ).getOrThrow()
        assertEquals(DigitalSourceKind.OFFICIAL_LINK_ONLY, cmsRes.sourceKind)

        // 3. Verify CdzDiagnostics delegates cleanly to SessionDiagnostics with full redaction.
        CdzDiagnostics.record(
            CdzDiagnosticStage.PARSER, "TEST_EVENT",
            "token=secret https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch",
            assignmentId = "cdz:learn"
        )
        val snap = SessionDiagnostics.snapshot()
        assertTrue(snap.isNotEmpty())
        assertFalse(snap.last().detail.contains("secret"))
        assertFalse(snap.last().detail.contains("11111111-2222"))
        assertTrue(snap.last().detail.contains("<UUID>"))
    }

    @Test
    fun progressManagerPersistsDraftsAndAdaptsModelsLosslessly() = runBlocking {
        val dir = Files.createTempDirectory("cdz250").toFile()
        try {
            val repo = DigitalAssignmentRepository(dir, DefaultDigitalAssignmentDataSource())
            val pm = CdzProgressManager(repo)
            pm.ensureLoaded("owner-1")
            val saved = pm.saveAnswerDraft(
                ownerKey = "owner-1",
                assignmentId = "cdz:p1",
                questionId = "q1",
                answer = DigitalAnswer.SingleChoice("opt-b")
            )
            assertEquals(1, saved.progress.answeredCount)
            val restore = pm.buildRestoreKey("owner-1", "cdz:p1")
            assertNotNull(restore)
            assertEquals("cdz:p1", restore!!.assignmentId)

            val assignment = DigitalAssignment(
                id = "cdz:p1", homeworkId = "hw1", materialExternalId = "assigned:1",
                subjectId = "math", subjectName = "Алгебра", title = "Тест",
                sourceKind = DigitalSourceKind.MESH_LIVE,
                questions = listOf(
                    DigitalQuestion(
                        id = "q1", index = 0, type = DigitalQuestionType.SINGLE_CHOICE,
                        prompt = "1+1=?", options = listOf(DigitalQuestionOption("opt-a", "1"), DigitalQuestionOption("opt-b", "2"))
                    )
                )
            )
            val cdz = assignment.toCdzAssignment()
            assertEquals(1, cdz.interactiveQuestions.size)
            assertEquals(CdzMaterialKind.CMS_INTERACTIVE, CdzNormalizer.classifyMaterialKind("Пройти", "https://school.mos.ru/api/launcher/v1/launch"))
            assertTrue(assignment.questions.first().isSupportedInteractive())
            assertTrue(DigitalAvailabilityState.CONFIRMED != DigitalAvailabilityState.EMPTY)
            assertFalse(CdzError.EmptyAssignment().retryable)
            assertFalse(MeshCdzUnsupportedExternalException("u", "https://x").message.isNullOrBlank())
            assertFalse(MeshCdzEmptyMaterialsException("e").message.isNullOrBlank())

            // Regression: stale 2.4.x cache (MESH_LIVE + EMPTY) MUST NOT overwrite 2.5 informational classification.
            val staleCacheDir = Files.createTempDirectory("cdz250stale").toFile()
            try {
                val learnHw = HomeworkEntity(id = "hw-learn", subjectId = "hist", dueDay = LocalDate.of(2026, 12, 24).toEpochDay(), text = "п.16")
                val learnMat = StudyMaterialEntity(
                    id = "m-l", accountId = "acc-1", ownerKey = "owner-stale",
                    homeworkId = learnHw.id, subjectId = "hist", subjectName = "История",
                    externalId = "assigned:99:l", title = "Обобщение",
                    materialType = StudyMaterialType.CDZ.name, status = "Изучить",
                    url = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch"
                )
                val staleRepo = DigitalAssignmentRepository(staleCacheDir, DefaultDigitalAssignmentDataSource())
                staleRepo.ensureLoaded("owner-stale")
                staleRepo.updateAvailability("owner-stale", DigitalAssignmentMapper.assignmentIdFor(learnHw.id, learnMat), DigitalAvailabilityState.EMPTY)
                staleRepo.setSessionMinimizedState(
                    ownerKey = "owner-stale",
                    assignmentId = DigitalAssignmentMapper.assignmentIdFor(learnHw.id, learnMat),
                    sessionActive = false, isMinimized = false, statusText = "",
                    processedCount = 0, totalCount = 0, isRunning = false,
                    cachedAssignmentSnapshot = DigitalAssignment(
                        id = DigitalAssignmentMapper.assignmentIdFor(learnHw.id, learnMat),
                        homeworkId = learnHw.id, materialExternalId = learnMat.externalId,
                        subjectId = "hist", subjectName = "История", title = "Обобщение",
                        sourceKind = DigitalSourceKind.MESH_LIVE,
                        officialUrl = learnMat.url, officialStatusText = "Изучить"
                    )
                )
                val (loadedLearn, _) = staleRepo.loadAssignment(
                    "owner-stale", learnHw, SchoolData(), listOf(learnMat),
                    DigitalAssignmentMapper.assignmentIdFor(learnHw.id, learnMat)
                ).getOrThrow()
                assertEquals(DigitalSourceKind.OFFICIAL_LINK_ONLY, loadedLearn.sourceKind)
            } finally {
                staleCacheDir.deleteRecursively()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
