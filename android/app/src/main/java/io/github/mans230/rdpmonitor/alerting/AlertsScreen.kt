package io.github.mans230.rdpmonitor.alerting

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.ui.components.*
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private fun parseClock(value: String): Int? {
    val parts = value.trim().split(':')
    if (parts.size != 2) return null
    val hour = parts[0].toIntOrNull() ?: return null
    val minute = parts[1].toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return hour * 60 + minute
}

private fun clock(minute: Int) = String.format(java.util.Locale.US, "%02d:%02d", minute / 60, minute % 60)

@Composable internal fun AlertsScreen(profiles: List<ServerProfile>, profile: ServerProfile?, connected: Boolean,
                                     focus: String? = null, serverSettings: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var state by remember(profile) { mutableStateOf(PhoneAlerts.state(app, profile)) }
    var serverStates by remember(profiles) { mutableStateOf(profiles.associate { it.id to PhoneAlerts.state(app, it) }) }
    var allowed by remember { mutableStateOf(AlertNotifications.allowed(app)) }
    var feedback by remember(profile) { mutableStateOf<String?>(null) }
    var requested by rememberSaveable(profile?.id) { mutableStateOf<String?>(null) }
    val live by LiveAlertService.running.collectAsStateWithLifecycle()
    var quiet by remember { mutableStateOf(PhoneAlerts.quietHours(app)) }
    var respectDnd by remember { mutableStateOf(PhoneAlerts.respectDnd(app)) }
    var startText by remember(quiet) { mutableStateOf(clock(quiet.startMinute)) }
    var endText by remember(quiet) { mutableStateOf(clock(quiet.endMinute)) }
    LifecycleResumeEffect(profile, profiles) {
        allowed = AlertNotifications.allowed(app)
        val p = PhoneAlerts.prefs(app)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            state = PhoneAlerts.state(app, profile)
            serverStates = profiles.associate { it.id to PhoneAlerts.state(app, it) }
            quiet = PhoneAlerts.quietHours(app)
            respectDnd = PhoneAlerts.respectDnd(app)
        }
        p.registerOnSharedPreferenceChangeListener(listener)
        state = PhoneAlerts.state(app, profile)
        serverStates = profiles.associate { it.id to PhoneAlerts.state(app, it) }
        onPauseOrDispose { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun perform(action: String) {
        if (profile == null || !connected) return
        feedback = if (action == "enable") PhoneAlerts.enable(app, profile) else {
            AlertNotifications.channels(app)
            if (AlertNotifications.post(app, profile, AlertEvent("test", AlertLevel.Warning,
                    "Test notification from this phone. Tap to open Alerts."))) "Test sent to the warning channel."
            else "Test not delivered. Check the Warnings channel in Android settings."
        }
        state = PhoneAlerts.state(app, profile)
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
    val mine = profile != null && state.enabledIds.contains(profile.id)
    PageTitle("Alerts", "Phone notifications")
    if (!allowed) {
        CossPanel(Modifier.staggered(0)) {
            Text("Android notifications are blocked")
            Text("Android will not show incident notifications. Allow notifications and verify server alert support below.")
            if (Build.VERSION.SDK_INT >= 33) CossButton(onClick = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) },
                modifier = Modifier.fillMaxWidth().testTag("alerts-permission-request")) { Text("Allow notifications") }
            CossOutlinedButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }, modifier = Modifier.fillMaxWidth()) { Text("Open system settings") }
        }
    }
    CossPanel(Modifier.staggered(1)) {
        Text(when {
            mine && state.monitoring != AlertMonitoring.Active -> when (state.monitoring) {
                AlertMonitoring.Pending -> "Verifying alert support"
                AlertMonitoring.Unsupported -> "Monitoring unsupported"
                AlertMonitoring.SignInRequired -> "Monitoring paused: reconnect server"
                else -> "Monitoring unavailable"
            }
            mine && live -> "Live checks on · ${state.server}"
            mine -> "Periodic checks on · ${state.server}"
            state.enabledIds.isNotEmpty() -> "${state.enabledIds.size} server subscription${if (state.enabledIds.size == 1) "" else "s"}"
            else -> "Background alerts off"
        })
        Text("Each server needs a compatible alert status response before incidents can be evaluated. Android may defer periodic checks (15 minutes or longer).")
        if (mine) CossOutlinedButton(onClick = {
            checking = true
            scope.launch {
                try { PhoneAlerts.check(app); state = PhoneAlerts.state(app, profile) }
                finally { checking = false }
            }
        }, enabled = connected && !checking, modifier = Modifier.testTag("alerts-retry")) {
            Text(if (checking) "Checking alert support..." else "Check alert support now")
        }
        if (!connected) Text("Connect to a paired server to enable or test alerts.")
        if (!mine || !live) CossButton(onClick = { request("enable") }, enabled = connected && profile != null, accent = true) {
            Text(if (mine) "Resume live checks" else if (state.enabledIds.isNotEmpty()) "Monitor this server too" else "Enable background alerts")
        }
        if (state.enabledIds.isNotEmpty()) CossOutlinedButton(onClick = { PhoneAlerts.disable(app); state = PhoneAlerts.state(app, profile); feedback = null }) {
            Text("Disable background alerts")
        }
        CossOutlinedButton(onClick = { request("test") }, enabled = connected && profile != null) { Text("Send test notification") }
        feedback?.let { Text(it) }
    }
    CossPanel(Modifier.staggered(2)) {
        Text("Servers", style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
        if (profiles.isEmpty()) Text("No saved servers.")
        profiles.forEach { server ->
            val checked = state.enabledIds.contains(server.id)
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(server.name)
                    val monitoring = serverStates[server.id]?.monitoring ?: AlertMonitoring.Pending
                    Text(if (!checked) "Checks off" else when (monitoring) {
                        AlertMonitoring.Pending -> "Verifying alert support"
                        AlertMonitoring.Active -> "Checks on: alert support verified"
                        AlertMonitoring.Unsupported -> "Monitoring unsupported: update panel"
                        AlertMonitoring.SignInRequired -> "Paused: reconnect server"
                        AlertMonitoring.Unavailable -> "Monitoring unavailable: retry"
                    }, color = io.github.mans230.rdpmonitor.ui.theme.Muted)
                }
                Switch(checked = checked, onCheckedChange = { enabled ->
                    feedback = PhoneAlerts.setServerEnabled(app, server, enabled)
                    state = PhoneAlerts.state(app, profile)
                }, modifier = Modifier.testTag("alert-server-${server.id}"))
            }
        }
    }
    CossPanel(Modifier.staggered(3)) {
        Text("Quiet hours", style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Silence warnings between", Modifier.weight(1f))
            Switch(checked = quiet.enabled, onCheckedChange = { quiet = quiet.copy(enabled = it); PhoneAlerts.setQuietHours(app, quiet) },
                modifier = Modifier.testTag("alert-quiet"))
        }
        if (quiet.enabled) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1f)) {
                    CossField("Start", startText, { value ->
                        startText = value
                        parseClock(value)?.let { quiet = quiet.copy(startMinute = it); PhoneAlerts.setQuietHours(app, quiet) }
                    }, hint = "22:00")
                }
                Box(Modifier.weight(1f)) {
                    CossField("End", endText, { value ->
                        endText = value
                        parseClock(value)?.let { quiet = quiet.copy(endMinute = it); PhoneAlerts.setQuietHours(app, quiet) }
                    }, hint = "07:00")
                }
            }
            Text("Critical incidents still alert; warnings post silently.", color = io.github.mans230.rdpmonitor.ui.theme.Muted)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Respect Do Not Disturb", Modifier.weight(1f))
            Switch(checked = respectDnd, onCheckedChange = { respectDnd = it; PhoneAlerts.setRespectDnd(app, it) },
                modifier = Modifier.testTag("alert-dnd"))
        }
    }
    CossPanel(Modifier.staggered(4)) {
        if (focus != null) Text("Opened from notification")
        Text("${if (state.monitoring == AlertMonitoring.Active) "Active" else "Last observed incidents"}: ${state.book.activeSummary ?: "None observed"}")
        Text("Last incident: ${state.book.lastSummary ?: "None recorded"}")
        Text("Last successful check: ${if (state.checked == 0L) "Not checked yet" else time(state.checked)}")
        state.message?.let { Text(it) }
    }
    CossPanel(Modifier.staggered(5)) {
        val muted = state.mutedUntil > System.currentTimeMillis()
        Text(if (muted) "Muted on this phone until ${time(state.mutedUntil)}" else "Mute this phone only")
        for (hours in listOf(1, 8, 24)) CossOutlinedButton(onClick = { profile?.let { PhoneAlerts.mute(app, it, hours); state = PhoneAlerts.state(app, profile) } }, enabled = mine) { Text("Mute for ${hours}h") }
        if (muted) CossTextButton(onClick = { profile?.let { PhoneAlerts.mute(app, it, 0); state = PhoneAlerts.state(app, profile) } }) { Text("Unmute phone") }
        if (profile != null) CossTextButton(onClick = { PhoneAlerts.acknowledge(app, profile) }) { Text("Dismiss notifications for this server") }
        CossTextButton(onClick = serverSettings) { Text("Server Telegram alert settings") }
    }
}
