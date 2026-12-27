package app.schoolflow.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.copyText
import app.schoolflow.sessionText
import app.schoolflow.widgetLabel
import app.schoolflow.domain.Phase
import app.schoolflow.widget.*
import kotlin.math.roundToInt

internal enum class EditorGroup(@param:StringRes val labelRes: Int, val tags: String) {
    APPEARANCE(R.string.widget_group_appearance, "тема прозрачность акцент скругление углы радиус фон"),
    CORNERS(R.string.widget_group_corners, "скругление углы радиус прямоугольный строгий мягкий карточки граница тень"),
    ICONS(R.string.widget_group_icons, "иконки круглые размер положение монохром предмет"),
    TYPE(R.string.widget_group_type_simple, "шрифт текст масштаб размер кабинет дата время жирность строки"),
    GLOW(R.string.widget_glow_group, "свечение подсветка ореол неон текст таймер радиус интенсивность прозрачность цвет"),
    CONTENT(R.string.widget_group_layout, "компоновка шаблон адаптация площадь предмет следующий предыдущий кабинет урок дз домашние оценки кнопка порядок позиции расположение"),
    EXTRA(R.string.widget_group_extra, "дополнительные параметры время таймер индикаторы поведение"),
    TIME(R.string.widget_group_time, "отсчёт таймер секунды минуты шаблон"),
    PROGRESS(R.string.widget_group_progress, "полоса круг сегменты процент толщина"),
    COLORS(R.string.widget_group_colors, "палитра hex rgb кабинет прозрачность"),
    OPACITY(R.string.widget_group_opacity, "фон альфа текст иконка"),
    SIZE(R.string.widget_group_size, "отступ плотность масштаб геометрия строки"),
    RULES(R.string.widget_group_rules, "порог перемена таймер цвет минута"),
    STATES(R.string.widget_group_states, "перемена выходной день урок надпись статус"),
    BEHAVIOR(R.string.widget_group_behavior, "открыть нажать обновить кнопка действие"),
    THEME(R.string.widget_group_theme, "палитра стиль библиотека");

    val label: String get() = copyText(labelRes)

    fun matches(query: String): Boolean {
        val key = query.trim().lowercase(ru)
        return "$label $tags".lowercase(ru).contains(key) || when (this) {
            COLORS, OPACITY -> WidgetInk.entries.any { it.label.lowercase(ru).contains(key) }
            CONTENT -> WidgetField.entries.filterNot { it == WidgetField.ADD_GRADE }.any { it.label.lowercase(ru).contains(key) }
            TYPE -> WidgetText.entries.any { it.label.lowercase(ru).contains(key) }
            GLOW -> GlowTarget.entries.any { it.label.lowercase(ru).contains(key) } ||
                GlowPreset.entries.any { it.label.lowercase(ru).contains(key) }
            CORNERS -> CornerPreset.entries.any { it.label.lowercase(ru).contains(key) }
            else -> false
        }
    }
}

