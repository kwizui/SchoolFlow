package app.schoolflow.digital

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.diary.DiaryCustomTabsLauncher
import app.schoolflow.ui.*
import kotlinx.coroutines.delay
import java.time.LocalDate

private val PanelBlack: Color @Composable get() = LocalFlow.current.background
private val RowSurface: Color @Composable get() = LocalFlow.current.surface
private val ElevatedSurface: Color @Composable get() = LocalFlow.current.raised
private val Hairline: Color @Composable get() = LocalFlow.current.line

@Composable
fun DigitalAssignmentScreen(
    vm: DigitalAssignmentViewModel,
    onMeshLogin: () -> Unit,
    back: () -> Unit
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val lastDelaySeconds by vm.lastDelayDurationSeconds.collectAsStateWithLifecycle()
    val c = LocalFlow.current
    val context = LocalContext.current
    var showHints by rememberSaveable { mutableStateOf(false) }
    var showModeSwitcher by rememberSaveable { mutableStateOf(false) }
    var webViewUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var showConfirmGraded by rememberSaveable { mutableStateOf(false) }
    var showConfirmCompleteMesh by rememberSaveable { mutableStateOf(false) }
    var showConfirmClose by rememberSaveable { mutableStateOf(false) }
    val minimizeAndBack: () -> Unit = {
        vm.minimizeCurrentSession()
        back()
    }
    val requestFullClose: () -> Unit = {
        val current = state
        val snapshot = current.unifiedSnapshot
        val hasActiveTimer = (current.session?.delayedSubmitReadyAtEpochMs ?: 0L) > System.currentTimeMillis()
        if (current.assignment?.sourceKind == DigitalSourceKind.MESH_LIVE &&
            current.session?.isCurrentAttemptFinished(current.assignment) == true
        ) {
            back()
        } else if (current.aiRunState.isRunning || hasActiveTimer || (snapshot?.effectiveFilledCount ?: 0) > 0) {
            showConfirmClose = true
        } else {
            vm.closeAndCancel()
            back()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(PanelBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        when {
            state.loading -> {
                MinimalDigitalTopBar(
                    activeMode = state.activeMode,
                    counter = "",
                    onSwitchMode = {},
                    showModeButton = false,
                    onClose = back
                )
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = c.accent, strokeWidth = 2.dp)
                }
            }
            state.error != null && state.assignment == null -> {
                MinimalDigitalTopBar(
                    activeMode = state.activeMode,
                    counter = "Ошибка",
                    onSwitchMode = {},
                    showModeButton = false,
                    onClose = back
                )
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Не удалось открыть задание", style = MaterialTheme.typography.titleMedium, color = c.text)
                    Caption(state.error.orEmpty(), color = c.secondary)
                    AmoledPill("Назад", containerColor = ElevatedSurface, contentColor = c.text, onClick = back)
                }
            }
            state.assignment != null -> {
                val assignment = state.assignment!!
                val session = state.session
                if (state.needsMeshLogin && state.phase != DigitalScreenPhase.ATTEMPT_CHOICE) {
                    AmoledPill(
                        label = "Войти в МЭШ",
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                        containerColor = c.accent,
                        contentColor = c.onAccent,
                        enabled = !state.serverBusy,
                        onClick = onMeshLogin
                    )
                }
                Crossfade(
                    targetState = state.phase,
                    animationSpec = tween(220),
                    label = "digital_phase"
                ) { phase ->
                    when (phase) {
                        DigitalScreenPhase.ATTEMPT_CHOICE -> {
                            MeshAttemptChoiceScreen(
                                assignment = assignment,
                                session = session,
                                activeMode = state.activeMode,
                                busy = state.serverBusy,
                                loadState = state.loadState,
                                loadMessage = state.loadMessage,
                                historyLoading = state.historyLoading,
                                historyEntries = state.historyEntries,
                                notice = state.notice,
                                onDismissNotice = vm::clearNotice,
                                onSwitchMode = { showModeSwitcher = true },
                                onStartOrResume = vm::startOrResumeLiveAttempt,
                                onRetry = vm::retryLiveMetadata,
                                onMeshLogin = onMeshLogin,
                                onLoadHistory = vm::loadAttemptHistory,
                                onOpenOfficialResult = vm::openOfficialAttemptResult,
                                onOpenRunner = { vm.setPhase(DigitalScreenPhase.RUNNER) },
                                onOpenEmbeddedWeb = { url -> webViewUrl = url },
                                onOpenBrowser = { url -> DiaryCustomTabsLauncher.openOfficialPage(context, url) },
                                onMinimize = minimizeAndBack,
                                back = requestFullClose
                            )
                        }
                        DigitalScreenPhase.AI_ASSISTANT -> {
                            DigitalAiAssistantScreen(
                                assignment = assignment,
                                result = session?.aiResult,
                                runState = state.aiRunState,
                                activeMode = state.activeMode,
                                notice = state.notice,
                                delayedSubmitDurationSeconds = session?.delayedSubmitDurationSeconds ?: 0,
                                delayedSubmitReadyAtEpochMs = session?.delayedSubmitReadyAtEpochMs,
                                lastDelayDurationSeconds = lastDelaySeconds,
                                onSetDelayDuration = vm::setDelayedSubmitDuration,
                                onCancelDelayTimer = vm::cancelDelayedSubmitTimer,
                                onDismissNotice = vm::clearNotice,
                                onSwitchMode = { showModeSwitcher = true },
                                onStartOrRetryAll = vm::startFullAiReview,
                                onRetryProblemQuestions = vm::retryProblemQuestions,
                                onStop = vm::cancelAiAnalysis,
                                onRetryQuestion = vm::retrySingleAiQuestion,
                                onEditAnswer = { qId, text, typed -> vm.updateProposedAnswer(qId, text, typed) },
                                onApplyDrafts = vm::applyProposalsToDrafts,
                                onReturnToSolo = { vm.switchMode(DigitalExecutionMode.SOLO) },
                                onOpenQuestion = { idx ->
                                    vm.navigateToQuestion(idx)
                                    vm.switchMode(DigitalExecutionMode.SOLO)
                                },
                                onConfirmSubmit = {
                                    if (assignment.sourceKind == DigitalSourceKind.MESH_LIVE) showConfirmCompleteMesh = true
                                    else if (assignment.isGraded) showConfirmGraded = true
                                    else vm.confirmReviewedDraftLocally()
                                },
                                onMinimize = minimizeAndBack,
                                back = requestFullClose
                            )
                        }
                        DigitalScreenPhase.OFFICIAL_RESULT -> {
                            DigitalOfficialResultScreen(
                                assignment = assignment,
                                official = session?.officialResult ?: assignment.officialAttempt,
                                onRetryHistory = {
                                    vm.setPhase(DigitalScreenPhase.ATTEMPT_CHOICE)
                                    vm.loadAttemptHistory()
                                },
                                back = { vm.setPhase(DigitalScreenPhase.ATTEMPT_CHOICE) }
                            )
                        }
                        DigitalScreenPhase.RUNNER -> {
                            DigitalRunnerContent(
                                assignment = assignment,
                                session = session,
                                activeMode = state.activeMode,
                                serverBusy = state.serverBusy,
                                loadState = state.loadState,
                                loadMessage = state.loadMessage,
                                isCurrentSynced = state.isCurrentSynced,
                                unsyncedCount = state.unsyncedCount,
                                notice = state.notice,
                                hintBusy = state.hintBusy,
                                hintError = state.hintError,
                                adHocResponse = state.adHocAiResponse,
                                imageLoader = vm::loadAuthorizedImageBytes,
                                onDismissNotice = vm::clearNotice,
                                onSwitchMode = { showModeSwitcher = true },
                                onMinimize = minimizeAndBack,
                                onBack = requestFullClose,
                                onRetryLoad = vm::retryLiveMetadata,
                                onOpenBrowser = { url -> DiaryCustomTabsLauncher.openOfficialPage(context, url) },
                                onOpenEmbeddedWeb = { url -> webViewUrl = url },
                                onOpenAiAssistant = { vm.switchMode(DigitalExecutionMode.AI_FULL_REVIEW) },
                                onOpenOfficialSummary = {
                                    val lastId = session?.officialResult?.attemptId ?: assignment.lastAttemptId
                                    if (lastId != null) vm.openOfficialAttemptResult(lastId)
                                },
                                onOpenHints = { showHints = true },
                                onNavigate = vm::navigateToQuestion,
                                onAnswerChange = vm::updateAnswer,
                                onCheckAnswer = vm::checkCurrentAnswer,
                                onSaveServer = vm::saveCurrentAnswerToServer,
                                onRequestFinishMesh = { showConfirmCompleteMesh = true },
                                onAskAdHoc = vm::askAdHocQuestion
                            )
                        }
                    }
                }
            }
        }
    }

    if (showConfirmClose) {
        val closeAssignment = state.assignment
        val snapshot = state.unifiedSnapshot
        val filled = snapshot?.effectiveFilledCount ?: 0
        val total = snapshot?.totalQuestions ?: closeAssignment?.questions?.size ?: 0
        val canFinishAttempt = filled > 0 && closeAssignment != null && (
            closeAssignment.sourceKind != DigitalSourceKind.MESH_LIVE ||
                state.session?.canResumeMeshAttempt(closeAssignment) == true
            )
        AlertDialog(
            onDismissRequest = { showConfirmClose = false },
            containerColor = ElevatedSurface,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text("Закрыть попытку?", style = MaterialTheme.typography.titleMedium, color = c.text)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "При закрытии таймер и дальнейшая обработка будут остановлены, а текущие ответы сохранены на устройстве.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.secondary
                    )
                    if (total > 0) {
                        Text(
                            "Заполнено $filled из $total вопросов",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = c.text
                        )
                    }
                }
            },
            confirmButton = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (canFinishAttempt) {
                        AmoledPill(
                            label = "Завершить с текущими ответами",
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = c.green.copy(alpha = 0.16f),
                            contentColor = c.green
                        ) {
                            showConfirmClose = false
                            vm.stopProcessingAndTimerForClose()
                            if (closeAssignment.sourceKind == DigitalSourceKind.MESH_LIVE) {
                                showConfirmCompleteMesh = true
                            } else {
                                showConfirmGraded = true
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AmoledPill(
                            label = "Сохранить черновик",
                            modifier = Modifier.weight(1f),
                            containerColor = RowSurface,
                            contentColor = c.accent
                        ) {
                            showConfirmClose = false
                            vm.closeAndCancel()
                            back()
                        }
                        AmoledPill(
                            label = "Отмена",
                            containerColor = RowSurface,
                            contentColor = c.text
                        ) {
                            showConfirmClose = false
                        }
                    }
                }
            }
        )
    }

    if (showModeSwitcher) {
        DigitalModeSwitcherSheet(
            activeMode = state.activeMode,
            dismiss = { showModeSwitcher = false },
            lastDelayDurationSeconds = lastDelaySeconds,
            onSelectModeWithDelay = { mode, delaySec ->
                vm.switchMode(mode, if (mode == DigitalExecutionMode.AI_FULL_REVIEW) delaySec else null)
            },
            onSelectMode = { mode -> vm.switchMode(mode) }
        )
    }

    val assignment = state.assignment
    val currentQuestion = state.currentQuestion
    if (showHints && assignment != null && currentQuestion != null) {
        DigitalHintsSheet(
            question = currentQuestion,
            history = state.session?.hintsByQuestion?.get(currentQuestion.id).orEmpty(),
            busy = state.hintBusy,
            error = state.hintError,
            onRequest = { action, diff, custom -> vm.requestHint(action, diff, custom) },
            close = { showHints = false }
        )
    }

    if (showConfirmGraded && assignment != null) {
        Confirm(
            title = "Подтвердить ответы?",
            text = "SchoolFlow сохранит проверенные ответы локально.",
            positive = "Подтвердить",
            dismiss = { showConfirmGraded = false }
        ) {
            showConfirmGraded = false
            vm.confirmReviewedDraftLocally()
        }
    }

    if (showConfirmCompleteMesh && assignment != null) {
        val snap = state.unifiedSnapshot
        val answered = snap?.effectiveFilledCount ?: 0
        val total = snap?.totalQuestions ?: assignment.questions.size
        val unsynced = snap?.unsyncedCount ?: state.unsyncedCount
        Confirm(
            title = "Завершить попытку в МЭШ?",
            text = buildString {
                append("Заполнено: $answered из $total.")
                if (unsynced > 0) append(" Несохранённые ответы ($unsynced) будут отправлены перед завершением.")
                append("\n\nПосле отправки изменить ответы будет нельзя. Результат вернёт сервер МЭШ.")
            },
            positive = "Отправить и завершить",
            dismiss = { showConfirmCompleteMesh = false }
        ) {
            showConfirmCompleteMesh = false
            vm.finishOfficialAttempt()
        }
    }

    webViewUrl?.let { url ->
        SafeEducationalWebViewDialog(
            title = assignment?.title ?: "Официальный ресурс",
            initialUrl = url,
            onOpenExternal = { ext -> DiaryCustomTabsLauncher.openOfficialPage(context, ext) },
            close = { webViewUrl = null }
        )
    }
}

