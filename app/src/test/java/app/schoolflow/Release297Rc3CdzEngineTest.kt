package app.schoolflow

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentProgress
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalExecutionMode
import app.schoolflow.digital.DigitalHistoryEntry
import app.schoolflow.digital.DigitalOfficialAttemptSummary
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.MeshCdzApiClient
import app.schoolflow.digital.MeshCdzAuthRequiredException
import app.schoolflow.digital.MeshCdzNetworkException
import app.schoolflow.digital.MeshCdzParser
import app.schoolflow.digital.MeshCdzServerLockedException
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.engine.CdzAnswerOrigin
import app.schoolflow.digital.engine.CdzContentClassification
import app.schoolflow.digital.engine.CdzContentClassifier
import app.schoolflow.digital.engine.CdzDiagnostics
import app.schoolflow.digital.engine.CdzError
import app.schoolflow.digital.engine.CdzErrorCode
import app.schoolflow.digital.engine.CdzErrorHandler
import app.schoolflow.digital.engine.CdzExecutionEngine
import app.schoolflow.digital.engine.CdzParser
import app.schoolflow.digital.engine.CdzPlatformGateway
import app.schoolflow.digital.engine.CdzResolvedAnswer
import app.schoolflow.digital.engine.CdzRunRequest
import app.schoolflow.digital.engine.CdzSessionContext
import app.schoolflow.digital.engine.CdzState
import app.schoolflow.digital.engine.CdzStateMachine
import app.schoolflow.digital.engine.CdzEvent
import app.schoolflow.digital.engine.DeterministicFallbackAnswerProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class Release297Rc3CdzEngineTest {

    @Before
    fun setUp() {
        CdzDiagnostics.clear()
        CdzDiagnostics.logcatEnabled = false
    }

    @Test
    fun versionIs297Rc3V99() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.7-rc3-dev" else "2.9.7-rc3"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(99, BuildConfig.VERSION_CODE)
        val gradle = File("build.gradle.kts").takeIf { it.isFile } ?: File("app/build.gradle.kts")
        val content = gradle.readText()
        assertTrue(content.contains("""versionName = "2.9.7-rc3""""))
        assertTrue(content.contains("versionCode = 99"))
    }

    @Test
    fun engineCompletesOverduePastAssignmentWithRetryAndServerVerification() = runBlocking {
        val q1 = DigitalQuestion(
            id = "mesh-task:101",
            index = 0,
            type = DigitalQuestionType.SINGLE_CHOICE,
            prompt = "Q1",
            options = listOf(DigitalQuestionOption("opt-1", "A"), DigitalQuestionOption("opt-2", "B")),
            referenceAnswer = DigitalAnswer.SingleChoice("opt-2"),
            meshTaskId = 101L,
            meshAnswerType = "answer/single"
        )
        val q2 = DigitalQuestion(
            id = "mesh-task:102",
            index = 1,
            type = DigitalQuestionType.NUMERIC_INPUT,
            prompt = "Q2",
            meshTaskId = 102L,
            meshAnswerType = "answer/number"
        )
        val pastDay = LocalDate.now().minusDays(12).toEpochDay()
        val assignment = DigitalAssignment(
            id = "cdz:past-1",
            homeworkId = "hw-past-1",
            materialExternalId = "assigned:1:uuid",
            subjectId = "math",
            subjectName = "Математика",
            title = "Past CDZ",
            dueEpochDay = pastDay,
            sourceKind = DigitalSourceKind.MESH_LIVE,
            challengeId = "555"
        )

        val submitCalls = AtomicInteger(0)
        val verifyCalls = AtomicInteger(0)
        val gateway = FakeGateway(
            liveMeta = assignment.copy(declaredQuestionCount = 2, allowedTries = 3, attemptCount = 0),
            attemptQuestions = listOf(q1, q2),
            attemptId = 9001L,
            onSubmit = { qId ->
                if (qId == "mesh-task:102" && submitCalls.incrementAndGet() == 1) {
                    Result.failure(MeshCdzNetworkException("glitch", IOException("reset")))
                } else {
                    Result.success(Unit)
                }
            },
            onFetchResult = {
                if (verifyCalls.incrementAndGet() == 1) {
                    Result.success(DigitalOfficialAttemptSummary("555", 9001L))
                } else {
                    Result.success(
                        DigitalOfficialAttemptSummary(
                            challengeId = "555",
                            attemptId = 9001L,
                            scoreText = "2/2",
                            gotScore = 2.0,
                            maxScore = 2.0,
                            completedAt = "2026-12-28T20:00:00Z"
                        )
                    )
                }
            }
        )

        val engine = CdzExecutionEngine(gateway = gateway, delayFn = {})
        val result = engine.execute(
            CdzRunRequest(
                assignment = assignment,
                context = CdzSessionContext(
                    ownerKey = "owner-a",
                    verifyRetries = 3,
                    verifyDelayMs = 1L,
                    retryBaseDelayMs = 1L
                ),
                mode = DigitalExecutionMode.SOLO,
                answerProvider = DeterministicFallbackAnswerProvider { _, q, _, _ ->
                    if (q.id == "mesh-task:102") CdzResolvedAnswer(DigitalAnswer.Numeric("42"), CdzAnswerOrigin.FALLBACK_PROVIDER)
                    else null
                }
            )
        )

        assertTrue(result.success)
        assertEquals(CdzErrorCode.NONE, result.errorCode)
        assertTrue(result.isOverdueAssignment)
        assertTrue(result.serverVerifiedCompleted)
        assertEquals(2, result.totalQuestions)
        assertEquals(2, result.parsedQuestions)
        assertEquals(0, result.unsupportedQuestions)
        assertEquals(CdzAnswerOrigin.REFERENCE_DETERMINISTIC, result.questionProgress[0].answerOrigin)
        assertEquals(CdzAnswerOrigin.FALLBACK_PROVIDER, result.questionProgress[1].answerOrigin)
        assertEquals(1, result.questionProgress[1].retries)
        assertEquals("2/2", result.statusAfter?.scoreText)
        assertEquals(100, result.statusAfter?.percent)
        assertEquals("result_api", result.statusAfter?.source)
        assertTrue(gateway.markedVerified)
    }

    @Test
    fun engineReportsServerLockedDeadlineHonestlyWithoutFakingSuccess() = runBlocking {
        val assignment = DigitalAssignment(
            id = "cdz:locked-1",
            homeworkId = "hw-locked-1",
            materialExternalId = "assigned:2:uuid",
            subjectId = "phys",
            subjectName = "Физика",
            title = "Locked CDZ",
            dueEpochDay = LocalDate.now().minusDays(20).toEpochDay(),
            sourceKind = DigitalSourceKind.MESH_LIVE,
            challengeId = "777"
        )
        val gateway = FakeGateway(
            liveMeta = assignment.copy(declaredQuestionCount = 3, allowedTries = 1, attemptCount = 0),
            startError = MeshCdzServerLockedException(403, "deadline_locked", "Срок сдачи задания истёк на стороне сервера МЭШ (HTTP 403).")
        )
        val engine = CdzExecutionEngine(gateway = gateway, delayFn = {})
        val res = engine.execute(CdzRunRequest(assignment, CdzSessionContext("owner-a", retryBaseDelayMs = 1L)))
        assertFalse(res.success)
        assertEquals(CdzErrorCode.SERVER_DEADLINE_LOCKED, res.errorCode)
        assertFalse(res.serverVerifiedCompleted)
        assertFalse(gateway.markedVerified)
        assertNotNull(res.failureReason)
    }

    @Test
    fun engineReportsExhaustedTriesConflictAndDuplicateRunGuard() = runBlocking {
        val base = DigitalAssignment(
            id = "cdz:tries-1",
            homeworkId = "hw-t",
            materialExternalId = "assigned:3:uuid",
            subjectId = "alg",
            subjectName = "Алгебра",
            title = "Tries CDZ",
            dueEpochDay = LocalDate.now().minusDays(5).toEpochDay(),
            sourceKind = DigitalSourceKind.MESH_LIVE,
            challengeId = "888"
        )
        val exhaustedGateway = FakeGateway(
            liveMeta = base.copy(declaredQuestionCount = 2, allowedTries = 1, attemptCount = 1)
        )
        val engine1 = CdzExecutionEngine(exhaustedGateway, delayFn = {})
        val exhausted = engine1.execute(CdzRunRequest(base, CdzSessionContext("owner-a")))
        assertFalse(exhausted.success)
        assertEquals(CdzErrorCode.ATTEMPTS_EXHAUSTED, exhausted.errorCode)

        // Duplicate concurrent execution guard
        val slowGateway = FakeGateway(
            liveMeta = base.copy(declaredQuestionCount = 1),
            metaDelayMs = 120L,
            startError = MeshCdzAuthRequiredException("expired")
        )
        val engine2 = CdzExecutionEngine(slowGateway, delayFn = {})
        val d1 = async { engine2.execute(CdzRunRequest(base, CdzSessionContext("owner-a"))) }
        delay(20L)
        val d2 = async { engine2.execute(CdzRunRequest(base, CdzSessionContext("owner-a"))) }
        val r1 = d1.await()
        val r2 = d2.await()
        assertEquals(CdzErrorCode.SESSION_EXPIRED, r1.errorCode)
        assertEquals(CdzErrorCode.DUPLICATE_SUBMISSION_GUARDED, r2.errorCode)
    }

    @Test
    fun engineReportsVerificationFailedWhenServerDoesNotConfirmCompletion() = runBlocking {
        val q1 = DigitalQuestion(
            id = "mesh-task:1",
            index = 0,
            type = DigitalQuestionType.NUMERIC_INPUT,
            prompt = "Q",
            referenceAnswer = DigitalAnswer.Numeric("7"),
            meshTaskId = 1L,
            meshAnswerType = "answer/number"
        )
        val assignment = DigitalAssignment(
            id = "cdz:unver-1",
            homeworkId = "hw-u",
            materialExternalId = "assigned:4:uuid",
            subjectId = "chem",
            subjectName = "Химия",
            title = "Unverified CDZ",
            sourceKind = DigitalSourceKind.MESH_LIVE,
            challengeId = "999"
        )
        val gateway = FakeGateway(
            liveMeta = assignment.copy(declaredQuestionCount = 1),
            attemptQuestions = listOf(q1),
            attemptId = 42L,
            onFetchResult = { Result.success(DigitalOfficialAttemptSummary("999", 42L)) },
            historyEntries = emptyList()
        )
        val res = CdzExecutionEngine(gateway, delayFn = {}).execute(
            CdzRunRequest(assignment, CdzSessionContext("owner-a", verifyRetries = 2, verifyDelayMs = 1L))
        )
        assertFalse(res.success)
        assertEquals(CdzErrorCode.VERIFICATION_FAILED, res.errorCode)
        assertFalse(res.serverVerifiedCompleted)
        assertEquals("unconfirmed", res.statusAfter?.source)
        assertFalse(gateway.markedVerified)
    }

    @Test
    fun lockedResponseClassifierSeparatesDeadlineTriesConflictAndStaleLink() {
        assertEquals("deadline_locked", MeshCdzApiClient.classifyLockedResponse(403, """{"message":"Срок выполнения задания истёк"}""")?.first)
        assertEquals("tries_exhausted", MeshCdzApiClient.classifyLockedResponse(403, """{"message":"No tries left"}""")?.first)
        assertEquals("attempt_conflict", MeshCdzApiClient.classifyLockedResponse(409, """{"message":"already completed"}""")?.first)
        assertNull(MeshCdzApiClient.classifyLockedResponse(422, """{"exception":"UnprocessableEntityException","message":"Ссылка недействительна"}"""))
        assertEquals("locked", MeshCdzApiClient.classifyLockedResponse(423, """{}""")?.first)

        val err = CdzErrorHandler.classify(MeshCdzServerLockedException(403, "deadline_locked", "closed"))
        assertTrue(err is CdzError.ServerLocked)
        val next = CdzStateMachine.reduce(CdzState.Loading("a1", 1L), CdzEvent.LoadFailed("a1", 1L, err))
        assertTrue(next is CdzState.UnsupportedFormat)
    }

    @Test
    fun actionableHomeworkDigitalSurfacesRefsErrorsAndLoadingButHidesViewOnly() {
        val hw = HomeworkEntity(id = "hw-1", subjectId = "s1", dueDay = LocalDate.now().minusDays(2).toEpochDay(), text = "ЦДЗ")
        val mat = StudyMaterialEntity(
            id = "m1", accountId = "acc", ownerKey = "local", homeworkId = hw.id,
            subjectId = "s1", subjectName = "Алгебра", externalId = "assigned:1:11111111-2222-3333-4444-555555555555",
            title = "Тест", materialType = StudyMaterialType.CDZ.name, status = "Пройти",
            url = "https://uchebnik.mos.ru/exam/challenge/12345"
        )
        val fp = CdzContentClassifier.fingerprint(mat)
        val key = CdzContentClassifier.canonicalKey(mat)

        val refSummary = DigitalAssignmentMapper.buildSummaries(
            hw, "Алгебра", listOf(mat), emptyMap(),
            mapOf(key to CdzContentClassification.Unsupported("check", mat.url, "challenge_ref", fp))
        ).single()
        assertTrue(DigitalAssignmentMapper.isHomeworkActionableDigital(refSummary))

        val specSummary = DigitalAssignmentMapper.buildSummaries(
            hw, "Алгебра", listOf(mat), emptyMap(),
            mapOf(key to CdzContentClassification.Unsupported("check", mat.url, "test_spec_ref", fp))
        ).single()
        assertTrue(DigitalAssignmentMapper.isHomeworkActionableDigital(specSummary))

        val viewOnlySummary = DigitalAssignmentMapper.buildSummaries(
            hw, "Алгебра", listOf(mat), emptyMap(),
            mapOf(key to CdzContentClassification.ViewOnly("theory", contentUrl = mat.url, contentFingerprint = fp))
        ).single()
        assertFalse(DigitalAssignmentMapper.isHomeworkActionableDigital(viewOnlySummary))

        val fizikonSummary = DigitalAssignmentMapper.buildSummaries(
            hw, "Алгебра", listOf(mat), emptyMap(),
            mapOf(key to CdzContentClassification.Unsupported("ext", mat.url, "fizikon", fp))
        ).single()
        assertFalse(DigitalAssignmentMapper.isHomeworkActionableDigital(fizikonSummary))
    }

    @Test
    fun parserPreservesIframeHtmlBlocksAndDecodesStyledOptionEntities() {
        val elements: JsonArray = buildJsonArray {
            add(buildJsonObject {
                put("type", "content/text")
                put("text", "Solve")
            })
            add(buildJsonObject {
                put("type", "content/iframe")
                put("title", "Interactive lab")
                put("src", "https://uchebnik.mos.ru/widget/demo")
            })
            add(buildJsonObject {
                put("type", "content/html")
                put("html", "<p>Value &mdash; 5&nbsp;m</p>")
            })
        }
        val (prompt, _, blocks) = CdzParser.default.parseQuestionElementsLegacy(elements)
        assertEquals("Solve", prompt)
        assertTrue(blocks.any { it is app.schoolflow.digital.DigitalContentBlock.LinkBlock && it.url == "https://uchebnik.mos.ru/widget/demo" })
        assertTrue(blocks.any { it is app.schoolflow.digital.DigitalContentBlock.TextBlock && it.text.contains("— 5") })

        val opts = MeshCdzParser.parseOptions(
            buildJsonObject {
                put("options", buildJsonArray {
                    add(buildJsonObject {
                        put("id", "o1")
                        put("text", "10&nbsp;kg")
                        put("text_styles", buildJsonArray {
                            add(buildJsonObject {
                                put("from", 0)
                                put("to", 2)
                                put("style", "bold")
                            })
                        })
                    })
                })
            }
        )
        assertEquals(1, opts.size)
        assertFalse(opts.single().text.contains("&nbsp;"))
        assertTrue(opts.single().text.contains("10"))
        assertTrue(opts.single().text.contains("kg"))
    }

    @Test
    fun challengeInfoWithTaskTotalCountClassifiesAsInteractiveAndUnlocksLaunch() {
        val infoJson = """
            {
              "title": "Sample",
              "allowed_tries": 2,
              "task_total_count": 10,
              "number_of_attempt": 0,
              "available_from": "2026-12-20T00:00:00Z",
              "available_until": "2026-12-25T23:59:59Z"
            }
        """.trimIndent()
        val cls = CdzContentClassifier.classifyRawJson(
            rawJson = infoJson,
            sourceUrl = "https://uchebnik.mos.ru/exam/challenge/54321",
            contentFingerprint = "fp1"
        )
        assertTrue("Expected Interactive from task_total_count, got $cls", cls is CdzContentClassification.Interactive)
        val interactive = cls as CdzContentClassification.Interactive
        assertEquals(10, interactive.questionCount)
        assertEquals("54321", interactive.challengeId)
        assertTrue(interactive.canLaunchCdz)
    }

    @Test
    fun completedAttemptsCannotResumeButOldResultsDoNotBlockANewAttempt() {
        val task = DigitalAssignment(
            id = "test", homeworkId = "hw", materialExternalId = "m", subjectId = "s",
            subjectName = "Предмет", title = "Тест", sourceKind = DigitalSourceKind.MESH_LIVE,
            questions = listOf(DigitalQuestion("q", type = DigitalQuestionType.NUMERIC_INPUT))
        )
        val session = DigitalAssignmentSession(task.id, "owner", meshAttemptId = 2L)
        val result = DigitalOfficialAttemptSummary("test", 2L, scoreText = "1/1")
        assertTrue(session.canResumeMeshAttempt(task))
        assertFalse(session.copy(meshAttemptId = null).canResumeMeshAttempt(task))
        assertFalse(session.copy(meshAttemptId = 0).canResumeMeshAttempt(task))
        assertFalse(session.canResumeMeshAttempt(task.copy(questions = emptyList())))
        val done = session.copy(sessionActive = true, progress = DigitalAssignmentProgress(localCompleted = true))
        assertFalse(done.canResumeMeshAttempt(task))
        assertFalse(done.hasUnfinishedSession())
        assertFalse(session.copy(officialResult = result).canResumeMeshAttempt(task))
        assertFalse(session.copy(officialResult = result).hasUnfinishedSession())
        assertFalse(session.canResumeMeshAttempt(task.copy(officialAttempt = result)))
        val history = listOf(DigitalHistoryEntry(2L, completedAt = "2026-12-28"))
        assertFalse(session.canResumeMeshAttempt(task.copy(attemptHistory = history)))
        val newAttempt = session.copy(meshAttemptId = 3L, officialResult = result)
        assertTrue(newAttempt.hasUnfinishedSession(officialCompleted = true))
        assertTrue(newAttempt.canResumeMeshAttempt(task.copy(officialCompleted = true, officialAttempt = result, attemptHistory = history)))
    }

    @Test
    fun imageGapsKeepCheckboxesIndependentAndRoundTripServerPositions() {
        val answer = """{
          "type":"answer/gap/match/background/image",
          "background_image":{"relative_url":"/img/example.png"},
          "options":[{"id":"a","text":"One"},{"id":"b","text":"Two"},{"id":"c","text":"One"}],
          "image_gaps_positions":[
            {"position_id":"left","select_mode":"checkbox","match_max":1,"option_ids":["a","b"],
             "coordinates":{"x_coordinate":32,"y_coordinate":2}},
            {"position_id":"right","select_mode":"radio","option_ids":["c"],
             "coordinates":{"x_coordinate":97,"y_coordinate":4}}
          ]
        }"""
        fun parse(raw: String) = MeshCdzParser.parseAttemptTasks(Json.parseToJsonElement(
            """{"challenge_test_groups":[{"challenge_tasks":[{"id":1,"answer":$raw}]}]}"""
        ).jsonObject).single()
        val q = parse(answer)
        assertEquals(DigitalQuestionType.GROUPS, q.type)
        assertEquals("https://uchebnik.mos.ru/img/example.png", (q.blocks.single() as app.schoolflow.digital.DigitalContentBlock.ImageBlock).url)
        assertEquals(32f, q.groupHeaders.first().imagePosition?.xPercent)
        val choices = DigitalAnswer.Groups(mapOf("left" to setOf("a", "b"), "right" to setOf("c")))
        val payload = requireNotNull(MeshCdzParser.serializeAnswer(q, choices))
        assertEquals(3, payload.getValue("position_answer").jsonArray.size)
        assertEquals(Json.parseToJsonElement("""{"position_id":"left","option_id":"a"}"""), payload.getValue("position_answer").jsonArray.first())
        assertEquals(choices, MeshCdzParser.deserializeAnswer(q, payload))
        val result = MeshCdzParser.parseOfficialAttemptResult("local", 1, Json.parseToJsonElement(
            """{"results":[{"challenge_tasks":[{"id":1,"answer":$answer,"user_answer":$payload}]}]}"""
        ).jsonObject)
        assertEquals("Область 1 → One, Two\nОбласть 2 → One", result.tasks.single().userAnswerText)
        val wrongSide = DigitalAnswer.Groups(mapOf("left" to setOf("c"), "right" to setOf("a")))
        assertNull(MeshCdzParser.serializeAnswer(q, wrongSide))
        assertNull(MeshCdzParser.serializeAnswer(q, DigitalAnswer.Groups(mapOf("left" to setOf("a")))))
        assertEquals(DigitalQuestionType.UNSUPPORTED, parse(answer.replace("97", "105")).type)
        assertEquals(DigitalQuestionType.UNSUPPORTED, parse(answer.replace("checkbox", "unknown")).type)
    }

    @Test
    fun officialSummariesShowGroupAndMatchLabelsAndRespectHiddenAnswers() {
        val json = Json.parseToJsonElement("""{"results":[{"challenge_tasks":[
            {"id":1,"answer":{"type":"answer/groups","options":[{"id":"g","text":"Fruit"},{"id":"a","text":"Apple"}]},
             "user_answer":{"groups":[{"group_id":"g","options_ids":["a"]}]}},
            {"id":2,"answer":{"type":"answer/match","options":[
                {"id":"p","content":[{"type":"content/image","relative_url":"/pic.png"}]},
                {"id":"b","text":"Birch"}],"right_answer":{"match":{"p":["b"]}}},
             "user_answer":{"match":{"p":["b"]}},"answer_feedback":{"hide_correct_answer":true}}
        ]}]}""").jsonObject
        val result = MeshCdzParser.parseOfficialAttemptResult("local", 1, json)
        assertEquals("Fruit → Apple", result.tasks[0].userAnswerText)
        assertEquals("Изображение 1 → Birch", result.tasks[1].userAnswerText)
        assertEquals("", result.tasks[1].correctAnswerText)
        assertNull(result.scoreText)
    }

    private class FakeGateway(
        private val liveMeta: DigitalAssignment,
        private val attemptQuestions: List<DigitalQuestion> = emptyList(),
        private val attemptId: Long = 100L,
        private val metaDelayMs: Long = 0L,
        private val startError: Throwable? = null,
        private val onSubmit: suspend (String) -> Result<Unit> = { Result.success(Unit) },
        private val onFetchResult: suspend () -> Result<DigitalOfficialAttemptSummary> = {
            Result.failure(IOException("none"))
        },
        private val historyEntries: List<DigitalHistoryEntry> = emptyList()
    ) : CdzPlatformGateway {
        private var session = DigitalAssignmentSession(liveMeta.id, "owner-a")
        var markedVerified = false

        override suspend fun loadCurrentSession(ownerKey: String, assignmentId: String) = session

        override suspend fun refreshMetadata(ownerKey: String, assignment: DigitalAssignment): Result<Pair<DigitalAssignment, DigitalAssignmentSession>> {
            if (metaDelayMs > 0L) delay(metaDelayMs)
            return Result.success(liveMeta to session)
        }

        override suspend fun startOrResumeAttempt(ownerKey: String, assignment: DigitalAssignment): Result<Pair<DigitalAssignment, DigitalAssignmentSession>> {
            if (startError != null) return Result.failure(startError)
            val updated = assignment.copy(attemptId = attemptId, questions = attemptQuestions)
            session = session.copy(meshAttemptId = attemptId, cachedAssignment = updated, sessionEpoch = session.sessionEpoch + 1L)
            return Result.success(updated to session)
        }

        override suspend fun saveDraftAnswer(
            ownerKey: String,
            assignmentId: String,
            questionId: String,
            answer: DigitalAnswer,
            expectedSessionEpoch: Long,
            expectedAttemptId: Long
        ): DigitalAssignmentSession {
            session = session.copy(progress = session.progress.copy(answers = session.progress.answers + (questionId to answer)))
            return session
        }

        override suspend fun submitAnswer(
            ownerKey: String,
            assignment: DigitalAssignment,
            attemptId: Long,
            question: DigitalQuestion,
            answer: DigitalAnswer,
            expectedSessionEpoch: Long
        ): Result<DigitalAssignmentSession> = onSubmit(question.id).map {
            session = session.copy(
                serverSyncedQuestionIds = session.serverSyncedQuestionIds + question.id,
                progress = session.progress.copy(answers = session.progress.answers + (question.id to answer))
            )
            session
        }

        override suspend fun completeAttempt(
            ownerKey: String,
            assignment: DigitalAssignment,
            attemptId: Long,
            attemptKey: String
        ): Result<Pair<DigitalOfficialAttemptSummary?, DigitalAssignmentSession>> {
            session = session.copy(
                submissionKeys = session.submissionKeys + attemptKey,
                progress = session.progress.copy(localCompleted = true)
            )
            return Result.success(null to session)
        }

        override suspend fun fetchOfficialResult(ownerKey: String, assignment: DigitalAssignment, attemptId: Long) = onFetchResult()

        override suspend fun fetchAttemptHistory(ownerKey: String, assignment: DigitalAssignment) = Result.success(historyEntries)

        override suspend fun recordCompletionVerified(
            ownerKey: String,
            assignment: DigitalAssignment,
            official: DigitalOfficialAttemptSummary?
        ) {
            markedVerified = true
        }
    }
}
