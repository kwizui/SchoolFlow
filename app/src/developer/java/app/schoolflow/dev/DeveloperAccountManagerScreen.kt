package app.schoolflow.dev

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.ai.AiViewModel
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.ui.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private val testTiers = listOf("FREE", "LITE", "PRO", "ULTRA", "LIFETIME")
private data class TestAccount(
    val id: String = "",
    val username: String = "",
    val displayName: String = "",
    val bio: String = "",
    val tier: String = "FREE"
)

private fun JsonObject.testAccount() = TestAccount(
    string("userId"), string("username").lowercase(), string("displayName"), string("bio"), string("tier")
)

@Composable
internal fun DeveloperAccountManagerScreen(aiVm: AiViewModel, back: () -> Unit) {
    val services = developerServices()
    val session = services.sessionManager()
    val sessions = remember(services) { DeveloperSessions(session, services.secureTokenStore(), services.syncEngine()) }
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val c = LocalFlow.current
    var editable by remember { mutableStateOf<TestAccount?>(null) }
    var accounts by remember { mutableStateOf(emptyList<TestAccount>()) }
    var pendingDelete by remember { mutableStateOf<TestAccount?>(null) }
    var purge by remember { mutableStateOf(false) }
    var verified by remember { mutableStateOf(false) }
    var canActivate by remember { mutableStateOf(false) }
    var canReturn by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var keyInput by remember { mutableStateOf("") }

    suspend fun refresh() {
        val userId = session.currentTokens()?.userId
        val saved = sessions.saved()
        canReturn = saved != null && saved.serverUrl == session.baseUrl() && (userId == null || userId == saved.testUserId)
        if (canReturn || userId == null) {
            verified = false
            canActivate = false
            accounts = emptyList()
            return
        }
        when (val status = session.authorizedJsonRequest("GET", "/v1/dev/status")) {
            is CloudApiResult.Error -> {
                verified = false
                canActivate = status.code == "developer_role_required" || status.code == "developer_required"
                accounts = emptyList()
                if (!canActivate) feedback = status.message to true
            }
            is CloudApiResult.Success -> {
                verified = status.data.flag("developerVerified") && status.data.string("environment") == "development"
                canActivate = false
                if (verified) when (val list = session.authorizedJsonRequest("GET", "/v1/dev/accounts")) {
                    is CloudApiResult.Success -> accounts = (list.data["accounts"] as? JsonArray).orEmpty().mapNotNull { item ->
                        (item as? JsonObject)?.testAccount()?.takeIf { it.id.isNotBlank() }
                    }
                    is CloudApiResult.Error -> feedback = list.message to true
                }
            }
        }
    }

    fun <T> action(
        message: String,
        operation: suspend () -> CloudApiResult<T>,
        completed: () -> Unit = {}
    ) {
        if (busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                when (val result = safelyUseDeveloperApi(operation)) {
                    is CloudApiResult.Error -> feedback = result.message to true
                    is CloudApiResult.Success -> {
                        completed()
                        feedback = message to false
                        refresh()
                    }
                }
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(settings.account.userId, settings.serverUrl) {
        refresh()
    }

    FlowPage {
        item("header") { FlowTitle("Менеджер тестовых аккаунтов", back = back) }
        feedback?.let { (message, failed) ->
            item("feedback") { Caption(message, color = if (failed) c.red else c.green) }
        }

        when {
            canReturn -> item("return") {
                Panel {
                    Section("Тестовая сессия", "@${settings.account.username.lowercase()}")
                    MainButton("Вернуться в аккаунт разработчика", enabled = !busy) {
                        action("Сессия разработчика восстановлена.", sessions::restorePrimary, aiVm::resetAccountViews)
                    }
                }
            }
            !settings.account.signedIn -> item("signin") {
                Panel { Quiet("Создайте аккаунт или войдите на Development-сервере через «Аккаунт».") }
            }
            canActivate -> item("activate") {
                Panel {
                    Section("Активация роли Developer")
                    PasswordField("Ключ разработчика", keyInput, { keyInput = it.trim().uppercase() })
                    MainButton("Активировать ключ", enabled = !busy && keyInput.isNotBlank()) {
                        val input = keyInput
                        keyInput = ""
                        action("Роль Developer подтверждена сервером.", {
                            session.authorizedJsonRequest("POST", "/v1/developer-keys/activate", buildJsonObject { put("key", input) })
                        }) { aiVm.refreshCloudProfile() }
                    }
                }
            }
            verified -> {
                item("actions") {
                    Panel {
                        Section("Тестовые аккаунты", "${accounts.size} из 50")
                        MainButton("Создать аккаунт", enabled = !busy && accounts.size < 50) { editable = TestAccount() }
                        if (accounts.isNotEmpty()) TextButton({ purge = true }, enabled = !busy) {
                            Text("Удалить все тестовые аккаунты", color = c.red)
                        }
                    }
                }
                item("grant-subscriptions") {
                    GrantSubscriptionPanel(aiVm = aiVm)
                }
                items(accounts, key = { it.id }) { account ->
                    Panel {
                        Section(account.displayName.ifBlank { "@${account.username}" }, "@${account.username} · ${account.tier}")
                        if (account.bio.isNotBlank()) Caption(account.bio)
                        MainButton("Переключиться", enabled = !busy) {
                            action("Тестовая сессия открыта.", { sessions.switchTo(account.id) }, aiVm::resetAccountViews)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton({ editable = account }, enabled = !busy) { Text("Изменить") }
                            TextButton({ pendingDelete = account }, enabled = !busy) { Text("Удалить", color = c.red) }
                        }
                    }
                }
            }
            else -> item("refresh") {
                MainButton("Проверить сервер и роль", enabled = !busy) { scope.launch { refresh() } }
            }
        }
    }

    editable?.let { account ->
        TestAccountEditor(account, busy, { editable = null }) { updated ->
            val exists = account.id.isNotBlank()
            val path = if (exists) "/v1/dev/accounts/${account.id}" else "/v1/dev/accounts"
            action(if (exists) "Профиль обновлён." else "Тестовый аккаунт создан.", {
                session.authorizedJsonRequest(if (exists) "PATCH" else "POST", path, buildJsonObject {
                    put("username", updated.username)
                    put("displayName", updated.displayName)
                    put("bio", updated.bio)
                    put("tier", updated.tier)
                })
            }) { editable = null }
        }
    }
    pendingDelete?.let { account ->
        Confirm("Удалить @${account.username}?", "Тестовый аккаунт и связанные данные будут удалены.", "Удалить", { pendingDelete = null }) {
            pendingDelete = null
            action("Тестовый аккаунт удалён.", { session.authorizedJsonRequest("DELETE", "/v1/dev/accounts/${account.id}") })
        }
    }
    if (purge) {
        Confirm("Удалить все тестовые аккаунты?", "Это действие удалит созданные вами тестовые аккаунты и их данные.", "Удалить все", { purge = false }) {
            purge = false
            action("Тестовые аккаунты удалены.", { session.authorizedJsonRequest("DELETE", "/v1/dev/accounts") })
        }
    }
}

@Composable
private fun TestAccountEditor(account: TestAccount, busy: Boolean, close: () -> Unit, save: (TestAccount) -> Unit) {
    var draft by remember(account) { mutableStateOf(account) }
    val title = if (account.id.isBlank()) "Создать тестовый аккаунт" else "Изменить тестовый аккаунт"
    FlowSheet(title = title, close = close, confirmDismiss = { !busy }) {
        Field("@логин", draft.username, { draft = draft.copy(username = it.removePrefix("@").lowercase()) })
        Field("Отображаемое имя", draft.displayName, { draft = draft.copy(displayName = it) })
        Field("О себе", draft.bio, { draft = draft.copy(bio = it.take(160)) })
        DeveloperDropdown("Тариф", draft.tier, testTiers.map { it to it }) { draft = draft.copy(tier = it) }
        MainButton("Сохранить", enabled = !busy && draft.username.trim().length >= 3 && draft.displayName.isNotBlank()) {
            save(draft.copy(username = draft.username.trim(), displayName = draft.displayName.trim()))
        }
    }
}

@Composable
private fun DeveloperDropdown(label: String, selected: String, choices: List<Pair<String, String>>, change: (String) -> Unit) {
    SelectField(label, choices, choices.firstOrNull { it.first == selected }, { it.second }) { change(it.first) }
}
