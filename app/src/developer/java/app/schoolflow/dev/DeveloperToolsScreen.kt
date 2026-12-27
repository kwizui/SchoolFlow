package app.schoolflow.dev

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.BuildConfig
import app.schoolflow.ai.AiViewModel
import app.schoolflow.auth.CloudSessionManager
import app.schoolflow.ui.*
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

private data class ServerHealth(
    val version: String,
    val schema: String,
    val environment: String,
    val devEndpointsEnabled: Boolean,
    val latencyMs: Long
)

private data class StorageStats(val dbBytes: Long, val tempBytes: Long)

@Composable
internal fun DeveloperToolsScreen(
    aiVm: AiViewModel, openAccountManager: () -> Unit, back: () -> Unit
) {
    val context = LocalContext.current
    val services = developerServices()
    val session = services.sessionManager()
    val haptics = LocalHaptics.current
    val c = LocalFlow.current
    val scope = rememberCoroutineScope()
    val settings by aiVm.settings.collectAsStateWithLifecycle()
    val sync by aiVm.syncStatus.collectAsStateWithLifecycle()
    val metrics by DeveloperDiagnosticsStore.metrics.collectAsStateWithLifecycle()
    val simulations by DeveloperDiagnosticsStore.simulations.collectAsStateWithLifecycle()
    val startup by DeveloperDiagnosticsStore.startupMs.collectAsStateWithLifecycle()
    val includeSuccesses by DeveloperDiagnosticsStore.includeSuccesses.collectAsStateWithLifecycle()
    var health by remember { mutableStateOf<ServerHealth?>(null) }
    var storage by remember { mutableStateOf<StorageStats?>(null) }
    var activeUrl by remember { mutableStateOf(BuildConfig.DEFAULT_SERVER_URL) }
    var draftUrl by remember { mutableStateOf("") }
    var checkedUrl by remember { mutableStateOf<String?>(null) }
    var editUrl by remember { mutableStateOf(false) }
    var clearCache by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var networkError by remember { mutableStateOf(false) }
    val lastSuccess = metrics.lastOrNull { it.status in 200..299 || it.status == 101 }
    val logTime = remember { DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()) }

    fun refresh() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                activeUrl = session.baseUrl()
                health = fetchHealth(session, activeUrl)
                networkError = health == null
                storage = storageStats(context)
            } finally {
                busy = false
            }
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) showTestNotification(context)
        feedback = if (allowed) "Тестовое уведомление отправлено." else "Android запретил показ уведомлений."
    }

    LaunchedEffect(settings.serverUrl) { refresh() }

    FlowPage {
        item("header") { FlowTitle("Инструменты разработчика", back = back) }
        feedback?.let { message -> item("feedback") { Caption(message, color = c.text) } }
        item("build") {
            Panel {
                Section("Сборка", "${BuildConfig.VERSION_NAME} · ${BuildConfig.EDITION_NAME}")
                Caption("Номер ${BuildConfig.VERSION_CODE} · Git ${BuildConfig.GIT_COMMIT}")
                Caption("API ${health?.version ?: "—"} · схема БД ${health?.schema ?: "—"}")
                Caption("Окружение · ${health?.environment ?: BuildConfig.SERVER_ENVIRONMENT}")
                Caption(activeUrl)
                TextButton({ draftUrl = activeUrl; editUrl = true }, enabled = !busy) { Text("Изменить адрес сервера") }
                SettingLink(Glyph.USER_PLUS, "Менеджер тестовых аккаунтов", null, openAccountManager)
            }
        }
        item("network") {
            Panel {
                Section("Сеть")
                Caption("HTTP-задержка · ${health?.let { "${it.latencyMs} мс" } ?: if (networkError) "сервер недоступен" else "—"}")
                Caption("Последний успешный запрос · ${lastSuccess?.let { logTime.format(Instant.ofEpochMilli(it.atMs)) } ?: "—"}")
                Caption("Авторизация · ${if (settings.account.signedIn) "сессия активна" else "вход не выполнен"}")
                Caption("Синхронизация · ${sync.phase} · в очереди ${sync.pendingCount}")
                TextButton(::refresh, enabled = !busy) { Text("Проверить сеть и API") }
            }
        }
        item("performance") {
            Panel {
                Section("Производительность")
                val runtime = Runtime.getRuntime()
                Caption("Java RAM · ${sizeLabel(runtime.totalMemory() - runtime.freeMemory())} / ${sizeLabel(runtime.maxMemory())}")
                Caption("schoolflow.db · ${storage?.let { sizeLabel(it.dbBytes) } ?: "—"}")
                Caption("Временные файлы · ${storage?.let { sizeLabel(it.tempBytes) } ?: "—"}")
                Caption("Запуск Activity · ${startup?.let { "$it мс" } ?: "—"}")
            }
        }
        item("test") {
            Panel {
                Section("Инструменты тестирования")
                SwitchLine("Симуляция офлайна", NetworkSimulation.OFFLINE in simulations, { enabled ->
                    DeveloperDiagnosticsStore.setSimulation(NetworkSimulation.OFFLINE, enabled)
                    refresh()
                })
                SwitchLine("Задержка сети 1500 мс", NetworkSimulation.SLOW in simulations, {
                    DeveloperDiagnosticsStore.setSimulation(NetworkSimulation.SLOW, it)
                })
                SwitchLine("Ответ сервера 503", NetworkSimulation.UNAVAILABLE in simulations, {
                    DeveloperDiagnosticsStore.setSimulation(NetworkSimulation.UNAVAILABLE, it)
                })
                TextButton({
                    aiVm.syncCloudNow { error -> feedback = error ?: "Ручная синхронизация завершена." }
                }, enabled = settings.account.signedIn) { Text("Принудительная синхронизация") }
                TextButton({ clearCache = true }) { Text("Очистить временный кеш") }
                TextButton({
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        showTestNotification(context)
                        feedback = "Тестовое уведомление отправлено."
                    }
                }) { Text("Показать тестовое уведомление") }
                TextButton({ haptics.success() }) { Text("Проверить тактильный отклик") }
            }
        }
        item("metrics") {
            Panel {
                Section("Журнал API")
                SwitchLine("Показывать успешные запросы", includeSuccesses, {
                    DeveloperDiagnosticsStore.includeSuccesses.value = it
                }, detail = "Экспериментальный журнал сети")
                TextButton({
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText("SchoolFlow DEV diagnostics", DeveloperDiagnosticsStore.export()))
                    feedback = "Обезличенный журнал скопирован."
                }, enabled = metrics.isNotEmpty()) { Text("Экспортировать журнал") }
                val rows = metrics.asReversed().filter { includeSuccesses || it.status == 0 || it.status >= 400 }.take(12)
                if (rows.isEmpty()) Caption("Записей пока нет.")
                rows.forEach { metric ->
                    val status = if (metric.status == 0) "ошибка сети" else metric.status.toString()
                    Caption("${logTime.format(Instant.ofEpochMilli(metric.atMs))} · ${metric.method} ${metric.route} · $status · ${metric.elapsedMs} мс")
                }
            }
        }
    }
    if (editUrl) {
        FlowSheet("Адрес Development-сервера", { editUrl = false }, confirmDismiss = { !busy }) {
            Field("URL", draftUrl, { draftUrl = it })
            TextButton({ draftUrl = BuildConfig.DEFAULT_SERVER_URL }, enabled = !busy) { Text("Адрес по умолчанию") }
            MainButton("Проверить адрес", enabled = !busy) {
                val url = parseDeveloperBaseUrl(draftUrl)
                if (url == null) {
                    feedback = "Укажите адрес HTTP или HTTPS без пути и параметров."
                } else {
                    busy = true
                    scope.launch {
                        try {
                            val saved = DeveloperSessions(session, services.secureTokenStore(), services.syncEngine()).saved()
                            val candidate = fetchHealth(session, url)
                            when {
                                saved != null && session.currentTokens()?.userId == saved.testUserId ->
                                    feedback = "Сначала вернитесь в аккаунт разработчика."
                                candidate?.environment != "development" || !candidate.devEndpointsEnabled ->
                                    feedback = "Этот сервер не подтвердил окружение Development и доступность Developer API."
                                else -> {
                                    editUrl = false
                                    if (url != activeUrl) checkedUrl = url
                                }
                            }
                        } finally {
                            busy = false
                        }
                    }
                }
            }
            feedback?.let { Caption(it, color = c.secondary) }
        }
    }
    checkedUrl?.let { url ->
        Confirm("Переключить сервер?", "Для входа на новом сервере потребуется отдельная сессия.", "Переключить", { checkedUrl = null }) {
            checkedUrl = null
            scope.launch {
                services.syncEngine().withSyncPausedForAccountChange { session.changeServerSession(url) }
                aiVm.resetAccountViews()
                feedback = "Сервер переключён."
            }
        }
    }
    if (clearCache) {
        Confirm("Очистить временный кеш?", "Временные файлы в кеше приложения будут удалены.", "Очистить", { clearCache = false }) {
            clearCache = false
            scope.launch {
                withContext(Dispatchers.IO) {
                    context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                }
                storage = storageStats(context)
                feedback = "Временный кеш очищен."
            }
        }
    }
}

