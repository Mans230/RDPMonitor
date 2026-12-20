package io.github.mans230.rdpmonitor.feature.overview

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.AppState
import io.github.mans230.rdpmonitor.core.model.NetworkLiveSample
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.core.model.currentTransferRates
import io.github.mans230.rdpmonitor.data.DemoDocuments
import io.github.mans230.rdpmonitor.feature.bandwidth.MaxLiveSampleAgeSeconds
import io.github.mans230.rdpmonitor.feature.bandwidth.NetworkHealth
import io.github.mans230.rdpmonitor.feature.bandwidth.NetworkHealthState
import io.github.mans230.rdpmonitor.feature.bandwidth.rememberNetworkNow
import io.github.mans230.rdpmonitor.feature.bandwidth.transferAgeLabel
import io.github.mans230.rdpmonitor.feature.bandwidth.transferAgeSeconds
import io.github.mans230.rdpmonitor.feature.bandwidth.transferBytes
import io.github.mans230.rdpmonitor.feature.bandwidth.transferRate
import io.github.mans230.rdpmonitor.feature.bandwidth.transferStatus
import io.github.mans230.rdpmonitor.feature.more.backupDetails
import io.github.mans230.rdpmonitor.feature.more.DirectoryRow
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.serialization.json.*

@Composable fun OverviewScreen(snapshot: Snapshot, state: AppState,
    onBandwidth: () -> Unit = {}, onProtection: () -> Unit = {}, onBackups: () -> Unit = {}, onHistory: () -> Unit = {},
    monitoringOnly: Boolean = false, samplesPaused: Boolean = false) {
    fun document(path: String) = if (state.demo) DemoDocuments.at(path) else state.documents[path]
    val backup = backupDetails(document("/api/backup"), document("/api/setup"))
    val uptime = ((document("/api/sysinfo") as? JsonObject)?.get("uptime_s") as? JsonPrimitive)?.doubleOrNull
    val disk = snapshot.disks.firstOrNull()
    val diskDescription = disk?.freeBytes?.let { free ->
        disk.totalBytes?.let { total -> "${bytes(free)} free of ${bytes(total)}" } ?: "${bytes(free)} free"
    }

    LiquidLabel(if (state.demo) "MONITORING \u00b7 SAMPLE DATA" else "MONITORING \u00b7 ${if (state.administration) "ADMINISTRATION" else "READ ONLY"}")
    PageTitle("Overview", snapshot.host)
    LiquidCard(Modifier.testTag("memory-hero").staggered(0), hero = true) {
        LiquidLabel("MEMORY PRESSURE")
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val number = snapshot.ram?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "\u2014"
            val scale = LocalDensity.current.fontScale
            val fitted = ((maxWidth.value - 36f * scale) / (number.length.coerceAtLeast(1) * .6f * scale)).coerceIn(24f, 64f)
            Row(verticalAlignment = androidx.compose.ui.Alignment.Bottom) {
                AnimatedReading(number, modifier = Modifier.testTag("memory-number"), maxLines = 1,
                    style = ReadingStyle.copy(fontSize = fitted.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, letterSpacing = (-2).sp))
                Text("%", color = Muted, style = ReadingStyle.copy(fontSize = 28.sp),
                    modifier = Modifier.padding(bottom = 10.dp).testTag("memory-unit"))
            }
        }
        Spacer(Modifier.height(18.dp))
        LiquidProgress(snapshot.ram?.div(100.0))
        if (monitoringOnly && snapshot.ramUsed == null && snapshot.ramTotal == null) {
            MetricRow("Server uptime", uptimeText(uptime))
        } else if (LocalDensity.current.fontScale >= 1.3f) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${bytes(snapshot.ramUsed)} used", style = MaterialTheme.typography.bodySmall)
                Text("${bytes(snapshot.ramTotal)} installed", style = MaterialTheme.typography.bodySmall)
            }
        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${bytes(snapshot.ramUsed)} used", style = MaterialTheme.typography.bodySmall)
            Text("${bytes(snapshot.ramTotal)} installed", style = MaterialTheme.typography.bodySmall)
        }
    }
    val telemetry = state.networkLive?.telemetry ?: snapshot.network
    val now = rememberNetworkNow(snapshot.capturedAt > 0 || state.networkLive != null)
    val age = transferAgeSeconds(telemetry, snapshot.sampleAgeSeconds,
        state.networkLive?.receivedAt ?: state.readingsAt, now)
    val paused = snapshot.stale
    val blocked = state.readingsStale || state.snapshotFromCache || (!state.connected && !state.demo) || paused ||
        state.networkHealth.state == NetworkHealthState.Paused || state.networkHealth.state == NetworkHealthState.Down
    val showRate = !blocked && (telemetry == null || (age != null && age <= MaxLiveSampleAgeSeconds))
    val current = telemetry?.current?.takeIf { showRate }
    val baseRates = snapshot.currentTransferRates(blocked)
    fun rateParts(value: Double?): Pair<String, String> {
        val text = transferRate(value)
        val parts = text.split(' ', limit = 2)
        return if (parts.size == 2) parts[0] to parts[1] else text to ""
    }
    val down = rateParts(current?.downloadBps ?: baseRates.download?.takeIf { telemetry == null && showRate })
    val up = rateParts(current?.uploadBps ?: baseRates.upload?.takeIf { telemetry == null && showRate })
    val basic = monitoringOnly && telemetry == null && snapshot.downloadBps == null && snapshot.uploadBps == null && snapshot.sessions == null
    val tiles = if (basic) listOf(Triple("CPU", percent(snapshot.cpu), ""), Triple("DISK", percent(disk?.usedPercent), ""))
    else listOf(Triple("CPU", percent(snapshot.cpu), ""), Triple("DOWN", down.first, down.second),
        Triple("UP", up.first, up.second), Triple("SESSIONS", snapshot.sessions?.toString() ?: "—", ""))
    val tileColumns = if (LocalDensity.current.fontScale >= 1.5f) 2 else 4
    tiles.chunked(tileColumns).forEachIndexed { rowIndex, row ->
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).staggered(1 + rowIndex), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { (label, value, unit) -> LiquidCard(Modifier.weight(1f).fillMaxHeight(), inset = 10.dp, radius = 18.dp) {
                LiquidLabel(label, compact = true)
                Row(verticalAlignment = androidx.compose.ui.Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    AnimatedReading(value, maxLines = 1, style = ReadingStyle.copy(fontSize = if (tileColumns == 4) 15.sp else 20.sp))
                    if (unit.isNotBlank()) Text(unit, color = Muted, style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp), maxLines = 1)
                }
            } }
        }
    }
    val networkStatus = when (state.networkHealth.state) {
        NetworkHealthState.Down -> "Network down — ${state.networkHealth.detail}"
        NetworkHealthState.Paused -> "Sampling paused"
        else -> transferStatus(telemetry, true, state.readingsStale, true, paused, age,
            legacyRateAvailable = telemetry == null && (baseRates.download != null || baseRates.upload != null))
    }
    if (!basic) networkStatus?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
    Text(if (basic) "Updated ${io.github.mans230.rdpmonitor.readingTimestamp(snapshot.capturedAt)}" else transferAgeLabel(age),
        color = Muted, style = MaterialTheme.typography.bodySmall)
    telemetry?.session?.let {
        Text("Session · IN ${transferBytes(it.downloadBytes)} · OUT ${transferBytes(it.uploadBytes)}",
            color = Muted, style = MaterialTheme.typography.bodySmall)
    }
    key(state.selected?.id, state.demo) {
        UsagePanel(snapshot, state.demo, samplesPaused || snapshot.stale || state.readingsStale ||
            !state.connected || state.snapshotFromCache || (monitoringOnly && now - snapshot.capturedAt > 15000L))
    }
    CossTextButton(onClick = onHistory) { Text("Resource history") }
    CossPanel(Modifier.staggered(5), inset = 14.dp) {
        Text("System readings", style = MaterialTheme.typography.titleMedium)
        MetricRow("Memory", percent(snapshot.ram), if (basic) null else "${bytes(snapshot.ramUsed)} of ${bytes(snapshot.ramTotal)}")
        MetricRow(disk?.let { "Storage ${it.name}" } ?: "Storage", percent(disk?.usedPercent), diskDescription)
        if (monitoringOnly) snapshot.disks.drop(1).forEach {
            MetricRow("Storage ${it.name}", percent(it.usedPercent), if (it.freeBytes == null) null else "${bytes(it.freeBytes)} free of ${bytes(it.totalBytes)}")
        }
        MetricRow("Server uptime", uptimeText(uptime), if (!monitoringOnly && !state.demo && !state.administration) "Requires administration approval" else null)
        DirectoryRow("Network & bandwidth", onClick = onBandwidth)
    }

    if (!monitoringOnly) CossPanel(Modifier.staggered(6), inset = 14.dp) {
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

@Composable internal fun LiveTransferRates(
    snapshot: Snapshot, readingsStale: Boolean = false, live: NetworkLiveSample? = null,
    health: NetworkHealth = NetworkHealth(), receivedAt: Long = 0L,
) {
    val telemetry = live?.telemetry ?: snapshot.network
    val now = rememberNetworkNow(snapshot.capturedAt > 0 || live != null)
    val age = transferAgeSeconds(telemetry, snapshot.sampleAgeSeconds, live?.receivedAt ?: receivedAt, now)
    val paused = snapshot.stale
    val blocked = readingsStale || paused ||
        health.state == NetworkHealthState.Paused || health.state == NetworkHealthState.Down
    val showRate = !blocked && (telemetry == null || (age != null && age <= MaxLiveSampleAgeSeconds))
    val current = telemetry?.current?.takeIf { showRate }
    val legacy = snapshot.takeIf { telemetry == null }
    val status = when (health.state) {
        NetworkHealthState.Down -> "Network down — ${health.detail}"
        NetworkHealthState.Paused -> "Sampling paused"
        else -> transferStatus(telemetry, true, readingsStale, true, paused, age,
            legacyRateAvailable = legacy?.downloadBps != null || legacy?.uploadBps != null)
    }
    MetricRow("Download", transferRate(current?.downloadBps ?: legacy?.downloadBps?.takeIf { showRate }))
    MetricRow("Upload", transferRate(current?.uploadBps ?: legacy?.uploadBps?.takeIf { showRate }))
    telemetry?.session?.let {
        Text("Session · IN ${transferBytes(it.downloadBytes)} · OUT ${transferBytes(it.uploadBytes)}",
            color = Muted, style = MaterialTheme.typography.bodySmall)
    }
    status?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
    Text(transferAgeLabel(age), color = Muted, style = MaterialTheme.typography.bodySmall)
}

/** Windows the history page offers; the first three read live two-second samples. */
internal val resourceHistoryWindows = listOf(30, 60, 300, 1_800, 86_400)

/** True when a window is served by the server's live sampler rather than recorded history. */
internal fun resourceWindowIsLive(seconds: Int) = seconds <= 300

internal fun resourceWindowLabel(seconds: Int) = if (seconds < 60) "$seconds s" else if (seconds < 3_600) "${seconds / 60} min" else "${seconds / 3_600} hr"

@Composable internal fun UsagePanel(snapshot: Snapshot, demo: Boolean, paused: Boolean) {
    var window by rememberSaveable { mutableIntStateOf(0) }
    var metric by rememberSaveable { mutableIntStateOf(2) }
    val live = window == 0
    val seconds = when (window) { 0 -> 60; 1 -> 1800; else -> 86400 }
    val source = if (live) snapshot.liveHistory else snapshot.history
    val points = remember(source, seconds, metric) {
        source.filter { it.secondsAgo in 0..seconds }
            .map { if (metric == 1) it.copy(cpu = it.ram) else it }
    }
    LiquidCard(Modifier.staggered(4), inset = 14.dp) {
        CossSegments(listOf("Live", "30 min", "24 hours"), window, { window = it }, Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            if (metric != 1) Text("— CPU", color = Accent)
            if (metric != 0) Text("— Memory", color = if (metric == 2) Muted else Accent)
        }
        if (points.none { it.cpu != null || (metric == 2 && it.ram != null) }) {
            Text(if (live) "No live readings in the last minute." else "No recorded readings in this window.", color = Muted)
        } else {
            ResourceChart(points, cpuOnly = metric != 2, seriesName = if (metric == 1) "Memory" else "CPU",
                timeRangeSeconds = seconds, liveSampleAt = snapshot.capturedAt.takeIf { live && !paused && !demo },
                endLabel = when { demo -> "Sample"; paused -> "Last update"; else -> "Now" })
        }
        CossSegments(listOf("CPU", "RAM", "Compare"), metric, { metric = it }, Modifier.fillMaxWidth())
        Text(when {
            demo -> "Preview · sample data"
            paused -> "Updates paused"
            live -> "Last 60 seconds"
            else -> "One-minute server samples"
        }, color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable fun ResourceHistory(snapshot: Snapshot, readingsStale: Boolean = false, receivedAt: Long = 0L) {
    var window by rememberSaveable { mutableIntStateOf(3) }
    var metric by rememberSaveable { mutableIntStateOf(2) }
    val seconds = resourceHistoryWindows[window]
    val live = resourceWindowIsLive(seconds)
    val source = if (live) snapshot.liveHistory else snapshot.history
    val points = remember(source, seconds, metric) {
        source.filter { it.secondsAgo <= seconds }.let { rows ->
            if (metric == 1) rows.map { it.copy(cpu = it.ram) } else rows
        }
    }
    PageTitle("Resource history", "CPU and memory as the server reports them")
    CossSegments(listOf("CPU", "RAM", "Compare"), metric, { metric = it }, Modifier.fillMaxWidth())
    CossSegments(resourceHistoryWindows.map(::resourceWindowLabel), window, { window = it }, Modifier.fillMaxWidth())
    Section("CPU & memory", if (live) "Two-second live readings · missing samples stay as gaps" else "One-minute recorded readings · missing samples stay as gaps") {
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) { Text("— CPU", color = Signal); Text("— Memory", color = Muted) }
        val empty = when {
            live && snapshot.liveHistory.isEmpty() -> "This server does not report live readings."
            live -> "No live readings in this window."
            else -> "No recorded readings in this window."
        }
        if (points.isEmpty()) Text(empty, color = Muted) else ResourceChart(points, cpuOnly = metric != 2, seriesName = if (metric == 1) "Memory" else "CPU", timeRangeSeconds = seconds)
    }
    Section("Network & storage") {
        LiveTransferRates(snapshot, readingsStale, receivedAt = receivedAt)
        snapshot.disks.forEach { MetricRow("Disk ${it.name}", percent(it.usedPercent), "${bytes(it.freeBytes)} free") }
    }
}
