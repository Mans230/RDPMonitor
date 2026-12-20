package io.github.mans230.rdpmonitor.feature.more

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.*
import io.github.mans230.rdpmonitor.core.model.Incident
import io.github.mans230.rdpmonitor.core.model.SearchHit
import io.github.mans230.rdpmonitor.data.*
import io.github.mans230.rdpmonitor.feature.bandwidth.BandwidthScreen
import io.github.mans230.rdpmonitor.feature.activity.ActivityScreen
import io.github.mans230.rdpmonitor.feature.disk.*
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.serialization.json.*

/** The documents the bandwidth page owns; the single shell refresh reloads exactly these. */
fun bandwidthDocumentPaths(administration: Boolean) = if (administration) listOf("/api/bandwidth/usage", "/api/bandwidth/connections") else listOf("/api/bandwidth/usage")

/** The documents the activity page owns; recorded events need administration approval. */
fun activityDocumentPaths(administration: Boolean) = if (administration) listOf("/api/audit", "/api/usage") else emptyList()

/** The Disk page owns its folder scan path; the shell refresh reloads the working-directory list. */
fun diskDocumentPaths() = listOf("/api/disk/processes")

/**
 * Disk state combines the live sample (volumes and measured I/O), an on-demand bounded folder
 * scan and the bounded working-directory report. Every missing document stays missing.
 */
@Composable fun LiveDisk(state: AppState, model: RdpViewModel) {
    val snapshot = state.snapshot ?: return
    val disks = snapshot.disks
    val mounts = disks.map { it.mount ?: it.device ?: it.name }
    var path by rememberSaveable(state.selected?.id, state.demo) { mutableStateOf<String?>(null) }
    val defaultPath = disks.maxByOrNull { it.usedPercent ?: -1.0 }?.let { it.mount ?: it.device ?: it.name }
    LaunchedEffect(mounts) {
        val current = path
        if (current == null || mounts.none { isInsideVolume(current, it) }) path = defaultPath ?: mounts.firstOrNull()
    }
    val usagePath = path?.let { "/api/disk/usage?path=" + java.net.URLEncoder.encode(it, "UTF-8") }
    val processesPath = "/api/disk/processes"
    LaunchedEffect(state.selected?.id, state.demo, usagePath, snapshot.diskPolicy != null) {
        if (!state.demo && snapshot.diskPolicy != null) model.loadDocuments(listOfNotNull(usagePath, processesPath))
    }
    val usageResult = when {
        state.demo -> path?.let { DemoDocuments.diskUsage(it) }
        else -> usagePath?.let { state.documents[it] }
    }?.let { runCatching { SnapshotDecoder.diskUsage(it) } }
    val processesResult = (if (state.demo) DemoDocuments.at(processesPath) else state.documents[processesPath])
        ?.let { runCatching { SnapshotDecoder.diskProcesses(it) } }
    val usageError = (if (state.demo) null else usagePath?.let { state.documentErrors[it] })
        ?: usageResult?.exceptionOrNull()?.let { it.message ?: "The folder report is invalid." }
    val processesError = (if (state.demo) null else state.documentErrors[processesPath])
        ?: processesResult?.exceptionOrNull()?.let { it.message ?: "The process report is invalid." }
    val rescan = {
        if (!state.demo) model.loadDocuments(listOfNotNull(usagePath, processesPath))
        Unit
    }
    val shown = usageResult?.getOrNull()
    DiskScreen(snapshot, shown, path, !state.demo && state.documentLoading, usageError,
        processesResult?.getOrNull(), !state.demo && state.documentLoading, processesError,
        state.demo, state.readingsStale || state.snapshotFromCache || !state.connected,
        onSelectVolume = { path = it }, onDrill = { path = it },
        onUp = { path?.let(::parentFolder)?.let { path = it } },
        onRescan = rescan)
}

