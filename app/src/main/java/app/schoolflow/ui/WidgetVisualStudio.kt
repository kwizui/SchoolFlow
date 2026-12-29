package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.copyText
import app.schoolflow.widget.*
import app.schoolflow.widgetLabel
import java.util.UUID

internal enum class StudioTab(val label: String) {
    BACKGROUND("Фон"),
    TYPOGRAPHY("Текст"),
    CONTENT("Содержимое"),
    COMPONENTS("Компоненты"),
    EFFECTS("Эффекты"),
    PRESETS("Пресеты")
}

private data class GradientPresetSpec(
    val label: String,
    val start: Int,
    val mid: Int?,
    val end: Int,
    val angle: Int
)

private val studioGradientPresets = listOf(
    GradientPresetSpec("Океан", 0xFF0A1B3D.toInt(), 0xFF0E4D7A.toInt(), 0xFF1485A8.toInt(), 135),
    GradientPresetSpec("Аврора", 0xFF102A24.toInt(), 0xFF1A5E53.toInt(), 0xFF28829E.toInt(), 135),
    GradientPresetSpec("Закат", 0xFF33142C.toInt(), 0xFF7B2848.toInt(), 0xFFC75B39.toInt(), 125),
    GradientPresetSpec("Космос", 0xFF0D0D1F.toInt(), 0xFF2B1D54.toInt(), 0xFF0A84FF.toInt(), 150),
    GradientPresetSpec("Графит", 0xFF111318.toInt(), null, 0xFF262B36.toInt(), 180)
)

private val studioAccentSwatches = listOf(
    0xFFF5F5F5.toInt(), 0xFFA8ABB2.toInt(), 0xFF0A84FF.toInt(), 0xFF30D158.toInt(),
    0xFF51B8B8.toInt(), 0xFFFFD60A.toInt(), 0xFFFF9F0A.toInt(), 0xFFFF453A.toInt(),
    0xFFBF5AF2.toInt(), 0xFF000000.toInt()
)

@Composable
internal fun StudioTabBar(
    selected: StudioTab,
    onSelect: (StudioTab) -> Unit
) {
    UnifiedSlidingSegmentedControl(StudioTab.entries, selected, onSelect, minSegmentWidth = 102.dp) { tab, _ ->
        SegmentLabel(tab.label)
    }
}

