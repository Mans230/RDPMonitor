package io.github.mans230.rdpmonitor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private enum class HealthTab(val label: String) {
    FLEET("Fleet"), INBOX("Inbox"), TIMELINE("Timeline"), BACKUPS("Backups")
}

private val localDate = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
private fun date(seconds: Long?) = seconds?.let {
    localDate.format(Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()))
} ?: "Unknown"

@Composable
internal fun GoogleHealthScreen(
    initialVm: String?, load: suspend () -> GoogleHealth, acknowledge: suspend (Long) -> Unit,
    expired: () -> Unit, back: () -> Unit, logout: () -> Unit, push: @Composable (Boolean) -> Unit,
    manage: ((String) -> Unit)? = null, team: (() -> Unit)? = null,
    snooze: (suspend (Long, Int) -> Unit)? = null, saver: Boolean = false
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var report by remember { mutableStateOf<GoogleHealth?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf<Long?>(null) }
    var confirming by remember { mutableStateOf<Long?>(null) }
    var ackError by remember { mutableStateOf<Long?>(null) }
    var tab by rememberSaveable { mutableStateOf(HealthTab.FLEET) }
    var vm by remember(initialVm) { mutableStateOf(initialVm) }
    var filter by rememberSaveable { mutableStateOf(InboxFilter.OPEN) }
    var snoozeSeconds by remember { mutableStateOf<Int?>(null) }
    var criticalOnly by rememberSaveable { mutableStateOf(false) }
    var favorites by rememberSaveable { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var attention by rememberSaveable { mutableStateOf(false) }
    BackHandler(onBack = back)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) report = null
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Stop reading before a write. Re-read after the response, even if the incident
    // resolved elsewhere (404). Never retry a write on a timer or activity restart.
    val writing = pending
    if (writing != null) {
        LaunchedEffect(writing) {
            try {
                val seconds = snoozeSeconds
                if (seconds == null) acknowledge(writing)
                else requireNotNull(snooze)(writing, seconds)
                confirming = writing
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                when ((e as? Rejected)?.status) {
                    401, 403 -> expired()
                    404 -> confirming = writing
                    else -> ackError = writing
                }
            } finally {
                snoozeSeconds = null
                pending = null
            }
        }
    } else {
        LaunchedEffect(lifecycle, refresh, saver) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var failures = 0
                while (isActive) {
                    try {
                        report = load()
                        confirming = null
                        failure = null
                        failures = 0
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        report = null
                        val status = (e as? Rejected)?.status
                        if (status == 401 || status == 403) {
                            expired()
                            break
                        }
                        if (status == 404 || status == 405) {
                            failure = "This host doesn’t support fleet health yet. My VMs and dashboards are still available."
                            break
                        }
                        failures = (failures + 1).coerceAtMost(4)
                        val problem = if (e is IOException) "Can’t reach the monitoring host. VM status is unknown."
                            else "Fleet health is unavailable."
                        failure = "$problem Retrying in ${monitorDelay(failures, saver)} seconds."
                    }
                    delay(monitorDelay(failures, saver) * 1000L)
                }
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize().padding(horizontal = 18.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = back) { Text(if (initialVm == null) "My VMs" else "Back") }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { refresh++ }, enabled = writing == null) {
                        Icon(Icons.Outlined.Refresh, "Refresh health")
                    }
                    TextButton(onClick = logout) { Text("Sign out") }
                }
                val data = report
                val error = failure
                if (data == null) {
                    PageTitle("Fleet health", error ?: "Checking your VMs…")
                    Spacer(Modifier.height(16.dp))
                    if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else OutlinedButton(onClick = { failure = null; refresh++ }) { Text("Retry now") }
                    return@Column
                }
                val selected = vm
                val machines = data.machines.values.filter { selected == null || it.id == selected }
                val online = machines.count { it.contact == Contact.ONLINE }
                val open = machines.sumOf { it.openCount }
                key(tab, selected) {
                    LazyColumn(Modifier.fillMaxWidth().testTag("google-health"),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item(key = "summary") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                PageTitle("Fleet health", "Updated ${date(data.now)}")
                                val count = if (open == 1) "1 open incident" else "$open open incidents"
                                Text("$online of ${machines.size} online   ·   $count",
                                    style = MaterialTheme.typography.titleMedium)
                                VmMenu(data.machines, selected) { vm = it; attention = false }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    HealthTab.entries.forEach { page ->
                                        FilterChip(selected = page == tab, onClick = { tab = page },
                                            label = { Text(page.label) })
                                    }
                                }
                            }
                        }
                        if (selected != null && machines.isEmpty()) {
                            item { Notice("This VM is no longer linked. Choose another VM.", warning = true) }
                        } else when (tab) {
                            HealthTab.FLEET -> {
                                item(key = "notifications") { push(data.pushAvailable) }
                                if (team != null && data.teamsAvailable) item {
                                    OutlinedButton(onClick = team) { Text("Team access & shared VMs") }
                                }
                                if (selected == null && (machines.size > 1 || favorites || search.isNotEmpty())) item {
                                    OutlinedTextField(value = search, onValueChange = { search = it.take(80) },
                                        singleLine = true, label = { Text("Find a VM, group or tag") },
                                        modifier = Modifier.fillMaxWidth())
                                    FilterChip(selected = favorites, onClick = { favorites = !favorites },
                                        label = { Text("Favorites") })
                                }
                                if (machines.size > 1 || attention) item {
                                    FilterChip(selected = attention, onClick = { attention = !attention },
                                        label = { Text("Needs attention") })
                                }
                                val visible = machines.filter {
                                    (!attention || it.openCount > 0 || it.contact != Contact.ONLINE) &&
                                        (selected != null || ((!favorites || it.favorite) &&
                                            (listOf(it.name, it.originalName, it.group) + it.tags).any { value ->
                                                value.contains(search.trim(), ignoreCase = true)
                                            }))
                                }
                                if (visible.isEmpty()) item {
                                    Text(if (machines.isEmpty()) "Link a VM from My VMs to see its health."
                                        else "No VMs match these filters.", color = Muted)
                                }
                                items(visible, key = { it.id }, contentType = { "vm" }) { machine ->
                                    HealthCard(machine, manage) {
                                        vm = machine.id
                                        filter = InboxFilter.OPEN
                                        criticalOnly = false
                                        attention = false
                                        tab = HealthTab.INBOX
                                    }
                                }
                            }
                            HealthTab.INBOX -> {
                                val issues = data.incidents.filter {
                                    (selected == null || it.vm == selected) && filter.matches(it) && (!criticalOnly || it.critical)
                                }
                                item(key = "filters") {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(selected = criticalOnly, onClick = { criticalOnly = !criticalOnly },
                                            label = { Text("Critical only") })
                                        InboxFilter.entries.forEach { choice ->
                                            FilterChip(selected = filter == choice, onClick = { filter = choice },
                                                label = { Text(choice.label) })
                                        }
                                    }
                                }
                                if (issues.isEmpty()) item { Text("No incidents match this filter.", color = Muted) }
                                items(issues, key = { it.id }, contentType = { "incident" }) { issue ->
                                    IncidentCard(issue, data.machines.getValue(issue.vm).name, writing ?: confirming,
                                        ackError == issue.id, now = data.now, snooze = if (snooze == null) null else { seconds ->
                                            if (pending == null && confirming == null) {
                                                snoozeSeconds = seconds
                                                ackError = null
                                                pending = issue.id
                                            }
                                        }, snoozing = snoozeSeconds != null) {
                                        if (pending == null && confirming == null) {
                                            ackError = null
                                            pending = issue.id
                                        }
                                    }
                                }
                            }
                            HealthTab.TIMELINE -> {
                                val events = data.events.filter { selected == null || it.vm == selected }
                                if (events.isEmpty()) item { Text("No recent events.", color = Muted) }
                                items(events, key = { it.id }, contentType = { "event" }) { event ->
                                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text("${data.machines.getValue(event.vm).name} · ${date(event.at)}",
                                            color = Muted, style = MaterialTheme.typography.bodySmall)
                                        Text(event.title, style = MaterialTheme.typography.titleMedium)
                                        HorizontalDivider(Modifier.padding(top = 8.dp), color = Rule)
                                    }
                                }
                            }
                            HealthTab.BACKUPS -> {
                                if (machines.isEmpty()) item { Text("No linked VMs.", color = Muted) }
                                items(machines, key = { it.id }, contentType = { "backup" }) { machine ->
                                    BackupCard(machine)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VmMenu(machines: Map<String, HealthVm>, selected: String?, choose: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text(if (selected == null) "All VMs" else machines[selected]?.name ?: "Unlinked VM",
                Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ArrowDropDown, "Filter by VM")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("All VMs") }, onClick = { expanded = false; choose(null) })
            machines.values.forEach { machine ->
                DropdownMenuItem(text = { Text(machine.name) }, onClick = { expanded = false; choose(machine.id) })
            }
        }
    }
}

