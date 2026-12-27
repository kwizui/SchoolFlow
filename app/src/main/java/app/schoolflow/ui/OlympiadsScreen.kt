package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.schoolflow.diary.DiaryCustomTabsLauncher
import app.schoolflow.olympiads.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
internal fun OlympiadsScreen(
    state: OlympiadsUiState,
    onSelectFilter: (OlympiadsFilter) -> Unit,
    onSelectItem: (OlympiadItem?) -> Unit,
    onOpenItem: ((OlympiadItem) -> Unit)? = null,
    onRetry: () -> Unit,
    back: () -> Unit
) {
    val context = LocalContext.current
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val allItems = state.snapshot?.items.orEmpty()

    val hasActive = allItems.any { it.status != OlympiadStatus.COMPLETED }
    val hasCompleted = allItems.any { it.status == OlympiadStatus.COMPLETED }
    val visibleFilters = remember(hasActive, hasCompleted) {
        buildList {
            add(OlympiadsFilter.ALL)
            if (hasActive) add(OlympiadsFilter.ACTIVE)
            if (hasCompleted) add(OlympiadsFilter.COMPLETED)
        }
    }
    val effectiveFilter = if (state.filter in visibleFilters) state.filter else OlympiadsFilter.ALL
    val filtered = remember(allItems, effectiveFilter) {
        when (effectiveFilter) {
            OlympiadsFilter.ALL -> allItems
            OlympiadsFilter.ACTIVE -> allItems.filter { it.status != OlympiadStatus.COMPLETED }
            OlympiadsFilter.COMPLETED -> allItems.filter { it.status == OlympiadStatus.COMPLETED }
        }
    }

    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding()) {
        JournalTopBar("Олимпиады", back)

        FlowPage(topPadding = 6.dp, itemSpacing = 10.dp) {
            if (!state.canLoad && !state.loading) {
                item("no-mesh") {
                    JournalMessage("Подключите школьный аккаунт МЭШ в настройках, чтобы видеть олимпиады и результаты.")
                }
                return@FlowPage
            }

            if (state.loading && state.snapshot == null) {
                item("loading") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp, color = c.accent)
                    }
                }
                return@FlowPage
            }

            if (state.snapshot == null && !state.errorMessage.isNullOrBlank()) {
                item("error") {
                    MeshCard {
                        Text(state.errorMessage, color = JournalText, style = MaterialTheme.typography.bodyLarge)
                        TextButton(onClick = onRetry, contentPadding = PaddingValues(0.dp)) {
                            Text("Повторить", color = c.accent)
                        }
                    }
                }
                return@FlowPage
            }

            if (visibleFilters.size > 1) {
                item("filters") {
                    UnifiedSlidingSegmentedControl(
                        segments = visibleFilters,
                        selected = effectiveFilter,
                        onSelect = {
                            haptics.select()
                            onSelectFilter(it)
                        }
                    ) { filter, _ ->
                        SegmentLabel(filter.title)
                    }
                }
            }

            if (filtered.isEmpty()) {
                item("empty") {
                    JournalMessage("Олимпиад в этом разделе пока нет")
                }
            } else {
                items(filtered, key = { it.id }) { item ->
                    OlympiadCard(item = item) {
                        haptics.openElement()
                        if (onOpenItem != null) onOpenItem(item) else onSelectItem(item)
                    }
                }
            }
        }
    }

    if (onOpenItem == null) state.selectedItem?.let { item ->
        FlowSheet(
            title = item.title,
            close = { onSelectItem(null) },
            subtitle = formatOlympiadDateRange(item.startDate, item.endDate).takeIf { it.isNotBlank() }
        ) {
            OlympiadDetailContent(item = item)
        }
    }
}

@Composable
internal fun OlympiadDetailScreen(
    item: OlympiadItem?,
    back: () -> Unit
) {
    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding()) {
        JournalTopBar(item?.title ?: "Олимпиада", back)
        FlowPage(topPadding = 6.dp, itemSpacing = 12.dp) {
            if (item == null) {
                item("missing") {
                    JournalMessage("Олимпиада не найдена. Вернитесь к списку и обновите данные.")
                }
            } else {
                item("detail") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        formatOlympiadDateRange(item.startDate, item.endDate)
                            .takeIf { it.isNotBlank() }
                            ?.let { Caption(it, color = JournalMuted) }
                        OlympiadDetailContent(item = item)
                    }
                }
            }
        }
    }
}

