package app.schoolflow

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentDataSource
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalAssignmentSummary
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalBlankSlot
import app.schoolflow.digital.DigitalGridCell
import app.schoolflow.digital.DigitalGridSchema
import app.schoolflow.digital.DigitalMatchingPair
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionAvailability
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.DigitalTableSchema
import app.schoolflow.digital.isSupportedInteractive
import app.schoolflow.domain.DynamicsChartModel
import app.schoolflow.domain.DynamicsPeriodSeries
import app.schoolflow.domain.DynamicsPoint
import app.schoolflow.domain.DynamicsRange
import app.schoolflow.ui.orderedDynamicsPoints
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDate

class Release246PatchTest {

    @Test
    fun versionIs246AlphaV80() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun isSupportedInteractiveValidatesEveryQuestionTypeAndRejectsEmptyShells() {
        val opt = DigitalQuestionOption(id = "o1", text = "Вариант 1")
        val slot = DigitalBlankSlot(id = "b1", choices = listOf("a", "b"))

        assertTrue(DigitalQuestion(id = "q-single", type = DigitalQuestionType.SINGLE_CHOICE, options = listOf(opt)).isSupportedInteractive())
        assertFalse(DigitalQuestion(id = "q-single-empty", type = DigitalQuestionType.SINGLE_CHOICE).isSupportedInteractive())
        assertTrue(DigitalQuestion(id = "q-multi", type = DigitalQuestionType.MULTI_CHOICE, options = listOf(opt)).isSupportedInteractive())
        assertFalse(DigitalQuestion(id = "q-multi-empty", type = DigitalQuestionType.MULTI_CHOICE).isSupportedInteractive())
        assertTrue(DigitalQuestion(id = "q-text", type = DigitalQuestionType.TEXT_INPUT).isSupportedInteractive())
        assertTrue(DigitalQuestion(id = "q-num", type = DigitalQuestionType.NUMERIC_INPUT).isSupportedInteractive())
        assertTrue(DigitalQuestion(id = "q-math", type = DigitalQuestionType.MATH_EXPRESSION).isSupportedInteractive())
        assertTrue(
            DigitalQuestion(
                id = "q-match",
                type = DigitalQuestionType.MATCHING,
                matchingPairs = listOf(DigitalMatchingPair("l1", "A", "r1", "1"))
            ).isSupportedInteractive()
        )
        assertFalse(DigitalQuestion(id = "q-match-empty", type = DigitalQuestionType.MATCHING).isSupportedInteractive())
        assertTrue(
            DigitalQuestion(
                id = "q-order",
                type = DigitalQuestionType.ORDERING,
                orderingItems = listOf(opt)
            ).isSupportedInteractive()
        )
        assertFalse(DigitalQuestion(id = "q-order-empty", type = DigitalQuestionType.ORDERING).isSupportedInteractive())
        assertTrue(
            DigitalQuestion(
                id = "q-groups",
                type = DigitalQuestionType.GROUPS,
                options = listOf(opt)
            ).isSupportedInteractive()
        )
        assertFalse(DigitalQuestion(id = "q-groups-empty", type = DigitalQuestionType.GROUPS).isSupportedInteractive())
        assertTrue(
            DigitalQuestion(
                id = "q-table",
                type = DigitalQuestionType.TABLE_INPUT,
                tableSchema = DigitalTableSchema(rows = 2, columns = 2, inputCells = setOf("0:1"))
            ).isSupportedInteractive()
        )
        assertFalse(
            DigitalQuestion(
                id = "q-table-readonly",
                type = DigitalQuestionType.TABLE_INPUT,
                tableSchema = DigitalTableSchema(rows = 2, columns = 2, inputCells = emptySet())
            ).isSupportedInteractive()
        )
        assertTrue(
            DigitalQuestion(
                id = "q-grid",
                type = DigitalQuestionType.GRID_INPUT,
                gridSchema = DigitalGridSchema(
                    rows = listOf(0),
                    columns = listOf(0),
                    cells = mapOf("0:0" to DigitalGridCell(row = 0, column = 0, isInput = true))
                )
            ).isSupportedInteractive()
        )
        assertFalse(DigitalQuestion(id = "q-grid-empty", type = DigitalQuestionType.GRID_INPUT).isSupportedInteractive())
        assertTrue(
            DigitalQuestion(
                id = "q-inline",
                type = DigitalQuestionType.INLINE_CHOICE,
                blankSlots = listOf(slot)
            ).isSupportedInteractive()
        )
        assertTrue(
            DigitalQuestion(
                id = "q-blanks",
                type = DigitalQuestionType.FILL_BLANKS,
                blankSlots = listOf(slot)
            ).isSupportedInteractive()
        )
        assertFalse(DigitalQuestion(id = "q-blanks-empty", type = DigitalQuestionType.FILL_BLANKS).isSupportedInteractive())
        assertFalse(DigitalQuestion(id = "q-img", type = DigitalQuestionType.IMAGE_CONTENT).isSupportedInteractive())
        assertFalse(DigitalQuestion(id = "q-tbl-content", type = DigitalQuestionType.TABLE_CONTENT).isSupportedInteractive())
        assertFalse(DigitalQuestion(id = "q-material", type = DigitalQuestionType.INTERACTIVE_MATERIAL).isSupportedInteractive())
        assertFalse(DigitalQuestion(id = "q-unsupported", type = DigitalQuestionType.UNSUPPORTED).isSupportedInteractive())
    }

