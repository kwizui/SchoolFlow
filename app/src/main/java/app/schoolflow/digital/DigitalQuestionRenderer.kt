package app.schoolflow.digital

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.schoolflow.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private val SurfaceFlat: Color @Composable get() = LocalFlow.current.surface
private val SurfaceElevated: Color @Composable get() = LocalFlow.current.raised
private val Subsurface: Color @Composable get() = LocalFlow.current.selectedSurface

/**
 * Unified AMOLED Dark Minimal spacing tokens for all ЦДЗ question formats.
 */
private object CdzSpacing {
    val conditionToInstruction = 20.dp
    val instructionToInput = 24.dp
    val labelToField = 10.dp
    val betweenFields = 16.dp
    val fieldInnerPadding = 16.dp
    val cardRadius = 14.dp
}

/**
 * Pure AMOLED `#000000` ripple-free pill action button for Digital Education screens.
 */
@Composable
internal fun AmoledPill(
    label: String,
    modifier: Modifier = Modifier,
    containerColor: Color = SurfaceElevated,
    contentColor: Color = LocalFlow.current.text,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val haptics = LocalHaptics.current
    val bg by animateColorAsState(
        targetValue = if (enabled) containerColor else SurfaceFlat,
        animationSpec = tween(150),
        label = "pill_bg"
    )
    val fg by animateColorAsState(
        targetValue = if (enabled) contentColor else contentColor.copy(alpha = 0.35f),
        animationSpec = tween(150),
        label = "pill_fg"
    )
    Box(
        modifier = modifier
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!enabled) disabled()
            }
            .then(
                if (enabled) Modifier.springClickable(pressedScale = 0.96f) {
                    haptics.tap()
                    onClick()
                } else Modifier
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Minimal borderless AMOLED text input with zero Material OutlinedTextField chrome.
 */
@Composable
internal fun AmoledTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = if (singleLine) 1 else 2,
    keyboardType: KeyboardType = KeyboardType.Text
) {
    val c = LocalFlow.current
    var focused by remember { mutableStateOf(false) }
    var localText by remember { mutableStateOf(value) }
    var lastSent by remember { mutableStateOf(value) }
    // Sync external updates (question navigation, AI fill, server restore) without echoing stale async writes.
    LaunchedEffect(value) {
        if (value != lastSent) {
            localText = value
            lastSent = value
        }
    }
    val borderColor by animateColorAsState(
        targetValue = if (focused) c.accent.copy(alpha = 0.85f) else c.fieldOutline,
        animationSpec = tween(150),
        label = "cdz_field_border"
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CdzSpacing.cardRadius))
            .background(c.recessed)
            .border(1.dp, borderColor, RoundedCornerShape(CdzSpacing.cardRadius))
            .padding(CdzSpacing.fieldInnerPadding)
    ) {
        if (localText.isEmpty()) {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyLarge,
                color = c.tertiary
            )
        }
        BasicTextField(
            value = localText,
            onValueChange = { incoming ->
                localText = incoming
                lastSent = incoming
                onValueChange(incoming)
            },
            singleLine = singleLine,
            minLines = minLines,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
        )
    }
}

/**
 * Extensible AMOLED Dark Minimal question & educational content renderer supporting all native
 * МЭШ ЦДЗ formats without borders, shadows, gradients, or Material ripples.
 */
