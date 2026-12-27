package app.schoolflow.ui

import app.schoolflow.BuildConfig
import app.schoolflow.appVersionLabel
import app.schoolflow.dev.EditionRuntime

import app.schoolflow.copyText
import app.schoolflow.sessionText
import app.schoolflow.R

import android.Manifest
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.SchoolViewModel
import app.schoolflow.ai.BetaAccessRegistry
import app.schoolflow.ai.AiViewModel
import app.schoolflow.sync.SyncPhase
import app.schoolflow.data.*
import app.schoolflow.domain.BackupBundle
import app.schoolflow.domain.BackupFormat
import app.schoolflow.widget.ReminderSystem
import app.schoolflow.domain.dateOrNull
import app.schoolflow.domain.minuteText
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.time.LocalDate

private enum class SettingsSection { APPEARANCE, HAPTICS, NOTICES, ARCHIVE }

@Composable
fun SettingsScreen(
    data: SchoolData,
    today: LocalDate,
    vm: SchoolViewModel,
    aiVm: AiViewModel,
    openSubjects: () -> Unit,
    openWidgets: () -> Unit,
    openSetup: () -> Unit,
    resumeSetup: Boolean,
    meshReadOnly: Boolean = false,
    openAiSettings: () -> Unit = {},
    openAiChat: () -> Unit = {},
    openAccount: () -> Unit = {},
    openCloudSync: () -> Unit = {},
    openSubscriptions: () -> Unit = {},
    openScheduleImport: () -> Unit = {},
    openSchoolAccounts: () -> Unit = {},
    openMeals: () -> Unit = {},
    openOlympiads: () -> Unit = {},
    openDeveloperTools: () -> Unit = {},
    openDeveloperAccounts: () -> Unit = {}
) {
    val context = LocalContext.current
    val aiSettings by aiVm.settings.collectAsStateWithLifecycle()
    val syncStatus by aiVm.syncStatus.collectAsStateWithLifecycle()
    var section by rememberSaveable { mutableStateOf<SettingsSection?>(null) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var stagedRestore by remember { mutableStateOf<BackupBundle?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) vm.export(context.contentResolver, uri)
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.readBackup(context.contentResolver, uri) { stagedRestore = it }
    }
    FlowPage {
        item("title") { FlowTitle(copyText(R.string.copy_nastroyki)) }
        item("account") {
            val acc = aiSettings.account
            val syncBadge = when (syncStatus.phase) {
                SyncPhase.SYNCING -> "Синхронизация…"
                SyncPhase.RETRYING -> "Повторная попытка…"
                SyncPhase.SYNCED -> "Синхронизировано"
                SyncPhase.OFFLINE -> "Офлайн"
                SyncPhase.ERROR -> "Ошибка синхронизации"
                SyncPhase.SIGNED_OUT -> "Войдите для синхронизации"
                SyncPhase.IDLE -> if (syncStatus.pendingCount > 0) "Есть изменения для отправки" else "Ожидает синхронизации"
            }
            Column {
                val accountLabel = acc.username.takeIf { it.isNotBlank() }?.let { "@${it.lowercase()}" }
                    ?: acc.email.takeIf { it.isNotBlank() }
                SettingLink(Glyph.USER, "Аккаунт", accountLabel ?: "Профиль и вход", openAccount)
                SettingLink(Glyph.REFRESH, "Облачная синхронизация", syncBadge, openCloudSync)
                SettingLink(Glyph.KEY, "Подписки и тарифы", aiSettings.accessTier.title, openSubscriptions)
            }
        }
        if (EditionRuntime.isDeveloperEdition) {
            item("developer") {
                EditionRuntime.SettingsDeveloperSection(aiVm, openDeveloperTools, openDeveloperAccounts)
            }
        }
        item("study") {
            Section(copyText(R.string.copy_shkola))
            Spacer(Modifier.height(FlowSpace.small))
            Column {
                SettingLink(AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_SUBJECTS), copyText(R.string.copy_predmety), copyText(R.string.subjects_summary)) { openSubjects() }
                SettingLink(Glyph.BOOK, "Школьный аккаунт (МЭШ)", "Вход и синхронизация") { openSchoolAccounts() }
                SettingLink(Glyph.CUTLERY, "Питание", "Баланс, столовая, буфет и меню") { openMeals() }
                SettingLink(Glyph.TROPHY, "Олимпиады", "Участие, этапы и результаты") { openOlympiads() }
                if (!meshReadOnly) SettingLink(AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_IMPORT), "Импорт расписания", "Заполнение по фото и скриншотам") { openScheduleImport() }
            }
        }
        item("experience") {
            Section(copyText(R.string.copy_prilozhenie))
            Spacer(Modifier.height(FlowSpace.small))
            Column {
                SettingLink(AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_APPEARANCE), copyText(R.string.copy_vneshniy_vid), copyText(R.string.appearance_summary)) { section = SettingsSection.APPEARANCE }
                val hapticSummary = remember(data.config.haptics, data.config.hapticIntensity, data.config.hapticIntensityMode, data.config.hapticType) {
                    val mode = HapticIntensityMode.resolve(data.config.hapticIntensityMode, data.config.haptics, data.config.hapticIntensity)
                    val type = HapticStyleType.fromKey(data.config.hapticType)
                    if (mode == HapticIntensityMode.OFF) "Выключен" else "${mode.label} · ${type.label}"
                }
                SettingLink(AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_HAPTICS), "Тактильный отклик", hapticSummary) { section = SettingsSection.HAPTICS }
                SettingLink(AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_WIDGETS), copyText(R.string.copy_vidzhety), copyText(R.string.widgets_summary), openWidgets)
                SettingLink(AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_NOTIFICATIONS), copyText(R.string.copy_uvedomleniya), sessionText(R.string.copy_uroki_peremeny_i_zadaniya)) { section = SettingsSection.NOTICES }
            }
        }
        item("ai") {
            val localQuota = remember(aiSettings) { aiSettings.localQuotaStatus() }
            Section("SchoolFlow AI")
            Spacer(Modifier.height(FlowSpace.small))
            Column {
                SettingLink(Glyph.BRAND_AUTO, "SchoolFlow AI 1.0", "Режим Auto · чат, задачи, формулы и анализ фото") { openAiChat() }
                SettingLink(
                    Glyph.CPU,
                    "Искусственный интеллект",
                    "Запросы (${if (localQuota.isUnlimited) "без лимита" else "${localQuota.remainingToday}/${localQuota.dailyLimit}"}), настройки ИИ"
                ) { openAiSettings() }
            }
        }
        item("data") {
            Section(copyText(R.string.copy_dannye))
            Spacer(Modifier.height(FlowSpace.small))
            Column {
                SettingLink(Glyph.COPY, copyText(R.string.copy_eksport_json), "Экспорт расписания, оценок и настроек в файл") { export.launch("SchoolFlow-$today.json") }
                if (!meshReadOnly) SettingLink(Glyph.COPY, copyText(R.string.copy_import_json), "Загрузить сохранённый файл резервной копии") { import.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                if (data.config.scheduleArchive.isNotEmpty()) {
                    SettingLink(Glyph.CALENDAR, copyText(R.string.schedule_archive), null) { section = SettingsSection.ARCHIVE }
                }
                if (!meshReadOnly) SettingLink(Glyph.TRASH, copyText(R.string.copy_udalit_vse_dannye), null) { deleting = true }
            }
        }
        if (!meshReadOnly) item("setup") {
            TextButton(openSetup, Modifier.fillMaxWidth()) {
                Text(copyText(if (resumeSetup) R.string.setup_resume else R.string.setup_start))
            }
        }
        item("version") {
            Box(
                Modifier.fillMaxWidth().padding(vertical = FlowSpace.small),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Caption(appVersionLabel)
                    if (EditionRuntime.isDeveloperEdition) {
                        Caption(BuildConfig.EDITION_NAME)
                        Caption("${BuildConfig.SERVER_ENVIRONMENT} · сборка ${BuildConfig.VERSION_CODE} · ${BuildConfig.GIT_COMMIT}")
                    }
                }
            }
        }
    }
    when (section) {
        SettingsSection.APPEARANCE -> AppearanceSettings(data.config, vm) { section = null }
        SettingsSection.HAPTICS -> HapticsSettings(data.config, vm) { section = null }
        SettingsSection.NOTICES -> NotificationSettings(data.config, vm) { section = null }
        SettingsSection.ARCHIVE -> ScheduleArchive(data.config.scheduleArchive) { section = null }
        null -> Unit
    }
    if (!meshReadOnly && deleting) Confirm(copyText(R.string.copy_udalit_vse_dannye_2), copyText(R.string.copy_otsenki_zadaniya_raspisanie_i_nastroyki_budut_udaleny_s_e),
        copyText(R.string.copy_udalit_vse), { deleting = false }) { vm.erase { deleting = false } }
    stagedRestore?.takeUnless { meshReadOnly }?.let { backup ->
        val summary = copyText(R.string.copy_tekuschie_zapisi_budut_zameneny_v_fayle_predm_ots_zad,
            backup.data.subjects.size, backup.data.grades.size, backup.data.homework.size)
        val body = if (backup.widgets != null) "$summary\n${copyText(R.string.widgets_backup_restore_note)}" else summary
        Confirm(copyText(R.string.copy_vosstanovit_dannye), body,
            copyText(R.string.copy_vosstanovit), { stagedRestore = null }) { vm.restore(backup) { stagedRestore = null } }
    }
}