    @Test
    fun mapperDistinguishesAllFiveQuestionAvailabilityStatesAndGatesLaunch() {
        assertTrue(DigitalAssignmentMapper.parseExplicitZeroQuestions("0 заданий"))
        assertTrue(DigitalAssignmentMapper.parseExplicitZeroQuestions("0 вопросов"))
        assertFalse(DigitalAssignmentMapper.parseExplicitZeroQuestions("10 заданий"))
        assertFalse(DigitalAssignmentMapper.parseExplicitZeroQuestions("20 вопросов"))

        val hw = HomeworkEntity(
            id = "hw-246",
            subjectId = "phys",
            dueDay = LocalDate.of(2026, 12, 26).toEpochDay(),
            text = "ЦДЗ",
            diaryActivityKind = "digital_homework"
        )
        val zeroMaterial = StudyMaterialEntity(
            id = "m-zero",
            accountId = "acc-1",
            ownerKey = "local",
            homeworkId = hw.id,
            subjectId = "phys",
            subjectName = "Физика",
            externalId = "assigned:100:zero",
            title = "Без вопросов",
            materialType = StudyMaterialType.CDZ.name,
            status = "0 заданий",
            url = "https://uchebnik.mos.ru/exam/challenge/99001"
        )
        val zeroSummary = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(zeroMaterial), null)!!
        assertEquals(DigitalAvailabilityState.EMPTY, zeroSummary.availabilityState)
        assertEquals(0, zeroSummary.totalQuestions)
        assertEquals(DigitalQuestionAvailability.QUESTIONS_ABSENT, zeroSummary.questionAvailability)
        assertFalse(zeroSummary.canLaunchPassage)
        assertFalse(DigitalAssignmentMapper.isAvailableForList(zeroSummary))