@Composable
internal fun StudioBackgroundTab(
    style: WidgetStyle,
    defaultStyle: WidgetStyle,
    library: WidgetLibrary,
    vm: SchoolViewModel,
    onTransparentPicked: () -> Unit,
    update: (WidgetStyle) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val bgAlpha = style.alpha(WidgetInk.BACKGROUND)
    val isTransparent = bgAlpha == 0 && !style.gradient.enabled && style.geometry.border == 0

    FlowGroup {
        Section("Стиль фона")
        val choices = listOf("AMOLED", "Liquid Glass", "Прозрачный 0%", "Градиент", "Светлый")
        val background = when {
            style.gradient.enabled -> choices[3]
            isTransparent -> choices[2]
            style.preset == WidgetPreset.AMOLED && bgAlpha > 0 -> choices[0]
            style.preset == WidgetPreset.LIQUID_GLASS && bgAlpha > 0 -> choices[1]
            style.preset == WidgetPreset.SNOW -> choices[4]
            else -> null
        }
        UnifiedSlidingSegmentedControl(choices, background, { choice ->
            haptics.widgetInteract()
            val next = when (choice) {
                choices[0] -> style.theme(WidgetPreset.AMOLED)
                choices[1] -> style.theme(WidgetPreset.LIQUID_GLASS)
                choices[2] -> {
                    onTransparentPicked()
                    style.theme(WidgetPreset.TRANSPARENT)
                }
                choices[3] -> {
                    val alpha = if (bgAlpha == 0) 92 else bgAlpha
                    style.copy(gradient = style.gradient.copy(enabled = true), opacity = style.opacity + (WidgetInk.BACKGROUND to alpha))
                }
                else -> style.theme(WidgetPreset.SNOW)
            }
            update(next)
        }, minSegmentWidth = 108.dp, allowReselect = true, hapticFeedback = false) { label, _ -> SegmentLabel(label) }

        SwitchLine(
            label = "Полностью прозрачный фон",
            checked = isTransparent,
            toggle = { enable ->
                if (enable) {
                    onTransparentPicked()
                    update(style.theme(WidgetPreset.TRANSPARENT))
                } else {
                    update(style.copy(opacity = style.opacity + (WidgetInk.BACKGROUND to 85)))
                }
            },
            detail = "На рабочем столе останутся только элементы виджета поверх ваших обоев"
        )

        WidgetNumber("Прозрачность фона (%)", bgAlpha, 0..100) { value ->
            if (value == 0) onTransparentPicked()
            val extraOpacity = if (value == 0) {
                mapOf(
                    WidgetInk.BACKGROUND to 0,
                    WidgetInk.CARD to 0,
                    WidgetInk.CURRENT_CARD to 0,
                    WidgetInk.NEXT_CARD to 0,
                    WidgetInk.TIMER_CARD to 0,
                    WidgetInk.SHADOW to 0
                )
            } else {
                mapOf(WidgetInk.BACKGROUND to value)
            }
            update(style.copy(opacity = style.opacity + extraOpacity))
        }
        QuickOpacity { value ->
            if (value == 0) onTransparentPicked()
            val extraOpacity = if (value == 0) {
                mapOf(
                    WidgetInk.BACKGROUND to 0,
                    WidgetInk.CARD to 0,
                    WidgetInk.CURRENT_CARD to 0,
                    WidgetInk.NEXT_CARD to 0,
                    WidgetInk.TIMER_CARD to 0,
                    WidgetInk.SHADOW to 0
                )
            } else {
                mapOf(WidgetInk.BACKGROUND to value)
            }
            update(style.copy(opacity = style.opacity + extraOpacity))
        }

        WidgetNumber("Общая прозрачность виджета (%)", style.overallOpacity, 0..100) {
            update(style.copy(overallOpacity = it))
        }

        if (!style.gradient.enabled) {
            ColorControl(
                label = "Цвет фона",
                value = style.colors[WidgetInk.BACKGROUND]?.argb ?: WidgetInk.BACKGROUND.base,
                library = library,
                vm = vm
            ) { argb ->
                val nextAlpha = if (bgAlpha == 0) 90 else bgAlpha
                update(
                    style.copy(
                        preset = WidgetPreset.CUSTOM,
                        colors = style.colors + (WidgetInk.BACKGROUND to WidgetColor(argb, ColorSource.CUSTOM)),
                        opacity = style.opacity + (WidgetInk.BACKGROUND to nextAlpha)
                    )
                )
            }
        }
    }

    FlowGroup {
        Section("Градиент фона")
        SwitchLine("Использовать градиент", style.gradient.enabled) { enabled ->
            val nextAlpha = if (enabled && bgAlpha == 0) 95 else bgAlpha
            update(
                style.copy(
                    gradient = style.gradient.copy(enabled = enabled),
                    opacity = style.opacity + (WidgetInk.BACKGROUND to nextAlpha)
                )
            )
        }
        if (style.gradient.enabled) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                studioGradientPresets.forEach { preset ->
                    val colors = listOfNotNull(preset.start, preset.mid, preset.end).map { Color(it) }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable {
                                haptics.widgetInteract()
                                update(
                                    style.copy(
                                        gradient = WidgetGradient(
                                            enabled = true,
                                            startColor = preset.start,
                                            midColor = preset.mid,
                                            endColor = preset.end,
                                            angle = preset.angle
                                        )
                                    )
                                )
                            }
                            .padding(4.dp)
                    ) {
                        Box(
                            Modifier
                                .size(width = 58.dp, height = 34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Brush.linearGradient(colors))
                        )
                        Caption(preset.label)
                    }
                }
            }
            ColorControl("Начальный цвет", style.gradient.startColor, library, vm) { col ->
                update(style.copy(gradient = style.gradient.copy(startColor = col)))
            }
            SwitchLine("Промежуточный цвет", style.gradient.midColor != null) { hasMid ->
                update(
                    style.copy(
                        gradient = style.gradient.copy(
                            midColor = if (hasMid) 0xFF1F4E78.toInt() else null
                        )
                    )
                )
            }
            style.gradient.midColor?.let { mid ->
                ColorControl("Средний цвет", mid, library, vm) { col ->
                    update(style.copy(gradient = style.gradient.copy(midColor = col)))
                }
            }
            ColorControl("Конечный цвет", style.gradient.endColor, library, vm) { col ->
                update(style.copy(gradient = style.gradient.copy(endColor = col)))
            }
            WidgetNumber("Угол градиента (°)", style.gradient.angle, 0..360) { angle ->
                update(style.copy(gradient = style.gradient.copy(angle = angle)))
            }
            UnifiedSlidingSegmentedControl(listOf(0, 45, 90, 135, 180, 270), style.gradient.angle, { angle ->
                update(style.copy(gradient = style.gradient.copy(angle = angle)))
            }, minSegmentWidth = 50.dp) { angle, _ -> SegmentLabel("$angle°") }
        }
    }

    FlowGroup {
        Section("Углы, обводка и отступы")
        val g = style.geometry
        CornerRadiusControl(style, update)
        WidgetNumber("Скругление внутренних карточек", g.innerRadius, 0..24) {
            update(style.copy(geometry = g.copy(innerRadius = it)))
        }
        SwitchLine("Показывать обводку", g.border > 0) { enabled ->
            update(style.copy(geometry = g.copy(border = if (enabled) 1 else 0)))
        }
        if (g.border > 0) {
            WidgetNumber("Толщина обводки", g.border, 1..6) {
                update(style.copy(geometry = g.copy(border = it)))
            }
            ColorControl(
                label = "Цвет обводки",
                value = style.colors[WidgetInk.BORDER]?.argb ?: WidgetInk.BORDER.base,
                library = library,
                vm = vm
            ) { argb ->
                update(style.copy(colors = style.colors + (WidgetInk.BORDER to WidgetColor(argb, ColorSource.CUSTOM))))
            }
            WidgetNumber("Прозрачность обводки (%)", style.alpha(WidgetInk.BORDER), 0..100) {
                update(style.copy(opacity = style.opacity + (WidgetInk.BORDER to it)))
            }
        }
        WidgetNumber("Горизонтальный внутренний отступ", g.horizontal, 0..22) {
            update(style.copy(geometry = g.copy(horizontal = it)))
        }
        WidgetNumber("Вертикальный внутренний отступ", g.vertical, 0..22) {
            update(style.copy(geometry = g.copy(vertical = it)))
        }
        WidgetNumber("Отступ внутри блоков", g.inner, 0..10) {
            update(style.copy(geometry = g.copy(inner = it)))
        }
        ContrastNote(style)
        TextButton(onClick = {
            haptics.widgetInteract()
            update(
                style.copy(
                    preset = defaultStyle.preset,
                    colors = style.colors - WidgetInk.BACKGROUND - WidgetInk.BORDER,
                    opacity = style.opacity - WidgetInk.BACKGROUND - WidgetInk.BORDER - WidgetInk.SHADOW,
                    geometry = defaultStyle.geometry,
                    gradient = WidgetGradient(),
                    overallOpacity = 100
                )
            )
        }) {
            Text("Сбросить настройки фона")
        }
    }
}

