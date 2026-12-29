package app.schoolflow.ui

import app.schoolflow.copyText
import app.schoolflow.data.SessionKind
import app.schoolflow.text
import app.schoolflow.R

import androidx.compose.ui.semantics.heading
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.schoolflow.data.GradeTypeEntity
import app.schoolflow.domain.Issue
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

val LocalSheetError = staticCompositionLocalOf<String?> { null }
val LocalClearSheetError = staticCompositionLocalOf<() -> Unit> { {} }

@Composable
fun FlowPage(
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    topPadding: Dp = FlowSpace.gutter,
    itemSpacing: Dp = FlowSpace.gutter,
    bottomPadding: Dp = FlowSpace.gutter,
    content: LazyListScope.() -> Unit
) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier.widthIn(max = 960.dp).fillMaxSize(), state = listState,
            contentPadding = PaddingValues(start = FlowSpace.gutter, end = FlowSpace.gutter, top = topPadding, bottom = bottomPadding),
            verticalArrangement = Arrangement.spacedBy(itemSpacing), content = content
        )
    }
}

@Composable
fun FlowTitle(title: String, subtitle: String? = null, back: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)) {
        if (back != null) ActionIcon(Glyph.BACK, copyText(R.string.copy_nazad), onClick = back)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
            Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge, color = LocalFlow.current.text)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = LocalFlow.current.secondary)
        }
        actions()
    }
}

@Composable
fun Section(label: String, details: String? = null, action: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(top = FlowSpace.tiny), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
            Text(label, style = MaterialTheme.typography.titleLarge, color = LocalFlow.current.text)
            if (details != null) Text(details, style = MaterialTheme.typography.bodySmall, color = LocalFlow.current.secondary)
        }
        action()
    }
}

@Composable
fun Panel(modifier: Modifier = Modifier, hero: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalFlow.current
    Column(
        modifier.fillMaxWidth().clip(FlowShape.card)
            .background(if (hero) c.raised else c.surface)
            .border(0.75.dp, c.line, FlowShape.card)
            .padding(FlowSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(FlowSpace.small), content = content
    )
}

@Composable
internal fun FlowGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(FlowSpace.small), content = content)
}

@Composable
internal fun FlowDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier, thickness = 0.5.dp, color = LocalFlow.current.line)
}

@Composable
fun ActionIcon(glyph: Glyph, label: String, primary: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(FlowSpace.touch)
            .pressScale(interactionSource, pressedScale = 0.88f, enabled = enabled)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button
            ) {
                haptics.trigger(
                    when (glyph) {
                        Glyph.TRASH -> HapticPattern.DELETE
                        Glyph.PLUS -> HapticPattern.ADD
                        else -> HapticPattern.TAP
                    }
                )
                onClick()
            }
            .semanticsLabel(label),
        contentAlignment = Alignment.Center
    ) {
        FlowIcon(
            glyph,
            when {
                !enabled -> c.tertiary
                primary -> c.accent
                else -> c.text
            }
        )
    }
}

@Composable
fun MainButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val interactionSource = remember { MutableInteractionSource() }
    Button(
        onClick = {
            haptics.tap()
            onClick()
        },
        interactionSource = interactionSource,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FlowSpace.touch)
            .pressScale(interactionSource, pressedScale = 0.97f, enabled = enabled),
        enabled = enabled, shape = FlowShape.control, elevation = null,
        colors = ButtonDefaults.buttonColors(
            containerColor = c.accent, contentColor = c.onAccent,
            disabledContainerColor = c.raised, disabledContentColor = c.secondary
        )
    ) { Text(label) }
}

@Composable
fun Empty(glyph: Glyph, title: String, body: String, action: String? = null, onClick: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(vertical = FlowSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
        FlowIcon(glyph, LocalFlow.current.secondary)
        Text(title, style = MaterialTheme.typography.titleLarge)
        Quiet(body)
        if (action != null) TextButton(onClick, contentPadding = PaddingValues(0.dp)) { Text(action) }
    }
}

@Composable
fun Quiet(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = LocalFlow.current.secondary)

@Composable
fun Caption(text: String, modifier: Modifier = Modifier, color: Color = LocalFlow.current.secondary) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = color)