private fun parseDeveloperBaseUrl(input: String): String? {
    val url = input.trim().toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.encodedPath != "/" || url.query != null || url.fragment != null) return null
    return url.toString().trimEnd('/')
}

private suspend fun fetchHealth(session: CloudSessionManager, url: String): ServerHealth? = withContext(Dispatchers.IO) {
    val started = SystemClock.elapsedRealtime()
    try {
        session.sharedOkHttp().newCall(Request.Builder().url("$url/v1/health").build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val obj = Json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
            val cloud = obj["cloud"] as? JsonObject ?: buildJsonObject {}
            ServerHealth(
                obj.string("version"), obj.string("schemaVersion").ifBlank { cloud.string("schemaVersion") },
                obj.string("environment").ifBlank { cloud.string("environment") },
                obj.flag("devEndpointsEnabled") || cloud.flag("devEndpointsEnabled"),
                SystemClock.elapsedRealtime() - started
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

private suspend fun storageStats(context: Context): StorageStats = withContext(Dispatchers.IO) {
    val db = context.getDatabasePath("schoolflow.db")
    val dbSize = db.length() + File(db.path + "-wal").length() + File(db.path + "-shm").length()
    val tempSize = context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    StorageStats(dbSize, tempSize)
}

private fun sizeLabel(bytes: Long): String = "%.1f МБ".format(bytes / (1024.0 * 1024.0))

private fun showTestNotification(context: Context) {
    val notifications = context.getSystemService(NotificationManager::class.java)
    val channelId = "schoolflow_dev_test"
    notifications.createNotificationChannel(NotificationChannel(channelId, "Тесты SchoolFlow DEV", NotificationManager.IMPORTANCE_DEFAULT))
    notifications.notify(
        191, NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("SchoolFlow DEV")
            .setContentText("Тестовое уведомление")
            .setAutoCancel(true)
            .build()
    )
}
