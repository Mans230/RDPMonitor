package io.github.mans230.rdpmonitor.feature.overview

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.AppState
import io.github.mans230.rdpmonitor.R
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
        DirectoryRow(stringResource(R.string.row_network_bandwidth), onClick = onBandwidth)
        LiveTransferRates(snapshot)
    }

    CossPanel(inset = 14.dp) {
        Text(stringResource(R.string.resource_history_title), style = MaterialTheme.typography.titleMedium)
        CossSegments(listOf(stringResource(R.string.metric_cpu), stringResource(R.string.metric_ram),
            stringResource(R.string.segment_compare)), metric, { metric = it }, Modifier.fillMaxWidth())
        CossSegments(listOf(stringResource(R.string.segment_30_min), stringResource(R.string.segment_24_hours)),
            if (day) 1 else 0, { day = it == 1 }, Modifier.fillMaxWidth())
        val history = remember(snapshot.history, metric, day) {
            snapshot.history.filter { day || it.secondsAgo <= 1_800 }
                .map { if (metric == 1) it.copy(cpu = it.ram) else it }
        }
        if (history.isEmpty()) Text(stringResource(R.string.history_empty_window), color = Muted)
        else ResourceChart(history, cpuOnly = metric != 2,
            seriesName = if (metric == 1) stringResource(R.string.metric_memory) else stringResource(R.string.metric_cpu), day = day)
        Text(if (metric == 2) stringResource(R.string.history_chart_cpu_memory) else stringResource(R.string.history_chart_server_readings),
            color = Muted, style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.history_samples_note), color = Muted, style = MaterialTheme.typography.bodySmall)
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

/** Windows the history page offers; the first three read live two-second samples. */
internal val resourceHistoryWindows = listOf(30, 60, 300, 1_800)

/** True when a window is served by the server's live sampler rather than recorded history. */
internal fun resourceWindowIsLive(seconds: Int) = seconds <= 300

internal fun resourceWindowLabel(seconds: Int) = if (seconds < 60) "$seconds s" else if (seconds < 3_600) "${seconds / 60} min" else "${seconds / 3_600} hr"

@Composable fun ResourceHistory(snapshot: Snapshot) {
    var window by rememberSaveable { mutableIntStateOf(resourceHistoryWindows.lastIndex) }
    val seconds = resourceHistoryWindows[window]
    val live = resourceWindowIsLive(seconds)
    val points = (if (live) snapshot.liveHistory else snapshot.history).filter { it.secondsAgo <= seconds }
    PageTitle(stringResource(R.string.resource_history_title), stringResource(R.string.resource_history_detail))
    CossSegments(resourceHistoryWindows.map(::resourceWindowLabel), window, { window = it }, Modifier.fillMaxWidth())
    Section(stringResource(R.string.section_cpu_memory),
        if (live) stringResource(R.string.history_live_live_note) else stringResource(R.string.history_recorded_note)) {
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Text(stringResource(R.string.history_legend_cpu), color = Signal); Text(stringResource(R.string.history_legend_memory), color = Muted)
        }
        val empty = when {
            live && snapshot.liveHistory.isEmpty() -> stringResource(R.string.history_no_live_server)
            live -> stringResource(R.string.history_no_live_window)
            else -> stringResource(R.string.history_empty_window)
        }
        if (points.isEmpty()) Text(empty, color = Muted) else ResourceChart(points, timeRangeSeconds = seconds)
    }
    Section(stringResource(R.string.section_network_storage)) {
        MetricRow(stringResource(R.string.metric_download), rate(snapshot.downloadBps)); MetricRow(stringResource(R.string.metric_upload), rate(snapshot.uploadBps))
        snapshot.disks.forEach { MetricRow(stringResource(R.string.history_disk_row, it.name), percent(it.usedPercent), stringResource(R.string.history_free_suffix, bytes(it.freeBytes))) }
    }
}
