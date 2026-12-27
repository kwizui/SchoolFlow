package app.schoolflow.digital

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.schoolflow.ui.*

/**
 * Minimalist AMOLED `#000000` mode picker for launching a ЦДЗ from Homework.
 */
@Composable
fun DigitalAssignmentModeSheet(
    summary: DigitalAssignmentSummary,
    dismiss: () -> Unit,
    lastDelayDurationSeconds: Int = 0,
    onSelectModeWithDelay: ((DigitalExecutionMode, Int) -> Unit)? = null,
    onSelectMode: (DigitalExecutionMode) -> Unit
) {
    var showDelaySheet by rememberSaveable { mutableStateOf(false) }
    val metaParts = buildList {
        if (summary.subjectName.isNotBlank()) add(summary.subjectName)
        summary.totalQuestions?.let { add("$it ${_questionWord(it)}") }
        when (summary.sourceKind) {
            DigitalSourceKind.DEMO_PRACTICE -> add("Практика")
            DigitalSourceKind.MESH_LIVE -> add("МЭШ ЦДЗ")
            DigitalSourceKind.OFFICIAL_LINK_ONLY -> add("Официальная ссылка")
            DigitalSourceKind.NATIVE_STRUCTURED -> Unit
        }
        summary.officialScoreText?.let { add(it) }
    }
    if (!showDelaySheet) {
        FlowSheet(
            title = "Как будем проходить?",
            subtitle = buildString {
                append(summary.title)
                if (metaParts.isNotEmpty()) append("\n").append(metaParts.joinToString(" · "))
            },
            close = dismiss
        ) {
            ModeOptionList(
                activeMode = null,
                showPreserveNote = false,
                onSelectMode = { mode ->
                    if (mode == DigitalExecutionMode.AI_FULL_REVIEW) {
                        showDelaySheet = true
                    } else {
                        if (onSelectModeWithDelay != null) onSelectModeWithDelay(mode, 0)
                        else onSelectMode(mode)
                    }
                }
            )
            Spacer(Modifier.height(4.dp))
        }
    } else {
        DelayedSubmitSheet(
            initialDurationSeconds = lastDelayDurationSeconds,
            onSetDelay = { delaySec ->
                showDelaySheet = false
                if (onSelectModeWithDelay != null) onSelectModeWithDelay(DigitalExecutionMode.AI_FULL_REVIEW, delaySec)
                else onSelectMode(DigitalExecutionMode.AI_FULL_REVIEW)
            },
            onWithoutDelay = {
                showDelaySheet = false
                if (onSelectModeWithDelay != null) onSelectModeWithDelay(DigitalExecutionMode.AI_FULL_REVIEW, 0)
                else onSelectMode(DigitalExecutionMode.AI_FULL_REVIEW)
            },
            dismiss = { showDelaySheet = false }
        )
    }
}

/**
 * Compact AMOLED mode switcher invoked from the top-left «Сменить режим» button.
 * Switches smoothly without losing answers, current question, or attempt ID.
 */
@Composable
fun DigitalModeSwitcherSheet(
    activeMode: DigitalExecutionMode,
    dismiss: () -> Unit,
    lastDelayDurationSeconds: Int = 0,
    onSelectModeWithDelay: ((DigitalExecutionMode, Int) -> Unit)? = null,
    onSelectMode: (DigitalExecutionMode) -> Unit
) {
    var showDelaySheet by rememberSaveable { mutableStateOf(false) }
    if (!showDelaySheet) {
        FlowSheet(
            title = "Сменить режим",
            subtitle = "Ответы, текущий вопрос и попытка сохраняются",
            close = dismiss
        ) {
            ModeOptionList(
                activeMode = activeMode,
                showPreserveNote = true,
                onSelectMode = { mode ->
                    if (mode == DigitalExecutionMode.AI_FULL_REVIEW && activeMode != DigitalExecutionMode.AI_FULL_REVIEW) {
                        showDelaySheet = true
                    } else {
                        dismiss()
                        if (onSelectModeWithDelay != null) onSelectModeWithDelay(mode, 0)
                        else onSelectMode(mode)
                    }
                }
            )
            Spacer(Modifier.height(4.dp))
        }
    } else {
        DelayedSubmitSheet(
            initialDurationSeconds = lastDelayDurationSeconds,
            onSetDelay = { delaySec ->
                showDelaySheet = false
                dismiss()
                if (onSelectModeWithDelay != null) onSelectModeWithDelay(DigitalExecutionMode.AI_FULL_REVIEW, delaySec)
                else onSelectMode(DigitalExecutionMode.AI_FULL_REVIEW)
            },
            onWithoutDelay = {
                showDelaySheet = false
                dismiss()
                if (onSelectModeWithDelay != null) onSelectModeWithDelay(DigitalExecutionMode.AI_FULL_REVIEW, 0)
                else onSelectMode(DigitalExecutionMode.AI_FULL_REVIEW)
            },
            dismiss = { showDelaySheet = false }
        )
    }
}

@Composable
private fun ModeOptionList(
    activeMode: DigitalExecutionMode?,
    showPreserveNote: Boolean,
    onSelectMode: (DigitalExecutionMode) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DigitalExecutionMode.entries.forEach { mode ->
            val available = when (mode) {
                DigitalExecutionMode.SOLO -> true
                DigitalExecutionMode.AI_HINTS -> DigitalEducationFlags.AI_HINTS_ENABLED
                DigitalExecutionMode.AI_FULL_REVIEW -> DigitalEducationFlags.AI_FULL_REVIEW_ENABLED
            }
            if (!available) return@forEach

            val selected = activeMode == mode
            val label = when (mode) {
                DigitalExecutionMode.SOLO -> "Самостоятельно"
                DigitalExecutionMode.AI_HINTS -> "С подсказками ИИ"
                DigitalExecutionMode.AI_FULL_REVIEW -> "Полностью с ИИ"
            }
            val desc = when (mode) {
                DigitalExecutionMode.SOLO -> "Без подсказок и вмешательства ИИ"
                DigitalExecutionMode.AI_HINTS -> "Контекстная помощь по текущему вопросу"
                DigitalExecutionMode.AI_FULL_REVIEW -> "Разбор, проверка и отложенная отправка"
            }
            val dotColor = when (mode) {
                DigitalExecutionMode.SOLO -> c.text
                DigitalExecutionMode.AI_HINTS -> c.accent
                DigitalExecutionMode.AI_FULL_REVIEW -> c.green
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (selected) dotColor.copy(alpha = 0.12f) else c.surface)
                    .springClickable(pressedScale = 0.98f) {
                        haptics.select()
                        onSelectMode(mode)
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (selected) dotColor else dotColor.copy(alpha = 0.45f))
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        label,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        color = if (selected) dotColor else c.text
                    )
                    Caption(desc, color = c.secondary)
                }
                if (selected) {
                    FlowIcon(Glyph.CHECK, dotColor, Modifier.size(18.dp))
                } else if (!showPreserveNote) {
                    FlowIcon(Glyph.NEXT, c.tertiary, Modifier.size(16.dp))
                }
            }
        }
    }
}

internal fun _questionWord(count: Int): String = when {
    count % 100 in 11..14 -> "вопросов"
    count % 10 == 1 -> "вопрос"
    count % 10 in 2..4 -> "вопроса"
    else -> "вопросов"
}