@Composable
internal fun WidgetEditorControls(
    group: EditorGroup,
    style: WidgetStyle,
    advanced: Boolean,
    library: WidgetLibrary,
    vm: SchoolViewModel,
    update: (WidgetStyle) -> Unit,
    openAdvanced: () -> Unit = {}
) {
    val kind = LocalSchoolConfig.current.sessionKind
    when (group) {
        EditorGroup.APPEARANCE -> {
            MenuChoice(copyText(R.string.widget_control_theme), WidgetPreset.entries, style.preset, { kind.widgetLabel(it.label) }) { update(style.theme(it)) }
            WidgetNumber(copyText(R.string.widget_control_bg_opacity), style.alpha(WidgetInk.BACKGROUND), 0..100) {
                update(style.copy(opacity = style.opacity + (WidgetInk.BACKGROUND to it)))
            }
            QuickOpacity { update(style.copy(opacity = style.opacity + (WidgetInk.BACKGROUND to it))) }
            CornerRadiusControl(style, update)
            if (advanced) {
                WidgetNumber(copyText(R.string.widget_control_overall_opacity), style.overallOpacity, 0..100) {
                    update(style.copy(overallOpacity = it))
                }
            }
            ColorControl(copyText(R.string.widget_control_accent), style.colors[WidgetInk.ACCENT]?.argb ?: WidgetInk.ACCENT.base, library, vm) {
                update(style.copy(colors = style.colors + (WidgetInk.ACCENT to WidgetColor(it)) + (WidgetInk.PROGRESS to WidgetColor(it))))
            }
            ContrastNote(style)
        }
        EditorGroup.CORNERS -> {
            CornerRadiusControl(style, update)
            val g = style.geometry
            WidgetNumber(copyText(R.string.widget_control_inner_radius), g.innerRadius, 0..24) {
                update(style.copy(geometry = g.copy(innerRadius = it)))
            }
            WidgetNumber(copyText(R.string.widget_control_radius), style.progress.radius, 0..14) {
                update(style.copy(progress = style.progress.copy(radius = it)))
            }
            if (advanced) {
                WidgetNumber(copyText(R.string.widget_control_border), g.border, 0..6) {
                    update(style.copy(geometry = g.copy(border = it)))
                }
                WidgetNumber(copyText(R.string.widget_control_shadow), g.shadow, 0..8) {
                    update(style.copy(geometry = g.copy(shadow = it)))
                }
            }
            Caption(copyText(R.string.widget_control_corner_hint))
        }
        EditorGroup.ICONS -> {
            SwitchLine(copyText(R.string.widget_control_show_icons), WidgetField.ICON in style.fields) {
                update(style.copy(fields = if (it) style.fields + WidgetField.ICON else style.fields - WidgetField.ICON))
            }
            WidgetNumber(copyText(R.string.widget_control_icon_size), style.icon.size, 10..42) {
                update(style.copy(icon = style.icon.copy(size = it)))
            }
            MenuChoice(copyText(R.string.widget_control_position), listOf(WidgetAlign.START, WidgetAlign.END), style.icon.align, { kind.widgetLabel(it.label) }) {
                update(style.copy(icon = style.icon.copy(align = it)))
            }
            SwitchLine(copyText(R.string.widget_control_mono_icons), style.icon.mono) {
                update(style.copy(icon = style.icon.copy(mono = it)))
            }
            Caption(copyText(R.string.widget_control_icons_circle_hint))
        }
        EditorGroup.TYPE -> {
            MenuChoice(copyText(R.string.widget_control_font), WidgetFont.entries, style.font, { kind.widgetLabel(it.label) }) {
                update(style.withFont(it))
            }
            WidgetNumber(copyText(R.string.widget_control_text_scale), style.scale, 65..130) {
                update(style.copy(scale = it))
            }
            SwitchLine(copyText(R.string.widget_adapt_text), style.adaptation.text) {
                update(style.copy(adaptation = style.adaptation.copy(text = it)))
            }
            if (advanced) {
                FlowDivider()
                var role by rememberSaveable { mutableStateOf(WidgetText.SUBJECT) }
                val text = style.text(role)
                fun set(value: TextStyle) = update(style.copy(typography = style.typography + (role to value)))
                MenuChoice(copyText(R.string.widget_control_text), WidgetText.entries, role, { kind.widgetLabel(it.label) }) { role = it }
                WidgetNumber(copyText(R.string.widget_control_size_sp), text.size, 9..36) { set(text.copy(size = it)) }
                MenuChoice(copyText(R.string.widget_control_font), WidgetFont.entries, style.font, { kind.widgetLabel(it.label) }) { update(style.withFont(it)) }
                MenuChoice(copyText(R.string.widget_control_weight), WidgetWeight.entries, text.weight, { kind.widgetLabel(it.label) }) { set(text.copy(weight = it)) }
                MenuChoice(copyText(R.string.widget_control_align), WidgetAlign.entries, text.align, { kind.widgetLabel(it.label) }) { set(text.copy(align = it)) }
                WidgetNumber(copyText(R.string.widget_control_max_lines), text.lines, 1..4) { set(text.copy(lines = it)) }
                WidgetNumber(copyText(R.string.widget_control_opacity_pct), text.opacity, 0..100) { set(text.copy(opacity = it)) }
                SwitchLine(copyText(R.string.widget_control_uppercase), text.upper) { set(text.copy(upper = it)) }
                ColorControl(copyText(R.string.widget_control_text_color), text.color ?: WidgetInk.PRIMARY.base, library, vm) { set(text.copy(color = it)) }
                if (text.color != null) TextButton({ set(text.copy(color = null)) }) { Text(copyText(R.string.widget_control_palette_color)) }
            }
        }
        EditorGroup.GLOW -> {
            val glow = style.glow
            val activePreset = GlowPreset.match(glow)
            val showManualControls = activePreset == GlowPreset.CUSTOM || (advanced && glow.enabled)
            val activeTargets = glow.effectiveTargets()
            fun set(next: WidgetGlow) = update(style.copy(glow = next))
            SwitchLine(copyText(R.string.widget_glow_enable), glow.enabled) { enabled ->
                if (!enabled) set(glow.copy(enabled = false, customMode = false))
                else if (glow.radius <= 0 || glow.intensity <= 0 || glow.opacity <= 0) set(glow.preset(GlowPreset.SOFT))
                else set(glow.copy(enabled = true))
            }
            Caption(copyText(R.string.widget_glow_presets_label))
            UnifiedSlidingSegmentedControl(GlowPreset.entries, activePreset, { set(glow.preset(it)) },
                minSegmentWidth = 86.dp) { preset, _ -> SegmentLabel(preset.label) }
            MenuChoice(copyText(R.string.widget_glow_preset), GlowPreset.entries, activePreset, { kind.widgetLabel(it.label) }) {
                set(glow.preset(it))
            }
            if (glow.enabled && !showManualControls) {
                Caption(copyText(R.string.widget_glow_active_summary, activeTargets.size, GlowTarget.entries.size))
                Caption(copyText(R.string.widget_glow_simple_hint))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ set(glow.preset(GlowPreset.CUSTOM)) }) { Text(GlowPreset.CUSTOM.label) }
                    TextButton(openAdvanced) { Text(copyText(R.string.widget_extra_open_advanced)) }
                }
            }
            WidgetDisclosure(showManualControls, reveal = activePreset == GlowPreset.CUSTOM) {
                Section(copyText(R.string.widget_glow_manual_section))
                Caption(copyText(R.string.widget_glow_color_source))
                UnifiedSlidingSegmentedControl(GlowColorSource.entries, glow.colorSource,
                    { set(glow.withColorSource(it)) }, minSegmentWidth = 96.dp) { source, _ -> SegmentLabel(source.label) }
                MenuChoice(copyText(R.string.widget_glow_color_source), GlowColorSource.entries, glow.colorSource, { kind.widgetLabel(it.label) }) {
                    set(glow.withColorSource(it))
                }
                ColorControl(copyText(R.string.widget_glow_color), glow.color, library, vm) {
                    set(glow.withCustomColor(it))
                }
                WidgetNumber(copyText(R.string.widget_glow_strength), glow.intensity, 0..100) {
                    set(glow.withCustomMetrics(newIntensity = it))
                }
                WidgetNumber(copyText(R.string.widget_glow_radius), glow.radius, 0..12) {
                    set(glow.withCustomMetrics(newRadius = it))
                }
                WidgetNumber(copyText(R.string.widget_glow_alpha), glow.opacity, 0..100) {
                    set(glow.withCustomMetrics(newOpacity = it))
                }
                FlowDivider()
                Section(copyText(R.string.widget_glow_targets))
                Caption(copyText(R.string.widget_glow_active_summary, activeTargets.size, GlowTarget.entries.size))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ set(glow.applyToAll()) }) { Text(copyText(R.string.widget_glow_apply_all)) }
                    TextButton({ set(glow.clearTargets()) }) { Text(copyText(R.string.widget_glow_clear_all)) }
                }
                GlowTarget.entries.forEach { target ->
                    SwitchLine(kind.widgetLabel(target.label), target in activeTargets) {
                        set(glow.withTarget(target, it))
                    }
                }
                Caption(copyText(R.string.widget_glow_live_note))
            }
        }
        EditorGroup.CONTENT -> {
            val fit = style.adaptation
            MenuChoice(copyText(R.string.widget_adapt_layout), WidgetLayoutMode.entries, fit.layout, { kind.widgetLabel(it.label) }) { layout ->
                val updated = when {
                    layout == WidgetLayoutMode.AGENDA && WidgetField.TABLE !in style.fields -> style.template(WidgetTemplate.TABLE)
                    layout == WidgetLayoutMode.PANEL && WidgetField.TABLE in style.fields -> style.template(WidgetTemplate.DUO)
                    else -> style
                }
                update(updated.copy(adaptation = fit.copy(layout = layout)))
            }
            val activeTemplate = remember(style.order, style.fields) {
                WidgetTemplate.entries.firstOrNull { candidate ->
                    candidate != WidgetTemplate.CUSTOM &&
                        (candidate.order + WidgetBlock.entries).distinct() == style.order &&
                        candidate.fields == style.fields
                } ?: WidgetTemplate.CUSTOM
            }
            MenuChoice(copyText(R.string.widget_control_template), WidgetTemplate.entries, activeTemplate, { kind.widgetLabel(it.label) }) { update(style.template(it)) }
            SwitchLine(copyText(R.string.widget_adapt_fill), fit.fillSpace, { enabled ->
                update(style.copy(adaptation = fit.copy(fillSpace = enabled)))
            }, copyText(R.string.widget_adapt_fill_hint))
            SwitchLine(copyText(R.string.widget_adapt_progress), fit.progress) { update(style.copy(adaptation = fit.copy(progress = it))) }
            if (advanced) {
                Section(copyText(R.string.widget_control_element_positions))
                var element by rememberSaveable { mutableStateOf(WidgetElement.TIMER) }
                MenuChoice(copyText(R.string.widget_control_element), WidgetElement.entries.filterNot { it == WidgetElement.ADD_GRADE }, element, { kind.widgetLabel(it.label) }) { element = it }
                MenuChoice(copyText(R.string.widget_control_position), WidgetPosition.entries, style.position(element), { kind.widgetLabel(it.label) }) { position ->
                    update(style.place(element, position))
                }
                if (style.positions.isNotEmpty()) {
                    Caption(style.positions.entries.joinToString(" · ") { (item, position) -> "${item.label} — ${position.label.lowercase(ru)}" })
                }
            }
            val subset = if (advanced) WidgetField.entries.filterNot { it == WidgetField.ADD_GRADE } else listOf(WidgetField.SUBJECT, WidgetField.ICON,
                WidgetField.ROOM, WidgetField.NEXT, WidgetField.TIMER, WidgetField.TIMER_CAPTION,
                WidgetField.PROGRESS, WidgetField.DATE, WidgetField.STATUS)
            subset.forEach { field ->
                SwitchLine(kind.widgetLabel(field.label), field in style.fields) {
                    update(style.copy(fields = if (it) style.fields + field else style.fields - field))
                }
            }
            if (advanced) {
                Section(copyText(R.string.widget_control_block_order))
                val ordered = (style.order + WidgetBlock.entries).distinct()
                ordered.forEachIndexed { index, block ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(kind.widgetLabel(block.label), Modifier.weight(1f))
                        if (index > 0) TextButton({ update(style.copy(order = ordered.swap(index, index - 1))) }) {
                            Text(copyText(R.string.widget_control_move_up))
                        }
                        if (index < ordered.lastIndex) TextButton({ update(style.copy(order = ordered.swap(index, index + 1))) }) {
                            Text(copyText(R.string.widget_control_move_down))
                        }
                    }
                }
            }
        }
        EditorGroup.EXTRA -> {
            TimeControls(style, advanced = false, update = update)
            FlowDivider()
            ProgressControls(style, advanced = false, update = update)
            FlowDivider()
            BehaviorControls(style, update = update)
            TextButton(openAdvanced) { Text(copyText(R.string.widget_extra_open_advanced)) }
        }
        EditorGroup.COLORS -> {
            var role by rememberSaveable { mutableStateOf(WidgetInk.BACKGROUND) }
            MenuChoice(copyText(R.string.widget_control_element), WidgetInk.entries, role, { kind.widgetLabel(it.label) }) { role = it }
            val color = style.colors[role] ?: WidgetColor(role.base, ColorSource.THEME)
            MenuChoice(copyText(R.string.widget_control_source), ColorSource.entries, color.source, { kind.widgetLabel(it.label) }) {
                update(style.copy(colors = style.colors + (role to color.copy(source = it))))
            }
            if (style.alpha(role) == 0) {
                Caption(copyText(R.string.widget_control_transparent_hint))
                TextButton({ update(style.copy(opacity = style.opacity + (role to 85))) }) {
                    Text(copyText(R.string.widget_control_make_visible))
                }
            }
            ColorControl(kind.widgetLabel(role.label), color.argb, library, vm) {
                update(style.copy(colors = style.colors + (role to WidgetColor(it, color.source))))
            }
            ContrastNote(style)
        }
        EditorGroup.OPACITY -> {
            WidgetNumber(copyText(R.string.widget_control_overall_opacity), style.overallOpacity, 0..100) {
                update(style.copy(overallOpacity = it))
            }
            var role by rememberSaveable { mutableStateOf(WidgetInk.BACKGROUND) }
            MenuChoice(copyText(R.string.widget_control_element), WidgetInk.entries, role, { kind.widgetLabel(it.label) }) { role = it }
            WidgetNumber(copyText(R.string.widget_control_percent_value, kind.widgetLabel(role.label)), style.alpha(role), 0..100) {
                update(style.copy(opacity = style.opacity + (role to it)))
            }
            QuickOpacity { update(style.copy(opacity = style.opacity + (role to it))) }
            TextButton({ update(style.copy(opacity = style.opacity + listOf(WidgetInk.BACKGROUND, WidgetInk.CARD,
                WidgetInk.CURRENT_CARD, WidgetInk.NEXT_CARD, WidgetInk.TIMER_CARD, WidgetInk.SHADOW).associateWith { 0 })) }) {
                Text(copyText(R.string.widget_control_transparent_surface))
            }
        }
        EditorGroup.SIZE -> {
            Caption(copyText(R.string.widget_control_size_hint))
            WidgetGeometryControls(style, update)
        }
        EditorGroup.TIME -> TimeControls(style, advanced, update)
        EditorGroup.PROGRESS -> ProgressControls(style, advanced, update)
        EditorGroup.RULES -> DynamicControls(style, library, vm, update)
        EditorGroup.STATES -> {
            var selected by rememberSaveable { mutableStateOf(WidgetState.LESSON) }
            val state = style.states[selected] ?: StateStyle()
            fun set(value: StateStyle) = update(style.copy(states = style.states + (selected to value)))
            MenuChoice(copyText(R.string.widget_control_state_label), WidgetState.entries, selected, { kind.widgetLabel(it.label) }) { selected = it }
            Field(copyText(R.string.widget_control_state_title), state.title, { set(state.copy(title = it.take(72))) })
            ColorControl(copyText(R.string.widget_control_state_color), state.color ?: WidgetInk.ACCENT.base, library, vm) { set(state.copy(color = it)) }
            if (state.color != null) TextButton({ set(state.copy(color = null)) }) { Text(copyText(R.string.widget_control_color_from_theme)) }
            Caption(copyText(R.string.widget_control_hide_in_state))
            WidgetField.entries.filterNot { it == WidgetField.ADD_GRADE }.forEach { field ->
                SwitchLine(kind.widgetLabel(field.label), field in state.hidden) {
                    set(state.copy(hidden = if (it) state.hidden + field else state.hidden - field))
                }
            }
        }
        EditorGroup.BEHAVIOR -> BehaviorControls(style, update)
        EditorGroup.THEME -> {
            MenuChoice(copyText(R.string.widget_control_preset_theme), WidgetPreset.entries, style.preset, { kind.widgetLabel(it.label) }) { update(style.theme(it)) }
            if (library.themes.isNotEmpty()) {
                MenuChoice(copyText(R.string.widget_control_user_theme), library.themes, null, { it.name }) { update(it.style) }
            }
        }
    }
}

