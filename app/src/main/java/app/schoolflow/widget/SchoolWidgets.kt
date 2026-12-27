package app.schoolflow.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import android.util.Log
import app.schoolflow.R
import app.schoolflow.SchoolApp
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@kotlinx.serialization.Serializable
internal enum class WidgetKind(val provider: Class<out AppWidgetProvider>, val layout: Int, val width: Int, val height: Int) {
    SMALL(CurrentSmallWidget::class.java, R.layout.widget_small, 112, 110),
    STRIP(CurrentStripWidget::class.java, R.layout.widget_strip, 210, 42),
    WIDE(CurrentWideWidget::class.java, R.layout.widget_wide, 210, 106),
    DAY(TimetableWidget::class.java, R.layout.widget_day, 210, 235),
    GRADES(PerformanceWidget::class.java, R.layout.widget_grades, 210, 42)
}

abstract class SchoolWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = update(context, force = false)
    override fun onDeleted(context: Context, appWidgetIds: IntArray) = update(context, removed = appWidgetIds)
    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) =
        update(context, restored = oldWidgetIds to newWidgetIds, force = true)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = update(context, force = true)

    private fun update(
        context: Context,
        removed: IntArray? = null,
        restored: Pair<IntArray, IntArray>? = null,
        force: Boolean = false
    ) {
        val token = goAsync()
        val appContext = context.applicationContext
        val updates = EntryPointAccessors.fromApplication(appContext, BackgroundEntry::class.java).updates()
        val scope = (appContext as? SchoolApp)?.appScope ?: CoroutineScope(Dispatchers.IO)
        scope.launch {
            try {
                removed?.let { updates.removeStyles(it) }
                restored?.let { updates.restoreStyles(it.first, it.second) }
                updates.refresh(widgetsOnly = true, force = force)
            }
            catch (e: Exception) { Log.w("SchoolWidget", "Could not refresh the widget: ${e.javaClass.simpleName}") }
            finally { token?.finish() }
        }
    }
}

class CurrentSmallWidget : SchoolWidget()
class CurrentStripWidget : SchoolWidget()
class CurrentWideWidget : SchoolWidget()
class TimetableWidget : SchoolWidget()
class PerformanceWidget : SchoolWidget()

