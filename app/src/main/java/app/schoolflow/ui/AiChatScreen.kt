package app.schoolflow.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.R
import app.schoolflow.ai.*
import app.schoolflow.copyText
import app.schoolflow.data.AiMessageEntity
import app.schoolflow.data.AttachedDocument
import app.schoolflow.data.AttachmentStore
import app.schoolflow.data.SchoolData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private enum class AiModeOption(val title: String, val icon: Glyph) {
    AUTO(AutoRequestRouter.MODE_TITLE, Glyph.BRAND_AUTO),
    CATALOG("Расширенные модели", Glyph.BRAND_CLAUDE)
}

@Composable
internal fun AiChatScreen(
    data: SchoolData,
    now: ZonedDateTime,
    aiVm: AiViewModel,
    openHistory: () -> Unit,
    openModelCatalog: () -> Unit,
    openAccount: () -> Unit,
    openBetaAccess: () -> Unit = {},
    openExtendedInfo: () -> Unit = {},
    initialDraftPrompt: String = "",
    consumeInitialDraft: () -> Unit = {},
    back: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    val messages by aiVm.messages.collectAsStateWithLifecycle()
    val streamingText by aiVm.streamingText.collectAsStateWithLifecycle()
    val isGenerating by aiVm.isGenerating.collectAsStateWithLifecycle()
    val activeToolStatus by aiVm.activeToolStatus.collectAsStateWithLifecycle()
    val activityState by aiVm.activityState.collectAsStateWithLifecycle()
    val processSummaries by aiVm.messageProcessSummaries.collectAsStateWithLifecycle()
    val pendingActions by aiVm.pendingActions.collectAsStateWithLifecycle()
    val canRestorePreviousWidget by aiVm.canRestorePreviousWidget.collectAsStateWithLifecycle()
    val actionFeedback by aiVm.actionFeedback.collectAsStateWithLifecycle()
    val chatError by aiVm.chatError.collectAsStateWithLifecycle()
    val contextTrimNotice by aiVm.contextTrimNotice.collectAsStateWithLifecycle()
    val quotaExhausted by aiVm.quotaExhausted.collectAsStateWithLifecycle()
    val sharedWidgetRenderer = aiVm.styledWidgetRenderer
    val scope = rememberCoroutineScope()
    val hasWidgetPreview = remember(pendingActions) {
        pendingActions.any { it is PendingAgentAction.WidgetChange }
    }
    val widgetPreviewSnapshot = remember(data.config, now.toLocalDate(), hasWidgetPreview) {
        if (hasWidgetPreview) {
            previewSnapshot(data, now, PreviewMoment.LEFT_7, copyText(R.string.widget_preview_sample_math), false, 5)
        } else null
    }

    var input by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(initialDraftPrompt) {
        if (initialDraftPrompt.isNotBlank()) {
            input = initialDraftPrompt
            consumeInitialDraft()
        }
    }
    var attachedImages by remember { mutableStateOf<List<String>>(emptyList()) }
    var attachedDocs by remember { mutableStateOf<List<AttachedDocument>>(emptyList()) }
    var pendingCameraPath by remember { mutableStateOf<String?>(null) }
    var showAttachSheet by remember { mutableStateOf(false) }
    var showModeSheet by remember { mutableStateOf(false) }
    var showReasoningSheet by remember { mutableStateOf(false) }
    var previewPhoto by remember { mutableStateOf<String?>(null) }

    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        val total = messages.size + if (streamingText.isNotEmpty()) 1 else 0
        if (total > 0) runCatching { listState.animateScrollToItem(total - 1) }
    }
    LaunchedEffect(streamingText.length) {
        if (streamingText.isNotEmpty()) {
            val total = messages.size + 1
            runCatching { listState.scrollToItem(total - 1) }
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val imported = withContext(Dispatchers.IO) {
                    uris.take(4).mapNotNull { AttachmentStore.importImage(context, it, "ai_attachments") }
                }
                if (imported.isNotEmpty()) {
                    attachedImages = (attachedImages + imported).take(4)
                }
            }
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val path = pendingCameraPath
        pendingCameraPath = null
        if (ok && path != null) {
            scope.launch {
                val imported = withContext(Dispatchers.IO) {
                    val f = File(path)
                    if (f.isFile) {
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                        AttachmentStore.importImage(context, uri, "ai_attachments")
                    } else null
                }
                if (imported != null) {
                    attachedImages = (attachedImages + imported).take(4)
                }
            }
        }
    }
    val documentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val doc = withContext(Dispatchers.IO) {
                    AttachmentStore.readSupportedDocument(context, uri)
                }
                if (doc != null) {
                    attachedDocs = (attachedDocs + doc).take(3)
                } else {
                    Toast.makeText(context, "Поддерживаются текстовые файлы, код и PDF.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val isPremium = settings.hasExperimentalAccess
    val isAutoCloud = settings.useAutoMode || !isPremium
    val cloudProfile = remember(settings.selectedCloudProfileId, isPremium) {
        aiVm.currentCloudProfile(settings)
    }
    val composerGlyph = if (isAutoCloud) Glyph.BRAND_AUTO else cloudProfile.brandGlyph
    val composerModelLabel = if (isAutoCloud) AutoRequestRouter.MODE_TITLE else cloudProfile.shortName
    val activeReasoningLevel = when {
        !isPremium -> ReasoningLevel.HIGH
        isAutoCloud -> settings.reasoningLevelFor(AiSettingsState.AUTO_PROFILE_KEY, ReasoningLevel.HIGH)
        else -> settings.reasoningLevelFor(cloudProfile.id, cloudProfile.defaultReasoning)
    }
    val showReasoningControl = when {
        !isPremium -> false
        isAutoCloud -> true
        else -> cloudProfile.supportsReasoning
    }
    val supportedReasoning = if (isAutoCloud) ReasoningLevel.flashLiteNative else cloudProfile.supportedReasoningLevels

    val canSend = input.isNotBlank() || attachedImages.isNotEmpty() || attachedDocs.isNotEmpty()

    fun triggerSend() {
        if (!canSend || isGenerating) return
        val prompt = input.trim()
        val imgs = attachedImages
        val docs = attachedDocs
        input = ""
        attachedImages = emptyList()
        attachedDocs = emptyList()
        aiVm.sendMessage(prompt, imgs, docs)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        // Minimalist top bar: Back, "SchoolFlow AI 1.0", History, New Chat
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = FlowSpace.small, vertical = FlowSpace.tiny),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
        ) {
            ActionIcon(Glyph.BACK, "Назад", onClick = back)
            Column(Modifier.weight(1f)) {
                Text("SchoolFlow AI 1.0", style = MaterialTheme.typography.titleLarge,
                    color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                AiQuotaCaption(settings, aiVm)
            }
            ActionIcon(Glyph.CLOCK, "История чатов", onClick = openHistory)
            ActionIcon(Glyph.PLUS, "Новый чат", primary = true) {
                aiVm.newChat()
                attachedImages = emptyList()
                attachedDocs = emptyList()
            }
        }

        FlowDivider()

        // Messages list or minimalist welcome start screen
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(horizontal = FlowSpace.gutter, vertical = FlowSpace.gutter),
            verticalArrangement = Arrangement.spacedBy(FlowSpace.compact)
        ) {
            if (messages.isEmpty() && streamingText.isEmpty()) {
                item("welcome") {
                    val prompts = listOf(
                        "Какой у меня сейчас урок и сколько осталось?",
                        "Какие домашние задания мне нужно сделать?",
                        "Какой у меня общий средний балл?",
                        "Сделай мои виджеты в стиле Liquid Glass"
                    )
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = FlowSpace.block, bottom = FlowSpace.section),
                        verticalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                    ) {
                        Box(
                            Modifier
                                .size(42.dp)
                                .clip(FlowShape.control)
                                .background(c.raised),
                            contentAlignment = Alignment.Center
                        ) {
                            FlowIcon(Glyph.BRAND_AUTO, c.accent, Modifier.size(22.dp))
                        }
                        Text("Чем помочь с учёбой?", style = MaterialTheme.typography.headlineMedium, color = c.text)
                        Quiet("Спросите про расписание, оценки, задания, настройку виджетов или любую учебную тему.")
                        Spacer(Modifier.height(FlowSpace.tiny))
                        prompts.forEach { sample ->
                            Surface(
                                onClick = { input = sample },
                                shape = FlowShape.control,
                                color = c.surface,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    sample,
                                    Modifier.padding(horizontal = FlowSpace.compact, vertical = 12.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = c.text
                                )
                            }
                        }
                    }
                }
            }

            items(messages, key = { it.id }) { msg ->
                val isUser = msg.role == "user"
                val imgs = remember(msg.attachmentsJson) {
                    runCatching { Json.decodeFromString<List<String>>(msg.attachmentsJson) }.getOrDefault(emptyList())
                }
                ChatMessageCard(
                    message = msg,
                    isUser = isUser,
                    images = imgs,
                    processSteps = processSummaries[msg.id].orEmpty(),
                    isLastAssistant = !isUser && msg.id == messages.lastOrNull()?.id && !isGenerating,
                    onCopy = {
                        copyToClipboard(context, msg.content)
                        Toast.makeText(context, "Ответ скопирован", Toast.LENGTH_SHORT).show()
                    },
                    onRegenerate = { aiVm.regenerateLast() },
                    onPreviewImage = { previewPhoto = it }
                )
            }

            if (isGenerating || activityState.phase == AgentActivityPhase.APPLYING_CHANGES) {
                item("streaming") {
                    val liveAuthor = aiVm.currentAssistantLabel(settings)
                    val liveStatusText = activityState.currentStatus ?: activeToolStatus ?: "Анализирую запрос…"
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(FlowShape.card)
                            .background(c.surface)
                            .padding(FlowSpace.compact),
                        verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 24.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                        ) {
                            Caption(liveAuthor, color = c.accent)
                            CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.accent)
                            if (streamingText.isEmpty() || activityState.phase == AgentActivityPhase.APPLYING_CHANGES) {
                                AnimatedContent(
                                    targetState = liveStatusText,
                                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                                    label = "agent_activity_status",
                                    modifier = Modifier.weight(1f)
                                ) { status ->
                                    Text(
                                        text = status,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = c.secondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        if (activityState.steps.isNotEmpty() && streamingText.isEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                activityState.steps.takeLast(3).forEach { step ->
                                    Caption("• ${step.label}", color = c.tertiary)
                                }
                            }
                        }
                        if (streamingText.isNotEmpty()) {
                            // Split settled paragraphs from active trailing line to avoid O(N^2) Markdown re-parsing per token.
                            val splitIdx = streamingText.lastIndexOf("\n\n")
                            if (splitIdx > 0) {
                                val settled = streamingText.substring(0, splitIdx)
                                val tail = streamingText.substring(splitIdx + 2)
                                val memoSettled = remember(settled) { settled }
                                RichMarkdownContent(memoSettled) { code ->
                                    copyToClipboard(context, code)
                                    Toast.makeText(context, "Код скопирован", Toast.LENGTH_SHORT).show()
                                }
                                if (tail.isNotEmpty()) {
                                    Text(tail, style = MaterialTheme.typography.bodyLarge, color = c.text)
                                }
                            } else {
                                Text(streamingText, style = MaterialTheme.typography.bodyLarge, color = c.text)
                            }
                        }
                    }
                }
            }

            // Interactive confirmation cards for staged AI Agent write actions (Schedule, Homework, Widgets with live preview!)
            items(pendingActions, key = { "action_${it.id}" }) { action ->
                Panel {
                    Text(action.title, style = MaterialTheme.typography.titleMedium, color = c.accent)
                    Text(action.summary, style = MaterialTheme.typography.bodyMedium, color = c.text)
                    if (action.details.isNotEmpty()) {
                        Caption(action.details.joinToString("\n"), color = c.secondary)
                    }
                    if (action is PendingAgentAction.WidgetChange && widgetPreviewSnapshot != null) {
                        val previewSize = WidgetPreviewSize(
                            action.targetKind.label,
                            action.targetKind.width,
                            action.targetKind.height
                        )
                        WidgetCardPreview(
                            snapshot = widgetPreviewSnapshot,
                            style = action.proposedStyle,
                            size = previewSize,
                            backdrop = PreviewBackdrop.DARK,
                            night = PreviewNight.SYSTEM,
                            imageUri = null,
                            maximum = 152.dp,
                            sharedRenderer = sharedWidgetRenderer
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f)) {
                            MainButton(
                                label = if (action is PendingAgentAction.WidgetChange) "Применить" else "Подтвердить",
                                enabled = activityState.phase != AgentActivityPhase.APPLYING_CHANGES
                            ) { aiVm.confirmPendingAction(action.id) }
                        }
                        if (action is PendingAgentAction.WidgetChange) {
                            TextButton({
                                input = "Уточни дизайн виджета: "
                            }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                                Text("Править")
                            }
                        }
                        TextButton({ aiVm.cancelPendingAction(action.id) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("Отменить")
                        }
                    }
                }
            }

        }

        actionFeedback?.let { feedbackMsg ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = FlowSpace.compact, vertical = FlowSpace.tiny)
                    .clip(FlowShape.control)
                    .background(c.surface)
                    .padding(horizontal = FlowSpace.compact, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                Caption(
                    feedbackMsg,
                    color = c.green,
                    modifier = Modifier.weight(1f)
                )
                if (canRestorePreviousWidget) {
                    TextButton({ aiVm.restorePreviousWidgets() }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Text("Восстановить")
                    }
                }
                ActionIcon(Glyph.CLOSE, "Скрыть") { aiVm.dismissActionFeedback() }
            }
        }

        quotaExhausted?.takeIf { it.resetAtEpochMs > now.toInstant().toEpochMilli() }?.let { q ->
            val resetStr = remember(q.resetAtEpochMs) {
                Instant.ofEpochMilli(q.resetAtEpochMs)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("HH:mm, dd.MM.yyyy"))
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = FlowSpace.compact, vertical = FlowSpace.tiny)) {
                Panel(hero = true) {
                    Text("Дневной лимит облачных запросов исчерпан", style = MaterialTheme.typography.titleMedium, color = c.amber)
                    Quiet(
                        "Использовано ${q.usedToday} из ${q.dailyLimit} облачных запросов за сегодня.\n" +
                            "Следующий сброс лимита: $resetStr."
                    )
                    TextButton(openBetaAccess, contentPadding = PaddingValues(0.dp)) {
                        Text("Расширенный доступ →")
                    }
                }
            }
        }

        chatError?.let { err ->
            Box(Modifier.fillMaxWidth().padding(horizontal = FlowSpace.compact, vertical = FlowSpace.tiny)) {
                Panel(hero = true) {
                    Text(err, style = MaterialTheme.typography.bodyMedium, color = c.red)
                    if (!aiVm.isDirectCloudConfigured()) {
                        TextButton(openAccount, contentPadding = PaddingValues(0.dp)) {
                            Text("Настройки облака →")
                        }
                    }
                }
            }
        }

        contextTrimNotice?.let { trimNotice ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = FlowSpace.compact, vertical = FlowSpace.tiny)
                    .clip(FlowShape.control)
                    .background(c.surface)
                    .padding(horizontal = FlowSpace.compact, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                Caption(trimNotice, color = c.secondary, modifier = Modifier.weight(1f))
                ActionIcon(Glyph.CLOSE, "Скрыть уведомление") { aiVm.dismissContextTrimNotice() }
            }
        }

        // Unified modern multi-line message composer (Free: + / Auto / Send; Premium/Developer: + / Profile / Effort / Send)
        UnifiedChatComposer(
            input = input,
            onInputChange = { input = it },
            modelGlyph = composerGlyph,
            modelLabel = composerModelLabel,
            reasoningLevel = activeReasoningLevel,
            showReasoningControl = showReasoningControl,
            isGenerating = isGenerating,
            canSend = canSend,
            attachedImages = attachedImages,
            attachedDocs = attachedDocs,
            onRemoveImage = { path -> attachedImages = attachedImages.filterNot { it == path } },
            onPreviewImage = { previewPhoto = it },
            onRemoveDoc = { id -> attachedDocs = attachedDocs.filterNot { it.id == id } },
            onOpenAttachMenu = { showAttachSheet = true },
            onOpenModelSwitcher = {
                if (isPremium && !settings.useAutoMode) {
                    openModelCatalog()
                } else {
                    showModeSheet = true
                }
            },
            onOpenReasoningMenu = { if (showReasoningControl) showReasoningSheet = true },
            onSend = ::triggerSend,
            onStop = { aiVm.stopGeneration() }
        )
    }

    // Compact "+" attachment menu (photo, gallery, document — ZERO private school data hooks)
    if (showAttachSheet) {
        FlowSheet("Добавить в запрос", { showAttachSheet = false }) {
            AttachMenuOption(Glyph.CAMERA, "Сделать фотографию", "Сфотографировать задачу, тетрадь или доску") {
                showAttachSheet = false
                runCatching {
                    val (uri, file) = AttachmentStore.createCameraCaptureUri(context)
                    pendingCameraPath = file.absolutePath
                    cameraLauncher.launch(uri)
                }
            }
            AttachMenuOption(Glyph.IMAGE, "Выбрать изображения", "Прикрепить фото или скриншоты из галереи") {
                showAttachSheet = false
                galleryLauncher.launch("image/*")
            }
            AttachMenuOption(Glyph.BOOK, "Прикрепить документ", "Текстовые файлы, таблицы, заметки или PDF") {
                showAttachSheet = false
                documentLauncher.launch(AttachmentStore.supportedDocumentMimeTypes)
            }
        }
    }

    if (showModeSheet) {
        FlowSheet("Режим ИИ", { showModeSheet = false }) {
            val selectedMode = if (settings.useAutoMode || !isPremium) AiModeOption.AUTO else AiModeOption.CATALOG
            val animate = LocalSchoolConfig.current.animations
            var closeWhenSelected by remember { mutableStateOf<AiModeOption?>(null) }
            LaunchedEffect(selectedMode, closeWhenSelected) {
                if (selectedMode == closeWhenSelected) {
                    if (animate) delay(SEGMENT_ANIMATION_MILLIS.toLong())
                    showModeSheet = false
                }
            }
            UnifiedSlidingSegmentedControl(
                AiModeOption.entries, selectedMode,
                onSelect = { option ->
                    when (option) {
                        AiModeOption.AUTO -> {
                            aiVm.enableAutoMode()
                            if (option == selectedMode) showModeSheet = false else closeWhenSelected = option
                        }
                        AiModeOption.CATALOG -> {
                            showModeSheet = false
                            if (isPremium) openModelCatalog() else openExtendedInfo()
                        }
                    }
                },
                vertical = true, allowReselect = true
            ) { option, active ->
                Row(
                    Modifier.fillMaxWidth().padding(FlowSpace.small),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                ) {
                    FlowIcon(option.icon, LocalContentColor.current, Modifier.size(22.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(option.title, style = MaterialTheme.typography.titleMedium)
                        when (option) {
                            AiModeOption.AUTO -> Text(AutoRequestRouter.MODE_DESCRIPTION, style = MaterialTheme.typography.bodySmall)
                            AiModeOption.CATALOG -> {
                                Text("Дополнительные модели и индивидуальная настройка рассуждений",
                                    style = MaterialTheme.typography.bodySmall)
                                Text("GPT-6.2 Astra, Claude Fable 5.2, Gemini 4 Carbon и DeepSeek V4 Pro",
                                    style = MaterialTheme.typography.bodySmall)
                                if (!isPremium) Text("Доступно с тарифами Lite, Pro и Ultra", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (option == AiModeOption.CATALOG && !isPremium) {
                        FlowIcon(Glyph.LOCK, LocalContentColor.current, Modifier.size(16.dp))
                    } else if (active) {
                        FlowIcon(Glyph.CHECK, LocalContentColor.current, Modifier.size(18.dp))
                    } else if (option != AiModeOption.AUTO) {
                        FlowIcon(Glyph.NEXT, LocalContentColor.current, Modifier.size(16.dp))
                    }
                }
            }
        }
    }

    if (showReasoningSheet) {
        FlowSheet(
            title = "Уровень рассуждений",
            close = { showReasoningSheet = false },
            subtitle = "Выберите глубину анализа"
        ) {
            if (!showReasoningControl) {
                Quiet("В режиме Auto глубина анализа настраивается автоматически.")
            } else {
                val animate = LocalSchoolConfig.current.animations
                var closeWhenSelected by remember { mutableStateOf<ReasoningLevel?>(null) }
                LaunchedEffect(activeReasoningLevel, closeWhenSelected) {
                    if (activeReasoningLevel == closeWhenSelected) {
                        if (animate) delay(SEGMENT_ANIMATION_MILLIS.toLong())
                        showReasoningSheet = false
                    }
                }
                UnifiedSlidingSegmentedControl(
                    supportedReasoning.toList(), activeReasoningLevel, { level ->
                        aiVm.selectReasoningLevel(level)
                        if (level == activeReasoningLevel) showReasoningSheet = false else closeWhenSelected = level
                    },
                    vertical = true, allowReselect = true
                ) { level, active ->
                    Row(
                        Modifier.fillMaxWidth().padding(FlowSpace.small),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(level.label, style = MaterialTheme.typography.titleMedium)
                            Text(level.userDescription(), style = MaterialTheme.typography.bodySmall)
                        }
                        if (active) FlowIcon(Glyph.CHECK, LocalContentColor.current, Modifier.size(18.dp))
                    }
                }
            }
        }
    }

    previewPhoto?.let { PhotoLightbox(it) { previewPhoto = null } }
}

@Composable
private fun UnifiedChatComposer(
    input: String,
    onInputChange: (String) -> Unit,
    modelGlyph: Glyph,
    modelLabel: String,
    reasoningLevel: ReasoningLevel,
    showReasoningControl: Boolean,
    isGenerating: Boolean,
    canSend: Boolean,
    attachedImages: List<String>,
    attachedDocs: List<AttachedDocument>,
    onRemoveImage: (String) -> Unit,
    onPreviewImage: (String) -> Unit,
    onRemoveDoc: (String) -> Unit,
    onOpenAttachMenu: () -> Unit,
    onOpenModelSwitcher: () -> Unit,
    onOpenReasoningMenu: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit
) {
    val c = LocalFlow.current
    val fontScale = LocalDensity.current.fontScale
    var focused by remember { mutableStateOf(false) }
    val composerShape = RoundedCornerShape(20.dp)
    val pillShape = RoundedCornerShape(12.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .background(c.background)
            .navigationBarsPadding()
            .padding(horizontal = FlowSpace.compact, vertical = FlowSpace.small)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(composerShape)
                .background(c.recessed)
                .border(1.dp, if (focused) c.accent.copy(alpha = 0.85f) else c.fieldOutline, composerShape)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Inline attachment previews (images and documents)
            if (attachedImages.isNotEmpty() || attachedDocs.isNotEmpty()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.small),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    attachedDocs.forEach { doc ->
                        AttachmentChip(
                            glyph = Glyph.BOOK,
                            label = doc.displayName,
                            onRemove = { onRemoveDoc(doc.id) }
                        )
                    }
                    attachedImages.forEach { path ->
                        Box {
                            AttachmentThumb(path, sizeDp = 44) { onPreviewImage(path) }
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(c.background.copy(alpha = 0.88f))
                                    .clickable { onRemoveImage(path) },
                                contentAlignment = Alignment.Center
                            ) { FlowIcon(Glyph.CLOSE, c.text, Modifier.size(10.dp)) }
                        }
                    }
                }
            }

            // Multi-line borderless text input
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 28.dp, max = 140.dp)
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (input.isEmpty()) {
                    Text(
                        "Задайте вопрос...",
                        style = MaterialTheme.typography.bodyLarge,
                        color = c.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = input,
                    onValueChange = onInputChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.text),
                    cursorBrush = SolidColor(c.accent),
                    maxLines = 6
                )
            }

            // Bottom control bar inside composer: "+", Auto/Model switcher, optional Reasoning switcher, Send/Stop
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact = maxWidth < 330.dp || fontScale > 1.3f
                val veryLargeFont = showReasoningControl && (fontScale >= 1.65f || maxWidth < 260.dp)
                val reasoningText = if (compact) reasoningLevel.shortLabel else reasoningLevel.label

                if (veryLargeFont) {
                    // Two tidy rows on huge system fonts when reasoning pill is also shown
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ComposerModelChip(
                                glyph = modelGlyph,
                                label = modelLabel,
                                shape = pillShape,
                                modifier = Modifier.weight(1f),
                                onClick = onOpenModelSwitcher
                            )
                            ComposerReasoningChip(
                                label = reasoningText,
                                enabled = true,
                                shape = pillShape,
                                onClick = onOpenReasoningMenu
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            ComposerAttachButton(enabled = !isGenerating, onClick = onOpenAttachMenu)
                            ComposerActionButton(
                                isGenerating = isGenerating,
                                canSend = canSend,
                                onSend = onSend,
                                onStop = onStop
                            )
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ComposerAttachButton(enabled = !isGenerating, onClick = onOpenAttachMenu)
                            ComposerModelChip(
                                glyph = modelGlyph,
                                label = modelLabel,
                                shape = pillShape,
                                modifier = Modifier.weight(1f, fill = false),
                                onClick = onOpenModelSwitcher
                            )
                            if (showReasoningControl) {
                                ComposerReasoningChip(
                                    label = reasoningText,
                                    enabled = true,
                                    shape = pillShape,
                                    onClick = onOpenReasoningMenu
                                )
                            }
                        }
                        ComposerActionButton(
                            isGenerating = isGenerating,
                            canSend = canSend,
                            onSend = onSend,
                            onStop = onStop
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerAttachButton(enabled: Boolean, onClick: () -> Unit) {
    val c = LocalFlow.current
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(c.raised)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Прикрепить вложение" },
        contentAlignment = Alignment.Center
    ) {
        FlowIcon(Glyph.PLUS, if (enabled) c.text else c.tertiary, Modifier.size(18.dp))
    }
}

@Composable
private fun ComposerModelChip(
    glyph: Glyph,
    label: String,
    shape: RoundedCornerShape,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    Row(
        modifier
            .heightIn(min = 36.dp)
            .clip(shape)
            .background(c.raised)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Выбрать модель: $label" }
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        FlowIcon(glyph, c.accent, Modifier.size(14.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = c.text,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        FlowIcon(Glyph.DOWN, c.secondary, Modifier.size(12.dp))
    }
}

@Composable
private fun ComposerReasoningChip(
    label: String,
    enabled: Boolean,
    shape: RoundedCornerShape,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    Row(
        Modifier
            .heightIn(min = 36.dp)
            .clip(shape)
            .background(c.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Уровень рассуждений: $label" }
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) c.accent else c.tertiary,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
        FlowIcon(Glyph.DOWN, if (enabled) c.secondary else c.tertiary, Modifier.size(12.dp))
    }
}

@Composable
private fun ComposerActionButton(
    isGenerating: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit
) {
    val c = LocalFlow.current
    if (isGenerating) {
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(c.red)
                .clickable(role = Role.Button, onClick = onStop)
                .semantics { contentDescription = "Остановить генерацию" },
            contentAlignment = Alignment.Center
        ) {
            FlowIcon(Glyph.STOP, c.onAccent, Modifier.size(15.dp))
        }
    } else {
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(if (canSend) c.accent else c.surface)
                .border(1.dp, if (canSend) c.accent else Color.Transparent, CircleShape)
                .clickable(enabled = canSend, role = Role.Button, onClick = onSend)
                .semantics { contentDescription = "Отправить" },
            contentAlignment = Alignment.Center
        ) {
            FlowIcon(Glyph.SEND, if (canSend) c.onAccent else c.tertiary, Modifier.size(16.dp))
        }
    }
}

@Composable
private fun AttachmentChip(glyph: Glyph, label: String, onRemove: () -> Unit) {
    val c = LocalFlow.current
    Row(
        Modifier
            .widthIn(max = 210.dp)
            .clip(FlowShape.small)
            .background(c.surface)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        FlowIcon(glyph, c.accent, Modifier.size(14.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Box(
            Modifier
                .size(18.dp)
                .clip(CircleShape)
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center
        ) {
            FlowIcon(Glyph.CLOSE, c.secondary, Modifier.size(11.dp))
        }
    }
}

@Composable
private fun AttachMenuOption(glyph: Glyph, title: String, subtitle: String, onClick: () -> Unit) {
    val c = LocalFlow.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.control)
            .background(c.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(FlowSpace.compact),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(FlowShape.small)
                .background(c.raised),
            contentAlignment = Alignment.Center
        ) {
            FlowIcon(glyph, c.accent, Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = c.text)
            Caption(subtitle)
        }
    }
}

@Composable
private fun ChatMessageCard(
    message: AiMessageEntity,
    isUser: Boolean,
    images: List<String>,
    processSteps: List<String> = emptyList(),
    isLastAssistant: Boolean,
    onCopy: () -> Unit,
    onRegenerate: () -> Unit,
    onPreviewImage: (String) -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    var showProcess by rememberSaveable(message.id) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(if (isUser) c.raised else c.surface)
            .padding(FlowSpace.compact),
        verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Caption(
                message.authorLabel.ifBlank { if (isUser) "Вы" else "SchoolFlow AI 1.0" },
                color = if (isUser) c.secondary else c.accent
            )
            if (!isUser) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(
                        Modifier.clip(FlowShape.small).clickable(onClick = onCopy).padding(horizontal = 6.dp, vertical = 2.dp)
                    ) { Caption("Копировать") }
                    if (isLastAssistant) {
                        Box(
                            Modifier.clip(FlowShape.small).clickable(onClick = onRegenerate).padding(horizontal = 6.dp, vertical = 2.dp)
                        ) { Caption("Повторить", color = c.accent) }
                    }
                }
            }
        }
        if (!isUser && processSteps.isNotEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(FlowShape.small)
                    .background(c.raised)
                    .clickable { showProcess = !showProcess }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Caption("Процесс работы (${processSteps.size})", color = c.secondary)
                    Caption(if (showProcess) "Скрыть" else "Показать", color = c.accent)
                }
                if (showProcess) {
                    processSteps.forEach { step ->
                        Caption("• $step", color = c.secondary)
                    }
                }
            }
        }
        if (images.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                images.forEach { path -> AttachmentThumb(path, sizeDp = 64) { onPreviewImage(path) } }
            }
        }
        if (isUser) {
            Text(message.content, style = MaterialTheme.typography.bodyLarge, color = c.text)
        } else {
            RichMarkdownContent(message.content) { code ->
                copyToClipboard(context, code)
                Toast.makeText(context, "Код скопирован", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

private sealed interface MdBlock {
    data class TextBlock(val text: String) : MdBlock
    data class CodeBlock(val lang: String, val code: String) : MdBlock
    data class MathBlock(val latex: String) : MdBlock
}

private fun parseMarkdownBlocks(raw: String): List<MdBlock> {
    val result = mutableListOf<MdBlock>()
    val lines = raw.lines()
    var i = 0
    val textBuf = StringBuilder()

    fun flushText() {
        val t = textBuf.toString().trimEnd()
        if (t.isNotBlank()) result += MdBlock.TextBlock(t)
        textBuf.clear()
    }

    while (i < lines.size) {
        val line = lines[i]
        val trim = line.trim()
        if (trim.startsWith("```")) {
            flushText()
            val lang = trim.removePrefix("```").trim()
            val codeBuf = StringBuilder()
            i++
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                if (codeBuf.isNotEmpty()) codeBuf.append('\n')
                codeBuf.append(lines[i])
                i++
            }
            result += MdBlock.CodeBlock(lang, codeBuf.toString())
            i++
            continue
        }
        if (trim.startsWith("$$") || trim.startsWith("\\[")) {
            flushText()
            val endMarker = if (trim.startsWith("$$")) "$$" else "\\]"
            val stripped = trim.removePrefix("$$").removePrefix("\\[")
            if (stripped.endsWith(endMarker) && stripped.length > endMarker.length) {
                result += MdBlock.MathBlock(stripped.removeSuffix(endMarker).trim())
                i++
                continue
            }
            val mathBuf = StringBuilder(stripped)
            i++
            while (i < lines.size && !lines[i].trim().endsWith(endMarker)) {
                if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                mathBuf.append(lines[i])
                i++
            }
            if (i < lines.size) {
                val tail = lines[i].trim().removeSuffix(endMarker).trim()
                if (tail.isNotEmpty()) {
                    if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                    mathBuf.append(tail)
                }
            }
            result += MdBlock.MathBlock(mathBuf.toString().trim())
            i++
            continue
        }
        if (textBuf.isNotEmpty()) textBuf.append('\n')
        textBuf.append(line)
        i++
    }
    flushText()
    return result
}

private val LATEX_FRAC_REGEX = Regex("""\\frac\{([^{}]+)\}\{([^{}]+)\}""")
private val LATEX_SQRT_REGEX = Regex("""\\sqrt\{([^{}]+)\}""")
private val LATEX_REPLACEMENTS = listOf(
    "\\pm" to "±", "\\mp" to "∓", "\\times" to "×", "\\cdot" to "·", "\\div" to "÷",
    "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥", "\\neq" to "≠",
    "\\approx" to "≈", "\\infty" to "∞", "\\pi" to "π", "\\alpha" to "α", "\\beta" to "β",
    "\\gamma" to "γ", "\\delta" to "δ", "\\Delta" to "Δ", "\\theta" to "θ", "\\lambda" to "λ",
    "\\sigma" to "σ", "\\omega" to "ω", "\\Omega" to "Ω", "\\sum" to "∑", "\\int" to "∫",
    "\\rightarrow" to "→", "\\to" to "→", "\\Rightarrow" to "⇒", "\\in" to "∈",
    "^2" to "²", "^3" to "³", "^{2}" to "²", "^{3}" to "³", "\\left" to "", "\\right" to ""
)

internal fun prettyLatexToUnicode(latex: String): String {
    var s = latex.trim()
    s = s.replace(LATEX_FRAC_REGEX, "($1) / ($2)")
    s = s.replace(LATEX_SQRT_REGEX, "√($1)")
    LATEX_REPLACEMENTS.forEach { (k, v) -> s = s.replace(k, v) }
    return s.replace("{", "").replace("}", "").trim()
}

@Composable
private fun RichMarkdownContent(text: String, onCopyCode: (String) -> Unit) {
    val c = LocalFlow.current
    val blocks = remember(text) { parseMarkdownBlocks(text) }
    Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.CodeBlock -> {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(FlowShape.small)
                            .background(c.recessed)
                            .padding(FlowSpace.small),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Caption(block.lang.ifBlank { "Код" })
                            Caption("Копировать", color = c.accent, modifier = Modifier.clickable { onCopyCode(block.code) })
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            Text(
                                block.code,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, lineHeight = 18.sp),
                                color = c.text
                            )
                        }
                    }
                }
                is MdBlock.MathBlock -> {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(FlowShape.small)
                            .background(c.recessed)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = FlowSpace.compact, vertical = FlowSpace.small)
                    ) {
                        Text(
                            prettyLatexToUnicode(block.latex),
                            style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Serif),
                            color = c.text
                        )
                    }
                }
                is MdBlock.TextBlock -> {
                    block.text.lines().forEach { rawLine ->
                        val trimmed = rawLine.trim()
                        when {
                            trimmed.startsWith("### ") -> Text(trimmed.removePrefix("### "), style = MaterialTheme.typography.titleMedium, color = c.text)
                            trimmed.startsWith("## ") -> Text(trimmed.removePrefix("## "), style = MaterialTheme.typography.titleLarge, color = c.text)
                            trimmed.startsWith("# ") -> Text(trimmed.removePrefix("# "), style = MaterialTheme.typography.headlineMedium, color = c.text)
                            else -> InlineMarkdownText(rawLine)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineMarkdownText(line: String) {
    val c = LocalFlow.current
    val annotated = remember(line, c.text, c.accent, c.raised) {
        buildAnnotatedString {
            var i = 0
            while (i < line.length) {
                when {
                    line.startsWith("**", i) -> {
                        val end = line.indexOf("**", i + 2)
                        if (end > i + 2) {
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(line.substring(i + 2, end)) }
                            i = end + 2
                        } else {
                            append(line[i]); i++
                        }
                    }
                    line[i] == '_' && i + 1 < line.length && line[i + 1] != ' ' -> {
                        val end = line.indexOf('_', i + 1)
                        if (end > i + 1) {
                            withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = c.secondary)) { append(line.substring(i + 1, end)) }
                            i = end + 1
                        } else {
                            append(line[i]); i++
                        }
                    }
                    line[i] == '`' -> {
                        val end = line.indexOf('`', i + 1)
                        if (end > i + 1) {
                            withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = c.raised)) { append(line.substring(i + 1, end)) }
                            i = end + 1
                        } else {
                            append(line[i]); i++
                        }
                    }
                    line[i] == '$' -> {
                        val end = line.indexOf('$', i + 1)
                        if (end > i + 1) {
                            withStyle(SpanStyle(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium, color = c.accent)) {
                                append(prettyLatexToUnicode(line.substring(i + 1, end)))
                            }
                            i = end + 1
                        } else {
                            append(line[i]); i++
                        }
                    }
                    else -> {
                        append(line[i]); i++
                    }
                }
            }
        }
    }
    Text(annotated, style = MaterialTheme.typography.bodyLarge, color = c.text)
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("SchoolFlow AI", text))
}