@Composable
internal fun CornerRadiusControl(style: WidgetStyle, update: (WidgetStyle) -> Unit) {
    val g = style.geometry
    fun setRadius(value: Int) = update(style.copy(geometry = g.copy(radius = value.coerceIn(0, 48))))
    MenuChoice(
        copyText(R.string.widget_control_corner_radius),
        CornerPreset.selectable,
        CornerPreset.forRadius(g.radius).takeIf { it != CornerPreset.CUSTOM },
        { it.label }
    ) { setRadius(it.radius) }
    UnifiedSlidingSegmentedControl(
        CornerPreset.selectable, CornerPreset.forRadius(g.radius), { setRadius(it.radius) }, minSegmentWidth = 54.dp
    ) { preset, _ -> SegmentLabel("${preset.radius} dp") }
    WidgetNumber(copyText(R.string.widget_control_corner_radius_dp), g.radius, 0..48) { setRadius(it) }
}

@Composable
internal fun TimeControls(style: WidgetStyle, advanced: Boolean, update: (WidgetStyle) -> Unit) {
    val kind = LocalSchoolConfig.current.sessionKind
    val timer = style.timer
    fun set(value: WidgetTimer) = update(style.copy(timer = value))
    val formats = if (advanced) TimerFormat.entries else listOf(
        TimerFormat.DIGITAL, TimerFormat.MINUTES, TimerFormat.TO_CLOCK, TimerFormat.BOTH, timer.format
    ).distinct()
    MenuChoice(copyText(R.string.widget_control_format), formats, timer.format, { kind.widgetLabel(it.label) }) { set(timer.copy(format = it)) }
    SwitchLine(copyText(R.string.widget_timer_live), timer.live) { set(timer.copy(live = it)) }
    if (timer.live) {
        if (timer.liveSupported()) {
            Caption(copyText(R.string.widget_timer_live_hint))
            SwitchLine(copyText(R.string.widget_timer_opt_live_label), timer.liveLabel) {
                set(timer.copy(liveLabel = it))
            }
            WidgetTimerAccess()
        } else {
            Caption(copyText(R.string.widget_timer_live_unsupported))
        }
    }
    if (advanced) {
        listOf(
            Triple(R.string.widget_timer_opt_seconds, timer.seconds, { x: Boolean -> timer.copy(seconds = x) }),
            Triple(R.string.widget_timer_opt_units, timer.units, { x: Boolean -> timer.copy(units = x) }),
            Triple(R.string.widget_timer_opt_zeros, timer.zeros, { x: Boolean -> timer.copy(zeros = x) }),
            Triple(R.string.widget_timer_opt_short, timer.short, { x: Boolean -> timer.copy(short = x) }),
            Triple(R.string.widget_timer_opt_start, timer.showStart, { x: Boolean -> timer.copy(showStart = x) }),
            Triple(R.string.widget_timer_opt_end, timer.showEnd, { x: Boolean -> timer.copy(showEnd = x) }),
            Triple(R.string.widget_timer_opt_duration, timer.showDuration, { x: Boolean -> timer.copy(showDuration = x) }),
            Triple(R.string.widget_timer_opt_elapsed, timer.elapsed, { x: Boolean -> timer.copy(elapsed = x) }),
            Triple(R.string.widget_timer_opt_remaining, timer.remaining, { x: Boolean -> timer.copy(remaining = x) })
        ).forEach { (labelRes, checked, change) -> SwitchLine(copyText(labelRes), checked) { set(change(it)) } }
        WidgetDisclosure(timer.format == TimerFormat.CUSTOM) {
            Field(copyText(R.string.widget_control_pattern), timer.pattern, { set(timer.copy(pattern = it.take(160))) }, single = false)
            Caption("{remaining_minutes}  {remaining_seconds}  {remaining_time}  {elapsed_time}  {start_time}  {end_time}  {duration}  {progress}  {subject}  {room}")
            val sampleMath = copyText(R.string.widget_preview_sample_math)
            val example = remember(timer, sampleMath) {
                WidgetTiming(419, 2280, "08:00", "08:45", 2700, 84, sampleMath, "305").format(timer)
            }
            Caption(copyText(R.string.widget_timer_example, example.ifBlank { "—" }))
        }
    }
}