@Composable
fun DigitalQuestionRenderer(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onAnswerChange: (DigitalAnswer) -> Unit,
    onOpenOfficialUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    imageLoader: (suspend (String) -> ByteArray?)? = null
) {
    val c = LocalFlow.current
    Column(modifier = modifier.fillMaxWidth()) {
        val imageGroups = question.groupHeaders.takeIf { it.isNotEmpty() && it.all { group -> group.imagePosition != null } }
        var selectedGroup by rememberSaveable(question.id) { mutableIntStateOf(0) }
        val isInlinePreview = (question.type == DigitalQuestionType.INLINE_CHOICE || question.type == DigitalQuestionType.FILL_BLANKS) &&
            question.blankTemplate.isNotBlank() &&
            question.blankTemplateReplacesPrompt

        if (!isInlinePreview) {
            RichStyledText(
                text = question.prompt,
                spans = question.promptSpans,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.Medium,
                    lineHeight = 28.sp
                ),
                color = c.text
            )
        }

        if (question.blocks.isNotEmpty()) {
            if (!isInlinePreview) Spacer(Modifier.height(CdzSpacing.conditionToInstruction))
            Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.betweenFields)) {
                question.blocks.forEach { block ->
                    if (imageGroups != null && block is DigitalContentBlock.ImageBlock && block === question.blocks.last()) {
                        RemoteSafeImageCard(block, imageLoader, imageGroups, selectedGroup) { selectedGroup = it }
                    } else {
                        DigitalContentBlockView(block, onOpenOfficialUrl, imageLoader)
                    }
                }
            }
        }

        if (!isInlinePreview || question.blocks.isNotEmpty()) {
            Spacer(Modifier.height(CdzSpacing.instructionToInput))
        }

        when (question.type) {
            DigitalQuestionType.SINGLE_CHOICE -> SingleChoiceInput(question, answer, onAnswerChange, imageLoader)
            DigitalQuestionType.MULTI_CHOICE -> MultiChoiceInput(question, answer, onAnswerChange, imageLoader)
            DigitalQuestionType.TEXT_INPUT -> AmoledTextField(
                value = (answer as? DigitalAnswer.Text)?.value.orEmpty(),
                onValueChange = { onAnswerChange(DigitalAnswer.Text(it)) },
                placeholder = "Введите ответ…",
                singleLine = question.meshAnswerType != "answer/free",
                minLines = if (question.meshAnswerType == "answer/free") 3 else 1
            )
            DigitalQuestionType.NUMERIC_INPUT -> AmoledTextField(
                value = (answer as? DigitalAnswer.Numeric)?.rawValue.orEmpty(),
                onValueChange = { onAnswerChange(DigitalAnswer.Numeric(it)) },
                placeholder = "Число, например −3,5",
                keyboardType = KeyboardType.Decimal
            )
            DigitalQuestionType.MATH_EXPRESSION -> {
                val expr = (answer as? DigitalAnswer.MathExpr)?.expression.orEmpty()
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AmoledTextField(
                        value = expr,
                        onValueChange = { onAnswerChange(DigitalAnswer.MathExpr(it)) },
                        placeholder = if (question.meshAnswerType == "answer/number/interval") "Например: [1; 5)" else "Введите выражение…"
                    )
                    if (expr.isNotBlank()) {
                        Text(
                            text = prettyLatexToUnicode(expr),
                            style = MaterialTheme.typography.titleMedium,
                            color = c.accent,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("^", "_", "√(", "π", "∞", "≤", "≥", "≠", "·", "/", ";", "[", ")", "(", "]").forEach { sym ->
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(SurfaceFlat)
                                    .springClickable(pressedScale = 0.92f) {
                                        onAnswerChange(DigitalAnswer.MathExpr(expr + sym))
                                    }
                                    .padding(horizontal = 13.dp, vertical = 9.dp)
                            ) {
                                Text(sym, style = MaterialTheme.typography.titleSmall, color = c.text)
                            }
                        }
                    }
                }
            }
            DigitalQuestionType.MATCHING -> MatchingInput(question, answer, onAnswerChange, imageLoader)
            DigitalQuestionType.ORDERING -> {
                if (question.orderGroups.isNotEmpty()) {
                    OrderMultipleInput(question, answer, onAnswerChange)
                } else {
                    OrderingInput(question, answer, onAnswerChange)
                }
            }
            DigitalQuestionType.GROUPS -> if (imageGroups != null) {
                ImageGroupInput(question, answer, selectedGroup, { selectedGroup = it }, onAnswerChange)
            } else GroupsInput(question, answer, onAnswerChange)
            DigitalQuestionType.TABLE_INPUT -> TableInput(question, answer, onAnswerChange)
            DigitalQuestionType.GRID_INPUT -> GridInput(question, answer, onAnswerChange)
            DigitalQuestionType.INLINE_CHOICE -> InlineChoiceInput(question, answer, onAnswerChange, onOpenOfficialUrl)
            DigitalQuestionType.FILL_BLANKS -> FillBlanksInput(question, answer, onAnswerChange, onOpenOfficialUrl)
            DigitalQuestionType.IMAGE_CONTENT,
            DigitalQuestionType.TABLE_CONTENT -> {
                Caption("Изучите материал выше и переходите дальше.", color = c.secondary)
            }
            DigitalQuestionType.INTERACTIVE_MATERIAL -> {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(SurfaceFlat)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Интерактивный модуль", style = MaterialTheme.typography.titleMedium, color = c.text)
                    Caption("Этот элемент пока не поддерживается нативно.", color = c.secondary)
                    question.externalUrl?.takeIf { DigitalAssignmentValidator.isSafeHttpsUrl(it) }?.let { url ->
                        AmoledPill("Открыть материал", containerColor = c.accent, contentColor = c.onAccent) {
                            onOpenOfficialUrl(url)
                        }
                    }
                }
            }
            DigitalQuestionType.UNSUPPORTED -> {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(SurfaceFlat)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Формат не поддерживается нативно", style = MaterialTheme.typography.titleMedium, color = c.text)
                    Caption(
                        "Это интерактивное задание пока нельзя пройти здесь. Откройте его на официальной странице.",
                        color = c.secondary
                    )
                    question.externalUrl?.takeIf { DigitalAssignmentValidator.isSafeHttpsUrl(it) }?.let { url ->
                        AmoledPill("Открыть официально", containerColor = SurfaceElevated, contentColor = c.accent) {
                            onOpenOfficialUrl(url)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RichStyledText(
    text: String,
    spans: List<DigitalTextSpan>,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier
) {
    val annotated = remember(text, spans) {
        if (spans.isEmpty()) return@remember AnnotatedString(text)
        AnnotatedString.Builder(text).apply {
            spans.forEach { sp ->
                val s = sp.start.coerceIn(0, text.length)
                val e = sp.end.coerceIn(s, text.length)
                if (e > s) {
                    var spanStyle = SpanStyle()
                    if (sp.tokens.any { it in setOf("BOLD", "STRONG", "BF") }) spanStyle = spanStyle.copy(fontWeight = FontWeight.Bold)
                    if (sp.tokens.any { it in setOf("ITALIC", "EM", "EMPHASIS", "IT") }) spanStyle = spanStyle.copy(fontStyle = FontStyle.Italic)
                    if (sp.tokens.any { it in setOf("CODE", "MONOSPACE", "TT") }) spanStyle = spanStyle.copy(fontFamily = FontFamily.Monospace)
                    val decos = buildList {
                        if (sp.tokens.any { it in setOf("UNDERLINE", "U") }) add(TextDecoration.Underline)
                        if (sp.tokens.any { it in setOf("STRIKETHROUGH", "STRIKE", "S") }) add(TextDecoration.LineThrough)
                    }
                    if (decos.isNotEmpty()) spanStyle = spanStyle.copy(textDecoration = TextDecoration.combine(decos))
                    if (sp.tokens.any { it in setOf("SUB", "SUBSCRIPT", "LOWER", "INFERIOR") }) {
                        spanStyle = spanStyle.copy(baselineShift = BaselineShift.Subscript, fontSize = 0.78.em)
                    }
                    if (sp.tokens.any { it in setOf("SUP", "SUPER", "SUPERSCRIPT", "UPPER", "SUPERIOR") }) {
                        spanStyle = spanStyle.copy(baselineShift = BaselineShift.Superscript, fontSize = 0.78.em)
                    }
                    addStyle(spanStyle, s, e)
                }
            }
        }.toAnnotatedString()
    }
    Text(text = annotated, style = style, color = color, modifier = modifier)
}

@Composable
private fun DigitalContentBlockView(
    block: DigitalContentBlock,
    onOpenUrl: (String) -> Unit,
    imageLoader: (suspend (String) -> ByteArray?)?
) {
    val c = LocalFlow.current
    when (block) {
        is DigitalContentBlock.TextBlock -> RichStyledText(
            text = block.text,
            spans = block.spans,
            style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp),
            color = c.secondary
        )
        is DigitalContentBlock.FormulaBlock -> Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(SurfaceFlat)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = MeshCdzParser.parseMathContent(block.latex).ifBlank { prettyLatexToUnicode(block.latex) },
                style = MaterialTheme.typography.titleLarge,
                color = c.text
            )
            if (block.caption.isNotBlank()) Caption(block.caption, color = c.tertiary)
        }
        is DigitalContentBlock.ImageBlock -> RemoteSafeImageCard(block, imageLoader)
        is DigitalContentBlock.TableBlock -> Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(SurfaceFlat)
                .horizontalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                block.headers.forEach { header ->
                    Text(header, Modifier.widthIn(min = 56.dp), style = MaterialTheme.typography.labelLarge, color = c.accent)
                }
            }
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(Subsurface))
            block.rows.forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    row.forEach { cell ->
                        Text(cell, Modifier.widthIn(min = 56.dp), style = MaterialTheme.typography.bodyMedium, color = c.text)
                    }
                }
            }
        }
        is DigitalContentBlock.AudioBlock -> MediaNoticeRow(
            title = block.title.ifBlank { "Аудиофрагмент" },
            url = block.url,
            onOpenUrl = onOpenUrl
        )
        is DigitalContentBlock.VideoBlock -> MediaNoticeRow(
            title = block.title.ifBlank { "Видеофрагмент" },
            url = block.url,
            onOpenUrl = onOpenUrl
        )
        is DigitalContentBlock.LinkBlock -> if (DigitalAssignmentValidator.isSafeHttpsUrl(block.url)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(SurfaceFlat)
                    .springClickable { onOpenUrl(block.url) }
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FlowIcon(Glyph.BOOK, c.accent, Modifier.size(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(block.title, style = MaterialTheme.typography.bodyMedium, color = c.text)
                    if (block.note.isNotBlank()) Caption(block.note, color = c.secondary)
                }
                FlowIcon(Glyph.NEXT, c.tertiary, Modifier.size(15.dp))
            }
        }
    }
}

