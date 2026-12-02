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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.ui.components.*
import java.text.DateFormat
import java.util.Date

@Composable internal fun AlertsScreen(profile: ServerProfile?, connected: Boolean, administration: Boolean, serverSettings: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    var state by remember(profile) { mutableStateOf(PhoneAlerts.state(app, profile)) }
    var allowed by remember { mutableStateOf(AlertNotifications.allowed(app)) }
    var feedback by remember(profile) { mutableStateOf<String?>(null) }
    // Never restore a confirmation or pending permission action after process death.
    var requested by remember { mutableStateOf<String?>(null) }
    var expectedEnabled by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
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
        if (profile == null || !connected || !administration) return
        if (PhoneAlerts.notificationTarget(app, profile.id) != profile) { feedback = "Reconnect this server first."; return }
        feedback = if (action == "enable") PhoneAlerts.enable(app, profile, expectedEnabled) else {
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
        Text("Monitor one server on this phone. Android may defer periodic checks (15 minutes or longer).")
        if (!connected) Text("Connect to a paired server to enable or test alerts.")
        else if (!administration) Text("Monitoring session · Alerts are read-only.")
        if (!mine || !live) CossButton(onClick = {
            expectedEnabled = state.enabled
            val change = if (state.enabled != null && !mine) "Stop checking ${state.server}, clear its incident history, and monitor ${profile?.name} instead?"
                else "Start background checks for ${profile?.name}?"
            confirmation = change to { request("enable") }
        }, enabled = connected && administration && profile != null) {
            Text(if (mine) "Resume live checks" else if (state.enabled != null) "Monitor this server instead" else "Enable background alerts")
        }
        if (mine && profile != null && connected && administration) CossOutlinedButton(onClick = {
            confirmation = "Stop background checks for ${profile.name}?" to { feedback = PhoneAlerts.disableSelected(app, profile) }
        }) { Text("Disable background alerts") }
        CossOutlinedButton(onClick = {
            confirmation = "Send a local test notification for ${profile?.name}?" to { request("test") }
        }, enabled = connected && administration && profile != null) { Text("Send test notification") }
        if (!allowed || feedback != null) CossTextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text(stringResource(R.string.action_android_notification_settings)) }
        feedback?.let { Text(it) }
    }
    if (profile != null) {
        if (connected) AlertThresholds(profile, administration)
        else CossPanel { Text("Connect to read the server’s alert thresholds and mute state.") }
        PhoneRulesPanel(profile, state.rules, editable = connected && administration) { previous, updated ->
            PhoneAlerts.saveRules(app, profile, previous, updated)
        }
    }
    CossPanel {
        Text(stringResource(R.string.alerts_active, state.book.activeSummary ?: stringResource(R.string.alerts_none_observed)))
        Text(stringResource(R.string.alerts_last_incident, state.book.lastSummary ?: stringResource(R.string.alerts_none_recorded)))
        Text(stringResource(R.string.alerts_last_check, if (state.checked == 0L) stringResource(R.string.alerts_not_checked_yet) else time(state.checked)))
        state.message?.let { Text(it) }
    }
    CossPanel {
        val muted = state.mutedUntil > System.currentTimeMillis()
        Text(if (muted) "Muted on this phone until ${time(state.mutedUntil)}" else "Mute this phone only")
        Text("Manual phone mute silences non-critical incidents only. Quiet hours are configured separately.")
        if (connected && administration && profile != null && mine) {
            for (hours in listOf(1, 8, 24)) CossOutlinedButton(onClick = {
                confirmation = "Mute non-critical incidents for ${hours}h?" to { feedback = PhoneAlerts.mute(app, profile, hours) }
            }) { Text("Mute for ${hours}h") }
            if (muted) CossTextButton(onClick = {
                confirmation = "End the manual phone mute?" to { feedback = PhoneAlerts.mute(app, profile, 0) }
            }) { Text("Unmute phone") }
        }
        CossTextButton(onClick = serverSettings) { Text("Server Telegram alert settings") }
    }
    CossPanel {
        Text("Notification history")
        Text("Latest $HISTORY_LIMIT incident decisions on this phone. Cleared on subscription switch or sign-out.")
        if (state.book.history.isEmpty()) Text("No incident decisions recorded.")
        var expanded by remember(profile) { mutableStateOf(false) }
        val newest = state.book.history.asReversed()
        for (entry in if (expanded) newest else newest.take(5)) {
            Text("${time(entry.time * 1000)} · ${entry.metric} · ${entry.level.name} · ${entry.outcome}")
        }
        if (newest.size > 5) CossTextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Show latest five" else "Show all ${newest.size}")
        }
    }
    confirmation?.let { (prompt, action) ->
        CossDialog(onDismissRequest = { confirmation = null }, title = { Text("Confirm phone action") },
            description = profile?.origin, text = { Text(prompt) },
            confirmButton = { CossButton(onClick = { confirmation = null; action() }) { Text("Confirm") } },
            dismissButton = { CossTextButton(onClick = { confirmation = null }) { Text("Cancel") } })
    }
}