@Composable
internal fun ProgressControls(style: WidgetStyle, advanced: Boolean, update: (WidgetStyle) -> Unit) {
    val progress = style.progress
    fun set(value: WidgetProgress) = update(style.copy(progress = value))
    MenuChoice(copyText(R.string.widget_control_progress_mode), ProgressMode.entries, progress.mode, { it.label }) { set(progress.copy(mode = it)) }
    if (advanced) {
        WidgetNumber(copyText(R.string.widget_control_progress_thickness), progress.height, 1..20) { set(progress.copy(height = it)) }
        WidgetNumber(copyText(R.string.widget_control_progress_width), progress.width, 20..100) { set(progress.copy(width = it)) }
        MenuChoice(copyText(R.string.widget_control_position), WidgetAlign.entries, progress.align, { it.label }) { set(progress.copy(align = it)) }
        WidgetDisclosure(progress.mode == ProgressMode.SEGMENTS) {
            WidgetNumber(copyText(R.string.widget_control_segments), progress.segments, 2..16) { set(progress.copy(segments = it)) }
            WidgetNumber(copyText(R.string.widget_control_segment_spacing), progress.spacing, 0..8) { set(progress.copy(spacing = it)) }
        }
        SwitchLine(copyText(R.string.widget_progress_reverse), progress.reverse) { set(progress.copy(reverse = it)) }
        SwitchLine(copyText(R.string.widget_progress_decreasing), progress.decreasing) { set(progress.copy(decreasing = it)) }
        SwitchLine(copyText(R.string.widget_progress_percent), progress.percent) { set(progress.copy(percent = it)) }
        SwitchLine(copyText(R.string.widget_timer_opt_elapsed), progress.elapsed) { set(progress.copy(elapsed = it)) }
        SwitchLine(copyText(R.string.widget_timer_opt_remaining), progress.remaining) { set(progress.copy(remaining = it)) }
    }
}

