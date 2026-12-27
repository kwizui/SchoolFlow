package app.schoolflow.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.net.Uri
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.ai.AiViewModel
import app.schoolflow.diary.DiaryAuthFlowState
import app.schoolflow.diary.DiaryAuthPreparation
import app.schoolflow.diary.DiaryCustomTabsLauncher
import app.schoolflow.diary.DiaryOAuthManager
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.MeshQrLoginClient
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private enum class MeshAuthStep {
    OAUTH_BROWSER,
    IN_APP_WEBVIEW,
    QR_LOGIN
}

/**
 * Full МЭШ authentication flow adapted from MESH Expressive (MIT License, Copyright (c) 2026 ametistik1337)
 * styled natively in Skull Flow AMOLED Minimalistic design:
 * 1. Primary: Official `login.mos.ru` OAuth 2.0 PKCE via Chrome Custom Tabs (with dynamic client registration).
 * 2. Fallback: Built-in WebView capturing `dnevnik-mes://oauth2redirect`, `diary-po://oauth2redirect`, or `schoolflow://oauth/mesh`.
 * 3. Alternative: Headless `mos.ru` QR-link login with email 2FA support.
 * Supports both «Школа (МЭШ)» (`dnevnik-mes`) and «Колледж (СПО)» (`diary-po`).
 */
