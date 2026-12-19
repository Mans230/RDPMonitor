package io.github.mans230.rdpmonitor

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mans230.rdpmonitor.ui.components.Notice
import io.github.mans230.rdpmonitor.ui.components.PageTitle
import io.github.mans230.rdpmonitor.ui.theme.Ground
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.*

internal fun monitorDelay(failures: Int, saver: Boolean) =
    pollSeconds(failures).coerceAtLeast(if (saver) 60 else 0)

@Composable
internal fun GoogleOperations(
    api: MonitorApi, token: String, saver: Boolean, changeSaver: (Boolean) -> Unit,
    dashboard: (String) -> Unit, expired: () -> Unit, logout: () -> Unit, back: () -> Unit
) {
    var page by remember(token) { mutableStateOf("workspace") }
    var selected by remember(token) { mutableStateOf<String?>(null) }
    var planner by remember(token) { mutableStateOf<GoogleHealth?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var report by remember { mutableStateOf<GoogleHealth?>(null) }
    var latency by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val home: () -> Unit = { page = "workspace"; selected = null; planner = null }
    BackHandler { if (page == "workspace") back() else home() }
    val vm = selected
    // Keep the snapshot that opened the editor. Leaving the polling composition cancels
    // in-flight reads, so a failed refresh cannot unmount the editor or interrupt a save.
    planner?.let { snapshot ->
        GooglePlannerScreen(api, token, snapshot, expired, home)
        return
    }
    when {
        page == "team" -> { GoogleTeamScreen(api, token, expired, home); return }
        page == "settings" && vm != null -> { GooglePolicyScreen(api, token, vm, expired, home); return }
        page == "health" -> {
            GoogleHealthScreen(initialVm = vm, load = { api.health(token) }, acknowledge = { api.acknowledge(token, it) },
                expired = expired, back = home, logout = logout, saver = saver,
                push = { GooglePushControl(api, token, it) }, team = { page = "team" },
                manage = { selected = it; page = "settings" },
                snooze = { id, seconds ->
                    api.extension(token, "snooze", buildJsonObject { put("id", id); put("seconds", seconds) })
                })
            return
        }
        page in setOf("history", "inventory", "watchdog") && vm != null -> {
            GoogleMachineTools(api, token, vm, page, saver, expired, home)
            return
        }
    }
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { report = null; latency = null }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val savingData by rememberUpdatedState(saver)
    LaunchedEffect(lifecycle, token, refresh) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var failures = 0
            while (isActive) {
                try {
                    val started = SystemClock.elapsedRealtime()
                    val data = api.health(token)
                    latency = SystemClock.elapsedRealtime() - started
                    report = data
                    error = null
                    failures = 0
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    report = null
                    latency = null
                    val status = (e as? Rejected)?.status
                    if (status == 401 || status == 403) { expired(); break }
                    error = if (status == 404 || status == 405) "Update the Windows monitor to use this workspace."
                        else "Cannot refresh live readings. VM status is unknown."
                    if (status == 404 || status == 405) break
                    failures++
                }
                // A switch change must not itself trigger another network request.
                val normal = pollSeconds(failures)
                delay(normal * 1000L)
                if (savingData) delay((monitorDelay(failures, true) - normal) * 1000L)
            }
        }
    }
    val data = report
    when {
        data == null -> Surface(Modifier.fillMaxSize(), color = Ground) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                TextButton(onClick = back) { Text("My VMs") }
                PageTitle("Workspace", error ?: "Checking your VMs…")
                if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                    OutlinedButton(onClick = { error = null; refresh++ }) { Text("Retry now") }
                    GoogleOfflineSummary(token)
                    GoogleConnectionSettings(null, saver, changeSaver)
                    GooglePrivacySettings(token)
                }
            }
        }
        page == "notifications" -> GoogleNotificationCenter(data, token, vm, home)
        else -> GoogleWorkspace(health = data, token = token, latencyMs = latency,
            go = { action, target ->
                if (action == "dashboard" && target != null) {
                    dashboard(target)
                } else {
                    if (action == "planner") planner = data
                    if (action != "notifications") {
                        report = null
                        latency = null
                    }
                    selected = target
                    page = action
                }
            }, back = back, refresh = { refresh++ }, options = {
                GoogleConnectionSettings(latency, saver, changeSaver)
                GooglePrivacySettings(token)
            })
    }
}

