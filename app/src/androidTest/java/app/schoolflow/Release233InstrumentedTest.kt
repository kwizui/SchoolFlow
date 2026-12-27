package app.schoolflow

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.ai.AiPreferences
import app.schoolflow.data.AppConfig
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.*
import app.schoolflow.ui.SchoolTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class Release233InstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun rendersDistinctMaterialLoadStatesAndSupportsRetryWithoutRestart() {
        val sampleAssignment = DigitalAssignment(
            id = "cdz:233", homeworkId = "hw-233", materialExternalId = "assigned:50123:uuid",
            subjectId = "s1", subjectName = "Алгебра", title = "ЦДЗ: Логарифмы",
            sourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
            officialUrl = "",
            providerNote = "Тест"
        )
        val stateHolder = mutableStateOf(DigitalMaterialLoadState.LOADING)
        var retries = 0

        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    OfficialLinkOnlyBody(
                        assignment = sampleAssignment,
                        loadState = stateHolder.value,
                        serverBusy = stateHolder.value == DigitalMaterialLoadState.LOADING,
                        hintBusy = false,
                        hintError = null,
                        adHocResponse = null,
                        onRetryLoad = { retries++ },
                        onOpenEmbeddedWeb = {},
                        onOpenBrowser = {},
                        onOpenOfficialSummary = null,
                        onAskAdHoc = {}
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Загрузка материалов…").assertIsDisplayed()

        composeRule.runOnIdle { stateHolder.value = DigitalMaterialLoadState.NETWORK_ERROR }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Ошибка сети").assertIsDisplayed()
        composeRule.onNodeWithText("Повторить загрузку").performClick()
        assertEquals(1, retries)

        composeRule.runOnIdle { stateHolder.value = DigitalMaterialLoadState.AUTH_ERROR }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Ошибка авторизации").assertIsDisplayed()

        composeRule.runOnIdle { stateHolder.value = DigitalMaterialLoadState.PARSE_ERROR }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Ошибка обработки ответа").assertIsDisplayed()

        composeRule.runOnIdle { stateHolder.value = DigitalMaterialLoadState.SERVICE_UNAVAILABLE }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Сервис временно недоступен").assertIsDisplayed()

        composeRule.runOnIdle { stateHolder.value = DigitalMaterialLoadState.EMPTY_MATERIALS }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Материалы отсутствуют").assertIsDisplayed()
    }

    @Test
    fun viewModelRetriesAfterNetworkFailureAndRecoversIntoMeshLive() = runBlocking {
        val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.filesDir, "digital_233_retry_test").apply { deleteRecursively() }
        var attempts = 0
        try {
            val ds = object : DigitalAssignmentDataSource {
                override suspend fun loadForHomework(
                    task: HomeworkEntity,
                    data: SchoolData,
                    materials: List<StudyMaterialEntity>,
                    targetAssignmentId: String?
                ) = Result.success(
                    DigitalAssignment(
                        id = "cdz:retry", homeworkId = task.id,
                        materialExternalId = "assigned:50123:3f7a8cc9-8b4f-764e-e18f-136c843461ee",
                        subjectId = "s1", subjectName = "Физика", title = "ЦДЗ: Законы Ньютона",
                        sourceKind = DigitalSourceKind.MESH_LIVE,
                        materialUuid = "3f7a8cc9-8b4f-764e-e18f-136c843461ee"
                    )
                )

                override suspend fun loadLiveChallengeMetadata(
                    ownerKey: String,
                    assignment: DigitalAssignment
                ): Result<DigitalAssignment> {
                    attempts++
                    return when (attempts) {
                        1 -> Result.failure(MeshCdzNetworkException("Нет интернета"))
                        2 -> Result.failure(MeshCdzServiceUnavailableException(503, "503"))
                        else -> Result.success(
                            assignment.copy(
                                sourceKind = DigitalSourceKind.MESH_LIVE,
                                challengeId = "888999",
                                resolvedLaunchUrl = "https://uchebnik.mos.ru/exam/challenge/888999"
                            )
                        )
                    }
                }

                override fun summarizeAll(
                    data: SchoolData,
                    materials: List<StudyMaterialEntity>,
                    sessions: Map<String, DigitalAssignmentSession>
                ) = emptyMap<String, DigitalAssignmentSummary>()
            }
            val repo = DigitalAssignmentRepository(dir, ds)
            val assistant = DigitalAssignmentAiAssistant(AiPreferences(ctx)) { Result.failure(IllegalStateException()) }
            val vm = DigitalAssignmentViewModel(repo, assistant)
            val hw = HomeworkEntity(id = "h233", subjectId = "s1", title = "", text = "", dueDay = 20_500L)
            val mat = StudyMaterialEntity(
                id = "m233", accountId = "a1", ownerKey = "u1",
                externalId = "assigned:50123:3f7a8cc9-8b4f-764e-e18f-136c843461ee",
                homeworkId = "h233", title = "ЦДЗ: Законы Ньютона",
                materialType = StudyMaterialType.CDZ.name, url = ""
            )

            vm.openAssignment("u1", hw, SchoolData(homework = listOf(hw)), listOf(mat), DigitalExecutionMode.SOLO)
            Thread.sleep(250)
            assertEquals(DigitalMaterialLoadState.NETWORK_ERROR, vm.uiState.value.loadState)
            assertFalse(vm.uiState.value.serverBusy)

            vm.retryLiveMetadata()
            Thread.sleep(250)
            assertEquals(DigitalMaterialLoadState.SERVICE_UNAVAILABLE, vm.uiState.value.loadState)

            vm.retryLiveMetadata()
            Thread.sleep(250)
            assertEquals(DigitalMaterialLoadState.READY, vm.uiState.value.loadState)
            assertEquals("888999", vm.uiState.value.assignment?.challengeId)
            assertTrue(vm.uiState.value.assignment?.sourceKind == DigitalSourceKind.MESH_LIVE)
        } finally {
            dir.deleteRecursively()
        }
    }
}
