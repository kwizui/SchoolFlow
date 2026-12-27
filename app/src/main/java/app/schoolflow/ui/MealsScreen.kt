package app.schoolflow.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.schoolflow.meals.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun MealsScreen(
    state: MealsUiState,
    today: LocalDate = LocalDate.now(),
    holidayEpochDays: Set<Long> = emptySet(),
    onSelectSection: (MealsSection) -> Unit,
    onSelectDate: (LocalDate) -> Unit,
    onSelectMenuKind: (MealMenuKind) -> Unit,
    onRetry: () -> Unit,
    onRetryMenu: () -> Unit,
    onOpenSchoolAccounts: (() -> Unit)? = null,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val snapshot = state.snapshot
    val selectedDate = state.selectedDate
    val orangeAccent = if (c.isLight) Color(0xFFC05621) else Color(0xFFFF9F0A)

    Column(
        Modifier
            .fillMaxSize()
            .background(JournalBackground)
            .navigationBarsPadding()
    ) {
        // Header: back to diary/school + title «Питание» + refresh action.
        MealsTopBar(
            title = "Питание",
            balanceRub = snapshot?.account?.balanceRub,
            inSchool = snapshot?.isCurrentlyInSchool,
            refreshing = state.refreshing || state.menuLoading,
            onRefresh = { if (state.section == MealsSection.CANTEEN) onRetryMenu() else onRetry() },
            back = back
        )

        Column(
            Modifier
                .fillMaxWidth()
                .widthIn(max = 720.dp)
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = FlowSpace.gutter, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            UnifiedSlidingSegmentedControl(
                segments = MealsSection.entries,
                selected = state.section,
                onSelect = {
                    haptics.select()
                    onSelectSection(it)
                }
            ) { section, _ ->
                SegmentLabel(section.title)
            }

            if (state.canLoad) {
                MealsWeekCalendar(
                    selectedDate = selectedDate,
                    today = today,
                    holidayEpochDays = holidayEpochDays,
                    accent = orangeAccent,
                    onSelectDate = {
                        haptics.daySwitch()
                        onSelectDate(it)
                    }
                )
            }
        }

        FlowPage(topPadding = 4.dp, itemSpacing = 10.dp) {
            if (!state.canLoad && !state.loading) {
                item("no-mesh") {
                    MeshCard {
                        Text("Подключите школьный аккаунт МЭШ", color = JournalText, style = MaterialTheme.typography.titleMedium)
                        Caption("Баланс, питание в столовой, покупки в буфете и меню доступны после входа в МЭШ.", color = JournalMuted)
                        if (onOpenSchoolAccounts != null) {
                            TextButton(onClick = onOpenSchoolAccounts, contentPadding = PaddingValues(0.dp)) {
                                Text("Открыть школьные аккаунты", color = c.accent)
                            }
                        }
                    }
                }
                return@FlowPage
            }

            if (state.offlineFallback) {
                item("offline-note") {
                    Caption(
                        "Показаны сохранённые данные — не удалось обновить информацию.",
                        color = c.amber,
                        modifier = Modifier.padding(horizontal = 2.dp)
                    )
                }
            }

            when (state.section) {
                MealsSection.HOME -> {
                    if (state.loading && snapshot == null) {
                        item("loading") {
                            Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp, color = orangeAccent)
                            }
                        }
                        return@FlowPage
                    }

                    if (snapshot == null && !state.errorMessage.isNullOrBlank()) {
                        item("error") {
                            MealsErrorCard(
                                message = state.errorMessage,
                                isSessionExpired = state.errorKind == MealsErrorKind.SESSION_EXPIRED,
                                onRetry = onRetry,
                                onReAuth = onOpenSchoolAccounts
                            )
                        }
                        return@FlowPage
                    }

                    val selectedIso = state.selectedDateIso
                    val allTxForDay = snapshot?.transactions.orEmpty().filter { it.dateIso == selectedIso }
                    val canteenTx = allTxForDay.filter { it.scope == MealOrderScope.CANTEEN }
                    val buffetTx = allTxForDay.filter { it.scope == MealOrderScope.BUFFET && it.kind != MealTransactionKind.TOP_UP }
                    val preordersForDay = snapshot?.preorders.orEmpty().filter { it.dateIso == selectedIso }
                    val visitsForDay = snapshot?.visits.orEmpty().filter { it.dateIso == selectedIso }
                    val ordersErr = snapshot?.ordersError ?: MealsErrorKind.NONE

                    // 1. Card «Столовая» (actual meals received / preordered for selected date).
                    item("canteen-card") {
                        CanteenDayCard(
                            meals = canteenTx,
                            preorders = preordersForDay,
                            errorKind = ordersErr,
                            accent = orangeAccent,
                            onRetry = onRetry,
                            onReAuth = onOpenSchoolAccounts
                        )
                    }

                    // 2. Card «Буфет» (purchases, total spent, daily limit / «Нет лимита»).
                    item("buffet-card") {
                        BuffetDayCard(
                            purchases = buffetTx,
                            dailyLimitRub = snapshot?.account?.dailyLimitRub,
                            errorKind = ordersErr,
                            accent = orangeAccent,
                            onRetry = onRetry,
                            onReAuth = onOpenSchoolAccounts
                        )
                    }

                    // Optional compact turnstile visits row if records exist for the selected date.
                    if (visitsForDay.isNotEmpty()) {
                        item("visits-day-card") {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(FlowShape.card)
                                    .background(c.surface)
                                    .padding(horizontal = FlowSpace.gutter, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Caption("Посещение школы", color = JournalMuted)
                                visitsForDay.forEachIndexed { idx, v ->
                                    if (idx > 0) FlowDivider()
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        val times = listOfNotNull(
                                            v.timeIn.takeIf { it.isNotBlank() }?.let { "Вход $it" },
                                            v.timeOut.takeIf { it.isNotBlank() }?.let { "Выход $it" }
                                        ).joinToString(" · ")
                                        Text(
                                            times.ifBlank { "Отметка турникета" },
                                            Modifier.weight(1f),
                                            color = JournalText,
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        if (v.durationLabel.isNotBlank()) {
                                            Caption(v.durationLabel, color = JournalMuted)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (snapshot?.account?.balanceErrorNotice(state.errorKind) != null) {
                        item("balance-error-hint") {
                            Caption(
                                "Не удалось обновить баланс лицевого счёта.",
                                color = c.amber,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                        }
                    }
                }

                MealsSection.CANTEEN -> {
                    item("menu-kind-toggle") {
                        UnifiedSlidingSegmentedControl(
                            segments = MealMenuKind.entries,
                            selected = state.selectedMenuKind,
                            onSelect = {
                                haptics.select()
                                onSelectMenuKind(it)
                            }
                        ) { kind, _ ->
                            SegmentLabel(kind.title)
                        }
                    }

                    val menu = state.dayMenu
                    when {
                        state.menuLoading && menu == null -> {
                            item("menu-loading") {
                                Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp, color = orangeAccent)
                                }
                            }
                        }
                        menu == null -> {
                            item("menu-wait") {
                                JournalMessage("Меню столовой на ${formatMealsDate(state.selectedDateIso)} недоступно.")
                            }
                        }
                        menu.status == MealsMenuStatus.SESSION_EXPIRED -> {
                            item("menu-expired") {
                                MealsErrorCard(
                                    message = menu.diagnosticMessage ?: "Сессия МЭШ истекла. Выполните вход заново.",
                                    isSessionExpired = true,
                                    onRetry = onRetryMenu,
                                    onReAuth = onOpenSchoolAccounts
                                )
                            }
                        }
                        menu.status == MealsMenuStatus.RATE_LIMITED -> {
                            item("menu-rate-limit") {
                                MealsErrorCard(
                                    message = menu.diagnosticMessage ?: "Слишком много запросов к МЭШ. Повторите через минуту.",
                                    isSessionExpired = false,
                                    onRetry = onRetryMenu,
                                    onReAuth = null
                                )
                            }
                        }
                        menu.status == MealsMenuStatus.NETWORK_ERROR -> {
                            item("menu-error") {
                                MealsErrorCard(
                                    message = menu.diagnosticMessage ?: "Не удалось загрузить меню столовой.",
                                    isSessionExpired = false,
                                    onRetry = onRetryMenu,
                                    onReAuth = null
                                )
                            }
                        }
                        menu.status == MealsMenuStatus.WEEKEND_OR_HOLIDAY -> {
                            item("menu-weekend") {
                                JournalMessage("Выходной или каникулярный день — школьное меню не предусмотрено.")
                            }
                        }
                        menu.complexes.isEmpty() && menu.status == MealsMenuStatus.NO_PREFERENTIAL -> {
                            item("menu-no-pref") {
                                MeshCard {
                                    Text("Льготное меню недоступно", color = JournalText, style = MaterialTheme.typography.titleMedium)
                                    Caption(
                                        menu.diagnosticMessage
                                            ?: "На ${formatMealsDate(state.selectedDateIso)} льготное питание не подключено или не передано сервером МЭШ.",
                                        color = JournalMuted
                                    )
                                }
                            }
                        }
                        menu.complexes.isEmpty() -> {
                            item("menu-empty") {
                                MeshCard {
                                    Text("Меню отсутствует", color = JournalText, style = MaterialTheme.typography.titleMedium)
                                    Caption(
                                        menu.diagnosticMessage
                                            ?: "На ${formatMealsDate(state.selectedDateIso)} нет доступных комплексов.",
                                        color = JournalMuted
                                    )
                                }
                            }
                        }
                        else -> {
                            if (menu.status == MealsMenuStatus.PARTIAL && menu.unknownComplexCount > 0) {
                                item("menu-partial-note") {
                                    Caption(
                                        "Часть позиций (${menu.unknownComplexCount}) не содержит явного типа меню и не показана.",
                                        color = c.amber,
                                        modifier = Modifier.padding(horizontal = 2.dp)
                                    )
                                }
                            }
                            items(menu.complexes, key = { "${it.dateIso}_${it.classification}_${it.id}" }) { complex ->
                                MealComplexCard(
                                    complex = complex,
                                    menuKind = state.selectedMenuKind,
                                    accent = orangeAccent
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun MealsAccount.balanceErrorNotice(errorKind: MealsErrorKind): String? =
    if (balanceRub == null && errorKind == MealsErrorKind.NETWORK_ERROR) "err" else null

@Composable
private fun MealsTopBar(
    title: String,
    balanceRub: Double?,
    inSchool: Boolean?,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    Row(
        Modifier
            .fillMaxWidth()
            .widthIn(max = 720.dp)
            .padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        ActionIcon(Glyph.BACK, "Вернуться в дневник", onClick = back)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = JournalText,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (inSchool != null) {
                Caption(
                    if (inSchool) "Сейчас в школе" else "Не в школе",
                    color = if (inSchool) c.green else JournalMuted
                )
            }
        }
        if (balanceRub != null) {
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.padding(end = 4.dp)
            ) {
                Text(
                    formatRubles(balanceRub),
                    color = JournalText,
                    style = TextStyle(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        fontFeatureSettings = "tnum"
                    ),
                    maxLines = 1
                )
                Caption("Баланс", color = JournalMuted)
            }
        }
        if (refreshing) {
            Box(Modifier.size(FlowSpace.touch), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = c.accent)
            }
        } else {
            ActionIcon(Glyph.REFRESH, "Обновить", onClick = onRefresh)
        }
    }
}

@Composable
private fun MealsWeekCalendar(
    selectedDate: LocalDate,
    today: LocalDate,
    holidayEpochDays: Set<Long>,
    accent: Color,
    onSelectDate: (LocalDate) -> Unit
) {
    val c = LocalFlow.current
    val monday = remember(selectedDate) { selectedDate.with(DayOfWeek.MONDAY) }
    val days = remember(monday) { (0L..6L).map { monday.plusDays(it) } }
    val shortNames = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            ActionIcon(Glyph.BACK, "Предыдущая неделя") { onSelectDate(selectedDate.minusWeeks(1)) }
            Text(
                "${monday.format(DateTimeFormatter.ofPattern("d MMM", ru))} – ${monday.plusDays(6).format(DateTimeFormatter.ofPattern("d MMM", ru))}",
                Modifier.weight(1f),
                color = JournalText,
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
                maxLines = 1
            )
            if (selectedDate != today) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(accent.copy(alpha = 0.14f))
                        .springClickable(pressedScale = 0.95f) { onSelectDate(today) }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text("Сегодня", color = accent, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                }
            }
            ActionIcon(Glyph.NEXT, "Следующая неделя") { onSelectDate(selectedDate.plusWeeks(1)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            days.forEachIndexed { idx, day ->
                val active = day == selectedDate
                val isToday = day == today
                val isOff = day.dayOfWeek == DayOfWeek.SATURDAY || day.dayOfWeek == DayOfWeek.SUNDAY || day.toEpochDay() in holidayEpochDays
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (active) accent.copy(alpha = 0.16f) else c.surface)
                        .border(
                            width = if (active) 1.dp else if (isToday) 1.dp else 0.dp,
                            color = when {
                                active -> accent
                                isToday -> c.fieldOutline
                                else -> Color.Transparent
                            },
                            shape = RoundedCornerShape(10.dp)
                        )
                        .springClickable(pressedScale = 0.94f, role = Role.Tab) { onSelectDate(day) }
                        .semantics { this.selected = active }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        shortNames[idx],
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            active -> accent
                            isOff -> c.tertiary
                            else -> JournalMuted
                        }
                    )
                    Text(
                        day.dayOfMonth.toString(),
                        style = TextStyle(
                            fontSize = 14.sp,
                            fontWeight = if (active || isToday) FontWeight.SemiBold else FontWeight.Medium,
                            fontFeatureSettings = "tnum"
                        ),
                        color = when {
                            active -> accent
                            isOff -> c.tertiary
                            else -> JournalText
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun CanteenDayCard(
    meals: List<MealTransaction>,
    preorders: List<MealPreorder>,
    errorKind: MealsErrorKind,
    accent: Color,
    onRetry: () -> Unit,
    onReAuth: (() -> Unit)?
) {
    val c = LocalFlow.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .padding(FlowSpace.gutter)
            .testTag("meals_canteen_card"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                FlowIcon(Glyph.CUTLERY, accent, Modifier.size(16.dp))
            }
            Text("Столовая", Modifier.weight(1f), color = JournalText, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }

        when {
            errorKind != MealsErrorKind.NONE && meals.isEmpty() && preorders.isEmpty() -> {
                InlineMealsError(errorKind, onRetry, onReAuth)
            }
            meals.isEmpty() && preorders.isEmpty() -> {
                Caption("За выбранный день питание в столовой не отмечено.", color = JournalMuted)
            }
            else -> {
                meals.forEachIndexed { idx, meal ->
                    if (idx > 0) FlowDivider()
                    CanteenMealRow(meal)
                }
                if (preorders.isNotEmpty()) {
                    if (meals.isNotEmpty()) FlowDivider()
                    preorders.forEachIndexed { idx, pre ->
                        if (idx > 0) FlowDivider()
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(pre.title, color = JournalText, style = MaterialTheme.typography.bodyLarge)
                                if (pre.dishes.isNotEmpty()) {
                                    Caption(pre.dishes.joinToString(", "), color = JournalMuted)
                                }
                                Tag("Предзаказ", color = c.accent, dot = true)
                            }
                            if (pre.priceRub > 0.0) {
                                Text(
                                    formatRubles(pre.priceRub),
                                    color = JournalText,
                                    style = TextStyle(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CanteenMealRow(meal: MealTransaction) {
    val c = LocalFlow.current
    var expanded by remember(meal.id) { mutableStateOf(false) }
    val hasItems = meal.items.isNotEmpty()
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (hasItems) Modifier.clickable(role = Role.Button) { expanded = !expanded } else Modifier),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    meal.mealType.ifBlank { meal.title },
                    color = JournalText,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
                if (meal.mealType.isNotBlank() && !meal.mealType.equals(meal.title, ignoreCase = true)) {
                    Caption(meal.title, color = JournalMuted)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (meal.statusLabel.isNotBlank()) {
                        Tag(
                            meal.statusLabel,
                            color = if (meal.statusLabel == "Отменено") c.red else c.green,
                            dot = true
                        )
                    }
                    if (meal.kind != MealTransactionKind.PREFERENTIAL) {
                        Caption("Платное", color = JournalMuted)
                    }
                    if (meal.timeLabel.isNotBlank()) {
                        Caption(meal.timeLabel, color = c.tertiary)
                    }
                }
            }
            Text(
                when (meal.kind) {
                    MealTransactionKind.PREFERENTIAL -> "Льготное"
                    else -> if (meal.amountRub > 0.0) formatRubles(meal.amountRub) else "—"
                },
                color = if (meal.kind == MealTransactionKind.PREFERENTIAL) c.green else JournalText,
                style = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, fontFeatureSettings = "tnum")
            )
        }
        AnimatedVisibility(visible = expanded && hasItems) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(FlowShape.control)
                    .background(c.raised)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                meal.items.forEach { item ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Caption(
                            if (item.amount > 1) "${item.name} ×${item.amount}" else item.name,
                            Modifier.weight(1f),
                            color = JournalText
                        )
                        item.priceRub?.takeIf { it > 0.0 }?.let {
                            Caption(formatRubles(it), color = JournalMuted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BuffetDayCard(
    purchases: List<MealTransaction>,
    dailyLimitRub: Double?,
    errorKind: MealsErrorKind,
    accent: Color,
    onRetry: () -> Unit,
    onReAuth: (() -> Unit)?
) {
    val c = LocalFlow.current
    val totalSpent = remember(purchases) { purchases.sumOf { it.amountRub } }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .padding(FlowSpace.gutter)
            .testTag("meals_buffet_card"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Буфет", Modifier.weight(1f), color = JournalText, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Caption(
                if (dailyLimitRub != null && dailyLimitRub > 0.0) "Лимит: ${formatRubles(dailyLimitRub)}" else "Нет лимита",
                color = JournalMuted
            )
        }

        when {
            errorKind != MealsErrorKind.NONE && purchases.isEmpty() -> {
                InlineMealsError(errorKind, onRetry, onReAuth)
            }
            purchases.isEmpty() -> {
                Caption("Ничего не приобретено", color = JournalMuted)
            }
            else -> {
                purchases.forEachIndexed { idx, tx ->
                    if (idx > 0) FlowDivider()
                    BuffetPurchaseRow(tx)
                }
                FlowDivider()
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Итого за день", color = JournalMuted, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        formatRubles(totalSpent),
                        color = accent,
                        style = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 15.sp, fontFeatureSettings = "tnum")
                    )
                }
            }
        }
    }
}

@Composable
private fun BuffetPurchaseRow(tx: MealTransaction) {
    val c = LocalFlow.current
    val items = tx.items
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (items.isNotEmpty()) {
            items.forEach { item ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (item.amount > 1) "${item.name} ×${item.amount}" else item.name,
                            color = JournalText,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    item.priceRub?.takeIf { it > 0.0 }?.let {
                        Text(
                            formatRubles(it * item.amount),
                            color = JournalText,
                            style = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, fontFeatureSettings = "tnum")
                        )
                    }
                }
            }
            if (tx.timeLabel.isNotBlank()) {
                Caption(tx.timeLabel, color = c.tertiary)
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    Text(tx.title, color = JournalText, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (tx.timeLabel.isNotBlank()) Caption(tx.timeLabel, color = c.tertiary)
                }
                Text(
                    formatRubles(tx.amountRub),
                    color = JournalText,
                    style = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, fontFeatureSettings = "tnum")
                )
            }
        }
    }
}

@Composable
private fun MealComplexCard(
    complex: MealComplex,
    menuKind: MealMenuKind,
    accent: Color
) {
    val c = LocalFlow.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .padding(FlowSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    complex.mealType,
                    color = accent,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                if (!complex.title.equals(complex.mealType, ignoreCase = true)) {
                    Text(
                        complex.title,
                        color = JournalText,
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
            when (menuKind) {
                MealMenuKind.PAID -> {
                    complex.priceRub?.let {
                        Text(
                            formatRubles(it),
                            color = JournalText,
                            style = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp, fontFeatureSettings = "tnum")
                        )
                    }
                }
                MealMenuKind.PREFERENTIAL -> {
                    if (complex.dishCount > 0) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.green.copy(alpha = 0.14f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                dishesCountLabel(complex.dishCount),
                                color = c.green,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        if (complex.dishes.isNotEmpty()) {
            FlowDivider()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                complex.dishes.forEach { dish ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                dish.name,
                                Modifier.weight(1f),
                                color = JournalText,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            if (menuKind == MealMenuKind.PAID && dish.priceRub != null && dish.priceRub > 0.0) {
                                Caption(formatRubles(dish.priceRub), color = JournalMuted)
                            }
                        }
                        if (dish.description.isNotBlank()) {
                            Caption(dish.description, color = JournalMuted)
                        }
                        if (dish.ingredients.isNotBlank() &&
                            !dish.ingredients.equals(dish.description, ignoreCase = true) &&
                            !dish.ingredients.equals(dish.name, ignoreCase = true)
                        ) {
                            Caption(dish.ingredients, color = c.tertiary)
                        }
                        val meta = listOfNotNull(
                            dish.weight.takeIf { it.isNotBlank() },
                            dish.calories.takeIf { it.isNotBlank() },
                            listOf(dish.proteins, dish.fats, dish.carbohydrates)
                                .filter { it.isNotBlank() }
                                .joinToString(" · ")
                                .takeIf { it.isNotBlank() }
                        ).joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Caption(meta, color = c.tertiary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineMealsError(
    errorKind: MealsErrorKind,
    onRetry: () -> Unit,
    onReAuth: (() -> Unit)?
) {
    val c = LocalFlow.current
    val msg = when (errorKind) {
        MealsErrorKind.SESSION_EXPIRED -> "Сессия МЭШ истекла. Выполните вход заново."
        MealsErrorKind.RATE_LIMITED -> "Слишком много запросов. Повторите через минуту."
        MealsErrorKind.NO_PROFILE -> "Профиль учащегося не найден."
        else -> "Ошибка загрузки данных."
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Caption(msg, color = c.red)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = onRetry, contentPadding = PaddingValues(0.dp)) {
                Text("Повторить", color = c.accent)
            }
            if (errorKind == MealsErrorKind.SESSION_EXPIRED && onReAuth != null) {
                TextButton(onClick = onReAuth, contentPadding = PaddingValues(0.dp)) {
                    Text("Войти заново", color = c.accent)
                }
            }
        }
    }
}

@Composable
private fun MealsErrorCard(
    message: String,
    isSessionExpired: Boolean,
    onRetry: () -> Unit,
    onReAuth: (() -> Unit)?
) {
    val c = LocalFlow.current
    MeshCard {
        Text(message, color = JournalText, style = MaterialTheme.typography.bodyLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = onRetry, contentPadding = PaddingValues(0.dp)) {
                Text("Повторить", color = c.accent)
            }
            if (isSessionExpired && onReAuth != null) {
                TextButton(onClick = onReAuth, contentPadding = PaddingValues(0.dp)) {
                    Text("Войти заново", color = c.accent)
                }
            }
        }
    }
}

private fun dishesCountLabel(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    val word = when {
        mod100 in 11..14 -> "блюд"
        mod10 == 1 -> "блюдо"
        mod10 in 2..4 -> "блюда"
        else -> "блюд"
    }
    return "$count $word"
}

private fun formatRubles(amount: Double): String {
    val ruLocale = Locale.forLanguageTag("ru-RU")
    val whole = kotlin.math.abs(amount - amount.toLong()) < 0.005
    return if (whole) {
        String.format(ruLocale, "%,.0f ₽", amount)
    } else {
        String.format(ruLocale, "%,.2f ₽", amount)
    }
}

private fun formatMealsDate(dateIso: String): String {
    val parsed = runCatching { LocalDate.parse(dateIso.take(10)) }.getOrNull() ?: return dateIso
    return parsed.format(DateTimeFormatter.ofPattern("d MMMM", ru))
}
