package app.schoolflow

import app.schoolflow.ai.AiChatRequest
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.DefaultDigitalAssignmentDataSource
import app.schoolflow.digital.DelayedSubmitTimer
import app.schoolflow.digital.DigitalAiRunState
import app.schoolflow.digital.DigitalAiStage
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentAiAssistant
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAssignmentResult
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionAiStatus
import app.schoolflow.digital.DigitalQuestionAnalysis
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.MeshCdzParser
import app.schoolflow.sync.CacheFreshnessPolicy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Release239AlphaTest {

    @Test
    fun versionMatches239Alpha() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun htmlEntitiesAndDuplicateOptionIdsAreHandledSafelyInMeshCdzParser() {
        val json = Json.parseToJsonElement(
            """
            {
              "challenge_attempt_id": 77,
              "challenge_test_groups": [
                {
                  "test_group_num": 1,
                  "challenge_tasks": [
                    {
                      "id": 901,
                      "task_order": 0,
                      "question_elements": [
                        {"type": "content/text", "text": "Вычислите:&nbsp;2 &times; 3 &amp; 6 &le; 7"}
                      ],
                      "answer": {
                        "type": "answer/single",
                        "options": [
                          {"id": "opt1", "text": "6 &mdash; верно"},
                          {"id": "opt1", "text": "дубликат id"},
                          {"id": "opt2", "text": "5 &#x2260; 6"}
                        ]
                      }
                    }
                  ]
                }
              ]
            }
            """.trimIndent()
        ).jsonObject
        val tasks = MeshCdzParser.parseAttemptTasks(json)
        assertEquals(1, tasks.size)
        val q = tasks.first()
        assertEquals("Вычислите: 2 × 3 & 6 ≤ 7", q.prompt)
        assertEquals(2, q.options.size)
        assertEquals("6 — верно", q.options[0].text)
        assertEquals("5 ≠ 6", q.options[1].text)
    }

    @Test
    fun repositoryFiltersUnconfirmedAndDuplicateConditionalsRowsWithoutDeletingHomework() {
        val hw = HomeworkEntity(
            id = "hw-en",
            subjectId = "s-en",
            title = "Conditionals",
            text = "",
            dueDay = 20450L
        )
        val data = SchoolData(
            subjects = listOf(SubjectEntity(id = "s-en", name = "Английский язык", color = 0)),
            homework = listOf(hw)
        )
        val duplicateUnconfirmed = StudyMaterialEntity(
            id = "mat-dup-2",
            ownerKey = "local",
            accountId = "acc-1",
            externalId = "ext-unconfirmed",
            materialType = StudyMaterialType.CDZ.name,
            title = "Conditionals 2, 3",
            subjectName = "Английский язык",
            url = "https://school.mos.ru/cms/materials/00000000-0000-0000-0000-000000000002",
            status = ""
        ).copy(homeworkId = hw.id)
        val confirmed = StudyMaterialEntity(
            id = "mat-ok-1",
            ownerKey = "local",
            accountId = "acc-1",
            externalId = "assigned:123:456",
            materialType = StudyMaterialType.CDZ.name,
            title = "Conditionals 2, 3",
            subjectName = "Английский язык",
            url = "https://uchebnik.mos.ru/exam/challenge/555001",
            status = "8 заданий"
        ).copy(homeworkId = hw.id)
        val unconfirmedOther = StudyMaterialEntity(
            id = "mat-unconf-3",
            ownerKey = "local",
            accountId = "acc-1",
            externalId = "ext-unconf-3",
            materialType = StudyMaterialType.CDZ.name,
            title = "Passive Voice",
            subjectName = "Английский язык",
            url = "https://school.mos.ru/cms/materials/00000000-0000-0000-0000-000000000003",
            status = ""
        ).copy(homeworkId = hw.id)

        val tempDir: File = Files.createTempDirectory("cdz239").toFile()
        try {
            val repo = DigitalAssignmentRepository(tempDir, DefaultDigitalAssignmentDataSource())
            val grouped = repo.summarizeAllGrouped(data, listOf(duplicateUnconfirmed, confirmed, unconfirmedOther))
            val items = grouped[hw.id].orEmpty()
            assertEquals("Only the single confirmed Conditionals entry may survive", 1, items.size)
            assertEquals("cdz:mat-ok-1", items.first().assignmentId)
            assertEquals(DigitalAvailabilityState.CONFIRMED, items.first().availabilityState)
            assertEquals(8, items.first().totalQuestions)
            // Raw homework entity stays completely untouched
            assertEquals(1, data.homework.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun aiRunStateNeverShowsAllReadyWhenIncompleteOrFailed() {
        val q1 = DigitalQuestion(id = "q1", index = 0, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "1+1?")
        val q2 = DigitalQuestion(id = "q2", index = 1, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "2+2?")
        val q3 = DigitalQuestion(id = "q3", index = 2, type = DigitalQuestionType.NUMERIC_INPUT, prompt = "3+3?")
        val questions = listOf(q1, q2, q3)

        val partial = DigitalAssignmentResult(
            assignmentId = "a1",
            analyses = listOf(
                DigitalQuestionAnalysis(
                    questionId = "q1",
                    questionIndex = 0,
                    detectedType = DigitalQuestionType.NUMERIC_INPUT,
                    proposedAnswerText = "2",
                    proposedAnswer = DigitalAnswer.Numeric("2"),
                    explanation = "1+1=2",
                    recheckSummary = "Верно",
                    formatValid = true,
                    needsReview = false,
                    status = DigitalQuestionAiStatus.COMPLETED
                )
            )
        )
        val partialState = DigitalAiRunState.fromSnapshot(questions, partial)
        assertFalse(partialState.isAllCompletedAndValidated)
        assertEquals("Подготовлено 1 из 3 ответов", partialState.summaryBannerText(3))

        val withFailure = partial.copy(
            analyses = partial.analyses + DigitalQuestionAnalysis(
                questionId = "q2",
                questionIndex = 1,
                detectedType = DigitalQuestionType.NUMERIC_INPUT,
                proposedAnswerText = "Ответ не получен",
                explanation = "Ошибка",
                recheckSummary = "",
                formatValid = false,
                needsReview = true,
                status = DigitalQuestionAiStatus.FAILED
            ) + DigitalQuestionAnalysis(
                questionId = "q3",
                questionIndex = 2,
                detectedType = DigitalQuestionType.NUMERIC_INPUT,
                proposedAnswerText = "Ответ не получен",
                explanation = "Ошибка",
                recheckSummary = "",
                formatValid = false,
                needsReview = true,
                status = DigitalQuestionAiStatus.FAILED
            )
        )
        val failState = DigitalAiRunState.fromSnapshot(questions, withFailure)
        assertFalse(failState.isAllCompletedAndValidated)
        assertEquals("Не удалось обработать 2 вопроса", failState.summaryBannerText(3))

        val allDone = DigitalAssignmentResult(
            assignmentId = "a1",
            analyses = questions.mapIndexed { i, q ->
                DigitalQuestionAnalysis(
                    questionId = q.id,
                    questionIndex = i,
                    detectedType = q.type,
                    proposedAnswerText = "6",
                    proposedAnswer = DigitalAnswer.Numeric("6"),
                    explanation = "ok",
                    recheckSummary = "ok",
                    formatValid = true,
                    needsReview = false,
                    status = DigitalQuestionAiStatus.COMPLETED
                )
            }
        )
        val readyState = DigitalAiRunState.fromSnapshot(questions, allDone)
        assertTrue(readyState.isAllCompletedAndValidated)
        assertEquals("Все ответы готовы", readyState.summaryBannerText(3))
    }

    @Test
    fun partialRetryPreservesCompletedAnswersAndRejectsHallucinatedOptionIds() = runBlocking {
        val capturedRequests = mutableListOf<AiChatRequest>()
        val assistant = DigitalAssignmentAiAssistant { req ->
            capturedRequests += req
            val isRecheck = req.taskKind == "cdz_recheck"
            val content = req.messages.first().content
            when {
                isRecheck -> Result.success("""{"agrees":true,"summary":"Проверено","issue":""}""")
                content.contains("Вопрос плохой") -> Result.success(
                    """{"answerText":"нет","optionIds":["hallucinated_id"],"explanation":"не найдено","ambiguous":false,"uncertaintyReason":""}"""
                )
                else -> Result.success(
                    """{"answerText":"B","optionIds":["real_b"],"explanation":"Потому что B","ambiguous":false,"uncertaintyReason":""}"""
                )
            }
        }
        val q1 = DigitalQuestion(
            id = "q1",
            index = 0,
            type = DigitalQuestionType.SINGLE_CHOICE,
            prompt = "Вопрос хороший",
            options = listOf(DigitalQuestionOption("real_a", "A"), DigitalQuestionOption("real_b", "B"))
        )
        val q2 = DigitalQuestion(
            id = "q2",
            index = 1,
            type = DigitalQuestionType.SINGLE_CHOICE,
            prompt = "Вопрос плохой",
            options = listOf(DigitalQuestionOption("x1", "X1"), DigitalQuestionOption("x2", "X2"))
        )
        val assignment = DigitalAssignment(
            id = "a-test",
            homeworkId = "hw-1",
            materialExternalId = "m1",
            subjectId = "s1",
            subjectName = "Математика",
            title = "Тест",
            sourceKind = DigitalSourceKind.MESH_LIVE,
            questions = listOf(q1, q2)
        )
        val run1 = assistant.analyzeAssignment(assignment) { }.getOrThrow()
        assertEquals(DigitalQuestionAiStatus.COMPLETED, run1.analyses[0].resolvedStatus())
        assertEquals(DigitalQuestionAiStatus.FAILED, run1.analyses[1].resolvedStatus())
        assertEquals(DigitalAnswer.Empty, run1.analyses[1].proposedAnswer)
        assertTrue(capturedRequests.any { it.taskKind == "cdz_solve" && it.responseMimeType == "application/json" })
        assertTrue(capturedRequests.any { it.taskKind == "cdz_recheck" && it.responseMimeType == "application/json" })

        val callsBeforeRetry = capturedRequests.size
        val run2 = assistant.analyzeSubset(
            assignment = assignment,
            targetQuestionIds = setOf("q2"),
            existingAnalyses = run1.analyses
        ) { }.getOrThrow()
        // q1 MUST be preserved without re-calling AI for q1!
        val retryPrompts = capturedRequests.drop(callsBeforeRetry).map { it.messages.first().content }
        assertTrue(retryPrompts.none { it.contains("Вопрос хороший") })
        assertTrue(retryPrompts.any { it.contains("Вопрос плохой") })
        assertEquals(DigitalQuestionAiStatus.COMPLETED, run2.analyses[0].resolvedStatus())
        assertEquals(DigitalAnswer.SingleChoice("real_b"), run2.analyses[0].proposedAnswer)
    }

    @Test
    fun cacheFreshnessPolicyPreventsRedundantRepeatLaunchSyncs() {
        val t0 = 1_000_000L
        assertTrue(CacheFreshnessPolicy.isFresh(t0, CacheFreshnessPolicy.Tier.PERIODIC, t0 + 60_000L))
        assertFalse(CacheFreshnessPolicy.isFresh(t0, CacheFreshnessPolicy.Tier.PERIODIC, t0 + 21 * 60_000L))
        assertFalse(CacheFreshnessPolicy.shouldAutoSyncCloud(t0, pendingOutboxCount = 0, manual = false, nowMs = t0 + 20_000L))
        assertTrue(CacheFreshnessPolicy.shouldAutoSyncCloud(t0, pendingOutboxCount = 1, manual = false, nowMs = t0 + 1_000L))
        assertTrue(CacheFreshnessPolicy.shouldAutoSyncCloud(t0, pendingOutboxCount = 0, manual = true, nowMs = t0 + 1_000L))
        assertFalse(CacheFreshnessPolicy.shouldRefreshDeveloperStatus(t0, currentlyVerifiedDeveloper = false, nowMs = t0 + 10 * 60_000L))
        assertTrue(CacheFreshnessPolicy.shouldRefreshDeveloperStatus(t0, currentlyVerifiedDeveloper = true, nowMs = t0 + 6 * 60_000L))
        assertEquals("00:00", DelayedSubmitTimer.formatRemainingMillis(0L))
    }
}
