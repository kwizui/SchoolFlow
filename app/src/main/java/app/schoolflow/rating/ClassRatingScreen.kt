package app.schoolflow.rating

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.schoolflow.ui.*
import java.util.Locale

private val GoldBadge = Color(0xFFD9B44A)
private val SilverBadge = Color(0xFF9EA7B3)
private val BronzeBadge = Color(0xFFBC7B45)

/**
 * Pure AMOLED `#000000` deanonymized class rating screen (zero ripples, zero noisy borders,
 * single simple loading indicator without internal correlation stages).
 */
@Composable
internal fun ClassRatingScreen(
    state: ClassRatingUiState,
    onSelectPeriod: (RatingPeriodMode) -> Unit,
    onSelectSubject: (Long?) -> Unit,
    onRefresh: () -> Unit,
    onEnableOptIn: (String) -> Unit,
    onDisableOptIn: () -> Unit,
    onDismissOptInMessage: () -> Unit,
    back: () -> Unit,
    onBoardChanged: (Boolean) -> Unit = {},
    onRefreshNamed: () -> Unit = onRefresh,
    onToggleHiddenSelf: (Boolean) -> Unit = {}
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    var showOptInSheet by rememberSaveable(state.activeAccountId) { mutableStateOf(false) }
    val listState = rememberLazyListState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 960.dp)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = FlowSpace.gutter, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
        ) {
            ActionIcon(Glyph.BACK, "Назад", onClick = back)
            Text(
                text = "Рейтинг класса",
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                color = JournalText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (state.canFetchMesh) {
                ActionIcon(
                    Glyph.REFRESH,
                    "Обновить рейтинг",
                    enabled = !state.refreshing && !state.loading && !state.namedResolving
                ) {
                    haptics.tap()
                    onRefresh()
                }
            }
        }

        FlowPage(
            modifier = Modifier.weight(1f),
            listState = listState,
            topPadding = 12.dp,
            itemSpacing = 10.dp
        ) {
            if (!state.canFetchMesh) {
                item("no-mesh") {
                    JournalMessage("Рейтинг класса доступен после входа в аккаунт МЭШ.")
                }
                return@FlowPage
            }

            item("period") {
                RatingSegments(
                    options = RatingPeriodMode.entries,
                    selectedOption = state.periodMode,
                    label = { it.title },
                    onSelect = onSelectPeriod
                )
            }

            item("subjects") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RatingFilterChip(
                        label = "Общий",
                        active = state.selectedSubjectId == null,
                        onClick = {
                            if (state.selectedSubjectId != null) haptics.select()
                            onSelectSubject(null)
                        }
                    )
                    state.subjects.forEach { subj ->
                        val active = state.selectedSubjectId == subj.externalSubjectId
                        RatingFilterChip(
                            label = subj.name,
                            active = active,
                            onClick = {
                                if (!active) haptics.select()
                                onSelectSubject(subj.externalSubjectId)
                            }
                        )
                    }
                }
            }

            val hasNamedOtherRows = state.namedRows.any { !it.containsMe && it.isNamed }
            val showSimpleLoader = state.loading || (state.namedResolving && !hasNamedOtherRows)

            state.snapshot?.let { snap ->
                item("hero") {
                    RatingHeroCard(
                        rankPlace = snap.myRankPlace,
                        averageMark = snap.myAverageMark,
                        trend = snap.myTrend,
                        totalInClass = snap.totalInClass,
                        periodMode = state.periodMode,
                        subjectName = state.subjects.firstOrNull { it.externalSubjectId == state.selectedSubjectId }?.name,
                        fetchedAtMs = snap.fetchedAtMs,
                        offlineFallback = state.offlineFallback,
                        optInEnabled = state.optIn.enabled && state.isSignedIntoSkullFlow,
                        onOpenOptIn = {
                            haptics.openElement()
                            showOptInSheet = true
                        }
                    )
                }
            }

            when {
                showSimpleLoader -> item("loading") { RatingLoading() }
                state.errorMessage != null && state.namedRows.isEmpty() ->
                    item("error") { RatingError(state.errorMessage, onRefresh) }
                state.namedRows.isEmpty() && state.optInOnlyEntries.isEmpty() ->
                    item("empty") {
                        JournalMessage(
                            if (state.selectedSubjectId != null) {
                                "По выбранному предмету рейтинг ещё не сформирован."
                            } else {
                                "Сервер МЭШ ещё не передал рейтинг класса."
                            }
                        )
                    }
                else -> {
                    if (state.namedRows.isNotEmpty()) {
                        items(state.namedRows, key = { it.key }) { row ->
                            RatingParticipantCard(row = row)
                        }
                    }
                    if (state.optInOnlyEntries.isNotEmpty()) {
                        item("optin-extra-title") {
                            Text(
                                text = "SchoolFlow",
                                modifier = Modifier.semantics { heading() },
                                style = MaterialTheme.typography.labelLarge,
                                color = JournalMuted
                            )
                        }
                        itemsIndexed(state.optInOnlyEntries, key = { idx, it -> "sf-$idx-${it.displayName}-${it.rankPlace}" }) { _, entry ->
                            RatingParticipantCard(
                                row = ClassRatingRow(
                                    key = entry.displayName,
                                    rankPlace = entry.rankPlace,
                                    averageMark = entry.averageMark,
                                    studentCount = 1,
                                    containsMe = entry.isCurrentUser,
                                    trend = entry.trend,
                                    barFraction = ((entry.averageMark - 2.0) / 3.0).toFloat().coerceIn(0.28f, 1f),
                                    title = if (entry.isCurrentUser) "${entry.displayName} (Вы)" else entry.displayName,
                                    subtitle = ClassRatingGrouper.trendLabel(entry.trend),
                                    isNamed = true
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    if (showOptInSheet && state.canFetchMesh) {
        FlowSheet(
            title = "SchoolFlow",
            close = {
                onDismissOptInMessage()
                showOptInSheet = false
            }
        ) {
            Text(
                text = "МЭШ скрывает рейтинги одноклассников, но мы убрали это и деанонимизировали рейтинг.",
                style = MaterialTheme.typography.bodyMedium,
                color = JournalText
            )
            Text(
                text = "Данные других учеников никогда не загружаются на сервер.",
                style = MaterialTheme.typography.bodySmall,
                color = JournalMuted
            )
            FlowDivider()
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Скрыть себя в рейтинге",
                        style = MaterialTheme.typography.titleSmall,
                        color = JournalText
                    )
                    Caption(
                        text = when {
                            !state.isSignedIntoSkullFlow -> "Войдите в аккаунт SchoolFlow в настройках."
                            state.hiddenState.enabled -> "Вы полностью скрыты из рейтинга у других пользователей."
                            state.hiddenState.canHide -> "Полностью убирает вас из рейтинга у других пользователей."
                            else -> "Доступно с тарифа Pro или с ключом разработчика."
                        },
                        color = if (state.hiddenState.enabled) c.green else JournalMuted
                    )
                }
                Switch(
                    checked = state.hiddenState.enabled,
                    enabled = !state.hiddenBusy && state.isSignedIntoSkullFlow && state.snapshot != null &&
                        (state.hiddenState.canHide || state.hiddenState.enabled),
                    onCheckedChange = { wantHide ->
                        haptics.toggle(wantHide)
                        onToggleHiddenSelf(wantHide)
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.Black,
                        checkedTrackColor = c.green,
                        uncheckedThumbColor = JournalMuted,
                        uncheckedTrackColor = c.raised
                    )
                )
            }
            if (state.hiddenBusy) {
                Caption("Сохраняем настройку…", color = JournalMuted)
            }
            state.hiddenMessage?.let { Caption(it, color = c.accent) }
        }
    }
}

@Composable
private fun <T> RatingSegments(
    options: List<T>,
    selectedOption: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    UnifiedSlidingSegmentedControl(
        segments = options,
        selected = selectedOption,
        onSelect = onSelect,
        modifier = modifier,
        hapticFeedback = true
    ) { option, _ ->
        SegmentLabel(label(option))
    }
}

@Composable
private fun RatingLoading() {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CircularProgressIndicator(
            color = LocalFlow.current.accent,
            strokeWidth = 2.5.dp,
            modifier = Modifier.size(26.dp)
        )
        Text(
            text = "Загрузка…",
            style = MaterialTheme.typography.bodyMedium,
            color = JournalMuted
        )
    }
}

@Composable
private fun RatingError(message: String, onRefresh: () -> Unit) {
    Panel {
        Text(message, color = JournalText, style = MaterialTheme.typography.bodyMedium)
        JournalPill("Повторить", onClick = onRefresh)
    }
}

@Composable
private fun RatingHeroCard(
    rankPlace: Int,
    averageMark: Double,
    trend: RankTrend,
    totalInClass: Int,
    periodMode: RatingPeriodMode,
    subjectName: String?,
    fetchedAtMs: Long,
    offlineFallback: Boolean,
    optInEnabled: Boolean = false,
    onOpenOptIn: () -> Unit = {}
) {
    val c = LocalFlow.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .padding(FlowSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Caption(
                    text = listOfNotNull(subjectName ?: "Общий рейтинг", periodMode.title).joinToString(" · "),
                    color = JournalMuted
                )
                Text(
                    text = if (rankPlace > 0) "$rankPlace место в классе" else "Место не рассчитано",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = JournalText
                )
                val cacheNote = buildCacheSubtitle(fetchedAtMs, offlineFallback)
                if (cacheNote.isNotBlank()) Caption(cacheNote, color = if (offlineFallback) c.amber else JournalMuted)
            }
            if (averageMark > 0.0) {
                AverageScoreBadge(average = averageMark)
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TrendPill(trend = trend)
            if (totalInClass > 0) {
                Caption(
                    text = "Всего: $totalInClass ${ClassRatingGrouper.pluralizeStudents(totalInClass)}",
                    modifier = Modifier.weight(1f),
                    color = JournalMuted
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            JournalPill(if (optInEnabled) "SchoolFlow: вкл." else "SchoolFlow", onClick = onOpenOptIn)
        }
    }
}

@Composable
private fun RatingFilterChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    val animations = LocalSchoolConfig.current.animations
    val bg by animateColorAsState(
        targetValue = if (active) c.accent.copy(alpha = 0.18f) else c.surface,
        animationSpec = if (animations) tween(160) else snap(),
        label = "rating_chip_bg"
    )
    val fg by animateColorAsState(
        targetValue = if (active) c.accent else JournalMuted,
        animationSpec = if (animations) tween(160) else snap(),
        label = "rating_chip_fg"
    )
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .semantics { selected = active }
            .springClickable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = fg,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun RatingParticipantCard(row: ClassRatingRow) {
    val c = LocalFlow.current
    val background = if (row.containsMe) c.accent.copy(alpha = 0.12f) else c.surface
    val barFraction by animateFloatAsState(
        targetValue = row.barFraction.coerceIn(0.1f, 1f),
        animationSpec = if (LocalSchoolConfig.current.animations) tween(250) else snap(),
        label = "rating_score_bar"
    )
    val barColor = if (row.containsMe) c.accent.copy(alpha = 0.16f) else c.raised.copy(alpha = 0.7f)
    val badgeBg = when (row.rankPlace) {
        1 -> GoldBadge
        2 -> SilverBadge
        3 -> BronzeBadge
        else -> if (row.containsMe) c.accent else c.raised
    }
    val badgeFg = when {
        row.rankPlace in 1..3 -> Color(0xFF141414)
        row.containsMe -> c.onAccent
        else -> JournalMuted
    }

    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(background)) {
        Box(Modifier.matchParentSize()) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(barFraction)
                    .background(barColor)
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Rank position badge
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(if (row.rankPlace in 1..3) CircleShape else RoundedCornerShape(9.dp))
                    .background(badgeBg),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (row.rankPlace > 0) "${row.rankPlace}" else "—",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = badgeFg,
                    maxLines = 1
                )
            }

            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = row.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (row.containsMe) FontWeight.SemiBold else FontWeight.Medium,
                    color = if ((row.isNamed && !row.isHidden) || row.containsMe) JournalText else JournalMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                row.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                    Caption(text = sub, color = if (row.containsMe) c.secondary else JournalMuted)
                }
            }

            if (row.subtitle == null) TrendArrow(trend = row.trend)

            Text(
                text = if (row.averageMark > 0.0) String.format(Locale.forLanguageTag("ru-RU"), "%.2f", row.averageMark) else "—",
                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum", fontSize = 15.sp),
                fontWeight = FontWeight.SemiBold,
                color = if (row.averageMark >= 4.5) c.green else JournalText,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun TrendArrow(trend: RankTrend) {
    val c = LocalFlow.current
    val (symbol, tint) = when (trend) {
        RankTrend.UP -> "▲" to c.green
        RankTrend.DOWN -> "▼" to c.red
        RankTrend.STABLE -> return
    }
    Text(
        text = symbol,
        style = MaterialTheme.typography.labelLarge,
        color = tint,
        maxLines = 1
    )
}

@Composable
private fun TrendPill(trend: RankTrend) {
    val c = LocalFlow.current
    val (text, color) = when (trend) {
        RankTrend.UP -> "▲ Вверх" to c.green
        RankTrend.DOWN -> "▼ Вниз" to c.red
        RankTrend.STABLE -> "— Без изменений" to JournalMuted
    }
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Medium,
        color = color
    )
}

private fun buildCacheSubtitle(fetchedAtMs: Long, offlineFallback: Boolean): String {
    if (fetchedAtMs <= 0L) return if (offlineFallback) "Офлайн" else ""
    val ageMin = ((System.currentTimeMillis() - fetchedAtMs) / 60_000L).coerceAtLeast(0L)
    val ageText = when {
        ageMin < 1L -> "только что"
        ageMin < 60L -> "$ageMin мин назад"
        else -> "${ageMin / 60L} ч назад"
    }
    return if (offlineFallback) "Офлайн · данные $ageText" else "Обновлено $ageText"
}