        val confirmedMaterial = zeroMaterial.copy(id = "m-ok", externalId = "assigned:100:ok", status = "5 вопросов")
        val confirmedSummary = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(confirmedMaterial), null)!!
        assertEquals(DigitalQuestionAvailability.QUESTIONS_PRESENT, confirmedSummary.questionAvailability)
        assertTrue(confirmedSummary.canLaunchPassage)
        assertTrue(DigitalAssignmentMapper.isAvailableForList(confirmedSummary))

        val unverifiedMaterial = zeroMaterial.copy(id = "m-wait", externalId = "assigned:100:wait", status = "mode:execute")
        val loadingSummary = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(unverifiedMaterial), null)!!
        assertEquals(DigitalQuestionAvailability.LOADING, loadingSummary.questionAvailability)
        assertFalse(loadingSummary.canLaunchPassage)
        assertTrue(DigitalAssignmentMapper.isAvailableForList(loadingSummary))

        val errorSession = DigitalAssignmentSession(
            assignmentId = DigitalAssignmentMapper.assignmentIdFor(hw.id, unverifiedMaterial),
            ownerKey = "local",
            lastAvailabilityState = DigitalAvailabilityState.TRANSIENT_ERROR
        )
        val errorSummary = DigitalAssignmentMapper.buildSummary(hw, "Физика", listOf(unverifiedMaterial), errorSession)!!
        assertEquals(DigitalQuestionAvailability.LOAD_ERROR, errorSummary.questionAvailability)
        assertFalse(errorSummary.canLaunchPassage)
        assertTrue(DigitalAssignmentMapper.isAvailableForList(errorSummary))

        val unsupportedSummary = DigitalAssignmentSummary(
            assignmentId = "cdz:ext",
            homeworkId = hw.id,
            title = "Внешний модуль",
            subjectName = "Физика",
            dueEpochDay = hw.dueDay,
            sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
            officialUrl = "https://education.fizikon.ru/module/1",
            totalQuestions = 10,
            answeredQuestions = 0,
            officialCompleted = false,
            officialResultPercent = null,
            localCompleted = false,
            availabilityState = DigitalAvailabilityState.UNSUPPORTED
        )
        assertEquals(DigitalQuestionAvailability.UNSUPPORTED_FORMAT, unsupportedSummary.questionAvailability)
        assertFalse(unsupportedSummary.canLaunchPassage)
        assertFalse(DigitalAssignmentMapper.isAvailableForList(unsupportedSummary))
    }

    @Test
    fun refreshLiveMetadataPersistsEmptyUnsupportedAndClearsStaleError() = runBlocking {
        val tempDir = Files.createTempDirectory("cdz246").toFile()
        try {
            var nextLive: DigitalAssignment? = null
            val fakeSource = object : DigitalAssignmentDataSource {
                override suspend fun loadForHomework(
                    task: HomeworkEntity,
                    data: app.schoolflow.data.SchoolData,
                    materials: List<StudyMaterialEntity>,
                    targetAssignmentId: String?
                ): Result<DigitalAssignment> = Result.failure(UnsupportedOperationException())

                override suspend fun loadLiveChallengeMetadata(
                    ownerKey: String,
                    assignment: DigitalAssignment
                ): Result<DigitalAssignment> = Result.success(nextLive ?: assignment)

                override fun summarizeAll(
                    data: app.schoolflow.data.SchoolData,
                    materials: List<StudyMaterialEntity>,
                    sessions: Map<String, DigitalAssignmentSession>
                ): Map<String, DigitalAssignmentSummary> = emptyMap()
            }
            val repo = DigitalAssignmentRepository(tempDir, fakeSource)
            val base = DigitalAssignment(
                id = "cdz:live-246",
                homeworkId = "hw-live-246",
                materialExternalId = "assigned:1",
                subjectId = "math",
                subjectName = "Алгебра",
                title = "Тест",
                sourceKind = DigitalSourceKind.MESH_LIVE,
                challengeId = "12345"
            )
            repo.updateAvailability("local", base.id, DigitalAvailabilityState.TRANSIENT_ERROR)

            nextLive = base.copy(declaredQuestionCount = 0)
            val (_, emptySession) = repo.refreshLiveMetadata("local", base).getOrThrow()
            assertEquals(DigitalAvailabilityState.EMPTY, emptySession.lastAvailabilityState)

            nextLive = base.copy(declaredQuestionCount = 4)
            val (_, confirmedSession) = repo.refreshLiveMetadata("local", base).getOrThrow()
            assertEquals(DigitalAvailabilityState.CONFIRMED, confirmedSession.lastAvailabilityState)

            nextLive = base.copy(
                questions = listOf(DigitalQuestion(id = "only-img", type = DigitalQuestionType.IMAGE_CONTENT))
            )
            val (_, unsupportedSession) = repo.refreshLiveMetadata("local", base).getOrThrow()
            assertEquals(DigitalAvailabilityState.UNSUPPORTED, unsupportedSession.lastAvailabilityState)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun orderedDynamicsPointsContinuouslyOrdersAcrossPeriodsUnassignedAndLongGaps() {
        val start = LocalDate.of(2026, 9, 1).toEpochDay()
        val end = LocalDate.of(2026, 12, 26).toEpochDay()
        val p1 = DynamicsPeriodSeries(
            periodId = "p1",
            label = "1 триместр",
            startDay = start,
            endDay = start + 60,
            points = listOf(
                DynamicsPoint(start + 10, 4.0, 1, "p1"),
                DynamicsPoint(start + 55, 4.5, 2, "p1")
            )
        )
        val p2 = DynamicsPeriodSeries(
            periodId = "p2",
            label = "2 триместр",
            startDay = start + 61,
            endDay = end,
            points = listOf(
                DynamicsPoint(start + 95, 4.2, 1, "p2")
            )
        )
        val unassigned = DynamicsPeriodSeries(
            periodId = null,
            label = "",
            startDay = start,
            endDay = end,
            points = listOf(
                DynamicsPoint(start + 3, 5.0, 1, null)
            )
        )

        val ordered = orderedDynamicsPoints(
            DynamicsChartModel(
                range = DynamicsRange.YEAR,
                startDay = start,
                endDay = end,
                series = listOf(p1, p2, unassigned),
                yearAvailable = true
            )
        )
        assertEquals(listOf(start + 3, start + 10, start + 55, start + 95), ordered.map { it.epochDay })

        val empty = orderedDynamicsPoints(DynamicsChartModel(DynamicsRange.MONTH, start, end, emptyList(), false))
        assertTrue(empty.isEmpty())

        val single = orderedDynamicsPoints(
            DynamicsChartModel(DynamicsRange.MONTH, start, end, listOf(p2), false)
        )
        assertEquals(1, single.size)
        assertEquals(4.2, single.first().value, 0.0001)
    }
}