@Composable
private fun HealthCard(vm: HealthVm, manage: ((String) -> Unit)?, open: () -> Unit) {
    var expanded by rememberSaveable(vm.id) { mutableStateOf(false) }
    Section(if (vm.favorite) "★ " + vm.name else vm.name) {
        val labels = listOfNotNull(vm.originalName.takeIf { it != vm.name }, vm.group.takeIf { it.isNotBlank() }) + vm.tags
        if (labels.isNotEmpty()) Text(labels.joinToString(" · "), color = Muted)
        vm.maintenanceUntil?.let { Text("Maintenance until " + date(it), color = Warning) }
        if (!vm.notifications) Text("VM alerts off", color = Muted)
        Text(vm.contact.label, color = if (vm.contact == Contact.ONLINE) Signal else Warning)
        Text("Last contact · ${vm.lastSeen?.let { date(it) } ?: "Never"}", color = Muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("CPU  ${percent(vm.cpu)}")
            Text("RAM  ${percent(vm.ram)}")
            Text("Fullest disk  ${percent(vm.disk)}")
        }
        vm.insights?.let { insights ->
            val score = insights["score"]?.toString()?.toIntOrNull()
            TextButton(onClick = { expanded = !expanded }) {
                Text((score?.let { "Health $it/100" } ?: "Health unknown") +
                    if (expanded) " · Hide details" else " · Show trends")
            }
            if (expanded) GoogleInsights(insights)
        }
        if (manage != null) TextButton(onClick = { manage(vm.id) }) { Text("VM settings & rules") }
        OutlinedButton(onClick = open) { Text("View incidents · ${vm.openCount} open") }
    }
}