/**
 * Compact AMOLED top bar with the required top-left «Сменить режим» pill.
 */
@Composable
private fun MinimalDigitalTopBar(
    activeMode: DigitalExecutionMode,
    counter: String,
    onSwitchMode: () -> Unit,
    showModeButton: Boolean = true,
    onMinimize: (() -> Unit)? = null,
    onClose: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val dotColor = when (activeMode) {
        DigitalExecutionMode.SOLO -> c.text
        DigitalExecutionMode.AI_HINTS -> c.accent
        DigitalExecutionMode.AI_FULL_REVIEW -> c.green
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showModeButton) {
            Row(
                Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(ElevatedSurface)
                    .springClickable(pressedScale = 0.95f) {
                        haptics.select()
                        onSwitchMode()
                    }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                Text(
                    text = "Сменить режим",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = c.text,
                    maxLines = 1
                )
            }
        }
        Spacer(Modifier.weight(1f))
        if (counter.isNotBlank()) {
            Text(
                text = counter,
                style = MaterialTheme.typography.labelLarge,
                color = c.secondary,
                maxLines = 1
            )
            Spacer(Modifier.width(8.dp))
        }
        if (onMinimize != null) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(RowSurface)
                    .springClickable(pressedScale = 0.92f) {
                        haptics.tap()
                        onMinimize()
                    }
                    .semantics { contentDescription = "Свернуть" },
                contentAlignment = Alignment.Center
            ) {
                FlowIcon(Glyph.DOWN, c.accent, Modifier.size(16.dp))
            }
            Spacer(Modifier.width(6.dp))
        }
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(RowSurface)
                .springClickable(pressedScale = 0.92f) {
                    haptics.tap()
                    onClose()
                }
                .semantics { contentDescription = "Закрыть" },
            contentAlignment = Alignment.Center
        ) {
            FlowIcon(Glyph.CLOSE, c.secondary, Modifier.size(16.dp))
        }
    }
}

@Composable
private fun SmoothHairlineProgress(fraction: Float, color: Color, modifier: Modifier = Modifier) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(260),
        label = "hairline_progress"
    )
    Box(
        modifier
            .fillMaxWidth()
            .height(2.dp)
            .clip(RoundedCornerShape(1.dp))
            .background(Hairline)
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(animated)
                .clip(RoundedCornerShape(1.dp))
                .background(color)
        )
    }
}

@Composable
private fun InlineNotice(message: String, isWarning: Boolean = false, onDismiss: () -> Unit) {
    val c = LocalFlow.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(RowSurface)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Caption(message, Modifier.weight(1f), color = if (isWarning) c.amber else c.secondary)
        FlowIcon(
            Glyph.CLOSE,
            c.tertiary,
            Modifier
                .size(16.dp)
                .springClickable { onDismiss() }
        )
    }
}

