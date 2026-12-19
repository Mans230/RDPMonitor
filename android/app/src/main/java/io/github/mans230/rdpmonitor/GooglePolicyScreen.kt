package io.github.mans230.rdpmonitor

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

private fun stamp(seconds: Long): String = Instant.ofEpochSecond(seconds)
    .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d, uuuu HH:mm:ss z"))

private fun PolicyWindow.range() = "${stamp(start)} – ${stamp(end)}"

@Composable
internal fun GooglePolicyScreen(
    api: MonitorApi, token: String, vm: String, expired: () -> Unit, back: () -> Unit
) {
    // Drop private settings on stop. Re-entry reads the latest version and
    // cannot replay a pending save or restore.
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (state.isAtLeast(Lifecycle.State.STARTED)) key(token, vm) {
        GooglePolicyEditor(vm, { body -> api.extension(token, "policy", body) }, expired, back)
    }
}

private enum class PolicyPage { Organize, Rules, Maintenance, Versions }

@Composable
internal fun GooglePolicyEditor(
    vm: String, request: suspend (JsonObject) -> JsonObject, expired: () -> Unit, back: () -> Unit
) {
    var report by remember { mutableStateOf<PolicyReport?>(null) }
    var draft by remember { mutableStateOf<VmPolicy?>(null) }
    var page by remember { mutableStateOf(PolicyPage.Organize) }
    var pending by remember { mutableStateOf<JsonObject?>(policyRequest(vm)) }
    var error by remember { mutableStateOf<String?>(null) }
    var success by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<PolicyVersion?>(null) }
    var discard by remember { mutableStateOf<String?>(null) }
    var received by remember { mutableLongStateOf(0L) }
    val current = report?.versions?.first()
    val editing = draft
    val dirty = current?.policy != editing
    val sending = pending
    fun leave() {
        if (dirty) discard = "Leave" else back()
    }
    BackHandler { if (sending == null) leave() }

    if (sending != null) {
        LaunchedEffect(sending) {
            error = null
            success = null
            try {
                val data = decodePolicy(vm, request(sending))
                report = data
                received = SystemClock.elapsedRealtime()
                draft = data.versions.first().policy
                if ("base" in sending) success = "Saved version ${data.versions.first().version}."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when ((e as? Rejected)?.status) {
                    401, 403 -> { expired(); null }
                    404, 405 -> "Settings are unavailable. Check VM ownership and host support."
                    409 -> "Another device saved changes. Reload before editing again."
                    400 -> "Check names, tags and maintenance times, then try again."
                    else -> if ("base" in sending) "Save unconfirmed. Reload to check the latest version."
                        else "Could not load VM settings."
                }
            } finally {
                pending = null
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize().imePadding().padding(horizontal = 18.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = ::leave, enabled = sending == null) { Text("Back") }
                    Spacer(Modifier.weight(1f))
                    TextButton(enabled = sending == null, onClick = {
                        if (dirty) discard = "Reload" else pending = policyRequest(vm)
                    }) { Text("Reload") }
                    if (current != null && editing != null) {
                        Button(enabled = dirty && sending == null && editing.problem() == null,
                            onClick = { pending = policyRequest(vm, current.version, save = editing) }) {
                            Text("Save")
                        }
                    }
                }
                if (sending != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if ("base" in sending) "Saving settings…" else "Loading settings…")
                    return@Column
                }
                error?.let { Notice(it, warning = true) }
                if (editing == null || current == null) return@Column
                val data = requireNotNull(report)
                val update: (VmPolicy) -> Unit = {
                    draft = it
                    success = null
                    error = null
                }
                key(page, data) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("policy-editor")
                        .padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val label = current.policy.alias.ifBlank { data.name }
                        PageTitle("VM settings", "$label · Version ${current.version}" + if (dirty) " · Unsaved" else "")
                        success?.let { Text(it, color = Signal) }
                        editing.problem()?.let { Notice(it, warning = true) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            PolicyPage.entries.forEach { option ->
                                FilterChip(page == option, { page = option }, label = { Text(option.name) })
                            }
                        }
                        when (page) {
                            PolicyPage.Organize -> Organization(editing, update)
                            PolicyPage.Rules -> RuleBuilder(editing, update)
                            PolicyPage.Maintenance -> Maintenance(editing, data.now, received, update)
                            PolicyPage.Versions -> VersionReview(data.versions, dirty) { confirm = it }
                        }
                    }
                }
            }
        }
    }
    discard?.let { action ->
        AlertDialog(onDismissRequest = { discard = null }, title = { Text("Discard unsaved changes?") },
            confirmButton = {
                TextButton(onClick = {
                    discard = null
                    if (action == "Reload") pending = policyRequest(vm) else back()
                }) { Text(action) }
            }, dismissButton = { TextButton({ discard = null }) { Text("Keep editing") } })
    }
    confirm?.let { target ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("Restore version ${target.version}?") },
            text = { Text("This creates a new version with the reviewed settings, including notification preferences and original maintenance dates.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    pending = policyRequest(vm, requireNotNull(current).version, restore = target.version)
                }) { Text("Confirm restore") }
            }, dismissButton = { TextButton({ confirm = null }) { Text("Cancel") } })
    }
}