@Composable
internal fun StudioTypographyTab(
    style: WidgetStyle,
    defaultStyle: WidgetStyle,
    snapshot: WidgetSnapshot,
    library: WidgetLibrary,
    vm: SchoolViewModel,
    update: (WidgetStyle) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val kind = LocalSchoolConfig.current.sessionKind
    var role by rememberSaveable { mutableStateOf(WidgetText.TIMER) }
    val text = style.text(role)
    fun setRoleStyle(next: TextStyle) {
        update(style.copy(typography = style.typography + (role to next)))
    }

    FlowGroup {
        Section("Общая типографика")
        MenuChoice("Основной шрифт виджета", WidgetFont.entries, style.font, { kind.widgetLabel(it.label) }) {
            update(style.withFont(it))
        }
        WidgetNumber("Общий масштаб текста (%)", style.scale, 65..130) {
            update(style.copy(scale = it))
        }
        SwitchLine(
            label = copyText(R.string.widget_adapt_text),
            checked = style.adaptation.text,
            toggle = { update(style.copy(adaptation = style.adaptation.copy(text = it))) },
            detail = "Защищает текст от обрезания и исчезновения при крупном шрифте"
        )
    }

    FlowGroup {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Section("Индивидуальная настройка текста")
                Caption("Выберите элемент и настройте его независимо от остальных")
            }
            TextButton(onClick = {
                haptics.widgetInteract()
                update(
                    style.copy(
                        typography = style.typography - role,
                        richTexts = style.richTexts - role
                    )
                )
            }) {
                Text("Сбросить")
            }
        }
        UnifiedSlidingSegmentedControl(WidgetText.entries, role, { role = it }, minSegmentWidth = 104.dp) { candidate, _ ->
            val favorite = if (style.richTexts[candidate].isNullOrEmpty()) "" else " ★"
            SegmentLabel(kind.widgetLabel(candidate.label) + favorite)
        }

        MenuChoice("Шрифт элемента", WidgetFont.entries, text.font, { kind.widgetLabel(it.label) }) {
            setRoleStyle(text.copy(font = it, customFontOverride = true))
        }
        WidgetNumber("Размер шрифта", text.size, 9..36) { setRoleStyle(text.copy(size = it)) }
        MenuChoice("Толщина шрифта", WidgetWeight.entries, text.weight, { it.label }) {
            setRoleStyle(text.copy(weight = it))
        }
        SwitchLine("Наклонный (курсив)", text.italic) { setRoleStyle(text.copy(italic = it)) }
        ColorControl(
            label = "Цвет текста",
            value = text.color ?: WidgetInk.PRIMARY.base,
            library = library,
            vm = vm
        ) { setRoleStyle(text.copy(color = it)) }
        if (text.color != null) {
            TextButton(onClick = { haptics.select(); setRoleStyle(text.copy(color = null)) }) {
                Text("Вернуть цвет из темы")
            }
        }
        WidgetNumber("Прозрачность текста (%)", text.opacity, 0..100) { setRoleStyle(text.copy(opacity = it)) }
        WidgetNumber("Межбуквенный интервал", text.letterSpacing, -5..30) { setRoleStyle(text.copy(letterSpacing = it)) }
        WidgetNumber("Межстрочный интервал (%)", text.lineHeightPct, 80..180) { setRoleStyle(text.copy(lineHeightPct = it)) }
        MenuChoice("Выравнивание", WidgetAlign.entries, text.align, { it.label }) { setRoleStyle(text.copy(align = it)) }
        MenuChoice("Регистр букв", WidgetTextCase.entries, text.effectiveCase, { it.label }) {
            setRoleStyle(text.copy(textCase = it, upper = it == WidgetTextCase.UPPER))
        }
        WidgetNumber("Максимум строк", text.lines, 1..4) { setRoleStyle(text.copy(lines = it)) }
        WidgetNumber("Отступ сверху", text.paddingTop, 0..16) { setRoleStyle(text.copy(paddingTop = it)) }
        WidgetNumber("Отступ снизу", text.paddingBottom, 0..16) { setRoleStyle(text.copy(paddingBottom = it)) }
        WidgetNumber("Боковой отступ", text.paddingHorizontal, 0..16) { setRoleStyle(text.copy(paddingHorizontal = it)) }
    }

    FlowGroup {
        val currentFragments = style.richTexts[role].orEmpty()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Section("Оформление слов и фрагментов")
                Caption("Выделите отдельные слова или числа своим шрифтом, размером и цветом — например, «До конца урока 15 минут»")
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StudioPill(label = "Пример: «До конца урока 15 минут»", selected = false) {
                haptics.add()
                val sample = listOf(
                    WidgetStyledFragment(
                        text = "До конца урока ",
                        sizeSp = 12,
                        weight = WidgetWeight.REGULAR,
                        color = 0xFFA8ABB2.toInt()
                    ),
                    WidgetStyledFragment(
                        text = "{remaining_minutes}",
                        sizeSp = 24,
                        weight = WidgetWeight.BOLD,
                        color = 0xFF30D158.toInt()
                    ),
                    WidgetStyledFragment(
                        text = " минут",
                        sizeSp = 15,
                        font = WidgetFont.SERIF,
                        weight = WidgetWeight.MEDIUM,
                        color = 0xFFF5F5F5.toInt()
                    )
                )
                update(style.copy(richTexts = style.richTexts + (role to sample)))
            }
            StudioPill(label = "+ Фрагмент", selected = false) {
                haptics.add()
                val next = currentFragments + WidgetStyledFragment(
                    text = if (currentFragments.isEmpty()) "{current_lesson}" else " ",
                    sizeSp = text.size,
                    weight = text.weight
                )
                update(style.copy(richTexts = style.richTexts + (role to next)))
            }
            if (currentFragments.isNotEmpty()) {
                StudioPill(label = "Обычный текст", selected = false) {
                    haptics.delete()
                    update(style.copy(richTexts = style.richTexts - role))
                }
            }
        }

        if (currentFragments.isNotEmpty()) {
            FragmentListEditor(
                fragments = currentFragments,
                baseStyle = text,
                snapshot = snapshot,
                library = library,
                vm = vm,
                onChange = { next ->
                    val updatedMap = if (next.isEmpty()) style.richTexts - role else style.richTexts + (role to next)
                    update(style.copy(richTexts = updatedMap))
                }
            )
        } else {
            Caption(
                "Сейчас элемент использует стандартный текст. Нажмите «+ Фрагмент» или готовый пример выше, чтобы оформить каждое слово отдельно.",
                color = c.secondary
            )
        }
    }
}