@Composable
private fun MeshAttemptChoiceScreen(
    assignment: DigitalAssignment,
    session: DigitalAssignmentSession?,
    activeMode: DigitalExecutionMode,
    busy: Boolean,
    loadState: DigitalMaterialLoadState = DigitalMaterialLoadState.READY,
    loadMessage: String = "",
    historyLoading: Boolean,
    historyEntries: List<DigitalHistoryEntry>,
    notice: String?,
    onDismissNotice: () -> Unit,
    onSwitchMode: () -> Unit,
    onStartOrResume: () -> Unit,
    onRetry: () -> Unit,
    onMeshLogin: () -> Unit,
    onLoadHistory: () -> Unit,
    onOpenOfficialResult: (Long) -> Unit,
    onOpenRunner: () -> Unit,
    onOpenEmbeddedWeb: (String) -> Unit,
    onOpenBrowser: (String) -> Unit,
    onMinimize: (() -> Unit)? = null,
    back: () -> Unit
) {
    val c = LocalFlow.current
    var showHistory by rememberSaveable { mutableStateOf(false) }
    val hasActive = session?.canResumeMeshAttempt(assignment) == true
    val finished = session?.isCurrentAttemptFinished(assignment) == true
    val isLoading = busy || loadState == DigitalMaterialLoadState.LOADING
    val isBlockedEmptyOrUnsupported = loadState == DigitalMaterialLoadState.EMPTY_MATERIALS ||
        loadState == DigitalMaterialLoadState.UNSUPPORTED_FORMAT ||
        assignment.declaredQuestionCount == 0 ||
        (assignment.questions.isNotEmpty() && !assignment.hasSupportedInteractiveQuestions && !assignment.needsQuestionRefresh)
    val hasLoadError = loadState == DigitalMaterialLoadState.NETWORK_ERROR ||
        loadState == DigitalMaterialLoadState.PARSE_ERROR ||
        loadState == DigitalMaterialLoadState.SERVICE_UNAVAILABLE

    Column(Modifier.fillMaxSize().background(PanelBlack)) {
        MinimalDigitalTopBar(
            activeMode = activeMode,
            counter = "МЭШ ЦДЗ",
            onSwitchMode = onSwitchMode,
            showModeButton = hasActive,
            onMinimize = onMinimize.takeUnless { finished },
            onClose = back
        )
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    assignment.title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Medium,
                    color = c.text
                )
                val meta = buildList {
                    if (assignment.subjectName.isNotBlank()) add(assignment.subjectName)
                    assignment.dueEpochDay?.let { add("до ${dateLabel(LocalDate.ofEpochDay(it))}") }
                }
                if (meta.isNotEmpty()) Caption(meta.joinToString(" · "), color = c.secondary)
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(RowSurface)
                    .padding(vertical = 14.dp, horizontal = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricCell("Попыток", "${assignment.attemptCount}")
                MetricCell("Лимит", if (assignment.allowedTries > 0) "${assignment.allowedTries}" else "—")
                MetricCell(
                    "Результат",
                    session?.officialResult?.scoreText ?: assignment.officialAttempt?.scoreText ?: "—",
                    valueColor = if ((session?.officialResult?.scoreText ?: assignment.officialAttempt?.scoreText) != null) c.green else c.text
                )
            }

            notice?.let { msg -> InlineNotice(msg, isWarning = assignment.requiresEomAuth, onDismiss = onDismissNotice) }

            if (isLoading) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = c.accent, strokeWidth = 2.dp)
                    Caption("Связь с Библиотекой МЭШ…", color = c.secondary)
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    isLoading -> Unit
                    loadState == DigitalMaterialLoadState.AUTH_ERROR -> {
                        AmoledPill(
                            label = "Войти в МЭШ",
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = c.accent,
                            contentColor = c.onAccent,
                            onClick = onMeshLogin
                        )
                        AmoledPill(
                            label = "Повторить подключение",
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = RowSurface,
                            contentColor = c.text,
                            onClick = onRetry
                        )
                    }
                    hasLoadError -> {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(RowSurface)
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                when (loadState) {
                                    DigitalMaterialLoadState.NETWORK_ERROR -> "Ошибка сети"
                                    DigitalMaterialLoadState.PARSE_ERROR -> "Не удалось разобрать ответ МЭШ"
                                    else -> "Сервис временно недоступен"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = c.amber
                            )
                            Caption(
                                loadMessage.ifBlank { "Не удалось получить данные задания. Повторите попытку." },
                                color = c.secondary
                            )
                        }
                        AmoledPill(
                            label = "Повторить",
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = c.accent,
                            contentColor = c.onAccent,
                            enabled = !busy,
                            onClick = onRetry
                        )
                    }
                    isBlockedEmptyOrUnsupported -> {
                        val isUnsupported = loadState == DigitalMaterialLoadState.UNSUPPORTED_FORMAT ||
                            (assignment.questions.isNotEmpty() && !assignment.hasSupportedInteractiveQuestions)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(RowSurface)
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                if (isUnsupported) "Формат не поддерживается" else "Вопросы отсутствуют",
                                style = MaterialTheme.typography.titleSmall,
                                color = c.secondary
                            )
                            Caption(
                                loadMessage.ifBlank {
                                    if (isUnsupported) "Формат задания пока не поддерживается для прохождения в SchoolFlow."
                                    else "В этом задании нет интерактивных вопросов."
                                },
                                color = c.tertiary
                            )
                        }
                    }
                    finished && assignment.allowedTries > 0 && assignment.attemptCount >= assignment.allowedTries -> {
                        Caption("Все попытки использованы.", color = c.secondary)
                    }
                    else -> {
                        AmoledPill(
                            label = when {
                                hasActive -> "Продолжить попытку"
                                finished -> "Начать новую попытку"
                                assignment.attemptCount > 0 -> "Начать / продолжить"
                                else -> "Начать попытку"
                            },
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = c.accent,
                            contentColor = c.onAccent,
                            enabled = !busy,
                            onClick = if (hasActive) onOpenRunner else onStartOrResume
                        )
                        if (hasActive) {
                            AmoledPill(
                                label = "Обновить вопросы",
                                modifier = Modifier.fillMaxWidth(),
                                containerColor = RowSurface,
                                contentColor = c.text,
                                enabled = !busy,
                                onClick = onStartOrResume
                            )
                        }
                    }
                }

                val lastResultId = session?.officialResult?.attemptId ?: assignment.lastAttemptId
                if (lastResultId != null && lastResultId > 0L) {
                    AmoledPill(
                        label = "Официальный результат",
                        modifier = Modifier.fillMaxWidth(),
                        containerColor = RowSurface,
                        contentColor = c.green,
                        enabled = !busy,
                        onClick = { onOpenOfficialResult(lastResultId) }
                    )
                }

                AmoledPill(
                    label = if (showHistory) "Скрыть историю" else "История попыток",
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = RowSurface,
                    contentColor = c.secondary,
                    enabled = !historyLoading,
                    onClick = {
                        showHistory = !showHistory
                        if (showHistory) onLoadHistory()
                    }
                )
            }

            if (showHistory) {
                if (historyLoading) {
                    Caption("Загрузка истории…", color = c.secondary)
                } else if (historyEntries.isEmpty()) {
                    Caption("Завершённых попыток пока нет.", color = c.tertiary)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        historyEntries.forEachIndexed { idx, entry ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(RowSurface)
                                    .springClickable { onOpenOfficialResult(entry.attemptId) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "Попытка ${if (entry.attemptNumber > 0) entry.attemptNumber else idx + 1}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = c.text
                                    )
                                    if (entry.completedAt.isNotBlank()) Caption(entry.completedAt, color = c.tertiary)
                                }
                                MeshCdzParser.formatScore(entry.score, entry.maxScore)?.let {
                                    Caption(it, color = c.green)
                                }
                                Spacer(Modifier.width(6.dp))
                                FlowIcon(Glyph.NEXT, c.tertiary, Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }

            if (loadState == DigitalMaterialLoadState.AUTH_ERROR && DigitalAssignmentValidator.isSafeHttpsUrl(assignment.officialUrl)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (DigitalEducationFlags.IN_APP_WEBVIEW_ENABLED && DigitalAssignmentValidator.isAllowedEducationalUrl(assignment.officialUrl)) {
                        AmoledPill("Встроенное окно", containerColor = RowSurface, contentColor = c.secondary) {
                            onOpenEmbeddedWeb(assignment.officialUrl)
                        }
                    }
                    AmoledPill("Открыть в браузере", containerColor = RowSurface, contentColor = c.secondary) {
                        onOpenBrowser(assignment.officialUrl)
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricCell(label: String, value: String, valueColor: Color = LocalFlow.current.text) {
    val c = LocalFlow.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium, color = valueColor)
        Caption(label, color = c.tertiary)
    }
}

@Composable
internal fun DigitalRunnerContent(
    assignment: DigitalAssignment,
    session: DigitalAssignmentSession?,
    activeMode: DigitalExecutionMode,
    serverBusy: Boolean,
    loadState: DigitalMaterialLoadState = DigitalMaterialLoadState.READY,
    loadMessage: String = "",
    isCurrentSynced: Boolean,
    unsyncedCount: Int,
    notice: String?,
    hintBusy: Boolean,
    hintError: String?,
    adHocResponse: String?,
    imageLoader: suspend (String) -> ByteArray?,
    onDismissNotice: () -> Unit,
    onSwitchMode: () -> Unit,
    onMinimize: (() -> Unit)? = null,
    onBack: () -> Unit,
    onRetryLoad: () -> Unit = {},
    onOpenBrowser: (String) -> Unit,
    onOpenEmbeddedWeb: (String) -> Unit,
    onOpenAiAssistant: () -> Unit,
    onOpenOfficialSummary: () -> Unit,
    onOpenHints: () -> Unit,
    onNavigate: (Int) -> Unit,
    onAnswerChange: (String, DigitalAnswer) -> Unit,
    onCheckAnswer: () -> Unit,
    onSaveServer: () -> Unit,
    onRequestFinishMesh: () -> Unit,
    onAskAdHoc: (String) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val progress = session?.progress ?: DigitalAssignmentProgress()
    val questions = assignment.questions
    val idx = if (questions.isEmpty()) 0 else progress.currentQuestionIndex.coerceIn(0, questions.lastIndex)
    val currentQuestion = questions.getOrNull(idx)
    val isLiveMesh = assignment.sourceKind == DigitalSourceKind.MESH_LIVE

    Column(Modifier.fillMaxSize().background(PanelBlack)) {
        MinimalDigitalTopBar(
            activeMode = activeMode,
            counter = if (questions.isNotEmpty() && assignment.hasSupportedInteractiveQuestions) "${idx + 1} / ${questions.size}" else assignment.subjectName,
            onSwitchMode = onSwitchMode,
            showModeButton = assignment.hasSupportedInteractiveQuestions,
            onMinimize = onMinimize,
            onClose = onBack
        )

        if (assignment.hasSupportedInteractiveQuestions) {
            Column(
                Modifier.padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SmoothHairlineProgress(
                    fraction = (idx + 1).toFloat() / questions.size.toFloat(),
                    color = if (activeMode == DigitalExecutionMode.AI_HINTS) c.accent else c.text
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Caption(assignment.subjectName, Modifier.weight(1f), color = c.tertiary)
                    val syncTag = when {
                        isLiveMesh && isCurrentSynced -> "сохранено"
                        isLiveMesh && unsyncedCount > 0 -> "не сохр.: $unsyncedCount"
                        progress.answeredCount > 0 -> "отвечено: ${progress.answeredCount}/${questions.size}"
                        else -> ""
                    }
                    if (syncTag.isNotBlank()) {
                        Caption(syncTag, color = if (isLiveMesh && isCurrentSynced) c.green else c.tertiary)
                    }
                }
            }
        }

        notice?.let { msg -> InlineNotice(msg, onDismiss = onDismissNotice) }

        if (currentQuestion != null && assignment.hasSupportedInteractiveQuestions) {
            val dragAccumulator = remember { mutableFloatStateOf(0f) }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .pointerInput(idx, questions.size) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragAccumulator.floatValue = 0f },
                            onDragEnd = {
                                val total = dragAccumulator.floatValue
                                if (total < -110f && idx < questions.lastIndex) {
                                    haptics.daySwitch()
                                    onNavigate(idx + 1)
                                } else if (total > 110f && idx > 0) {
                                    haptics.daySwitch()
                                    onNavigate(idx - 1)
                                }
                            },
                            onHorizontalDrag = { _, delta -> dragAccumulator.floatValue += delta }
                        )
                    }
            ) {
                AnimatedContent(
                    targetState = currentQuestion,
                    transitionSpec = {
                        val forward = targetState.index >= initialState.index
                        val shift = if (forward) 60 else -60
                        (fadeIn(tween(180)) + slideInHorizontally(tween(200)) { shift }) togetherWith
                            (fadeOut(tween(120)) + slideOutHorizontally(tween(160)) { -shift })
                    },
                    label = "digital_question_switch"
                ) { q ->
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        app.schoolflow.digital.engine.CdzRendererRegistry.default.RenderLegacyQuestion(
                            question = q,
                            answer = progress.answers[q.id] ?: DigitalAnswer.Empty,
                            onAnswerChange = { ans -> onAnswerChange(q.id, ans) },
                            onOpenOfficialUrl = { url ->
                                if (DigitalEducationFlags.IN_APP_WEBVIEW_ENABLED && DigitalAssignmentValidator.isAllowedEducationalUrl(url)) {
                                    onOpenEmbeddedWeb(url)
                                } else onOpenBrowser(url)
                            },
                            imageLoader = if (isLiveMesh) imageLoader else null
                        )
                        progress.checkedFeedback[q.id]?.let { fb ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background((if (fb.isCorrect) c.green else c.amber).copy(alpha = 0.12f))
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FlowIcon(
                                    if (fb.isCorrect) Glyph.CHECK else Glyph.FLAG,
                                    if (fb.isCorrect) c.green else c.amber,
                                    Modifier.size(16.dp)
                                )
                                Text(
                                    fb.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (fb.isCorrect) c.green else c.amber
                                )
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }

            // Dedicated quiet AI hint trigger above the bottom bar so narrow 360dp screens never clip actions
            if (DigitalEducationFlags.AI_HINTS_ENABLED && activeMode == DigitalExecutionMode.AI_HINTS) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(PanelBlack)
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    Row(
                        Modifier
                            .heightIn(min = 38.dp)
                            .clip(RoundedCornerShape(19.dp))
                            .background(c.accent.copy(alpha = 0.16f))
                            .springClickable(pressedScale = 0.96f) {
                                haptics.select()
                                onOpenHints()
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FlowIcon(Glyph.SPARKLE, c.accent, Modifier.size(16.dp))
                        Text(
                            "Подсказка ИИ",
                            style = MaterialTheme.typography.labelLarge,
                            color = c.accent,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            // Minimalist AMOLED bottom navigation bar (max 3 controls — guaranteed fit at 360dp)
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(Hairline))
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(PanelBlack)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (idx > 0) ElevatedSurface else RowSurface)
                        .then(
                            if (idx > 0) Modifier.springClickable(pressedScale = 0.94f) {
                                haptics.tap()
                                onNavigate(idx - 1)
                            } else Modifier
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    FlowIcon(Glyph.BACK, if (idx > 0) c.text else c.tertiary.copy(alpha = 0.4f), Modifier.size(18.dp))
                }

                if (isLiveMesh) {
                    AmoledPill(
                        label = if (serverBusy) "…" else if (isCurrentSynced) "Сохранено" else "Сохранить",
                        containerColor = if (isCurrentSynced) c.green.copy(alpha = 0.14f) else RowSurface,
                        contentColor = if (isCurrentSynced) c.green else c.accent,
                        enabled = !serverBusy && !isCurrentSynced,
                        onClick = onSaveServer
                    )
                } else if (currentQuestion.referenceAnswer != null) {
                    AmoledPill(
                        label = "Проверить",
                        containerColor = RowSurface,
                        contentColor = c.accent,
                        onClick = onCheckAnswer
                    )
                }

                Spacer(Modifier.weight(1f))

                if (idx < questions.lastIndex) {
                    AmoledPill(
                        label = "Далее",
                        containerColor = c.accent,
                        contentColor = c.onAccent,
                        onClick = { onNavigate(idx + 1) }
                    )
                } else if (isLiveMesh && DigitalEducationFlags.OFFICIAL_RESULT_SUBMIT_ENABLED) {
                    AmoledPill(
                        label = "Завершить",
                        containerColor = c.green,
                        contentColor = c.onAccent,
                        enabled = !serverBusy,
                        onClick = onRequestFinishMesh
                    )
                } else {
                    AmoledPill(
                        label = if (session?.aiResult != null) "Итог ИИ" else "Разбор ИИ",
                        containerColor = c.green,
                        contentColor = c.onAccent,
                        onClick = onOpenAiAssistant
                    )
                }
            }
        } else {
            OfficialLinkOnlyBody(
                assignment = assignment,
                loadState = if (serverBusy) DigitalMaterialLoadState.LOADING else loadState,
                loadMessage = loadMessage,
                serverBusy = serverBusy,
                hintBusy = hintBusy,
                hintError = hintError,
                adHocResponse = adHocResponse,
                onRetryLoad = onRetryLoad,
                onOpenEmbeddedWeb = onOpenEmbeddedWeb,
                onOpenBrowser = onOpenBrowser,
                onOpenOfficialSummary = onOpenOfficialSummary.takeIf { session?.officialResult != null || assignment.lastAttemptId != null },
                onAskAdHoc = onAskAdHoc
            )
        }
    }
}

