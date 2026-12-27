package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.ai.AiViewModel
import app.schoolflow.data.AiSessionEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class HistoryDateGroup(val title: String) {
    TODAY("Сегодня"),
    YESTERDAY("Вчера"),
    THIS_WEEK("На этой неделе"),
    EARLIER("Ранее")
}

@Composable
internal fun AiChatHistoryScreen(
    aiVm: AiViewModel,
    openChat: () -> Unit,
    openExtendedInfo: () -> Unit,
    openBetaAccess: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    val sessions by aiVm.sessions.collectAsStateWithLifecycle()
    val activeSessionId by aiVm.activeSessionId.collectAsStateWithLifecycle()

    val hasHistoryAccess = settings.hasChatHistoryAccess
    var query by rememberSaveable { mutableStateOf("") }
    var renamingSession by remember { mutableStateOf<AiSessionEntity?>(null) }
    var renameText by rememberSaveable { mutableStateOf("") }
    var deletingSession by remember { mutableStateOf<AiSessionEntity?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }

    val zone = remember { ZoneId.systemDefault() }
    val today = remember { LocalDate.now(zone) }
    val timeFmt = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val dateFmt = remember { DateTimeFormatter.ofPattern("dd.MM.yyyy") }

    val filtered = remember(sessions, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) sessions
        else sessions.filter { it.title.lowercase().contains(q) }
    }

    val grouped = remember(filtered, today) {
        filtered.groupBy { session ->
            val d = Instant.ofEpochMilli(session.updatedAt).atZone(zone).toLocalDate()
            when {
                !d.isBefore(today) -> HistoryDateGroup.TODAY
                d == today.minusDays(1) -> HistoryDateGroup.YESTERDAY
                !d.isBefore(today.minusDays(7)) -> HistoryDateGroup.THIS_WEEK
                else -> HistoryDateGroup.EARLIER
            }
        }
    }

    FlowPage {
        item("hdr") {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
            ) {
                ActionIcon(Glyph.BACK, "Назад", onClick = back)
                Column(Modifier.weight(1f)) {
                    Text("История чатов", style = MaterialTheme.typography.titleLarge, color = c.text)
                    Caption(
                        if (hasHistoryAccess) formatDialogCountRu(sessions.size)
                        else "Доступно по подписке"
                    )
                }
                ActionIcon(Glyph.PLUS, "Новый чат", primary = true) {
                    aiVm.newChat()
                    openChat()
                }
            }
        }

        if (!hasHistoryAccess) {
            item("gate") {
                Panel {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        FlowIcon(Glyph.LOCK, c.accent, Modifier.size(18.dp))
                        Text("История чатов по подписке", style = MaterialTheme.typography.titleMedium, color = c.accent)
                    }
                    Quiet(
                        "Сохранение всех диалогов, поиск по истории, переименование и возврат к прошлым темам доступны на тарифах Lite, Pro, Ultra, а также с ключом Developer или Beta Premium."
                    )
                    Quiet(
                        "На бесплатном тарифе Free вы можете полноценно общаться в текущем диалоге и начинать новые чаты."
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        Box(Modifier.weight(1f)) {
                            MainButton("О тарифах") { openExtendedInfo() }
                        }
                        TextButton(openBetaAccess) { Text("Ввести ключ") }
                    }
                }
            }

            if (sessions.isNotEmpty()) {
                item("preserved") {
                    Panel {
                        Section("Сохранённые данные в безопасности")
                        Quiet(
                            "На устройстве сохранено диалогов: ${sessions.size}. Они не удаляются при окончании доступа и снова откроются после его восстановления."
                        )
                        TextButton({ showClearConfirm = true }, contentPadding = PaddingValues(0.dp)) {
                            Text("Удалить сохранённые диалоги", color = c.red)
                        }
                    }
                }
            }
        } else {
            item("search") {
                Field(
                    label = "Поиск по названию чата",
                    value = query,
                    onChange = { query = it }
                )
            }

            if (filtered.isEmpty()) {
                item("empty") {
                    Panel {
                        Text(
                            if (query.isBlank()) "История чатов пока пуста" else "Ничего не найдено",
                            style = MaterialTheme.typography.titleMedium,
                            color = c.text
                        )
                        Quiet(
                            if (query.isBlank()) "Начните новый диалог в SchoolFlow AI 1.0 — он автоматически появится здесь с аккуратным названием."
                            else "Попробуйте изменить запрос или очистить поле поиска."
                        )
                        if (query.isBlank()) {
                            MainButton("Начать новый чат") {
                                aiVm.newChat()
                                openChat()
                            }
                        }
                    }
                }
            } else {
                HistoryDateGroup.entries.forEach { group ->
                    val rows = grouped[group].orEmpty()
                    if (rows.isNotEmpty()) {
                        item("grp_${group.name}") {
                            Section(group.title)
                        }
                        items(rows, key = { it.id }) { session ->
                            val isActive = session.id == activeSessionId
                            val instant = Instant.ofEpochMilli(session.updatedAt).atZone(zone)
                            val whenText = if (group == HistoryDateGroup.TODAY || group == HistoryDateGroup.YESTERDAY) {
                                instant.format(timeFmt)
                            } else {
                                instant.format(dateFmt)
                            }
                            val modeLabel = if (session.mode == "LOCAL") "Локальный ИИ" else "Облачный ИИ"
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(FlowShape.control)
                                    .background(if (isActive) c.selectedSurface else c.surface)
                                    .border(1.dp, if (isActive) c.accent.copy(alpha = 0.65f) else Color.Transparent, FlowShape.control)
                                    .clickable {
                                        aiVm.openSession(session.id)
                                        openChat()
                                    }
                                    .padding(horizontal = FlowSpace.compact, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = session.title.ifBlank { "Новый чат" },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = c.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Caption("$whenText · $modeLabel")
                                }
                                ActionIcon(Glyph.EDIT, "Переименовать чат") {
                                    renamingSession = session
                                    renameText = session.title
                                }
                                ActionIcon(Glyph.TRASH, "Удалить чат") {
                                    deletingSession = session
                                }
                            }
                        }
                    }
                }

                item("clear") {
                    TextButton({ showClearConfirm = true }, Modifier.fillMaxWidth()) {
                        Text("Очистить всю историю", color = c.red)
                    }
                }
            }
        }
    }

    renamingSession?.let { target ->
        FlowSheet("Переименовать чат", { renamingSession = null }) {
            Field(
                label = "Название диалога",
                value = renameText,
                onChange = { renameText = it.take(60) }
            )
            MainButton("Сохранить", enabled = renameText.trim().isNotEmpty()) {
                aiVm.renameSession(target.id, renameText)
                renamingSession = null
            }
        }
    }

    deletingSession?.let { target ->
        Confirm(
            title = "Удалить диалог?",
            text = "Чат «${target.title}» и все его сообщения будут удалены с устройства.",
            positive = "Удалить",
            dismiss = { deletingSession = null }
        ) {
            aiVm.deleteSession(target.id)
            deletingSession = null
        }
    }

    if (showClearConfirm) {
        Confirm(
            title = "Очистить всю историю чатов?",
            text = "Все сохранённые диалоги SchoolFlow AI для текущего профиля будут удалены с устройства.",
            positive = "Удалить все",
            dismiss = { showClearConfirm = false }
        ) {
            aiVm.clearAllHistory()
            showClearConfirm = false
        }
    }
}

private fun formatDialogCountRu(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    val noun = when {
        mod100 in 11..14 -> "сохранённых диалогов"
        mod10 == 1 -> "сохранённый диалог"
        mod10 in 2..4 -> "сохранённых диалога"
        else -> "сохранённых диалогов"
    }
    return "$count $noun"
}