@Composable
internal fun BehaviorControls(style: WidgetStyle, update: (WidgetStyle) -> Unit) {
    val kind = LocalSchoolConfig.current.sessionKind
    val behavior = style.behavior
    fun set(value: WidgetBehavior) = update(style.copy(behavior = value))
    MenuChoice(copyText(R.string.widget_control_tap_widget), WidgetAction.entries, behavior.tap, { kind.widgetLabel(it.label) }) { set(behavior.copy(tap = it)) }
    MenuChoice(copyText(R.string.widget_control_tap_subject), WidgetAction.entries, behavior.subjectTap, { kind.widgetLabel(it.label) }) { set(behavior.copy(subjectTap = it)) }
    WidgetNumber(copyText(R.string.widget_control_refresh_minutes), behavior.refreshMinutes, 1..15) { set(behavior.copy(refreshMinutes = it)) }
    Caption(copyText(R.string.widget_control_refresh_hint))
}

private fun <T> List<T>.swap(a: Int, b: Int) = toMutableList().apply { set(a, get(b).also { set(b, get(a)) }) }

@Composable
private fun WidgetGeometryControls(style: WidgetStyle, update: (WidgetStyle) -> Unit) {
    val g = style.geometry
    fun set(next: WidgetGeometry) = update(style.copy(geometry = next))
    val density = listOf(
        copyText(R.string.widget_density_ultra),
        copyText(R.string.widget_density_compact),
        copyText(R.string.widget_density_standard),
        copyText(R.string.widget_density_spacious),
        copyText(R.string.widget_density_custom)
    )
    val current = when (Triple(g.horizontal, g.vertical, style.scale)) {
        Triple(3, 2, 73) -> density[0]
        Triple(6, 4, 87) -> density[1]
        Triple(10, 7, 100) -> density[2]
        Triple(15, 11, 112) -> density[3]
        else -> density.last()
    }
    MenuChoice(copyText(R.string.widget_control_density), density, current, { it }) {
        val params = when (it) {
            density[0] -> Triple(3, 2, 73)
            density[1] -> Triple(6, 4, 87)
            density[2] -> Triple(10, 7, 100)
            density[3] -> Triple(15, 11, 112)
            else -> null
        }
        if (params != null) update(style.copy(scale = params.third,
            geometry = g.copy(horizontal = params.first, vertical = params.second, gap = params.second / 2)))
    }
    WidgetNumber(copyText(R.string.widget_control_divider), g.divider, 0..4) { set(g.copy(divider = it)) }
    WidgetNumber(copyText(R.string.widget_control_padding_h), g.horizontal, 0..22) { set(g.copy(horizontal = it)) }
    WidgetNumber(copyText(R.string.widget_control_padding_v), g.vertical, 0..22) { set(g.copy(vertical = it)) }
    WidgetNumber(copyText(R.string.widget_control_padding_inner), g.inner, 0..10) { set(g.copy(inner = it)) }
    WidgetNumber(copyText(R.string.widget_control_gap), g.gap, 0..12) { set(g.copy(gap = it)) }
    WidgetNumber(copyText(R.string.widget_control_rows), style.rows, 1..24) { update(style.copy(rows = it)) }
}

