package io.github.mans230.rdpmonitor.alerting

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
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
import java.text.DateFormat
import java.util.Date

internal data class AlertSummaryItem(val server: String, val text: String, val profileId: String = "")

internal object AlertNotifications {
    const val OVERVIEW = "io.github.mans230.rdpmonitor.alerting.AlertOverview"
    const val OPEN = "io.github.mans230.rdpmonitor.OPEN_ALERT_OVERVIEW"
    const val LIVE_ID = 7020
    private const val LIVE = "phone_alert_status"
    private const val WARNING = "phone_alert_warning"
    private const val CRITICAL = "phone_alert_critical"
    private const val RECOVERY = "phone_alert_recovery"
    private const val GROUP = "rdpmonitor.phone_alerts"
    private const val TAG = "phone-alert:"
    private const val SUMMARY_TAG = "phone-alert-summary"
    private const val SUMMARY_ID = 7021

    fun allowed(context: Context) = (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context,
        Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        NotificationManagerCompat.from(context).areNotificationsEnabled()

    fun channels(context: Context) {
        NotificationManagerCompat.from(context).createNotificationChannels(listOf(
            NotificationChannel(WARNING, "Warnings", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Sustained CPU, RAM or disk warnings."
            },
            NotificationChannel(CRITICAL, "Incidents", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Critical and danger incidents that need attention."
            },
            NotificationChannel(RECOVERY, "Info", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Recoveries, summaries and test notifications."
            },
            NotificationChannel(LIVE, "Alert monitoring", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while the app is checking saved servers."
                setShowBadge(false)
            }))
    }

    private fun builder(context: Context, channel: String, id: String, incident: String? = null): NotificationCompat.Builder {
        val data = Uri.Builder().scheme("rdpmonitor-alert").authority("overview").appendPath(id)
            .apply { incident?.let { appendQueryParameter("incident", it) } }.build()
        val intent = Intent(OPEN).setClassName(context, OVERVIEW).setData(data)
            .putExtra("profile", id).putExtra("incident", incident)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_phone_alert)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open)
            .setGroup(GROUP).setWhen(System.currentTimeMillis()).setShowWhen(true)
    }

    fun live(context: Context, id: String): Notification = builder(context, LIVE, id)
        .setContentTitle("Live phone alerts").setContentText("Checking your server. Open More → Alerts to turn off.")
        .setOngoing(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_SERVICE).build()

    @SuppressLint("MissingPermission") // allowed() checks the runtime grant and system notification switch.
    fun post(context: Context, profile: ServerProfile, event: AlertEvent, silent: Boolean = false): Boolean {
        val channel = when (event.level) {
            AlertLevel.Danger, AlertLevel.Critical -> CRITICAL
            AlertLevel.Warning -> WARNING
            AlertLevel.Recovery -> RECOVERY
        }
        val manager = NotificationManagerCompat.from(context)
        val tag = "$TAG${profile.id}:${event.key}"
        if (!allowed(context) || manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) {
            manager.cancel(tag, 1)
            return false
        }
        val title = "${profile.name} · ${event.level.label()}"
        val body = "${event.text}\n${profile.name} · ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())}"
        val open = PendingIntent.getActivity(context, 0,
            Intent(OPEN).setClassName(context, OVERVIEW)
                .setData(Uri.Builder().scheme("rdpmonitor-alert").authority("overview").appendPath(profile.id)
                    .appendQueryParameter("incident", event.key).build())
                .putExtra("profile", profile.id).putExtra("incident", event.key)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val snooze = PendingIntent.getBroadcast(context, 1,
            Intent(context, AlertActionReceiver::class.java).setAction(AlertActionReceiver.ACTION_SNOOZE)
                .setData(Uri.Builder().scheme("rdpmonitor-alert").authority("snooze").appendPath(profile.id).build())
                .putExtra(AlertActionReceiver.EXTRA_PROFILE, profile.id)
                .putExtra(AlertActionReceiver.EXTRA_HOURS, 1),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = builder(context, channel, profile.id, event.key).setContentTitle(title)
            .setContentText(event.text).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setWhen(System.currentTimeMillis())
            .setAutoCancel(true).setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOnlyAlertOnce(true).setSilent(silent)
            .addAction(0, "Open", open)
            .addAction(0, "Snooze 1h", snooze)
            .build()
        return try {
            // Android keeps the original channel when a posted notification is updated. Cancel only
            // when the channel changes so an escalation moves to Incidents and a downgrade does not.
            val existing = manager.activeNotifications.firstOrNull { it.tag == tag }
            if (existing != null && existing.notification.channelId != channel) manager.cancel(tag, 1)
            manager.notify(tag, 1, notice)
            true
        } catch (_: SecurityException) {
            manager.cancel(tag, 1)
            false
        }
    }

    /** One summary in the group, only while more than one server has an active incident. */
    @SuppressLint("MissingPermission")
    fun summary(context: Context, items: List<AlertSummaryItem>) {
        val manager = NotificationManagerCompat.from(context)
        if (items.size < 2 || !allowed(context)) { manager.cancel(SUMMARY_TAG, SUMMARY_ID); return }
        val style = NotificationCompat.InboxStyle().setBigContentTitle("${items.size} alerts across ${items.size} servers")
        items.take(5).forEach { style.addLine("${it.server}: ${it.text}") }
        val notice = NotificationCompat.Builder(context, RECOVERY)
            .setSmallIcon(R.drawable.ic_phone_alert)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentTitle("${items.size} alerts across ${items.size} servers")
            .setContentText(items.first().text)
            .setStyle(style).setGroup(GROUP).setGroupSummary(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOnlyAlertOnce(true).setAutoCancel(true).setShowWhen(false)
            .setContentIntent(PendingIntent.getActivity(context, 2,
                Intent(OPEN).setClassName(context, OVERVIEW)
                    .setData(Uri.Builder().scheme("rdpmonitor-alert").authority("overview")
                        .appendPath(items.first().profileId).build())
                    .putExtra("profile", items.first().profileId)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        try { manager.notify(SUMMARY_TAG, SUMMARY_ID, notice) }
        catch (_: SecurityException) { manager.cancel(SUMMARY_TAG, SUMMARY_ID) }
    }

    fun clear(context: Context, id: String?) {
        val manager = NotificationManagerCompat.from(context)
        val prefix = if (id == null) TAG else "$TAG$id:"
        manager.activeNotifications.filter { it.tag?.startsWith(prefix) == true }.forEach { manager.cancel(it.tag, it.id) }
        if (id == null) manager.cancel(SUMMARY_TAG, SUMMARY_ID)
    }
}

private fun AlertLevel.label(): String = when (this) {
    AlertLevel.Warning -> "Warning"
    AlertLevel.Danger -> "Danger"
    AlertLevel.Critical -> "Critical"
    AlertLevel.Recovery -> "Recovered"
}

/** Snooze action: mutes one server for an hour without needing the app process. */
class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SNOOZE) return
        val id = intent.getStringExtra(EXTRA_PROFILE) ?: return
        val profile = PhoneAlerts.notificationTarget(context, id) ?: return
        PhoneAlerts.mute(context, profile, intent.getIntExtra(EXTRA_HOURS, 1))
        AlertNotifications.clear(context, id)
        AlertNotifications.summary(context, PhoneAlerts.summaryItems(context))
    }

    companion object {
        const val ACTION_SNOOZE = "io.github.mans230.rdpmonitor.alerting.SNOOZE"
        const val EXTRA_PROFILE = "profile"
        const val EXTRA_HOURS = "hours"
    }
}
