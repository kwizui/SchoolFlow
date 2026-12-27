package app.schoolflow.ui

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.R
import app.schoolflow.ai.AiViewModel
import app.schoolflow.copyText
import app.schoolflow.data.*
import app.schoolflow.diary.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * First-launch onboarding screen in pure SchoolFlow AMOLED Minimalistic style.
 * Offers МЭШ sign-in, manual setup, or skip.
 */
@Composable
internal fun InitialOnboardingScreen(
    aiVm: AiViewModel,
    onStartManualSetup: () -> Unit,
    onCompleted: () -> Unit,
    onSkip: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    var showMeshAuthSheet by rememberSaveable { mutableStateOf(false) }
    var completionDispatched by rememberSaveable { mutableStateOf(false) }
    val diaryState by aiVm.diaryState.collectAsStateWithLifecycle()
    val dispatchCompletion: () -> Unit = {
        if (!completionDispatched) {
            completionDispatched = true
            showMeshAuthSheet = false
            aiVm.resetDiaryAuthFlowState()
            onCompleted()
        }
    }
    LaunchedEffect(diaryState.authFlowState, showMeshAuthSheet) {
        val state = diaryState.authFlowState
        if (!showMeshAuthSheet && state is DiaryAuthFlowState.Connected && state.providerId == DiaryProviderId.MESH) {
            dispatchCompletion()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        FlowPage(Modifier.weight(1f)) {
            item("hero") {
                Column(
                    Modifier.padding(top = FlowSpace.gutter),
                    verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
                ) {
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(c.accent.copy(alpha = 0.14f))
                            .border(1.dp, c.accent.copy(alpha = 0.45f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        FlowIcon(Glyph.CALENDAR, c.accent, Modifier.size(24.dp))
                    }
                    FlowTitle(
                        "Добро пожаловать в SchoolFlow",
                        "Войдите через МЭШ для загрузки расписания, оценок и заданий"
                    )
                }
            }

            item("options") {
                OnboardingOptionCard(
                    icon = Glyph.BOOK,
                    title = "Войти через МЭШ",
                    subtitle = "Расписание, оценки и задания",
                    accent = true,
                    enabled = true
                ) {
                    haptics.tap()
                    aiVm.resetDiaryAuthFlowState()
                    showMeshAuthSheet = true
                }
            }

            item("manual-shortcut") {
                Column(
                    Modifier.fillMaxWidth().padding(top = FlowSpace.small),
                    verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
                ) {
                    TextButton(
                        onClick = {
                            haptics.tap()
                            onStartManualSetup()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(copyText(R.string.setup_start))
                    }
                    TextButton(
                        onClick = {
                            haptics.tap()
                            onSkip()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Пропустить")
                    }
                }
            }
        }
    }

    if (showMeshAuthSheet) {
        MeshAuthSheet(
            aiVm = aiVm,
            autoStartBrowser = true,
            onAuthenticated = {
                dispatchCompletion()
            },
            dismiss = {
                showMeshAuthSheet = false
                aiVm.resetDiaryAuthFlowState()
            }
        )
    }
}

@Composable
private fun OnboardingOptionCard(
    icon: Glyph,
    title: String,
    subtitle: String,
    accent: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    val borderColor = if (accent) c.accent.copy(alpha = 0.6f) else c.line
    Panel(
        Modifier
            .border(1.dp, borderColor, FlowShape.card)
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (accent) c.accent.copy(alpha = 0.16f) else c.raised)
                    .border(1.dp, borderColor, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                FlowIcon(icon, if (accent) c.accent else c.text, Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = c.text)
                Caption(subtitle)
            }
            FlowIcon(Glyph.NEXT, c.secondary, Modifier.size(18.dp))
        }
    }
}

/**
 * Modal AMOLED sheet for SchoolFlow native login & password authentication.
 * Explicitly restricted to SchoolFlow accounts (never collects external МЭШ/ЕСИА passwords).
 */
@Composable
internal fun SkullFlowPasswordAuthSheet(
    aiVm: AiViewModel,
    dismiss: () -> Unit,
    onAuthenticated: () -> Unit
) {
    val c = LocalFlow.current
    var registerMode by rememberSaveable { mutableStateOf(false) }
    var login by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    FlowSheet(
        title = if (registerMode) "Регистрация в SchoolFlow" else "Вход в SchoolFlow",
        close = dismiss
    ) {
        Quiet(
            "Используйте логин или e-mail и пароль вашего аккаунта SchoolFlow."
        )
        UnifiedSlidingSegmentedControl(listOf(false, true), registerMode, { registerMode = it; errorMsg = null }) { register, _ ->
            SegmentLabel(if (register) "Создать аккаунт" else "Вход")
        }
        Field("логин или e-mail", login, { login = it; errorMsg = null })
        if (registerMode) {
            Field("Имя (необязательно)", displayName, { displayName = it })
        }
        OutlinedTextField(
            value = password,
            onValueChange = { password = it; errorMsg = null },
            label = { Text(if (registerMode) "Пароль (от 8 символов)" else "Пароль") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            shape = FlowShape.control,
            colors = flowTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        errorMsg?.let { err ->
            Text(err, style = MaterialTheme.typography.bodyMedium, color = c.red)
        }
        MainButton(
            label = when {
                busy -> "Выполняется вход…"
                registerMode -> "Создать аккаунт SchoolFlow"
                else -> "Войти в SchoolFlow"
            },
            enabled = !busy && login.trim().length >= 3 && (if (registerMode) password.length >= 8 else password.isNotEmpty())
        ) {
            busy = true
            errorMsg = null
            if (registerMode) {
                aiVm.registerWithSkullFlowPassword(login, password, displayName) { err ->
                    busy = false
                    if (err != null) errorMsg = err else onAuthenticated()
                }
            } else {
                aiVm.signInWithSkullFlowPassword(login, password) { err ->
                    busy = false
                    if (err != null) errorMsg = err else onAuthenticated()
                }
            }
        }
    }
}

@Composable
private fun DiaryAccessUnavailableSheet(
    info: DiaryAuthPreparation.NotConfigured,
    busy: Boolean,
    onImportFile: () -> Unit,
    onLoadDemo: () -> Unit,
    onOpenPortal: () -> Unit,
    onManualSetup: () -> Unit,
    dismiss: () -> Unit
) {
    val c = LocalFlow.current
    FlowSheet(
        title = "${info.providerId.displayName} — требуется официальный доступ",
        close = dismiss
    ) {
        Panel {
            Caption("Ограничение оператора сервиса", color = c.amber)
            Quiet(info.reason)
        }
        MainButton(
            label = if (busy) "Импорт…" else "Импортировать файл (JSON / CSV)",
            enabled = !busy,
            onClick = onImportFile
        )
        TextButton(onLoadDemo, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("Проверить на синтетических данных (MockProvider)")
        }
        TextButton(onManualSetup, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("Настроить расписание вручную")
        }
        if (info.officialPortalUrl.isNotBlank()) {
            TextButton(onOpenPortal, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("Открыть официальный сайт сервиса →")
            }
        }
    }
}

/**
 * Dedicated screen for connecting МЭШ, controlling sync and notifications,
 * viewing imported final grades / attendance / materials, and removing diary data.
 */
@Composable
internal fun SchoolAccountsScreen(
    aiVm: AiViewModel,
    openManualSetup: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val diary by aiVm.diaryState.collectAsStateWithLifecycle()
    val meshAccounts = remember(diary.accounts) {
        diary.accounts.filter { it.providerId == DiaryProviderId.MESH.wireId }
    }
    var deletingAccount by remember { mutableStateOf<DiaryAccountEntity?>(null) }
    var showMeshAuthSheet by rememberSaveable { mutableStateOf(false) }

    FlowPage {
        item("hdr") {
            FlowTitle(
                "Школьный аккаунт",
                "Вход через МЭШ и синхронизация",
                back = back
            )
        }

        if (diary.isRefreshingSession || diary.sessionState is DiarySessionState.RefreshingSession) {
            item("session-refreshing") {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = c.accent)
                        Text("Обновление сессии…", style = MaterialTheme.typography.titleSmall, color = c.text)
                    }
                }
            }
        }

        val tempUnavailable = diary.sessionState as? DiarySessionState.TemporarilyUnavailable
        if (tempUnavailable != null && meshAccounts.isNotEmpty()) {
            item("session-temp-unavailable") {
                Panel {
                    Text(
                        if (tempUnavailable.isOffline) "Нет подключения к интернету"
                        else if (tempUnavailable.isRateLimited) "Временное ограничение запросов МЭШ"
                        else "МЭШ временно недоступен",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = c.amber
                    )
                    Quiet("${tempUnavailable.reason} Сохранённые данные аккаунта доступны офлайн.")
                }
            }
        }

        if (diary.authFlowState !is DiaryAuthFlowState.Idle) {
            item("auth-flow-card") {
                DiaryAuthStatusCard(
                    state = diary.authFlowState,
                    onRetry = {
                        aiVm.resetDiaryAuthFlowState()
                        showMeshAuthSheet = true
                    },
                    onContinueAfterConnected = { aiVm.resetDiaryAuthFlowState() },
                    onCancel = { aiVm.cancelDiaryAuthorization() },
                    onDismiss = { aiVm.resetDiaryAuthFlowState() }
                )
            }
        }

        val hasTempOfflineCard = tempUnavailable != null && meshAccounts.isNotEmpty()
        item("banner") {
            val effectiveBanner = diary.lastBannerMessage?.takeUnless { msg ->
                hasTempOfflineCard && diary.isBannerError && (
                    msg.contains("интернет", ignoreCase = true) ||
                        msg.contains("сети", ignoreCase = true) ||
                        msg.contains("недоступен", ignoreCase = true)
                    )
            }
            var lastBanner by remember { mutableStateOf(effectiveBanner) }
            SideEffect { if (effectiveBanner != null) lastBanner = effectiveBanner }
            LaunchedEffect(effectiveBanner, diary.isBannerError) {
                if (effectiveBanner != null && !diary.isBannerError) {
                    kotlinx.coroutines.delay(5_000L)
                    aiVm.clearDiaryBanner()
                }
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = effectiveBanner != null,
                enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) +
                    androidx.compose.animation.expandVertically(androidx.compose.animation.core.tween(240)),
                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180)) +
                    androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(220))
            ) {
                val msg = effectiveBanner ?: lastBanner ?: return@AnimatedVisibility
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF000000))
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (diary.isBannerError) c.red else c.green,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton({ aiVm.clearDiaryBanner() }) { Text("ОК") }
                }
            }
        }

        // 1. Connected МЭШ Account(s)
        if (meshAccounts.isNotEmpty()) {
            item("connected-hdr") { Section("Подключённый профиль") }
            meshAccounts.forEach { acc ->
                item("acc-${acc.id}") {
                    val isSyncing = acc.id in diary.syncingAccountIds
                    val isExpired = acc.lastSyncStatus == DiarySyncCoordinator.STATUS_SESSION_EXPIRED
                    val lastSyncLabel = remember(acc.lastSyncedAtMs) {
                        if (acc.lastSyncedAtMs > 0L) {
                            Instant.ofEpochMilli(acc.lastSyncedAtMs)
                                .atZone(ZoneId.systemDefault())
                                .format(DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm"))
                        } else "Не выполнялась"
                    }
                    val cardBorder = if (isExpired) c.amber.copy(alpha = 0.7f) else c.accent.copy(alpha = 0.5f)
                    Panel(Modifier.border(1.dp, cardBorder, FlowShape.card)) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(acc.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            val meta = listOf(acc.className, acc.schoolName).filter { it.isNotBlank() }.joinToString(" · ")
                            if (meta.isNotBlank()) Caption(meta)
                        }
                        Caption("Обновлено: $lastSyncLabel")
                        acc.lastSyncError?.takeIf { err ->
                            err.isNotBlank() && !(hasTempOfflineCard && (
                                err.contains("интернет", ignoreCase = true) ||
                                    err.contains("сети", ignoreCase = true) ||
                                    err.contains("недоступен", ignoreCase = true)
                                ))
                        }?.let { err ->
                            Caption(
                                text = err,
                                color = if (isExpired) c.amber else c.red
                            )
                        }

                        SwitchLine(
                            label = "Фоновая синхронизация",
                            checked = acc.autoSyncEnabled,
                            toggle = { aiVm.updateDiaryAccountPreferences(acc.id, autoSync = it) }
                        )
                        SwitchLine(
                            label = "Уведомления об оценках",
                            checked = acc.notifyGrades,
                            toggle = { aiVm.updateDiaryAccountPreferences(acc.id, notifyGrades = it) }
                        )
                        SwitchLine(
                            label = "Уведомления о заданиях",
                            checked = acc.notifyHomework,
                            toggle = { aiVm.updateDiaryAccountPreferences(acc.id, notifyHomework = it) }
                        )

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                            if (isExpired) {
                                Box(Modifier.weight(1f)) {
                                    MainButton(
                                        label = "Войти снова",
                                        enabled = !isSyncing
                                    ) {
                                        aiVm.resetDiaryAuthFlowState()
                                        showMeshAuthSheet = true
                                    }
                                }
                            } else {
                                Box(Modifier.weight(1f)) {
                                    MainButton(
                                        label = if (isSyncing) "Синхронизация…" else "Синхронизировать сейчас",
                                        enabled = !isSyncing
                                    ) {
                                        aiVm.syncDiaryAccount(acc.id)
                                    }
                                }
                            }
                            TextButton(
                                onClick = { deletingAccount = acc },
                                enabled = !isSyncing,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Выйти и удалить", color = c.red)
                            }
                        }
                    }
                }
            }
        } else {
            item("mesh-connect") {
                Panel {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("МЭШ", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Caption("Расписание, оценки и задания")
                    }
                    MainButton(label = "Войти через МЭШ") {
                        aiVm.resetDiaryAuthFlowState()
                        showMeshAuthSheet = true
                    }
                }
            }
        }
    }

    deletingAccount?.let { acc ->
        Confirm(
            title = "Удалить данные МЭШ?",
            text = "Расписание, оценки, задания и сессия профиля «${acc.displayName}» будут удалены с устройства.",
            positive = "Удалить",
            dismiss = { deletingAccount = null }
        ) {
            deletingAccount = null
            aiVm.deleteDiaryImportedData(acc.id, removeAccount = true)
        }
    }

    if (showMeshAuthSheet) {
        MeshAuthSheet(
            aiVm = aiVm,
            autoStartBrowser = true,
            onAuthenticated = {
                showMeshAuthSheet = false
                aiVm.resetDiaryAuthFlowState()
            },
            dismiss = {
                showMeshAuthSheet = false
                aiVm.resetDiaryAuthFlowState()
            }
        )
    }
}