@Composable
private fun DynamicControls(style: WidgetStyle, library: WidgetLibrary, vm: SchoolViewModel, update: (WidgetStyle) -> Unit) {
    val kind = LocalSchoolConfig.current.sessionKind
    val rules = style.dynamic
    fun set(value: WidgetRules) = update(style.copy(dynamic = value))
    var phase by rememberSaveable { mutableStateOf(Phase.LESSON) }
    val rows = rules.forPhase(phase)
    val applies = listOf(WidgetInk.TIMER, WidgetInk.PROGRESS, WidgetInk.SUBJECT, WidgetInk.ICON, WidgetInk.BORDER,
        WidgetInk.BACKGROUND, WidgetInk.ACCENT, WidgetInk.TIMER_CARD)
    val names = mapOf(
        Phase.LESSON to sessionText(R.string.copy_urok_2),
        Phase.BREAK to copyText(R.string.copy_peremena),
        Phase.BEFORE to copyText(R.string.widget_phase_before)
    )
    SwitchLine(copyText(R.string.widget_rules_enable), rules.enabled) { set(rules.copy(enabled = it)) }
    MenuChoice(copyText(R.string.widget_rules_for), WidgetRules.editable.toList(), phase, { names.getValue(it) }) { phase = it }
    applies.forEach { ink ->
        SwitchLine(kind.widgetLabel(ink.label), ink in rules.targets) {
            set(rules.copy(targets = if (it) rules.targets + ink else rules.targets - ink))
        }
    }
    fun setRows(next: List<ColorThreshold>) = set(rules.copy(rules = rules.rules + (phase to next)))
    Caption(copyText(R.string.widget_rules_hint))
    rows.forEachIndexed { index, item ->
        key(index) {
            FlowGroup {
                WidgetNumber(copyText(R.string.widget_rules_minutes_lte), item.minutes, 1..1440, invalid = { value ->
                    rows.withIndex().any { it.index != index && it.value.minutes == value }
                }) { value ->
                    setRows(rows.toMutableList().apply { set(index, item.copy(minutes = value)) })
                }
                ColorControl(copyText(R.string.widget_rules_color), item.color, library, vm) { color ->
                    setRows(rows.toMutableList().apply { set(index, item.copy(color = color)) })
                }
                Row {
                    if (index > 0) TextButton({ setRows(rows.swap(index, index - 1)) }) { Text(copyText(R.string.widget_control_move_up)) }
                    if (index < rows.lastIndex) TextButton({ setRows(rows.swap(index, index + 1)) }) { Text(copyText(R.string.widget_control_move_down)) }
                    TextButton({ setRows(rows.filterIndexed { i, _ -> i != index }) }) { Text(copyText(R.string.copy_udalit)) }
                }
            }
        }
    }
    TextButton(enabled = rows.size < 12, onClick = {
        val value = (1..1440).first { time -> rows.none { it.minutes == time } }
        setRows(rows + ColorThreshold(value, WidgetInk.ACCENT.base))
    }) { Text(copyText(R.string.widget_rules_add)) }
}

