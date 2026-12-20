package io.github.mans230.rdpmonitor.feature.activity

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import java.util.Locale

/** The server sends at most 60 executable groups in a sample. */
private const val SERVER_APP_LIMIT = 60

internal fun matchingApps(rows: List<AppGroup>, query: String): List<AppGroup> {
    val term = query.trim()
    return if (term.isEmpty()) rows else rows.filter { it.name.contains(term, ignoreCase = true) }
}

/** Unknown readings sort last so a missing value never outranks a measured one. */
internal fun sortedApps(rows: List<AppGroup>, byMemory: Boolean): List<AppGroup> = if (byMemory)
    rows.sortedWith(compareByDescending<AppGroup> { it.memoryBytes ?: -1L }.thenByDescending { it.cpu ?: -1.0 })
else rows.sortedWith(compareByDescending<AppGroup> { it.cpu ?: -1.0 }.thenByDescending { it.memoryBytes ?: -1L })

internal fun appCpuText(cpu: Double?): String = when {
    cpu == null || !cpu.isFinite() || cpu < 0 -> "—"
    cpu == 0.0 -> "0.0%"
    cpu < 10 -> String.format(Locale.US, "%.2f%%", cpu)
    else -> String.format(Locale.US, "%.1f%%", cpu)
}

internal fun diskRate(value: Double?): String {
    if (value == null || !value.isFinite() || value < 0) return "—"
    return when {
        value < 1024 -> String.format(Locale.US, "%.0f B/s", value)
        value < 1024.0 * 1024 -> String.format(Locale.US, "%.1f KiB/s", value / 1024)
        value < 1024.0 * 1024 * 1024 -> String.format(Locale.US, "%.1f MiB/s", value / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.2f GiB/s", value / (1024.0 * 1024 * 1024))
    }
}

internal fun processCountText(count: Int?): String = when {
    count == null -> "Process count not reported"
    count == 1 -> "1 process"
    else -> "$count processes"
}

/**
 * Read-only view of /api/stats "apps": executable groups with the server's CPU, memory, process count and disk rates.
 * It never builds an app catalog from the bounded process list; per-process rows stay in the sibling Processes tab.
 */
@Composable
internal fun RunningApps(snapshot: Snapshot, modifier: Modifier = Modifier,
    loadHistory: (suspend (String) -> DataResult<List<AppHistoryPoint>>)? = null,
    loadIcon: (suspend (String) -> String?)? = null, focus: SearchHit? = null,
    onEnd: ((List<ProcessRow>) -> Unit)? = null) {
    val apps = snapshot.apps
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var focusedApp by remember { mutableStateOf<SearchHit?>(null) }
    LaunchedEffect(focus?.app) {
        focus?.app?.takeIf { it.isNotBlank() }?.let { selected = it; focusedApp = focus }
    }
    selected?.let { name ->
        val row = apps?.firstOrNull { it.name == name } ?: focusedApp?.takeIf { it.app == name }?.let {
            AppGroup(name, it.cpu, it.memoryBytes, null, null, null)
        }
        val targets = appEndTargets(snapshot, name)
        AppReadingDialog(name, row, snapshot.ramTotal, snapshot.capturedAt, loadHistory,
            targets, onEnd) { selected = null }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when {
            apps == null -> MissingAppGroups()
            apps.isEmpty() -> EmptyAppGroups()
            else -> AppGroupsBody(snapshot, apps, loadIcon) { selected = it }
        }
    }
}

@Composable private fun MissingAppGroups() {
    EmptyState("No app groups in this sample",
        "This server did not include application groups in its monitoring sample. Individual readings are in Processes when reported.")
}

@Composable private fun EmptyAppGroups() {
    EmptyState("No app groups reported",
        "The server reported no application groups for this sample. Process readings, if returned, are listed in Processes.")
}

@Composable private fun AppGroupsBody(snapshot: Snapshot, apps: List<AppGroup>, loadIcon: (suspend (String) -> String?)?, open: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var byMemory by rememberSaveable { mutableStateOf(false) }
    val rows = remember(apps, query, byMemory) { sortedApps(matchingApps(apps, query), byMemory) }
    val counted = apps.mapNotNull { it.processCount }
    val listedProcesses = counted.takeIf { it.size == apps.size }?.sum()
    val truncated = apps.size >= SERVER_APP_LIMIT ||
        (listedProcesses != null && snapshot.processCount?.let { listedProcesses < it } == true)
    CossFrame("Running apps", "Grouped by executable", footer = {
        Text("${rows.size} of ${apps.size} groups", color = Muted, style = MaterialTheme.typography.bodySmall)
        if (truncated) Text("The server sends at most $SERVER_APP_LIMIT groups. Processes outside this list are in the Processes tab.",
            color = Muted, style = MaterialTheme.typography.bodySmall)
    }) {
        CossPanel {
            CossField("Filter applications", query, { query = it }, placeholder = "Executable name")
            CossSegments(listOf("CPU", "Memory"), if (byMemory) 1 else 0, { byMemory = it == 1 }, Modifier.fillMaxWidth())
        }
        CossPanel(inset = 16.dp) {
            if (rows.isEmpty()) {
                Text("No applications match this filter.", color = Muted)
                CossTextButton(onClick = { query = "" }) { Text("Clear filter") }
            } else {
                Column(Modifier.fillMaxWidth().testTag("running-apps-list")) {
                    rows.forEachIndexed { index, row ->
                        if (index > 0) HorizontalDivider(color = Rule)
                        key(row.name) { AppGroupRow(row, loadIcon) { open(row.name) } }
                    }
                }
            }
        }
    }
    Text("CPU is a share of host capacity. Memory is the combined working set. Read and write measure disk activity.",
        color = Muted, style = MaterialTheme.typography.bodySmall)
}

@Composable private fun AppGroupRow(row: AppGroup, loadIcon: (suspend (String) -> String?)?, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().motionClickable(onClick = open).heightIn(min = 48.dp).padding(vertical = 10.dp).testTag("running-app-${row.name}"),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ApplicationIcon(row.name, loadIcon)
        Column(Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(row.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium)
                Text(appCpuText(row.cpu), Modifier.widthIn(min = 64.dp), textAlign = TextAlign.End,
                    style = ReadingStyle.merge(MaterialTheme.typography.bodySmall))
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(processCountText(row.processCount), Modifier.weight(1f), color = Muted,
                    style = MaterialTheme.typography.bodySmall)
                Text(bytes(row.memoryBytes), textAlign = TextAlign.End, color = Muted,
                    style = ReadingStyle.merge(MaterialTheme.typography.bodySmall))
            }
            Text("Read ${diskRate(row.readBps)} · Write ${diskRate(row.writeBps)}", color = Muted,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable private fun ApplicationIcon(name: String, loadIcon: (suspend (String) -> String?)?) {
    val bitmap by produceState<ImageBitmap?>(null, name) {
        val encoded = loadIcon?.invoke(name) ?: return@produceState
        value = withContext(Dispatchers.Default) { decodeIcon(encoded) }
    }
    Surface(shape = RoundedCornerShape(LiquidRadius.Icon), color = Tray) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
            val icon = bitmap
            if (icon == null) Text(name.take(1).uppercase(Locale.ROOT), style = MaterialTheme.typography.labelLarge)
            else Image(icon, contentDescription = null, modifier = Modifier.size(24.dp))
        }
    }
}

private fun decodeIcon(encoded: String): ImageBitmap? {
    val raw = runCatching { java.util.Base64.getDecoder().decode(encoded) }.getOrNull() ?: return null
    if (raw.size !in 24..16_384 || !raw.copyOfRange(0, 8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
    if (bounds.outWidth !in 1..64 || bounds.outHeight !in 1..64) return null
    return BitmapFactory.decodeByteArray(raw, 0, raw.size)?.asImageBitmap()
}

internal fun appEndTargets(snapshot: Snapshot, name: String): List<ProcessRow> {
    if (snapshot.stale) return emptyList()
    val group = snapshot.apps?.singleOrNull { it.name == name } ?: return emptyList()
    val ids = group.pids ?: snapshot.processes.filter { it.name.equals(name, true) }.map { it.pid }
    if (ids.size !in 1..50 || ids.size != group.processCount || ids.any { it <= 4 } ||
        ids.distinct().size != ids.size) return emptyList()
    return ids.map { id ->
        val process = snapshot.processes.firstOrNull { it.pid == id }
        if (process != null && !process.name.equals(name, true)) return emptyList()
        process ?: ProcessRow(id, name, null, null)
    }
}

@Composable private fun AppReadingDialog(name: String, app: AppGroup?, hostMemory: Long?, capturedAt: Long,
    loadHistory: (suspend (String) -> DataResult<List<AppHistoryPoint>>)?, targets: List<ProcessRow>,
    onEnd: ((List<ProcessRow>) -> Unit)?, close: () -> Unit) {
    CossDialog(
        onDismissRequest = close,
        title = { Text(name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (app == null) Text("This application group is absent from the current sample.")
                else {
                    MetricRow("Host CPU share", appCpuText(app.cpu))
                    MetricRow("Working set", bytes(app.memoryBytes))
                    val memoryShare = hostMemory?.takeIf { it > 0 }?.let { total -> app.memoryBytes?.let { 100.0 * it / total } }
                    MetricRow("Working set / installed RAM", appCpuText(memoryShare))
                    Text("Windows can count shared pages in more than one process's working set.",
                        color = Muted, style = MaterialTheme.typography.bodySmall)
                    Text(processCountText(app.processCount))
                    if (onEnd != null && targets.isEmpty()) Text("No complete set of eligible process IDs. Check Processes.", color = Muted)
                    MetricRow("Disk read", diskRate(app.readBps))
                    MetricRow("Disk write", diskRate(app.writeBps))
                }
                if (loadHistory != null) {
                    HorizontalDivider(color = Rule)
                    ApplicationHistory(name, capturedAt, loadHistory)
                }
            }
        },
        confirmButton = { CossTextButton(onClick = close, modifier = Modifier.fillMaxWidth()) { Text("Done") } },
        dismissButton = if (onEnd == null) null else ({
            CossOutlinedButton(onClick = { close(); onEnd(targets) }, enabled = targets.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()) { Text("End task") }
        })
    )
}

@Composable private fun ApplicationHistory(name: String, capturedAt: Long,
    loadHistory: suspend (String) -> DataResult<List<AppHistoryPoint>>) {
    var byMemory by rememberSaveable(name) { mutableStateOf(false) }
    var attempt by remember(name) { mutableIntStateOf(0) }
    var result by remember(name) { mutableStateOf<DataResult<List<AppHistoryPoint>>?>(null) }
    LaunchedEffect(name, attempt) {
        result = null
        result = loadHistory(name)
    }
    Text("Last 24 hours", style = MaterialTheme.typography.titleMedium)
    when (val current = result) {
        null -> LoadingSkeleton()
        DataResult.PairingUnavailable -> Text("This server version does not provide application history.", color = Muted)
        DataResult.SignInRequired -> Text("Reconnect to this server to load application history.", color = Muted)
        is DataResult.Failed -> {
            Text(current.message, color = Muted)
            CossTextButton(onClick = { attempt++ }) { Text("Retry history") }
        }
        is DataResult.Ready -> {
            val readings = remember(current.value, capturedAt, byMemory) {
                val points = mutableListOf<ResourcePoint>()
                current.value.forEach { point ->
                    val age = (capturedAt - point.capturedAt) / 1000
                    if (age !in 0L..86_400L) return@forEach
                    val previous = points.lastOrNull()
                    if (previous != null && previous.secondsAgo - age > 90) {
                        points += ResourcePoint(age.toInt() + 1, null, null)
                    }
                    points += ResourcePoint(age.toInt(), if (byMemory) point.memoryBytes?.toDouble() else point.cpu, null)
                }
                points
            }
            if (readings.isEmpty()) Text("No readings for this application in the last 24 hours.", color = Muted)
            else {
                CossSegments(listOf("CPU", "Memory"), if (byMemory) 1 else 0, { byMemory = it == 1 }, Modifier.fillMaxWidth())
                val peak = readings.mapNotNull { it.cpu }.maxOrNull()
                if (peak == null) Text("This reading is unavailable for the selected period.", color = Muted)
                else if (byMemory) {
                    MetricRow("Peak working set", bytes(peak.toLong()))
                    ResourceChart(readings, cpuOnly = true, seriesName = "Application memory", day = true,
                        maxReading = peak.coerceAtLeast(1_048_576.0), label = { bytes(it.toLong()) }, wideScale = true)
                } else {
                    MetricRow("Peak host CPU share", appCpuText(peak))
                    ResourceChart(readings, cpuOnly = true, seriesName = "Application CPU", day = true)
                }
                Text("One-minute Windows samples. Missing readings remain gaps.", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            CossTextButton(onClick = { attempt++ }) { Text("Refresh history") }
        }
    }
}