@Composable
private fun FragmentListEditor(
    fragments: List<WidgetStyledFragment>,
    baseStyle: TextStyle,
    snapshot: WidgetSnapshot,
    library: WidgetLibrary,
    vm: SchoolViewModel,
    onChange: (List<WidgetStyledFragment>) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    var selectedIdx by remember(fragments.size) {
        mutableIntStateOf(fragments.lastIndex.coerceAtLeast(0))
    }
    val safeIdx = selectedIdx.coerceIn(0, fragments.lastIndex.coerceAtLeast(0))
    val values = remember(snapshot) { WidgetVariableResolver.buildValues(snapshot) }

    // Visual strip preview of styled fragments
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .clip(RoundedCornerShape(12.dp))
            .background(c.background)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        fragments.forEachIndexed { idx, frag ->
            val selected = idx == safeIdx
            val resolved = WidgetVariableResolver.resolve(frag.text, values).ifBlank { "…" }
            val fragColor = frag.color?.let { Color(it) } ?: c.text
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) c.accent.copy(alpha = 0.2f) else c.surface)
                    .border(1.dp, if (selected) c.accent else Color.Transparent, RoundedCornerShape(8.dp))
                    .clickable {
                        haptics.select()
                        selectedIdx = idx
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = resolved,
                    color = fragColor.copy(alpha = (frag.opacity / 100f).coerceIn(0.25f, 1f)),
                    fontWeight = when (frag.weight ?: baseStyle.weight) {
                        WidgetWeight.LIGHT -> FontWeight.Light
                        WidgetWeight.REGULAR -> FontWeight.Normal
                        WidgetWeight.MEDIUM -> FontWeight.Medium
                        WidgetWeight.SEMIBOLD -> FontWeight.SemiBold
                        WidgetWeight.BOLD -> FontWeight.Bold
                    },
                    fontStyle = if (frag.italic) FontStyle.Italic else FontStyle.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    val active = fragments.getOrNull(safeIdx) ?: return
    fun updateActive(next: WidgetStyledFragment) {
        onChange(fragments.toMutableList().apply { set(safeIdx, next) })
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.surface)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Фрагмент ${safeIdx + 1} из ${fragments.size}",
                style = MaterialTheme.typography.titleSmall,
                color = c.text,
                modifier = Modifier.weight(1f)
            )
            if (safeIdx > 0) {
                TextButton(onClick = {
                    haptics.widgetInteract()
                    val swapped = fragments.toMutableList().apply {
                        val tmp = get(safeIdx)
                        set(safeIdx, get(safeIdx - 1))
                        set(safeIdx - 1, tmp)
                    }
                    selectedIdx = safeIdx - 1
                    onChange(swapped)
                }) { Text("←") }
            }
            if (safeIdx < fragments.lastIndex) {
                TextButton(onClick = {
                    haptics.widgetInteract()
                    val swapped = fragments.toMutableList().apply {
                        val tmp = get(safeIdx)
                        set(safeIdx, get(safeIdx + 1))
                        set(safeIdx + 1, tmp)
                    }
                    selectedIdx = safeIdx + 1
                    onChange(swapped)
                }) { Text("→") }
            }
            TextButton(onClick = {
                haptics.delete()
                val next = fragments.filterIndexed { i, _ -> i != safeIdx }
                selectedIdx = (safeIdx - 1).coerceAtLeast(0)
                onChange(next)
            }) { Text("Удалить", color = c.red) }
        }

        Field(
            label = "Текст фрагмента",
            value = active.text,
            onChange = { updateActive(active.copy(text = it.take(120))) }
        )

        Caption("Вставить динамическую переменную:")
        VariableChipRow { token ->
            haptics.add()
            updateActive(active.copy(text = (active.text + token).take(120)))
        }

        WidgetNumber("Размер фрагмента", active.sizeSp ?: baseStyle.size, 8..44) {
            updateActive(active.copy(sizeSp = it))
        }
        MenuChoice("Шрифт фрагмента", WidgetFont.entries, active.font ?: baseStyle.font, { it.label }) {
            updateActive(active.copy(font = it))
        }
        MenuChoice("Толщина фрагмента", WidgetWeight.entries, active.weight ?: baseStyle.weight, { it.label }) {
            updateActive(active.copy(weight = it))
        }
        SwitchLine("Наклон (курсив)", active.italic) { updateActive(active.copy(italic = it)) }
        Caption("Быстрый цвет:")
        Swatches(studioAccentSwatches) { updateActive(active.copy(color = it)) }
        ColorControl(
            label = "Произвольный цвет фрагмента",
            value = active.color ?: baseStyle.color ?: WidgetInk.PRIMARY.base,
            library = library,
            vm = vm
        ) { updateActive(active.copy(color = it)) }
        WidgetNumber("Прозрачность фрагмента (%)", active.opacity, 0..100) {
            updateActive(active.copy(opacity = it))
        }
        WidgetNumber("Межбуквенный интервал", active.letterSpacing, -5..30) {
            updateActive(active.copy(letterSpacing = it))
        }
        MenuChoice("Регистр фрагмента", WidgetTextCase.entries, active.textCase, { it.label }) {
            updateActive(active.copy(textCase = it))
        }
    }
}

