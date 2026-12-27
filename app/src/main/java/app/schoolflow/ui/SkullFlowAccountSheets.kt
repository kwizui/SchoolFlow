package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.schoolflow.ai.AiViewModel
import app.schoolflow.auth.ActiveSessionInfo
import app.schoolflow.auth.CloudAccountProfile
import app.schoolflow.auth.UsernameValidator
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Full SchoolFlow Account 1.0 Authentication Sheet:
 * - Tab 1: Вход по @логину и паролю + ссылка «Забыли пароль?»
 * - Tab 2: Регистрация (уникальный @логин с проверкой доступности, пароль + повтор, отображаемое имя,
 *          опционально описание профиля и почта восстановления — БЕЗ телефона, фамилии, адреса или школы!)
 */
@Composable
internal fun SkullFlowAccountAuthSheet(
    aiVm: AiViewModel,
    initialRegisterMode: Boolean = true,
    dismiss: () -> Unit,
    onAuthenticated: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    var isRegister by rememberSaveable { mutableStateOf(initialRegisterMode) }
    var showRecovery by rememberSaveable { mutableStateOf(false) }

    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var passwordConfirm by rememberSaveable { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    var bio by rememberSaveable { mutableStateOf("") }
    var recoveryEmail by rememberSaveable { mutableStateOf("") }
    var usernameCheckText by remember { mutableStateOf<String?>(null) }
    var usernameAvailable by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var showMeshAuthSheet by rememberSaveable { mutableStateOf(false) }

    // Live debounced @username availability check during registration
    LaunchedEffect(username, isRegister) {
        if (!isRegister || username.isBlank()) {
            usernameCheckText = null
            usernameAvailable = null
            return@LaunchedEffect
        }
        val localCheck = UsernameValidator.validateUsername(username)
        if (!localCheck.valid) {
            usernameAvailable = false
            usernameCheckText = localCheck.error
            return@LaunchedEffect
        }
        usernameCheckText = "Проверка @${localCheck.normalized}…"
        usernameAvailable = null
        delay(350)
        aiVm.checkUsernameAvailability(localCheck.normalized) { avail, err ->
            if (avail != null) {
                usernameAvailable = avail.available
                usernameCheckText = avail.message
            } else if (err != null) {
                usernameAvailable = null
                usernameCheckText = null
            }
        }
    }

    if (showRecovery) {
        PasswordRecoverySheet(
            aiVm = aiVm,
            initialLogin = username,
            dismiss = { showRecovery = false }
        )
        return
    }

    if (showMeshAuthSheet) {
        MeshAuthSheet(
            aiVm = aiVm,
            autoStartBrowser = true,
            onAuthenticated = {
                showMeshAuthSheet = false
                aiVm.resetDiaryAuthFlowState()
                onAuthenticated()
            },
            dismiss = {
                showMeshAuthSheet = false
                aiVm.resetDiaryAuthFlowState()
            }
        )
        return
    }

    FlowSheet(
        title = if (isRegister) "Создать SchoolFlow Account" else "Вход в SchoolFlow Account",
        close = dismiss
    ) {
        UnifiedSlidingSegmentedControl(
            segments = listOf(true, false),
            selected = isRegister,
            onSelect = { isRegister = it; errorMsg = null },
            segmentModifier = { Modifier.testTag(if (it) "auth_mode_register" else "auth_mode_login") }
        ) { register, _ ->
            SegmentLabel(if (register) "Регистрация" else "Вход")
        }

        MainButton(
            label = "Войти через МЭШ",
            enabled = !busy,
            onClick = {
                haptics.tap()
                aiVm.resetDiaryAuthFlowState()
                showMeshAuthSheet = true
            }
        )
        FlowDivider()

        Field(
            label = if (isRegister) "@логин (например, alex_dev)" else "@логин",
            value = username,
            onChange = {
                username = it.replace(" ", "")
                errorMsg = null
            },
            modifier = Modifier.testTag("sf_auth_username")
        )
        if (isRegister) {
            usernameCheckText?.let { checkMsg ->
                Caption(
                    checkMsg,
                    color = when (usernameAvailable) {
                        true -> c.green
                        false -> c.red
                        null -> c.secondary
                    }
                )
            }
        }

        if (isRegister) {
            Field(
                label = "Отображаемое имя",
                value = displayName,
                onChange = { displayName = it; errorMsg = null },
                modifier = Modifier.testTag("sf_auth_display_name")
            )
        }

        PasswordField(
            label = if (isRegister) "Пароль (от 8 символов)" else "Пароль",
            value = password,
            onChange = { password = it; errorMsg = null },
            modifier = Modifier.testTag("sf_auth_password")
        )

        if (isRegister) {
            val passwordHintError = remember(password, passwordConfirm) {
                if (password.isEmpty()) null
                else UsernameValidator.validatePassword(
                    password,
                    if (passwordConfirm.isNotEmpty()) passwordConfirm else null
                )
            }
            if (passwordHintError != null) {
                Caption(passwordHintError, color = c.red)
            } else if (password.isEmpty()) {
                Caption("Минимум 8 символов, хотя бы одна буква и одна цифра или символ.")
            } else {
                Caption("Пароль соответствует требованиям безопасности.", color = c.green)
            }
            PasswordField(
                label = "Повторите пароль",
                value = passwordConfirm,
                onChange = { passwordConfirm = it; errorMsg = null },
                modifier = Modifier.testTag("sf_auth_password_confirm")
            )
            Field(
                label = "О себе (необязательно)",
                value = bio,
                onChange = { bio = it },
                single = false
            )
            Field(
                label = "Почта для восстановления (необязательно, скрыта от других)",
                value = recoveryEmail,
                onChange = { recoveryEmail = it; errorMsg = null },
                keyboard = KeyboardType.Email
            )
            Caption("Телефон, настоящая фамилия, адрес или номер школы не требуются.")
        }

        errorMsg?.let { err ->
            Text(err, style = MaterialTheme.typography.bodyMedium, color = c.red)
        }

        val registerPasswordValid = remember(password, passwordConfirm) {
            UsernameValidator.validatePassword(password, passwordConfirm) == null
        }

        MainButton(
            label = when {
                busy && isRegister -> "Создание аккаунта…"
                busy -> "Выполняется вход…"
                isRegister -> "Создать аккаунт"
                else -> "Войти"
            },
            enabled = !busy && username.trim().length >= 3 && (
                if (isRegister) {
                    displayName.isNotBlank() && registerPasswordValid
                } else {
                    password.isNotEmpty()
                }
            )
        ) {
            busy = true
            errorMsg = null
            if (isRegister) {
                aiVm.registerSkullFlowAccount(
                    username = username,
                    password = password,
                    passwordConfirm = passwordConfirm,
                    displayName = displayName,
                    bio = bio,
                    recoveryEmail = recoveryEmail,
                    shareScheduleWithFriends = false,
                    showActivityStatus = false
                ) { err ->
                    busy = false
                    if (err != null) {
                        haptics.error()
                        errorMsg = err
                    } else {
                        haptics.success()
                        onAuthenticated()
                    }
                }
            } else {
                aiVm.signInWithSkullFlowPassword(username, password) { err ->
                    busy = false
                    if (err != null) {
                        haptics.error()
                        errorMsg = err
                    } else {
                        haptics.success()
                        onAuthenticated()
                    }
                }
            }
        }

        if (!isRegister) {
            TextButton(
                onClick = { showRecovery = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Восстановить доступ к аккаунту")
            }
        }
    }
}

@Composable
internal fun PasswordRecoverySheet(
    aiVm: AiViewModel,
    initialLogin: String = "",
    dismiss: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    var login by rememberSaveable { mutableStateOf(initialLogin) }
    var stepConfirm by rememberSaveable { mutableStateOf(false) }
    var resetCode by rememberSaveable { mutableStateOf("") }
    var newPassword by rememberSaveable { mutableStateOf("") }
    var confirmPassword by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var infoMsg by remember { mutableStateOf<String?>(null) }
    var isErr by remember { mutableStateOf(false) }

    FlowSheet(title = "Восстановление пароля", close = dismiss) {
        Caption("Доступно, если к аккаунту привязана почта восстановления.")
        Field("логин или почта восстановления", login, { login = it })
        if (!stepConfirm) {
            MainButton(if (busy) "Отправка…" else "Запросить код восстановления", enabled = !busy && login.trim().length >= 3) {
                busy = true
                infoMsg = null
                aiVm.requestPasswordReset(login) { msg, err ->
                    busy = false
                    isErr = err != null
                    infoMsg = err ?: msg
                    if (err == null) stepConfirm = true
                }
            }
            TextButton({ stepConfirm = true }, Modifier.fillMaxWidth()) {
                Text("У меня уже есть код")
            }
        } else {
            Field("Код восстановления", resetCode, { resetCode = it }, keyboard = KeyboardType.Number)
            PasswordField("Новый пароль (от 8 символов)", newPassword, { newPassword = it })
            PasswordField("Повторите новый пароль", confirmPassword, { confirmPassword = it })
            MainButton(
                label = if (busy) "Обновление…" else "Сохранить новый пароль",
                enabled = !busy && resetCode.isNotBlank() && newPassword.length >= 8 && confirmPassword.isNotEmpty()
            ) {
                busy = true
                infoMsg = null
                aiVm.confirmPasswordReset(login, resetCode, newPassword, confirmPassword) { msg, err ->
                    busy = false
                    isErr = err != null
                    infoMsg = err ?: msg
                    if (err == null) {
                        haptics.success()
                    } else {
                        haptics.error()
                    }
                }
            }
        }
        infoMsg?.let { msg ->
            Text(msg, style = MaterialTheme.typography.bodyMedium, color = if (isErr) c.red else c.green)
        }
    }
}

@Composable
internal fun ChangePasswordSheet(
    aiVm: AiViewModel,
    hasExistingPassword: Boolean,
    dismiss: () -> Unit,
    onChanged: (String) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    var currentPw by rememberSaveable { mutableStateOf("") }
    var newPw by rememberSaveable { mutableStateOf("") }
    var confirmPw by rememberSaveable { mutableStateOf("") }
    var revokeOthers by rememberSaveable { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var errText by remember { mutableStateOf<String?>(null) }

    FlowSheet(title = if (hasExistingPassword) "Смена пароля" else "Установить пароль", close = dismiss) {
        if (hasExistingPassword) {
            PasswordField("Текущий пароль", currentPw, { currentPw = it; errText = null })
        }
        PasswordField("Новый пароль (от 8 символов)", newPw, { newPw = it; errText = null })
        PasswordField("Повторите новый пароль", confirmPw, { confirmPw = it; errText = null })
        SwitchLine(
            label = "Завершить другие сессии",
            checked = revokeOthers,
            toggle = { revokeOthers = it },
            detail = "Выйти на всех остальных устройствах"
        )
        errText?.let { err -> Text(err, style = MaterialTheme.typography.bodyMedium, color = c.red) }
        MainButton(
            label = if (busy) "Сохранение…" else "Обновить пароль",
            enabled = !busy && newPw.length >= 8 && confirmPw.isNotEmpty() && (!hasExistingPassword || currentPw.isNotEmpty())
        ) {
            busy = true
            errText = null
            aiVm.changeAccountPassword(currentPw, newPw, confirmPw, revokeOthers) { revoked, err ->
                busy = false
                if (err != null) {
                    haptics.error()
                    errText = err
                } else {
                    haptics.success()
                    onChanged(if (revoked > 0) "Пароль обновлён. Завершено других сессий: $revoked." else "Пароль успешно обновлён.")
                }
            }
        }
    }
}

@Composable
internal fun ActiveSessionsSheet(
    aiVm: AiViewModel,
    onLogoutAllDevices: () -> Unit,
    dismiss: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    var sessions by remember { mutableStateOf<List<ActiveSessionInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }

    fun reload() {
        loading = true
        aiVm.loadActiveSessions { list, err ->
            loading = false
            sessions = list
            if (err != null) message = err
        }
    }
    LaunchedEffect(Unit) { reload() }

    val fmt = remember { DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm") }

    FlowSheet(title = "Активные сессии", close = dismiss) {
        if (loading) {
            Box(Modifier.fillMaxWidth().padding(vertical = 20.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(26.dp))
            }
        } else {
            sessions.forEach { s ->
                val seen = Instant.ofEpochMilli(s.lastUsedAtEpochMs.coerceAtLeast(s.createdAtEpochMs))
                    .atZone(ZoneId.systemDefault()).format(fmt)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(FlowShape.control)
                        .background(c.raised)
                        .border(1.dp, if (s.current) c.accent.copy(alpha = 0.5f) else Color.Transparent, FlowShape.control)
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(s.deviceName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                            if (s.current) Caption("Текущее", color = c.accent)
                        }
                        Caption("${s.osVersion.ifBlank { s.platform }} · ${s.appVersion}")
                        Caption("Активность: $seen")
                    }
                    if (!s.current) {
                        TextButton({
                            haptics.delete()
                            aiVm.revokeSession(s.sessionId) { err ->
                                message = err ?: "Сессия завершена."
                                reload()
                            }
                        }) {
                            Text("Завершить", color = c.red)
                        }
                    }
                }
            }
            message?.let { msg -> Caption(msg, color = c.accent) }
            TextButton(
                onClick = {
                    haptics.delete()
                    onLogoutAllDevices()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Выйти со всех устройств", color = c.red)
            }
        }
    }
}

@Composable
internal fun EditProfileSheet(
    aiVm: AiViewModel,
    profile: CloudAccountProfile,
    dismiss: () -> Unit,
    onSaved: (String) -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    var displayName by rememberSaveable(profile.userId) { mutableStateOf(profile.displayName) }
    var username by rememberSaveable(profile.userId) { mutableStateOf(profile.username) }
    var bio by rememberSaveable(profile.userId) { mutableStateOf(profile.bio) }
    var recoveryEmail by rememberSaveable(profile.userId) { mutableStateOf(profile.recoveryEmail) }
    var busy by remember { mutableStateOf(false) }
    var errMsg by remember { mutableStateOf<String?>(null) }

    FlowSheet(title = "Редактировать профиль", close = dismiss) {
        Field("Отображаемое имя", displayName, { displayName = it; errMsg = null })
        Field("@логин", username, { username = it.replace(" ", ""); errMsg = null })
        Caption("Изменение логина не затрагивает друзей, переписки и данные. Менять логин можно раз в 7 дней.")
        Field("О себе", bio, { bio = it }, single = false)
        Field("Почта для восстановления (скрыта от других)", recoveryEmail, { recoveryEmail = it; errMsg = null }, keyboard = KeyboardType.Email)
        errMsg?.let { err -> Text(err, style = MaterialTheme.typography.bodyMedium, color = c.red) }
        MainButton(
            label = if (busy) "Сохранение…" else "Сохранить изменения",
            enabled = !busy && displayName.isNotBlank()
        ) {
            busy = true
            errMsg = null
            val cleanNewU = username.trim().removePrefix("@").lowercase()
            val usernameChanged = cleanNewU.isNotBlank() && cleanNewU != profile.username.lowercase()
            aiVm.updateAccountProfile(
                displayName = displayName,
                bio = bio,
                recoveryEmail = recoveryEmail
            ) { err ->
                if (err != null) {
                    busy = false
                    haptics.error()
                    errMsg = err
                } else if (usernameChanged) {
                    aiVm.changeAccountUsername(cleanNewU) { uErr ->
                        busy = false
                        if (uErr != null) {
                            haptics.error()
                            errMsg = uErr
                        } else {
                            haptics.success()
                            onSaved("Профиль и логин @$cleanNewU обновлены.")
                        }
                    }
                } else {
                    busy = false
                    haptics.success()
                    onSaved("Профиль обновлён.")
                }
            }
        }
    }
}

@Composable
internal fun PasswordField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = LocalFlow.current
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth(),
        label = { Text(label) },
        shape = FlowShape.control,
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton({ visible = !visible }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text(if (visible) "Скрыть" else "Показать", style = MaterialTheme.typography.labelSmall, color = c.accent)
            }
        },
        colors = flowTextFieldColors()
    )
}
