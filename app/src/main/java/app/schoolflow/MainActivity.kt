package app.schoolflow

import app.schoolflow.dev.EditionRuntime
import android.os.SystemClock
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import app.schoolflow.ai.AiViewModel
import app.schoolflow.digital.DigitalAssignmentViewModel
import app.schoolflow.domain.dateOrNull
import app.schoolflow.meals.MealsViewModel
import app.schoolflow.olympiads.OlympiadsViewModel
import app.schoolflow.rating.ClassRatingViewModel
import app.schoolflow.ui.SchoolRoot
import app.schoolflow.ui.isDark
import app.schoolflow.ui.readThemeMirror
import app.schoolflow.ui.resolveFlowColors
import app.schoolflow.workbook.WorkbookViewModel
import dagger.hilt.android.AndroidEntryPoint

internal enum class WidgetDestination { SCHEDULE, LESSON, GRADES, SETUP, WIDGETS, HOME, TASKS }

internal data class WidgetRequest(
    val destination: WidgetDestination,
    val day: Long? = null,
    val lessonId: String? = null,
    val widgetId: Int? = null
)

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<SchoolViewModel>()
    private val aiViewModel by viewModels<AiViewModel>()
    private val digitalViewModel by viewModels<DigitalAssignmentViewModel>()
    private val classRatingViewModel by viewModels<ClassRatingViewModel>()
    private val workbookViewModel by viewModels<WorkbookViewModel>()
    private val mealsViewModel by viewModels<MealsViewModel>()
    private val olympiadsViewModel by viewModels<OlympiadsViewModel>()
    private var widgetRequest by mutableStateOf<WidgetRequest?>(null)

    override fun attachBaseContext(newBase: Context) {
        val configuration = Configuration().apply { setLocale(SchoolCopy.locale) }
        super.attachBaseContext(newBase.createConfigurationContext(configuration))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val started = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        val initialTheme = readThemeMirror(this)
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bar = if (initialTheme.isDark(systemDark)) SystemBarStyle.dark(Color.TRANSPARENT)
            else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bar, navigationBarStyle = bar)
        window.setBackgroundDrawable(ColorDrawable(resolveFlowColors(initialTheme, systemDark).background.toArgb()))
        val hasOAuthRedirect = intent?.action == Intent.ACTION_VIEW &&
            intent.data?.let { app.schoolflow.diary.DiaryOAuthManager.isSupportedOAuthRedirect(it) } == true
        if (savedInstanceState == null || hasOAuthRedirect) accept(intent)
        setContent {
            SchoolRoot(
                vm = viewModel,
                aiVm = aiViewModel,
                request = widgetRequest,
                initialTheme = initialTheme,
                digitalVm = digitalViewModel,
                ratingVm = classRatingViewModel,
                workbookVm = workbookViewModel,
                mealsVm = mealsViewModel,
                olympiadsVm = olympiadsViewModel
            ) { widgetRequest = null }
        }
        if (EditionRuntime.isDeveloperEdition && savedInstanceState == null) {
            window.decorView.post { EditionRuntime.markAppStartup(SystemClock.elapsedRealtime() - started) }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshBackground()
        aiViewModel.onDiaryHostResumed()
        aiViewModel.syncAllIfSignedIn(
            minIntervalMs = app.schoolflow.sync.CacheFreshnessPolicy.FREQUENT_SYNC_TTL_MS,
            diaryMinIntervalMs = app.schoolflow.sync.CacheFreshnessPolicy.PERIODIC_DIARY_TTL_MS
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        accept(intent)
    }

    private fun accept(intent: Intent) {
        val dataUri = intent.data
        if (intent.action == Intent.ACTION_VIEW &&
            dataUri != null &&
            app.schoolflow.diary.DiaryOAuthManager.isSupportedOAuthRedirect(dataUri)
        ) {
            intent.data = null
            aiViewModel.markDiaryOAuthCallbackArriving()
            aiViewModel.handleDiaryOAuthCallback(dataUri)
            return
        }
        val day = dataUri?.pathSegments?.firstOrNull()?.toLongOrNull()?.takeIf { it.dateOrNull() != null }
        widgetRequest = when (intent.action) {
            AppWidgetManager.ACTION_APPWIDGET_CONFIGURE -> {
                val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID && widgetId > 0) {
                    // Delegate to dedicated WidgetConfigureActivity if a cached launcher shortcut still targets MainActivity.
                    startActivity(
                        Intent(this, app.schoolflow.widget.WidgetConfigureActivity::class.java)
                            .setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
                            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                            .addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
                    )
                } else {
                    setResult(RESULT_CANCELED)
                }
                finish()
                null
            }
            ACTION_WIDGETS -> WidgetRequest(WidgetDestination.WIDGETS,
                widgetId = intent.data?.pathSegments?.firstOrNull()?.toIntOrNull()?.takeIf { it > 0 })
            ACTION_HOME -> WidgetRequest(WidgetDestination.HOME)
            ACTION_TASKS -> WidgetRequest(WidgetDestination.TASKS)
            ACTION_ADD_GRADE -> WidgetRequest(WidgetDestination.GRADES)
            ACTION_GRADES -> WidgetRequest(WidgetDestination.GRADES)
            ACTION_SETUP -> WidgetRequest(WidgetDestination.SETUP)
            ACTION_SCHEDULE -> WidgetRequest(WidgetDestination.SCHEDULE, day)
            ACTION_LESSON -> WidgetRequest(WidgetDestination.LESSON, day, intent.data?.pathSegments?.getOrNull(1))
            else -> null
        }
    }

    companion object {
        internal const val ACTION_WIDGETS = "app.schoolflow.WIDGET_SETTINGS"
        internal const val ACTION_HOME = "app.schoolflow.WIDGET_HOME"
        internal const val ACTION_TASKS = "app.schoolflow.WIDGET_TASKS"
        internal const val ACTION_SCHEDULE = "app.schoolflow.WIDGET_SCHEDULE"
        internal const val ACTION_LESSON = "app.schoolflow.WIDGET_LESSON"
        internal const val ACTION_GRADES = "app.schoolflow.WIDGET_GRADES"
        internal const val ACTION_SETUP = "app.schoolflow.WIDGET_SETUP"
        const val ACTION_ADD_GRADE = "app.schoolflow.ADD_GRADE"
    }
}
