package app.schoolflow

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalContentBlock
import app.schoolflow.digital.DigitalMaterialLoadState
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.engine.CdzRendererRegistry
import app.schoolflow.digital.engine.CdzStatusCard
import app.schoolflow.ui.SchoolTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Release250CdzEngineInstrumentedTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun rendererRegistryDisplaysEmbeddedTableAndPersistsSelectedAnswer() {
        var answer by mutableStateOf<DigitalAnswer>(DigitalAnswer.Empty)
        val q = DigitalQuestion(
            id = "ui-q1",
            index = 0,
            type = DigitalQuestionType.SINGLE_CHOICE,
            prompt = "Найдите значение по таблице:",
            blocks = listOf(
                DigitalContentBlock.TableBlock(
                    headers = listOf("t", "s"),
                    rows = listOf(listOf("2", "10"))
                )
            ),
            options = listOf(
                DigitalQuestionOption("a", "5"),
                DigitalQuestionOption("b", "20")
            )
        )
        rule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = true), applySystemBars = false) {
                CdzRendererRegistry.default.RenderLegacyQuestion(
                    question = q,
                    answer = answer,
                    onAnswerChange = { answer = it },
                    onOpenOfficialUrl = {}
                )
            }
        }
        rule.onNodeWithText("Найдите значение по таблице:").assertIsDisplayed()
        rule.onNodeWithText("10").assertIsDisplayed()
        rule.onNodeWithText("5").performClick()
        rule.runOnIdle {
            assertEquals(DigitalAnswer.SingleChoice("a"), answer)
        }
    }

    @Test
    fun statusCardsDifferentiateInformationalEmptyUnsupportedAndErrors() {
        var state by mutableStateOf(DigitalMaterialLoadState.UNSUPPORTED_FORMAT)
        var informational by mutableStateOf(true)
        rule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = true), applySystemBars = false) {
                CdzStatusCard(
                    loadState = state,
                    message = "",
                    isInformational = informational
                )
            }
        }
        rule.onNodeWithText("Учебный материал").assertIsDisplayed()

        rule.runOnIdle { informational = false; state = DigitalMaterialLoadState.EMPTY_MATERIALS }
        rule.onNodeWithText("Вопросы отсутствуют").assertIsDisplayed()

        rule.runOnIdle { state = DigitalMaterialLoadState.NETWORK_ERROR }
        rule.onNodeWithText("Ошибка сети").assertIsDisplayed()

        rule.runOnIdle { state = DigitalMaterialLoadState.AUTH_ERROR }
        rule.onNodeWithText("Требуется авторизация").assertIsDisplayed()

        rule.runOnIdle { state = DigitalMaterialLoadState.PARSE_ERROR }
        rule.onNodeWithText("Ошибка обработки ответа").assertIsDisplayed()

        rule.runOnIdle { state = DigitalMaterialLoadState.UNSUPPORTED_FORMAT }
        rule.onNodeWithText("Формат не поддерживается нативно").assertIsDisplayed()
    }
}