@Composable
fun NumberText(text: String, size: Int, modifier: Modifier = Modifier, color: Color = LocalFlow.current.text) {
    Text(text, modifier, color = color, style = TextStyle(fontWeight = FontWeight.Normal, fontSize = size.sp,
        lineHeight = (size + 4).sp, letterSpacing = (-size / 40f).sp, fontFeatureSettings = "tnum"))
}

@Composable
fun Tag(label: String, color: Color = LocalFlow.current.secondary, dot: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
        if (dot) Box(Modifier.size(FlowSpace.tiny).background(color, CircleShape))
        Caption(label, color = color)
    }
}

@Composable
fun <T> Choices(options: List<T>, selected: T, label: @Composable (T) -> String, onPick: (T) -> Unit) {
    UnifiedSlidingSegmentedControl(options, selected, onPick, minSegmentWidth = 72.dp) { option, _ ->
        SegmentLabel(label(option))
    }
}

@Composable
internal fun flowTextFieldColors(): TextFieldColors {
    val c = LocalFlow.current
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = c.recessed,
        unfocusedContainerColor = c.recessed,
        errorContainerColor = c.recessed,
        focusedBorderColor = c.accent.copy(alpha = 0.85f),
        unfocusedBorderColor = c.fieldOutline,
        focusedTextColor = c.text,
        unfocusedTextColor = c.text,
        cursorColor = c.accent,
        focusedLabelColor = c.accent,
        unfocusedLabelColor = c.secondary
    )
}

@Composable
fun Field(label: String, value: String, onChange: (String) -> Unit, single: Boolean = true,
          keyboard: KeyboardType = KeyboardType.Text, modifier: Modifier = Modifier, error: Boolean = false,
          wrap: Boolean = false) {
    OutlinedTextField(value, { input -> onChange(if (wrap) input.replace('\n', ' ').replace('\r', ' ') else input) },
        modifier.fillMaxWidth(), label = { Text(label) }, shape = FlowShape.control,
        singleLine = single && !wrap, minLines = if (single) 1 else 2,
        maxLines = when { wrap -> 5; single -> 1; else -> Int.MAX_VALUE },
        isError = error, keyboardOptions = KeyboardOptions(keyboardType = keyboard,
            imeAction = if (wrap) ImeAction.Done else ImeAction.Default),
        colors = flowTextFieldColors()
    )
}