@Composable
internal fun WidgetNumber(label: String, value: Int, range: IntRange, invalid: (Int) -> Boolean = { false }, set: (Int) -> Unit) {
    val haptics = LocalHaptics.current
    var draft by rememberSaveable(value) { mutableStateOf(value.toString()) }
    val number = draft.toIntOrNull()
    val error = draft.isNotEmpty() && (number == null || number !in range || invalid(number))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Caption(label)
            Slider(
                value = value.coerceIn(range).toFloat(),
                onValueChange = { input ->
                    val next = input.roundToInt()
                    if (next != value && !invalid(next)) {
                        haptics.sliderStep()
                        set(next)
                    }
                },
                valueRange = range.first.toFloat()..range.last.toFloat()
            )
        }
        Field(copyText(R.string.widget_number_exact), draft, { input ->
            draft = input.filter(Char::isDigit).take(4)
            draft.toIntOrNull()?.takeIf { it in range && !invalid(it) }?.let(set)
        }, modifier = Modifier.width(87.dp).semanticsLabel(copyText(R.string.widget_number_exact_a11y, label)), keyboard = KeyboardType.Number, error = error)
    }
}

@Composable
internal fun <T> MenuChoice(label: String, values: List<T>, selected: T?, title: (T) -> String, choose: (T) -> Unit) {
    SelectField(label, values, selected, { title(it) }, choose)
}

@Composable
internal fun QuickOpacity(set: (Int) -> Unit) {
    val haptics = LocalHaptics.current
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        listOf(0, 10, 25, 40, 50, 75, 90, 100).forEach { value ->
            TextButton({ haptics.select(); set(value) }) { Text("$value%") }
        }
    }
}

@Composable
internal fun ThemeStrip(
    snapshot: WidgetSnapshot, current: WidgetStyle, sharedRenderer: StyledWidgetRenderer? = null, open: (WidgetPreset) -> Unit
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(WidgetPreset.entries, key = { it.name }) { preset ->
            Column(Modifier.width(136.dp).clickable { open(preset) }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                WidgetCardPreview(snapshot, current.theme(preset), WidgetPreviewSize("3×2", 165, 92), PreviewBackdrop.DARK,
                    PreviewNight.SYSTEM, null, maximum = 65.dp, sharedRenderer = sharedRenderer)
                Caption(preset.label)
            }
        }
    }
}