private fun JsonObject.toolTimestamp(field: String) =
    (get(field) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in 1..253402300799L }

// Use the relay's clock for both cutoffs. The phone's clock can be skewed.
internal fun toolLifetime(page: String, now: Long?, seen: Long?, observed: Long?): Long {
    val limit = when (page) {
        "watchdog" -> 90L
        "inventory" -> 900L
        else -> return 0L
    }
    if (now == null || seen == null || observed == null || seen !in 1..now || observed !in 1..now) return 0L
    return minOf(46L - (now - seen), limit + 1 - (now - observed)).coerceAtLeast(0L)
}

private fun toolTime(seconds: Long) = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    .format(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))

@Composable
internal fun GoogleMachineTools(
    api: MonitorApi, token: String, vm: String, page: String, saver: Boolean,
    expired: () -> Unit, back: () -> Unit, serverName: String? = null
) {
    var at by rememberSaveable(vm, page) { mutableStateOf<Long?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var response by remember(vm, page) { mutableStateOf<JsonObject?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(token, vm, page, at, refresh, lifecycle, saver) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            response = null
            failure = null
            try {
                while (isActive) {
                    val requested = at
                    val body = buildJsonObject { put("vm", vm); requested?.let { put("at", it) } }
                    val result = api.extension(token, "tools", body)
                    require(result["vm"]?.jsonPrimitive?.content == vm)
                    response = result
                    failure = null
                    if (requested != null) break
                    delay(if (saver) 60_000L else 20_000L)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                response = null
                failure = when ((e as? Rejected)?.status) {
                    401, 403 -> { expired(); null }
                    404, 405 -> "The bridge did not return this tool. Check that the bridge supports /google/tools."
                    else -> "Could not load these readings."
                }
            }
        }
    }
    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 780.dp).fillMaxSize().padding(horizontal = 18.dp)) {
                Row(Modifier.fillMaxWidth()) {
                    TextButton(onClick = back) { Text("Back") }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { refresh++; failure = null }) { Text("Refresh") }
                }
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val data = response
                    PageTitle(when (page) {
                        "history" -> "History & sessions"
                        "inventory" -> "Windows inventory"
                        else -> "Application watchdog"
                    }, serverName ?: (data?.get("name") as? JsonPrimitive)?.contentOrNull ?: "Connecting…")
                    if (data == null) {
                        val problem = failure
                        if (problem == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else Notice(problem, warning = true)
                    } else {
                        val section = data[page] as? JsonObject
                        val now = data.toolTimestamp("now")
                        val seen = data.toolTimestamp("last_seen")
                        if (now == null || seen == null || now - seen !in 0L..45L) {
                            Notice("No fresh contact. Showing recorded information only.", warning = true)
                        }
                        val observed = section?.toolTimestamp("at")
                        val lifetime = toolLifetime(page, now, seen, observed)
                        val current by key(page, now, seen, observed) {
                            produceState(lifetime > 0) {
                                if (lifetime > 0) {
                                    delay(lifetime * 1000L)
                                    value = false
                                }
                            }
                        }
                        if (page != "history" && observed != null) {
                            Text("Last observation · " + toolTime(observed), style = MaterialTheme.typography.bodySmall)
                        }
                        when (page) {
                            "history" -> GoogleHistoryExplorer(section) { value ->
                                if (value != at) { response = null; at = value }
                            }
                            "watchdog" -> GoogleWatchdog(section, current)
                            "inventory" -> GoogleInventory(section, current)
                        }
                    }
                }
            }
        }
    }
}