@Composable
private fun MediaNoticeRow(title: String, url: String, onOpenUrl: (String) -> Unit) {
    val c = LocalFlow.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceFlat)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        FlowIcon(Glyph.BOOK, c.accent, Modifier.size(18.dp))
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = c.text)
        if (DigitalAssignmentValidator.isSafeHttpsUrl(url)) {
            AmoledPill("Открыть", containerColor = SurfaceElevated, contentColor = c.accent) { onOpenUrl(url) }
        }
    }
}

@Composable
private fun RemoteSafeImageCard(
    block: DigitalContentBlock.ImageBlock,
    imageLoader: (suspend (String) -> ByteArray?)?,
    positions: List<DigitalQuestionOption> = emptyList(),
    selected: Int = 0,
    select: (Int) -> Unit = {}
) {
    val c = LocalFlow.current
    val safeUrl = remember(block.url) { DigitalAssignmentValidator.isSafeHttpsUrl(block.url) }
    val bitmap by produceState<Bitmap?>(null, block.url, safeUrl, imageLoader) {
        if (!safeUrl) return@produceState
        value = withContext(Dispatchers.IO) {
            val bytes = if (imageLoader != null) {
                runCatching { imageLoader(block.url) }.getOrNull()
            } else null
            val resolvedBytes = bytes ?: runCatching {
                val conn = (URL(block.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    instanceFollowRedirects = false
                }
                try {
                    val maxBytes = 8 * 1024 * 1024
                    conn.inputStream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) return@use null
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            resolvedBytes?.let(::decodeBoundedBitmap)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val bmp = bitmap
        if (bmp != null && positions.isNotEmpty()) {
            BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(bmp.width.toFloat() / bmp.height)) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = block.altText.ifBlank { "Области для сопоставления" },
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp))
                )
                positions.forEachIndexed { index, group ->
                    val pos = group.imagePosition ?: return@forEachIndexed
                    val size = 30.dp
                    val left = (maxWidth * (pos.xPercent / 100f) - size / 2).coerceIn(0.dp, (maxWidth - size).coerceAtLeast(0.dp))
                    val top = (maxHeight * (pos.yPercent / 100f) - size / 2).coerceIn(0.dp, (maxHeight - size).coerceAtLeast(0.dp))
                    Box(
                        Modifier.offset(left, top).size(size).clip(CircleShape)
                            .background(if (selected == index) c.accent else c.surface)
                            .border(1.dp, c.accent, CircleShape)
                            .springClickable { select(index) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("${index + 1}", color = if (selected == index) c.onAccent else c.text)
                    }
                }
            }
        } else if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = block.altText.ifBlank { block.caption }.ifBlank { "Иллюстрация к заданию" },
                contentScale = ContentScale.FillWidth,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(SurfaceFlat)
            )
        } else {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(80.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(SurfaceFlat),
                contentAlignment = Alignment.Center
            ) {
                Caption(
                    if (safeUrl) "Изображение недоступно офлайн" else "Небезопасная ссылка",
                    color = c.tertiary
                )
            }
        }
        if (block.caption.isNotBlank()) Caption(block.caption, color = c.secondary)
    }
}

