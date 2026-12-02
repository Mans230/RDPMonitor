package io.github.mans230.rdpmonitor.surface

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.view.View
import android.widget.RemoteViews
import io.github.mans230.rdpmonitor.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ServerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                val summary = SurfaceCache.load(appContext)
                val launch = PendingIntent.getActivity(
                    appContext,
                    0,
                    SurfaceLaunch.intent(appContext),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                for (widgetId in appWidgetIds) {
                    val views = widgetViews(appContext, summary, launch)
                    appWidgetManager.updateAppWidget(widgetId, views)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

internal fun widgetViews(context: Context, summary: SurfaceSummary, launch: PendingIntent): RemoteViews =
    RemoteViews(context.packageName, R.layout.server_widget).apply {
        setTextViewText(R.id.widget_server, summary.server)
        setTextViewText(R.id.widget_metrics, summary.metrics)
        setTextViewText(R.id.widget_status, summary.status)
        setTextViewText(R.id.widget_last_reading, summary.lastReading)
        setViewVisibility(R.id.widget_setup, if (summary.setup) View.VISIBLE else View.GONE)
        setOnClickPendingIntent(R.id.widget_root, launch)
    }
