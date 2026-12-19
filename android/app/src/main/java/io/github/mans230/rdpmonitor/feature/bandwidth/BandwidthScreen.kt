package io.github.mans230.rdpmonitor.feature.bandwidth

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.core.model.NetworkAdapter
import io.github.mans230.rdpmonitor.core.model.NetworkInterval
import io.github.mans230.rdpmonitor.core.model.NetworkLiveSample
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.core.model.Traffic
import io.github.mans230.rdpmonitor.feature.more.DirectoryRow
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import java.util.Locale

@Composable fun BandwidthScreen(
    traffic: Traffic?, snapshot: Snapshot? = null, onFiles: (() -> Unit)? = null,
    readingsStale: Boolean = false, connected: Boolean = true, receivedAt: Long = 0L,
    live: NetworkLiveSample? = null, health: NetworkHealth = NetworkHealth(), demo: Boolean = false,
) {
    val ink = Accent; val rule = Rule
    PageTitle("Bandwidth", "")
    if (demo) SampleDataChip(Modifier.staggered(0))
    val now = rememberNetworkNow(snapshot != null || live != null || health.lastSuccessAt > 0)
    LiveNetwork(snapshot, live, health, readingsStale, connected, receivedAt, now)
    onFiles?.let { CossPanel(Modifier.staggered(1), inset = 14.dp) { DirectoryRow("Server files", onClick = it) } }
    NetworkHealthSection(health, now)
    if (traffic == null || traffic.days.isEmpty()) {
        EmptyState(if (traffic == null) "No bandwidth accounting" else "No accounting records",
            if (traffic == null) "This server has not sent usage accounting. No usage totals are estimated."
            else "No accounting records have been collected yet. Usage is unknown.")
        return
    }
    val chartDays = traffic.days.takeLast(14)
    val chartMaximum = (chartDays.maxOfOrNull { it.totalBytes } ?: 0).coerceAtLeast(1_073_741_824)
    LiquidCard(Modifier.staggered(2), hero = true) {
        LiquidLabel(if (traffic.cycleStart != null && traffic.cycleEnd != null) "BILLING-CYCLE USAGE" else "RECORDED USAGE")
        val total = transferBytes(traffic.totalBytes).split(' ')
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            AnimatedReading(total.first(), style = ReadingStyle.copy(fontSize = 46.sp))
            Text(total.last(), Modifier.padding(bottom = 8.dp), color = Muted, style = MaterialTheme.typography.bodyMedium)
        }
        traffic.quotaFraction?.let { fraction ->
            LiquidProgress(fraction)
            MetricRow("Plan", transferBytes(traffic.quotaBytes), "${"%.1f".format(java.util.Locale.US, fraction * 100)}% used")
        }
    }
    Section("Daily transfer", "Total download + upload · binary units", Modifier.staggered(3)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(transferBytes(chartMaximum), color = Muted); Text("${chartDays.size} recorded days", color = Muted) }
        Canvas(Modifier.fillMaxWidth().height(110.dp)) {
            repeat(3) { i -> drawLine(rule, Offset(0f, size.height * i / 2), Offset(size.width, size.height * i / 2), 1.dp.toPx()) }
            val step = size.width / chartDays.size.coerceAtLeast(1)
            chartDays.forEachIndexed { i, day ->
                val height = size.height * (day.totalBytes / chartMaximum.toDouble()).toFloat().coerceIn(0f, 1f)
                drawRect(ink, Offset(i * step + step * .2f, size.height - height), androidx.compose.ui.geometry.Size(step * .6f, height))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { listOf(chartDays.first().label, chartDays.last().label).forEach { Text(it, color = Muted) } }
    }
    Section("Daily ledger", modifier = Modifier.staggered(4)) {
        traffic.days.asReversed().take(7).forEach { MetricRow("Day ${it.label}", transferBytes(it.totalBytes)) }
    }
    Section("Billing window", modifier = Modifier.staggered(5)) {
        MetricRow("Start", traffic.cycleStart ?: "Unavailable")
        MetricRow("End (exclusive)", traffic.cycleEnd ?: "Unavailable")
    }
    Section("Transfer totals", modifier = Modifier.staggered(6)) {
        MetricRow("Downloaded", transferBytes(traffic.downloadBytes)); MetricRow("Uploaded", transferBytes(traffic.uploadBytes))
    }
    traffic.scope?.let { Notice(it) }
    Notice("Accounting can contain gaps while the monitor is stopped. An unavailable reading is not a measured zero.")
}

