package io.github.mans230.rdpmonitor.feature.disk

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.feature.more.DirectoryRow
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import java.util.Locale

/**
 * The Disk destination: mounted volumes, measured host I/O, bounded folder consumers and the
 * working directories psutil actually reported. Every card names its own missing metric.
 */
@Composable fun DiskScreen(
    snapshot: Snapshot,
    usage: DiskUsage?,
    requestedPath: String?,
    usageLoading: Boolean,
    usageError: String?,
    processes: ProcessDirectories?,
    processesLoading: Boolean,
    processesError: String?,
    demo: Boolean,
    readingsStale: Boolean,
    onSelectVolume: (String) -> Unit,
    onDrill: (String) -> Unit,
    onUp: () -> Unit,
    onRescan: () -> Unit,
) {
    val threshold = snapshot.diskPolicy?.thresholdPercent
    PageTitle("Disk", snapshot.host)
    LiquidLabel(if (demo) "DISK · SAMPLE DATA" else "DISK · LIVE SERVER")
    if (demo) Notice("Sample data — demonstration only. It is never mixed with a server reading.")
    StorageHero(snapshot.disks, threshold, snapshot.diskPolicy, demo)
    Section("Volumes", "Capacity and the monitor's own alert threshold") {
        if (snapshot.disks.isEmpty()) Notice("The server did not report any mounted volumes. Capacity is unknown.")
        snapshot.disks.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(color = Rule)
            VolumeRow(row, threshold, index)
        }
        snapshot.diskPolicy?.let { policy ->
            LiquidLabel(if (policy.source == "configured") "ALERT THRESHOLD ${diskPercentText(policy.thresholdPercent)} · MONITOR CONFIG"
                else "ALERT THRESHOLD ${diskPercentText(policy.thresholdPercent)} · MONITOR DEFAULT")
        } ?: Notice("The server did not report its disk alert threshold; healthy state cannot be claimed.")
    }
    DiskPerformance(snapshot, readingsStale, demo)
    if (!demo && snapshot.diskPolicy == null) {
        Notice("Update the Windows panel for folder and process reports.")
        return
    }
    FolderContents(snapshot.disks, usage, requestedPath, usageLoading, usageError, readingsStale,
        onSelectVolume, onDrill, onUp, onRescan)
    ProcessDirectoriesCard(processes, processesLoading, processesError, readingsStale, onRescan)
}

@Composable private fun StorageHero(disks: List<DiskRow>, threshold: Double?, policy: DiskPolicy?, demo: Boolean) {
    val summary = capacitySummary(disks)
    LiquidCard(hero = true) {
        LiquidLabel(if (demo) "STORAGE · SAMPLE DATA" else "STORAGE")
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(diskPercentText(summary.percent), style = ReadingStyle.copy(fontSize = 46.sp))
            Text(if (summary.complete) "used" else "of measured capacity", Modifier.padding(bottom = 8.dp),
                color = Muted, style = MaterialTheme.typography.bodyMedium)
        }
        LiquidProgress(summary.percent?.div(100))
        MetricRow("Used", diskBytes(summary.used), if (summary.partialVolumes > 0)
            "${summary.partialVolumes} of ${summary.volumes} volumes do not report used space" else null)
        MetricRow("Free", diskBytes(summary.free))
        MetricRow("Capacity", diskBytes(summary.total))
        val unhealthy = disks.map { diskHealth(it.usedPercent, threshold) }
        Text(when {
            threshold == null -> "Alert threshold not reported — health is unknown."
            unhealthy.any { it == DiskHealth.AboveThreshold } ->
                "Above the ${diskPercentText(threshold)} alert threshold on ${unhealthy.count { it == DiskHealth.AboveThreshold }} volume(s)."
            unhealthy.any { it == DiskHealth.Unknown } -> "Some volumes cannot be evaluated against the ${diskPercentText(threshold)} threshold."
            else -> "All volumes are below the ${diskPercentText(threshold)} alert threshold."
        }, style = MaterialTheme.typography.bodySmall,
            color = when {
                unhealthy.any { it == DiskHealth.AboveThreshold } -> Warning
                unhealthy.any { it == DiskHealth.Unknown } -> Muted
                else -> Muted
            })
        if (policy?.source == "monitor-default")
            Text("The monitor config did not provide a valid disk_threshold; the documented 90% default is shown.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
    }
}