/**
 * Clean AMOLED `#000000` AI Assistant page with 5 real stages, smooth transitions,
 * optional timestamp-based delayed submission countdown ("отлега"), per-question retry,
 * typed answer editing, and explicit confirmation before submission.
 */
@Composable
fun DigitalAiAssistantScreen(
    assignment: DigitalAssignment,
    result: DigitalAssignmentResult?,
    runState: DigitalAiRunState,
    activeMode: DigitalExecutionMode,
    notice: String?,
    onDismissNotice: () -> Unit,
    onSwitchMode: () -> Unit,
    onStartOrRetryAll: () -> Unit,
    onRetryProblemQuestions: () -> Unit = onStartOrRetryAll,
    onStop: () -> Unit,
    onRetryQuestion: (String) -> Unit,
    onEditAnswer: (String, String, DigitalAnswer) -> Unit,
    onApplyDrafts: () -> Unit,
    onReturnToSolo: () -> Unit,
    onOpenQuestion: (Int) -> Unit,
    onConfirmSubmit: () -> Unit,
    onMinimize: (() -> Unit)? = null,
    back: () -> Unit,
    delayedSubmitDurationSeconds: Int = 0,
    delayedSubmitReadyAtEpochMs: Long? = null,
    lastDelayDurationSeconds: Int = 0,
    onSetDelayDuration: (Int) -> Unit = {},
    onCancelDelayTimer: () -> Unit = {}
) {
    val c = LocalFlow.current
    var editing by remember { mutableStateOf<DigitalQuestionAnalysis?>(null) }
    var showDelayEditor by rememberSaveable { mutableStateOf(false) }

    // Zero background polling: compute remaining time from saved timestamp ONLY while UI is STARTED.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var nowMs by remember(delayedSubmitReadyAtEpochMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lifecycleOwner, delayedSubmitReadyAtEpochMs) {
        val target = delayedSubmitReadyAtEpochMs ?: return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                val current = System.currentTimeMillis()
                nowMs = current
                val left = target - current
                if (left <= 0L) break
                delay((left % 1000L).let { if (it in 50L..1000L) it else 1000L })
            }
        }
    }
    val remainingDelayMs = DelayedSubmitTimer.remainingMillis(delayedSubmitReadyAtEpochMs, nowMs)
    val isDelayActive = result != null && !runState.isRunning && remainingDelayMs > 0L
    val scheduledDelayPending = result == null && delayedSubmitDurationSeconds > 0

    val effectiveRunState = remember(assignment.questions, result, runState) {
        if (runState.isRunning || runState.questionStatuses.isNotEmpty() || result == null) {
            runState
        } else {
            DigitalAiRunState.fromSnapshot(
                questions = assignment.questions,
                result = result,
                stageOverride = runState.stage.takeIf { it == DigitalAiStage.ERROR || it == DigitalAiStage.CANCELLED },
                errorMessage = runState.errorMessage,
                retryingQuestionIds = runState.retryingQuestionIds
            )
        }
    }
    val allReady = !effectiveRunState.isRunning &&
        effectiveRunState.stage != DigitalAiStage.ERROR &&
        effectiveRunState.stage != DigitalAiStage.CANCELLED &&
        effectiveRunState.isAllCompletedAndValidated

    val stages = remember { DigitalAiVisibleStage.entries }
    val activeVisibleStage = effectiveRunState.stage.toVisibleStage()
    val activeIdx = when {
        allReady -> stages.lastIndex
        activeVisibleStage != null && effectiveRunState.isRunning -> stages.indexOf(activeVisibleStage)
        effectiveRunState.stage == DigitalAiStage.ERROR || effectiveRunState.stage == DigitalAiStage.CANCELLED ->
            if (effectiveRunState.completedCount > 0) 2 else 1
        else -> -1
    }

    val statusText = effectiveRunState.summaryBannerText(assignment.questions.size)
    val hasProblemQuestions = !effectiveRunState.isRunning &&
        (effectiveRunState.failedCount > 0 || effectiveRunState.needsReviewCount > 0 ||
            (result != null && effectiveRunState.completedCount < assignment.questions.size))

    Column(Modifier.fillMaxSize().background(PanelBlack)) {
        val counterDone = if (effectiveRunState.questionStatuses.isNotEmpty()) {
            effectiveRunState.completedCount
        } else {
            effectiveRunState.processedCount
        }
        MinimalDigitalTopBar(
            activeMode = activeMode,
            counter = if (effectiveRunState.isRunning || (result != null && !allReady)) {
                "$counterDone/${assignment.questions.size}"
            } else {
                "ИИ-решение"
            },
            onSwitchMode = onSwitchMode,
            onMinimize = onMinimize,
            onClose = back
        )

        AnimatedVisibility(
            visible = notice != null,
            enter = fadeIn(tween(180)) + expandVertically(tween(200)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(160))
        ) {
            notice?.let {
                InlineNotice(
                    DelayedSubmitTimer.sanitizeUserMessage(it, "Проверьте подключение и повторите попытку."),
                    onDismiss = onDismissNotice
                )
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item("header") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        assignment.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Medium,
                        color = c.text
                    )
                    SmoothHairlineProgress(
                        fraction = if (allReady) 1f else effectiveRunState.progressFraction,
                        color = when {
                            allReady -> c.green
                            effectiveRunState.failedCount > 0 || effectiveRunState.stage == DigitalAiStage.ERROR -> c.red
                            else -> c.accent
                        }
                    )
                    AnimatedContent(
                        targetState = statusText,
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                        label = "ai_stage_status"
                    ) { label ->
                        Caption(
                            label,
                            color = when {
                                allReady -> c.green
                                effectiveRunState.failedCount > 0 || effectiveRunState.stage == DigitalAiStage.ERROR -> c.red
                                else -> c.accent
                            }
                        )
                    }
                    runState.errorMessage?.let { raw ->
                        Caption(
                            DelayedSubmitTimer.sanitizeUserMessage(raw, "Не удалось завершить разбор. Повторите попытку."),
                            color = c.red
                        )
                    }
                }
            }

            // Pure AMOLED #000000 5-stage progress list — zero gray boxes or borders
            item("stages") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    stages.forEachIndexed { idx, st ->
                        val isDone = when (st) {
                            DigitalAiVisibleStage.DONE -> allReady
                            else -> allReady || (activeIdx > idx)
                        }
                        val isCurrent = !allReady && activeIdx == idx && effectiveRunState.isRunning
                        val textColor by animateColorAsState(
                            targetValue = when {
                                isDone -> c.text
                                isCurrent -> c.accent
                                else -> c.tertiary
                            },
                            animationSpec = tween(220),
                            label = "stage_color_$idx"
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            isDone -> c.green.copy(alpha = 0.18f)
                                            isCurrent -> c.accent.copy(alpha = 0.18f)
                                            else -> c.raised
                                        }
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (isDone) FlowIcon(Glyph.CHECK, c.green, Modifier.size(11.dp))
                                else if (isCurrent) CircularProgressIndicator(Modifier.size(11.dp), strokeWidth = 1.5.dp, color = c.accent)
                            }
                            Text(
                                "${idx + 1}. ${st.label}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isCurrent || isDone) FontWeight.Medium else FontWeight.Normal,
                                color = textColor
                            )
                        }
                    }
                }
            }

            // Delayed submission countdown / scheduled indicator ("отлега") on pure #000000
            if (isDelayActive || scheduledDelayPending) {
                item("delay-timer") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(PanelBlack),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(Modifier.fillMaxWidth().height(0.5.dp).background(Hairline))
                        Spacer(Modifier.height(4.dp))
                        if (isDelayActive) {
                            Caption("Готово к отправке через", color = c.secondary)
                            Text(
                                text = DelayedSubmitTimer.formatRemainingMillis(remainingDelayMs),
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontWeight = FontWeight.Light,
                                    letterSpacing = 1.5.sp,
                                    fontFeatureSettings = "tnum"
                                ),
                                color = c.text
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                AmoledPill(
                                    label = "Отменить таймер",
                                    containerColor = ElevatedSurface,
                                    contentColor = c.text,
                                    onClick = onCancelDelayTimer
                                )
                                AmoledPill(
                                    label = "Изменить время",
                                    containerColor = PanelBlack,
                                    contentColor = c.secondary,
                                    onClick = { showDelayEditor = true }
                                )
                            }
                        } else {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Caption(
                                    "Отлега: ${DelayedSubmitTimer.formatRemainingMillis(delayedSubmitDurationSeconds * 1000L)}",
                                    color = c.secondary
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(
                                        "Изменить",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = c.text,
                                        modifier = Modifier.springClickable { showDelayEditor = true }
                                    )
                                    Text(
                                        "Убрать",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = c.tertiary,
                                        modifier = Modifier.springClickable { onCancelDelayTimer() }
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Box(Modifier.fillMaxWidth().height(0.5.dp).background(Hairline))
                    }
                }
            }

            if (result != null && result.analyses.isNotEmpty()) {
                item("disclaimer") {
                    Caption(
                        "Предложенные ответы ИИ не являются официальной оценкой. Проверьте и при необходимости измените их перед отправкой.",
                        color = c.secondary
                    )
                }
                items(result.analyses, key = { it.questionId }) { item ->
                    val retrying = item.questionId in effectiveRunState.retryingQuestionIds
                    val itemStatus = if (retrying) {
                        DigitalQuestionAiStatus.PROCESSING
                    } else {
                        effectiveRunState.questionStatuses[item.questionId] ?: item.resolvedStatus()
                    }
                    val statusTint = when (itemStatus) {
                        DigitalQuestionAiStatus.COMPLETED -> c.green
                        DigitalQuestionAiStatus.FAILED -> c.red
                        DigitalQuestionAiStatus.NEEDS_REVIEW -> c.amber
                        DigitalQuestionAiStatus.PROCESSING,
                        DigitalQuestionAiStatus.VALIDATING -> c.accent
                        DigitalQuestionAiStatus.PENDING -> c.tertiary
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(PanelBlack),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(statusTint)
                            )
                            Text(
                                "Вопрос ${item.questionIndex + 1}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                color = c.text,
                                modifier = Modifier.weight(1f)
                            )
                            Caption(
                                text = if (retrying) "Обработка…" else itemStatus.label,
                                color = statusTint
                            )
                        }
                        Text(item.proposedAnswerText, style = MaterialTheme.typography.bodyLarge, color = c.text)
                        Text(
                            DelayedSubmitTimer.sanitizeUserMessage(item.explanation, "Объяснение готово."),
                            style = MaterialTheme.typography.bodySmall,
                            color = c.secondary
                        )
                        item.uncertaintyReason?.let { reason ->
                            Caption(DelayedSubmitTimer.sanitizeUserMessage(reason, "Проверьте ответ вручную."), color = c.amber)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AmoledPill("Изменить", containerColor = ElevatedSurface, contentColor = c.text) {
                                editing = item
                            }
                            AmoledPill(
                                label = if (retrying) "…" else "Повторить",
                                containerColor = PanelBlack,
                                contentColor = c.accent,
                                enabled = !retrying && !runState.isRunning
                            ) {
                                onRetryQuestion(item.questionId)
                            }
                            AmoledPill("К вопросу", containerColor = PanelBlack, contentColor = c.secondary) {
                                onOpenQuestion(item.questionIndex)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Box(Modifier.fillMaxWidth().height(0.5.dp).background(Hairline))
                    }
                }
            } else if (!runState.isRunning && runState.stage == DigitalAiStage.IDLE) {
                item("empty") {
                    AmoledPill(
                        label = "Запустить разбор",
                        modifier = Modifier.fillMaxWidth(),
                        containerColor = c.green,
                        contentColor = c.onAccent,
                        onClick = onStartOrRetryAll
                    )
                }
            }
        }

        // Bottom pinned controls
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(Hairline))
        Column(
            Modifier
                .fillMaxWidth()
                .background(PanelBlack)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (runState.isRunning) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AmoledPill(
                        label = "Остановить",
                        modifier = Modifier.weight(1f),
                        containerColor = c.red.copy(alpha = 0.14f),
                        contentColor = c.red,
                        onClick = onStop
                    )
                    AmoledPill(
                        label = "К вопросам",
                        modifier = Modifier.weight(1f),
                        containerColor = ElevatedSurface,
                        contentColor = c.text,
                        onClick = onReturnToSolo
                    )
                }
            } else if (result != null && result.analyses.isNotEmpty()) {
                if (hasProblemQuestions) {
                    AmoledPill(
                        label = "Повторить проблемные",
                        modifier = Modifier.fillMaxWidth(),
                        containerColor = c.accent.copy(alpha = 0.16f),
                        contentColor = c.accent,
                        onClick = onRetryProblemQuestions
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AmoledPill(
                        label = "В черновики",
                        modifier = Modifier.weight(1f),
                        containerColor = ElevatedSurface,
                        contentColor = c.accent,
                        onClick = onApplyDrafts
                    )
                    val submitLabel = when {
                        isDelayActive -> "Через ${DelayedSubmitTimer.formatRemainingMillis(remainingDelayMs)}"
                        assignment.sourceKind == DigitalSourceKind.MESH_LIVE -> "Отправить"
                        else -> "Подтвердить"
                    }
                    AmoledPill(
                        label = submitLabel,
                        modifier = Modifier.weight(1f),
                        containerColor = if (allReady) c.green else ElevatedSurface,
                        contentColor = if (allReady) c.onAccent else c.text,
                        enabled = !isDelayActive && effectiveRunState.completedCount > 0,
                        onClick = onConfirmSubmit
                    )
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AmoledPill(
                        label = "Повторить",
                        modifier = Modifier.weight(1f),
                        containerColor = c.accent,
                        contentColor = c.onAccent,
                        onClick = onStartOrRetryAll
                    )
                    AmoledPill(
                        label = "Самостоятельно",
                        modifier = Modifier.weight(1f),
                        containerColor = ElevatedSurface,
                        contentColor = c.text,
                        onClick = onReturnToSolo
                    )
                }
            }
        }
    }

    if (showDelayEditor) {
        DelayedSubmitSheet(
            initialDurationSeconds = if (delayedSubmitDurationSeconds > 0) delayedSubmitDurationSeconds else lastDelayDurationSeconds,
            onSetDelay = { sec ->
                showDelayEditor = false
                onSetDelayDuration(sec)
            },
            onWithoutDelay = {
                showDelayEditor = false
                onCancelDelayTimer()
            },
            dismiss = { showDelayEditor = false }
        )
    }

    editing?.let { current ->
        TypedAnswerEditDialog(
            question = assignment.questions.firstOrNull { it.id == current.questionId },
            current = current,
            onSave = { text, typed ->
                onEditAnswer(current.questionId, text, typed)
                editing = null
            },
            onDismiss = { editing = null }
        )
    }
}

