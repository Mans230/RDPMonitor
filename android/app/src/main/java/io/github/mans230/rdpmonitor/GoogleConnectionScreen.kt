package io.github.mans230.rdpmonitor

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.mans230.rdpmonitor.ui.components.PageTitle
import io.github.mans230.rdpmonitor.ui.components.Section
import io.github.mans230.rdpmonitor.ui.theme.Ground
import io.github.mans230.rdpmonitor.ui.theme.Muted
import io.github.mans230.rdpmonitor.ui.theme.Rule
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

// Read only transport and metering when the installed variant already has permission.
private fun networkLabel(context: Context): String? {
    if (context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) !=
        PackageManager.PERMISSION_GRANTED) return null
    return try {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return "No active network"
        val caps = manager.getNetworkCapabilities(network) ?: return null
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Active network"
        }
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "$type · Unmetered"
        else "$type · Metered"
    } catch (_: SecurityException) {
        null
    }
}

@Composable
internal fun GoogleConnectionSettings(latencyMs: Long?, dataSaver: Boolean, change: (Boolean) -> Unit) {
    val context = LocalContext.current
    var network by remember { mutableStateOf<String?>(null) }
    LifecycleResumeEffect(latencyMs) {
        network = networkLabel(context)
        onPauseOrDispose { network = null }
    }

    Section("Connection quality", "Last monitoring request, including server processing") {
        Text(googleConnectionQuality(latencyMs), style = MaterialTheme.typography.titleMedium)
        network?.let { Text(it, color = Muted) }
        HorizontalDivider(color = Rule)
        Row(Modifier.fillMaxWidth().toggleable(value = dataSaver, role = Role.Switch,
            onValueChange = change).padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Data saver", style = MaterialTheme.typography.titleMedium)
                Text("Wait at least a minute between automatic refreshes to use less data.",
                    style = MaterialTheme.typography.bodyMedium, color = Muted)
            }
            Switch(checked = dataSaver, onCheckedChange = null)
        }
    }
}

private val notificationDate = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
private fun notificationTime(seconds: Long): String =
    notificationDate.format(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))

@Composable
internal fun GoogleNotificationCenter(health: GoogleHealth, token: String, vm: String?, back: () -> Unit) {
    BackHandler(onBack = back)
    val context = LocalContext.current.applicationContext
    val binding = remember(token) { googlePushBinding(token) }
    var received by remember(binding) { mutableStateOf(emptyList<GoogleReceipt>()) }
    var server by remember(binding, vm) { mutableStateOf(false) }
    LifecycleStartEffect(binding) {
        val prefs = googleReceiptPreferences(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            received = googleNotifications(context, binding)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        received = googleNotifications(context, binding)
        onStopOrDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            received = emptyList()
        }
    }

    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize().padding(horizontal = 18.dp)) {
                TextButton(onClick = back) { Text("Back") }
                key(server, vm, binding) {
                    LazyColumn(Modifier.fillMaxWidth().testTag("google-notifications"),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item {
                            PageTitle("Notifications", "")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(selected = !server, onClick = { server = false },
                                    label = { Text("Received here") })
                                FilterChip(selected = server, onClick = { server = true },
                                    label = { Text("Server status") })
                            }
                        }
                        if (!server) {
                            item {
                                Text("All VMs · Last $GOOGLE_RECEIPT_LIMIT alerts on this device since sign-in. " +
                                    "Push alerts omit VM names and may group incidents.", color = Muted)
                            }
                            if (received.isEmpty()) item { Text("No alerts received here this session.") }
                            items(received) { alert ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(if (alert.kind == "opened") "Incident opened" else "Incident resolved",
                                        style = MaterialTheme.typography.titleMedium)
                                    Text(notificationTime(alert.at), color = Muted)
                                    HorizontalDivider(Modifier.padding(top = 8.dp), color = Rule)
                                }
                            }
                        } else {
                            val scope = if (vm == null) "All VMs" else health.machines[vm]?.name ?: "Unlinked VM"
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("$scope · Updated ${notificationTime(health.now)}")
                                    Text("Latest status per incident. Provider acceptance does not confirm " +
                                        "receipt on this device.", color = Muted)
                                }
                            }
                            val issues = health.incidents.filter {
                                it.vm in health.machines && (vm == null || vm == it.vm)
                            }.sortedByDescending { it.resolved ?: it.opened }
                            if (issues.isEmpty()) item { Text("No incidents in this report.") }
                            items(issues, key = { it.id }) { issue ->
                                val transition = issue.resolved?.let { "Resolved · ${notificationTime(it)}" }
                                    ?: "Opened · ${notificationTime(issue.opened)}"
                                Section(issue.title, health.machines.getValue(issue.vm).name) {
                                    Text(googleDeliveryStatus(issue.delivery))
                                    Text(transition, color = Muted, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
