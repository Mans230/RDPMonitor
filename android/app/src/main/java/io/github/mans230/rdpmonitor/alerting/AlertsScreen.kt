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
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    PageTitle("Alerts", "Phone notifications")
    CossPanel {
        Text(when {
            mine && live -> "Live checks on · ${state.server}"
            mine -> "Periodic checks on · ${state.server}"
            state.enabled != null -> "Currently monitoring ${state.server}"
            else -> "Background alerts off"
        })
        Text("Monitor one server on this phone. Android may defer periodic checks (15 minutes or longer).")
        if (!connected) Text("Connect to a paired server to enable or test alerts.")
        if (!mine || !live) CossButton(onClick = { request("enable") }, enabled = connected && profile != null) {
            Text(if (mine) "Resume live checks" else if (state.enabled != null) "Monitor this server instead" else "Enable background alerts")
        }
        if (state.enabled != null) CossOutlinedButton(onClick = { PhoneAlerts.disable(app); feedback = null }) { Text("Disable background alerts") }
        CossOutlinedButton(onClick = { request("test") }, enabled = connected && profile != null) { Text("Send test notification") }
        if (!allowed || feedback != null) CossTextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text("Android notification settings") }
        feedback?.let { Text(it) }
    }
    CossPanel {
        Text("Active: ${state.book.activeSummary ?: "None observed"}")
        Text("Last incident: ${state.book.lastSummary ?: "None recorded"}")
        Text("Last check: ${if (state.checked == 0L) "Not checked yet" else time(state.checked)}")
        state.message?.let { Text(it) }
    }
    CossPanel {
        val muted = state.mutedUntil > System.currentTimeMillis()
        Text(if (muted) "Muted on this phone until ${time(state.mutedUntil)}" else "Mute this phone only")
        for (hours in listOf(1, 8, 24)) CossOutlinedButton(onClick = { profile?.let { PhoneAlerts.mute(app, it, hours) } }, enabled = mine) { Text("Mute for ${hours}h") }
        if (muted) CossTextButton(onClick = { profile?.let { PhoneAlerts.mute(app, it, 0) } }) { Text("Unmute phone") }
        CossTextButton(onClick = serverSettings) { Text("Server Telegram alert settings") }
    }
}