@Composable
private fun TypedAnswerEditDialog(
    question: DigitalQuestion?,
    current: DigitalQuestionAnalysis,
    onSave: (String, DigitalAnswer) -> Unit,
    onDismiss: () -> Unit
) {
    val c = LocalFlow.current
    var text by rememberSaveable(current.questionId) { mutableStateOf(current.proposedAnswerText) }
    var selectedSingle by remember(current.questionId) {
        mutableStateOf((current.proposedAnswer as? DigitalAnswer.SingleChoice)?.optionId.orEmpty())
    }
    var selectedMulti by remember(current.questionId) {
        mutableStateOf((current.proposedAnswer as? DigitalAnswer.MultiChoice)?.optionIds.orEmpty())
    }

    val isComplexStructured = question?.type in setOf(
        DigitalQuestionType.MATCHING,
        DigitalQuestionType.ORDERING,
        DigitalQuestionType.GROUPS,
        DigitalQuestionType.TABLE_INPUT,
        DigitalQuestionType.GRID_INPUT,
        DigitalQuestionType.INLINE_CHOICE,
        DigitalQuestionType.FILL_BLANKS
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ElevatedSurface,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                "Вопрос ${current.questionIndex + 1}",
                style = MaterialTheme.typography.titleMedium,
                color = c.text
            )
        },
        text = {
            when {
                isComplexStructured -> {
                    Text(
                        "Этот тип задания требует структурированного выбора. Откройте его через «К вопросу», чтобы изменить ответ без потери формата.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.secondary
                    )
                }
                question?.type == DigitalQuestionType.SINGLE_CHOICE && question.options.isNotEmpty() -> {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        question.options.forEach { opt ->
                            val picked = opt.id == selectedSingle
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (picked) c.accent.copy(alpha = 0.16f) else RowSurface)
                                    .springClickable { selectedSingle = opt.id }
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(opt.text, color = if (picked) c.accent else c.text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                question?.type == DigitalQuestionType.MULTI_CHOICE && question.options.isNotEmpty() -> {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        question.options.forEach { opt ->
                            val picked = opt.id in selectedMulti
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (picked) c.accent.copy(alpha = 0.16f) else RowSurface)
                                    .springClickable {
                                        selectedMulti = if (picked) selectedMulti - opt.id else selectedMulti + opt.id
                                    }
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(opt.text, color = if (picked) c.accent else c.text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                else -> {
                    AmoledTextField(
                        value = text,
                        onValueChange = { text = it },
                        placeholder = "Введите ответ…",
                        keyboardType = if (question?.type == DigitalQuestionType.NUMERIC_INPUT) KeyboardType.Decimal else KeyboardType.Text
                    )
                }
            }
        },
        confirmButton = {
            if (!isComplexStructured) {
                AmoledPill("Сохранить", containerColor = c.accent, contentColor = c.onAccent) {
                    when {
                        question?.type == DigitalQuestionType.SINGLE_CHOICE && selectedSingle.isNotBlank() -> {
                            val label = question.options.firstOrNull { it.id == selectedSingle }?.text ?: selectedSingle
                            onSave(label, DigitalAnswer.SingleChoice(selectedSingle))
                        }
                        question?.type == DigitalQuestionType.MULTI_CHOICE && selectedMulti.isNotEmpty() -> {
                            val label = question.options.filter { it.id in selectedMulti }.joinToString(", ") { it.text }
                            onSave(label, DigitalAnswer.MultiChoice(selectedMulti))
                        }
                        question?.type == DigitalQuestionType.NUMERIC_INPUT -> onSave(text, DigitalAnswer.Numeric(text))
                        question?.type == DigitalQuestionType.MATH_EXPRESSION -> onSave(text, DigitalAnswer.MathExpr(text))
                        else -> onSave(text, DigitalAnswer.Text(text))
                    }
                }
            }
        },
        dismissButton = {
            AmoledPill(if (isComplexStructured) "Понятно" else "Отмена", containerColor = RowSurface, contentColor = c.secondary, onClick = onDismiss)
        }
    )
}

@Composable
private fun DigitalOfficialResultScreen(
    assignment: DigitalAssignment,
    official: DigitalOfficialAttemptSummary?,
    onRetryHistory: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    Column(Modifier.fillMaxSize().background(PanelBlack)) {
        MinimalDigitalTopBar(
            activeMode = DigitalExecutionMode.SOLO,
            counter = "Результат МЭШ",
            onSwitchMode = {},
            showModeButton = false,
            onClose = back
        )
        if (official == null) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Результат ещё не доступен", style = MaterialTheme.typography.titleMedium, color = c.text)
                Caption("Сервер МЭШ ещё обрабатывает попытку.", color = c.secondary)
                AmoledPill("Обновить историю", containerColor = c.accent, contentColor = c.onAccent, onClick = onRetryHistory)
            }
            return@Column
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item("header") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(assignment.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium, color = c.text)
                    Caption("Официальные данные МЭШ", color = c.green)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(RowSurface)
                            .padding(vertical = 14.dp, horizontal = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        MetricCell("Баллы", official.scoreText ?: "—", c.green)
                        MetricCell("Время", official.durationText ?: "—")
                        MetricCell("Верно", official.amountCorrect?.toString() ?: "—")
                    }
                    official.completedAt?.let { Caption("Завершено: $it", color = c.tertiary) }
                }
            }
            items(official.tasks, key = { it.taskId }) { task ->
                val statusColor = when {
                    task.awaitingReview -> c.amber
                    task.status.equals("CORRECT", true) -> c.green
                    task.status.equals("PARTIALLY_CORRECT", true) -> c.amber
                    task.status.equals("INCORRECT", true) || task.status.equals("WRONG", true) -> c.red
                    else -> c.secondary
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(RowSurface)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Вопрос ${task.number}", style = MaterialTheme.typography.titleSmall, color = c.text, modifier = Modifier.weight(1f))
                        task.scoreText?.let { Caption(it, color = statusColor) }
                    }
                    if (task.promptPreview.isNotBlank()) Caption(task.promptPreview, color = c.secondary)
                    if (task.userAnswerText.isNotBlank()) Caption("Ваш ответ: ${task.userAnswerText}", color = c.text)
                    if (task.correctAnswerText.isNotBlank()) Caption("Верный ответ: ${task.correctAnswerText}", color = c.green)
                    if (task.awaitingReview) Caption("Ожидает проверки преподавателем", color = c.amber)
                    if (task.feedbackText.isNotBlank()) Caption(task.feedbackText, color = c.secondary)
                }
            }
        }
    }
}

