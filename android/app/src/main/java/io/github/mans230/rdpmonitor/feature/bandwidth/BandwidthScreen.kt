package io.github.mans230.rdpmonitor.feature.bandwidth

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.core.model.NetworkAdapter
import io.github.mans230.rdpmonitor.core.model.NetworkInterval
import io.github.mans230.rdpmonitor.core.model.NetworkStatus
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.core.model.Traffic
import io.github.mans230.rdpmonitor.feature.more.DirectoryRow
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable fun BandwidthScreen(
    traffic: Traffic?, snapshot: Snapshot? = null, onFiles: (() -> Unit)? = null, readingsStale: Boolean = false
) {
    val ink = Signal; val rule = Rule
    PageTitle("Bandwidth", "")
    LiveNetwork(snapshot, readingsStale)
    onFiles?.let { CossPanel(inset = 14.dp) { DirectoryRow("Server files", onClick = it) } }
    if (traffic == null) { Notice("No bandwidth accounting has been received for this server. No usage totals are estimated."); return }
    if (traffic.days.isEmpty()) { Notice("No accounting records have been collected yet. Usage is unknown."); return }
    val chartDays = traffic.days.takeLast(14)
    val chartMaximum = (chartDays.maxOfOrNull { it.totalBytes } ?: 0).coerceAtLeast(1_073_741_824)
    Section("Recorded usage", if (traffic.cycleStart != null && traffic.cycleEnd != null) "Current billing window" else "Recorded ledger; billing window unavailable") {
        Text(bytes(traffic.totalBytes), style = ReadingStyle.copy(fontSize = 30.sp))
        traffic.quotaFraction?.let { fraction ->
            LinearProgressIndicator(progress = { fraction.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(), color = Signal, trackColor = Rule)
            MetricRow("Plan", bytes(traffic.quotaBytes), "${"%.1f".format(java.util.Locale.US, fraction * 100)}% used")
        }
        MetricRow("Downloaded", bytes(traffic.downloadBytes))
        MetricRow("Uploaded", bytes(traffic.uploadBytes))
    }
    Section("Billing window") {
        MetricRow("Start", traffic.cycleStart ?: "Unavailable")
        MetricRow("End (exclusive)", traffic.cycleEnd ?: "Unavailable")
    }
    Section("Daily transfer", "Total download + upload · GiB") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(bytes(chartMaximum), color = Muted); Text("${chartDays.size} recorded days", color = Muted) }
        Canvas(Modifier.fillMaxWidth().height(160.dp)) {
            repeat(3) { i -> drawLine(rule, Offset(0f, size.height * i / 2), Offset(size.width, size.height * i / 2), 1.dp.toPx()) }
            val step = size.width / chartDays.size.coerceAtLeast(1)
            chartDays.forEachIndexed { i, day ->
                val height = size.height * (day.totalBytes / chartMaximum.toDouble()).toFloat().coerceIn(0f, 1f)
                drawRect(ink, Offset(i * step + step * .2f, size.height - height), androidx.compose.ui.geometry.Size(step * .6f, height))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { listOf(chartDays.first().label, chartDays.last().label).forEach { Text(it, color = Muted) } }
    }
    Section("Daily ledger") {
        traffic.days.asReversed().take(7).forEach { MetricRow("Day ${it.label}", bytes(it.totalBytes)) }
    }
    traffic.scope?.let { Notice(it) }
    Notice("Accounting can contain gaps while the monitor is stopped. An unavailable reading is not a measured zero.")
}

private val networkWindowSeconds = listOf(30, 60, 300)
private val networkWindowLabels = listOf("30 s", "1 min", "5 min")

@Composable private fun LiveNetwork(snapshot: Snapshot?, readingsStale: Boolean) {
    val telemetry = snapshot?.network
    val current = telemetry?.current?.takeUnless { readingsStale }
    val legacy = snapshot?.takeIf { telemetry == null && !readingsStale }
    val clock = remember { DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()) }
    Section("Live network", "Whole-host adapter traffic") {
        MetricRow("Download", networkRate(current?.downloadBps ?: legacy?.downloadBps))
        MetricRow("Upload", networkRate(current?.uploadBps ?: legacy?.uploadBps))
        val status = when {
            readingsStale -> "Connection interrupted. Showing last recorded history."
            snapshot == null -> "Waiting for a server sample."
            telemetry == null -> "This server does not report live network history."
            current != null -> "${durationLabel(current.seconds)} interval ending at ${clock.format(Instant.ofEpochMilli(current.endAt))}"
            else -> when (telemetry.status) {
                NetworkStatus.WarmingUp -> "Waiting for two consecutive counter readings."
                NetworkStatus.Stale -> "The server's network samples are delayed."
                NetworkStatus.SamplingGap -> "Waiting for a new interval after a sampling gap."
                NetworkStatus.AdaptersChanged -> "Network adapters changed. Measuring again."
                NetworkStatus.CounterReset -> "Network counters reset. Measuring again."
                NetworkStatus.ClockChanged -> "The server clock changed. Measuring again."
                else -> "Network counters are unavailable."
            }
        }
        Text(status, style = MaterialTheme.typography.bodySmall, color = Muted)
        snapshot?.networkError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Warning) }
        val adapters = snapshot?.adapters
        when {
            snapshot == null -> Unit
            adapters == null -> Text("Per-adapter counters were not reported.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
            adapters.isEmpty() -> Text("No network adapters were reported.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
            else -> {
                Text("Adapters", style = MaterialTheme.typography.titleSmall)
                val listHeight = (LocalConfiguration.current.screenHeightDp * .32f).dp.coerceIn(160.dp, 320.dp)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = listHeight).testTag("adapter-list")) {
                    itemsIndexed(adapters, key = { _, adapter -> adapter.name }) { index, adapter ->
                        if (index > 0) HorizontalDivider(color = Rule)
                        AdapterRow(adapter)
                    }
                }
                Text("Adapter byte, error and drop totals are measured since the adapter started.",
                    style = MaterialTheme.typography.bodySmall, color = Muted)
            }
        }
        if (telemetry != null) {
            var selection by rememberSaveable { mutableIntStateOf(0) }
            CossSegments(networkWindowLabels, selection, { selection = it }, Modifier.fillMaxWidth())
            val window = networkWindowSeconds[selection]
            val points = remember(telemetry, window) { telemetry.window(window) }
            val end = telemetry.asOf
            if (points.isEmpty() || end == null) {
                Text("No complete intervals in this window.", style = MaterialTheme.typography.bodySmall, color = Muted)
            } else {
                NetworkChart(points, end - window * 1000L, end, clock)
                Text("${durationLabel(points.sumOf { it.seconds })} measured", style = MaterialTheme.typography.bodySmall, color = Muted)
                MetricRow("Downloaded in window", networkAmount(points.sumOf { it.downloadBytes.toDouble() }))
                MetricRow("Uploaded in window", networkAmount(points.sumOf { it.uploadBytes.toDouble() }))
            }
        }
    }
}

