package io.github.mans230.rdpmonitor

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.Instant

private const val EXPIRE = "io.github.mans230.rdpmonitor.EXPIRE_FLEET_WIDGET"

internal fun googleWidgetReading(
    reading: GoogleOfflineReading?, locked: Boolean, now: Long
): GoogleOfflineReading? = reading?.takeIf { !locked && it.validAt(now) }

internal fun widgetLocked(context: Context) = googlePrivacyLocked(context) ||
    context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false

/** Never send identifiers, a credential, detailed metrics or a hidden copy to the launcher. */
internal fun updateGoogleWidget(context: Context, reading: GoogleOfflineReading?) {
    runCatching {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, GooglePrivacyWidget::class.java))
        if (ids.isEmpty()) return
        val visible = if (reading == null) null else
            googleWidgetReading(reading, widgetLocked(context), Instant.now().epochSecond)
        val launch = Intent().setClassName(context, LINKED_MACHINES)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val views = RemoteViews(context.packageName, R.layout.google_privacy_widget).apply {
            setOnClickPendingIntent(R.id.google_widget, PendingIntent.getActivity(
                context, 0, launch, PendingIntent.FLAG_IMMUTABLE))
            setTextViewText(R.id.google_widget_counts, if (visible == null)
                context.getString(R.string.google_widget_open) else context.getString(
                    R.string.google_widget_counts, visible.online, visible.total, visible.open))
            setTextViewText(R.id.google_widget_stamp, if (visible == null) "" else
                context.getString(R.string.google_widget_stamp, visible.date()))
        }
        // One inexact redaction alarm for all instances. No network, polling or exact-alarm permission.
        val expiry = PendingIntent.getBroadcast(context, 0,
            Intent(context, GooglePrivacyWidget::class.java).setAction(EXPIRE), PendingIntent.FLAG_IMMUTABLE)
        val alarms = context.getSystemService(AlarmManager::class.java)
        if (visible != null) {
            requireNotNull(alarms).setAndAllowWhileIdle(AlarmManager.RTC,
                (visible.at + GOOGLE_OFFLINE_TTL) * 1000L, expiry)
        }
        manager.updateAppWidget(ids, views)
        if (visible == null) alarms?.cancel(expiry)
    }
}

/** Google manifest only. A launcher update can reuse the local snapshot but never contacts the relay. */
class GooglePrivacyWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == EXPIRE) {
            // An inexact alarm can arrive after a newer reading replaced the expired one.
            refresh(context)
        } else {
            super.onReceive(context, intent)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        refresh(context)
    }

    private fun refresh(context: Context) {
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                synchronized(DeviceStore.googleDataLock) {
                    val snapshot = runCatching { readGoogleWidgetSnapshot(app) }.getOrNull()
                    updateGoogleWidget(app, snapshot)
                }
            } finally {
                pending?.finish()
            }
        }
    }
}