@Composable
private fun IncidentCard(issue: GoogleIncident, name: String, pending: Long?, failed: Boolean,
                         now: Long, snooze: ((Int) -> Unit)?, snoozing: Boolean, ack: () -> Unit) {
    Section(issue.title, name) {
        Text(if (issue.critical) "Critical" else "Warning",
            color = if (issue.critical) MaterialTheme.colorScheme.error else Warning)
        Text("Opened · ${date(issue.opened)}", color = Muted)
        val minutes = ((issue.resolved ?: now) - issue.opened).coerceAtLeast(0L) / 60
        val duration = when {
            minutes < 1 -> "Under a minute"
            minutes < 60 -> "$minutes min"
            else -> "${minutes / 60}h ${minutes % 60}m"
        }
        Text("Duration · $duration", color = Muted)
        issue.acknowledged?.let { Text("Acknowledged · ${date(it)}") }
        issue.resolved?.let { Text("Resolved · ${date(it)}") }
        val outcome = when (issue.delivery) {
            "accepted" -> "Push accepted by provider"
            "partial" -> "Some pushes failed"
            "failed" -> "Push failed"
            "unconfigured", "no_devices" -> "No push destination"
            "suppressed" -> "Notification suppressed"
            "maintenance" -> "Deferred for maintenance"
            "expired" -> "Notification expired"
            "sending", "pending" -> "Push pending"
            else -> null
        }
        if (outcome != null) Text(outcome, color = Muted)
        if (issue.resolved == null && snooze != null) {
            val until = issue.mutedUntil
            if (until != null) Text("Snoozed until " + date(until), color = Muted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (until != null) TextButton(onClick = { snooze(0) }, enabled = pending == null) { Text("Resume alerts") }
                else for (hours in listOf(1, 4, 24)) {
                    TextButton(onClick = { snooze(3600 * hours) }, enabled = pending == null) { Text("Snooze ${hours}h") }
                }
            }
        }
        if (failed) Notice("Couldn’t confirm this change. Try again.", warning = true)
        if (issue.canAcknowledge) {
            OutlinedButton(onClick = ack, enabled = pending == null) {
                Text(if (pending == issue.id && !snoozing) "Acknowledging…" else "Acknowledge")
            }
        }
    }
}

@Composable
internal fun BackupCard(vm: HealthVm) {
    val evidence = vm.backup
    Section(vm.name, "Last contact · ${vm.lastSeen?.let { date(it) } ?: "Never"}") {
        Text("Last successful backup", style = MaterialTheme.typography.titleMedium)
        Text(date(evidence.success), color = Muted)
        Text("Last failed backup", style = MaterialTheme.typography.titleMedium)
        Text(date(evidence.failure), color = Muted)
        HorizontalDivider(color = Rule)
        Text("Latest restore drill", style = MaterialTheme.typography.titleMedium)
        val outcome = when (evidence.drillOk) {
            true -> "Passed"
            false -> "Failed"
            null -> "Unknown"
        }
        Text(if (evidence.drill == null) outcome else "$outcome · ${date(evidence.drill)}",
            color = if (evidence.drillOk == false) Warning else Muted)
    }
}