@Composable
internal fun SettingLink(glyph: Glyph, title: String, description: String?, open: () -> Unit) {
    val haptics = LocalHaptics.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = FlowSpace.row)
            .springClickable(pressedScale = 0.98f) {
                haptics.openElement()
                open()
            }
            .padding(vertical = FlowSpace.small),
        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SymbolTile(glyph)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(FlowSpace.tiny)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (!description.isNullOrBlank() && !description.trim().equals(title.trim(), ignoreCase = true)) {
                Caption(description)
            }
        }
        FlowIcon(Glyph.NEXT, LocalFlow.current.secondary, Modifier.size(FlowSpace.icon))
    }
}

private fun SchoolViewModel.config(change: (AppConfig) -> AppConfig) = edit { it.copy(config = change(it.config)) }

@Composable
private fun GradeSettings(data: SchoolData, vm: SchoolViewModel, readOnly: Boolean, close: () -> Unit) {
    val config = data.config
    var editing by remember { mutableStateOf<GradeTypeEntity?>(null) }
    var deleting by remember { mutableStateOf<GradeTypeEntity?>(null) }
    var thresholds by remember(config.thresholds) { mutableStateOf(config.thresholds.map { it.toString() }) }
    val parsed = thresholds.mapNotNull(::decimal)
    val valid = parsed.size == 4 && parsed.all { it > 1 && it <= 5 } && parsed.zipWithNext().all { (a, b) -> a < b }
    if (editing == null) FlowSheet(copyText(R.string.copy_nastroyki_otsenok), close) {
        if (!readOnly) SwitchLine(copyText(R.string.copy_vzveshennye_otsenki), config.weighted, { checked -> vm.config { it.copy(weighted = checked) } })
        SwitchLine(copyText(R.string.copy_srednee_po_predmetam), config.subjectMean, { checked -> vm.config { it.copy(subjectMean = checked) } },
            copyText(R.string.copy_kazhdyy_predmet_uchityvaetsya_odinakovo))
        Caption(copyText(R.string.copy_znaki_posle_zapyatoy))
        Choices((0..3).toList(), config.decimals, { it.toString() }) { value -> vm.config { it.copy(decimals = value) } }
        Section(copyText(R.string.copy_porogi_prognoza), copyText(R.string.copy_minimal_nyy_sredniy_ball_dlya_kazhdoy_itogovoy_otsenki))
        thresholds.forEachIndexed { index, value ->
            Field(copyText(R.string.copy_dlya_otsenki, index + 2), value, { input ->
                thresholds = thresholds.toMutableList().apply { set(index, input) }
            }, keyboard = KeyboardType.Decimal)
        }
        MainButton(copyText(R.string.copy_sohranit_porogi), valid && parsed != config.thresholds) { vm.config { it.copy(thresholds = parsed) } }
        Section(copyText(R.string.copy_tipy_rabot)) {
            if (!readOnly) ActionIcon(Glyph.PLUS, copyText(R.string.copy_dobavit_tip_raboty)) { editing = GradeTypeEntity(name = "") }
        }
        data.gradeTypes.forEach { type ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(typeName(type, data.config.sessionKind), Modifier.weight(1f))
                if (!readOnly && !type.standard) {
                    ActionIcon(Glyph.EDIT, copyText(R.string.copy_pereimenovat_tip)) { editing = type }
                    ActionIcon(Glyph.TRASH, copyText(R.string.copy_udalit_tip)) { deleting = type }
                }
            }
        }
    }
    editing?.takeUnless { readOnly }?.let { type ->
        NameEditor(if (type.name.isBlank()) copyText(R.string.copy_novyy_tip_raboty) else copyText(R.string.copy_pereimenovat_tip), type.name, { editing = null }) { value ->
            vm.edit(copyText(R.string.copy_tip_raboty_sohranen), complete = { editing = null }) { state ->
                state.copy(gradeTypes = state.gradeTypes.filterNot { it.id == type.id } + type.copy(name = value))
            }
        }
    }
    deleting?.takeUnless { readOnly }?.let { type ->
        Confirm(copyText(R.string.copy_udalit_tip_raboty), copyText(R.string.copy_svyazannye_otsenki_poluchat_tip_drugoe), copyText(R.string.copy_udalit), { deleting = null }) {
            vm.edit(copyText(R.string.copy_tip_raboty_udalen), complete = { deleting = null }) {
                it.copy(gradeTypes = it.gradeTypes.filterNot { it.id == type.id },
                    grades = it.grades.map { grade -> if (grade.typeId == type.id) grade.copy(typeId = "other", updatedAt = maxOf(grade.createdAt, System.currentTimeMillis())) else grade })
            }
        }
    }
}