@Composable
fun <T> SelectField(label: String, options: List<T>, selected: T?, title: @Composable (T) -> String, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val shape = FlowShape.control
    val c = LocalFlow.current
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = FlowSpace.row).clip(shape).background(c.recessed)
                .border(0.75.dp, c.fieldOutline, shape)
                .clickable(enabled = options.isNotEmpty(), role = Role.Button) { open = true }.padding(horizontal = FlowSpace.compact, vertical = FlowSpace.small),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Caption(label)
                Text(if (selected == null) copyText(R.string.copy_vybrat) else title(selected))
            }
            FlowIcon(Glyph.NEXT, c.secondary)
        }
        DropdownMenu(open, { open = false }, modifier = Modifier.heightIn(max = 340.dp),
            shape = FlowShape.control, containerColor = c.raised,
            tonalElevation = 0.dp, shadowElevation = 0.dp) {
            options.forEach { option -> DropdownMenuItem(text = { Text(title(option)) }, onClick = { open = false; onPick(option) }) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DayField(label: String, day: LocalDate?, onPick: (LocalDate) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val shape = FlowShape.control
    val c = LocalFlow.current
    Row(Modifier.fillMaxWidth().heightIn(min = FlowSpace.row).clip(shape).background(c.recessed)
        .border(0.75.dp, c.fieldOutline, shape)
        .clickable(role = Role.Button) { open = true }.padding(horizontal = FlowSpace.compact, vertical = FlowSpace.small),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (day == null) Text(label) else {
                Caption(label)
                Text(dateLabel(day))
            }
        }
        FlowIcon(Glyph.CALENDAR, LocalFlow.current.secondary)
    }
    if (open) {
        val colors = DatePickerDefaults.colors(containerColor = LocalFlow.current.raised)
        val state = rememberDatePickerState(initialSelectedDateMillis = day?.atStartOfDay()?.toInstant(ZoneOffset.UTC)?.toEpochMilli(),
            yearRange = 1900..2200)
        DatePickerDialog(onDismissRequest = { open = false }, colors = colors, shape = FlowShape.card, tonalElevation = 0.dp,
            confirmButton = {
            TextButton(onClick = {
                state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                open = false
            }) { Text(copyText(R.string.copy_vybrat)) }
        }, dismissButton = { TextButton({ open = false }) { Text(copyText(R.string.copy_otmena)) } }) {
            DatePicker(state, colors = colors)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FlowSheet(title: String, close: () -> Unit, subtitle: String? = null,
              confirmDismiss: () -> Boolean = { true }, scrollContent: Boolean = true,
              content: @Composable ColumnScope.() -> Unit) {
    val colors = LocalFlow.current
    val shape = FlowShape.sheet
    val mayDismiss by rememberUpdatedState(confirmDismiss)
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || mayDismiss() })
    val scope = rememberCoroutineScope()
    val onClose by rememberUpdatedState(close)
    val clearError = LocalClearSheetError.current
    val closeLabel = copyText(R.string.close_sheet)
    val dismissSheet: () -> Unit = {
        scope.launch {
            sheet.hide()
            if (!sheet.isVisible) onClose()
        }
    }
    DisposableEffect(title) {
        clearError()
        onDispose { clearError() }
    }
    ModalBottomSheet(
        onDismissRequest = { if (!sheet.isVisible) onClose() }, sheetState = sheet, containerColor = colors.raised,
        contentColor = colors.text, tonalElevation = 0.dp, scrimColor = Color.Black.copy(alpha = if (colors.isLight) .32f else .65f),
        shape = shape, sheetMaxWidth = 640.dp, dragHandle = null,
        contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Top) }
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier.size(88.dp, FlowSpace.touch).clip(FlowShape.control)
                    .clickable(role = Role.Button, onClick = dismissSheet)
                    .semantics {
                        contentDescription = closeLabel
                        dismiss(closeLabel) { dismissSheet(); true }
                    },
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.size(32.dp, FlowSpace.tiny).background(colors.tertiary, CircleShape))
            }
            Column(
                Modifier.fillMaxWidth().then(if (scrollContent) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                    .padding(start = FlowSpace.gutter, end = FlowSpace.gutter, bottom = FlowSpace.section),
                verticalArrangement = Arrangement.spacedBy(FlowSpace.compact)
            ) {
                Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
                if (subtitle != null) Quiet(subtitle)
                LocalSheetError.current?.let { Text(it, color = colors.red, style = MaterialTheme.typography.bodyMedium) }
                content()
            }
        }
    }
}

@Composable
fun Confirm(title: String, text: String, positive: String, dismiss: () -> Unit, onConfirm: () -> Unit) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    AlertDialog(
        onDismissRequest = dismiss, title = { Text(title) }, text = { Text(text) },
        shape = FlowShape.card, containerColor = c.raised, tonalElevation = 0.dp,
        titleContentColor = c.text, textContentColor = c.secondary,
        confirmButton = {
            TextButton({
                haptics.delete()
                onConfirm()
            }) { Text(positive) }
        },
        dismissButton = {
            TextButton({
                haptics.tap()
                dismiss()
            }) { Text(copyText(R.string.copy_otmena)) }
        }
    )
}

@Composable
fun Progress(progress: Float, color: Color = LocalFlow.current.accent, modifier: Modifier = Modifier) {
    val c = LocalFlow.current
    Box(modifier.fillMaxWidth().height(2.dp).clip(CircleShape).background(c.line)) {
        Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).fillMaxHeight().background(color, CircleShape))
    }
}

