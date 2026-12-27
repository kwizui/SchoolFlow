package app.schoolflow.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * All 12 explicit lifecycle states of the AI Agent Activity Engine (Section 5.2).
 */
enum class AgentActivityPhase {
    IDLE,
    PREPARING,
    PROCESSING,
    CALLING_TOOL,
    RECEIVING_TOOL_RESULT,
    VALIDATING,
    GENERATING_RESPONSE,
    AWAITING_CONFIRMATION,
    APPLYING_CHANGES,
    COMPLETED,
    CANCELLED,
    ERROR
}

/**
 * Single factual user-visible activity step for the collapsible «Процесс работы» summary.
 * Never holds raw tool JSON, system prompts, API keys, or hidden reasoning tokens.
 */
data class AgentActivityStep(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val done: Boolean = true,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Snapshot of live AI Agent activity rendered in AMOLED Minimalistic UI.
 */
data class AgentActivityState(
    val phase: AgentActivityPhase = AgentActivityPhase.IDLE,
    val currentStatus: String? = null,
    val steps: List<AgentActivityStep> = emptyList(),
    val errorDetail: String? = null
) {
    val isActive: Boolean
        get() = phase in setOf(
            AgentActivityPhase.PREPARING,
            AgentActivityPhase.PROCESSING,
            AgentActivityPhase.CALLING_TOOL,
            AgentActivityPhase.RECEIVING_TOOL_RESULT,
            AgentActivityPhase.VALIDATING,
            AgentActivityPhase.GENERATING_RESPONSE,
            AgentActivityPhase.APPLYING_CHANGES
        )
}

/**
 * Structured real-time events emitted by [DirectGeminiApiClient.streamChatWithTools].
 */
internal sealed interface AgentToolActivityEvent {
    data class ToolStarted(val toolName: String) : AgentToolActivityEvent
    data class ToolCompleted(val toolName: String, val ok: Boolean, val stagedAction: PendingAgentAction?) : AgentToolActivityEvent
    data object FirstResponseToken : AgentToolActivityEvent
}

/**
 * Centralized Agent Activity Engine (Section 5.2 & 5.3).
 *
 * Driven strictly by real execution events (zero artificial delays, zero extra API calls).
 * Guarantees clean state transitions on completion, cancellation, error, profile switch,
 * and chat switch so activity indicators never get stuck or show stale success statuses.
 */
internal class AgentActivityEngine {
    private val _state = MutableStateFlow(AgentActivityState())
    val state: StateFlow<AgentActivityState> = _state.asStateFlow()

    fun reset() {
        _state.value = AgentActivityState(phase = AgentActivityPhase.IDLE)
    }

    fun begin(prompt: String, hasImages: Boolean = false, hasDocuments: Boolean = false) {
        val status = when {
            hasImages -> "Обрабатываю изображение…"
            hasDocuments -> "Обрабатываю документ…"
            else -> "Анализирую запрос…"
        }
        _state.value = AgentActivityState(
            phase = AgentActivityPhase.PREPARING,
            currentStatus = status,
            steps = emptyList(),
            errorDetail = null
        )
    }

    fun markProcessing(category: AutoTaskCategory? = null) {
        val label = when (category) {
            AutoTaskCategory.IMAGE_ANALYSIS,
            AutoTaskCategory.SCHEDULE_IMPORT,
            AutoTaskCategory.HOMEWORK_IMPORT -> "Обрабатываю информацию…"
            AutoTaskCategory.MATH_PROBLEM,
            AutoTaskCategory.DEEP_ANALYSIS -> "Думаю…"
            AutoTaskCategory.PROGRAMMING -> "Анализирую задачу…"
            AutoTaskCategory.TEXT_WORK -> "Формирую объяснение…"
            else -> "Подготавливаю ответ…"
        }
        val curr = _state.value
        _state.value = curr.copy(
            phase = AgentActivityPhase.PROCESSING,
            currentStatus = label,
            errorDetail = null
        )
    }

    fun onToolStarted(toolName: String) {
        val curr = _state.value
        _state.value = curr.copy(
            phase = AgentActivityPhase.CALLING_TOOL,
            currentStatus = toolActiveLabel(toolName),
            errorDetail = null
        )
    }

    fun onToolCompleted(toolName: String, ok: Boolean, stagedAction: PendingAgentAction?) {
        val curr = _state.value
        val summary = toolCompletedLabel(toolName, ok, stagedAction)
        val nextSteps = if (curr.steps.lastOrNull()?.label == summary) {
            curr.steps
        } else {
            curr.steps + AgentActivityStep(label = summary, done = ok)
        }
        val nextPhase = if (stagedAction != null) AgentActivityPhase.VALIDATING else AgentActivityPhase.RECEIVING_TOOL_RESULT
        val nextStatus = if (stagedAction != null) "Проверяю совместимость параметров…" else "Обрабатываю данные…"
        _state.value = curr.copy(
            phase = nextPhase,
            currentStatus = nextStatus,
            steps = nextSteps,
            errorDetail = null
        )
    }

    fun onValidating(status: String = "Проверяю данные…") {
        val curr = _state.value
        _state.value = curr.copy(
            phase = AgentActivityPhase.VALIDATING,
            currentStatus = status,
            errorDetail = null
        )
    }

    fun onFirstResponseToken() {
        val curr = _state.value
        if (curr.phase == AgentActivityPhase.GENERATING_RESPONSE) return
        _state.value = curr.copy(
            phase = AgentActivityPhase.GENERATING_RESPONSE,
            currentStatus = "Подготавливаю ответ…",
            errorDetail = null
        )
    }

    fun onAwaitingConfirmation() {
        val curr = _state.value
        _state.value = curr.copy(
            phase = AgentActivityPhase.AWAITING_CONFIRMATION,
            currentStatus = "Ожидаю подтверждения изменений",
            errorDetail = null
        )
    }

    fun onApplyingChanges(status: String = "Применяю изменения…") {
        val curr = _state.value
        _state.value = curr.copy(
            phase = AgentActivityPhase.APPLYING_CHANGES,
            currentStatus = status,
            errorDetail = null
        )
    }

    /**
     * Marks turn complete and returns factual summary steps if any tool/agent steps ran.
     */
    fun onCompleted(hasPendingConfirmation: Boolean = false): List<String> {
        val curr = _state.value
        val recorded = curr.steps.map { it.label }.distinct()
        val finalSummary = if (recorded.isNotEmpty()) recorded + "Подготовлен итоговый ответ." else emptyList()
        _state.value = if (hasPendingConfirmation) {
            AgentActivityState(
                phase = AgentActivityPhase.AWAITING_CONFIRMATION,
                currentStatus = "Ожидаю подтверждения изменений",
                steps = curr.steps
            )
        } else {
            AgentActivityState(
                phase = AgentActivityPhase.COMPLETED,
                currentStatus = null,
                steps = curr.steps
            )
        }
        return finalSummary
    }

    fun onCancelled() {
        _state.value = AgentActivityState(
            phase = AgentActivityPhase.CANCELLED,
            currentStatus = null,
            steps = emptyList()
        )
    }

    fun onError(message: String) {
        _state.value = AgentActivityState(
            phase = AgentActivityPhase.ERROR,
            currentStatus = null,
            steps = emptyList(),
            errorDetail = message
        )
    }

    companion object {
        fun toolActiveLabel(toolName: String): String = when (toolName) {
            "get_current_lesson" -> "Проверяю текущий урок…"
            "get_next_lesson" -> "Проверяю следующий урок…"
            "get_schedule" -> "Получаю расписание…"
            "get_breaks" -> "Проверяю перемены…"
            "get_lesson_remaining_time" -> "Проверяю оставшееся время…"
            "get_subjects" -> "Получаю список предметов…"
            "update_schedule" -> "Подготавливаю изменения расписания…"
            "get_homework", "get_pending_homework" -> "Анализирую домашние задания…"
            "add_homework", "update_homework", "complete_homework" -> "Подготавливаю обновление задания…"
            "get_grades" -> "Получаю список оценок…"
            "get_subject_average", "get_overall_average", "calculate_grade_prediction" -> "Рассчитываю средний балл…"
            "get_widget_configuration", "get_available_widget_settings" -> "Проверяю настройки виджетов…"
            "preview_widget_configuration", "update_widget_configuration" -> "Создаю конфигурацию виджета…"
            "restore_widget_configuration" -> "Подготавливаю восстановление виджета…"
            else -> "Проверяю данные…"
        }

        fun toolCompletedLabel(toolName: String, ok: Boolean, stagedAction: PendingAgentAction?): String {
            if (!ok) return "Не удалось выполнить шаг (${toolShortArea(toolName)})."
            if (stagedAction != null) return "Подготовлено изменение: ${stagedAction.title}."
            return when (toolName) {
                "get_current_lesson" -> "Проверен текущий урок."
                "get_next_lesson" -> "Проверен следующий урок."
                "get_schedule" -> "Получено расписание."
                "get_breaks" -> "Проверено расписание перемен."
                "get_lesson_remaining_time" -> "Рассчитано оставшееся время."
                "get_subjects" -> "Получен список предметов."
                "get_homework", "get_pending_homework" -> "Проверены домашние задания."
                "get_grades" -> "Получен список оценок."
                "get_subject_average", "get_overall_average" -> "Рассчитан средний балл."
                "calculate_grade_prediction" -> "Выполнен расчёт прогноза оценки."
                "get_widget_configuration", "get_available_widget_settings" -> "Изучены текущие настройки виджетов."
                else -> "Получены данные приложения."
            }
        }

        private fun toolShortArea(toolName: String): String = when {
            toolName.contains("schedule") || toolName.contains("lesson") || toolName.contains("break") -> "расписание"
            toolName.contains("homework") -> "задания"
            toolName.contains("grade") || toolName.contains("average") -> "оценки"
            toolName.contains("widget") -> "виджеты"
            else -> "данные"
        }
    }
}

/**
 * Context-aware real-stage status planner for AI Widget Designer (Sections 4.2 & 4.3).
 * Adapts strictly to the user's actual request without fake 20-step animations or artificial sleeps.
 */
internal object WidgetDesignActivityPlan {
    data class Stages(
        val initial: String,
        val generating: String,
        val validating: String,
        val previewReady: String
    )

    fun forPrompt(prompt: String, applyToAll: Boolean): Stages {
        val lower = prompt.lowercase()
        val isLiquidGlass = "liquid glass" in lower || "жидк" in lower || "стекл" in lower
        val isTypography = listOf("шрифт", "размер", "крупн", "мелч", "меньш", "текст", "таймер").any { it in lower } &&
            !isLiquidGlass && "цвет" !in lower
        val isColorOnly = listOf("цвет", "зелён", "зелен", "син", "красн", "фиолет", "акцент", "палитр", "чёрн", "черн", "бел").any { it in lower } &&
            !isLiquidGlass && listOf("макет", "компонов", "убери", "скрой").none { it in lower }
        val isOpacityOnly = listOf("прозрач", "непрозрач").any { it in lower } && !isLiquidGlass
        val isContourOrMinimal = listOf("контур", "рамк", "скругл", "угл", "минимал", "убери", "скрой", "лишн").any { it in lower }

        return when {
            isLiquidGlass -> Stages(
                initial = "Изучаю текущую конфигурацию…",
                generating = "Формирую эффект Liquid Glass…",
                validating = "Проверяю прозрачность и читаемость…",
                previewReady = "Подготавливаю предварительный просмотр…"
            )
            isTypography -> Stages(
                initial = "Анализирую ваши пожелания…",
                generating = "Настраиваю типографику…",
                validating = "Проверяю читаемость таймера…",
                previewReady = "Подготавливаю предварительный просмотр…"
            )
            isColorOnly -> Stages(
                initial = "Анализирую ваши пожелания…",
                generating = "Подбираю цветовую палитру…",
                validating = "Проверяю контраст и совместимость…",
                previewReady = "Подготавливаю предварительный просмотр…"
            )
            isOpacityOnly -> Stages(
                initial = "Изучаю текущую конфигурацию…",
                generating = "Настраиваю прозрачность…",
                validating = "Проверяю читаемость текста…",
                previewReady = "Подготавливаю предварительный просмотр…"
            )
            isContourOrMinimal -> Stages(
                initial = "Изучаю текущую конфигурацию…",
                generating = "Прорабатываю контуры и отступы…",
                validating = "Проверяю гармоничность элементов…",
                previewReady = "Подготавливаю предварительный просмотр…"
            )
            applyToAll -> Stages(
                initial = "Изучаю конфигурации всех виджетов…",
                generating = "Создаю единый стиль для виджетов…",
                validating = "Проверяю совместимость параметров…",
                previewReady = "Подготавливаю предварительный просмотр…"
            )
            else -> Stages(
                initial = "Анализирую ваши пожелания…",
                generating = "Создаю основу дизайна…",
                validating = "Проверяю совместимость параметров…",
                previewReady = "Подготавливаю предварительный просмотр…"
            )
        }
    }
}