@Composable
private fun AppearanceSettings(config: AppConfig, vm: SchoolViewModel, close: () -> Unit) {
    val modes = listOf(ThemeMode.AMOLED, ThemeMode.LIGHT, ThemeMode.SYSTEM)
    val selected = if (config.theme in modes) config.theme else ThemeMode.AMOLED
    FlowSheet(copyText(R.string.copy_vneshniy_vid), close) {
        Section(copyText(R.string.appearance_theme), copyText(R.string.appearance_theme_hint))
        Choices(modes, selected, { mode -> copyText(when (mode) {
            ThemeMode.LIGHT -> R.string.appearance_theme_light
            ThemeMode.SYSTEM -> R.string.appearance_theme_system
            else -> R.string.appearance_theme_amoled
        }) }) { mode -> vm.config { it.copy(theme = mode) } }
        FlowDivider()
        SwitchLine(copyText(R.string.copy_animatsii), config.animations, { enabled -> vm.config { it.copy(animations = enabled) } })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HapticsSettings(config: AppConfig, vm: SchoolViewModel, close: () -> Unit) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val caps = haptics.capabilities
    val currentIntensity = HapticIntensityMode.resolve(config.hapticIntensityMode, config.haptics, config.hapticIntensity)
    val currentType = HapticStyleType.fromKey(config.hapticType)
    val enabled = currentIntensity != HapticIntensityMode.OFF

    FlowSheet("Тактильный отклик", close) {
        if (!caps.hasVibrator) {
            Caption("На этом устройстве вибромотор отсутствует.", color = c.amber)
        } else if (!caps.systemHapticsEnabled) {
            Caption("Тактильный отклик отключён в системных настройках Android. Включите его в системе, чтобы ощущать эффекты.", color = c.amber)
        }

        Section("Интенсивность", "Выберите силу физического отклика интерфейса")
        UnifiedSlidingSegmentedControl(
            segments = HapticIntensityMode.entries, selected = currentIntensity,
            onSelect = { mode ->
                vm.config {
                    it.copy(
                        haptics = mode != HapticIntensityMode.OFF,
                        hapticIntensity = mode.legacyPercent,
                        hapticIntensityMode = mode.name
                    )
                }
                if (mode != HapticIntensityMode.OFF) haptics.previewAdvanced(HapticPattern.SELECT, mode, currentType)
            },
            segmentEnabled = caps::supportsIntensity, minSegmentWidth = 100.dp,
            allowReselect = true, hapticFeedback = false
        ) { mode, _ -> SegmentLabel(mode.label) }

        FlowDivider()
        Section("Тип тактильного отклика", "Характер импульсов при взаимодействии")
        UnifiedSlidingSegmentedControl(
            segments = HapticStyleType.entries, selected = currentType,
            onSelect = { styleType ->
                vm.config { it.copy(hapticType = styleType.name) }
                haptics.previewAdvanced(HapticPattern.TAP, currentIntensity, styleType)
            },
            enabled = enabled && currentIntensity != HapticIntensityMode.SYSTEM,
            segmentEnabled = caps::supportsStyle, vertical = true, allowReselect = true, hapticFeedback = false
        ) { styleType, _ ->
            Column(Modifier.padding(FlowSpace.small), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(styleType.label, style = MaterialTheme.typography.titleSmall)
                Text(
                    if (caps.supportsStyle(styleType)) styleType.description else "Не поддерживается этим устройством",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (currentIntensity == HapticIntensityMode.SYSTEM) {
            Caption("В системном режиме интенсивности используется стандартный тактильный профиль Android.")
        }

        FlowDivider()
        Section("Проверка эффекта", "Протестируйте выбранные настройки перед выходом")
        MainButton(
            label = "Проверить выбранный эффект",
            enabled = enabled && caps.hasVibrator
        ) {
            haptics.previewAdvanced(HapticPattern.TAP, currentIntensity, currentType)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
        ) {
            Button(
                onClick = { haptics.previewAdvanced(HapticPattern.DAY_SWITCH, currentIntensity, currentType) },
                enabled = enabled && caps.hasVibrator,
                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                shape = FlowShape.control,
                elevation = null,
                colors = ButtonDefaults.buttonColors(containerColor = c.raised, contentColor = c.text),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) { Text("Переключение", maxLines = 1) }
            Button(
                onClick = { haptics.previewAdvanced(HapticPattern.SUCCESS, currentIntensity, currentType) },
                enabled = enabled && caps.hasVibrator,
                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                shape = FlowShape.control,
                elevation = null,
                colors = ButtonDefaults.buttonColors(containerColor = c.raised, contentColor = c.text),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) { Text("Успех", maxLines = 1) }
            Button(
                onClick = { haptics.previewAdvanced(HapticPattern.ERROR, currentIntensity, currentType) },
                enabled = enabled && caps.hasVibrator,
                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                shape = FlowShape.control,
                elevation = null,
                colors = ButtonDefaults.buttonColors(containerColor = c.raised, contentColor = c.text),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) { Text("Ошибка", maxLines = 1) }
        }
    }
}

@Composable
private fun NotificationSettings(config: AppConfig, vm: SchoolViewModel, close: () -> Unit) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose {}
    }
    val hasNotification = remember(refresh) { ReminderSystem.hasNotificationPermission(context) }
    val notificationsEnabled = remember(refresh) { ReminderSystem.canPost(context) }
    val allowedExact = remember(refresh) { ReminderSystem.canScheduleExact(context) }
    val restricted = remember(refresh) { ReminderSystem.isBackgroundRestricted(context) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++; vm.refreshBackground() }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++; vm.refreshBackground() }
    val packageUri = "package:${context.packageName}".toUri()
    fun launchSettings(intent: Intent) {
        try {
            settings.launch(intent)
        } catch (_: ActivityNotFoundException) {
            settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
        } catch (_: SecurityException) {
            settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
        }
    }
    val values = listOf(0, 1, 2, 3, 5, 10, 15, 30, 60)
    FlowSheet(copyText(R.string.copy_uvedomleniya), close) {
        Caption(sessionText(R.string.copy_pered_nachalom_uroka))
        Choices(values, config.lessonNotice, { if (it == 0) copyText(R.string.copy_vykl) else copyText(R.string.copy_min_2, it) }) { time -> vm.config { it.copy(lessonNotice = time) } }
        Caption(copyText(R.string.copy_pered_okonchaniem_peremeny))
        Choices(values, config.breakNotice, { if (it == 0) copyText(R.string.copy_vykl) else copyText(R.string.copy_min_2, it) }) { time -> vm.config { it.copy(breakNotice = time) } }
        SwitchLine(copyText(R.string.copy_domashnie_zadaniya), config.homeworkNotice, { on -> vm.config { it.copy(homeworkNotice = on) } },
            copyText(R.string.copy_napominanie_o_nevypolnennyh_zadaniyah_v_den_sroka_v_18_00))
        if (!notificationsEnabled) Quiet(copyText(R.string.notifications_disabled_system))
        if (Build.VERSION.SDK_INT >= 33 && !hasNotification) TextButton({ ask.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
            Text(copyText(R.string.copy_razreshit_uvedomleniya))
        }
        TextButton({
            ReminderSystem.ensureChannel(context)
            launchSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text(copyText(R.string.notifications_system_settings)) }
        if (Build.VERSION.SDK_INT >= 31 && !allowedExact) {
            Quiet(copyText(R.string.copy_bez_sistemnogo_razresheniya_android_mozhet_otlozhit_uvedo))
            TextButton({ launchSettings(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri)) }) {
                Text(copyText(R.string.copy_razreshit_tochnye_napominaniya))
            }
        }
        if (restricted) {
            Quiet(copyText(R.string.background_restricted))
            TextButton({ launchSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)) }) {
                Text(copyText(R.string.open_system_app_settings))
            }
        }
    }
}