@Composable
fun Sparkline(samples: List<Double>, modifier: Modifier = Modifier, height: Int = 52) {
    if (samples.size < 2) return
    val colors = LocalFlow.current
    val animate = LocalSchoolConfig.current.animations
    val graph = remember { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(samples, animate) {
        if (animate) {
            graph.snapTo(0f)
            graph.animateTo(1f, tween(FlowMotion.chartMillis))
        } else graph.snapTo(1f)
    }
    Box(modifier.fillMaxWidth().height(height.dp).drawWithCache {
        val path = Path()
        val points = samples.mapIndexed { i, v -> Offset(
            i.toFloat() / (samples.size - 1) * size.width,
            (size.height * (.92f - ((v - 1.0) / 4.0).toFloat() * .82f))
        ) }
        points.forEachIndexed { index, point ->
            if (index == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
        }
        val stroke = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round)
        onDrawBehind {
            clipRect(right = size.width * graph.value) {
                drawPath(path, colors.accent, style = stroke)
            }
        }
    })
}

@Composable
fun GradeMark(value: Int, modifier: Modifier = Modifier) {
    GradeBadge(displayText = value.toString(), numericValue = value, modifier = modifier, visualSize = 32.dp, fontSizeSp = 15, cornerRadius = 8.dp)
}

@Composable
fun GradePicker(selected: Int, onPick: (Int) -> Unit) {
    UnifiedSlidingSegmentedControl(
        (1..5).toList(), selected, onPick, minSegmentWidth = FlowSpace.touch, role = Role.RadioButton
    ) { value, _ ->
        NumberText(value.toString(), 22, color = LocalContentColor.current)
    }
}

val ru: Locale get() = app.schoolflow.SchoolCopy.locale
fun dateLabel(date: LocalDate): String = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(ru))
fun dateFull(date: LocalDate, includeYear: Boolean = false): String =
    date.format(DateTimeFormatter.ofPattern(if (includeYear) "EEEE, d MMMM yyyy" else "EEEE, d MMMM", ru))
        .replaceFirstChar { it.titlecase(ru) }
fun dateShort(date: LocalDate): String = date.format(DateTimeFormatter.ofPattern("d MMM", ru))
fun score(value: Double?, digits: Int = 2) = value?.let { String.format(ru, "%.${digits}f", it) } ?: "—"
fun signed(value: Double, digits: Int = 2) = String.format(ru, "%+.${digits}f", value)
fun decimal(value: String) = value.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
fun clock(seconds: Long): String {
    val hours = seconds / 3600
    return (if (hours > 0) "${hours}:" else "") + "${(seconds % 3600 / 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"
}

fun typeName(type: GradeTypeEntity, kind: SessionKind): String = if (!type.standard) type.name else when (type.id) {
    "answer" -> kind.text(R.string.copy_otvet_na_uroke)
    "homework" -> copyText(R.string.copy_domashnyaya_rabota)
    "independent" -> copyText(R.string.copy_samostoyatel_naya_rabota)
    "exam" -> copyText(R.string.copy_kontrol_naya_rabota)
    "practical" -> copyText(R.string.copy_prakticheskaya_rabota)
    "laboratory" -> copyText(R.string.copy_laboratornaya_rabota)
    "test" -> copyText(R.string.copy_test)
    "project" -> copyText(R.string.copy_proekt)
    else -> copyText(R.string.copy_drugoe)
}

fun issueText(issue: Issue, kind: SessionKind = SessionKind.LESSONS): String = when (issue) {
    Issue.FORMAT -> copyText(R.string.copy_fayl_ne_sootvetstvuet_formatu_schoolflow)
    Issue.VERSION -> copyText(R.string.copy_eta_versiya_fayla_ne_podderzhivaetsya)
    Issue.SIZE -> copyText(R.string.copy_fayl_prevyshaet_16_mb)
    Issue.RELATION -> copyText(R.string.copy_prover_te_svyazannye_zapisi_i_otsutstvie_dublikatov)
    Issue.TIMES -> kind.text(R.string.copy_vremya_urokov_peresekaetsya_ili_poryadok_intervalov_nekor)
    Issue.MISSING_TIME -> kind.text(R.string.copy_ukazhite_vremya_kazhdogo_uroka_ili_naznach_te_shablon_zvo)
    Issue.DATE -> copyText(R.string.copy_prover_te_granitsy_i_peresecheniya_dat)
    Issue.NAME -> copyText(R.string.copy_prover_te_nazvanie_ono_dolzhno_byt_unikal_nym_i_soderzhat)
    Issue.VALUE -> copyText(R.string.copy_prover_te_vvedennye_znacheniya)
}

fun Modifier.semanticsLabel(label: String): Modifier = semantics { contentDescription = label }

@Composable
fun SwitchLine(label: String, checked: Boolean, toggle: (Boolean) -> Unit, detail: String?) {
    Row(Modifier.fillMaxWidth().heightIn(min = FlowSpace.row), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            if (detail != null) Caption(detail)
        }
        FlowSwitch(checked, label, toggle)
    }
}

@Composable
fun SwitchLine(label: String, checked: Boolean, toggle: (Boolean) -> Unit) =
    SwitchLine(label, checked, toggle, null)
