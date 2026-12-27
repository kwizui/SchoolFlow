package app.schoolflow

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.AppConfig
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.*
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.TaskCard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class Release232InstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun saveScreenshot(name: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.filesDir, "screenshots_232").apply { mkdirs() }
        val bmp = composeRule.onAllNodes(isRoot()).onLast().captureToImage().asAndroidBitmap()
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
        }
    }

    @Test
    fun capturesModePickerAndModeSwitcherAndChecksDesignCopy() {
        val summary = DigitalAssignmentSummary(
            assignmentId = "cdz:live-1", homeworkId = "hw-1", title = "ЦДЗ: Квадратные уравнения",
            subjectName = "Алгебра", dueEpochDay = 20_500L, sourceKind = DigitalSourceKind.MESH_LIVE,
            officialUrl = "https://uchebnik.mos.ru/exam/challenge/777", totalQuestions = 8,
            answeredQuestions = 2, officialCompleted = false, officialResultPercent = null,
            localCompleted = false, challengeId = "777"
        )
        var selected: DigitalExecutionMode? = null
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                DigitalModeSwitcherSheet(
                    activeMode = DigitalExecutionMode.AI_HINTS,
                    dismiss = {},
                    onSelectMode = { selected = it }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Сменить режим").assertIsDisplayed()
        composeRule.onNodeWithText("Ответы, текущий вопрос и попытка сохраняются").assertIsDisplayed()
        saveScreenshot("mode_switcher_232")
        composeRule.onNodeWithText("Полностью с ИИ").performClick()
        composeRule.onNodeWithText("Установить отлегу?").assertIsDisplayed()
        composeRule.onNodeWithText("Без отлеги").performClick()
        composeRule.waitUntil(3_000) { selected != null }
        assertEquals(DigitalExecutionMode.AI_FULL_REVIEW, selected)
        assertNotNull(summary.challengeId)
    }

    @Test
    fun runnerSwitchModePreservesAnswersWithoutCreatingNewAttempt() = runBlocking {
        val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.filesDir, "digital_232_switch_test").apply { deleteRecursively() }
        var startCalls = 0
        try {
            val ds = object : DigitalAssignmentDataSource {
                override suspend fun loadForHomework(
                    task: HomeworkEntity,
                    data: SchoolData,
                    materials: List<StudyMaterialEntity>,
                    targetAssignmentId: String?
                ) = Result.success(
                    DigitalAssignment(
                        id = "cdz:live-s", homeworkId = task.id, materialExternalId = "assigned:h:1",
                        subjectId = "s-1", subjectName = "Алгебра", title = "Логарифмы",
                        sourceKind = DigitalSourceKind.MESH_LIVE, challengeId = "777",
                        questions = DigitalAssignmentMapper.demoPracticeQuestions("cdz:live-s", "Логарифмы")
                    )
                )

                override suspend fun startOrResumeAttempt(ownerKey: String, assignment: DigitalAssignment): Result<Pair<Long, List<DigitalQuestion>>> {
                    startCalls++
                    return Result.success(9001L to assignment.questions)
                }

                override fun summarizeAll(data: SchoolData, materials: List<StudyMaterialEntity>, sessions: Map<String, DigitalAssignmentSession>) =
                    emptyMap<String, DigitalAssignmentSummary>()
            }
            val repo = DigitalAssignmentRepository(dir, ds)
            val assistant = DigitalAssignmentAiAssistant(app.schoolflow.ai.AiPreferences(ctx)) {
                Result.success("""{"answerText":"x = 9","optionIds":["c"],"explanation":"2^3+1=9","ambiguous":false,"agrees":true,"summary":"Верно"}""")
            }
            val vm = DigitalAssignmentViewModel(repo, assistant)
            val hw = HomeworkEntity(id = "h1", subjectId = "s-1", title = "", text = "", dueDay = 20_500L)
            val mat = StudyMaterialEntity(
                id = "m1", accountId = "a1", ownerKey = "u1", externalId = "assigned:h1:1",
                homeworkId = "h1", title = "Логарифмы", materialType = StudyMaterialType.CDZ.name,
                url = "https://uchebnik.mos.ru/exam/challenge/777"
            )
            vm.openAssignment("u1", hw, SchoolData(homework = listOf(hw)), listOf(mat), DigitalExecutionMode.SOLO)
            Thread.sleep(300)
            vm.startOrResumeLiveAttempt()
            Thread.sleep(300)
            assertEquals(1, startCalls)

            val firstQId = vm.uiState.value.assignment!!.questions[0].id
            vm.updateAnswer(firstQId, DigitalAnswer.SingleChoice("c"))
            vm.navigateToQuestion(2)
            Thread.sleep(200)

            // Switch SOLO -> AI_HINTS -> AI_FULL_REVIEW -> SOLO
            vm.switchMode(DigitalExecutionMode.AI_HINTS)
            Thread.sleep(200)
            assertEquals(DigitalAnswer.SingleChoice("c"), vm.uiState.value.session?.progress?.answers?.get(firstQId))
            assertEquals(2, vm.uiState.value.session?.progress?.currentQuestionIndex)

            vm.switchMode(DigitalExecutionMode.AI_FULL_REVIEW)
            Thread.sleep(400)
            assertEquals(DigitalScreenPhase.AI_ASSISTANT, vm.uiState.value.phase)
            assertEquals(DigitalAnswer.SingleChoice("c"), vm.uiState.value.session?.progress?.answers?.get(firstQId))

            vm.switchMode(DigitalExecutionMode.SOLO)
            Thread.sleep(200)
            assertEquals(DigitalScreenPhase.RUNNER, vm.uiState.value.phase)
            assertEquals(2, vm.uiState.value.session?.progress?.currentQuestionIndex)
            // Crucial invariant: switching modes NEVER creates a new server attempt!
            assertEquals(1, startCalls)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun capturesRunnerAndAiAssistantScreens() {
        val assignment = DigitalAssignment(
            id = "cdz:snap", homeworkId = "hw-snap", materialExternalId = "m-snap",
            subjectId = "alg", subjectName = "Алгебра", title = "ЦДЗ: Логарифмы",
            sourceKind = DigitalSourceKind.DEMO_PRACTICE, isGraded = false,
            questions = DigitalAssignmentMapper.demoPracticeQuestions("cdz:snap", "Логарифмы")
        )
        val result = DigitalAssignmentResult(
            assignmentId = "cdz:snap",
            totalElapsedMs = 3_400L,
            isOfficialGrade = false,
            analyses = listOf(
                DigitalQuestionAnalysis(
                    questionId = assignment.questions[0].id, questionIndex = 0,
                    detectedType = DigitalQuestionType.SINGLE_CHOICE,
                    proposedAnswerText = "x = 9", proposedAnswer = DigitalAnswer.SingleChoice("c"),
                    explanation = "log₂(x - 1) = 3 ⇒ x - 1 = 8 ⇒ x = 9.",
                    recheckSummary = "Проверка подстановкой пройдена",
                    formatValid = true, needsReview = false
                ),
                DigitalQuestionAnalysis(
                    questionId = assignment.questions[1].id, questionIndex = 1,
                    detectedType = DigitalQuestionType.MULTI_CHOICE,
                    proposedAnswerText = "Свойства 1, 2, 4",
                    explanation = "Логарифм суммы не равен произведению логарифмов.",
                    recheckSummary = "Требуется подтверждение",
                    formatValid = false, needsReview = true,
                    uncertaintyReason = "Проверьте набор вариантов вручную"
                )
            )
        )
        val showAi = mutableStateOf(false)
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    if (!showAi.value) {
                        var ans by remember { mutableStateOf<DigitalAnswer>(DigitalAnswer.SingleChoice("c")) }
                        Box(Modifier.padding(20.dp)) {
                            DigitalQuestionRenderer(
                                question = assignment.questions[0],
                                answer = ans,
                                onAnswerChange = { ans = it },
                                onOpenOfficialUrl = {}
                            )
                        }
                    } else {
                        DigitalAiAssistantScreen(
                            assignment = assignment,
                            result = result,
                            runState = DigitalAiRunState(
                                stage = DigitalAiStage.REVIEW_AND_CONFIRM,
                                processedCount = 2,
                                totalCount = 2,
                                elapsedMs = 3_400L
                            ),
                            activeMode = DigitalExecutionMode.AI_FULL_REVIEW,
                            notice = null,
                            onDismissNotice = {},
                            onSwitchMode = {},
                            onStartOrRetryAll = {},
                            onStop = {},
                            onRetryQuestion = {},
                            onEditAnswer = { _, _, _ -> },
                            onApplyDrafts = {},
                            onReturnToSolo = {},
                            onOpenQuestion = {},
                            onConfirmSubmit = {},
                            back = {}
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        saveScreenshot("runner_question_232")
        composeRule.runOnIdle { showAi.value = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Сменить режим").assertIsDisplayed()
        composeRule.onAllNodesWithText("Повторить").onFirst().assertExists()
        composeRule.onNodeWithText("5. Решение готово").assertIsDisplayed()
        saveScreenshot("ai_assistant_232")
    }

    @Test
    fun capturesInlineGapQuestionAndMultiScreenViewModelRunner() {
        val inlineQ = DigitalQuestion(
            id = "mesh-inline-1", index = 0, type = DigitalQuestionType.INLINE_CHOICE,
            prompt = "Вставьте пропущенное слово",
            blankTemplate = "Логарифмом числа b по основанию a называют {g1}, в который возводят {g2}.",
            blankSlots = listOf(
                DigitalBlankSlot("g1", "выбрать", listOf("показатель", "множитель"), listOf("a1", "a2")),
                DigitalBlankSlot("g2", "выбрать", listOf("основание a", "единицу"), listOf("b1", "b2"))
            )
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.fillMaxSize().background(Color.Black).padding(20.dp)) {
                    var ans by remember { mutableStateOf<DigitalAnswer>(DigitalAnswer.FillBlanks(mapOf("g1" to "a1"))) }
                    DigitalQuestionRenderer(inlineQ, ans, { ans = it }, {})
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("показатель", substring = true).onFirst().assertExists()
        saveScreenshot("runner_inline_232")
    }

    @Test
    fun capturesFullRunnerChromeAndNarrow360dpAndMultiCdzHomeworkCard() {
        val qs = DigitalAssignmentMapper.demoPracticeQuestions("cdz:full", "Логарифмы")
        val liveAssignment = DigitalAssignment(
            id = "cdz:full", homeworkId = "hw-f", materialExternalId = "assigned:hw-f:1",
            subjectId = "alg", subjectName = "Алгебра", title = "ЦДЗ: Логарифмы",
            sourceKind = DigitalSourceKind.MESH_LIVE, isGraded = true, challengeId = "888",
            questions = qs
        )
        val lastIdx = qs.lastIndex
        val liveSession = DigitalAssignmentSession(
            assignmentId = "cdz:full",
            ownerKey = "u1",
            meshAttemptId = 42L,
            progress = DigitalAssignmentProgress(
                currentQuestionIndex = lastIdx,
                answers = mapOf(qs[0].id to DigitalAnswer.SingleChoice("c")),
                mode = DigitalExecutionMode.AI_HINTS
            )
        )
        val hw = HomeworkEntity(
            id = "hw-multi-card", subjectId = "alg", title = "Параграф 14",
            text = "Устно ответить на вопросы в конце главы", dueDay = 20_500L
        )
        val subject = SubjectEntity(id = "alg", name = "Алгебра")
        val summaries = listOf(
            DigitalAssignmentSummary(
                assignmentId = "cdz:1", homeworkId = hw.id, title = "Тренажёр: свойства логарифмов",
                subjectName = "Алгебра", dueEpochDay = 20_500L, sourceKind = DigitalSourceKind.MESH_LIVE,
                officialUrl = "https://uchebnik.mos.ru/exam/challenge/1", totalQuestions = 6,
                answeredQuestions = 2, officialCompleted = false, officialResultPercent = null,
                localCompleted = false, challengeId = "1",
                availabilityState = DigitalAvailabilityState.CONFIRMED
            ),
            DigitalAssignmentSummary(
                assignmentId = "cdz:2", homeworkId = hw.id, title = "Контрольный тест по разделу",
                subjectName = "Алгебра", dueEpochDay = 20_500L, sourceKind = DigitalSourceKind.MESH_LIVE,
                officialUrl = "https://uchebnik.mos.ru/exam/challenge/2", totalQuestions = 10,
                answeredQuestions = 0, officialCompleted = true, officialResultPercent = 90,
                localCompleted = true, challengeId = "2", officialScoreText = "9 / 10 (90%)",
                availabilityState = DigitalAvailabilityState.CONFIRMED
            )
        )
        val mode = mutableStateOf(0)
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                when (mode.value) {
                    0 -> DigitalRunnerContent(
                        assignment = liveAssignment,
                        session = liveSession,
                        activeMode = DigitalExecutionMode.AI_HINTS,
                        serverBusy = false,
                        isCurrentSynced = false,
                        unsyncedCount = 1,
                        notice = null,
                        hintBusy = false,
                        hintError = null,
                        adHocResponse = null,
                        imageLoader = { null },
                        onDismissNotice = {},
                        onSwitchMode = {},
                        onBack = {},
                        onOpenBrowser = {},
                        onOpenEmbeddedWeb = {},
                        onOpenAiAssistant = {},
                        onOpenOfficialSummary = {},
                        onOpenHints = {},
                        onNavigate = {},
                        onAnswerChange = { _, _ -> },
                        onCheckAnswer = {},
                        onSaveServer = {},
                        onRequestFinishMesh = {},
                        onAskAdHoc = {}
                    )
                    1 -> Box(Modifier.width(360.dp).height(760.dp)) {
                        DigitalRunnerContent(
                            assignment = liveAssignment,
                            session = liveSession,
                            activeMode = DigitalExecutionMode.AI_HINTS,
                            serverBusy = false,
                            isCurrentSynced = false,
                            unsyncedCount = 1,
                            notice = null,
                            hintBusy = false,
                            hintError = null,
                            adHocResponse = null,
                            imageLoader = { null },
                            onDismissNotice = {},
                            onSwitchMode = {},
                            onBack = {},
                            onOpenBrowser = {},
                            onOpenEmbeddedWeb = {},
                            onOpenAiAssistant = {},
                            onOpenOfficialSummary = {},
                            onOpenHints = {},
                            onNavigate = {},
                            onAnswerChange = { _, _ -> },
                            onCheckAnswer = {},
                            onSaveServer = {},
                            onRequestFinishMesh = {},
                            onAskAdHoc = {}
                        )
                    }
                    2 -> DigitalAssignmentModeSheet(summaries[0], dismiss = {}, onSelectMode = {})
                    else -> Box(Modifier.fillMaxSize().background(Color.Black).padding(16.dp)) {
                        TaskCard(
                            task = hw,
                            readOnly = true,
                            attachmentCount = 0,
                            subject = subject,
                            digitalSummaries = summaries,
                            onOpenDigital = {},
                            onOpen = {},
                            onToggleDone = {},
                            onToggleSubtask = {},
                            onPreviewPhoto = {}
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Сменить режим").assertIsDisplayed()
        composeRule.onNodeWithText("Подсказка ИИ").assertIsDisplayed()
        composeRule.onNodeWithText("Завершить").assertIsDisplayed()
        saveScreenshot("full_runner_ai_hints_232")

        composeRule.runOnIdle { mode.value = 1 }
        composeRule.waitForIdle()
        saveScreenshot("full_runner_360dp_232")

        composeRule.runOnIdle { mode.value = 2 }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Как будем проходить?").assertIsDisplayed()
        saveScreenshot("mode_picker_232")

        composeRule.runOnIdle { mode.value = 3 }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Пройти ЦДЗ").assertCountEquals(2)
        saveScreenshot("homework_multi_cdz_232")
    }
}
