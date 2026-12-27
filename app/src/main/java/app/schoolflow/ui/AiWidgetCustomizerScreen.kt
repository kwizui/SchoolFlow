package app.schoolflow.ui

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.res.Configuration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import app.schoolflow.ai.*
import app.schoolflow.copyText
import app.schoolflow.data.SchoolData
import app.schoolflow.widget.*
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private enum class DesignerThemeOption(val label: String, val preset: WidgetPreset, val patchJson: String) {
    AMOLED(
        "AMOLED",
        WidgetPreset.AMOLED,
        """{"preset":"AMOLED","border":1,"borderColor":"#232730","glow":{"enabled":true,"radius":5,"intensity":55,"opacity":55,"colorSource":"TEXT","targets":"ALL"}}"""
    ),
    MINIMAL_WHITE(
        "Minimal White",
        WidgetPreset.SNOW,
        """{"preset":"SNOW","border":1,"glow":{"enabled":false}}"""
    ),
    LIQUID_GLASS(
        "Liquid Glass",
        WidgetPreset.LIQUID_GLASS,
        """{"preset":"LIQUID_GLASS","border":1,"glow":{"enabled":true,"radius":5,"intensity":55,"opacity":55,"colorSource":"TEXT","targets":"ALL"}}"""
    );

    companion object {
        val quickPatches: Set<String> = entries.mapTo(mutableSetOf()) { it.patchJson }

        fun fromPreset(preset: WidgetPreset): DesignerThemeOption = when (preset) {
            WidgetPreset.SNOW, WidgetPreset.TRANSPARENT_LIGHT -> MINIMAL_WHITE
            WidgetPreset.LIQUID_GLASS -> LIQUID_GLASS
            else -> AMOLED
        }
    }
}

private data class AiTargetWidget(
    val key: String,
    val label: String,
    val kind: WidgetKind,
    val instanceId: Int?,
    val size: WidgetPreviewSize
)

private fun loadWidgetTargets(
    manager: AppWidgetManager,
    packageName: String,
    landscape: Boolean
): List<AiTargetWidget> {
    val installed = WidgetKind.entries.flatMap { kind ->
        val ids = manager.getAppWidgetIds(ComponentName(packageName, kind.provider.name))
        ids.mapIndexed { idx, id ->
            val vp = WidgetViewport(kind, manager.getAppWidgetOptions(id)).preferred(landscape)
            val displayName = if (ids.size > 1) "${kind.label} ${idx + 1} (на экране)" else "${kind.label} (на экране)"
            AiTargetWidget(
                key = "id:$id",
                label = displayName,
                kind = kind,
                instanceId = id,
                size = WidgetPreviewSize(kind.label, vp.width.roundToInt().coerceAtLeast(1), vp.height.roundToInt().coerceAtLeast(1))
            )
        }
    }
    val byKind = WidgetKind.entries.map { kind ->
        AiTargetWidget(
            key = "kind:${kind.name}",
            label = "${kind.label} (шаблон типа)",
            kind = kind,
            instanceId = null,
            size = WidgetPreviewSize(kind.label, kind.width, kind.height)
        )
    }
    return installed + byKind
}