@Composable
internal fun MeshAuthSheet(
    aiVm: AiViewModel,
    autoStartBrowser: Boolean = true,
    onAuthenticated: () -> Unit,
    dismiss: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val diary by aiVm.diaryState.collectAsStateWithLifecycle()
    val flowState = diary.authFlowState

    var step by rememberSaveable { mutableStateOf(MeshAuthStep.OAUTH_BROWSER) }
    var isCollege by rememberSaveable { mutableStateOf(false) }
    var webViewUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var webViewPreparing by remember { mutableStateOf(false) }
    var webViewError by remember { mutableStateOf<String?>(null) }
    var didAutoStart by rememberSaveable { mutableStateOf(false) }
    var handledConnected by rememberSaveable { mutableStateOf(false) }
    val openedWithConnected = remember { flowState is DiaryAuthFlowState.Connected }
    var sawNonConnectedSinceOpen by remember { mutableStateOf(!openedWithConnected) }

    fun startExternalOAuth() {
        step = MeshAuthStep.OAUTH_BROWSER
        webViewError = null
        aiVm.beginDiaryAuthorizationAsync(
            activityContext = context.applicationContext ?: context,
            providerId = DiaryProviderId.MESH,
            isCollege = isCollege,
            launchBrowser = true
        )
    }

    fun startInAppWebView() {
        step = MeshAuthStep.IN_APP_WEBVIEW
        webViewUrl = null
        webViewError = null
        webViewPreparing = true
        aiVm.beginDiaryAuthorizationAsync(
            activityContext = context.applicationContext ?: context,
            providerId = DiaryProviderId.MESH,
            isCollege = isCollege,
            launchBrowser = false
        ) { prep ->
            webViewPreparing = false
            when (prep) {
                is DiaryAuthPreparation.Ready -> webViewUrl = prep.launchSpec.authorizeUrl
                is DiaryAuthPreparation.NotConfigured -> webViewError = prep.reason
            }
        }
    }

    LaunchedEffect(Unit) {
        if (openedWithConnected) {
            aiVm.resetDiaryAuthFlowState()
        }
        val currentState = aiVm.diaryState.value.authFlowState
        val isBusyAlready = currentState is DiaryAuthFlowState.Authorizing ||
            currentState is DiaryAuthFlowState.ConnectingAccount ||
            currentState is DiaryAuthFlowState.InitialSyncing
        if (autoStartBrowser && !didAutoStart && !isBusyAlready) {
            didAutoStart = true
            startExternalOAuth()
        }
    }

    LaunchedEffect(flowState) {
        if (flowState !is DiaryAuthFlowState.Connected) {
            sawNonConnectedSinceOpen = true
        } else if (flowState.providerId == DiaryProviderId.MESH && sawNonConnectedSinceOpen && !handledConnected) {
            handledConnected = true
            haptics.success()
            onAuthenticated()
        }
    }

    if (step == MeshAuthStep.IN_APP_WEBVIEW) {
        MeshInAppWebViewDialog(
            url = webViewUrl,
            isPreparing = webViewPreparing,
            error = webViewError ?: (flowState as? DiaryAuthFlowState.AuthError)?.message,
            isCollege = isCollege,
            onDeepLinkCaptured = { uri ->
                step = MeshAuthStep.OAUTH_BROWSER
                webViewUrl = null
                aiVm.handleDiaryOAuthCallback(uri)
            },
            onRetry = { startInAppWebView() },
            onOpenExternalBrowser = { startExternalOAuth() },
            onClose = {
                aiVm.cancelDiaryAuthorization()
                step = MeshAuthStep.OAUTH_BROWSER
            }
        )
        return
    }

    FlowSheet(
        title = "Вход через МЭШ",
        subtitle = if (isCollege) "Колледж" else "Школа",
        close = {
            if (flowState is DiaryAuthFlowState.Authorizing) {
                aiVm.cancelDiaryAuthorization()
            }
            dismiss()
        }
    ) {
        UnifiedSlidingSegmentedControl(
            segments = listOf(false, true),
            selected = isCollege,
            onSelect = { selectedCollege ->
                if (isCollege != selectedCollege) {
                    isCollege = selectedCollege
                    aiVm.resetDiaryAuthFlowState()
                }
            }
        ) { college, _ ->
            SegmentLabel(if (college) "Колледж" else "Школа")
        }

        if (step == MeshAuthStep.QR_LOGIN) {
            MeshQrLoginSection(
                onToken = { token, jar ->
                    step = MeshAuthStep.OAUTH_BROWSER
                    aiVm.completeMeshQrLogin(token, jar, isCollege = isCollege)
                },
                onBackToBrowser = {
                    step = MeshAuthStep.OAUTH_BROWSER
                }
            )
            return@FlowSheet
        }

        when (flowState) {
            is DiaryAuthFlowState.Authorizing -> {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = c.accent)
                        Text("Ожидание входа…", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.text)
                    }
                    MainButton(label = "Открыть браузер снова") {
                        DiaryCustomTabsLauncher.openOfficialPage(context.applicationContext ?: context, flowState.authorizeUrl)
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
                        Text("Загрузка данных…", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.text)
                    }
                }
            }

            is DiaryAuthFlowState.Connected -> {
                Panel {
                    Text("Вход выполнен", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.green)
                    Quiet("${flowState.displayName} · уроков: ${flowState.outcome.lessonsImported}, оценок: ${flowState.outcome.gradesAdded}, заданий: ${flowState.outcome.homeworkAdded}.")
                    MainButton(label = "Продолжить", onClick = onAuthenticated)
                }
            }

            is DiaryAuthFlowState.AuthError -> {
                Panel {
                    Text("Ошибка входа", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.red)
                    Quiet(flowState.message)
                }
            }

            is DiaryAuthFlowState.OAuthNotConfigured -> {
                Panel {
                    Text("Не удалось начать вход", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.amber)
                    Quiet(flowState.reason)
                }
            }

            is DiaryAuthFlowState.SessionExpired -> {
                Panel {
                    Text("Сессия истекла", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.amber)
                    Quiet(flowState.message)
                }
            }

            DiaryAuthFlowState.Idle -> Unit
        }

        val busy = flowState is DiaryAuthFlowState.ConnectingAccount || flowState is DiaryAuthFlowState.InitialSyncing
        if (flowState !is DiaryAuthFlowState.Authorizing && flowState !is DiaryAuthFlowState.Connected) {
            MainButton(
                label = if (flowState is DiaryAuthFlowState.AuthError) "Повторить вход через браузер" else "Войти через браузер",
                enabled = !busy,
                onClick = {
                    haptics.tap()
                    startExternalOAuth()
                }
            )
        }

        Button(
            onClick = {
                haptics.tap()
                startInAppWebView()
            },
            enabled = !busy,
            shape = FlowShape.control,
            colors = ButtonDefaults.buttonColors(
                containerColor = c.surface,
                contentColor = c.text,
                disabledContainerColor = c.recessed,
                disabledContentColor = c.tertiary
            ),
            elevation = null,
            modifier = Modifier.fillMaxWidth().heightIn(min = FlowSpace.touch)
        ) {
            Text("Войти во встроенном окне", textAlign = TextAlign.Center)
        }

        TextButton(
            onClick = {
                haptics.tap()
                aiVm.resetDiaryAuthFlowState()
                step = MeshAuthStep.QR_LOGIN
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Войти по QR-ссылке")
        }

        if (flowState is DiaryAuthFlowState.Authorizing) {
            TextButton(
                onClick = {
                    aiVm.cancelDiaryAuthorization()
                    dismiss()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отмена", color = c.secondary)
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun MeshInAppWebViewDialog(
    url: String?,
    isPreparing: Boolean,
    error: String?,
    isCollege: Boolean,
    onDeepLinkCaptured: (Uri) -> Unit,
    onRetry: () -> Unit,
    onOpenExternalBrowser: () -> Unit,
    onClose: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    var pageProgress by remember { mutableIntStateOf(0) }
    var isPageLoading by remember { mutableStateOf(true) }
    var webViewError by remember { mutableStateOf<String?>(null) }
    var lastLoadedUrl by remember { mutableStateOf<String?>(null) }
    val latestDeepLinkCallback by rememberUpdatedState(onDeepLinkCaptured)

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(c.background)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(c.surface)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = onClose) { Text("Закрыть") }
                Column(Modifier.weight(1f)) {
                    Text(
                        if (isCollege) "МЭШ · Колледж" else "МЭШ",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = c.text
                    )
                }
                TextButton(onClick = onOpenExternalBrowser) { Text("Браузер") }
            }
            FlowDivider()

            Box(Modifier.fillMaxSize()) {
                val displayError = error ?: webViewError
                when {
                    displayError != null -> {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
                        ) {
                            Text("Ошибка загрузки страницы входа", style = MaterialTheme.typography.titleMedium, color = c.red)
                            Text(displayError, style = MaterialTheme.typography.bodyMedium, color = c.secondary, textAlign = TextAlign.Center)
                            MainButton("Повторить") {
                                webViewError = null
                                lastLoadedUrl = null
                                onRetry()
                            }
                            TextButton(onOpenExternalBrowser) { Text("Открыть во внешнем браузере") }
                        }
                    }

                    url.isNullOrBlank() || isPreparing -> {
                        Column(
                            Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
                        ) {
                            CircularProgressIndicator(color = c.accent)
                            Caption("Подготовка страницы входа mos.ru…")
                        }
                    }

                    else -> {
                        AndroidView<android.view.View>(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                runCatching {
                                    WebView(ctx).apply {
                                        clearCache(true)
                                        settings.apply {
                                            javaScriptEnabled = true
                                            domStorageEnabled = true
                                            @Suppress("DEPRECATION")
                                            databaseEnabled = true
                                            allowFileAccess = false
                                            allowContentAccess = false
                                            useWideViewPort = true
                                            loadWithOverviewMode = true
                                            javaScriptCanOpenWindowsAutomatically = false
                                            setSupportMultipleWindows(false)
                                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                            userAgentString = userAgentString.replace("; wv", "")
                                        }
                                        val cookieManager = CookieManager.getInstance()
                                        cookieManager.removeAllCookies(null)
                                        cookieManager.flush()
                                        cookieManager.setAcceptCookie(true)
                                        cookieManager.setAcceptThirdPartyCookies(this, true)

                                        webViewClient = object : WebViewClient() {
                                            private var deepLinkCaptured = false

                                            override fun shouldOverrideUrlLoading(
                                                view: WebView?,
                                                request: WebResourceRequest?
                                            ): Boolean {
                                                val reqUri = request?.url ?: return false
                                                if (DiaryOAuthManager.isSupportedOAuthRedirect(reqUri)) {
                                                    if (!deepLinkCaptured) {
                                                        deepLinkCaptured = true
                                                        // Defer teardown out of Chromium's navigation callback stack
                                                        // so WebView is never destroyed synchronously while attached.
                                                        val callback = { latestDeepLinkCallback(reqUri) }
                                                        if (view != null) view.post(callback) else callback()
                                                    }
                                                    return true
                                                }
                                                val scheme = reqUri.scheme?.lowercase().orEmpty()
                                                if (scheme != "https") {
                                                    return true
                                                }
                                                return false
                                            }

                                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                                isPageLoading = true
                                            }

                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                isPageLoading = false
                                            }

                                            override fun onReceivedError(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                                error: WebResourceError?
                                            ) {
                                                if (request?.isForMainFrame == true) {
                                                    isPageLoading = false
                                                    webViewError = "Ошибка загрузки (${error?.errorCode}): ${error?.description}"
                                                }
                                            }

                                            override fun onReceivedSslError(
                                                view: WebView?,
                                                handler: SslErrorHandler?,
                                                error: SslError?
                                            ) {
                                                handler?.cancel()
                                                val failedUrl = error?.url.orEmpty()
                                                val failedHost = runCatching { Uri.parse(failedUrl).host?.lowercase().orEmpty() }.getOrDefault("")
                                                val currentMainHost = runCatching { Uri.parse(view?.url.orEmpty()).host?.lowercase().orEmpty() }.getOrDefault("")
                                                val isMain = failedHost.isNotBlank() && (
                                                    failedHost == currentMainHost ||
                                                        failedHost == "login.mos.ru" ||
                                                        failedHost == "school.mos.ru" ||
                                                        failedHost == "esia.gosuslugi.ru"
                                                    )
                                                if (isMain) {
                                                    isPageLoading = false
                                                    val safeUrl = app.schoolflow.diary.session.SessionDiagnostics.safePath(failedUrl)
                                                    webViewError = "Ошибка SSL-сертификата (${error?.primaryError}): $safeUrl"
                                                }
                                            }
                                        }

                                        webChromeClient = object : WebChromeClient() {
                                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                pageProgress = newProgress
                                                if (newProgress >= 100) isPageLoading = false
                                            }
                                        }

                                        lastLoadedUrl = url
                                        loadUrl(url)
                                    }
                                }.getOrElse {
                                    isPageLoading = false
                                    webViewError = "Встроенный браузер недоступен на устройстве. Используйте вход через браузер или QR-ссылку."
                                    android.view.View(ctx)
                                }
                            },
                            update = { view ->
                                val wv = view as? WebView ?: return@AndroidView
                                if (url.isNotBlank() && lastLoadedUrl != url) {
                                    lastLoadedUrl = url
                                    runCatching { wv.loadUrl(url) }
                                }
                            },
                            onRelease = { view ->
                                val wv = view as? WebView ?: return@AndroidView
                                runCatching {
                                    wv.stopLoading()
                                    (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                                    wv.webViewClient = WebViewClient()
                                    wv.webChromeClient = null
                                    wv.removeAllViews()
                                    CookieManager.getInstance().removeAllCookies(null)
                                    CookieManager.getInstance().flush()
                                    android.webkit.WebStorage.getInstance().deleteAllData()
                                    wv.destroy()
                                }
                            }
                        )

                        if (isPageLoading && pageProgress < 100) {
                            LinearProgressIndicator(
                                progress = { pageProgress / 100f },
                                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter),
                                color = c.accent
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MeshQrLoginSection(
    onToken: (String, Map<String, String>) -> Unit,
    onBackToBrowser: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var awaitingEmail by remember { mutableStateOf(false) }
    var emailInput by remember { mutableStateOf("") }
    val emailDeferred = remember { mutableStateOf<CompletableDeferred<String?>?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            job?.cancel()
            emailDeferred.value?.cancel()
        }
    }

    fun openLink(value: String) {
        val parsed = runCatching { Uri.parse(value.trim()) }.getOrNull()
        if (parsed == null || !parsed.scheme.equals("https", ignoreCase = true)) {
            error = "Небезопасная ссылка."
            return
        }
        val opened = runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, parsed))
        }.isSuccess
        if (!opened) error = "Не удалось открыть ссылку."
    }

    fun startQr() {
        if (running) return
        running = true
        error = null
        link = null
        status = "Подготовка QR-сессии…"
        awaitingEmail = false
        emailInput = ""
        val client = MeshQrLoginClient()
        job = scope.launch {
            try {
                client.run(
                    timeoutMs = 300_000L,
                    onLink = { value ->
                        link = value
                        status = "Отсканируйте QR или откройте ссылку и подтвердите вход в МЭШ"
                    },
                    onStatus = { status = it },
                    onEmailCodeRequired = {
                        awaitingEmail = true
                        status = "Введите код подтверждения из письма МЭШ"
                        val deferred = CompletableDeferred<String?>()
                        emailDeferred.value = deferred
                        val code = deferred.await()
                        awaitingEmail = false
                        emailDeferred.value = null
                        code
                    },
                    onToken = { token, snapshot ->
                        running = false
                        link = null
                        status = ""
                        emailInput = ""
                        onToken(token, snapshot)
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "QR-вход не удался."
                link = null
                running = false
                awaitingEmail = false
                emailInput = ""
            }
        }
    }

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(FlowSpace.compact)
    ) {
        Text("Вход по QR-ссылке", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = c.text)
        Quiet("Отсканируйте QR телефоном или откройте ссылку на устройстве, где уже выполнен вход в МЭШ.")

        MainButton(
            label = when {
                running && link == null -> "Получение QR-ссылки…"
                link != null -> "Открыть ссылку"
                else -> "Получить QR-ссылку"
            },
            enabled = !running || link != null
        ) {
            val currentLink = link
            if (currentLink != null) openLink(currentLink) else startQr()
        }

            link?.let { qrPayload ->
            val bitmap by androidx.compose.runtime.produceState<Bitmap?>(initialValue = null, key1 = qrPayload) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    encodeMeshQrBitmap(qrPayload)
                }
            }
            if (bitmap != null) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .padding(12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = bitmap!!.asImageBitmap(),
                        contentDescription = "QR-ссылка для входа в МЭШ",
                        modifier = Modifier.size(210.dp)
                    )
                }
            }
        }

        if (status.isNotBlank()) Caption(status)

        if (awaitingEmail) {
            Field(
                label = "Код из письма",
                value = emailInput,
                onChange = { emailInput = it },
                keyboard = KeyboardType.Number
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)) {
                Box(Modifier.weight(1f)) {
                    MainButton("Подтвердить") {
                        emailDeferred.value?.complete(emailInput.trim())
                        emailDeferred.value = null
                    }
                }
                TextButton(
                    onClick = {
                        emailDeferred.value?.complete(null)
                        emailDeferred.value = null
                        emailInput = ""
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Отмена")
                }
            }
        }

        error?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = c.red)
        }

        TextButton(
            onClick = {
                job?.cancel()
                job = null
                running = false
                link = null
                onBackToBrowser()
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Назад к входу через браузер")
        }
    }
}

internal fun encodeMeshQrBitmap(payload: String): Bitmap? = runCatching {
    val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0)
    val quiet = 4
    val scale = (1024 / (matrix.width + quiet * 2)).coerceAtLeast(1)
    val side = (matrix.width + quiet * 2) * scale
    val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(AndroidColor.WHITE)
    val paint = Paint().apply {
        color = AndroidColor.BLACK
        isAntiAlias = false
    }
    val offset = quiet * scale
    for (y in 0 until matrix.height) {
        var x = 0
        while (x < matrix.width) {
            if (matrix.get(x, y)) {
                var run = x + 1
                while (run < matrix.width && matrix.get(run, y)) run++
                canvas.drawRect(
                    (offset + x * scale).toFloat(),
                    (offset + y * scale).toFloat(),
                    (offset + run * scale).toFloat(),
                    (offset + (y + 1) * scale).toFloat(),
                    paint
                )
                x = run
            } else {
                x++
            }
        }
    }
    bitmap
}.getOrNull()