private val networkWindowSeconds = listOf(60, 300)
private val networkWindowLabels = listOf("60 s", "5 min")

@Composable private fun LiveNetwork(
    snapshot: Snapshot?, live: NetworkLiveSample?, health: NetworkHealth,
    readingsStale: Boolean, connected: Boolean, receivedAt: Long, now: Long,
) {
    val telemetry = live?.telemetry ?: snapshot?.network
    val adapters = live?.adapters?.takeUnless { it.isEmpty() } ?: snapshot?.adapters
    val paused = snapshot?.stale == true
    val age = transferAgeSeconds(telemetry, snapshot?.sampleAgeSeconds, live?.receivedAt ?: receivedAt, now)
    val blocked = !connected || readingsStale || paused ||
        health.state == NetworkHealthState.Paused || health.state == NetworkHealthState.Down
    val showRate = !blocked && (telemetry == null || (age != null && age <= MaxLiveSampleAgeSeconds))
    val current = telemetry?.current?.takeIf { showRate }
    val legacy = snapshot?.takeIf { telemetry == null }
    val legacyDownload = legacy?.downloadBps?.takeIf { showRate }
    val legacyUpload = legacy?.uploadBps?.takeIf { showRate }
    val status = when (health.state) {
        NetworkHealthState.Down -> "Network down — ${health.detail}"
        NetworkHealthState.Paused -> "Sampling paused — ${health.detail}"
        else -> transferStatus(telemetry, snapshot != null || live != null, readingsStale, connected, paused, age,
            legacyRateAvailable = legacyDownload != null || legacyUpload != null)
    }
    val measured = current?.let { "Measured over ${durationLabel(it.seconds)} ending at ${transferClock(it.endAt)}" }
    val statusColor = if (status == null) Muted else Signal

    Section("Live network", "Whole-host download and upload · one-second samples") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            TransferNow("IN", "Download", current?.downloadBps ?: legacyDownload, Modifier.weight(1f))
            VerticalDivider(color = Rule, modifier = Modifier.height(IntrinsicSize.Min))
            TransferNow("OUT", "Upload", current?.uploadBps ?: legacyUpload, Modifier.weight(1f))
        }
        Text(status ?: measured ?: "Waiting for a measured interval.", style = MaterialTheme.typography.bodySmall, color = statusColor)
        Text(transferAgeLabel(age), style = MaterialTheme.typography.bodySmall, color = Muted)
        val session = telemetry?.session
        HorizontalDivider(color = Rule)
        Text("Session transfer", style = MaterialTheme.typography.titleMedium)
        when {
            session != null -> {
                MetricRow("Downloaded", transferBytes(session.downloadBytes),
                    "Since monitor start · ${transferClock(session.startedAt)} (device time)")
                MetricRow("Uploaded", transferBytes(session.uploadBytes), "Measured intervals only")
            }
            telemetry != null -> Text("This server version does not report session transfer totals. No totals are estimated.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
            else -> Text("Session totals require the server's live network history.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        if (telemetry != null) {
            var selection by rememberSaveable { mutableIntStateOf(0) }
            CossSegments(networkWindowLabels, selection, { selection = it }, Modifier.fillMaxWidth())
            val window = networkWindowSeconds[selection]
            val points = remember(telemetry, window) { telemetry.window(window) }
            val stats = remember(points) { points.transferStats() }
            if (points.isEmpty() || stats.measuredSeconds <= 0) {
                Text("No complete intervals in this window.", style = MaterialTheme.typography.bodySmall, color = Muted)
            } else {
                val maximum = maxOf(stats.peakDownloadBps ?: 0.0, stats.peakUploadBps ?: 0.0).coerceAtLeast(1.0)
                val end = telemetry.asOf ?: points.last().endAt
                NetworkChart(points, end - window * 1_000L, end, maximum)
                Text("${durationLabel(stats.measuredSeconds)} measured · ${points.size} intervals",
                    style = MaterialTheme.typography.bodySmall, color = Muted)
                TransferTable(stats)
            }
        }
        if (!adapters.isNullOrEmpty()) {
            HorizontalDivider(color = Rule)
            Text("Per-interface", style = MaterialTheme.typography.titleMedium)
            adapters.forEach { adapter ->
                val down = adapter.downloadBps.takeIf { showRate }
                val up = adapter.uploadBps.takeIf { showRate }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(adapter.name, style = MaterialTheme.typography.bodyLarge)
                        Text(adapterDetail(adapter), style = MaterialTheme.typography.bodySmall, color = Muted)
                    }
                    Text("↓ ${transferRate(down)}", style = ReadingStyle.copy(fontSize = 13.sp), textAlign = TextAlign.End)
                    Text("↑ ${transferRate(up)}", style = ReadingStyle.copy(fontSize = 13.sp), textAlign = TextAlign.End)
                }
            }
            Text("Latest sampler interval per adapter. The chart and session totals are whole-host and include every adapter.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        Text(TransferUnitsNote, style = MaterialTheme.typography.bodySmall, color = Muted)
    }
}

