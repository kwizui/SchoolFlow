package app.schoolflow.ui

import app.schoolflow.ai.FREE_DAILY_CLOUD_LIMIT
import app.schoolflow.appVersionLabel
import app.schoolflow.BuildConfig

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.ai.*
import app.schoolflow.sync.MigrationPromptMode
import app.schoolflow.sync.MigrationResolutionChoice
import app.schoolflow.sync.SyncPhase
import app.schoolflow.sync.CloudSyncCategory
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.diary.DiarySessionState
import app.schoolflow.diary.DiarySyncCoordinator
import app.schoolflow.domain.isActiveMesh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun ExtendedAccessInfoScreen(
    aiVm: AiViewModel,
    openBetaAccess: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val settings by aiVm.settings.collectAsStateWithLifecycle()

    FlowPage {
        item("hdr") {
            FlowTitle(
                "Расширенные модели",
                "Дополнительные модели и индивидуальная настройка рассуждений",
                back = back
            )
        }

        item("badge") {
            Panel(hero = true) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                ) {
                    FlowIcon(Glyph.LOCK, c.accent, Modifier.size(18.dp))
                    Text("Доступно с тарифами Lite, Pro и Ultra", style = MaterialTheme.typography.titleMedium, color = c.accent)
                }
                Quiet(
                    "Войдите в аккаунт SchoolFlow для синхронизации и управления подпиской " +
                        "или активируйте ключ бета-тестирования."
                )
            }
        }

        item("included") {
            Panel {
                Section("Что входит в расширенный доступ")
                Quiet(
                    "• Выбор профилей OpenAI, Anthropic, Google и DeepSeek (GPT-6.2 Astra, Claude Fable 5.2, Gemini 4 Carbon, DeepSeek V4 Pro и др.).\n" +
                        "• История чатов ИИ с поиском, переименованием и группировкой по датам.\n" +
                        "• Расширенное контекстное окно без ограничения 24 000 токенов тарифа Free.\n" +
                        "• Индивидуальная настройка уровня рассуждений для каждого профиля.\n" +
                        "• AI-импорт расписания и домашних заданий по фото и скриншотам.\n" +
                        "• Повышенные или безлимитные квоты облачных запросов."
                )
            }
        }

        item("actions") {
            Panel {
                if (settings.isBetaPremiumLifetime) {
                    Caption("Доступ Beta Premium Lifetime уже активен на этом устройстве.", color = c.green)
                } else {
                    MainButton("Ввести ключ бета-тестирования") { openBetaAccess() }
                }
            }
        }
    }
}

@Composable
internal fun AiSettingsHubScreen(
    aiVm: AiViewModel,
    openAiChat: () -> Unit,
    openBetaAccess: () -> Unit,
    openModelCatalog: () -> Unit,
    openAccount: () -> Unit,
    openPromo: () -> Unit,
    back: () -> Unit
) {
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    val localQuota = settings.localQuotaStatus(schoolClock().toLocalDate())
    val activeProfile = remember(settings.selectedCloudProfileId, settings.hasExperimentalAccess) {
        aiVm.currentCloudProfile(settings)
    }
    val activeModeSummary = if (settings.useAutoMode || !settings.hasExperimentalAccess) {
        "Режим Auto · автоматически подстраивается под ваши задачи"
    } else {
        "Профиль · ${activeProfile.displayName} (${settings.reasoningLevel.label})"
    }
    val betaSubtitle = when {
        settings.hasDeveloperKeyAccess -> "Developer · безлимитный доступ"
        settings.isBetaTesterLifetime -> "${BetaAccessRegistry.LICENSE_STATUS_TITLE} · без суточного лимита"
        localQuota.isUnlimited -> "Расширенный доступ · без суточного лимита"
        else -> "Дневной лимит ИИ"
    }

    FlowPage {
        item("hdr") {
            FlowTitle(
                "Искусственный интеллект",
                "SchoolFlow AI 1.0 · режим Auto",
                back = back
            )
        }
        item("chat-and-models") {
            Section("Ассистент и режимы")
            Spacer(Modifier.height(FlowSpace.small))
            Column {
                AiHubLink(Glyph.BRAND_AUTO, "SchoolFlow AI 1.0", activeModeSummary, openAiChat)
                if (settings.hasExperimentalAccess) {
                    AiHubLink(
                        Glyph.SEARCH,
                        "Каталог моделей",
                        "OpenAI, Anthropic, Google, DeepSeek (${ModelRegistry.cloudProfiles.size})",
                        openModelCatalog
                    )
                }
            }
        }
        item("account-and-license") {
            Section("Доступ и лимиты")
            Spacer(Modifier.height(FlowSpace.small))
            Column {
                AiHubLink(Glyph.KEY, "Подписки и тарифы", betaSubtitle, openBetaAccess)
                AiHubLink(Glyph.USER, "Аккаунт", "Профиль и безопасность", openAccount)
                AiHubLink(Glyph.KEY, "Промокод", "Активация промокода в вашем аккаунте", openPromo)
            }
        }

    }
}