@Composable
internal fun OfficialLinkOnlyBody(
    assignment: DigitalAssignment,
    loadState: DigitalMaterialLoadState = DigitalMaterialLoadState.UNSUPPORTED_FORMAT,
    loadMessage: String = "",
    serverBusy: Boolean = false,
    hintBusy: Boolean,
    hintError: String?,
    adHocResponse: String?,
    onRetryLoad: () -> Unit = {},
    onOpenEmbeddedWeb: (String) -> Unit,
    onOpenBrowser: (String) -> Unit,
    onOpenOfficialSummary: (() -> Unit)?,
    onAskAdHoc: (String) -> Unit
) {
    val c = LocalFlow.current
    var pastedQuestion by rememberSaveable { mutableStateOf("") }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(assignment.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Medium, color = c.text)
            val meta = buildList {
                assignment.dueEpochDay?.let { add("до ${dateLabel(LocalDate.ofEpochDay(it))}") }
                assignment.declaredQuestionCount?.let { add("$it ${_questionWord(it)}") }
                assignment.declaredResultPercent?.let { add("$it%") }
            }
            if (meta.isNotEmpty()) Caption(meta.joinToString(" · "), color = c.secondary)
        }

        val isInformational = app.schoolflow.digital.engine.CdzNormalizer.isInformationalStudyMaterial(
            statusText = assignment.officialStatusText,
            url = assignment.officialUrl,
            challengeId = assignment.challengeId,
            isFizikonExternal = assignment.isFizikonExternal
        ) || assignment.providerNote.startsWith("Учебный материал")
        val cardMessage = when {
            isInformational && (loadMessage.isBlank() || loadMessage.contains("нет интерактивных вопросов", ignoreCase = true)) ->
                "Этот материал предназначен для изучения. Интерактивный тест отсутствует."
            else -> loadMessage.ifBlank { assignment.providerNote }
        }
        app.schoolflow.digital.engine.CdzStatusCard(
            loadState = loadState,
            message = cardMessage,
            isInformational = isInformational
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val webPrimary = isInformational || loadState == DigitalMaterialLoadState.UNSUPPORTED_FORMAT
            if (loadState != DigitalMaterialLoadState.LOADING && !isInformational) {
                AmoledPill(
                    label = if (serverBusy) "Загрузка…" else "Повторить загрузку",
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = if (webPrimary) ElevatedSurface else c.accent,
                    contentColor = if (webPrimary) c.text else c.onAccent,
                    enabled = !serverBusy,
                    onClick = onRetryLoad
                )
            }
            if (DigitalAssignmentValidator.isSafeHttpsUrl(assignment.officialUrl)) {
                if (DigitalEducationFlags.IN_APP_WEBVIEW_ENABLED && DigitalAssignmentValidator.isAllowedEducationalUrl(assignment.officialUrl)) {
                    AmoledPill(
                        label = "Открыть в SchoolFlow",
                        modifier = Modifier.fillMaxWidth(),
                        containerColor = if (webPrimary) c.accent else RowSurface,
                        contentColor = if (webPrimary) c.onAccent else c.text
                    ) { onOpenEmbeddedWeb(assignment.officialUrl) }
                }
                AmoledPill(
                    label = "Открыть официальный ресурс",
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = RowSurface,
                    contentColor = c.text
                ) { onOpenBrowser(assignment.officialUrl) }
            }
            onOpenOfficialSummary?.let { openRes ->
                AmoledPill(
                    label = "Официальный результат",
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = RowSurface,
                    contentColor = c.green,
                    onClick = openRes
                )
            }
        }

        if (DigitalEducationFlags.AI_HINTS_ENABLED) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Разбор вопроса с ИИ", color = c.secondary)
                AmoledTextField(
                    value = pastedQuestion,
                    onValueChange = { pastedQuestion = it },
                    placeholder = "Вставьте текст вопроса…",
                    singleLine = false,
                    minLines = 3
                )
                AmoledPill(
                    label = if (hintBusy) "Анализируем…" else "Разобрать",
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = ElevatedSurface,
                    contentColor = c.accent,
                    enabled = !hintBusy && pastedQuestion.isNotBlank()
                ) { onAskAdHoc(pastedQuestion) }
                hintError?.let { Caption(it, color = c.red) }
                adHocResponse?.let { reply ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(RowSurface)
                            .padding(14.dp)
                    ) {
                        Text(reply, style = MaterialTheme.typography.bodyMedium, color = c.text)
                    }
                }
            }
        }
    }
}