@Composable private fun TransferNow(direction: String, label: String, bps: Double?, modifier: Modifier = Modifier) {
    val state = if (bps == null) "not live" else "current"
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Muted, style = MaterialTheme.typography.labelMedium)
        Text(transferRate(bps), style = ReadingStyle.copy(fontSize = 30.sp),
            color = if (bps == null) Muted else Signal, maxLines = 1)
        Text("$direction · $state", color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun TransferTable(stats: TransferWindowStats) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("In window", Modifier.weight(.34f), color = Muted, style = MaterialTheme.typography.bodySmall)
        Text("Down", Modifier.weight(.33f), textAlign = TextAlign.End, color = Muted, style = MaterialTheme.typography.bodySmall)
        Text("Up", Modifier.weight(.33f), textAlign = TextAlign.End, color = Muted, style = MaterialTheme.typography.bodySmall)
    }
    HorizontalDivider(color = Rule)
    TransferTableRow("Peak", transferRate(stats.peakDownloadBps), transferRate(stats.peakUploadBps))
    TransferTableRow("Average", transferRate(stats.averageDownloadBps), transferRate(stats.averageUploadBps))
    TransferTableRow("Measured", transferBytes(stats.downloadBytes), transferBytes(stats.uploadBytes))
}

@Composable private fun TransferTableRow(label: String, download: String, upload: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(.34f), color = Muted, style = MaterialTheme.typography.bodySmall)
        Text(download, Modifier.weight(.33f), textAlign = TextAlign.End, style = ReadingStyle.copy(fontSize = 14.sp))
        Text(upload, Modifier.weight(.33f), textAlign = TextAlign.End, style = ReadingStyle.copy(fontSize = 14.sp))
    }
}

@Composable internal fun NetworkChart(points: List<NetworkInterval>, start: Long, end: Long, maximum: Double) {
    val ink = Accent
    val muted = Muted
    val rule = Rule
    val labelStyle = MaterialTheme.typography.bodySmall
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            SeriesLegend("Download · solid", ink, dashed = false)
            SeriesLegend("Upload · dashed", muted, dashed = true)
        }
        Text(transferRate(maximum), color = muted, style = labelStyle)
    }
    Canvas(Modifier.fillMaxWidth().height(110.dp).semantics {
        contentDescription = "Download (solid) and upload (dashed) rates. Blank spans have no measured intervals."
    }) {
        val top = 2.dp.toPx()
        val bottom = size.height - top
        repeat(3) { index ->
            val y = top + (bottom - top) * index / 2
            drawLine(rule, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
        fun x(at: Long) = ((at - start).toFloat() / (end - start).coerceAtLeast(1L).toFloat()) * size.width
        fun trace(color: Color, effect: PathEffect?, rate: (NetworkInterval) -> Double) {
            val path = Path()
            var priorEnd: Long? = null
            points.forEach { point ->
                val y = bottom - (bottom - top) * (rate(point) / maximum).toFloat().coerceIn(0f, 1f)
                if (priorEnd == point.startAt) path.lineTo(x(point.startAt), y)
                else path.moveTo(x(point.startAt), y)
                path.lineTo(x(point.endAt), y)
                priorEnd = point.endAt
            }
            drawPath(path, color, style = Stroke(width = 2.dp.toPx(), pathEffect = effect))
        }
        trace(ink, null, NetworkInterval::downloadBps)
        trace(muted, PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())), NetworkInterval::uploadBps)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(transferClock(start), color = muted, style = labelStyle)
        Text(transferClock(end), color = muted, style = labelStyle)
    }
}

