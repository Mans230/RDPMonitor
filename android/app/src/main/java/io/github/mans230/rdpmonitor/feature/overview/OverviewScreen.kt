package io.github.mans230.rdpmonitor.feature.overview

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.AppState
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.data.DemoDocuments
import io.github.mans230.rdpmonitor.feature.more.backupDetails
import io.github.mans230.rdpmonitor.feature.more.DirectoryRow
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.serialization.json.*

@Composable fun OverviewScreen(snapshot: Snapshot, state: AppState,
    onBandwidth: () -> Unit = {}, onProtection: () -> Unit = {}, onBackups: () -> Unit = {}) {
    var metric by rememberSaveable { mutableIntStateOf(0) }
    var day by rememberSaveable { mutableStateOf(false) }
    fun document(path: String) = if (state.demo) DemoDocuments.at(path) else state.documents[path]
    val backup = backupDetails(document("/api/backup"), document("/api/setup"))
    val uptime = ((document("/api/sysinfo") as? JsonObject)?.get("uptime_s") as? JsonPrimitive)?.doubleOrNull
    val disk = snapshot.disks.firstOrNull()
    val diskDescription = disk?.freeBytes?.let { free ->
        disk.totalBytes?.let { total -> "${bytes(free)} free of ${bytes(total)}" } ?: "${bytes(free)} free"
    }

    PageTitle("Server overview", snapshot.host)
    val metrics = listOf(
        OverviewReading("CPU", percent(snapshot.cpu), snapshot.cores?.let { "$it logical processors" }),
        OverviewReading("Memory", percent(snapshot.ram), "${bytes(snapshot.ramUsed)} of ${bytes(snapshot.ramTotal)}"),
        OverviewReading(disk?.let { "Storage ${it.name}" } ?: "Storage", percent(disk?.usedPercent), diskDescription),
        OverviewReading("Server uptime", uptimeText(uptime), if (!state.demo && !state.administration) "Requires administration approval" else null)
    )
    val columns = if (LocalDensity.current.fontScale >= 1.5f) 1 else 2
    metrics.chunked(columns).forEach { readings ->
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            readings.forEach { reading ->
                CossPanel(Modifier.weight(1f).fillMaxHeight(), inset = 12.dp) {
                    Text(reading.label, color = Muted, style = MaterialTheme.typography.labelMedium)
                    Text(reading.value, style = MaterialTheme.typography.titleLarge)
                    reading.note?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }

    CossPanel(inset = 14.dp) {
        DirectoryRow("Network & bandwidth", onClick = onBandwidth)
        LiveTransferRates(snapshot)
    }

    CossPanel(inset = 14.dp) {
        Text("Resource history", style = MaterialTheme.typography.titleMedium)
        CossSegments(listOf("CPU", "RAM", "Compare"), metric, { metric = it }, Modifier.fillMaxWidth())
        CossSegments(listOf("30 min", "24 hours"), if (day) 1 else 0, { day = it == 1 }, Modifier.fillMaxWidth())
        val history = remember(snapshot.history, metric, day) {
            snapshot.history.filter { day || it.secondsAgo <= 1_800 }
                .map { if (metric == 1) it.copy(cpu = it.ram) else it }
        }
        if (history.isEmpty()) Text("No recorded readings in this window.", color = Muted)
        else ResourceChart(history, cpuOnly = metric != 2, seriesName = if (metric == 1) "Memory" else "CPU", day = day)
        Text(if (metric == 2) "CPU (strong line) and memory (muted line)" else "Server readings",
            color = Muted, style = MaterialTheme.typography.bodySmall)
        Text("One-minute server samples. Missing readings remain gaps.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }

    CossPanel(inset = 14.dp) {
        DirectoryRow("Protection", onClick = onProtection)
        HorizontalDivider(color = Rule)
        DirectoryRow("Backups", onClick = onBackups)
        MetricRow("Latest backup result", backup.result)
        listOf("/api/sysinfo", "/api/backup").forEach { path ->
            state.documentErrors[path]?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private data class OverviewReading(val label: String, val value: String, val note: String?)

@Composable internal fun LiveTransferRates(snapshot: Snapshot) {
    MetricRow("Download", rate(snapshot.downloadBps))
    MetricRow("Upload", rate(snapshot.uploadBps))
}

@Composable fun ResourceHistory(snapshot: Snapshot) {
    PageTitle("Resource history", "Recorded CPU and memory · last 30 minutes")
    Section("CPU & memory", "One-minute readings · missing samples stay as gaps") {
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) { Text("— CPU", color = Signal); Text("— Memory", color = Muted) }
        if (snapshot.history.none { it.secondsAgo <= 1_800 }) Text("No history received.", color = Muted) else ResourceChart(snapshot.history)
    }
    Section("Network & storage") {
        MetricRow("Download", rate(snapshot.downloadBps)); MetricRow("Upload", rate(snapshot.uploadBps))
        snapshot.disks.forEach { MetricRow("Disk ${it.name}", percent(it.usedPercent), "${bytes(it.freeBytes)} free") }
    }
}