@Composable
internal fun AiWidgetCustomizerScreen(
    data: SchoolData,
    now: ZonedDateTime,
    vm: SchoolViewModel,
    aiVm: AiViewModel,
    openBetaAccess: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val scope = rememberCoroutineScope()

    val aiSettings by aiVm.settings.collectAsStateWithLifecycle()
    val loadedLibrary by vm.widgets.collectAsStateWithLifecycle()
    val hasPersistentBackup by vm.hasWidgetBackup.collectAsStateWithLifecycle()
    val library = loadedLibrary?.migrate(data.config)
    if (library == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    val manager = remember(context) { AppWidgetManager.getInstance(context) }
    val sharedRenderer = vm.styledWidgetRenderer
    DisposableEffect(sharedRenderer) {
        onDispose { sharedRenderer.clearCaches() }
    }
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    var targets by remember(manager, landscape) {
        mutableStateOf(loadWidgetTargets(manager, context.packageName, landscape))
    }
    LifecycleResumeEffect(manager, landscape) {
        targets = loadWidgetTargets(manager, context.packageName, landscape)
        onPauseOrDispose { }
    }

    var applyToAll by rememberSaveable { mutableStateOf(false) }
    var selectedTargetKey by rememberSaveable {
        mutableStateOf(targets.firstOrNull { it.instanceId != null }?.key ?: "kind:WIDE")
    }
    val target = targets.firstOrNull { it.key == selectedTargetKey } ?: targets.first()
    val key = "${aiSettings.currentOwnerKey}/${target.key}/$applyToAll"
    val threads by aiVm.widgetThreads.collectAsStateWithLifecycle(initialValue = null)
    val thread = threads?.get(key) ?: WidgetDesignThread()
    val savedStyle = library.style(target.instanceId ?: -1, target.kind) ?: WidgetStyle.forKind(target.kind)
    val designerBaselineStyle = remember(savedStyle) {
        if (savedStyle.preset == WidgetPreset.AMOLED && !savedStyle.glow.enabled && savedStyle.colors.isEmpty()) {
            savedStyle.designerTheme(WidgetPreset.AMOLED)
        } else {
            savedStyle
        }
    }
    val draft = remember(designerBaselineStyle, thread.patches, target.kind) {
        runCatching {
            thread.patches.fold(designerBaselineStyle) { style, patch ->
                WidgetAiCustomizer.applyValidatedPatch(style, patch, kind = target.kind).getOrThrow().style
            }
        }
    }
    val previewStyle = draft.getOrDefault(designerBaselineStyle)
    val previewData = remember(data.config, now.toLocalDate(), target.kind) {
        previewSnapshot(data, now, PreviewMoment.LEFT_7, copyText(R.string.widget_preview_sample_math), false, 6)
    }

    val activeDesignerProfile = remember(
        aiSettings.selectedWidgetDesignerModelId,
        aiSettings.selectedCloudProfileId,
        aiSettings.useAutoMode,
        aiSettings.hasExperimentalAccess
    ) {
        aiVm.resolveWidgetDesignerProfile(aiSettings)
    }
    val activeModelGlyph = activeDesignerProfile?.brandGlyph ?: Glyph.BRAND_AUTO
    val activeModelLabel = activeDesignerProfile?.displayName ?: AutoRequestRouter.MODE_TITLE
    val previewSize = remember(target.size, target.kind) {
        val targetWidth = when (target.kind) {
            WidgetKind.SMALL, WidgetKind.GRADES -> maxOf(target.size.width, 152)
            WidgetKind.STRIP -> maxOf(target.size.width, 290)
            WidgetKind.WIDE -> maxOf(target.size.width, 272)
            WidgetKind.DAY -> maxOf(target.size.width, 272)
        }
        val scale = targetWidth.toFloat() / target.size.width.coerceAtLeast(1)
        WidgetPreviewSize(
            target.size.label,
            targetWidth,
            (target.size.height * scale).roundToInt().coerceAtLeast(target.size.height)
        )
    }

    var prompt by rememberSaveable(key) { mutableStateOf("") }
    var activeStage by remember { mutableStateOf<String?>(null) }
    val busy = activeStage != null
    var completedStages by remember(key) { mutableStateOf<List<String>>(emptyList()) }
    var showStages by remember(key) { mutableStateOf(false) }
    var showModelSheet by rememberSaveable { mutableStateOf(false) }
    fun recordStage(stage: String) {
        activeStage = stage
        completedStages = (completedStages + stage.removeSuffix("…")).distinct().takeLast(10)
    }
    var notice by remember(key) { mutableStateOf<String?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var quotaBlocked by remember(key) { mutableStateOf<LocalDailyQuotaStatus?>(null) }
    val focus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val hasDraft = thread.patches.isNotEmpty()
    val activeThemeOption = DesignerThemeOption.fromPreset(previewStyle.preset)

    LaunchedEffect(key, thread.messages.size) {
        if (thread.messages.isNotEmpty()) listState.scrollToItem(thread.messages.size)
    }

    fun selectDesignerTheme(option: DesignerThemeOption) {
        if (busy || threads == null) return
        error = null
        notice = null
        scope.launch {
            try {
                val basePatches = if (thread.patches.lastOrNull() in DesignerThemeOption.quickPatches) {
                    thread.patches.dropLast(1)
                } else {
                    thread.patches
                }
                val alreadyMatchesSaved = basePatches.isEmpty() &&
                    savedStyle.preset == option.preset &&
                    (option == DesignerThemeOption.MINIMAL_WHITE || savedStyle.glow.enabled)
                val nextPatches = if (alreadyMatchesSaved) {
                    emptyList()
                } else {
                    basePatches + option.patchJson
                }
                aiVm.saveWidgetThread(key, thread.copy(patches = nextPatches))
            } catch (_: IOException) {
                error = "Не удалось обновить тему предпросмотра."
            }
        }
    }

    fun send() {
        val text = prompt.trim()
        if (activeStage != null || threads == null || text.isBlank()) return
        if (thread.patches.size >= 24) {
            error = "Примените или отмените текущий дизайн, чтобы продолжить."
            return
        }
        completedStages = emptyList()
        showStages = false
        recordStage("Читаю конфигурацию виджета…")
        prompt = ""
        error = null
        notice = null
        quotaBlocked = null
        scope.launch {
            try {
                val retry = thread.retryId?.takeIf { thread.retryText == text }
                val requestId = retry ?: java.util.UUID.randomUUID().toString()
                val conversation = thread.messages.filter { retry == null || it.requestId != retry }.takeLast(8).map { message ->
                    "${if (message.isUser) "Пользователь" else "Дизайнер"}: ${message.text.take(1200)}"
                }
                val sent = thread.add(true, text, requestId).copy(retryId = requestId, retryText = text)
                aiVm.saveWidgetThread(key, sent)
                when (
                    val result = aiVm.customizeWidgetWithAi(
                        userPrompt = text,
                        currentStyle = previewStyle,
                        targetKind = target.kind,
                        applyToAll = applyToAll,
                        recentConversation = conversation,
                        requestId = requestId,
                        selectedProfileId = aiSettings.selectedWidgetDesignerModelId,
                        onStage = ::recordStage
                    )
                ) {
                    is WidgetAiCallResult.Success -> {
                        val proposal = result.proposal
                        val reply = if (proposal.patches.isEmpty()) proposal.summary
                        else "${proposal.summary}\nКонфигурация проверена. Посмотрите результат перед применением."
                        aiVm.saveWidgetThread(
                            key,
                            sent.add(false, reply, requestId).copy(
                                patches = thread.patches + proposal.patches,
                                retryId = null,
                                retryText = null
                            )
                        )
                    }
                    is WidgetAiCallResult.QuotaExhausted -> {
                        quotaBlocked = result.quota
                        prompt = text
                    }
                    is WidgetAiCallResult.Error -> {
                        aiVm.saveWidgetThread(key, sent.add(false, result.message, requestId))
                        prompt = text
                    }
                }
            } catch (_: IOException) {
                error = "Не удалось сохранить историю дизайнера."
                prompt = text
            } finally {
                activeStage = null
            }
        }
    }

    fun applyDraft() {
        if (!hasDraft || draft.isFailure || activeStage != null) return
        activeStage = "Сохраняю конфигурацию…"
        error = null
        scope.launch {
            try {
                val applyPatches = if (
                    designerBaselineStyle != savedStyle &&
                    thread.patches.none { it.contains("\"preset\"") || it.contains("\"glow\"") }
                ) {
                    listOf(DesignerThemeOption.AMOLED.patchJson) + thread.patches
                } else {
                    thread.patches
                }
                val proposal = WidgetAiProposal(previewStyle, "", emptyList(), applyToAll, patches = applyPatches)
                val result = vm.applyAiWidgetProposal(
                    proposal = proposal,
                    userPromptHint = "",
                    targetInstanceId = target.instanceId,
                    targetKind = target.kind,
                    applyToAll = applyToAll,
                    onStage = { activeStage = it }
                )
                if (result.success) {
                    aiVm.saveWidgetThread(key, thread.copy(patches = emptyList()))
                    notice = result.message
                } else error = result.message
            } finally {
                activeStage = null
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(c.background)
            .imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Top header bar
        Row(
            Modifier
                .widthIn(max = 960.dp)
                .fillMaxWidth()
                .padding(horizontal = FlowSpace.small, vertical = FlowSpace.small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.tiny)
        ) {
            ActionIcon(Glyph.BACK, "Назад", onClick = back)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Дизайнер виджетов", style = MaterialTheme.typography.titleLarge, color = c.text)
                AiQuotaCaption(aiSettings, aiVm)
            }
        }
        FlowDivider()

        FlowPage(
            modifier = Modifier.weight(1f),
            listState = listState,
            topPadding = FlowSpace.gutter,
            itemSpacing = FlowSpace.gutter,
            bottomPadding = FlowSpace.section
        ) {
            // Target widget selector & scope
            item("target") {
                Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.compact)) {
                    if (!busy) {
                        MenuChoice("Виджет", targets, target, { it.label }) { selectedTargetKey = it.key }
                        Choices(listOf(false, true), applyToAll, { if (it) "Все виджеты" else "Выбранный" }) { applyToAll = it }
                    } else {
                        Caption(target.label)
                    }
                }
            }

            // Starter Designer guidance (follows exact hierarchy: label "Дизайнер" above clean card)
            if (thread.messages.isEmpty()) {
                item("designer-welcome") {
                    DesignerMessageBlock(
                        authorLabel = "Дизайнер",
                        isUser = false,
                        text = "Опишите желаемый вид виджета — цвета, шрифт, мягкое свечение или состав блоков — либо выберите тему ниже."
                    )
                }
            }

            // Conversation history (strict hierarchy: author label ABOVE clean card)
            itemsIndexed(thread.messages) { _, message ->
                DesignerMessageBlock(
                    authorLabel = if (message.isUser) "Вы" else "Дизайнер",
                    isUser = message.isUser,
                    text = message.text
                )
            }

            // Active live generation status
            if (busy) {
                item("stage") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = FlowSpace.tiny),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.6.dp, color = c.accent)
                        AnimatedContent(
                            activeStage.orEmpty(),
                            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                            label = "widget design stage"
                        ) { stage ->
                            Caption(stage, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                    }
                }
            }

            // Preview + Theme switcher + Apply + Secondary actions (clean frameless pure-black hierarchy)
            item("preview-section") {
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(FlowSpace.gutter)
                ) {
                    // 1. Section title "Предпросмотр"
                    Section("Предпросмотр", target.label.takeIf { applyToAll })

                    // 2. Preview: show wallpaper gradient backdrop when widget background is fully transparent
                    val isTransparentPreview = previewStyle.alpha(WidgetInk.BACKGROUND) == 0 && !previewStyle.gradient.enabled
                    WidgetCardPreview(
                        snapshot = previewData,
                        style = previewStyle,
                        size = previewSize,
                        backdrop = if (isTransparentPreview) PreviewBackdrop.COLOR else PreviewBackdrop.DARK,
                        night = PreviewNight.SYSTEM,
                        imageUri = null,
                        maximum = 188.dp,
                        sharedRenderer = sharedRenderer,
                        framelessPureBlack = !isTransparentPreview
                    )

                    UnifiedSlidingSegmentedControl(
                        DesignerThemeOption.entries, activeThemeOption, ::selectDesignerTheme, enabled = !busy
                    ) { option, _ -> SegmentLabel(option.label) }

                    if (draft.isFailure) {
                        Text(
                            draft.exceptionOrNull()?.message.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.red
                        )
                    }

                    // 4. Primary "Применить" button
                    if (hasDraft) {
                        MainButton("Применить", enabled = !busy && draft.isSuccess, onClick = ::applyDraft)
                    }

                    // 5. Secondary actions ("Отменить", "Доработать", "Этапы выполнения")
                    val hasSecondary = hasDraft || (!busy && completedStages.size > 1)
                    if (hasSecondary) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(FlowSpace.small),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (hasDraft) {
                                DesignerActionChip(
                                    label = "Отменить",
                                    enabled = !busy
                                ) {
                                    scope.launch {
                                        aiVm.saveWidgetThread(key, thread.copy(patches = emptyList()))
                                        notice = "Черновик отменён."
                                    }
                                }
                                DesignerActionChip(
                                    label = "Доработать",
                                    enabled = !busy && draft.isSuccess
                                ) {
                                    focus.requestFocus()
                                }
                            }
                            if (!busy && completedStages.size > 1) {
                                DesignerActionChip(
                                    label = if (showStages) "Скрыть этапы" else "Этапы выполнения",
                                    enabled = true
                                ) {
                                    showStages = !showStages
                                }
                            }
                        }
                    }

                    if (!busy && showStages && completedStages.size > 1) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(FlowShape.control)
                                .background(c.surface)
                                .padding(FlowSpace.compact),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            completedStages.forEach { stage ->
                                Caption("• $stage", color = c.secondary)
                            }
                        }
                    }
                }
            }

            // Quota notice
            quotaBlocked?.takeIf { it.resetAtEpochMs > System.currentTimeMillis() }?.let { q ->
                item("quota") {
                    val reset = Instant.ofEpochMilli(q.resetAtEpochMs).atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("HH:mm, dd.MM.yyyy"))
                    Panel {
                        Text("Суточный лимит ИИ исчерпан", style = MaterialTheme.typography.titleMedium, color = c.amber)
                        Quiet("Использовано ${q.usedToday} из ${q.dailyLimit}. Сброс в $reset.")
                        TextButton(openBetaAccess, contentPadding = PaddingValues(0.dp)) { Text("Расширенный доступ") }
                    }
                }
            }

            // Utility footer (restore previous / reset defaults)
            item("settings") {
                Column(verticalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    FlowDivider()
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = {
                                activeStage = "Восстанавливаю предыдущий дизайн…"
                                scope.launch {
                                    try {
                                        val result = vm.restorePreviousWidgets { activeStage = it }
                                        if (result.success) {
                                            aiVm.saveWidgetThread(key, thread.copy(patches = emptyList()))
                                            notice = result.message
                                        } else error = result.message
                                    } finally {
                                        activeStage = null
                                    }
                                }
                            },
                            enabled = hasPersistentBackup && !busy,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                        ) { Text("Вернуть предыдущий") }
                        TextButton(
                            onClick = {
                                activeStage = "Сбрасываю дизайн…"
                                scope.launch {
                                    try {
                                        val result = vm.resetWidgetsToDefaults(target.instanceId, target.kind, applyToAll) { activeStage = it }
                                        if (result.success) {
                                            aiVm.saveWidgetThread(key, thread.copy(patches = emptyList()))
                                            notice = result.message
                                        } else error = result.message
                                    } finally {
                                        activeStage = null
                                    }
                                }
                            },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                        ) { Text("Сбросить", color = c.red) }
                    }
                }
            }
        }

        // Feedback notices above composer
        notice?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = c.green,
                modifier = Modifier
                    .widthIn(max = 960.dp)
                    .fillMaxWidth()
                    .padding(horizontal = FlowSpace.gutter, vertical = 4.dp)
            )
        }
        error?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = c.red,
                modifier = Modifier
                    .widthIn(max = 960.dp)
                    .fillMaxWidth()
                    .padding(horizontal = FlowSpace.gutter, vertical = 4.dp)
            )
        }

        FlowDivider()

        // Unified AMOLED bottom composer with integrated native Model Selector
        WidgetDesignerComposer(
            prompt = prompt,
            onPromptChange = { prompt = it.take(2000) },
            modelGlyph = activeModelGlyph,
            modelLabel = activeModelLabel,
            canSend = !busy && threads != null && prompt.isNotBlank(),
            busy = busy,
            focusRequester = focus,
            onOpenModelPicker = { showModelSheet = true },
            onSend = ::send
        )
    }

    if (showModelSheet) {
        WidgetDesignerModelSheet(
            settings = aiSettings,
            activeProfile = activeDesignerProfile,
            onSelectAuto = {
                aiVm.selectWidgetDesignerModel(AiSettingsState.AUTO_PROFILE_KEY)
                showModelSheet = false
            },
            onSelectProfile = { profileId ->
                aiVm.selectWidgetDesignerModel(profileId)
                showModelSheet = false
            },
            onOpenBetaAccess = {
                showModelSheet = false
                openBetaAccess()
            },
            onDismiss = { showModelSheet = false }
        )
    }
}