@Composable private fun AdapterRow(adapter: NetworkAdapter) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(adapter.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(when (adapter.isUp) {
                true -> "Up"; false -> "Down"; null -> "State unknown"
            }, color = if (adapter.isUp == false) Warning else Muted, style = MaterialTheme.typography.bodySmall)
        }
        Text("Down ${networkRate(adapter.downloadBps)} · Up ${networkRate(adapter.uploadBps)}",
            style = MaterialTheme.typography.bodySmall)
        val speed = adapter.speedMbps?.takeIf { it > 0 }?.let { " · $it Mbps link" }.orEmpty()
        Text("Errors ${adapterCount(adapter.errorTotal)} · Drops ${adapterCount(adapter.dropTotal)}$speed",
            color = Muted, style = MaterialTheme.typography.bodySmall)
        if (adapter.addresses.isNotEmpty()) Text(adapter.addresses.joinToString(", "),
            color = Muted, style = MaterialTheme.typography.bodySmall)
        if (adapter.countersReset) Text("Adapter counters reset; waiting for a fresh delta.",
            color = Warning, style = MaterialTheme.typography.bodySmall)
    }
}

private fun adapterCount(value: Long?) = value?.toString() ?: "—"

@Composable private fun NetworkChart(points: List<NetworkInterval>, start: Long, end: Long, clock: DateTimeFormatter) {
    val ink = Signal
    val muted = Muted
    val rule = Rule
    val maximum = points.maxOf { maxOf(it.downloadBps, it.uploadBps) }.coerceAtLeast(1.0)
    val labelStyle = MaterialTheme.typography.bodySmall
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("— Download", color = ink, style = labelStyle)
        Text("- - Upload", color = muted, style = labelStyle)
    }
    Text(networkRate(maximum), color = muted, style = labelStyle)
    Canvas(Modifier.fillMaxWidth().height(100.dp).semantics {
        contentDescription = "Download and upload history. Blank spans have no measured intervals."
    }) {
        val top = 2.dp.toPx()
        val bottom = size.height - top
        repeat(3) { index ->
            val y = top + (bottom - top) * index / 2
            drawLine(rule, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
        fun x(at: Long) = ((at - start).toFloat() / (end - start)) * size.width
        fun trace(color: Color, effect: PathEffect?, rate: (NetworkInterval) -> Double) {
            val path = Path()
            var priorEnd: Long? = null
            points.forEach { point ->
                val y = bottom - (bottom - top) * (rate(point) / maximum).toFloat()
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
        Text(clock.format(Instant.ofEpochMilli(start)), color = muted, style = labelStyle)
        Text(clock.format(Instant.ofEpochMilli(end)), color = muted, style = labelStyle)
    }
}

private fun durationLabel(seconds: Double) = if (seconds % 1.0 == 0.0) "${seconds.toInt()} s"
    else String.format(Locale.US, "%.1f s", seconds)

private fun networkRate(value: Double?): String = value?.takeIf { it.isFinite() && it >= 0 }
    ?.let { "${networkAmount(it)}/s" } ?: "—"

private fun networkAmount(value: Double): String = when {
    value == 0.0 -> "0 B"
    value < 0.1 -> "<0.1 B"
    value < 1024 -> String.format(Locale.US, "%.1f B", value)
    value < 1024.0 * 1024 -> String.format(Locale.US, "%.1f KiB", value / 1024)
    value < 1024.0 * 1024 * 1024 -> String.format(Locale.US, "%.1f MiB", value / (1024.0 * 1024))
    else -> String.format(Locale.US, "%.1f GiB", value / (1024.0 * 1024 * 1024))
}