@Composable
internal fun StudioContentTab(
    style: WidgetStyle,
    defaultStyle: WidgetStyle,
    snapshot: WidgetSnapshot,
    update: (WidgetStyle) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val kind = LocalSchoolConfig.current.sessionKind
    val liveValues = remember(snapshot) { WidgetVariableResolver.buildValues(snapshot) }
    var activeLabelKey by rememberSaveable { mutableStateOf(WidgetLabelKey.UNTIL_END) }

    FlowGroup {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Section("Свои названия стандартных надписей")
                Caption("Замените стандартные подписи, например «До конца урока» → «Осталось»")
            }
            if (style.customLabels.isNotEmpty()) {
                TextButton(onClick = {
                    haptics.widgetInteract()
                    update(style.copy(customLabels = emptyMap()))
                }) { Text("Сбросить") }
            }
        }

        val quickSuggestions = mapOf(
            WidgetLabelKey.UNTIL_END to listOf("Осталось", "До звонка", "Ещё"),
            WidgetLabelKey.CURRENT_LESSON to listOf("Сейчас", "Идёт урок", "На уроке"),
            WidgetLabelKey.NEXT_LESSON to listOf("Далее", "Потом", "Следующий"),
            WidgetLabelKey.BREAK_LABEL to listOf("Перерыв", "Отдых", "Перемена")
        )

        WidgetLabelKey.editable.forEach { (key, defaultLabel, hint) ->
            val currentVal = style.customLabels[key].orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(defaultLabel, style = MaterialTheme.typography.titleSmall, color = c.text, modifier = Modifier.weight(1f))
                    if (currentVal.isNotEmpty()) {
                        TextButton(onClick = {
                            haptics.select()
                            update(style.copy(customLabels = style.customLabels - key))
                        }) { Text("Стандарт") }
                    }
                }
                Field(
                    label = hint,
                    value = currentVal,
                    onChange = { input ->
                        activeLabelKey = key
                        val trimmed = input.take(120)
                        val next = if (trimmed.isEmpty()) style.customLabels - key else style.customLabels + (key to trimmed)
                        update(style.copy(customLabels = next))
                    }
                )
                UnifiedSlidingSegmentedControl(quickSuggestions[key].orEmpty(), currentVal, { suggestion ->
                    activeLabelKey = key
                    update(style.copy(customLabels = style.customLabels + (key to suggestion)))
                }, minSegmentWidth = 116.dp) { suggestion, _ -> SegmentLabel(suggestion) }
            }
        }
    }

    FlowGroup {
        Section("Динамические переменные")
        Caption("Нажмите на переменную, чтобы добавить её в подпись «${WidgetLabelKey.editable.firstOrNull { it.first == activeLabelKey }?.second ?: "До конца урока"}»")
        VariableChipRow(liveValues = liveValues) { token ->
            haptics.add()
            val prev = style.customLabels[activeLabelKey].orEmpty()
            val joined = if (prev.isBlank() || prev.endsWith(" ")) "$prev$token" else "$prev $token"
            update(style.copy(customLabels = style.customLabels + (activeLabelKey to joined.take(120))))
        }
    }

    FlowGroup {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Section("Отображаемые данные")
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                haptics.widgetInteract()
                update(style.copy(fields = defaultStyle.fields))
            }) { Text("Сбросить") }
        }
        val primaryFields = listOf(
            WidgetField.SUBJECT, WidgetField.ICON, WidgetField.ROOM,
            WidgetField.TIMER, WidgetField.TIMER_CAPTION, WidgetField.PROGRESS,
            WidgetField.NEXT, WidgetField.START, WidgetField.END,
            WidgetField.DATE, WidgetField.WEEKDAY, WidgetField.STATUS,
            WidgetField.REMAINING, WidgetField.AVERAGE, WidgetField.SUBJECT_AVERAGE, WidgetField.GRADES,
            WidgetField.HOMEWORK, WidgetField.TABLE, WidgetField.DIVIDERS
        )
        primaryFields.forEach { field ->
            SwitchLine(kind.widgetLabel(field.label), field in style.fields) { enabled ->
                update(style.copy(fields = if (enabled) style.fields + field else style.fields - field))
            }
        }
    }
}