@Composable
internal fun NameEditor(title: String, initial: String, close: () -> Unit, save: (String) -> Unit) {
    var draft by rememberSaveable { mutableStateOf(initial) }
    FlowSheet(title, close) {
        Field(copyText(R.string.copy_nazvanie), draft, { draft = it })
        MainButton(copyText(R.string.copy_sohranit), draft.isNotBlank() && draft.trim().length <= 200) { save(draft.trim()) }
    }
}


@Composable
private fun ScheduleArchive(records: List<ArchivedLesson>, close: () -> Unit) {
    FlowSheet(copyText(R.string.schedule_archive), close, copyText(R.string.schedule_archive_summary)) {
        records.groupBy { it.epochDay to it.lesson.weekday }.forEach { (day, rows) ->
            val title = day.first?.dateOrNull()?.let { dateFull(it, includeYear = true) }
                ?: DayOfWeek.of(day.second).getDisplayName(TextStyle.FULL, ru).replaceFirstChar { it.titlecase(ru) }
            Section(title)
            rows.forEach { archived ->
                val row = archived.lesson
                FlowGroup {
                    Text(archived.subjectName, style = MaterialTheme.typography.titleMedium)
                    if (row.startMinute != null && row.endMinute != null) {
                        Caption("${minuteText(row.startMinute)} – ${minuteText(row.endMinute)}")
                    }
                    if (row.breakStartMinute != null && row.breakEndMinute != null) {
                        Caption(copyText(R.string.schedule_archive_break, minuteText(row.breakStartMinute), minuteText(row.breakEndMinute)))
                    }
                    if (row.room.isNotBlank()) Caption(copyText(R.string.copy_kabinet_2, row.room))
                    if (row.teacher.isNotBlank()) Caption(copyText(R.string.copy_uchitel_2, row.teacher))
                    if (row.notes.isNotBlank()) Text(row.notes, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