@Composable
private fun OlympiadDetailContent(item: OlympiadItem) {
    val context = LocalContext.current
    val cSheet = LocalFlow.current
    val statusColor = when (item.status) {
        OlympiadStatus.ACTIVE -> cSheet.accent
        OlympiadStatus.UPCOMING -> cSheet.amber
        OlympiadStatus.REGISTERED -> cSheet.accent
        OlympiadStatus.COMPLETED -> cSheet.green
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Tag(item.status.label, color = statusColor, dot = true)
        if (item.isVerified) Tag("Подтверждено", color = cSheet.green)
        if (item.level.isNotBlank()) Caption(item.level, color = cSheet.secondary)
    }

    if (item.subjects.isNotEmpty()) {
        Caption("Предметы: ${item.subjects.joinToString(", ")}", color = cSheet.text)
    }
    if (item.registrationDeadline.isNotBlank()) {
        Caption("Регистрация до ${formatOlympiadDate(item.registrationDeadline)}", color = cSheet.amber)
    }
    if (item.description.isNotBlank()) {
        Text(item.description, color = cSheet.text, style = MaterialTheme.typography.bodyMedium)
    }

    val meta = listOfNotNull(
        item.stageEvent.takeIf { it.isNotBlank() }?.let { "Этап" to it },
        item.organization.takeIf { it.isNotBlank() && !it.all(Char::isDigit) }?.let { "Организатор" to it },
        item.location.takeIf { it.isNotBlank() }?.let { "Место" to it },
        item.resultText.takeIf { it.isNotBlank() && (item.stages.isEmpty() || it.toDoubleOrNull() == null) }?.let { "Результат" to it },
        item.rewardName.takeIf { it.isNotBlank() }?.let { "Награда" to it },
        item.statusReward.takeIf { it.isNotBlank() }?.let { "Статус награды" to it }
    )
    if (meta.isNotEmpty()) {
        Column(
            Modifier.fillMaxWidth().clip(FlowShape.card).background(cSheet.surface)
                .padding(horizontal = 14.dp, vertical = 4.dp)
        ) {
            meta.forEachIndexed { idx, (label, value) ->
                if (idx > 0) FlowDivider()
                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Caption(label, color = cSheet.secondary)
                    Text(value, color = cSheet.text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    if (item.stages.isNotEmpty()) {
        Section("Результаты по этапам")
        Column(
            Modifier.fillMaxWidth().clip(FlowShape.card).background(cSheet.surface)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item.stages.forEachIndexed { idx, st ->
                if (idx > 0) FlowDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(st.name, Modifier.weight(1f), color = cSheet.text, style = MaterialTheme.typography.bodyMedium)
                    val scoreLabel = if (st.maxScore > 0.0) {
                        "${formatScoreShort(st.score)} / ${formatScoreShort(st.maxScore)}"
                    } else {
                        formatScoreShort(st.score)
                    }
                    Text(scoreLabel, color = cSheet.accent, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }

    if (item.files.isNotEmpty()) {
        Section("Материалы")
        Column(
            Modifier.fillMaxWidth().clip(FlowShape.card).background(cSheet.surface)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item.files.forEach { file ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowIcon(Glyph.BOOK, cSheet.accent, Modifier.size(18.dp))
                    Text(file.name, color = cSheet.text, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }

    val officialUrl = item.officialUrl?.takeIf { it.startsWith("https://", ignoreCase = true) }
    if (officialUrl != null) {
        Button(
            onClick = { DiaryCustomTabsLauncher.openOfficialPage(context, officialUrl) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = FlowShape.control,
            elevation = null,
            colors = ButtonDefaults.buttonColors(containerColor = cSheet.accent, contentColor = Color.White)
        ) {
            Text("Открыть официальную страницу", fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun OlympiadCard(item: OlympiadItem, onClick: () -> Unit) {
    val c = LocalFlow.current
    val statusColor = when (item.status) {
        OlympiadStatus.ACTIVE -> c.accent
        OlympiadStatus.UPCOMING -> c.amber
        OlympiadStatus.REGISTERED -> c.accent
        OlympiadStatus.COMPLETED -> c.green
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(FlowSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Tag(item.status.label, color = statusColor, dot = true)
            Spacer(Modifier.weight(1f))
            val dateText = formatOlympiadDateRange(item.startDate, item.endDate)
            if (dateText.isNotBlank()) Caption(dateText, color = JournalMuted)
        }
        Text(
            item.title,
            color = JournalText,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        if (item.subjects.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                item.subjects.forEach { subj ->
                    Box(
                        Modifier.clip(FlowShape.control).background(c.raised)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Caption(subj, color = JournalMuted)
                    }
                }
            }
        }
        val bottomParts = buildList {
            if (item.level.isNotBlank()) add(item.level)
            if (item.registrationDeadline.isNotBlank() && item.status != OlympiadStatus.COMPLETED) {
                add("до ${formatOlympiadDate(item.registrationDeadline)}")
            }
            item.rewardName.takeIf { it.isNotBlank() }?.let { add(it) }
                ?: item.resultText.takeIf { it.isNotBlank() }?.let { add(it) }
            item.score?.let { s ->
                val txt = if (item.maxScore != null && item.maxScore > 0.0) {
                    "${formatScoreShort(s)}/${formatScoreShort(item.maxScore)}"
                } else {
                    formatScoreShort(s)
                }
                add("Балл: $txt")
            }
        }
        if (bottomParts.isNotEmpty()) {
            Caption(bottomParts.joinToString(" · "), color = if (item.rewardName.isNotBlank()) c.green else JournalMuted)
        }
    }
}

private fun formatOlympiadDate(dateIso: String): String {
    val parsed = runCatching { LocalDate.parse(dateIso.take(10)) }.getOrNull() ?: return dateIso
    return parsed.format(DateTimeFormatter.ofPattern("d MMM yyyy", ru))
}

private fun formatOlympiadDateRange(startIso: String, endIso: String): String {
    val start = startIso.take(10).takeIf { it.isNotBlank() } ?: return ""
    val end = endIso.take(10).takeIf { it.isNotBlank() && it != start }
    return if (end == null) formatOlympiadDate(start)
    else "${formatOlympiadDate(start)} – ${formatOlympiadDate(end)}"
}

private fun formatScoreShort(value: Double): String =
    if (kotlin.math.abs(value - value.toLong()) < 0.005) value.toLong().toString()
    else String.format(ru, "%.1f", value)