@Composable
internal fun PeriodFinalGradesSummaryPanel(records: List<PeriodFinalGradeEntity>) {
    val c = LocalFlow.current
    Panel {
        Section("Четвертные и годовые оценки", "${records.size}")
        records.take(12).forEach { rec ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(rec.subjectName, style = MaterialTheme.typography.titleSmall)
                    val avgText = rec.weightedAverage?.let { " · ср. ${score(it, 2)}" }.orEmpty()
                    Caption("${rec.periodName}$avgText")
                }
                rec.gradeValue?.let { GradeMark(it) }
            }
            FlowDivider()
        }
    }
}

@Composable
internal fun AttendanceSummaryPanel(records: List<AttendanceRecordEntity>) {
    val c = LocalFlow.current
    Panel {
        Section("Посещаемость", "${records.size}")
        records.take(8).forEach { rec ->
            val dateStr = runCatching {
                LocalDate.ofEpochDay(rec.epochDay).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
            }.getOrDefault("")
            val (statusText, statusColor) = when (rec.status) {
                AttendanceStatus.PRESENT.name -> "Присутствовал" to c.green
                AttendanceStatus.LATE.name -> "Опоздание" to c.amber
                AttendanceStatus.EXCUSED.name -> "Уваж. причина" to c.accent
                AttendanceStatus.PLANNED.name -> "Н · Запланировано" to c.amber
                else -> "Н · Отсутствие" to c.red
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (rec.subjectName.isNotBlank()) "$dateStr · ${rec.subjectName}" else dateStr,
                        style = MaterialTheme.typography.titleSmall
                    )
                    val timeSpan = listOf(rec.arrivalTime, rec.departureTime).filter { it.isNotBlank() }.joinToString("–")
                    val detail = listOf(timeSpan, rec.reason).filter { it.isNotBlank() }.joinToString(" · ")
                    if (detail.isNotBlank()) Caption(detail)
                }
                Tag(statusText, statusColor)
            }
            FlowDivider()
        }
    }
}