private fun decodeBoundedBitmap(bytes: ByteArray): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val maxDim = 1280
    var sample = 1
    while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

@Composable
private fun SingleChoiceInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit,
    imageLoader: (suspend (String) -> ByteArray?)?
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val selectedId = (answer as? DigitalAnswer.SingleChoice)?.optionId
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        question.options.forEach { opt ->
            val selected = opt.id == selectedId
            val bg by animateColorAsState(
                if (selected) c.accent.copy(alpha = 0.14f) else SurfaceFlat,
                tween(160),
                label = "single_bg"
            )
            val fg by animateColorAsState(
                if (selected) c.accent else c.text,
                tween(160),
                label = "single_fg"
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(bg)
                    .springClickable(pressedScale = 0.985f) {
                        haptics.select()
                        onChange(DigitalAnswer.SingleChoice(opt.id))
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(if (selected) c.accent else Subsurface),
                    contentAlignment = Alignment.Center
                ) {
                    if (selected) Box(Modifier.size(8.dp).clip(CircleShape).background(c.onAccent))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (opt.imageUrl.isNotBlank()) {
                        RemoteSafeImageCard(DigitalContentBlock.ImageBlock(opt.imageUrl, altText = opt.description), imageLoader)
                    }
                    val label = opt.formula?.let { prettyLatexToUnicode(it) } ?: opt.text
                    if (label.isNotBlank()) {
                        RichStyledText(label, opt.textSpans, MaterialTheme.typography.bodyLarge, fg)
                    }
                }
            }
        }
    }
}

@Composable
private fun MultiChoiceInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit,
    imageLoader: (suspend (String) -> ByteArray?)?
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val selected = (answer as? DigitalAnswer.MultiChoice)?.optionIds.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Caption("Можно выбрать несколько", color = c.tertiary)
        question.options.forEach { opt ->
            val isChecked = opt.id in selected
            val bg by animateColorAsState(
                if (isChecked) c.accent.copy(alpha = 0.14f) else SurfaceFlat,
                tween(160),
                label = "multi_bg"
            )
            val fg by animateColorAsState(
                if (isChecked) c.accent else c.text,
                tween(160),
                label = "multi_fg"
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(bg)
                    .springClickable(pressedScale = 0.985f) {
                        haptics.toggle(!isChecked)
                        val next = if (isChecked) selected - opt.id else selected + opt.id
                        onChange(DigitalAnswer.MultiChoice(next))
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    Modifier
                        .size(20.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (isChecked) c.accent else Subsurface),
                    contentAlignment = Alignment.Center
                ) {
                    if (isChecked) FlowIcon(Glyph.CHECK, c.onAccent, Modifier.size(13.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (opt.imageUrl.isNotBlank()) {
                        RemoteSafeImageCard(DigitalContentBlock.ImageBlock(opt.imageUrl, altText = opt.description), imageLoader)
                    }
                    if (opt.text.isNotBlank()) {
                        RichStyledText(opt.text, opt.textSpans, MaterialTheme.typography.bodyLarge, fg)
                    }
                }
            }
        }
    }
}