@Composable
internal fun StudioComponentsTab(
    style: WidgetStyle,
    defaultStyle: WidgetStyle,
    snapshot: WidgetSnapshot,
    library: WidgetLibrary,
    vm: SchoolViewModel,
    update: (WidgetStyle) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val kind = LocalSchoolConfig.current.sessionKind
    var editingItemId by rememberSaveable { mutableStateOf<String?>(null) }

    FlowGroup {
        Section("Расположение и интервалы")
        UnifiedSlidingSegmentedControl(WidgetLayoutOrientation.entries, style.orientation, { orientation ->
            haptics.widgetInteract()
            update(style.copy(orientation = orientation))
        }, hapticFeedback = false) { orientation, _ -> SegmentLabel(orientation.label) }

        val currentVAlign = style.adaptation.verticalAlign ?: WidgetVerticalAlign.TOP
        MenuChoice("Выравнивание по вертикали", WidgetVerticalAlign.entries, currentVAlign, {
            when (it) {
                WidgetVerticalAlign.TOP -> "Сверху"
                WidgetVerticalAlign.CENTER -> "По центру"
                WidgetVerticalAlign.BOTTOM -> "Снизу"
            }
        }) { align ->
            update(style.copy(adaptation = style.adaptation.copy(verticalAlign = align)))
        }

        val spacingDisplay = if (style.elementSpacing in 0..24) style.elementSpacing else style.geometry.gap
        WidgetNumber("Интервал между элементами", spacingDisplay, 0..24) {
            update(style.copy(elementSpacing = it, geometry = style.geometry.copy(gap = it.coerceAtMost(12))))
        }

        SwitchLine(
            label = copyText(R.string.widget_adapt_fill),
            checked = style.adaptation.fillSpace,
            toggle = { update(style.copy(adaptation = style.adaptation.copy(fillSpace = it))) },
            detail = copyText(R.string.widget_adapt_fill_hint)
        )

        val activeTemplate = remember(style.order, style.fields) {
            WidgetTemplate.entries.firstOrNull { candidate ->
                candidate != WidgetTemplate.CUSTOM &&
                    (candidate.order + WidgetBlock.entries).distinct() == style.order &&
                    candidate.fields == style.fields
            } ?: WidgetTemplate.CUSTOM
        }
        MenuChoice("Готовая композиция", WidgetTemplate.entries, activeTemplate, { kind.widgetLabel(it.label) }) {
            update(style.template(it))
        }
    }

    FlowGroup {
        Section("Добавить элемент")
        Caption("Создайте собственные текстовые блоки с переменными, иконки и разделители")
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StudioPill(label = "+ Текстовый блок", selected = false) {
                haptics.add()
                val newItem = WidgetCustomItem(
                    id = "txt_${UUID.randomUUID().toString().take(8)}",
                    type = WidgetCustomItemType.TEXT,
                    text = "{current_lesson} · {room}",
                    sizeSp = 14,
                    weight = WidgetWeight.MEDIUM,
                    block = WidgetBlock.CURRENT
                )
                editingItemId = newItem.id
                update(style.copy(customItems = style.customItems + newItem))
            }
            StudioPill(label = "+ Иконка", selected = false) {
                haptics.add()
                val newItem = WidgetCustomItem(
                    id = "ico_${UUID.randomUUID().toString().take(8)}",
                    type = WidgetCustomItemType.ICON,
                    iconKey = "subject_physics",
                    thicknessDp = 24,
                    align = WidgetAlign.CENTER,
                    block = WidgetBlock.HEADER
                )
                editingItemId = newItem.id
                update(style.copy(customItems = style.customItems + newItem))
            }
            StudioPill(label = "+ Разделитель", selected = false) {
                haptics.add()
                val newItem = WidgetCustomItem(
                    id = "div_${UUID.randomUUID().toString().take(8)}",
                    type = WidgetCustomItemType.DIVIDER,
                    widthPct = 85,
                    thicknessDp = 2,
                    align = WidgetAlign.CENTER,
                    paddingTop = 2,
                    paddingBottom = 2,
                    block = WidgetBlock.CURRENT
                )
                editingItemId = newItem.id
                update(style.copy(customItems = style.customItems + newItem))
            }
        }

        if (style.customItems.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            style.customItems.forEachIndexed { idx, item ->
                val expanded = editingItemId == item.id
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.surface)
                        .border(1.dp, if (expanded) c.accent else Color.Transparent, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.select()
                                editingItemId = if (expanded) null else item.id
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = when (item.type) {
                                    WidgetCustomItemType.TEXT -> item.text.ifBlank { item.type.label }
                                    WidgetCustomItemType.ICON -> "Иконка"
                                    WidgetCustomItemType.DIVIDER -> "Разделитель (${item.widthPct}%)"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = if (item.visible) c.text else c.secondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Caption("${item.type.label} · ${kind.widgetLabel(item.block.label)}")
                        }
                        if (idx > 0) {
                            TextButton(onClick = {
                                haptics.widgetInteract()
                                val swapped = style.customItems.toMutableList().apply {
                                    val tmp = get(idx); set(idx, get(idx - 1)); set(idx - 1, tmp)
                                }
                                update(style.copy(customItems = swapped))
                            }) { Text("↑") }
                        }
                        if (idx < style.customItems.lastIndex) {
                            TextButton(onClick = {
                                haptics.widgetInteract()
                                val swapped = style.customItems.toMutableList().apply {
                                    val tmp = get(idx); set(idx, get(idx + 1)); set(idx + 1, tmp)
                                }
                                update(style.copy(customItems = swapped))
                            }) { Text("↓") }
                        }
                        ActionIcon(Glyph.TRASH, "Удалить элемент") {
                            haptics.delete()
                            update(style.copy(customItems = style.customItems.filterNot { it.id == item.id }))
                        }
                    }

                    if (expanded) {
                        fun updateItem(next: WidgetCustomItem) {
                            update(style.copy(customItems = style.customItems.map { if (it.id == item.id) next else it }))
                        }
                        SwitchLine("Показывать элемент", item.visible) { updateItem(item.copy(visible = it)) }
                        MenuChoice("Раздел размещения", WidgetBlock.entries, item.block, { kind.widgetLabel(it.label) }) {
                            updateItem(item.copy(block = it))
                        }
                        MenuChoice("Выравнивание", WidgetAlign.entries, item.align, { it.label }) {
                            updateItem(item.copy(align = it))
                        }

                        when (item.type) {
                            WidgetCustomItemType.TEXT -> {
                                Field("Содержимое текста", item.text, { updateItem(item.copy(text = it.take(160))) })
                                Caption("Вставить переменную:")
                                VariableChipRow { token ->
                                    haptics.add()
                                    val joined = if (item.text.isBlank() || item.text.endsWith(" ")) item.text + token else "${item.text} $token"
                                    updateItem(item.copy(text = joined.take(160)))
                                }
                                WidgetNumber("Размер шрифта", item.sizeSp, 8..44) { updateItem(item.copy(sizeSp = it)) }
                                MenuChoice("Шрифт", WidgetFont.entries, item.font, { it.label }) { updateItem(item.copy(font = it)) }
                                MenuChoice("Толщина", WidgetWeight.entries, item.weight, { it.label }) { updateItem(item.copy(weight = it)) }
                                SwitchLine("Курсив", item.italic) { updateItem(item.copy(italic = it)) }
                                ColorControl("Цвет", item.color ?: WidgetInk.PRIMARY.base, library, vm) { updateItem(item.copy(color = it)) }
                                WidgetNumber("Прозрачность (%)", item.opacity, 0..100) { updateItem(item.copy(opacity = it)) }
                                MenuChoice("Регистр", WidgetTextCase.entries, item.textCase, { it.label }) { updateItem(item.copy(textCase = it)) }
                            }
                            WidgetCustomItemType.ICON -> {
                                WidgetNumber("Размер иконки", item.thicknessDp.coerceIn(14, 42), 14..42) {
                                    updateItem(item.copy(thicknessDp = it))
                                }
                                Caption("Выберите иконку:")
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    subjectIcons.take(24).forEach { iconKey ->
                                        val picked = item.iconKey == iconKey
                                        Box(
                                            Modifier
                                                .size(44.dp)
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(if (picked) c.accent.copy(alpha = 0.2f) else c.background)
                                                .border(1.dp, if (picked) c.accent else Color.Transparent, RoundedCornerShape(12.dp))
                                                .clickable {
                                                    haptics.select()
                                                    updateItem(item.copy(iconKey = iconKey))
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            SubjectIcon(iconKey, tint = item.color?.let { Color(it) } ?: c.accent, modifier = Modifier.size(24.dp))
                                        }
                                    }
                                }
                                SwitchLine("Свой монохромный цвет", item.color != null) { customTint ->
                                    updateItem(item.copy(color = if (customTint) WidgetInk.ACCENT.base else null))
                                }
                                item.color?.let { col ->
                                    ColorControl("Цвет иконки", col, library, vm) { updateItem(item.copy(color = it)) }
                                }
                            }
                            WidgetCustomItemType.DIVIDER -> {
                                WidgetNumber("Ширина (%)", item.widthPct, 20..100) { updateItem(item.copy(widthPct = it)) }
                                WidgetNumber("Толщина", item.thicknessDp.coerceIn(1, 6), 1..6) { updateItem(item.copy(thicknessDp = it)) }
                                ColorControl("Цвет разделителя", item.color ?: WidgetInk.DIVIDER.base, library, vm) {
                                    updateItem(item.copy(color = it))
                                }
                                WidgetNumber("Прозрачность (%)", item.opacity, 0..100) { updateItem(item.copy(opacity = it)) }
                            }
                        }
                        WidgetNumber("Отступ сверху", item.paddingTop, 0..16) { updateItem(item.copy(paddingTop = it)) }
                        WidgetNumber("Отступ снизу", item.paddingBottom, 0..16) { updateItem(item.copy(paddingBottom = it)) }
                    }
                }
            }
        }
    }

    FlowGroup {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Section("Порядок блоков")
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                haptics.widgetInteract()
                update(
                    style.copy(
                        order = defaultStyle.order,
                        positions = emptyMap(),
                        orientation = WidgetLayoutOrientation.VERTICAL,
                        elementSpacing = -1
                    )
                )
            }) { Text("Сбросить") }
        }
        val ordered = (style.order + WidgetBlock.entries).distinct()
        ordered.forEachIndexed { index, block ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(c.surface)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(kind.widgetLabel(block.label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                if (index > 0) {
                    TextButton(onClick = {
                        haptics.widgetInteract()
                        val next = ordered.toMutableList().apply {
                            val tmp = get(index); set(index, get(index - 1)); set(index - 1, tmp)
                        }
                        update(style.copy(order = next))
                    }) { Text("↑") }
                }
                if (index < ordered.lastIndex) {
                    TextButton(onClick = {
                        haptics.widgetInteract()
                        val next = ordered.toMutableList().apply {
                            val tmp = get(index); set(index, get(index + 1)); set(index + 1, tmp)
                        }
                        update(style.copy(order = next))
                    }) { Text("↓") }
                }
            }
        }

        FlowDivider()
        Section("Позиция ключевых элементов")
        var posElement by rememberSaveable { mutableStateOf(WidgetElement.TIMER) }
        MenuChoice("Элемент", WidgetElement.entries.filterNot { it == WidgetElement.ADD_GRADE }, posElement, { kind.widgetLabel(it.label) }) { posElement = it }
        MenuChoice("Положение", WidgetPosition.entries, style.position(posElement), { kind.widgetLabel(it.label) }) { pos ->
            update(style.place(posElement, pos))
        }
    }
}

