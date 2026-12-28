package app.schoolflow

import app.schoolflow.ai.AiChatRequest
import app.schoolflow.digital.DelayedSubmitTimer
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentAiAssistant
import app.schoolflow.digital.DigitalAssignmentDataSource
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAssignmentResult
import app.schoolflow.digital.DigitalAssignmentSummary
import app.schoolflow.digital.DigitalHistoryEntry
import app.schoolflow.digital.DigitalOfficialAttemptSummary
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionAiStatus
import app.schoolflow.digital.DigitalQuestionAnalysis
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class Release2311AlphaTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeMeshDataSource(
        var nextAttemptId: Long = 101L,
        var questionsForAttempt: (Long) -> List<DigitalQuestion> = { emptyList() },
        var failComplete: Boolean = false
    ) : DigitalAssignmentDataSource {
        val uploadedByAttempt = linkedMapOf<Long, MutableMap<String, DigitalAnswer>>()
        var completeCalls = 0

        override fun summarizeAll(
            data: SchoolData,
            materials: List<StudyMaterialEntity>,
            sessions: Map<String, app.schoolflow.digital.DigitalAssignmentSession>
        ): Map<String, DigitalAssignmentSummary> = emptyMap()

        override fun summarizeAllGrouped(
            data: SchoolData,
            materials: List<StudyMaterialEntity>,
            sessions: Map<String, app.schoolflow.digital.DigitalAssignmentSession>
        ): Map<String, List<DigitalAssignmentSummary>> = emptyMap()

        override suspend fun loadForHomework(
            task: HomeworkEntity,
            data: SchoolData,
            materials: List<StudyMaterialEntity>,
            targetAssignmentId: String?
        ): Result<DigitalAssignment> = Result.success(
            DigitalAssignment(
                id = "asg-1", homeworkId = task.id, materialExternalId = "m1",
                subjectId = "en", subjectName = "Английский язык", title = "Conditionals 2, 3",
                sourceKind = DigitalSourceKind.MESH_LIVE, challengeId = "555",
                questions = questionsForAttempt(nextAttemptId)
            )
        )

        override suspend fun loadLiveChallengeMetadata(ownerKey: String, assignment: DigitalAssignment): Result<DigitalAssignment> =
            Result.success(assignment)

        override suspend fun startOrResumeAttempt(ownerKey: String, assignment: DigitalAssignment): Result<Pair<Long, List<DigitalQuestion>>> {
            val id = nextAttemptId
            return Result.success(id to questionsForAttempt(id))
        }

        override suspend fun submitTaskAnswer(
            ownerKey: String,
            assignment: DigitalAssignment,
            attemptId: Long,
            question: DigitalQuestion,
            answer: DigitalAnswer
        ): Result<Unit> {
            uploadedByAttempt.getOrPut(attemptId) { linkedMapOf() }[question.id] = answer
            return Result.success(Unit)
        }

        override suspend fun completeAttempt(ownerKey: String, assignment: DigitalAssignment): Result<Unit> {
            completeCalls++
            return if (failComplete) Result.failure(IOException("Сеть недоступна")) else Result.success(Unit)
        }

        override suspend fun fetchOfficialResult(ownerKey: String, assignment: DigitalAssignment, attemptId: Long): Result<DigitalOfficialAttemptSummary> =
            Result.success(
                DigitalOfficialAttemptSummary(
                    challengeId = "555",
                    attemptId = attemptId,
                    scoreText = "${uploadedByAttempt[attemptId]?.size ?: 0} / 10"
                )
            )

        override suspend fun fetchAttemptHistory(ownerKey: String, assignment: DigitalAssignment): Result<List<DigitalHistoryEntry>> =
            Result.success(emptyList())

        override suspend fun downloadMediaBytes(ownerKey: String, url: String): ByteArray? = null
    }

    private fun tenNumericQuestions(): List<DigitalQuestion> = (0 until 10).map { idx ->
        DigitalQuestion(
            id = "q${idx + 1}",
            index = idx,
            type = DigitalQuestionType.NUMERIC_INPUT,
            prompt = "Вычислите ${idx + 1} + 0"
        )
    }

    @Test
    fun versionMatches2311Alpha() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun attempt2IsStrictlyIsolatedFromAttempt1AndUploadsAll10Answers() = runBlocking {
        val qs = tenNumericQuestions()
        val ds = FakeMeshDataSource(nextAttemptId = 101L, questionsForAttempt = { qs })
        val repo = DigitalAssignmentRepository(tmp.newFolder("iso"), ds)
        val assignment = DigitalAssignment(
            id = "asg-1", homeworkId = "hw-1", materialExternalId = "m1",
            subjectId = "math", subjectName = "Алгебра", title = "Тест 10",
            sourceKind = DigitalSourceKind.MESH_LIVE, challengeId = "555", questions = qs
        )

        // Attempt 1: 6 of 10 answered and synced
        val (_, s1) = repo.startOrResumeLiveAttempt("ownerA", assignment).getOrThrow()
        assertEquals(101L, s1.meshAttemptId)
        for (i in 0 until 6) {
            repo.syncAnswerToServer("ownerA", assignment, 101L, qs[i], DigitalAnswer.Numeric("${i + 1}")).getOrThrow()
        }
        val staleAi = DigitalAssignmentResult(
            assignmentId = "asg-1",
            attemptId = 101L,
            analyses = qs.take(6).map { q ->
                DigitalQuestionAnalysis(
                    q.id, q.index, q.type, "1", DigitalAnswer.Numeric("1"),
                    "ok", "ok", true, false, status = DigitalQuestionAiStatus.COMPLETED
                )
            }
        )
        repo.saveAiResult("ownerA", "asg-1", staleAi)
        val (_, completed1) = repo.completeOfficialAttempt("ownerA", assignment, 101L, "key-101").getOrThrow()
        assertEquals(1, completed1.attemptHistorySnapshots.size)
        assertEquals(6, completed1.attemptHistorySnapshots.first().answeredCount)

        // Attempt 2 starts: MUST be completely clean (0 answers, 0 synced IDs, null AI result, bumped epoch)
        ds.nextAttemptId = 202L
        val (_, s2) = repo.startOrResumeLiveAttempt("ownerA", assignment).getOrThrow()
        assertEquals(202L, s2.meshAttemptId)
        assertEquals(0, s2.progress.answeredCount)
        assertTrue(s2.serverSyncedQuestionIds.isEmpty())
        assertNull(s2.aiResult)
        assertTrue(s2.sessionEpoch > s1.sessionEpoch)
        assertEquals(1, s2.attemptHistorySnapshots.size)

        // Late async save from Attempt 1 MUST be silently ignored!
        val afterLate = repo.saveAiResult(
            ownerKey = "ownerA",
            assignmentId = "asg-1",
            result = staleAi,
            expectedSessionEpoch = s1.sessionEpoch,
            expectedAttemptId = 101L
        )
        assertNull(afterLate.aiResult)
        assertEquals(202L, afterLate.meshAttemptId)

        // Now Attempt 2 gets 10 of 10 AI answers; finalizeAttemptFromUnifiedState MUST promote and upload ALL 10!
        val ai2 = DigitalAssignmentResult(
            assignmentId = "asg-1",
            attemptId = 202L,
            analyses = qs.map { q ->
                DigitalQuestionAnalysis(
                    q.id, q.index, q.type, "${q.index + 10}", DigitalAnswer.Numeric("${q.index + 10}"),
                    "ok", "ok", true, false, status = DigitalQuestionAiStatus.COMPLETED
                )
            }
        )
        repo.saveAiResult(
            ownerKey = "ownerA",
            assignmentId = "asg-1",
            result = ai2,
            expectedSessionEpoch = s2.sessionEpoch,
            expectedAttemptId = 202L
        )

        // Verify single source of truth before promotion
        val snap = repo.getCurrentSession("ownerA", "asg-1")!!.computeUnifiedSnapshot(qs)
        assertEquals(10, snap.aiCompletedCount)
        assertEquals(10, snap.effectiveFilledCount)
        assertEquals(10, snap.unsyncedCount)
        assertTrue(snap.isAllFilled)

        // Stale finalization targeting Attempt 101 must fail cleanly without touching Attempt 202
        val staleFinalize = repo.finalizeAttemptFromUnifiedState(
            ownerKey = "ownerA",
            assignment = assignment,
            attemptId = 101L,
            attemptEpoch = s1.sessionEpoch
        )
        assertTrue(staleFinalize.isFailure)

        val (official2, done2) = repo.finalizeAttemptFromUnifiedState(
            ownerKey = "ownerA",
            assignment = assignment,
            attemptId = 202L,
            attemptEpoch = s2.sessionEpoch
        ).getOrThrow()
        assertEquals("10 / 10", official2?.scoreText)
        assertFalse(done2.sessionActive)
        assertFalse(done2.isMinimized)
        assertEquals(2, done2.attemptHistorySnapshots.size)

        // ALL 10 answers uploaded to Attempt 202 with Attempt 2 values (NOT Attempt 1!)
        assertEquals(10, ds.uploadedByAttempt[202L]?.size)
        assertEquals(DigitalAnswer.Numeric("10"), ds.uploadedByAttempt[202L]?.get("q1"))
        assertEquals(DigitalAnswer.Numeric("19"), ds.uploadedByAttempt[202L]?.get("q10"))
        // Attempt 1 snapshot untouched
        assertEquals(6, ds.uploadedByAttempt[101L]?.size)
    }

    @Test
    fun proseOnlyAiAnalysisIsNotCountedAsFilledInUnifiedSnapshot() = runBlocking {
        val qs = tenNumericQuestions().take(2)
        val repo = DigitalAssignmentRepository(tmp.newFolder("prose"), FakeMeshDataSource(questionsForAttempt = { qs }))
        val assignment = DigitalAssignment(
            id = "asg-p", homeworkId = "hw-p", materialExternalId = "mp",
            subjectId = "en", subjectName = "English", title = "Prose check",
            sourceKind = DigitalSourceKind.MESH_LIVE, challengeId = "777", questions = qs
        )
        repo.startOrResumeLiveAttempt("ownerA", assignment).getOrThrow()
        repo.saveAiResult(
            "ownerA",
            "asg-p",
            DigitalAssignmentResult(
                assignmentId = "asg-p",
                attemptId = 101L,
                analyses = listOf(
                    DigitalQuestionAnalysis(
                        "q1", 0, DigitalQuestionType.NUMERIC_INPUT, "5", DigitalAnswer.Numeric("5"),
                        "Верно", "ok", true, false, status = DigitalQuestionAiStatus.COMPLETED
                    ),
                    DigitalQuestionAnalysis(
                        "q2", 1, DigitalQuestionType.NUMERIC_INPUT, "Текстовое рассуждение", DigitalAnswer.Empty,
                        "Только объяснение без структуры", "", false, true, status = DigitalQuestionAiStatus.FAILED
                    )
                )
            )
        )
        val snap = repo.getCurrentSession("ownerA", "asg-p")!!.computeUnifiedSnapshot(qs)
        assertEquals(1, snap.aiCompletedCount)
        assertEquals(1, snap.effectiveFilledCount)
        assertFalse(snap.isAllFilled)
    }

    @Test
    fun minimizePersistsAcrossReloadTimerContinuesAndCloseKeepsDraft() = runBlocking {
        val qs = tenNumericQuestions().take(4)
        val dir = tmp.newFolder("persist")
        val ds = FakeMeshDataSource(nextAttemptId = 303L, questionsForAttempt = { qs })
        val repo1 = DigitalAssignmentRepository(dir, ds)
        val assignment = DigitalAssignment(
            id = "asg-m", homeworkId = "hw-m", materialExternalId = "mm",
            subjectId = "en", subjectName = "English", title = "Minimized Task",
            sourceKind = DigitalSourceKind.MESH_LIVE, challengeId = "888", questions = qs
        )
        repo1.startOrResumeLiveAttempt("ownerA", assignment).getOrThrow()
        repo1.updateProgress("ownerA", "asg-m") { it.copy(answers = mapOf("q1" to DigitalAnswer.Numeric("1"))) }
        repo1.setDelayedSubmitPreference("ownerA", "asg-m", durationSeconds = 120, startCountdownNow = true)
        val savedMin = repo1.setSessionMinimizedState(
            ownerKey = "ownerA",
            assignmentId = "asg-m",
            sessionActive = true,
            isMinimized = true,
            statusText = "Идёт обработка",
            processedCount = 2,
            totalCount = 4,
            isRunning = true,
            cachedAssignmentSnapshot = assignment
        )
        val readyAt = savedMin.delayedSubmitReadyAtEpochMs!!
        assertTrue(DelayedSubmitTimer.remainingMillis(readyAt) > 100_000L)

        // Simulate process death by creating a brand new repository instance pointing at the same folder
        val repo2 = DigitalAssignmentRepository(dir, ds)
        repo2.ensureLoaded("ownerA")
        val restored = repo2.getCurrentSession("ownerA", "asg-m")
        assertNotNull(restored)
        assertTrue(restored!!.sessionActive)
        assertTrue(restored.isMinimized)
        assertEquals(303L, restored.meshAttemptId)
        assertEquals(2, restored.activeRunProcessedCount)
        assertEquals(readyAt, restored.delayedSubmitReadyAtEpochMs)
        assertEquals(DigitalAnswer.Numeric("1"), restored.progress.answers["q1"])

        // Close draft stops timer & removes minimized flag while keeping saved answers intact!
        val closed = repo2.closeDraftSession("ownerA", "asg-m")
        assertFalse(closed.sessionActive)
        assertFalse(closed.isMinimized)
        assertNull(closed.delayedSubmitReadyAtEpochMs)
        assertEquals(DigitalAnswer.Numeric("1"), closed.progress.answers["q1"])
    }

    @Test
    fun failedCompletePreservesAnswersAndOwnerSwitchIsolatesData() = runBlocking {
        val qs = tenNumericQuestions().take(2)
        val dir = tmp.newFolder("owners")
        val ds = FakeMeshDataSource(nextAttemptId = 404L, questionsForAttempt = { qs }, failComplete = true)
        val repo = DigitalAssignmentRepository(dir, ds)
        val assignment = DigitalAssignment(
            id = "asg-o", homeworkId = "hw-o", materialExternalId = "mo",
            subjectId = "en", subjectName = "English", title = "Owner Isolation",
            sourceKind = DigitalSourceKind.MESH_LIVE, challengeId = "999", questions = qs
        )
        repo.startOrResumeLiveAttempt("ownerA", assignment).getOrThrow()
        repo.updateProgress("ownerA", "asg-o") {
            it.copy(answers = mapOf("q1" to DigitalAnswer.Numeric("42")))
        }
        val completeRes = repo.completeOfficialAttempt("ownerA", assignment, 404L, "k-404")
        assertTrue(completeRes.isFailure)
        val afterFail = repo.getCurrentSession("ownerA", "asg-o")!!
        assertTrue(afterFail.sessionActive)
        assertEquals(DigitalAnswer.Numeric("42"), afterFail.progress.answers["q1"])

        // Switching to ownerB must NEVER expose ownerA's session or answers!
        repo.ensureLoaded("ownerB")
        assertNull(repo.getCurrentSession("ownerB", "asg-o"))
        assertTrue(repo.sessions.value.isEmpty())

        // Verify AI assistant cache isolation by ownerKey & attemptId
        var calls = 0
        val assistant = DigitalAssignmentAiAssistant(
            aiPreferences = null,
            streamRunner = { req ->
                calls++
                if (req.taskKind == "cdz_recheck") Result.success("""{"agrees":true,"summary":"ok","issue":""}""")
                else Result.success("""{"answerText":"42","numericValue":"42","explanation":"ok","ambiguous":false}""")
            },
            serverVerifier = null,
            retryDelayMs = {}
        )
        val q = qs.first()
        assistant.analyzeAssignment(assignment.copy(questions = listOf(q)), ownerKey = "ownerA", attemptId = 404L) {}
        val callsAfterA = calls
        // Different owner MUST NOT hit ownerA's cached AI result
        assistant.analyzeAssignment(assignment.copy(questions = listOf(q)), ownerKey = "ownerB", attemptId = 404L) {}
        assertTrue("ownerB must not reuse ownerA AI cache", calls > callsAfterA)
        val callsAfterB = calls
        // Different attemptId MUST NOT hit attempt 404's cached AI result
        assistant.analyzeAssignment(assignment.copy(questions = listOf(q)), ownerKey = "ownerB", attemptId = 505L) {}
        assertTrue("New attempt must not reuse previous attempt AI cache", calls > callsAfterB)
    }
}
