package app.schoolflow.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.data.AppConfig
import app.schoolflow.data.SchoolRepository
import app.schoolflow.data.ThemeMode
import app.schoolflow.ui.FlowShape
import app.schoolflow.ui.FlowSpace
import app.schoolflow.ui.JournalBackground
import app.schoolflow.ui.JournalMuted
import app.schoolflow.ui.JournalPill
import app.schoolflow.ui.JournalText
import app.schoolflow.ui.LocalFlow
import app.schoolflow.ui.MainButton
import app.schoolflow.ui.PreviewBackdrop
import app.schoolflow.ui.PreviewNight
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.WidgetCardPreview
import app.schoolflow.ui.WidgetPreviewSize
import app.schoolflow.ui.label
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Dedicated Android AppWidget configuration activity (Android 9–17 & 3rd-party launcher compliant).
 *
 * Guarantees the full AppWidget contract:
 * 1. Immediately sets `RESULT_CANCELED` until the user explicitly confirms adding the widget.
 * 2. Preserves `appWidgetId` across recreation (`savedInstanceState`).
 * 3. Persists the chosen style, forces `AppWidgetManager.updateAppWidget` BEFORE returning,
 *    and only then delivers `RESULT_OK` + `EXTRA_APPWIDGET_ID` and calls `finish()`.
 */
@AndroidEntryPoint
class WidgetConfigureActivity : ComponentActivity() {

    @Inject lateinit var widgetPreferences: WidgetPreferences
    @Inject lateinit var updates: BackgroundUpdates
    @Inject lateinit var repository: SchoolRepository
    @Inject lateinit var styledWidgetRenderer: StyledWidgetRenderer

    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Always default to CANCELED so Back/dismiss/launcher abort never creates an empty zombie widget.
        setResult(RESULT_CANCELED)

        appWidgetId = savedInstanceState?.getInt(KEY_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID || appWidgetId <= 0) {
            finish()
            return
        }

        val manager = AppWidgetManager.getInstance(this)
        val info = manager.getAppWidgetInfo(appWidgetId)
        val kind = WidgetKind.entries.firstOrNull {
            it.provider.name == info?.provider?.className
        } ?: WidgetKind.WIDE

        val bar = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bar, navigationBarStyle = bar)

        setContent {
            var config by remember { mutableStateOf(AppConfig(theme = ThemeMode.AMOLED)) }
            var draft by remember { mutableStateOf(WidgetStyle.forKind(kind)) }
            var saving by remember { mutableStateOf(false) }

            LaunchedEffect(appWidgetId) {
                val loaded = withContext(Dispatchers.IO) {
                    val saved = widgetPreferences.snapshot()
                    val cfg = repository.config()
                    val library = if (saved.legacyRead) saved else widgetPreferences.migrate(cfg, saved)
                    cfg to (library.style(appWidgetId, kind) ?: WidgetStyle.forKind(kind))
                }
                config = loaded.first.copy(theme = ThemeMode.AMOLED)
                draft = loaded.second
            }

            SchoolTheme(config, applySystemBars = false) {
                val c = LocalFlow.current
                val previewSnap = remember(kind, config) {
                    app.schoolflow.ui.previewSnapshot(
                        data = app.schoolflow.data.SchoolData(config = config),
                        now = java.time.ZonedDateTime.now(),
                        moment = app.schoolflow.ui.PreviewMoment.LEFT_7,
                        subjectName = "Алгебра",
                        longName = false,
                        rows = 5
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(JournalBackground)
                        .systemBarsPadding()
                        .padding(horizontal = FlowSpace.gutter, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        text = kind.label,
                        style = MaterialTheme.typography.headlineSmall,
                        color = JournalText
                    )
                    Text(
                        text = "Настройте внешний вид перед добавлением на рабочий стол. Полный редактор доступен в настройках приложения.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JournalMuted
                    )

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(FlowShape.card)
                                .background(c.surface)
                                .padding(14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            WidgetCardPreview(
                                snapshot = previewSnap,
                                style = draft,
                                size = WidgetPreviewSize(kind.name, kind.width, kind.height),
                                backdrop = PreviewBackdrop.DARK,
                                night = PreviewNight.SYSTEM,
                                imageUri = null,
                                maximum = 148.dp,
                                sharedRenderer = styledWidgetRenderer
                            )
                        }

                        // Orientation toggle
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(FlowShape.card)
                                .background(c.surface)
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Ориентация",
                                style = MaterialTheme.typography.titleSmall,
                                color = JournalText
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                JournalPill(
                                    label = "Вертикально",
                                    outlined = draft.orientation != WidgetLayoutOrientation.VERTICAL
                                ) {
                                    draft = draft.copy(orientation = WidgetLayoutOrientation.VERTICAL)
                                }
                                JournalPill(
                                    label = "Горизонтально",
                                    outlined = draft.orientation != WidgetLayoutOrientation.HORIZONTAL
                                ) {
                                    draft = draft.copy(orientation = WidgetLayoutOrientation.HORIZONTAL)
                                }
                            }
                        }

                        // Fill available space toggle
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(FlowShape.card)
                                .background(c.surface)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = copyText(R.string.widget_adapt_fill),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = JournalText
                                )
                                Text(
                                    text = copyText(R.string.widget_adapt_fill_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = JournalMuted
                                )
                            }
                            Switch(
                                checked = draft.adaptation.fillSpace,
                                onCheckedChange = { checked ->
                                    draft = draft.copy(adaptation = draft.adaptation.copy(fillSpace = checked))
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.Black,
                                    checkedTrackColor = c.accent,
                                    uncheckedThumbColor = JournalMuted,
                                    uncheckedTrackColor = c.raised
                                )
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            enabled = !saving,
                            onClick = {
                                setResult(RESULT_CANCELED)
                                finish()
                            }
                        ) {
                            Text(copyText(R.string.copy_otmena))
                        }
                        Box(Modifier.weight(1f)) {
                            MainButton(
                                label = if (saving) "Сохраняем…" else "Добавить виджет",
                                enabled = !saving
                            ) {
                                saving = true
                                confirmAndFinish(draft)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_WIDGET_ID, appWidgetId)
    }

    private fun confirmAndFinish(style: WidgetStyle) {
        val targetId = appWidgetId
        if (targetId == AppWidgetManager.INVALID_APPWIDGET_ID || targetId <= 0) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    widgetPreferences.edit { book -> book.apply(targetId, style) }
                    updates.refreshAndReportWidgets(widgetsOnly = true, force = true)
                }
            }
            val resultValue = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, targetId)
            setResult(RESULT_OK, resultValue)
            finish()
        }
    }

    companion object {
        private const val KEY_WIDGET_ID = "sf_widget_configure_id"
    }
}