@Composable
private fun AiHubLink(glyph: Glyph, title: String, subtitle: String, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = FlowSpace.row)
            .clickable {
                haptics.tap()
                onClick()
            }
            .padding(vertical = FlowSpace.small),
        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SymbolTile(glyph)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Caption(subtitle)
        }
        FlowIcon(Glyph.NEXT, LocalFlow.current.secondary, Modifier.size(FlowSpace.icon))
    }
}

@Composable
internal fun AccountInitialsBadge(displayName: String, handle: String, sizeDp: Int = 40) {
    val c = LocalFlow.current
    val letters = displayName.trim()
        .split(Regex("\\s+"))
        .filter { it.isNotBlank() }
        .take(2)
        .joinToString("") { it.first().uppercaseChar().toString() }
        .ifBlank { handle.trim().removePrefix("@").take(2).uppercase() }
        .ifBlank { "SF" }
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(c.accent.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = letters,
            color = c.accent,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1
        )
    }
}

@Composable
internal fun AccountScreen(
    aiVm: AiViewModel,
    openSchoolAccounts: () -> Unit = {},
    back: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    val cloudProfile by aiVm.cloudProfile.collectAsStateWithLifecycle()
    val diary by aiVm.diaryState.collectAsStateWithLifecycle()
    val activeMeshAccounts = remember(settings.currentOwnerKey, diary.accounts) {
        diary.accounts.filter { it.isActiveMesh(settings.currentOwnerKey) }
    }

    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    var confirmLogoutAll by remember { mutableStateOf(false) }
    var confirmDeleteStep by remember { mutableIntStateOf(0) }
    var showAccountAuthSheet by rememberSaveable { mutableStateOf(false) }
    var authSheetRegisterInitial by rememberSaveable { mutableStateOf(true) }
    var showMeshAuthSheet by rememberSaveable { mutableStateOf(false) }
    var showSessionsSheet by remember { mutableStateOf(false) }
    var showChangePasswordSheet by remember { mutableStateOf(false) }
    var showEditProfileSheet by remember { mutableStateOf(false) }

    FlowPage {
        item("hdr") {
            FlowTitle("Аккаунт", back = back)
        }

        if (!settings.account.signedIn) {
            if (activeMeshAccounts.isNotEmpty()) {
                val primaryMesh = activeMeshAccounts.first()
                val meshExpired = primaryMesh.lastSyncStatus == DiarySyncCoordinator.STATUS_SESSION_EXPIRED ||
                    diary.sessionState is DiarySessionState.ReauthenticationRequired
                val meshTempUnavailable = diary.sessionState is DiarySessionState.TemporarilyUnavailable
                item("connected-mesh-account") {
                Panel(hero = meshExpired) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                        ) {
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(c.accent.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                FlowIcon(Glyph.BOOK, c.accent, Modifier.size(22.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(primaryMesh.displayName.ifBlank { "Профиль МЭШ" }, style = MaterialTheme.typography.titleMedium)
                                val meta = listOf(primaryMesh.className, primaryMesh.schoolName).filter { it.isNotBlank() }.joinToString(" · ")
                                if (meta.isNotBlank()) Caption(meta)
                                Caption(
                                    text = when {
                                        meshExpired -> "МЭШ · требуется повторный вход"
                                        meshTempUnavailable -> "МЭШ · сервер временно недоступен (офлайн-кэш активен)"
                                        else -> "МЭШ · сессия активна"
                                    },
                                    color = if (meshExpired || meshTempUnavailable) c.amber else c.green
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        MainButton(
                            label = "Управление школьным аккаунтом",
                            enabled = !busy,
                            onClick = openSchoolAccounts
                        )
                    }
                }
            }
            item("skullflow-account-signin") {
                Panel {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                    ) {
                        Box(
                            Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(c.raised),
                            contentAlignment = Alignment.Center
                        ) {
                            FlowIcon(Glyph.USER, c.accent, Modifier.size(22.dp))
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                if (activeMeshAccounts.isNotEmpty()) "Облачный аккаунт SchoolFlow" else "Аккаунт",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Caption(
                                if (activeMeshAccounts.isNotEmpty()) "Опционально: синхронизация чатов и общения"
                                else "Вход через МЭШ или SchoolFlow"
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (activeMeshAccounts.isEmpty()) {
                        MainButton(
                            label = "Войти через МЭШ",
                            enabled = !busy
                        ) {
                            statusMsg = null
                            aiVm.resetDiaryAuthFlowState()
                            showMeshAuthSheet = true
                        }
                    }
                    Button(
                        onClick = {
                            authSheetRegisterInitial = true
                            showAccountAuthSheet = true
                        },
                        enabled = !busy,
                        shape = FlowShape.control,
                        elevation = null,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = c.raised,
                            contentColor = c.text,
                            disabledContainerColor = c.surface,
                            disabledContentColor = c.tertiary
                        ),
                        modifier = Modifier.fillMaxWidth().heightIn(min = FlowSpace.touch)
                    ) {
                        Text("Создать аккаунт SchoolFlow")
                    }
                    TextButton(
                        onClick = {
                            authSheetRegisterInitial = false
                            showAccountAuthSheet = true
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("open_sf_login_btn")
                    ) {
                        Text("Войти по логину")
                    }
                    statusMsg?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodyMedium, color = if (isError) c.red else c.green)
                    }
                }
            }
        } else {
            val acc = settings.account
            val displayName = (cloudProfile?.displayName?.ifBlank { acc.displayName } ?: acc.displayName).ifBlank { "Пользователь SchoolFlow" }
            val handle = (cloudProfile?.username?.ifBlank { acc.username } ?: acc.username).trim().lowercase()
            val bioText = cloudProfile?.bio?.ifBlank { acc.bio } ?: acc.bio
            val email = cloudProfile?.email?.ifBlank { acc.email } ?: acc.email
            item("profile-header") {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                    ) {
                        AccountInitialsBadge(displayName, handle, sizeDp = 52)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(displayName, style = MaterialTheme.typography.titleLarge)
                            if (handle.isNotBlank()) Caption("@$handle", color = c.accent)
                            if (email.isNotBlank()) Caption(email)
                            cloudProfile?.recoveryEmail?.takeIf { it.isNotBlank() }?.let { Caption("Резервная почта · $it") }
                            if (bioText.isNotBlank()) Caption(bioText)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                        TextButton({ showEditProfileSheet = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (handle.isBlank()) "Выбрать @логин и профиль" else "Редактировать профиль")
                        }
                    }
                    statusMsg?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodyMedium, color = if (isError) c.red else c.green)
                    }
                }
            }

            item("school-account") {
                Panel {
                    SettingLink(Glyph.BOOK, "Школьный аккаунт (МЭШ)", "Вход и синхронизация", openSchoolAccounts)
                }
            }

            // Security, sessions and linked providers
            item("account-actions") {
                Panel {
                    Section("Безопасность и сессии")
                    TextButton({ showSessionsSheet = true }, enabled = !busy, contentPadding = PaddingValues(0.dp)) {
                        Text("Активные сессии и устройства")
                    }
                    TextButton({ showChangePasswordSheet = true }, enabled = !busy, contentPadding = PaddingValues(0.dp)) {
                        Text(if (cloudProfile?.linkedProviders?.contains("skullflow_password") == true) "Сменить пароль" else "Установить пароль входа")
                    }
                    FlowDivider()
                    TextButton({ confirmLogout = true }, enabled = !busy, contentPadding = PaddingValues(0.dp)) {
                        Text("Выйти на этом устройстве")
                    }
                    TextButton({ confirmLogoutAll = true }, enabled = !busy, contentPadding = PaddingValues(0.dp)) {
                        Text("Выйти со всех устройств")
                    }
                    TextButton({ confirmDeleteStep = 1 }, enabled = !busy, contentPadding = PaddingValues(0.dp)) {
                        Text("Удалить аккаунт навсегда", color = c.red)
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
                showMeshAuthSheet = false
                aiVm.resetDiaryAuthFlowState()
                isError = false
                statusMsg = "Вход через МЭШ выполнен, данные синхронизированы."
            },
            dismiss = {
                showMeshAuthSheet = false
                aiVm.resetDiaryAuthFlowState()
            }
        )
    }
    if (confirmLogout) {
        Confirm(
            title = "Выйти из аккаунта?",
            text = "Локальное расписание, оценки и виджеты останутся на устройстве и продолжат работать офлайн.",
            positive = "Выйти",
            dismiss = { confirmLogout = false }
        ) {
            confirmLogout = false
            aiVm.signOutGoogle(context) {
                isError = false
                statusMsg = "Вы вышли из аккаунта."
            }
        }
    }
    if (confirmDeleteStep == 1) {
        Confirm(
            title = "Удалить аккаунт SchoolFlow?",
            text = "Все облачные данные аккаунта (расписание, оценки, виджеты, чаты, подписки и сессии) будут безвозвратно удалены с сервера.",
            positive = "Продолжить",
            dismiss = { confirmDeleteStep = 0 }
        ) {
            confirmDeleteStep = 2
        }
    } else if (confirmDeleteStep == 2) {
        Confirm(
            title = "Подтвердите окончательное удаление",
            text = "Это действие невозможно отменить. Удалить аккаунт и все связанные данные на сервере?",
            positive = "Удалить навсегда",
            dismiss = { confirmDeleteStep = 0 }
        ) {
            confirmDeleteStep = 0
            busy = true
            aiVm.deleteCloudAccount(context) { err ->
                busy = false
                isError = err != null
                statusMsg = err ?: "Аккаунт и все облачные данные полностью удалены."
            }
        }
    }
    if (confirmLogoutAll) {
        Confirm(
            title = "Выйти со всех устройств?",
            text = "Все активные сессии SchoolFlow Account на всех устройствах будут немедленно завершены.",
            positive = "Выйти везде",
            dismiss = { confirmLogoutAll = false }
        ) {
            confirmLogoutAll = false
            aiVm.signOutGoogle(context, allDevices = true) {
                isError = false
                statusMsg = "Вы вышли со всех устройств."
            }
        }
    }
    if (showAccountAuthSheet) {
        SkullFlowAccountAuthSheet(
            aiVm = aiVm,
            initialRegisterMode = authSheetRegisterInitial,
            dismiss = { showAccountAuthSheet = false },
            onAuthenticated = {
                showAccountAuthSheet = false
                isError = false
                statusMsg = "Вы вошли в SchoolFlow Account."
            }
        )
    }
    if (showSessionsSheet) {
        ActiveSessionsSheet(
            aiVm = aiVm,
            onLogoutAllDevices = {
                showSessionsSheet = false
                confirmLogoutAll = true
            },
            dismiss = { showSessionsSheet = false }
        )
    }
    if (showChangePasswordSheet) {
        ChangePasswordSheet(
            aiVm = aiVm,
            hasExistingPassword = cloudProfile?.linkedProviders?.contains("skullflow_password") == true,
            dismiss = { showChangePasswordSheet = false },
            onChanged = { msg ->
                showChangePasswordSheet = false
                isError = false
                statusMsg = msg
            }
        )
    }
    if (showEditProfileSheet) {
        val currentProf = cloudProfile ?: app.schoolflow.auth.CloudAccountProfile(
            userId = settings.account.userId,
            username = settings.account.username,
            displayName = settings.account.displayName,
            bio = settings.account.bio
        )
        EditProfileSheet(
            aiVm = aiVm,
            profile = currentProf,
            dismiss = { showEditProfileSheet = false },
            onSaved = { msg ->
                showEditProfileSheet = false
                isError = false
                statusMsg = msg
            }
        )
    }
}

@Composable
internal fun CloudSyncScreen(
    aiVm: AiViewModel,
    openAccount: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    val syncStatus by aiVm.syncStatus.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    val lastSync = syncStatus.lastSyncedAtMs
    var justSynced by remember(lastSync, syncStatus.phase) {
        mutableStateOf(syncStatus.phase == SyncPhase.SYNCED && System.currentTimeMillis() - lastSync in 0 until 60_000L)
    }
    LaunchedEffect(lastSync, syncStatus.phase) {
        if (justSynced) {
            kotlinx.coroutines.delay((lastSync + 60_000L - System.currentTimeMillis()).coerceAtLeast(0))
            justSynced = false
        }
    }
    val lastSyncDate = remember(lastSync) {
        if (lastSync == 0L) ""
        else Instant.ofEpochMilli(lastSync).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm"))
    }
    val lastSyncFormatted = when {
        lastSync == 0L -> "Ещё не выполнялась"
        justSynced -> "Только что"
        else -> lastSyncDate
    }
    val syncPhaseLabel = when (syncStatus.phase) {
        SyncPhase.SYNCING -> "Синхронизация…"
        SyncPhase.RETRYING -> "Повторная попытка…"
        SyncPhase.SYNCED -> "Синхронизировано"
        SyncPhase.OFFLINE -> "Офлайн · изменения сохранены локально"
        SyncPhase.ERROR -> "Ошибка синхронизации"
        SyncPhase.IDLE -> when {
            syncStatus.migrationPrompt != null -> "Ожидает выбора способа переноса"
            syncStatus.pendingCount > 0 -> "Есть изменения для отправки"
            else -> "Ожидает синхронизации"
        }
        SyncPhase.SIGNED_OUT -> "Не подключено"
    }

    LaunchedEffect(statusMsg, isError) {
        if (statusMsg != null && !isError) {
            kotlinx.coroutines.delay(5_000L)
            statusMsg = null
        }
    }

    FlowPage {
        item("hdr") { FlowTitle("Облачная синхронизация", back = back) }
        item("status") {
            var lastStatus by remember { mutableStateOf(statusMsg) }
            SideEffect { if (statusMsg != null) lastStatus = statusMsg }
            androidx.compose.animation.AnimatedVisibility(
                visible = statusMsg != null,
                enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) +
                    androidx.compose.animation.expandVertically(androidx.compose.animation.core.tween(240)),
                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180)) +
                    androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(220))
            ) {
                val message = statusMsg ?: lastStatus ?: return@AnimatedVisibility
                Caption(message, color = if (isError) c.red else c.green)
            }
        }
        if (!settings.account.signedIn) {
            item("signin") {
                Panel {
                    Quiet("Войдите в аккаунт, чтобы сохранять данные между устройствами.")
                    MainButton("Открыть аккаунт", onClick = openAccount)
                }
            }
        } else {
            // First-login migration prompt when existing local data is detected (Section 5)
            syncStatus.migrationPrompt?.let { prompt ->
                item("migration-prompt") {
                    Panel(hero = true) {
                        Section(
                            if (prompt.mode == MigrationPromptMode.UPLOAD_LOCAL_TO_EMPTY_CLOUD)
                                "Перенести локальные данные в аккаунт?"
                            else
                                "Обнаружены данные на устройстве и в облаке"
                        )
                        Quiet(
                            "На устройстве найдено: предметов ${prompt.localSubjects}, уроков ${prompt.localLessons}, " +
                                "оценок ${prompt.localGrades}, заданий ${prompt.localHomework}, чатов ${prompt.localChats}. " +
                                "Выберите безопасное действие — данные не будут потеряны."
                        )
                        if (prompt.mode == MigrationPromptMode.UPLOAD_LOCAL_TO_EMPTY_CLOUD) {
                            MainButton("Перенести данные в аккаунт", enabled = !busy) {
                                busy = true
                                aiVm.resolveSyncMigration(MigrationResolutionChoice.UPLOAD_LOCAL) { err ->
                                    busy = false
                                    isError = err != null
                                    statusMsg = err ?: "Локальные данные перенесены в облачный аккаунт."
                                }
                            }
                            TextButton({
                                aiVm.resolveSyncMigration(MigrationResolutionChoice.KEEP_LOCAL_ONLY)
                            }, Modifier.fillMaxWidth()) {
                                Text("Позже")
                            }
                        } else {
                            MainButton("Объединить локальные и облачные данные", enabled = !busy) {
                                busy = true
                                aiVm.resolveSyncMigration(MigrationResolutionChoice.MERGE) { err ->
                                    busy = false
                                    isError = err != null
                                    statusMsg = err ?: "Локальные и облачные данные безопасно объединены."
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                                TextButton({
                                    busy = true
                                    aiVm.resolveSyncMigration(MigrationResolutionChoice.USE_CLOUD) { err ->
                                        busy = false
                                        isError = err != null
                                        statusMsg = err ?: "Загружены данные из облака."
                                    }
                                }, enabled = !busy, modifier = Modifier.weight(1f)) {
                                    Text("Взять из облака")
                                }
                                TextButton({
                                    busy = true
                                    aiVm.resolveSyncMigration(MigrationResolutionChoice.UPLOAD_LOCAL) { err ->
                                        busy = false
                                        isError = err != null
                                        statusMsg = err ?: "Локальные данные отправлены в облако."
                                    }
                                }, enabled = !busy, modifier = Modifier.weight(1f)) {
                                    Text("Оставить локальные")
                                }
                            }
                        }
                    }
                }
            }

            // 2. Cloud Sync Status & Manual Sync
            item("sync-card") {
                Panel {
                    Section("Состояние", syncPhaseLabel)
                    Quiet(
                        "Последняя синхронизация: $lastSyncFormatted" +
                            (if (syncStatus.pendingCount > 0 && syncStatus.phase != SyncPhase.SYNCED)
                                "\nИзменений в очереди: ${syncStatus.pendingCount}" else "") +
                            (if (syncStatus.phase == SyncPhase.ERROR || syncStatus.phase == SyncPhase.OFFLINE)
                                syncStatus.lastMessage?.let { "\n$it" }.orEmpty() else "")
                    )
                    MainButton(
                        label = when {
                            syncStatus.phase.isWorking || busy -> syncPhaseLabel
                            syncStatus.phase in setOf(SyncPhase.ERROR, SyncPhase.OFFLINE) -> "Повторить"
                            else -> "Синхронизировать сейчас"
                        },
                        enabled = !busy && !syncStatus.phase.isWorking && syncStatus.migrationPrompt == null
                    ) {
                        busy = true
                        aiVm.syncCloudNow(manual = true) { err ->
                            busy = false
                            isError = err != null
                            statusMsg = err ?: "Синхронизация выполнена успешно."
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SubscriptionsScreen(
    aiVm: AiViewModel,
    openPromo: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    val cloudProfile by aiVm.cloudProfile.collectAsStateWithLifecycle()
    val diary by aiVm.diaryState.collectAsStateWithLifecycle()
    val activeMeshAccounts = remember(settings.currentOwnerKey, diary.accounts) {
        diary.accounts.filter { it.isActiveMesh(settings.currentOwnerKey) }
    }
    val localQuota = settings.localQuotaStatus(schoolDay())
    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var keyInput by remember { mutableStateOf("") }
    var feedbackText by remember { mutableStateOf<String?>(null) }
    var feedbackError by remember { mutableStateOf(false) }
    var devKeyInput by remember { mutableStateOf("") }
    var devBusy by remember { mutableStateOf(false) }
    var devFeedback by remember { mutableStateOf<String?>(null) }
    var devFeedbackError by remember { mutableStateOf(false) }
    val resetStr = remember(localQuota.resetAtEpochMs) {
        Instant.ofEpochMilli(localQuota.resetAtEpochMs)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm, dd.MM.yyyy"))
    }

    FlowPage {
        item("hdr") { FlowTitle("Подписки и тарифы", back = back) }
        statusMsg?.let { message ->
            item("status") { Caption(message, color = if (isError) c.red else c.green) }
        }
        item("subscription-card") {
            val isElevated = settings.isLifetimeTesterUnlimited || settings.isPaidSubscription
            Panel(hero = isElevated) {
                Section("Тариф и лимиты ИИ")
                Text(
                    settings.accessTier.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = if (isElevated) c.accent else c.text
                )
                val sub = cloudProfile?.subscription
                val expiresFormatted = sub?.expiresAtEpochMs?.let { ms ->
                    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
                }
                val subStatusRu = when (sub?.status?.uppercase()) {
                    "ACTIVE" -> "Активна"
                    "CANCELED_ACTIVE_UNTIL_END" -> "Отменена, действует до конца периода"
                    "EXPIRED" -> "Истекла"
                    "REFUNDED" -> "Возвращена"
                    else -> ""
                }
                if (localQuota.isUnlimited) {
                    Quiet("• Облачные запросы ИИ: безлимитный доступ (использовано сегодня: ${localQuota.usedToday}).")
                } else {
                    Quiet(
                        "• Доступно облачных запросов сегодня: ${localQuota.remainingToday} из ${localQuota.dailyLimit} (использовано ${localQuota.usedToday}).\n" +
                            "• Следующее обновление лимита: $resetStr." +
                            (expiresFormatted?.let { "\n• Подписка активна до: $it" + (if (subStatusRu.isNotBlank()) " ($subStatusRu)" else "") + "." } ?: "")
                    )
                }

                FlowDivider()
                TierRow("Free", "0 ₽ · $FREE_DAILY_CLOUD_LIMIT запросов/сутки · режим Auto · базовый контекст", settings.accessTier == AccessTier.FREE)
                TierRow("Lite", "199 ₽/мес · 80 запросов/сутки · история чатов · расширенный контекст", settings.accessTier == AccessTier.LITE)
                TierRow("Pro", "499 ₽/мес · 250 запросов/сутки · все модели · скрытие себя в рейтинге", settings.accessTier == AccessTier.PRO)
                TierRow("Ultra", "999 ₽/мес · 600 запросов/сутки · макс. контекст · скрытие себя в рейтинге", settings.accessTier == AccessTier.ULTRA)
                TierRow("Beta Premium Lifetime", "Бессрочный доступ · без суточного лимита ИИ", settings.accessTier == AccessTier.BETA_PREMIUM_LIFETIME)
                TierRow("Developer", "Ключ разработчика · безлимит · скрытие себя в рейтинге · выдача подписок", settings.hasDeveloperKeyAccess)

                if (cloudProfile?.paymentProviderConfigured == false) {
                    Caption("Оформление платных подписок скоро станет доступно.")
                }

                if (settings.account.signedIn) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                        TextButton({
                            busy = true
                            aiVm.restoreCloudSubscription { err ->
                                busy = false
                                isError = err != null
                                statusMsg = err ?: "Статус подписки и лимит обновлены."
                            }
                        }, enabled = !busy, modifier = Modifier.weight(1f)) {
                            Text("Восстановить покупки")
                        }
                        if (settings.isPaidSubscription && sub?.status == "ACTIVE") {
                            TextButton({
                                busy = true
                                aiVm.cancelCloudSubscription { err ->
                                    busy = false
                                    isError = err != null
                                    statusMsg = err ?: "Автопродление подписки отменено."
                                }
                            }, enabled = !busy, modifier = Modifier.weight(1f)) {
                                Text("Отменить подписку", color = c.red)
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                    TextButton(openPromo, modifier = Modifier.weight(1f)) { Text("Промокод") }
                }
            }
        }

        item("access-key") {
            Panel {
                Section("Ключ раннего доступа", "Для участников программы тестирования.")
                Field(
                    label = "Ключ активации",
                    value = keyInput,
                    onChange = {
                        keyInput = it.uppercase()
                        if (feedbackError) feedbackText = null
                    }
                )
                MainButton(
                    label = "Активировать ключ",
                    enabled = keyInput.trim().length >= 10
                ) {
                    aiVm.activateBetaKey(keyInput) { result ->
                        feedbackError = !result.valid
                        feedbackText = result.message
                        if (result.valid) {
                            keyInput = ""
                        }
                    }
                }
                feedbackText?.let { fb ->
                    Text(
                        text = fb,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (feedbackError) c.red else c.green
                    )
                }
                Caption("Поддерживаются все ранее выданные ключи тестирования.")
            }
        }

        item("developer-key") {
            Panel(hero = settings.hasDeveloperKeyAccess) {
                Section(
                    "Ключ разработчика",
                    if (settings.hasDeveloperKeyAccess) "Активен · подтверждён сервером" else "Скрытие себя в рейтинге и выдача подписок"
                )
                if (settings.hasDeveloperKeyAccess) {
                    val prefixText = settings.developerKeyPrefix.takeIf { it.isNotBlank() }?.let { " ($it…)" }.orEmpty()
                    Caption("Ключ разработчика подтверждён$prefixText. Вы можете скрывать себя в рейтинге класса и выдавать подписки ниже.", color = c.green)
                } else {
                    if (!settings.account.signedIn) {
                        Caption("Войдите в аккаунт SchoolFlow, чтобы активировать ключ разработчика.", color = c.amber)
                    }
                    PasswordField(
                        label = "Ключ SF-DEV-…",
                        value = devKeyInput,
                        onChange = {
                            devKeyInput = it.trim().uppercase()
                            if (devFeedbackError) devFeedback = null
                        }
                    )
                    MainButton(
                        label = if (devBusy) "Проверка ключа…" else "Активировать ключ разработчика",
                        enabled = !devBusy && settings.account.signedIn && devKeyInput.trim().length >= 10
                    ) {
                        val candidate = devKeyInput
                        devBusy = true
                        devFeedback = null
                        aiVm.activateDeveloperKey(candidate) { msg, err ->
                            devBusy = false
                            if (err != null) {
                                devFeedbackError = true
                                devFeedback = err
                            } else {
                                devFeedbackError = false
                                devFeedback = msg ?: "Ключ разработчика активирован."
                                devKeyInput = ""
                            }
                        }
                    }
                }
                devFeedback?.let { fb ->
                    Text(
                        text = fb,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (devFeedbackError) c.red else c.green
                    )
                }
            }
        }

        if (settings.hasDeveloperKeyAccess) {
            item("developer-grant-subscriptions") {
                GrantSubscriptionPanel(aiVm = aiVm)
            }
        }

    }
}

private val grantableTiers = listOf(
    "FREE" to "Free (сбросить подписку)",
    "LITE" to "Lite",
    "PRO" to "Pro (со скрытием в рейтинге)",
    "ULTRA" to "Ultra (со скрытием в рейтинге)",
    "LIFETIME" to "Lifetime (бессрочно)"
)

@Composable
internal fun GrantSubscriptionPanel(aiVm: AiViewModel) {
    val c = LocalFlow.current
    var username by rememberSaveable { mutableStateOf("") }
    var selectedTier by rememberSaveable { mutableStateOf("PRO") }
    var daysText by rememberSaveable { mutableStateOf("30") }
    var busy by remember { mutableStateOf(false) }
    var lookupInfo by remember { mutableStateOf<ManagedUserSubscription?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    val cleanUsername = username.trim().removePrefix("@").lowercase()
    val parsedDays = daysText.trim().toIntOrNull()

    Panel {
        Section("Выдача подписок", "Для владельцев ключа разработчика")
        Field(
            label = "@логин пользователя",
            value = username,
            onChange = {
                username = it.removePrefix("@").lowercase()
                lookupInfo = null
                if (isError) feedback = null
            }
        )
        TextButton(
            onClick = {
                busy = true
                feedback = null
                aiVm.lookupUserSubscription(cleanUsername) { info, err ->
                    busy = false
                    if (err != null) {
                        lookupInfo = null
                        isError = true
                        feedback = err
                    } else {
                        lookupInfo = info
                        isError = false
                        feedback = null
                    }
                }
            },
            enabled = !busy && cleanUsername.length >= 3,
            contentPadding = PaddingValues(0.dp)
        ) {
            Text("Проверить текущий тариф")
        }
        lookupInfo?.let { info ->
            val exp = info.expiresAtEpochMs?.let { ms ->
                Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
            }
            val meta = buildString {
                append("@${info.username}")
                if (info.displayName.isNotBlank()) append(" (${info.displayName})")
                append(" · тариф: ${info.licenseCategory.ifBlank { info.tier }}")
                if (exp != null) append(" · до $exp")
                if (info.isDeveloper) append(" · Developer")
            }
            Caption(meta, color = c.accent)
        }
        SelectField(
            label = "Тариф",
            options = grantableTiers,
            selected = grantableTiers.firstOrNull { it.first == selectedTier },
            title = { it.second },
            onPick = { selectedTier = it.first }
        )
        if (selectedTier !in setOf("FREE", "LIFETIME")) {
            Field(
                label = "Срок в днях (0 — бессрочно)",
                value = daysText,
                onChange = { daysText = it.filter(Char::isDigit).take(4) },
                keyboard = KeyboardType.Number
            )
        }
        MainButton(
            label = if (busy) "Применяем…" else "Выдать подписку",
            enabled = !busy && cleanUsername.length >= 3 &&
                (selectedTier in setOf("FREE", "LIFETIME") || (parsedDays != null && parsedDays in 0..3650))
        ) {
            val days = if (selectedTier in setOf("FREE", "LIFETIME")) 0 else (parsedDays ?: 30)
            busy = true
            feedback = null
            aiVm.grantUserSubscription(cleanUsername, selectedTier, days) { msg, err ->
                busy = false
                if (err != null) {
                    isError = true
                    feedback = err
                } else {
                    isError = false
                    feedback = msg ?: "Тариф обновлён."
                    lookupInfo = null
                }
            }
        }
        feedback?.let { fb ->
            Text(
                text = fb,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) c.red else c.green
            )
        }
    }
}

@Composable
private fun TierRow(name: String, details: String, current: Boolean) {
    val c = LocalFlow.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            if (current) Caption("Активно", color = c.accent)
        }
        Caption(details)
    }
    FlowDivider()
}

@Composable
internal fun PromoCodeScreen(
    aiVm: AiViewModel,
    openAccount: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    var code by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var resultText by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    FlowPage {
        item("hdr") {
            FlowTitle("Промокод", "Активация расширенного доступа", back = back)
        }

        item("status") {
            Panel {
                Section("Текущий статус")
                Text(
                    if (settings.isLifetimeTesterUnlimited) "Безлимитный доступ" else settings.account.tier.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = if (settings.isLifetimeTesterUnlimited) c.accent else c.text
                )
                val licenseStatus = when {
                    settings.isLifetimeTesterUnlimited ->
                        "Безлимитный доступ активен для аккаунта ${settings.account.email}. Он сохраняется при входе на новом устройстве."
                    settings.account.signedIn ->
                        "Аккаунт: ${settings.account.email}. Введите промокод ниже для активации доступа."
                    else ->
                        "Войдите в аккаунт SchoolFlow, чтобы привязать промокод."
                }
                Quiet(licenseStatus)
                if (!settings.account.signedIn) {
                    TextButton(openAccount, contentPadding = PaddingValues(0.dp)) { Text("Войти в аккаунт →") }
                }
            }
        }

        item("redeem") {
            Panel {
                Field("Введите промокод", code, { code = it.uppercase() })
                MainButton(if (busy) "Проверка промокода…" else "Активировать промокод", enabled = !busy && code.trim().length >= 8) {
                    busy = true
                    resultText = null
                    aiVm.redeemPromo(code) { msg, err ->
                        busy = false
                        if (err != null) {
                            isError = true
                            resultText = err
                        } else {
                            isError = false
                            resultText = msg ?: "Промокод успешно активирован!"
                            code = ""
                        }
                    }
                }
                resultText?.let { resTxt ->
                    Text(resTxt, style = MaterialTheme.typography.bodyMedium, color = if (isError) c.red else c.green)
                }
            }
        }
    }
}