@Composable
internal fun StudioEffectsTab(
    style: WidgetStyle,
    library: WidgetLibrary,
    vm: SchoolViewModel,
    update: (WidgetStyle) -> Unit
) {
    FlowGroup {
        Section("Таймер и обратный отсчёт")
        TimeControls(style, advanced = true, update = update)
    }
    FlowGroup {
        Section("Индикатор прогресса")
        ProgressControls(style, advanced = true, update = update)
    }
    FlowGroup {
        Section("Иконки предметов")
        WidgetEditorControls(EditorGroup.ICONS, style, advanced = true, library = library, vm = vm, update = update)
    }
    FlowGroup {
        Section("Свечение элементов")
        WidgetEditorControls(EditorGroup.GLOW, style, advanced = true, library = library, vm = vm, update = update)
    }
    FlowGroup {
        Section("Поведение при нажатии")
        BehaviorControls(style, update = update)
    }
}

@Composable
internal fun StudioPresetsTab(
    style: WidgetStyle,
    snapshot: WidgetSnapshot,
    library: WidgetLibrary,
    sharedRenderer: StyledWidgetRenderer,
    onSavePreset: () -> Unit,
    onDuplicatePreset: (SavedWidgetTheme) -> Unit,
    onCopyFromOther: () -> Unit,
    onResetDraft: () -> Unit,
    onResetSaved: (() -> Unit)?,
    hasOtherWidgets: Boolean,
    update: (WidgetStyle) -> Unit
) {
    val haptics = LocalHaptics.current
    FlowGroup {
        Section("Встроенные темы")
        ThemeStrip(snapshot, style, sharedRenderer) { preset ->
            haptics.widgetInteract()
            update(style.theme(preset))
        }
    }
    FlowGroup {
        Section("Мои пресеты")
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(Modifier.weight(1f)) {
                MainButton("Сохранить пресет") {
                    haptics.success()
                    onSavePreset()
                }
            }
        }
        if (library.themes.isEmpty()) {
            Caption("Сохранённые пресеты синхронизируются с аккаунтом и доступны на любом виджете.")
        } else {
            library.themes.forEach { saved ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(saved.name, style = MaterialTheme.typography.titleSmall)
                        Caption("Применить или дублировать пресет")
                    }
                    TextButton(onClick = {
                        haptics.widgetInteract()
                        update(saved.style)
                    }) { Text("Применить") }
                    TextButton(
                        enabled = library.themes.size < 50,
                        onClick = {
                            haptics.add()
                            onDuplicatePreset(saved)
                        }
                    ) { Text("Дублировать") }
                }
            }
        }
    }
    FlowGroup {
        Section("Управление конфигурацией")
        if (hasOtherWidgets) {
            TextButton(onClick = { haptics.select(); onCopyFromOther() }) {
                Text("Скопировать настройки с другого виджета")
            }
        }
        TextButton(onClick = { haptics.widgetInteract(); onResetDraft() }) {
            Text("Сбросить черновик к стандарту")
        }
        if (onResetSaved != null) {
            TextButton(onClick = { haptics.delete(); onResetSaved() }) {
                Text("Сбросить сохранённую конфигурацию", color = LocalFlow.current.red)
            }
        }
    }
}

@Composable
private fun VariableChipRow(
    liveValues: Map<String, String>? = null,
    onInsert: (String) -> Unit
) {
    val c = LocalFlow.current
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        WidgetVariable.entries.forEach { variable ->
            val key = variable.token.removePrefix("{").removeSuffix("}")
            val sample = liveValues?.get(key)?.takeIf { it.isNotBlank() }
            val text = if (sample != null) "${variable.label}: $sample" else variable.label
            Box(
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.accent.copy(alpha = 0.12f))
                    .border(1.dp, c.accent.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                    .clickable { onInsert(variable.token) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(text, style = MaterialTheme.typography.labelMedium, color = c.accent, maxLines = 1)
            }
        }
    }
}

@Composable
private fun StudioPill(
    label: String,
    selected: Boolean,
    fillWidth: Boolean = false,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    Box(
        modifier = Modifier
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) c.accent.copy(alpha = 0.18f) else c.surface)
            .border(1.dp, if (selected) c.accent else Color.Transparent, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) c.accent else c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
