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
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.core.model.currentTransferRates
import io.github.mans230.rdpmonitor.data.DemoDocuments
import io.github.mans230.rdpmonitor.feature.more.backupDetails
import io.github.mans230.rdpmonitor.feature.more.DirectoryRow
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.serialization.json.*

@Composable fun OverviewScreen(snapshot: Snapshot, state: AppState,
    onBandwidth: () -> Unit = {}, onProtection: () -> Unit = {}, onBackups: () -> Unit = {}, onHistory: () -> Unit = {}) {
    fun document(path: String) = if (state.demo) DemoDocuments.at(path) else state.documents[path]
    val backup = backupDetails(document("/api/backup"), document("/api/setup"))
    val uptime = ((document("/api/sysinfo") as? JsonObject)?.get("uptime_s") as? JsonPrimitive)?.doubleOrNull
    val disk = snapshot.disks.firstOrNull()
    val diskDescription = disk?.freeBytes?.let { free ->
        disk.totalBytes?.let { total -> "${bytes(free)} free of ${bytes(total)}" } ?: "${bytes(free)} free"
    }

    LiquidLabel(if (state.demo) "MONITORING \u00b7 SAMPLE DATA" else "MONITORING \u00b7 ${if (state.administration) "ADMINISTRATION" else "READ ONLY"}")
    PageTitle("Overview", snapshot.host)
    LiquidCard(Modifier.testTag("memory-hero"), hero = true) {
        LiquidLabel("MEMORY PRESSURE")
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val number = snapshot.ram?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "\u2014"
            val scale = LocalDensity.current.fontScale
            val fitted = ((maxWidth.value - 36f * scale) / (number.length.coerceAtLeast(1) * .6f * scale)).coerceIn(24f, 64f)
            Row(verticalAlignment = androidx.compose.ui.Alignment.Bottom) {
                Text(number, modifier = Modifier.testTag("memory-number"), style = ReadingStyle.copy(fontSize = fitted.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, letterSpacing = (-2).sp), maxLines = 1)
                Text("%", color = Muted, style = ReadingStyle.copy(fontSize = 28.sp),
                    modifier = Modifier.padding(bottom = 10.dp).testTag("memory-unit"))
            }
        }
        Spacer(Modifier.height(18.dp))
        LiquidProgress(snapshot.ram?.div(100.0))
        if (LocalDensity.current.fontScale >= 1.3f) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${bytes(snapshot.ramUsed)} used", style = MaterialTheme.typography.bodySmall)
                Text("${bytes(snapshot.ramTotal)} installed", style = MaterialTheme.typography.bodySmall)
            }
        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${bytes(snapshot.ramUsed)} used", style = MaterialTheme.typography.bodySmall)
            Text("${bytes(snapshot.ramTotal)} installed", style = MaterialTheme.typography.bodySmall)
        }
    }
    val rates = snapshot.currentTransferRates(state.readingsStale || state.snapshotFromCache || (!state.connected && !state.demo))
    fun megabits(value: Double?) = value?.let { String.format(java.util.Locale.US, "%.1f", it * 8 / 1_000_000) } ?: "\u2014"
    val tiles = listOf(Triple("CPU", percent(snapshot.cpu), ""), Triple("DOWN", megabits(rates.download), "Mbps"),
        Triple("UP", megabits(rates.upload), "Mbps"), Triple("SESSIONS", snapshot.sessions?.toString() ?: "\u2014", ""))
    val tileColumns = if (LocalDensity.current.fontScale >= 1.5f) 2 else 4
    tiles.chunked(tileColumns).forEach { row ->
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { (label, value, unit) -> LiquidCard(Modifier.weight(1f).fillMaxHeight(), inset = 10.dp, radius = 18.dp) {
                LiquidLabel(label, compact = true)
                Row(verticalAlignment = androidx.compose.ui.Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(value, style = ReadingStyle.copy(fontSize = if (tileColumns == 4) 15.sp else 20.sp), maxLines = 1)
                    if (unit.isNotBlank()) Text(unit, color = Muted, style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp), maxLines = 1)
                }
            } }
        }
    }
    LiquidCard {
        Text("CPU & memory", style = MaterialTheme.typography.titleMedium)
        if (snapshot.history.isEmpty()) Text("No recorded readings in this window.", color = Muted)
        else ResourceChart(snapshot.history.filter { it.secondsAgo <= 1_800 })
        Text("CPU (orange) and memory (muted) \u00b7 30-minute history", color = Muted, style = MaterialTheme.typography.bodySmall)
        CossTextButton(onClick = onHistory) { Text("Resource history") }
    }
    CossPanel(inset = 14.dp) {
        Text("System readings", style = MaterialTheme.typography.titleMedium)
        MetricRow("Memory", percent(snapshot.ram), "${bytes(snapshot.ramUsed)} of ${bytes(snapshot.ramTotal)}")
        MetricRow(disk?.let { "Storage ${it.name}" } ?: "Storage", percent(disk?.usedPercent), diskDescription)
        MetricRow("Server uptime", uptimeText(uptime), if (!state.demo && !state.administration) "Requires administration approval" else null)
        DirectoryRow("Network & bandwidth", onClick = onBandwidth)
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

@Composable internal fun LiveTransferRates(snapshot: Snapshot, readingsStale: Boolean = false) {
    val rates = snapshot.currentTransferRates(readingsStale)
    MetricRow("Download", rate(rates.download))
    MetricRow("Upload", rate(rates.upload))
}

/** Windows the history page offers; the first three read live two-second samples. */
internal val resourceHistoryWindows = listOf(30, 60, 300, 1_800, 86_400)

/** True when a window is served by the server's live sampler rather than recorded history. */
internal fun resourceWindowIsLive(seconds: Int) = seconds <= 300

internal fun resourceWindowLabel(seconds: Int) = if (seconds < 60) "$seconds s" else if (seconds < 3_600) "${seconds / 60} min" else "${seconds / 3_600} hr"

@Composable fun ResourceHistory(snapshot: Snapshot, readingsStale: Boolean = false) {
    var window by rememberSaveable { mutableIntStateOf(3) }
    var metric by rememberSaveable { mutableIntStateOf(2) }
    val seconds = resourceHistoryWindows[window]
    val live = resourceWindowIsLive(seconds)
    val points = (if (live) snapshot.liveHistory else snapshot.history).filter { it.secondsAgo <= seconds }
        .map { if (metric == 1) it.copy(cpu = it.ram) else it }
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
        LiveTransferRates(snapshot, readingsStale)
        snapshot.disks.forEach { MetricRow("Disk ${it.name}", percent(it.usedPercent), "${bytes(it.freeBytes)} free") }
    }
}