@Composable
private fun MatchingInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit,
    imageLoader: (suspend (String) -> ByteArray?)?
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val fontScale = LocalDensity.current.fontScale
    val pairs = (answer as? DigitalAnswer.Matching)?.pairs.orEmpty()
    val sources = remember(question.matchingSources, question.matchingPairs) {
        if (question.matchingSources.isNotEmpty()) {
            question.matchingSources.map { Triple(it.id, it.text.ifBlank { it.description }, it.imageUrl) }
        } else {
            question.matchingPairs.map { Triple(it.leftId, it.leftText, "") }
        }
    }
    val targets = remember(question.matchingTargets, question.matchingPairs) {
        if (question.matchingTargets.isNotEmpty()) {
            question.matchingTargets.map { Triple(it.id, it.text.ifBlank { it.description }, it.imageUrl) }.distinctBy { it.first }
        } else {
            question.matchingPairs.map { Triple(it.rightId, it.rightText, "") }.distinctBy { it.first }
        }
    }
    var activeLeft by remember(question.id) { mutableStateOf<String?>(null) }
    val targetById = remember(targets) { targets.associateBy { it.first } }
    val usedTargetIds = remember(pairs) { pairs.values.toSet() }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val stackVertically = maxWidth < 340.dp || fontScale >= 1.35f
        Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.betweenFields)) {
            Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.labelToField)) {
                Caption(
                    text = if (activeLeft == null) "Нажмите на элемент слева, затем на пару ниже" else "Теперь выберите соответствующий вариант ниже",
                    color = if (activeLeft == null) c.tertiary else c.accent
                )
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    sources.forEachIndexed { idx, (leftId, leftText, leftImageUrl) ->
                        val isSelected = activeLeft == leftId
                        val matchedRightId = pairs[leftId]
                        val matchedTarget = matchedRightId?.let { targetById[it] }
                        val matchedRightText = matchedTarget?.second
                        val isConnected = matchedTarget != null
                        val bg by animateColorAsState(
                            targetValue = when {
                                isSelected -> c.accent.copy(alpha = 0.14f)
                                isConnected -> c.green.copy(alpha = 0.10f)
                                else -> SurfaceFlat
                            },
                            animationSpec = tween(180),
                            label = "match_card_bg"
                        )
                        val stroke by animateColorAsState(
                            targetValue = when {
                                isSelected -> c.accent.copy(alpha = 0.55f)
                                isConnected -> c.green.copy(alpha = 0.35f)
                                else -> Color.Transparent
                            },
                            animationSpec = tween(180),
                            label = "match_card_stroke"
                        )
                        val cardModifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = tween(200))
                            .clip(RoundedCornerShape(CdzSpacing.cardRadius))
                            .background(bg)
                            .border(1.dp, stroke, RoundedCornerShape(CdzSpacing.cardRadius))
                            .springClickable(pressedScale = 0.985f) {
                                haptics.select()
                                activeLeft = if (activeLeft == leftId) null else leftId
                            }
                            .padding(CdzSpacing.fieldInnerPadding)

                        if (stackVertically || !isConnected || leftImageUrl.isNotBlank()) {
                            Column(
                                modifier = cardModifier,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (leftImageUrl.isNotBlank()) {
                                    RemoteSafeImageCard(
                                        block = DigitalContentBlock.ImageBlock(
                                            url = leftImageUrl,
                                            caption = leftText,
                                            altText = leftText.ifBlank { "Элемент ${idx + 1}" }
                                        ),
                                        imageLoader = imageLoader
                                    )
                                } else {
                                    Text(
                                        text = leftText.ifBlank { "Элемент ${idx + 1}" },
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (isSelected) c.accent else c.text
                                    )
                                }
                                if (isConnected) {
                                    Text(
                                        text = "↓",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = c.green
                                    )
                                    Text(
                                        text = matchedRightText.orEmpty().ifBlank { "Выбран вариант" },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = c.green
                                    )
                                }
                            }
                        } else {
                            // Equal 50/50 split so neither side ever collapses to one letter per line!
                            Row(
                                modifier = cardModifier,
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = leftText,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (isSelected) c.accent else c.text
                                )
                                Text(
                                    text = "→",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = c.green
                                )
                                Text(
                                    text = matchedRightText.orEmpty(),
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = c.green
                                )
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.labelToField)) {
                Caption("Варианты для сопоставления", color = c.secondary)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    targets.forEachIndexed { idx, (rightId, rightText, rightImageUrl) ->
                        val isUsed = rightId in usedTargetIds
                        val canAssign = activeLeft != null
                        val bg by animateColorAsState(
                            targetValue = when {
                                isUsed -> SurfaceFlat.copy(alpha = 0.7f)
                                canAssign -> SurfaceElevated
                                else -> SurfaceFlat
                            },
                            animationSpec = tween(160),
                            label = "target_bg"
                        )
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(CdzSpacing.cardRadius))
                                .background(bg)
                                .then(
                                    if (canAssign) Modifier.springClickable(pressedScale = 0.985f) {
                                        val left = activeLeft ?: return@springClickable
                                        haptics.toggle(true)
                                        val nextMap = pairs.toMutableMap().apply {
                                            entries.removeAll { it.value == rightId }
                                            put(left, rightId)
                                        }
                                        onChange(DigitalAnswer.Matching(nextMap))
                                        activeLeft = null
                                    } else Modifier
                                )
                                .padding(CdzSpacing.fieldInnerPadding),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (rightImageUrl.isNotBlank()) {
                                RemoteSafeImageCard(
                                    block = DigitalContentBlock.ImageBlock(
                                        url = rightImageUrl,
                                        caption = rightText,
                                        altText = rightText.ifBlank { "Вариант ${idx + 1}" }
                                    ),
                                    imageLoader = imageLoader
                                )
                            } else {
                                Text(
                                    text = rightText.ifBlank { "Вариант ${idx + 1}" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isUsed) c.tertiary else c.text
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
private fun OrderingInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val defaultIds = remember(question.orderingItems) { question.orderingItems.map { it.id } }
    val currentIds = (answer as? DigitalAnswer.Ordering)?.orderedIds?.takeIf { it.size == defaultIds.size } ?: defaultIds
    val itemById = remember(question.orderingItems) { question.orderingItems.associateBy { it.id } }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Caption("Стрелки меняют порядок элементов", color = c.tertiary)
        currentIds.forEachIndexed { idx, id ->
            val opt = itemById[id] ?: return@forEachIndexed
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(SurfaceFlat)
                    .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("${idx + 1}", style = MaterialTheme.typography.labelLarge, color = c.accent)
                RichStyledText(opt.text, opt.textSpans, MaterialTheme.typography.bodyLarge, c.text, Modifier.weight(1f))
                ActionIcon(Glyph.UP, "Поднять выше", enabled = idx > 0) {
                    haptics.tap()
                    val next = currentIds.toMutableList()
                    val tmp = next[idx - 1]; next[idx - 1] = next[idx]; next[idx] = tmp
                    onChange(DigitalAnswer.Ordering(next))
                }
                ActionIcon(Glyph.DOWN, "Опустить ниже", enabled = idx < currentIds.lastIndex) {
                    haptics.tap()
                    val next = currentIds.toMutableList()
                    val tmp = next[idx + 1]; next[idx + 1] = next[idx]; next[idx] = tmp
                    onChange(DigitalAnswer.Ordering(next))
                }
            }
        }
    }
}