@Composable
internal fun ColorControl(label: String, value: Int, library: WidgetLibrary, vm: SchoolViewModel, change: (Int) -> Unit) {
    val haptics = LocalHaptics.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable { haptics.widgetInteract(); expanded = !expanded }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(24.dp).clip(CircleShape).background(Color(value)))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Caption(if (expanded) "Скрыть" else "Изменить")
    }
    WidgetDisclosure(expanded, reveal = expanded) {
        val actualHsv = FloatArray(3).also { android.graphics.Color.colorToHSV(value, it) }
        var hue by rememberSaveable { mutableFloatStateOf(actualHsv[0]) }
        var saturation by rememberSaveable { mutableFloatStateOf(actualHsv[1]) }
        LaunchedEffect(value) {
            if (actualHsv[1] > 0) hue = actualHsv[0]
            if (actualHsv[2] > 0) saturation = actualHsv[1]
        }
        val hsv = floatArrayOf(if (actualHsv[1] > 0) actualHsv[0] else hue,
            if (actualHsv[2] > 0) actualHsv[1] else saturation, actualHsv[2])
        val alpha = android.graphics.Color.alpha(value)
        var hexDraft by rememberSaveable(value) { mutableStateOf(hex(value)) }
        var rgbDraft by rememberSaveable(value) { mutableStateOf("${android.graphics.Color.red(value)}, ${android.graphics.Color.green(value)}, ${android.graphics.Color.blue(value)}") }
        fun hsvAt(index: Int, number: Float) = change(android.graphics.Color.HSVToColor(alpha, hsv.copyOf().apply { set(index, number) }))
        Caption(copyText(R.string.widget_color_hue))
        Slider(hsv[0].coerceIn(0f, 359f), { hue = it; hsvAt(0, it) }, valueRange = 0f..359f)
        Caption(copyText(R.string.widget_color_saturation))
        Slider(hsv[1], { saturation = it; hsvAt(1, it) })
        Caption(copyText(R.string.widget_color_brightness))
        Slider(hsv[2], { hsvAt(2, it) })
        WidgetNumber(copyText(R.string.widget_color_alpha), (alpha / 255f * 100).roundToInt(), 0..100) {
            change((value and 0x00FFFFFF) or (((it / 100f * 255).roundToInt()) shl 24))
        }
        Field(copyText(R.string.widget_color_hex), hexDraft, { input ->
            hexDraft = input.take(9)
            val raw = hexDraft.removePrefix("#")
            if (raw.length in setOf(6, 8)) raw.toLongOrNull(16)?.let {
                change(if (raw.length == 6) (value and 0xFF000000.toInt()) or it.toInt() else it.toInt())
            }
        })
        Field(copyText(R.string.widget_color_rgb), rgbDraft, { input ->
            rgbDraft = input.take(20)
            val parts = rgbDraft.split(',').map { it.trim().toIntOrNull() }
            if (parts.size == 3) {
                val r = parts[0]
                val g = parts[1]
                val b = parts[2]
                if (r != null && g != null && b != null && r in 0..255 && g in 0..255 && b in 0..255) {
                    change(android.graphics.Color.argb(alpha, r, g, b))
                }
            }
        })
        val usually = listOf(0xFF000000.toInt(), 0xFFF5F5F5.toInt(), 0xFF0A84FF.toInt(), 0xFF30D158.toInt(),
            0xFF51B8B8.toInt(), 0xFF76DCC3.toInt(), 0xFFFF7B75.toInt(), 0xFFFFA260.toInt(), 0xFFCCACFF.toInt())
        Caption(copyText(R.string.widget_color_palette))
        Swatches(usually) { change(it) }
        if (library.recent.isNotEmpty()) {
            Caption(copyText(R.string.widget_color_recent))
            Swatches(library.recent) { change(it) }
        }
        if (library.favorites.isNotEmpty()) {
            Caption(copyText(R.string.widget_color_favorites))
            Swatches(library.favorites) { change(it) }
        }
        Row {
            TextButton({ vm.changeWidgets { it.withColor(value) } }) { Text(copyText(R.string.widget_color_to_recent)) }
            TextButton({
                vm.changeWidgets { book ->
                    book.withColor(value).copy(favorites = if (value in book.favorites) book.favorites - value
                    else (listOf(value) + book.favorites).take(24))
                }
            }) { Text(copyText(if (value in library.favorites) R.string.widget_color_favorite_remove else R.string.widget_color_favorite_add)) }
        }
    }
}

private fun hex(value: Int) = String.format(java.util.Locale.ROOT, "#%08X", value)

@Composable
internal fun Swatches(colors: List<Int>, pick: (Int) -> Unit) {
    val haptics = LocalHaptics.current
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        colors.forEach { color ->
            Box(Modifier.size(44.dp).clip(CircleShape).background(Color(color)).clickable { haptics.select(); pick(color) }.semanticsLabel(hex(color)))
        }
    }
}

@Composable
internal fun WidgetTimerAccess() {
    if (Build.VERSION.SDK_INT < 31) return
    val context = LocalContext.current
    var exact by remember(context) { mutableStateOf(ReminderSystem.canScheduleExact(context)) }
    LifecycleResumeEffect(context) {
        exact = ReminderSystem.canScheduleExact(context)
        onPauseOrDispose { }
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        exact = ReminderSystem.canScheduleExact(context)
    }
    if (!exact) {
        Caption(copyText(R.string.widget_timer_exact_hint))
        TextButton({
            val uri = Uri.fromParts("package", context.packageName, null)
            try {
                settings.launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, uri))
            } catch (_: android.content.ActivityNotFoundException) {
                settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
            }
        }) { Text(copyText(R.string.widget_timer_exact_open)) }
    }
}

@Composable
internal fun ContrastNote(style: WidgetStyle) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val p = WidgetPalette(context, style, WidgetState.LESSON)
    fun composite(fg: Int, bg: Int) = androidx.core.graphics.ColorUtils.compositeColors(fg, bg)
    val card = p.value(WidgetInk.CURRENT_CARD)
    val background = composite(card, p.value(WidgetInk.BACKGROUND))
    val primary = p.value(WidgetInk.SUBJECT, style.text(WidgetText.SUBJECT).color, style.text(WidgetText.SUBJECT).opacity)
    val bases = if (android.graphics.Color.alpha(background) == 255) listOf(background)
    else listOf(composite(background, android.graphics.Color.BLACK), composite(background, android.graphics.Color.WHITE))
    if (bases.any { androidx.core.graphics.ColorUtils.calculateContrast(composite(primary, it), it) < 4.5 }) {
        Caption(copyText(R.string.widget_contrast_warning), color = LocalFlow.current.red)
    }
}
