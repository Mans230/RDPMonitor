package io.github.mans230.rdpmonitor.feature.fleet

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.readingTimestamp
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.Muted
import kotlinx.coroutines.delay

internal fun fleetColumns(width: Dp, fontScale: Float): Int =
    ((width.value + 12f) / (308f * fontScale.coerceAtLeast(1f) + 12f)).toInt().coerceIn(1, 3)

@Composable internal fun fleetClock(cards: List<FleetCardData>?): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LifecycleResumeEffect(Unit) {
        now = System.currentTimeMillis()
        onPauseOrDispose { }
    }
    LaunchedEffect(cards) {
        while (true) {
            now = System.currentTimeMillis()
            val next = cards?.minOfOrNull { it.nextChangeAfter(now) } ?: Long.MAX_VALUE
            if (next == Long.MAX_VALUE) break
            delay(next - now)
        }
    }
    return now
}

internal fun LazyListScope.fleetContent(
    cards: List<FleetCardData>?,
    signedIn: Boolean,
    demo: Boolean,
    columns: Int,
    now: Long,
    selected: ServerProfile?,
    connected: Boolean,
    unreachable: Boolean,
    enabled: Boolean,
    onRefresh: () -> Unit,
    onConnections: () -> Unit,
    onSelect: (ServerProfile) -> Unit,
) {
    item(key = "fleet-heading") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PageTitle("Fleet", "Saved servers at a glance. Readings come from this device’s cache.")
            if (signedIn && !demo) {
                CossOutlinedButton(onClick = onRefresh, enabled = cards != null && enabled) { Text("Refresh cached readings") }
            }
            when {
                demo -> Notice("Fleet is unavailable in offline demo. No saved readings are shown.")
                !signedIn -> Notice("Signed out. Choose a workspace to see its saved servers.")
                cards == null -> Text("Loading saved servers…", color = Muted)
                cards.isEmpty() -> {
                    Notice("No saved servers. Add a server to start your fleet.")
                    CossTextButton(onClick = onConnections, enabled = enabled) { Text("Server connections") }
                }
            }
        }
    }
    if (!signedIn || demo || cards.isNullOrEmpty()) return
    items((cards.size - 1) / columns + 1, key = { row -> "fleet-row:${cards[row * columns].profile.id}" }) { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (column in 0 until columns) {
                val card = cards.getOrNull(row * columns + column)
                if (card == null) Spacer(Modifier.weight(1f))
                else {
                    val current = selected != null && selected.id == card.profile.id && selected.origin == card.profile.origin
                    FleetCard(card, now, current && connected, current && unreachable, enabled, onSelect, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable private fun FleetCard(
    card: FleetCardData,
    now: Long,
    connected: Boolean,
    unreachable: Boolean,
    enabled: Boolean,
    onSelect: (ServerProfile) -> Unit,
    modifier: Modifier = Modifier,
) {
    val profile = card.profile
    val signedIn = card.signedInAt(now)
    CossPanel(modifier.testTag("fleet-server-${profile.id}")
        .motionClickable(enabled, "Open ${profile.name}", Role.Button) { onSelect(profile) }, inset = 16.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(profile.name, style = MaterialTheme.typography.titleMedium)
            Text(profile.origin, style = MaterialTheme.typography.bodySmall, color = Muted)
            Text(when {
                !signedIn -> "Signed out · reconnect to sign in"
                unreachable -> "Server unreachable"
                connected -> "Connected"
                else -> "Disconnected"
            }, style = MaterialTheme.typography.labelMedium)
        }
        if (signedIn) {
            val reading = card.reading
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (reading == null) Text("No cached reading", color = Muted)
                else {
                    Text(fleetReadingLabel(reading, now, unreachable), style = MaterialTheme.typography.bodySmall, color = Muted)
                    reading.cpu?.let { MetricRow("CPU", percent(it)) }
                    reading.ram?.let { MetricRow("RAM", percent(it)) }
                    for (disk in reading.disks) disk.usedPercent?.let { MetricRow("Disk ${disk.name}", percent(it)) }
                }
            }
            card.alerts?.let { alerts ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    alerts.active?.let { Text("Active alert: $it") }
                    alerts.lastIncident?.let { Text("Last incident: $it") }
                    if (alerts.mutedUntil > now) Text("Phone alerts muted until ${readingTimestamp(alerts.mutedUntil)}")
                }
            }
        }
    }
}
