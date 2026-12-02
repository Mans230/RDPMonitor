package io.github.mans230.rdpmonitor.feature.overview

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.AppState
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.core.model.HISTORY_RETENTION_SECONDS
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
    var historyWindow by rememberSaveable { mutableIntStateOf(recordedHistoryWindows.indexOf(86_400)) }
    fun document(path: String) = if (state.demo) DemoDocuments.at(path) else state.documents[path]
    val backup = backupDetails(document("/api/backup"), document("/api/setup"))
    val uptime = ((document("/api/sysinfo") as? JsonObject)?.get("uptime_s") as? JsonPrimitive)?.doubleOrNull
    val disk = snapshot.disks.firstOrNull()
    val diskDescription = disk?.freeBytes?.let { free ->
        disk.totalBytes?.let { total -> "${bytes(free)} free of ${bytes(total)}" } ?: "${bytes(free)} free"
    }

    PageTitle(stringResource(R.string.page_server_overview), snapshot.host)
    val metrics = listOf(
        OverviewReading(stringResource(R.string.metric_cpu), percent(snapshot.cpu), snapshot.cores?.let { "$it logical processors" }),
        OverviewReading(stringResource(R.string.metric_memory), percent(snapshot.ram), "${bytes(snapshot.ramUsed)} of ${bytes(snapshot.ramTotal)}"),
        OverviewReading(disk?.let { stringResource(R.string.metric_storage_named, it.name) } ?: stringResource(R.string.metric_storage),
            percent(disk?.usedPercent), diskDescription),
        OverviewReading(stringResource(R.string.metric_uptime), uptimeText(uptime),
            if (!state.demo && !state.administration) stringResource(R.string.requires_administration) else null)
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
        Text("Processor", style = MaterialTheme.typography.titleMedium)
        MetricRow("Frequency", snapshot.cpuFrequencyMhz?.let { "${it.toInt()} MHz" } ?: "—",
            snapshot.cpuFrequencyMaxMhz?.let { "Maximum ${it.toInt()} MHz" })
        MetricRow("Steal time", percent(snapshot.stealPercent))
        val cores = snapshot.perCore
        when {
            cores == null -> Text("Per-core CPU was not reported.", color = Muted, style = MaterialTheme.typography.bodySmall)
            cores.isEmpty() -> Text("The server reported no per-core readings.", color = Muted, style = MaterialTheme.typography.bodySmall)
            else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp).testTag("per-core-list")) {
                itemsIndexed(cores) { index, value ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Core ${index + 1}", Modifier.width(72.dp), style = MaterialTheme.typography.bodySmall)
                        if (value != null) {
                            LinearProgressIndicator(progress = { (value / 100.0).toFloat() }, Modifier.weight(1f).height(6.dp),
                                color = Signal, trackColor = Rule)
                        } else Spacer(Modifier.weight(1f))
                        Text(percent(value), Modifier.width(60.dp), textAlign = TextAlign.End,
                            style = ReadingStyle.merge(MaterialTheme.typography.bodySmall))
                    }
                }
            }
        }
    }

    CossPanel(inset = 14.dp) {
        Text("Memory & disk I/O", style = MaterialTheme.typography.titleMedium)
        MetricRow("Memory used", "${bytes(snapshot.ramUsed)} of ${bytes(snapshot.ramTotal)}")
        MetricRow("Swap used", bytes(snapshot.swapUsedBytes),
            snapshot.swapTotalBytes?.let { "${bytes(it)} total" })
        MetricRow("Swap pressure", percent(snapshot.swapPercent))
        MetricRow("Disk read", rate(snapshot.diskReadBps))
        MetricRow("Disk write", rate(snapshot.diskWriteBps))
    }

    CossPanel(inset = 14.dp) {
        Text("Remote access", style = MaterialTheme.typography.titleMedium)
        MetricRow("Reported processes", snapshot.processCount?.toString() ?: "—",
            snapshot.processCount?.let { "${snapshot.processes.size} rows received" })
        val ips = snapshot.rdpIps
        when {
            ips == null -> Text("RDP addresses were not reported.", color = Muted, style = MaterialTheme.typography.bodySmall)
            ips.isEmpty() -> Text("No active RDP addresses were reported.", color = Muted, style = MaterialTheme.typography.bodySmall)
            else -> ips.forEach { MetricRow("RDP address", it) }
        }
    }

    CossPanel(inset = 14.dp) {
        DirectoryRow("Network & bandwidth", onClick = onBandwidth)
        LiveTransferRates(snapshot)
        snapshot.networkError?.let { Text(it, color = Warning, style = MaterialTheme.typography.bodySmall) }
        snapshot.adapters?.let { adapters ->
            Text(if (adapters.isEmpty()) "No network adapters were reported."
                else "${adapters.size} network adapters · details in Network & bandwidth",
                color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }

    CossPanel(inset = 14.dp) {
        Text("Resource history", style = MaterialTheme.typography.titleMedium)
        CossSegments(listOf("CPU", "RAM", "Compare"), metric, { metric = it }, Modifier.fillMaxWidth())
        CossSegments(recordedHistoryWindows.map(::resourceWindowLabel), historyWindow, { historyWindow = it }, Modifier.fillMaxWidth())
        val seconds = recordedHistoryWindows[historyWindow]
        val history = remember(snapshot.history, metric, historyWindow) {
            snapshot.history.filter { it.secondsAgo <= seconds }
                .map { if (metric == 1) it.copy(cpu = it.ram) else it }
        }
        if (history.isEmpty()) Text("No recorded readings in this window.", color = Muted)
        else ResourceChart(history, cpuOnly = metric != 2, seriesName = if (metric == 1) "Memory" else "CPU",
            timeRangeSeconds = seconds)
        Text(if (metric == 2) "CPU (strong line) and memory (muted line)" else "Server readings",
            color = Muted, style = MaterialTheme.typography.bodySmall)
        Text("One-minute server samples retained for three days. Missing readings remain gaps.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }

    CossPanel(inset = 14.dp) {
        DirectoryRow(stringResource(R.string.row_protection), onClick = onProtection)
        HorizontalDivider(color = Rule)
        DirectoryRow(stringResource(R.string.row_backups), onClick = onBackups)
        MetricRow(stringResource(R.string.row_latest_backup_result), backup.result)
        listOf("/api/sysinfo", "/api/backup").forEach { path ->
            state.documentErrors[path]?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private data class OverviewReading(val label: String, val value: String, val note: String?)

@Composable internal fun LiveTransferRates(snapshot: Snapshot) {
    MetricRow(stringResource(R.string.metric_download), rate(snapshot.downloadBps))
    MetricRow(stringResource(R.string.metric_upload), rate(snapshot.uploadBps))
}

/** Short windows read the server's two-second live sampler; recorded windows use /api/history. */
internal val liveHistoryWindows = listOf(30, 60, 300)

/** The server keeps three days of one-minute rows; no window claims more than that. */
internal val recordedHistoryWindows = listOf(3_600, 21_600, 86_400, HISTORY_RETENTION_SECONDS)

internal val resourceHistoryWindows = liveHistoryWindows + recordedHistoryWindows

/** True when a window is served by the server's live sampler rather than recorded history. */
internal fun resourceWindowIsLive(seconds: Int) = seconds in liveHistoryWindows

internal fun resourceWindowLabel(seconds: Int) = if (seconds < 60) "$seconds s" else if (seconds < 3_600) "${seconds / 60} min" else "${seconds / 3_600} hr"

@Composable fun ResourceHistory(snapshot: Snapshot) {
    var window by rememberSaveable { mutableIntStateOf(resourceHistoryWindows.indexOf(86_400)) }
    val seconds = resourceHistoryWindows[window]
    val live = resourceWindowIsLive(seconds)
    val points = (if (live) snapshot.liveHistory else snapshot.history).filter { it.secondsAgo <= seconds }
    val recorded = remember(snapshot.history, seconds) { snapshot.history.filter { it.secondsAgo <= seconds } }
    PageTitle("Resource history", "CPU, memory, network and disk as the server reports them")
    CossSegments(liveHistoryWindows.map(::resourceWindowLabel), liveHistoryWindows.indexOf(seconds),
        { window = resourceHistoryWindows.indexOf(liveHistoryWindows[it]) }, Modifier.fillMaxWidth())
    CossSegments(recordedHistoryWindows.map(::resourceWindowLabel), recordedHistoryWindows.indexOf(seconds),
        { window = resourceHistoryWindows.indexOf(recordedHistoryWindows[it]) }, Modifier.fillMaxWidth())
    Section("CPU & memory", if (live) "Two-second live readings · missing samples stay as gaps" else "One-minute recorded readings · the server retains three days · missing samples stay as gaps") {
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) { Text("— CPU", color = Signal); Text("— Memory", color = Muted) }
        val empty = when {
            live && snapshot.liveHistory.isEmpty() -> stringResource(R.string.history_no_live_server)
            live -> stringResource(R.string.history_no_live_window)
            else -> stringResource(R.string.history_empty_window)
        }
        if (points.isEmpty()) Text(empty, color = Muted) else ResourceChart(points, timeRangeSeconds = seconds)
    }
    Section("Network", "Recorded whole-host rates · missing intervals stay as gaps") {
        if (recorded.none { it.downloadBps != null || it.uploadBps != null })
            Text("No recorded network rates in this window.", color = Muted)
        else RateHistoryChart(recorded, seconds, { it.downloadBps }, "Download", { it.uploadBps }, "Upload")
    }
    Section("Disk", "Recorded whole-host read and write rates · missing intervals stay as gaps") {
        if (recorded.none { it.diskReadBps != null || it.diskWriteBps != null })
            Text("No recorded disk rates in this window.", color = Muted)
        else RateHistoryChart(recorded, seconds, { it.diskReadBps }, "Read", { it.diskWriteBps }, "Write")
    }
    Section("Current network & storage") {
        MetricRow("Download", rate(snapshot.downloadBps)); MetricRow("Upload", rate(snapshot.uploadBps))
        MetricRow("Disk read", rate(snapshot.diskReadBps)); MetricRow("Disk write", rate(snapshot.diskWriteBps))
        snapshot.disks.forEach { MetricRow("Disk ${it.name}", percent(it.usedPercent), "${bytes(it.freeBytes)} free") }
    }
}