@Composable
private fun OrderMultipleInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val current = (answer as? DigitalAnswer.OrderMultiple)?.groupedOrderedIds.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        question.orderGroups.forEachIndexed { gIdx, group ->
            val defaultIds = group.items.map { it.id }
            val ids = current[group.groupId]?.takeIf { it.size == defaultIds.size } ?: defaultIds
            val byId = group.items.associateBy { it.id }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Caption(group.label.ifBlank { "Цепочка ${gIdx + 1}" }, color = c.accent)
                ids.forEachIndexed { idx, id ->
                    val opt = byId[id] ?: return@forEachIndexed
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(SurfaceFlat)
                            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("${idx + 1}", style = MaterialTheme.typography.labelLarge, color = c.accent)
                        Text(opt.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = c.text)
                        ActionIcon(Glyph.UP, "Выше", enabled = idx > 0) {
                            haptics.tap()
                            val nextList = ids.toMutableList()
                            val tmp = nextList[idx - 1]; nextList[idx - 1] = nextList[idx]; nextList[idx] = tmp
                            val merged = LinkedHashMap<String, List<String>>()
                            question.orderGroups.forEach { g ->
                                merged[g.groupId] = if (g.groupId == group.groupId) nextList else current[g.groupId] ?: g.items.map { it.id }
                            }
                            onChange(DigitalAnswer.OrderMultiple(merged))
                        }
                        ActionIcon(Glyph.DOWN, "Ниже", enabled = idx < ids.lastIndex) {
                            haptics.tap()
                            val nextList = ids.toMutableList()
                            val tmp = nextList[idx + 1]; nextList[idx + 1] = nextList[idx]; nextList[idx] = tmp
                            val merged = LinkedHashMap<String, List<String>>()
                            question.orderGroups.forEach { g ->
                                merged[g.groupId] = if (g.groupId == group.groupId) nextList else current[g.groupId] ?: g.items.map { it.id }
                            }
                            onChange(DigitalAnswer.OrderMultiple(merged))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageGroupInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    selected: Int,
    select: (Int) -> Unit,
    onChange: (DigitalAnswer) -> Unit
) {
    val c = LocalFlow.current
    val groups = (answer as? DigitalAnswer.Groups)?.assignments.orEmpty()
    val header = question.groupHeaders.getOrNull(selected) ?: question.groupHeaders.first()
    val position = header.imagePosition ?: return
    val current = groups[header.id].orEmpty()
    val options = remember(question) { question.options.associateBy { it.id } }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            question.groupHeaders.forEachIndexed { index, item ->
                AmoledPill(
                    label = "${item.text} · ${groups[item.id].orEmpty().size}",
                    containerColor = if (item == header) c.accent else SurfaceElevated,
                    contentColor = if (item == header) c.onAccent else c.text
                ) { select(index) }
            }
        }
        Caption(if (position.maxSelections == 1) "Выберите один вариант" else "Можно выбрать несколько вариантов", color = c.secondary)
        position.optionIds.forEach { id ->
            val option = options[id] ?: return@forEach
            val picked = id in current
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (picked) c.accent.copy(alpha = 0.15f) else SurfaceFlat)
                    .toggleable(value = picked, role = Role.Checkbox) { checked ->
                        val next = when {
                            !checked -> current - id
                            position.maxSelections == 1 -> setOf(id)
                            else -> current + id
                        }
                        onChange(DigitalAnswer.Groups(if (next.isEmpty()) groups - header.id else groups + (header.id to next)))
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    Modifier.size(20.dp).border(1.dp, if (picked) c.accent else c.tertiary, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (picked) Text("✓", color = c.accent, style = MaterialTheme.typography.labelLarge)
                }
                Text(option.text, color = c.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun GroupsInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val current = (answer as? DigitalAnswer.Groups)?.assignments.orEmpty()
    val groups = if (question.groupHeaders.isNotEmpty()) question.groupHeaders
    else listOf(DigitalQuestionOption("default", "Группа 1", isGroupHeader = true))
    val groupNames = remember(groups) { groups.associate { it.id to it.text } }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        groups.forEach { group ->
            val selectedIds = current[group.id].orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(group.text.ifBlank { "Группа" }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = c.accent)
                    Caption("${selectedIds.size}", color = c.secondary)
                }
                question.options.forEach { item ->
                    val checked = item.id in selectedIds
                    val otherGroup = if (!checked) current.entries.firstOrNull { it.key != group.id && item.id in it.value }?.key?.let { groupNames[it] } else null
                    val bg by animateColorAsState(
                        if (checked) c.accent.copy(alpha = 0.14f) else SurfaceFlat,
                        tween(150),
                        label = "group_bg"
                    )
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(bg)
                            .springClickable(pressedScale = 0.985f) {
                                haptics.toggle(!checked)
                                val next = current.mapValues { it.value.toMutableSet() }.toMutableMap()
                                next.values.forEach { it.remove(item.id) }
                                if (!checked) next.getOrPut(group.id) { linkedSetOf() }.add(item.id)
                                onChange(DigitalAnswer.Groups(next.filterValues { it.isNotEmpty() }))
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            Modifier
                                .size(19.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (checked) c.accent else Subsurface),
                            contentAlignment = Alignment.Center
                        ) {
                            if (checked) FlowIcon(Glyph.CHECK, c.onAccent, Modifier.size(12.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(item.text, style = MaterialTheme.typography.bodyMedium, color = if (checked) c.accent else c.text)
                            if (!otherGroup.isNullOrBlank()) Caption("В группе: $otherGroup", color = c.tertiary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TableInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit
) {
    val c = LocalFlow.current
    val table = question.tableSchema ?: return
    val values = (answer as? DigitalAnswer.TableCells)?.values.orEmpty()
    Column(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (r in 0 until table.rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (col in 0 until table.columns) {
                    val key = "$r:$col"
                    if (table.isInput(r, col)) {
                        AmoledTextField(
                            value = values[key].orEmpty(),
                            onValueChange = { txt ->
                                val next = values.toMutableMap()
                                if (txt.isBlank()) next.remove(key) else next[key] = txt
                                onChange(DigitalAnswer.TableCells(next))
                            },
                            placeholder = "…",
                            modifier = Modifier.width(124.dp)
                        )
                    } else {
                        Box(
                            Modifier
                                .widthIn(min = 92.dp, max = 180.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(SurfaceFlat)
                                .padding(horizontal = 12.dp, vertical = 12.dp)
                        ) {
                            val isHeader = (r == 0 && table.columnHeaders) || (col == 0 && table.rowHeaders)
                            Text(
                                table.valueAt(r, col),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isHeader) FontWeight.Medium else FontWeight.Normal,
                                color = if (isHeader) c.accent else c.text
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GridInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val grid = question.gridSchema ?: return
    val values = (answer as? DigitalAnswer.GridCells)?.values.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        grid.rows.forEach { r ->
            grid.columns.forEach { col ->
                val cell = grid.cellAt(r, col) ?: return@forEach
                val key = "$r:$col"
                if (cell.isHeader && !cell.isInput) {
                    if (cell.text.isNotBlank()) {
                        Caption(cell.text, color = c.accent)
                    }
                    return@forEach
                }
                if (cell.isInput) {
                    val curVal = values[key] ?: DigitalGridCellValue()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val rowTitle = grid.cellAt(r, grid.columns.first())?.text?.takeIf { it.isNotBlank() && col != grid.columns.first() }
                        val colTitle = grid.cellAt(grid.rows.first(), col)?.text?.takeIf { it.isNotBlank() && r != grid.rows.first() }
                        val caption = listOfNotNull(rowTitle, colTitle).joinToString(" · ")
                        if (caption.isNotBlank()) Caption(caption, color = c.secondary)
                        if (cell.isManualInput) {
                            AmoledTextField(
                                value = curVal.manual,
                                onValueChange = { txt ->
                                    val next = values.toMutableMap()
                                    if (txt.isBlank()) next.remove(key) else next[key] = DigitalGridCellValue(manual = txt)
                                    onChange(DigitalAnswer.GridCells(next))
                                },
                                placeholder = "Ответ…"
                            )
                        } else {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                cell.options.forEach { opt ->
                                    val picked = opt.id in curVal.optionIds
                                    val bg by animateColorAsState(
                                        if (picked) c.accent.copy(alpha = 0.16f) else SurfaceFlat,
                                        tween(150),
                                        label = "grid_bg"
                                    )
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(bg)
                                            .springClickable(pressedScale = 0.95f) {
                                                haptics.select()
                                                val nextIds = if (cell.isMultiple) {
                                                    if (picked) curVal.optionIds - opt.id else curVal.optionIds + opt.id
                                                } else {
                                                    listOf(opt.id)
                                                }
                                                val next = values.toMutableMap()
                                                if (nextIds.isEmpty()) next.remove(key) else next[key] = DigitalGridCellValue(optionIds = nextIds)
                                                onChange(DigitalAnswer.GridCells(next))
                                            }
                                            .padding(horizontal = 14.dp, vertical = 10.dp)
                                    ) {
                                        Text(opt.text, color = if (picked) c.accent else c.text, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun buildBlankPreviewAnnotated(
    template: String,
    slots: List<DigitalBlankSlot>,
    values: Map<String, String>,
    accentColor: Color,
    placeholderColor: Color,
    resolveChoiceLabel: Boolean
): AnnotatedString = buildAnnotatedString {
    var cursor = 0
    while (cursor < template.length) {
        val nextMatch = slots.mapIndexedNotNull { idx, slot ->
            val token = "{${slot.id}}"
            val at = template.indexOf(token, startIndex = cursor)
            if (at >= 0) Triple(at, idx, slot) else null
        }.minByOrNull { it.first }
        if (nextMatch == null) {
            append(template.substring(cursor))
            break
        }
        val (at, idx, slot) = nextMatch
        val before = template.substring(cursor, at)
        append(before)
        val rawVal = values[slot.id].orEmpty()
        val display = if (rawVal.isNotBlank()) {
            if (resolveChoiceLabel) {
                val cIdx = slot.choiceIds.indexOf(rawVal)
                if (cIdx >= 0) slot.choices.getOrElse(cIdx) { rawVal } else rawVal
            } else rawVal
        } else "[ ${idx + 1} ]"
        // Prevent fused words (e.g. "into" + "had" -> "intohad") even on unusual source templates
        if (before.isNotEmpty() && before.last().isLetterOrDigit()) append(' ')
        withStyle(
            SpanStyle(
                color = if (rawVal.isNotBlank()) accentColor else placeholderColor,
                fontWeight = if (rawVal.isNotBlank()) FontWeight.Medium else FontWeight.Normal
            )
        ) {
            append(display)
        }
        val afterIdx = at + "{${slot.id}}".length
        if (afterIdx < template.length && template[afterIdx].isLetterOrDigit()) append(' ')
        cursor = afterIdx
    }
}

@Composable
private fun InlineChoiceInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit,
    onOpenOfficialUrl: (String) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val values = (answer as? DigitalAnswer.FillBlanks)?.values.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.betweenFields)) {
        if (question.blankTemplate.isNotBlank()) {
            val preview = remember(question.blankTemplate, values, question.blankSlots, c.accent, c.tertiary) {
                buildBlankPreviewAnnotated(
                    template = question.blankTemplate,
                    slots = question.blankSlots,
                    values = values,
                    accentColor = c.accent,
                    placeholderColor = c.tertiary,
                    resolveChoiceLabel = true
                )
            }
            Text(preview, style = MaterialTheme.typography.titleMedium.copy(lineHeight = 26.sp), color = c.text)
        } else if (question.blankSlots.isNotEmpty() && !question.externalUrl.isNullOrBlank() && DigitalAssignmentValidator.isSafeHttpsUrl(question.externalUrl)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Проверьте исходную позицию пропусков:", color = c.secondary, modifier = Modifier.weight(1f))
                AmoledPill("Открыть оригинал", containerColor = SurfaceElevated, contentColor = c.accent) {
                    onOpenOfficialUrl(question.externalUrl)
                }
            }
        }
        question.blankSlots.forEachIndexed { idx, slot ->
            val currentVal = values[slot.id].orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.labelToField)) {
                val slotTitle = if (slot.hint.isNotBlank()) "Пропуск ${idx + 1} (${slot.hint})" else "Пропуск ${idx + 1}"
                Caption(slotTitle, color = c.secondary)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    slot.choices.forEachIndexed { cIdx, label ->
                        val cid = slot.choiceIds.getOrNull(cIdx) ?: label
                        val picked = currentVal == cid
                        val bg by animateColorAsState(
                            if (picked) c.accent.copy(alpha = 0.16f) else SurfaceFlat,
                            tween(150),
                            label = "inline_bg"
                        )
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(CdzSpacing.cardRadius))
                                .background(bg)
                                .springClickable(pressedScale = 0.95f) {
                                    haptics.select()
                                    onChange(DigitalAnswer.FillBlanks(values + (slot.id to cid)))
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(label, color = if (picked) c.accent else c.text, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FillBlanksInput(
    question: DigitalQuestion,
    answer: DigitalAnswer,
    onChange: (DigitalAnswer) -> Unit,
    onOpenOfficialUrl: (String) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val values = (answer as? DigitalAnswer.FillBlanks)?.values.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.betweenFields)) {
        if (question.blankTemplate.isNotBlank()) {
            val preview = remember(question.blankTemplate, values, question.blankSlots, c.accent, c.tertiary) {
                buildBlankPreviewAnnotated(
                    template = question.blankTemplate,
                    slots = question.blankSlots,
                    values = values,
                    accentColor = c.accent,
                    placeholderColor = c.tertiary,
                    resolveChoiceLabel = false
                )
            }
            Text(preview, style = MaterialTheme.typography.titleMedium.copy(lineHeight = 26.sp), color = c.text)
        } else if (question.blankSlots.isNotEmpty() && !question.externalUrl.isNullOrBlank() && DigitalAssignmentValidator.isSafeHttpsUrl(question.externalUrl)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Проверьте исходную позицию пропусков:", color = c.secondary, modifier = Modifier.weight(1f))
                AmoledPill("Открыть оригинал", containerColor = SurfaceElevated, contentColor = c.accent) {
                    onOpenOfficialUrl(question.externalUrl)
                }
            }
        }
        question.blankSlots.forEachIndexed { idx, slot ->
            val currentVal = values[slot.id].orEmpty()
            if (slot.choices.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.labelToField)) {
                    val slotTitle = if (slot.hint.isNotBlank()) "Пропуск ${idx + 1} (${slot.hint})" else "Пропуск ${idx + 1}"
                    Caption(slotTitle, color = c.secondary)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        slot.choices.forEachIndexed { cIdx, choice ->
                            val cid = slot.choiceIds.getOrNull(cIdx) ?: choice
                            val picked = choice == currentVal || cid == currentVal
                            val bg by animateColorAsState(
                                if (picked) c.accent.copy(alpha = 0.16f) else SurfaceFlat,
                                tween(150),
                                label = "blank_bg"
                            )
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(CdzSpacing.cardRadius))
                                    .background(bg)
                                    .springClickable(pressedScale = 0.95f) {
                                        haptics.select()
                                        onChange(DigitalAnswer.FillBlanks(values + (slot.id to cid)))
                                    }
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                Text(choice, color = if (picked) c.accent else c.text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(CdzSpacing.labelToField)) {
                    val slotTitle = if (slot.hint.isNotBlank()) "Пропуск ${idx + 1} (${slot.hint})" else "Пропуск ${idx + 1}"
                    Caption(slotTitle, color = c.secondary)
                    AmoledTextField(
                        value = currentVal,
                        onValueChange = { onChange(DigitalAnswer.FillBlanks(values + (slot.id to it))) },
                        placeholder = "Введите слово…"
                    )
                }
            }
        }
    }
}
