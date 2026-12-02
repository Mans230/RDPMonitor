package io.github.mans230.rdpmonitor.alerting

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.ui.components.*
import java.text.DateFormat
import java.util.Date

@Composable internal fun AlertsScreen(profile: ServerProfile?, connected: Boolean, serverSettings: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    var state by remember(profile) { mutableStateOf(PhoneAlerts.state(app, profile)) }
    var allowed by remember { mutableStateOf(AlertNotifications.allowed(app)) }
    var feedback by remember(profile) { mutableStateOf<String?>(null) }
    var requested by rememberSaveable(profile?.id) { mutableStateOf<String?>(null) }
    val live by LiveAlertService.running.collectAsStateWithLifecycle()
    LifecycleResumeEffect(profile) {
        allowed = AlertNotifications.allowed(app)
        val p = PhoneAlerts.prefs(app)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> state = PhoneAlerts.state(app, profile) }
        p.registerOnSharedPreferenceChangeListener(listener)
        state = PhoneAlerts.state(app, profile)
        onPauseOrDispose { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun perform(action: String) {
        if (profile == null || !connected) return
        feedback = if (action == "enable") PhoneAlerts.enable(app, profile) else {
            AlertNotifications.channels(app)
            if (AlertNotifications.post(app, profile, AlertEvent("test", AlertLevel.Warning,
                    "Test notification from this phone. Tap to open Overview."))) "Test sent to the warning channel."
            else "Test not delivered. Check the Warnings channel in Android settings."
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowed = granted && AlertNotifications.allowed(app)
        val action = requested
        requested = null
        if (allowed && action != null) perform(action) else feedback = "Allow notifications in Android settings to use phone alerts."
    }
    fun request(action: String) {
        if (AlertNotifications.allowed(app)) perform(action)
        else if (Build.VERSION.SDK_INT >= 33) { requested = action; permission.launch(Manifest.permission.POST_NOTIFICATIONS) }
        else feedback = "Notifications are turned off in Android settings."
    }
    fun time(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))
    val mine = profile != null && state.enabled == profile.id
    PageTitle(stringResource(R.string.page_alerts), stringResource(R.string.alerts_detail))
    val serverName = state.server.orEmpty()
    CossPanel {
        Text(when {
            mine && live -> stringResource(R.string.alerts_live_checks_on, serverName)
            mine -> stringResource(R.string.alerts_periodic_checks_on, serverName)
            state.enabled != null -> stringResource(R.string.alerts_currently_monitoring, serverName)
            else -> stringResource(R.string.alerts_background_off)
        })
        Text(stringResource(R.string.alerts_note))
        if (!connected) Text(stringResource(R.string.alerts_not_connected))
        if (!mine || !live) CossButton(onClick = { request("enable") }, enabled = connected && profile != null) {
            Text(when {
                mine -> stringResource(R.string.alerts_resume_live)
                state.enabled != null -> stringResource(R.string.alerts_monitor_instead)
                else -> stringResource(R.string.action_enable_background_alerts)
            })
        }
        if (state.enabled != null) CossOutlinedButton(onClick = { PhoneAlerts.disable(app); feedback = null }) { Text(stringResource(R.string.action_disable_background_alerts)) }
        CossOutlinedButton(onClick = { request("test") }, enabled = connected && profile != null) { Text(stringResource(R.string.action_send_test_notification)) }
        if (!allowed || feedback != null) CossTextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text(stringResource(R.string.action_android_notification_settings)) }
        feedback?.let { Text(it) }
    }
    CossPanel {
        Text(stringResource(R.string.alerts_active, state.book.activeSummary ?: stringResource(R.string.alerts_none_observed)))
        Text(stringResource(R.string.alerts_last_incident, state.book.lastSummary ?: stringResource(R.string.alerts_none_recorded)))
        Text(stringResource(R.string.alerts_last_check, if (state.checked == 0L) stringResource(R.string.alerts_not_checked_yet) else time(state.checked)))
        state.message?.let { Text(it) }
    }
    CossPanel {
        val muted = state.mutedUntil > System.currentTimeMillis()
        Text(if (muted) stringResource(R.string.alerts_muted_until, time(state.mutedUntil)) else stringResource(R.string.alerts_mute_this_phone))
        for (hours in listOf(1, 8, 24)) CossOutlinedButton(onClick = { profile?.let { PhoneAlerts.mute(app, it, hours) } }, enabled = mine) { Text(stringResource(R.string.alerts_mute_for_hours, hours)) }
        if (muted) CossTextButton(onClick = { profile?.let { PhoneAlerts.mute(app, it, 0) } }) { Text(stringResource(R.string.alerts_unmute_phone)) }
        CossTextButton(onClick = serverSettings) { Text(stringResource(R.string.action_server_telegram_alert_settings)) }
    }
}