@Composable fun LiveBandwidth(state: AppState, model: RdpViewModel, openBrowser: (String) -> Unit, onFiles: (() -> Unit)? = null) {
    val paths = bandwidthDocumentPaths(state.administration)
    LaunchedEffect(state.selected?.id, state.demo) { model.loadDocuments(paths) }
    if (state.documentLoading) LoadingStrip(Modifier.padding(vertical = 2.dp))
    val result = state.documents["/api/bandwidth/usage"]
    val traffic = result?.let { runCatching { SnapshotDecoder.traffic(it) } }
    state.documentErrors["/api/bandwidth/usage"]?.let { Notice(it, true) }
    traffic?.exceptionOrNull()?.let { Notice(it.message ?: "Invalid accounting data.", true) }
    BandwidthScreen(traffic?.getOrNull(), state.snapshot, onFiles, readingsStale = state.readingsStale, demo = state.demo,
        connected = state.connected, receivedAt = state.readingsAt, live = state.networkLive, health = state.networkHealth)
    (result as? JsonObject)?.let { data ->
        Section("Accounting quality") {
            listOf("collected_at", "timezone", "recorded_start", "measurement", "history_error").forEach { key ->
                data[key]?.let { Text(key.replace('_', ' '), color = Muted); NativeDocument(it, openBrowser) }
            }
        }
    }
    state.documentErrors["/api/bandwidth/connections"]?.let { Notice(it, true) }
    state.documents["/api/bandwidth/connections"]?.let { Section("Connections and adapters") { NativeDocument(it, openBrowser) } }
}

@Composable fun LiveActivity(state: AppState, model: RdpViewModel, processesOnly: Boolean = false,
    focus: SearchHit? = null, onFocusConsumed: () -> Unit = {}) {
    val paths = activityDocumentPaths(state.administration)
    val eventsHeader: @Composable () -> Unit = {
        LaunchedEffect(state.selected?.id, paths) { if (paths.isNotEmpty()) model.loadDocuments(paths) }
        if (paths.isEmpty() && !state.demo) Text("Request administration to see recorded events.", color = Muted)
        else if (state.documentLoading) LoadingStrip(Modifier.padding(vertical = 2.dp))
        state.documentErrors["/api/audit"]?.let { Notice(it, true) }
    }
    val items = ((state.documents["/api/audit"] as? JsonObject)?.get("items") as? JsonArray).orEmpty()
    val events = items.mapNotNull { it as? JsonObject }.asReversed().map { latest ->
        val name = latest["action"]?.jsonPrimitive?.content ?: "Event"
        val detail = latest["detail"]?.jsonPrimitive?.content.orEmpty()
        val at = latest["t"]?.jsonPrimitive?.doubleOrNull
        val actor = latest["actor"]?.jsonPrimitive?.contentOrNull
        Incident(name.replace('_', ' '), listOfNotNull(actor?.let { "Actor: $it" }, detail.takeIf { it.isNotBlank() }).joinToString(" · "),
            at?.let { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date((it * 1000).toLong())) + " · device time" } ?: "Time unavailable",
            detail.contains("failed", true) || detail.contains("blocked", true))
    }
    val canEnd = state.administration && state.connected && !state.actionBusy && !state.readingsStale &&
        !state.snapshotFromCache && !state.demo && state.snapshot?.stale == false
    state.snapshot?.let { ActivityScreen(it, events, if (canEnd) { process ->
        val tool = Tool("Stop ${process.name}", "Terminate process ${process.pid} on ${state.selected?.name}. Unsaved data may be lost.", "kill")
        model.review(tool, buildJsonObject { put("action", "kill"); put("pids", JsonArray(listOf(JsonPrimitive(process.pid)))) })
    } else null, processesOnly = processesOnly, onStopMany = if (canEnd) { processes ->
        val targets = processes.joinToString { "${it.name} (${it.pid})" }
        val tool = Tool("End selected processes", "End $targets on ${state.selected?.name}? Unsaved work may be lost. Server protection rules still apply.", "kill")
        model.review(tool, buildJsonObject { put("action", "kill"); put("pids", JsonArray(processes.map { JsonPrimitive(it.pid) })) })
    } else null, eventsHeader = eventsHeader, loadAppHistory = model::applicationHistory,
        loadAppIcon = model::applicationIcon, demo = state.demo, focus = focus, onFocusConsumed = onFocusConsumed) }
    if (!processesOnly) state.documents["/api/usage"]?.let { usage ->
        var more by remember { mutableStateOf(false) }
        Section("Activity summary") {
            MetricRow("Events in returned history", usage.obj().count("events")?.toString() ?: "Unavailable")
            CossTextButton(onClick = { more = !more }) { Text(if (more) "Fewer options" else "More options") }
            if (more) ContextualDocument(Feature.Maintenance, "/api/usage", usage, {}, null)
        }
    }
}