@Composable
private fun DigitalHintsSheet(
    question: DigitalQuestion,
    history: List<DigitalHintEntry>,
    busy: Boolean,
    error: String?,
    onRequest: (HintAction, HintDifficulty, String) -> Unit,
    close: () -> Unit
) {
    val c = LocalFlow.current
    var difficulty by rememberSaveable { mutableStateOf(HintDifficulty.STANDARD) }
    var customNote by rememberSaveable { mutableStateOf("") }

    FlowSheet(title = "Подсказка ИИ", subtitle = question.prompt.take(100), close = close) {
        Choices(HintDifficulty.entries, difficulty, { it.label }) { difficulty = it }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HintAction.entries.forEach { action ->
                AmoledPill(
                    label = action.label,
                    containerColor = RowSurface,
                    contentColor = c.accent,
                    enabled = !busy
                ) { onRequest(action, difficulty, customNote) }
            }
        }

        AmoledTextField(
            value = customNote,
            onValueChange = { customNote = it },
            placeholder = "Свой вопрос по заданию…",
            singleLine = false,
            minLines = 2
        )
        if (busy) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), color = c.accent, strokeWidth = 2.dp)
                Caption("Готовим подсказку…")
            }
        }
        error?.let { Caption(it, color = c.red) }
        history.asReversed().forEach { entry ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(RowSurface)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Caption("${entry.action.label} · ${entry.difficulty.label}", color = c.accent)
                Text(entry.responseText, style = MaterialTheme.typography.bodyMedium, color = c.text)
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SafeEducationalWebViewDialog(
    title: String,
    initialUrl: String,
    onOpenExternal: (String) -> Unit,
    close: () -> Unit
) {
    val c = LocalFlow.current
    var blockedExternalUrl by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(Modifier.fillMaxSize().background(PanelBlack).systemBarsPadding()) {
            MinimalDigitalTopBar(
                activeMode = DigitalExecutionMode.SOLO,
                counter = title.take(24),
                onSwitchMode = {},
                showModeButton = false,
                onClose = close
            )
            blockedExternalUrl?.let { blocked ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(RowSurface)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Caption("Внешняя ссылка открывается отдельно", Modifier.weight(1f), color = c.amber)
                    AmoledPill("Открыть", containerColor = ElevatedSurface, contentColor = c.accent) {
                        onOpenExternal(blocked)
                        blockedExternalUrl = null
                    }
                }
            }
            if (DigitalAssignmentValidator.isAllowedEducationalUrl(initialUrl)) {
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.setSupportMultipleWindows(false)
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val target = request?.url?.toString().orEmpty()
                                    return if (DigitalAssignmentValidator.isAllowedEducationalUrl(target)) {
                                        false
                                    } else {
                                        if (DigitalAssignmentValidator.isSafeHttpsUrl(target)) {
                                            blockedExternalUrl = target
                                        }
                                        true
                                    }
                                }
                            }
                            loadUrl(initialUrl)
                        }
                    },
                    onRelease = { wv ->
                        runCatching {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            wv.clearHistory()
                            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                            wv.webViewClient = WebViewClient()
                            wv.webChromeClient = null
                            wv.removeAllViews()
                            wv.destroy()
                        }
                    }
                )
            } else {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Ссылка открывается во внешнем браузере", color = c.text, style = MaterialTheme.typography.titleMedium)
                        AmoledPill("Открыть официально", containerColor = c.accent, contentColor = c.onAccent) {
                            onOpenExternal(initialUrl)
                        }
                    }
                }
            }
        }
    }
}