@Composable private fun VolumeRow(row: DiskRow, threshold: Double?, index: Int) {
    val health = diskHealth(row.usedPercent, threshold)
    val usage = row.usedPercent?.takeIf { it.isFinite() }?.div(100)
    Column(Modifier.fillMaxWidth().testTag("disk-volume-$index"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(diskMountLabel(row), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(diskHealthText(health, threshold),
                color = if (health == DiskHealth.AboveThreshold) Warning else Muted,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp))
        }
        LiquidProgress(usage)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(diskPercentText(row.usedPercent), style = MaterialTheme.typography.titleMedium)
            Text(diskFreeText(row.freeBytes, row.totalBytes), color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        Text(diskUsedText(row.usedBytes, row.totalBytes), color = Muted, style = MaterialTheme.typography.bodySmall)
        Text("${diskFilesystemLabel(row)} · ${row.device ?: "device not reported"}",
            color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

private val diskWindows = listOf("Throughput", "IOPS")

@Composable private fun DiskPerformance(snapshot: Snapshot, readingsStale: Boolean, demo: Boolean) {
    val io = snapshot.diskIo
    val stale = readingsStale || snapshot.stale
    val history = snapshot.diskHistory
    Section("Disk performance", "Whole-host I/O between the last two server samples") {
        Text(diskIoStatusText(io, stale), style = MaterialTheme.typography.bodySmall,
            color = if (stale || io?.status != DiskIoStatus.Measured) Warning else Muted)
        MetricRow("Read", diskRateText(io?.readBps))
        MetricRow("Write", diskRateText(io?.writeBps))
        MetricRow("Read IOPS", diskIopsText(io?.readIops))
        MetricRow("Write IOPS", diskIopsText(io?.writeIops))
        MetricRow("Average latency", io?.latencyMs?.let(::diskLatencyText) ?: "Not exposed by psutil",
            "psutil read/write service time; coarse on Windows")
        MetricRow("Queue depth", "Not exposed by psutil")
        if (history.isEmpty()) {
            Text("No measured disk samples in the last five minutes. The chart is unavailable, not zero.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
        } else {
            var mode by rememberSaveable { mutableIntStateOf(0) }
            CossSegments(diskWindows, mode, { mode = it }, Modifier.fillMaxWidth())
            DiskChart(history, mode == 1, demo, stale)
        }
        io?.devices?.takeIf { it.isNotEmpty() }?.let { devices ->
            var open by rememberSaveable { mutableStateOf(false) }
            CossTextButton(onClick = { open = !open }) { Text(if (open) "Hide per-device counters" else "Show ${devices.size} per-device counters") }
            if (open) devices.forEach { device ->
                MetricRow(device.device,
                    "${diskRateText(device.readBps)} read · ${diskRateText(device.writeBps)} write",
                    "${diskIopsText(device.readIops)} read · ${diskIopsText(device.writeIops)} write")
            }
        }
    }
}

@Composable private fun DiskChart(points: List<DiskPoint>, iops: Boolean, demo: Boolean, stale: Boolean) {
    val visible = points.filter { it.secondsAgo in 0..120 }
    val read = visible.mapNotNull { if (iops) it.readIops else it.readBps }
    val write = visible.mapNotNull { if (iops) it.writeIops else it.writeBps }
    if (read.isEmpty() && write.isEmpty()) {
        Text("No ${if (iops) "IOPS" else "throughput"} samples in the last two minutes.",
            style = MaterialTheme.typography.bodySmall, color = Muted)
        return
    }
    val maximum = (read + write).maxOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 1.0
    val window = (visible.firstOrNull()?.secondsAgo ?: 120).coerceIn(10, 120)
    val labelStyle = MaterialTheme.typography.bodySmall
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("— Read", color = Signal, style = labelStyle)
        Text("- - Write", color = Muted, style = labelStyle)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(if (iops) diskIopsText(maximum) else diskRateText(maximum), color = Muted, style = labelStyle)
        Text(if (demo) "sample" else if (stale) "last measured" else "live", color = Muted, style = labelStyle)
    }
    val ink = Signal
    val secondary = Muted
    val rule = Rule
    Canvas(Modifier.fillMaxWidth().height(104.dp).semantics {
        contentDescription = "Disk ${if (iops) "IOPS" else "throughput"} history for the last $window seconds. " +
            "Blank spans have no measured sample."
    }) {
        val top = 2.dp.toPx()
        val bottom = size.height - top
        repeat(3) { index ->
            val y = top + (bottom - top) * index / 2
            drawLine(rule, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
        fun x(secondsAgo: Int) = size.width * (1f - secondsAgo.toFloat() / window)
        fun trace(color: Color, effect: PathEffect?, value: (DiskPoint) -> Double?) {
            val path = Path()
            var started = false
            visible.forEach { point ->
                val reading = value(point)
                if (reading == null) { started = false; return@forEach }
                val y = bottom - (bottom - top) * (reading.coerceIn(0.0, maximum) / maximum).toFloat()
                val at = x(point.secondsAgo)
                if (started) path.lineTo(at, y) else path.moveTo(at, y)
                started = true
            }
            drawPath(path, color, style = Stroke(width = 2.dp.toPx(), pathEffect = effect))
        }
        trace(ink, null, { if (iops) it.readIops else it.readBps })
        trace(secondary, PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
            { if (iops) it.writeIops else it.writeBps })
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("${window / 60} min ${window % 60} s ago", color = Muted, style = labelStyle)
        Text("now", color = Muted, style = labelStyle)
    }
}

@Composable private fun FolderContents(disks: List<DiskRow>, usage: DiskUsage?, requestedPath: String?,
    loading: Boolean, error: String?, readingsStale: Boolean, onSelectVolume: (String) -> Unit,
    onDrill: (String) -> Unit, onUp: () -> Unit, onRescan: () -> Unit) {
    Section("What's inside", "Largest folders and files · bounded scan") {
        if (disks.isEmpty()) {
            Notice("Folder contents are unavailable because the server reported no volumes.")
            return@Section
        }
        val mounts = disks.map(::diskMountLabel)
        var selection by rememberSaveable { mutableIntStateOf(-1) }
        val reported = requestedPath ?: usage?.path
        val active = mounts.indexOfFirst { mount -> reported != null && isInsideVolume(reported, mount) }
            .takeIf { it >= 0 } ?: selection.coerceAtLeast(0)
        if (mounts.size <= 3) {
            CossSegments(mounts.map { it.trimEnd('/', '\\').ifEmpty { it } }, active,
                { index -> selection = index; onSelectVolume(mounts[index]) }, Modifier.fillMaxWidth())
        } else {
            mounts.forEachIndexed { index, mount ->
                DirectoryRow(if (index == active) "$mount · selected" else mount, Modifier.testTag("disk-mount-$index")) {
                    selection = index; onSelectVolume(mount)
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Signal)
        error?.let {
            Notice(it, true)
            CossTextButton(onClick = onRescan) { Text("Retry folder scan") }
        }
        if (usage == null) {
            if (error == null && !loading) Notice(if (readingsStale)
                "Folder sizes are not available while the reading is stale or disconnected. Nothing is estimated."
            else "Choose a volume to measure its folder sizes. Nothing is estimated.")
            return@Section
        }
        val path = usage.path
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(usage.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(path, color = Muted, style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (parentFolder(path) != null) CossTextButton(onClick = onUp) {
                Icon(Icons.Outlined.ArrowUpward, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Up")
            }
        }
        if (!usage.readable) {
            Notice("Access denied — the server could not read this folder. No size is implied.", true)
            return@Section
        }
        MetricRow("Measured total", diskUsageSizeLabel(usage.totalBytes, usage.complete))
        val flags = buildList {
            usage.scannedEntries?.let { add("$it entries read") }
            if (usage.denied > 0) add("${usage.denied} access denied")
            if (usage.truncated) add("entry or time limit reached")
            if (usage.depthLimited) add("depth limited")
            usage.childrenTruncated?.takeIf { it > 0 }?.let { add("$it smaller entries hidden") }
        }
        Text(flags.joinToString(" · ").ifBlank { "Scan limits not reported" },
            style = MaterialTheme.typography.bodySmall, color = Muted)
        if (!usage.complete) Text("Sizes marked ≥ are lower bounds; the scan stopped before measuring everything.",
            style = MaterialTheme.typography.bodySmall, color = Warning)
        var allEntries by rememberSaveable { mutableStateOf(false) }
        val shownEntries = if (allEntries) usage.children else usage.children.take(12)
        shownEntries.forEach { entry -> DiskEntryRow(entry, usage.totalBytes, onDrill) }
        if (usage.children.isEmpty()) Text("No entries were readable in this folder.", color = Muted,
            style = MaterialTheme.typography.bodySmall)
        if (usage.children.size > 12) CossTextButton(onClick = { allEntries = !allEntries }) {
            Text(if (allEntries) "Show largest 12" else "Show all ${usage.children.size} entries")
        }
        CossTextButton(onClick = onRescan) { Text("Rescan this folder") }
    }
}

@Composable private fun DiskEntryRow(entry: DiskUsageEntry, totalBytes: Long?, onDrill: (String) -> Unit) {
    val clickable = entry.kind == DiskEntryKind.Directory
    val rowModifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
    val content: @Composable ColumnScope.() -> Unit = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (entry.kind == DiskEntryKind.Directory) Icons.Outlined.Folder else Icons.AutoMirrored.Outlined.InsertDriveFile,
                null, Modifier.size(18.dp), tint = Muted)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(entryDetail(entry), color = Muted, style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp))
            }
            Text(diskUsageSizeLabel(entry.sizeBytes, entry.complete), style = MaterialTheme.typography.bodyMedium)
        }
        diskShare(entry.sizeBytes, totalBytes)?.takeIf { it > 0 }?.let { share ->
            LinearProgressIndicator(progress = { share.toFloat() }, modifier = Modifier.fillMaxWidth().height(3.dp),
                color = Accent, trackColor = Rule, drawStopIndicator = {})
        }
    }
    if (clickable) {
        Column(rowModifier.motionClickable { onDrill(entry.path) }.testTag("disk-entry-${entry.name}"),
            verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    } else {
        Column(rowModifier.testTag("disk-entry-${entry.name}"), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

private fun entryDetail(entry: DiskUsageEntry): String = buildList {
    add(if (entry.kind == DiskEntryKind.Directory) "Folder" else if (entry.kind == DiskEntryKind.File) "File" else "Entry")
    if (entry.linked) add("link or junction, not followed")
    if (entry.denied > 0) add("access denied for part of this folder")
    if (entry.sizeBytes == null) add("size not measured")
}.joinToString(" · ")

@Composable private fun ProcessDirectoriesCard(report: ProcessDirectories?, loading: Boolean, error: String?,
    readingsStale: Boolean, onRescan: () -> Unit) {
    Section("Process working directories", "Reported by psutil · unknown is never guessed") {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Signal)
        error?.let {
            Notice(it, true)
            CossTextButton(onClick = onRescan) { Text("Retry") }
        }
        if (report == null) {
            if (error == null && !loading) Notice(if (readingsStale)
                "Working directories are not available while the reading is stale or disconnected."
            else "Working directories have not been loaded from the server.")
            return@Section
        }
        when (report.status) {
            DiskScanStatus.Ok -> Text("Every attempted process reported its working directory.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
            DiskScanStatus.Partial -> Text("Some working directories need elevated access or were not reported. They stay unknown.",
                style = MaterialTheme.typography.bodySmall, color = Warning)
            DiskScanStatus.Unavailable -> Notice("Process working directories are unavailable on this server.", true)
        }
        Text(processDirectorySummary(report), style = MaterialTheme.typography.bodySmall, color = Muted)
        var expanded by rememberSaveable { mutableStateOf(false) }
        val shown = if (expanded) report.items else report.items.take(8)
        shown.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(color = Rule)
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(row.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("PID ${row.pid}", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                Text(diskCwdText(row), style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFont, fontSize = 11.sp),
                    color = if (row.cwd == null) Muted else Signal, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (row.user.isNotBlank()) Text(row.user, color = Muted,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (report.items.isEmpty()) Text("No running processes were reported.", color = Muted,
            style = MaterialTheme.typography.bodySmall)
        if (report.items.size > 8) CossTextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Show fewer processes" else "Show all ${report.items.size} processes")
        }
        if (report.truncated) Text("The list is capped; more processes exist on the server.",
            style = MaterialTheme.typography.bodySmall, color = Muted)
        if (readingsStale) Text("This list was measured by the server when it was last reachable.",
            style = MaterialTheme.typography.bodySmall, color = Warning)
    }
}

/** True when [path] is the volume root or below it; Windows paths compare case-insensitively. */
internal fun isInsideVolume(path: String, mount: String): Boolean {
    val separator = if (mount.contains('\\')) '\\' else '/'
    fun normalize(value: String): String = value.replace(if (separator == '\\') '/' else '\\', separator)
        .trimEnd(separator).lowercase(Locale.US)
    val target = normalize(path)
    val base = normalize(mount)
    if (base.isEmpty()) return target.startsWith(separator.toString())
    return target == base || target.startsWith("$base$separator")
}

internal data class CapacitySummary(val used: Long?, val free: Long?, val total: Long?, val percent: Double?,
                                    val volumes: Int, val partialVolumes: Int) {
    val complete get() = partialVolumes == 0 && volumes > 0 && total != null
}

internal fun capacitySummary(disks: List<DiskRow>): CapacitySummary {
    val totals = disks.mapNotNull { it.totalBytes?.takeIf { value -> value >= 0 } }
    val used = disks.mapNotNull { it.usedBytes?.takeIf { value -> value >= 0 } }
    val free = disks.mapNotNull { it.freeBytes?.takeIf { value -> value >= 0 } }
    val total = totals.takeIf { it.isNotEmpty() }?.sum()
    val usedSum = used.takeIf { it.isNotEmpty() }?.sum()
    val freeSum = free.takeIf { it.isNotEmpty() }?.sum()
    val paired = disks.filter { it.totalBytes != null && it.usedBytes != null }
    val pairedTotal = paired.sumOf { it.totalBytes ?: 0L }
    val pairedUsed = paired.sumOf { it.usedBytes ?: 0L }
    val percent = if (pairedTotal > 0) pairedUsed.toDouble() / pairedTotal * 100 else null
    val partial = disks.count { it.totalBytes == null || it.usedBytes == null }
    return CapacitySummary(usedSum, freeSum, total, percent, disks.size, partial)
}