@Composable private fun SeriesLegend(label: String, color: Color, dashed: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Canvas(Modifier.width(18.dp).height(3.dp)) {
            drawLine(color, Offset(0f, size.height / 2), Offset(size.width, size.height / 2),
                strokeWidth = 2.dp.toPx(),
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx())) else null)
        }
        Text(label, color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun NetworkHealthSection(health: NetworkHealth, now: Long) {
    val sampleAge = health.lastSuccessAt.takeIf { it > 0 }?.let { (now - it).coerceAtLeast(0L) / 1_000 }
    val stalled = (health.state == NetworkHealthState.Live || health.state == NetworkHealthState.Degraded) &&
        sampleAge != null && sampleAge > MaxLiveSampleAgeSeconds
    Section("Network health", "Observed on this device during this session") {
        Text(healthHeadline(health, now), style = MaterialTheme.typography.titleMedium)
        Text(if (stalled) "No new sample for $sampleAge s." else health.detail,
            style = MaterialTheme.typography.bodySmall, color = Muted)
        Text(if (health.lastSuccessAt > 0)
            "Last successful sample ${transferAgeLabel((now - health.lastSuccessAt).coerceAtLeast(0L) / 1_000).removePrefix("Last updated ")} (${transferClock(health.lastSuccessAt)})"
        else "No successful sample yet.", style = MaterialTheme.typography.bodySmall, color = Muted)
        HorizontalDivider(color = Rule)
        if (health.incidents.isEmpty()) {
            Text("No outages, failed polls or sampling gaps recorded while monitoring.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
        } else {
            Text("Recent incidents", style = MaterialTheme.typography.titleMedium)
            health.incidents.forEach { incident -> NetworkIncidentRow(incident, now) }
        }
    }
}

@Composable private fun NetworkIncidentRow(incident: NetworkIncident, now: Long) {
    val end = incident.endedAt
    val state = if (end == null) "Down now" else "Outage recovered"
    val reach = when (incident.serverReachable) {
        true -> "server responded"
        false -> "no server response"
        null -> "reachability unknown"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("$state · ${incident.cause.label} · ${networkDurationLabel(incident.durationSeconds(now))}",
            style = MaterialTheme.typography.bodyLarge)
        Text("${transferClock(incident.startedAt)} – ${end?.let { transferClock(it) } ?: "now"} · $reach",
            style = MaterialTheme.typography.bodySmall, color = Muted)
        Text(incident.evidence, style = MaterialTheme.typography.bodySmall, color = Muted)
    }
}

private fun healthHeadline(health: NetworkHealth, now: Long): String {
    val age = health.lastSuccessAt.takeIf { it > 0 }?.let { (now - it).coerceAtLeast(0L) / 1_000 }
    val state = if ((health.state == NetworkHealthState.Live || health.state == NetworkHealthState.Degraded) &&
        age != null && age > MaxLiveSampleAgeSeconds) NetworkHealthState.Degraded else health.state
    return when (state) {
        NetworkHealthState.Live -> "Live"
        NetworkHealthState.Degraded -> "Degraded — samples late"
        NetworkHealthState.Down -> "Down since ${transferClock(health.since)} · ${networkDurationLabel((now - health.since).coerceAtLeast(0L) / 1_000)}"
        NetworkHealthState.Paused -> "Paused since ${transferClock(health.since)}"
        NetworkHealthState.Unknown -> "Waiting for samples"
    }
}

private fun adapterDetail(adapter: NetworkAdapter): String = listOfNotNull(
    when (adapter.up) {
        false -> "link down"
        true -> "link up"
        null -> null
    },
    transferLinkSpeed(adapter.speedMbps)?.let { "link $it" },
    if (adapter.reset) "counters reset" else null,
).joinToString(" · ").ifBlank { "link state not reported" }

private fun durationLabel(seconds: Double) = if (seconds % 1.0 == 0.0) "${seconds.toInt()} s"
    else String.format(Locale.US, "%.1f s", seconds)