@Composable
private fun ToggleSetting(label: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(on, change, Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun Organization(policy: VmPolicy, update: (VmPolicy) -> Unit) {
    Section("Fleet details", "Leave the alias blank to use the original VM name.") {
        OutlinedTextField(policy.alias, { update(policy.copy(alias = it)) },
            Modifier.fillMaxWidth(), singleLine = true, label = { Text("Alias") })
        OutlinedTextField(policy.group, { update(policy.copy(group = it)) },
            Modifier.fillMaxWidth(), singleLine = true, label = { Text("Group") })
        var tags by remember { mutableStateOf(policy.tags.joinToString(", ")) }
        OutlinedTextField(tags, {
            tags = it
            update(policy.copy(tags = it.split(',').map { tag -> tag.trim() }.filter { tag -> tag.isNotEmpty() }))
        }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Tags, separated by commas") })
        ToggleSetting("Favorite", policy.favorite) { update(policy.copy(favorite = it)) }
    }
    Section("Delivery", "Push also requires enrollment on this phone. Incidents are still recorded when muted.") {
        ToggleSetting("VM notifications", policy.notifications) { update(policy.copy(notifications = it)) }
    }
}

@Composable
private fun RuleBuilder(policy: VmPolicy, update: (VmPolicy) -> Unit) {
    var metric by remember { mutableStateOf("cpu") }
    Section("Custom alert", "Built-in monitoring continues. These rules only create and resolve incidents.") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            policyMetrics.forEach { (id, label) ->
                FilterChip(metric == id, { metric = id }, label = { Text(label) })
            }
        }
        val rule = policy.rules[metric]
        fun change(value: PolicyRule) = update(policy.copy(rules = policy.rules + (metric to value)))
        if (rule == null) {
            OutlinedButton(onClick = { change(PolicyRule(true, "warning", 80, 70, 60, 30)) }) {
                Text("Add ${policyMetrics[metric]} rule")
            }
        } else {
            ToggleSetting("Enabled", rule.enabled) { change(rule.copy(enabled = it)) }
            ToggleSetting("Critical severity", rule.severity == "critical") {
                change(rule.copy(severity = if (it) "critical" else "warning"))
            }
            PercentSlider("Open at or above", rule.threshold, 1, 100) {
                change(rule.copy(threshold = it, recovery = minOf(rule.recovery, it - 1)))
            }
            DurationMenu("Open after", rule.duration) { change(rule.copy(duration = it)) }
            PercentSlider("Recover at or below", rule.recovery, 0, rule.threshold - 1) {
                change(rule.copy(recovery = it))
            }
            DurationMenu("Recover after", rule.recoveryDuration) { change(rule.copy(recoveryDuration = it)) }
            Text(rule.summary(), color = Muted)
            TextButton(onClick = { update(policy.copy(rules = policy.rules - metric)) }) { Text("Remove rule") }
        }
    }
    val rule = policy.rules[metric] ?: return
    key(metric) {
        var value by remember { mutableIntStateOf(rule.threshold) }
        var held by remember { mutableIntStateOf(rule.duration) }
        Section("Preview", "Assumes uninterrupted readings. Simulation sends no alerts.") {
            PercentSlider("Simulated usage", value, 0, 100) { value = it }
            DurationMenu("Held for", held) { held = it }
            Text(rule.preview(value, held), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun PercentSlider(label: String, value: Int, low: Int, high: Int, change: (Int) -> Unit) {
    Text("$label $value%")
    if (high > low) Slider(value.toFloat(), { change(it.roundToInt().coerceIn(low, high)) },
        modifier = Modifier.semantics { contentDescription = label },
        valueRange = low.toFloat()..high.toFloat(), steps = high - low - 1)
}

@Composable
private fun DurationMenu(label: String, value: Int, maintenance: Boolean = false, change: (Int) -> Unit) {
    val choices = if (maintenance) listOf(900, 1800, 3600, 7200, 14400, 28800, 86400, 604800)
        else listOf(0, 10, 30, 60, 120, 300, 600, 900, 1800, 3600, 21600, 86400)
    fun duration(s: Int) = when {
        s == 0 -> "0 seconds"
        s % 3600 == 0 -> "${s / 3600} h"
        s % 60 == 0 -> "${s / 60} min"
        else -> "$s s"
    }
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }) { Text("$label · ${duration(value)}") }
        DropdownMenu(open, { open = false }) {
            choices.forEach { seconds ->
                DropdownMenuItem(text = { Text(duration(seconds)) }, onClick = {
                    open = false
                    change(seconds)
                })
            }
        }
    }
}

@Composable
private fun Maintenance(policy: VmPolicy, serverTime: Long, received: Long, update: (VmPolicy) -> Unit) {
    val zone = ZoneId.systemDefault()
    fun now() = serverTime + (SystemClock.elapsedRealtime() - received) / 1000
    var time by remember { mutableLongStateOf(now()) }
    LaunchedEffect(received) {
        while (true) {
            time = now()
            delay(10000L)
        }
    }
    var startText by remember {
        mutableStateOf(policyDateFormat.format(Instant.ofEpochSecond(time + 3600).atZone(zone)))
    }
    var duration by remember { mutableIntStateOf(3600) }
    var immediate by remember { mutableStateOf(false) }
    Section("One-time maintenance", "Pauses delivery only. Add the window, then save. Times use ${zone.id}.") {
        ToggleSetting("Start now", immediate) { immediate = it }
        if (!immediate) OutlinedTextField(startText, { startText = it }, Modifier.fillMaxWidth(),
            label = { Text("Start (YYYY-MM-DD HH:mm)") }, singleLine = true)
        DurationMenu("Duration", duration, maintenance = true) { duration = it }
        val start = if (immediate) time else policyStart(startText, zone)
        val window = start?.takeIf { it in time..(time + 366 * 86400L) }?.let { PolicyWindow(it, it + duration) }
        val problem = when {
            policy.windows.size >= 8 -> "Remove a window before adding another."
            start == null -> "Enter a valid, unambiguous local date and time."
            window == null -> "Choose a future start within 366 days."
            policy.windows.any { it.overlaps(window) } -> "This overlaps another window."
            else -> null
        }
        if (problem != null) Text(problem, color = Warning)
        else Text(requireNotNull(window).range(), color = Muted)
        OutlinedButton(enabled = problem == null, onClick = {
            update(policy.copy(windows = (policy.windows + requireNotNull(window)).sortedBy { it.start }))
        }) { Text("Add window") }
    }
    if (policy.windows.any { it.end <= time }) {
        TextButton(onClick = { update(policy.copy(windows = policy.windows.filter { it.end > time })) }) {
            Text("Clear ended windows")
        }
    }
    policy.windows.forEach { window ->
        val status = when {
            time < window.start -> "Scheduled"
            time < window.end -> "In maintenance"
            else -> "Ended"
        }
        Section(status, window.range()) {
            TextButton(onClick = { update(policy.copy(windows = policy.windows - window)) }) { Text("Remove window") }
        }
    }
}

@Composable
private fun VersionReview(versions: List<PolicyVersion>, dirty: Boolean, restore: (PolicyVersion) -> Unit) {
    val current = versions.first()
    var selected by remember { mutableStateOf(versions.getOrElse(1) { current }) }
    Section("Version history", "Select a version to review its saved settings. The latest 20 are kept.") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            versions.forEach { version ->
                FilterChip(selected == version, { selected = version }, label = { Text("v${version.version}") })
            }
        }
    }
    Section("Version ${selected.version}", selected.at?.let(::stamp) ?: "Original defaults") {
        selected.restoredFrom?.let { Text("Restored from version $it") }
        val p = selected.policy
        Text("Alias · ${p.alias.ifBlank { "Original name" }}")
        Text("Group · ${p.group.ifBlank { "None" }}")
        Text("Tags · ${p.tags.joinToString().ifBlank { "None" }}")
        Text(if (p.favorite) "Favorite" else "Not a favorite")
        Text(if (p.notifications) "Notifications on" else "Notifications off")
        if (p.windows.isEmpty()) Text("No maintenance windows")
        p.windows.forEach { Text(it.range()) }
        if (p.rules.isEmpty()) Text("No custom rules")
        p.rules.forEach { (metric, rule) -> Text("${policyMetrics[metric]} · ${rule.summary()}") }
        if (dirty) Text("Save or discard your changes before restoring.", color = Muted)
        if (p != current.policy) {
            OutlinedButton(enabled = !dirty, onClick = { restore(selected) }) { Text("Restore version ${selected.version}") }
        } else Text("Matches current settings", color = Muted)
    }
}
