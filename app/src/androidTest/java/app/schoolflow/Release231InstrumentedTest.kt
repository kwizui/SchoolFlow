package app.schoolflow

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.*
import app.schoolflow.ui.SchoolTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class Release231InstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun groupsQuestionRendersAndMovesItemsBetweenGroups() {
        val question = DigitalQuestion(
            id = "mesh-task:201",
            index = 0,
            type = DigitalQuestionType.GROUPS,
            prompt = "Распределите элементы по группам",
            groupHeaders = listOf(
                DigitalQuestionOption("g1", "Металлы", isGroupHeader = true),
                DigitalQuestionOption("g2", "Неметаллы", isGroupHeader = true)
            ),
            options = listOf(
                DigitalQuestionOption("i1", "Железо"),
                DigitalQuestionOption("i2", "Кислород")
            ),
            meshAnswerType = "answer/groups"
        )
        var captured: DigitalAnswer = DigitalAnswer.Empty
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                var ans by remember { mutableStateOf<DigitalAnswer>(DigitalAnswer.Empty) }
                DigitalQuestionRenderer(
                    question = question,
                    answer = ans,
                    onAnswerChange = {
                        ans = it
                        captured = it
                    },
                    onOpenOfficialUrl = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Металлы").assertIsDisplayed()
        composeRule.onNodeWithText("Неметаллы").assertIsDisplayed()
        composeRule.onAllNodesWithText("Железо").onFirst().performClick()
        assertTrue(captured is DigitalAnswer.Groups)
        assertEquals(setOf("i1"), (captured as DigitalAnswer.Groups).assignments["g1"])
    }

    @Test
    fun tableAndGridInputsRenderAndCaptureAnswers() {
        val gridQuestion = DigitalQuestion(
            id = "mesh-task:202",
            index = 0,
            type = DigitalQuestionType.GRID_INPUT,
            prompt = "Заполните сетку",
            gridSchema = DigitalGridSchema(
                rows = listOf(1),
                columns = listOf(1, 2),
                cells = mapOf(
                    "1:1" to DigitalGridCell(1, 1, isHeader = true, text = "Вода кипит при 100°C"),
                    "1:2" to DigitalGridCell(
                        1, 2, isInput = true, inputType = "cell-input/single-select",
                        options = listOf(DigitalQuestionOption("yes", "Верно"), DigitalQuestionOption("no", "Неверно"))
                    )
                )
            ),
            meshAnswerType = "answer/grid"
        )
        var captured: DigitalAnswer = DigitalAnswer.Empty
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                var ans by remember { mutableStateOf<DigitalAnswer>(DigitalAnswer.Empty) }
                DigitalQuestionRenderer(gridQuestion, ans, { ans = it; captured = it }, {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Вода кипит при 100°C").onFirst().assertIsDisplayed()
        composeRule.onNodeWithText("Верно").performClick()
        assertEquals(listOf("yes"), (captured as DigitalAnswer.GridCells).values["1:2"]?.optionIds)
    }

    @Test
    fun inlineChoiceAndModeSheetShowLiveMeshCopy() {
        val summary = DigitalAssignmentSummary(
            assignmentId = "cdz:live-1",
            homeworkId = "hw-live",
            title = "ЦДЗ: Химия",
            subjectName = "Химия",
            dueEpochDay = 20_500L,
            sourceKind = DigitalSourceKind.MESH_LIVE,
            officialUrl = "https://uchebnik.mos.ru/exam/challenge/777",
            totalQuestions = 5,
            answeredQuestions = 0,
            officialCompleted = false,
            officialResultPercent = null,
            localCompleted = false,
            challengeId = "777"
        )
        var picked: DigitalExecutionMode? = null
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DigitalAssignmentModeSheet(summary, dismiss = {}, onSelectMode = { picked = it })
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("МЭШ ЦДЗ", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Полностью с ИИ").assertIsDisplayed()
        composeRule.onNodeWithText("Самостоятельно").performClick()
        assertEquals(DigitalExecutionMode.SOLO, picked)
    }

    @Test
    fun liveQuestionsAndSyncedIdsPersistAcrossRestart() = runBlocking {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.filesDir, "digital_education_test_231")
        dir.deleteRecursively()
        try {
            val repo1 = DigitalAssignmentRepository(dir, DefaultDigitalAssignmentDataSource())
            val assignment = DigitalAssignment(
                id = "cdz:live-777",
                homeworkId = "hw-777",
                materialExternalId = "assigned:hw-777:1",
                subjectId = "s-1",
                subjectName = "Алгебра",
                title = "Живой тест",
                sourceKind = DigitalSourceKind.MESH_LIVE,
                challengeId = "777",
                questions = listOf(
                    DigitalQuestion(
                        id = "mesh-task:501", index = 0, type = DigitalQuestionType.NUMERIC_INPUT,
                        prompt = "3+3=?", meshTaskId = 501L, meshAnswerType = "answer/number"
                    )
                )
            )
            repo1.updateProgress("u1", assignment.id) {
                it.copy(answers = mapOf("mesh-task:501" to DigitalAnswer.Numeric("6")))
            }
            repo1.saveAiResult(
                "u1",
                assignment.id,
                DigitalAssignmentResult(assignmentId = assignment.id, isOfficialGrade = false)
            )
            val repo2 = DigitalAssignmentRepository(dir, DefaultDigitalAssignmentDataSource())
            repo2.ensureLoaded("u1")
            val restored = repo2.sessions.value[assignment.id]!!
            assertEquals(DigitalAnswer.Numeric("6"), restored.progress.answers["mesh-task:501"])
            assertFalse(restored.aiResult!!.isOfficialGrade)
        } finally {
            dir.deleteRecursively()
        }
    }
}