@Composable
internal fun StudyMaterialsSummaryPanel(records: List<StudyMaterialEntity>) {
    val c = LocalFlow.current
    val context = LocalContext.current
    Panel {
        Section("ЦДЗ и учебные материалы", "${records.size}")
        records.take(10).forEach { mat ->
            val isCdz = mat.materialType == StudyMaterialType.CDZ.name || mat.materialType == StudyMaterialType.TEST.name
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = mat.url.startsWith("http")) {
                        DiaryCustomTabsLauncher.openOfficialPage(context, mat.url)
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(mat.title, style = MaterialTheme.typography.titleSmall)
                    val sub = listOf(mat.subjectName, mat.status).filter { it.isNotBlank() }.joinToString(" · ")
                    if (sub.isNotBlank()) Caption(sub)
                }
                Tag(if (isCdz) "ЦДЗ" else "Материал", if (isCdz) c.accent else c.secondary)
            }
            FlowDivider()
        }
    }
}

@Composable
internal fun DiaryAuthStatusCard(
    state: DiaryAuthFlowState,
    onRetry: () -> Unit,
    onContinueAfterConnected: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    val c = LocalFlow.current
    when (state) {
        DiaryAuthFlowState.Idle -> Unit

        is DiaryAuthFlowState.Authorizing -> {
            Panel {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = c.accent)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Вход в МЭШ", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.text)
                        Caption("Завершите вход в открывшемся окне")
                    }
                }
                TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                    Text("Отмена")
                }
            }
        }

        is DiaryAuthFlowState.ConnectingAccount -> {
            Panel {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = c.accent)
                    Text("Подключение…", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.text)
                }
            }
        }

        is DiaryAuthFlowState.InitialSyncing -> {
            Panel {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = c.accent)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Загрузка данных…", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.text)
                        Caption(state.accountDisplayName)
                    }
                }
            }
        }

        is DiaryAuthFlowState.Connected -> {
            Panel {
                Text("Подключено", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.green)
                Quiet("${state.displayName} · уроков: ${state.outcome.lessonsImported}, оценок: ${state.outcome.gradesAdded}, заданий: ${state.outcome.homeworkAdded}.")
                MainButton(label = "Готово", onClick = onContinueAfterConnected)
            }
        }

        is DiaryAuthFlowState.SessionExpired -> {
            Panel {
                Text("Сессия истекла", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.amber)
                Quiet("${state.accountDisplayName}. Войдите снова для обновления.")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    Box(Modifier.weight(1f)) {
                        MainButton(label = "Войти снова", onClick = onRetry)
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                        Text("Позже")
                    }
                }
            }
        }

        is DiaryAuthFlowState.AuthError -> {
            Panel {
                Text("Ошибка входа", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.red)
                Quiet(state.message)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    if (state.retryable) {
                        Box(Modifier.weight(1f)) {
                            MainButton(label = "Повторить", onClick = onRetry)
                        }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                        Text("Скрыть")
                    }
                }
            }
        }

        is DiaryAuthFlowState.OAuthNotConfigured -> {
            Panel {
                Text("Ошибка входа", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.amber)
                Quiet(state.reason)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    Box(Modifier.weight(1f)) {
                        MainButton(label = "Повторить", onClick = onRetry)
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                        Text("Скрыть")
                    }
                }
            }
        }
    }
}

/**
 * Non-destructive re-authentication sheet surfaced when a МЭШ session expires.
 */
@Composable
internal fun DiarySessionExpiredSheet(
    state: DiaryAuthFlowState.SessionExpired,
    onReAuth: () -> Unit,
    onOpenAccounts: () -> Unit,
    dismiss: () -> Unit
) {
    val c = LocalFlow.current
    FlowSheet(title = "Сессия МЭШ истекла", close = dismiss) {
        Quiet("${state.accountDisplayName}. Войдите снова, чтобы обновить расписание, оценки и задания.")
        MainButton(label = "Войти через МЭШ", onClick = onReAuth)
        TextButton(onClick = onOpenAccounts, modifier = Modifier.fillMaxWidth()) {
            Text("Школьный аккаунт")
        }
        TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth()) {
            Text("Позже")
        }
    }
}

private fun resolveFileName(context: android.content.Context, uri: Uri): String {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Импорт дневника"
}