@Composable
private fun DesignerMessageBlock(
    authorLabel: String,
    isUser: Boolean,
    text: String
) {
    val c = LocalFlow.current
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Caption(
            text = authorLabel,
            color = c.secondary,
            modifier = Modifier.padding(horizontal = 2.dp)
        )
        Box(
            Modifier
                .fillMaxWidth(if (isUser) 0.88f else 1f)
                .clip(FlowShape.card)
                .background(if (isUser) c.raised else c.surface)
                .padding(FlowSpace.gutter)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = c.text
            )
        }
    }
}

@Composable
private fun DesignerActionChip(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    Box(
        Modifier
            .heightIn(min = 40.dp)
            .clip(FlowShape.control)
            .background(c.surface)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) c.text else c.tertiary,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun WidgetDesignerComposer(
    prompt: String,
    onPromptChange: (String) -> Unit,
    modelGlyph: Glyph,
    modelLabel: String,
    canSend: Boolean,
    busy: Boolean,
    focusRequester: FocusRequester,
    onOpenModelPicker: () -> Unit,
    onSend: () -> Unit
) {
    val c = LocalFlow.current
    var focused by remember { mutableStateOf(false) }
    val composerShape = RoundedCornerShape(20.dp)
    val pillShape = RoundedCornerShape(12.dp)

    Box(
        Modifier
            .widthIn(max = 960.dp)
            .fillMaxWidth()
            .background(c.background)
            .padding(horizontal = FlowSpace.gutter, vertical = FlowSpace.compact)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(composerShape)
                .background(c.raised)
                .border(1.dp, if (focused) c.accent.copy(alpha = 0.7f) else Color.Transparent, composerShape)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 26.dp, max = 120.dp)
                    .padding(horizontal = 2.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (prompt.isEmpty()) {
                    Text(
                        "Что изменить?",
                        style = MaterialTheme.typography.bodyLarge,
                        color = c.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = prompt,
                    onValueChange = { input -> onPromptChange(input.replace('\n', ' ').replace('\r', ' ')) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onFocusChanged { focused = it.isFocused },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.text),
                    cursorBrush = SolidColor(c.accent),
                    maxLines = 4
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    Modifier
                        .weight(1f, fill = false)
                        .padding(end = FlowSpace.compact)
                        .heightIn(min = 38.dp)
                        .clip(pillShape)
                        .background(c.surface)
                        .clickable(enabled = !busy, role = Role.Button, onClick = onOpenModelPicker)
                        .semantics { contentDescription = "Модель дизайнера: $modelLabel" }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FlowIcon(modelGlyph, c.accent, Modifier.size(15.dp))
                    Text(
                        text = modelLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = c.text,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    FlowIcon(Glyph.DOWN, c.secondary, Modifier.size(12.dp))
                }

                Box(
                    Modifier
                        .heightIn(min = 38.dp)
                        .clip(pillShape)
                        .background(if (canSend) c.accent else c.surface)
                        .border(1.dp, if (canSend) c.accent else Color.Transparent, pillShape)
                        .clickable(enabled = canSend, role = Role.Button, onClick = onSend)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Отправить",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (canSend) c.onAccent else c.tertiary,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
private fun WidgetDesignerModelSheet(
    settings: AiSettingsState,
    activeProfile: AiProfileSpec?,
    onSelectAuto: () -> Unit,
    onSelectProfile: (String) -> Unit,
    onOpenBetaAccess: () -> Unit,
    onDismiss: () -> Unit
) {
    val c = LocalFlow.current
    val hasCatalog = settings.hasExperimentalAccess
    var search by rememberSaveable { mutableStateOf("") }
    val featuredIds = remember {
        listOf(
            "anthropic_claude_fable_5_2",
            "openai_gpt_6_2_astra",
            "google_gemini_4_carbon",
            "deepseek_v4_pro"
        )
    }
    val featured = remember(hasCatalog) {
        featuredIds.mapNotNull { id -> ModelRegistry.cloudById(id, includeExperimental = true) }
    }
    val filteredProfiles = remember(search, hasCatalog) {
        if (!hasCatalog) emptyList()
        else ModelRegistry.searchCloud(search, includeExperimental = true)
    }
    val categories = listOf(
        ModelCategory.ANTHROPIC,
        ModelCategory.OPENAI,
        ModelCategory.GOOGLE,
        ModelCategory.DEEPSEEK
    )

    FlowSheet(
        title = "Модель дизайнера",
        close = onDismiss,
        subtitle = if (hasCatalog) "Выберите модель для генерации и доработки дизайна виджетов"
        else "На тарифе Free используется режим Auto"
    ) {
        // Auto mode card (always available)
        val autoActive = activeProfile == null
        DesignerModelOptionCard(
            glyph = Glyph.BRAND_AUTO,
            title = AutoRequestRouter.MODE_TITLE,
            subtitle = AutoRequestRouter.MODE_DESCRIPTION,
            selected = autoActive,
            onClick = onSelectAuto
        )

        if (!hasCatalog) {
            Panel {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                ) {
                    FlowIcon(Glyph.LOCK, c.accent, Modifier.size(16.dp))
                    Text("Расширенные модели", style = MaterialTheme.typography.titleMedium, color = c.text)
                }
                Quiet("Выбор Claude Fable 5.2, GPT-6.2 Astra и других профилей в дизайнере открывается с расширенным доступом.")
                TextButton(onOpenBetaAccess, contentPadding = PaddingValues(0.dp)) {
                    Text("Открыть доступ и лицензии →")
                }
            }
        } else {
            Field(
                label = "Поиск модели (например, Claude или GPT)",
                value = search,
                onChange = { search = it }
            )

            if (search.isBlank() && featured.isNotEmpty()) {
                Caption("Рекомендуемые для дизайна", color = c.secondary)
                featured.forEach { profile ->
                    DesignerModelOptionCard(
                        glyph = profile.brandGlyph,
                        title = profile.displayName,
                        subtitle = profile.description,
                        selected = activeProfile?.id == profile.id,
                        onClick = { onSelectProfile(profile.id) }
                    )
                }
                FlowDivider()
            }

            val featuredSet = featuredIds.toSet()
            categories.forEach { category ->
                val list = filteredProfiles.filter {
                    it.category == category && (search.isNotBlank() || it.id !in featuredSet)
                }
                if (list.isNotEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = FlowSpace.tiny),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                    ) {
                        FlowIcon(category.glyph, c.accent, Modifier.size(16.dp))
                        Caption(category.title, color = c.secondary)
                    }
                    list.forEach { profile ->
                        DesignerModelOptionCard(
                            glyph = profile.brandGlyph,
                            title = profile.displayName,
                            subtitle = profile.description,
                            selected = activeProfile?.id == profile.id,
                            onClick = { onSelectProfile(profile.id) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DesignerModelOptionCard(
    glyph: Glyph,
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.control)
            .background(if (selected) c.selectedSurface else c.surface)
            .border(1.dp, if (selected) c.accent else Color.Transparent, FlowShape.control)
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
            FlowIcon(glyph, if (selected) c.accent else c.text, Modifier.size(19.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Caption(subtitle)
        }
        if (selected) {
            FlowIcon(Glyph.CHECK, c.accent, Modifier.size(18.dp))
        }
    }
}
