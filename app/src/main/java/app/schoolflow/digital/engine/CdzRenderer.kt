package app.schoolflow.digital.engine

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalMaterialLoadState
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionRenderer
import app.schoolflow.ui.Caption
import app.schoolflow.ui.LocalFlow

private val CdzSurface: Color @Composable get() = LocalFlow.current.raised

data class CdzRenderContext(
    val question: CdzQuestion,
    val answer: DigitalAnswer,
    val onAnswerChange: (DigitalAnswer) -> Unit,
    val onOpenOfficialUrl: (String) -> Unit,
    val imageLoader: (suspend (String) -> ByteArray?)? = null
)

typealias CdzQuestionComposable = @Composable (CdzRenderContext) -> Unit

/**
 * Extensible Compose rendering registry for the Universal CDZ Engine.
 * Delegates standard question categories directly to SchoolFlow's existing AMOLED Dark Minimal
 * [DigitalQuestionRenderer] components while allowing custom renderers to be registered per
 * [CdzQuestionCategory] without growing monolithic switch blocks.
 */
class CdzRendererRegistry(
    private val customRenderers: Map<CdzQuestionCategory, CdzQuestionComposable> = emptyMap()
) {
    fun register(category: CdzQuestionCategory, renderer: CdzQuestionComposable): CdzRendererRegistry =
        CdzRendererRegistry(customRenderers + (category to renderer))

    @Composable
    fun RenderQuestion(
        question: CdzQuestion,
        answer: DigitalAnswer,
        onAnswerChange: (DigitalAnswer) -> Unit,
        onOpenOfficialUrl: (String) -> Unit,
        modifier: Modifier = Modifier,
        imageLoader: (suspend (String) -> ByteArray?)? = null
    ) {
        val custom = customRenderers[question.category]
        if (custom != null) {
            Box(modifier = modifier) {
                custom(
                    CdzRenderContext(
                        question = question,
                        answer = answer,
                        onAnswerChange = onAnswerChange,
                        onOpenOfficialUrl = onOpenOfficialUrl,
                        imageLoader = imageLoader
                    )
                )
            }
        } else {
            DigitalQuestionRenderer(
                question = question.toLegacyQuestion(),
                answer = answer,
                onAnswerChange = onAnswerChange,
                onOpenOfficialUrl = onOpenOfficialUrl,
                modifier = modifier,
                imageLoader = imageLoader
            )
        }
    }

    @Composable
    fun RenderLegacyQuestion(
        question: DigitalQuestion,
        answer: DigitalAnswer,
        onAnswerChange: (DigitalAnswer) -> Unit,
        onOpenOfficialUrl: (String) -> Unit,
        modifier: Modifier = Modifier,
        imageLoader: (suspend (String) -> ByteArray?)? = null
    ) {
        RenderQuestion(
            question = question.toCdzQuestion(),
            answer = answer,
            onAnswerChange = onAnswerChange,
            onOpenOfficialUrl = onOpenOfficialUrl,
            modifier = modifier,
            imageLoader = imageLoader
        )
    }

    companion object {
        val default: CdzRendererRegistry = CdzRendererRegistry()
    }
}

/**
 * Pure AMOLED Minimal Dark status banner used across engine states so informational study
 * materials, empty tasks, unsupported formats, network errors, session expiry, and parse errors
 * are always clearly differentiated.
 */
@Composable
fun CdzStatusCard(
    loadState: DigitalMaterialLoadState,
    message: String,
    isInformational: Boolean = false,
    modifier: Modifier = Modifier
) {
    val c = LocalFlow.current
    val (title, tint, detail) = when {
        loadState == DigitalMaterialLoadState.LOADING -> Triple(
            "Загрузка материалов…",
            c.accent,
            message.ifBlank { "Запрашиваем материалы и ссылку запуска ЦДЗ из МЭШ." }
        )
        isInformational -> Triple(
            "Учебный материал",
            c.accent,
            message.ifBlank { "Этот материал предназначен для изучения. Интерактивный тест отсутствует." }
        )
        loadState == DigitalMaterialLoadState.EMPTY_MATERIALS -> Triple(
            "Вопросы отсутствуют",
            c.secondary,
            message.ifBlank { "В этом задании нет интерактивных вопросов." }
        )
        loadState == DigitalMaterialLoadState.NETWORK_ERROR -> Triple(
            "Ошибка сети",
            c.amber,
            message.ifBlank { "Проверьте подключение к интернету и повторите загрузку." }
        )
        loadState == DigitalMaterialLoadState.AUTH_ERROR -> Triple(
            "Требуется авторизация",
            c.red,
            message.ifBlank { "Сессия МЭШ истекла или доступ ограничен. Повторите вход или обновите сессию." }
        )
        loadState == DigitalMaterialLoadState.PARSE_ERROR -> Triple(
            "Ошибка обработки ответа",
            c.amber,
            message.ifBlank { "Не удалось разобрать ответ МЭШ. Попробуйте загрузить материалы снова." }
        )
        loadState == DigitalMaterialLoadState.SERVICE_UNAVAILABLE -> Triple(
            "Сервис временно недоступен",
            c.amber,
            message.ifBlank { "Сервер МЭШ временно не отвечает. Повторите попытку позже." }
        )
        else -> Triple(
            "Формат не поддерживается нативно",
            c.secondary,
            message.ifBlank { "Этот формат задания пока нельзя пройти в SchoolFlow. Откройте его на официальной странице." }
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CdzSurface)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (loadState == DigitalMaterialLoadState.LOADING) {
                CircularProgressIndicator(Modifier.size(16.dp), color = c.accent, strokeWidth = 2.dp)
            } else {
                Box(Modifier.size(8.dp).clip(CircleShape).background(tint))
            }
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = tint
            )
        }
        Caption(detail, color = c.secondary)
    }
}
