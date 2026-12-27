package app.schoolflow

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.AppConfig
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.DigitalAssignmentSummary
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.engine.CdzContentClassification
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.SubjectGradesDetailScreen
import app.schoolflow.ui.TaskCard
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class Release252UiInstrumentedTest {

    @get:Rule
    val rule = createComposeRule()

    private val subject = SubjectEntity(id = "alg", name = "Алгебра", color = 0)
    private val hw = HomeworkEntity(
        id = "hw-252",
        subjectId = "alg",
        dueDay = LocalDate.of(2026, 12, 24).toEpochDay(),
        text = "Решить №10–15"
    )

    @Test
    fun homeworkCardHidesCheckButtonOriginalLinksAndViewOnlyMaterials() {
        val viewOnlySummary = DigitalAssignmentSummary(
            assignmentId = "cdz:view", homeworkId = hw.id, title = "Презентация к уроку",
            subjectName = "Алгебра", dueEpochDay = hw.dueDay, sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
            officialUrl = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch",
            totalQuestions = 0, answeredQuestions = 0, officialCompleted = false,
            officialResultPercent = null, localCompleted = false,
            availabilityState = DigitalAvailabilityState.UNSUPPORTED,
            isInformationalMaterial = true,
            classification = CdzContentClassification.ViewOnly(hasPresentation = true)
        )
        val loadingSummary = viewOnlySummary.copy(
            assignmentId = "cdz:loading", sourceKind = DigitalSourceKind.MESH_LIVE,
            totalQuestions = null, availabilityState = DigitalAvailabilityState.LOADING,
            isInformationalMaterial = false,
            classification = CdzContentClassification.Loading()
        )
        rule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = true), applySystemBars = false) {
                TaskCard(
                    task = hw, readOnly = true, attachmentCount = 0, subject = subject,
                    digitalSummaries = listOf(viewOnlySummary, loadingSummary),
                    onOpenDigital = {}, onOpen = {}, onToggleDone = {}, onToggleSubtask = {}, onPreviewPhoto = {}
                )
            }
        }
        rule.onNodeWithText("Алгебра").assertIsDisplayed()
        rule.onNodeWithText("Решить №10–15").assertIsDisplayed()
        rule.onNodeWithText("Проверить").assertDoesNotExist()
        rule.onNodeWithText("ЦДЗ МЭШ · проверка").assertDoesNotExist()
        rule.onNodeWithText("Открыть оригинал").assertDoesNotExist()
        rule.onNodeWithText("Открыть материал").assertDoesNotExist()
        rule.onNodeWithText("Презентация к уроку").assertDoesNotExist()
        rule.onNodeWithText("Пройти ЦДЗ").assertDoesNotExist()
    }

    @Test
    fun homeworkCardShowsPassCdzOnlyWhenInteractiveConfirmed() {
        val quizSummary = DigitalAssignmentSummary(
            assignmentId = "cdz:quiz", homeworkId = hw.id, title = "Тест по теме",
            subjectName = "Алгебра", dueEpochDay = hw.dueDay, sourceKind = DigitalSourceKind.MESH_LIVE,
            officialUrl = "https://uchebnik.mos.ru/exam/challenge/55555",
            totalQuestions = 5, answeredQuestions = 0, officialCompleted = false,
            officialResultPercent = null, localCompleted = false,
            availabilityState = DigitalAvailabilityState.CONFIRMED,
            validatedQuestionCount = 5,
            classification = CdzContentClassification.Interactive(questionCount = 5, challengeId = "55555")
        )
        rule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = true), applySystemBars = false) {
                TaskCard(
                    task = hw, readOnly = true, attachmentCount = 0, subject = subject,
                    digitalSummaries = listOf(quizSummary),
                    onOpenDigital = {}, onOpen = {}, onToggleDone = {}, onToggleSubtask = {}, onPreviewPhoto = {}
                )
            }
        }
        rule.onNodeWithText("Пройти ЦДЗ").assertIsDisplayed()
        rule.onNodeWithText("Проверить").assertDoesNotExist()
    }

    @Test
    fun subjectDynamicsChartNeverShowsTick1ForGrade2Grade5OrYearMode() {
        val today = LocalDate.of(2026, 12, 26)
        val year = AcademicYearEntity(
            "y1",
            LocalDate.of(2026, 9, 1).toEpochDay(),
            LocalDate.of(2027, 5, 31).toEpochDay()
        )
        val p1 = AcademicPeriodEntity(
            "p1", "y1", PeriodKind.QUARTER, "1 четверть",
            LocalDate.of(2026, 9, 1).toEpochDay(),
            LocalDate.of(2026, 10, 31).toEpochDay(), orderIndex = 1
        )
        val p2 = AcademicPeriodEntity(
            "p2", "y1", PeriodKind.QUARTER, "2 четверть",
            LocalDate.of(2026, 11, 1).toEpochDay(),
            LocalDate.of(2026, 12, 31).toEpochDay(), isCurrent = true, orderIndex = 2
        )
        val dataWith2 = SchoolData(
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false, academicSystem = PeriodKind.QUARTER),
            subjects = listOf(subject),
            years = listOf(year),
            periods = listOf(p1, p2),
            grades = listOf(
                GradeEntity("g1", "alg", 2, 1.0, "answer", today.minusDays(2).toEpochDay(), periodId = "p2")
            )
        )
        rule.setContent {
            SchoolTheme(dataWith2.config, applySystemBars = false) {
                SubjectGradesDetailScreen(
                    subjectId = "alg",
                    initialPeriodId = "p2",
                    profileId = "acc-252",
                    data = dataWith2,
                    periodFinalGrades = emptyList(),
                    today = today,
                    weighted = true,
                    openGrade = {},
                    back = {}
                )
            }
        }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("5").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("4").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("3").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("2").fetchSemanticsNodes().isNotEmpty())
        rule.onNodeWithText("1").assertDoesNotExist()

        rule.onNodeWithText("Год").performClick()
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("5").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("2").fetchSemanticsNodes().isNotEmpty())
        rule.onNodeWithText("1").assertDoesNotExist()
    }
}
