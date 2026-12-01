package io.github.mans230.rdpmonitor.alerting

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.core.model.ServerProfile

internal object AlertNotifications {
    const val OVERVIEW = "io.github.mans230.rdpmonitor.alerting.AlertOverview"
    const val OPEN = "io.github.mans230.rdpmonitor.OPEN_ALERT_OVERVIEW"
    const val LIVE_ID = 7020
    private const val LIVE = "phone_alert_status"
    private const val WARNING = "phone_alert_warning"
    private const val CRITICAL = "phone_alert_critical"
    private const val RECOVERY = "phone_alert_recovery"
    private const val TAG = "phone-alert:"

    fun allowed(context: Context) = (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context,
        Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        NotificationManagerCompat.from(context).areNotificationsEnabled()

    fun channels(context: Context) {
        NotificationManagerCompat.from(context).createNotificationChannels(listOf(
            NotificationChannel(WARNING, "Warnings", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CRITICAL, "Critical incidents", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(RECOVERY, "Recoveries", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(LIVE, "Live alert monitoring", NotificationManager.IMPORTANCE_LOW)))
    }

    private fun builder(context: Context, channel: String, id: String): NotificationCompat.Builder {
        val intent = Intent(OPEN).setClassName(context, OVERVIEW)
            .setData(Uri.Builder().scheme("rdpmonitor-alert").authority("overview").appendPath(id).build())
            .putExtra("profile", id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_phone_alert)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(PendingIntent.getActivity(context, 0,
                intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }

    fun live(context: Context, id: String): Notification = builder(context, LIVE, id)
        .setContentTitle("Live phone alerts").setContentText("Checking your server. Open More → Alerts to turn off.")
        .setOngoing(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_SERVICE).build()

    @SuppressLint("MissingPermission") // allowed() checks the runtime grant and system notification switch.
    fun post(context: Context, profile: ServerProfile, event: AlertEvent): Boolean {
        val channel = when (event.level) {
            AlertLevel.Danger, AlertLevel.Critical -> CRITICAL
            AlertLevel.Warning -> WARNING
            AlertLevel.Recovery -> RECOVERY
        }
        val manager = NotificationManagerCompat.from(context)
        if (!allowed(context) || manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val notice = builder(context, channel, profile.id).setContentTitle("${profile.name} · ${event.level.name}")
            .setContentText(event.text).setStyle(NotificationCompat.BigTextStyle().bigText(event.text))
            .setAutoCancel(true).setCategory(NotificationCompat.CATEGORY_STATUS).build()
        val tag = "$TAG${profile.id}:${event.key}"
        // Android keeps the original channel when updating a posted notification.
        manager.cancel(tag, 1)
        return try { manager.notify(tag, 1, notice); true } catch (_: SecurityException) { false }
    }

    fun clear(context: Context, id: String?) {
        val manager = NotificationManagerCompat.from(context)
        val prefix = if (id == null) TAG else "$TAG$id:"
        manager.activeNotifications.filter { it.tag?.startsWith(prefix) == true }.forEach { manager.cancel(it.tag, it.id) }
    }
}
