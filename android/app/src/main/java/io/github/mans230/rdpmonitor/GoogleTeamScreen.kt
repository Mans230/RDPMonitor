package io.github.mans230.rdpmonitor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.Ground
import io.github.mans230.rdpmonitor.ui.theme.Muted
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.*

private fun teamTime(at: Long): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
    .format(Instant.ofEpochSecond(at).atZone(ZoneId.systemDefault()))

private fun machineLabel(name: String, vm: String) = "$name · ${vm.take(8)}"

@Composable
internal fun GoogleTeamScreen(api: MonitorApi, token: String, expired: () -> Unit, back: () -> Unit) {
    var session by remember(token) { mutableStateOf<Any?>(null) }
    // A fresh key also clears codes if stop and start occur between frames.
    LifecycleStartEffect(token) {
        session = Any()
        onStopOrDispose { session = null }
    }
    session?.let { active ->
        key(active) { GoogleTeamPage({ body -> api.extension(token, "team", body) }, expired, back) }
    }
}

@Composable
internal fun GoogleTeamPage(call: suspend (JsonObject?) -> JsonObject, expired: () -> Unit, back: () -> Unit) {
    BackHandler(onBack = back)
    val saver = googleDataSaver(androidx.compose.ui.platform.LocalContext.current)
    var data by remember { mutableStateOf<GoogleTeam?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var managing by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf<TeamCode?>(null) }
    var review by remember { mutableStateOf<TeamReview?>(null) }
    var revoke by remember { mutableStateOf<TeamGrant?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf<JsonObject?>(null) }

    fun submit(body: JsonObject) {
        if (pending == null) {
            result = null
            pending = body
        }
    }

    val write = pending
    if (write != null) {
        LaunchedEffect(write) {
            try {
                val response = call(write)
                when (val action = write.getValue("action").jsonPrimitive.content) {
                    "code" -> code = decodeTeamCode(response)
                    "review" -> review = decodeTeamReview(response, write)
                    else -> {
                        require(response["ok"] == JsonPrimitive(true))
                        result = when (action) {
                            "confirm" -> "Access granted."
                            "revoke" -> "Access revoked."
                            else -> "Incident acknowledged."
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result = when ((e as? Rejected)?.status) {
                    401, 403 -> { expired(); null }
                    404 -> "Access or incident changed. Check the refreshed list."
                    409 -> "Already shared. Revoke that grant before changing its role."
                    410 -> "Code expired or already used. Ask for a new code."
                    429 -> "Sharing limit reached. Remove an unused grant or try again later."
                    else -> "Couldn’t confirm the change. Check the refreshed list before trying again."
                }
                data = null
            } finally {
                pending = null
            }
        }
    } else {
        LaunchedEffect(refresh, saver) {
            while (isActive) {
                try {
                    val next = decodeGoogleTeam(call(null))
                    data = next
                    if (next == null) {
                        failure = "Team sharing is disabled on this host."
                        code = null
                        review = null
                        break
                    }
                    failure = null
                    if (code?.let { it.expires <= next.health.now ||
                            next.received.values.any { grant -> grant.reference == it.reference } } == true) code = null
                    if (review?.let { it.expires <= next.health.now || it.vm !in next.owned } == true) {
                        review = null
                        result = "Review expired or VM removed. Ask for a new code."
                    }
                    if (revoke?.let { it !in next.given } == true) revoke = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    data = null
                    review = null
                    code = null
                    when ((e as? Rejected)?.status) {
                        401, 403 -> expired()
                        404, 405 -> failure = "This host doesn’t support team sharing yet."
                        else -> failure = "Can’t refresh team access. VM status is unknown."
                    }
                    break
                }
                delay(if (saver) 60_000L else 15_000L)
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize().padding(horizontal = 18.dp).imePadding()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = back) { Text("Back") }
                    Spacer(Modifier.weight(1f))
                    TextButton(enabled = write == null, onClick = { failure = null; refresh++ }) { Text("Refresh") }
                }
                PageTitle("Team access", "Shared VM status and incidents")
                val team = data
                if (failure == null && (team == null || write != null)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                }
                failure?.let { Notice(it, warning = true) }
                if (team == null) return@Column
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!managing, { managing = false }, { Text("Shared with me") }, enabled = write == null)
                    FilterChip(managing, { managing = true }, { Text("Manage access") }, enabled = write == null)
                }
                result?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodyMedium) }
                val ready = write == null
                if (managing) {
                    ManageTeam(team, ready, ::submit) { revoke = it }
                } else {
                    SharedMachines(team, code, ready) {
                        if (it["action"] == JsonPrimitive("code")) code = null
                        submit(it)
                    }
                }
                review?.let { item ->
                    val name = team.owned[item.vm] ?: return@let
                    AlertDialog(
                        onDismissRequest = { review = null },
                        title = { Text("Confirm ${item.role.label} access") },
                        text = {
                            Text("Share ${machineLabel(name, item.vm)}? Verify that the teammate’s screen shows " +
                                "${item.reference}. Confirm only if it matches. Expires ${teamTime(item.expires)}.")
                        },
                        confirmButton = {
                            Button(onClick = {
                                review = null
                                submit(teamAction("confirm") { put("review", item.id) })
                            }) { Text("Grant access") }
                        },
                        dismissButton = { TextButton(onClick = { review = null }) { Text("Cancel") } }
                    )
                }
                revoke?.let { item ->
                    AlertDialog(
                        onDismissRequest = { revoke = null },
                        title = { Text("Revoke access?") },
                        text = { Text("Remove ${item.role.label} ${item.reference} from " +
                            machineLabel(team.owned.getValue(item.vm), item.vm) + "?") },
                        confirmButton = {
                            Button(onClick = {
                                revoke = null
                                submit(teamAction("revoke") { put("grant", item.id) })
                            }) { Text("Revoke access") }
                        },
                        dismissButton = { TextButton(onClick = { revoke = null }) { Text("Cancel") } }
                    )
                }
            }
        }
    }
}

@Composable
private fun ManageTeam(team: GoogleTeam, ready: Boolean, send: (JsonObject) -> Unit, revoke: (TeamGrant) -> Unit) {
    var selected by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var role by remember { mutableStateOf(TeamRole.VIEWER) }
    var entered by remember { mutableStateOf("") }
    val vm = selected?.takeIf { it in team.owned }
    LazyColumn(Modifier.fillMaxWidth().testTag("team-manage"),
        contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (team.owned.isEmpty()) item { Text("Only the VM owner can share access.") }
        else item {
            Section("Share one VM", "Ask the teammate for a join code from Shared with me.") {
                Box {
                    OutlinedButton(onClick = { expanded = true }, enabled = ready) {
                        Text(vm?.let { machineLabel(team.owned.getValue(it), it) } ?: "Choose VM")
                    }
                    DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                        team.owned.forEach { (id, name) ->
                            DropdownMenuItem(text = { Text(machineLabel(name, id)) }, onClick = {
                                selected = id
                                expanded = false
                            })
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TeamRole.entries.forEach { option ->
                        FilterChip(role == option, { role = option }, { Text(option.label) }, enabled = ready)
                    }
                }
                Text(if (role == TeamRole.VIEWER) "Can read status and recent incidents."
                    else "Can also acknowledge open incidents.", color = Muted)
                OutlinedTextField(value = entered, onValueChange = { input ->
                    entered = input.filterNot { it.isWhitespace() || it == '-' }.uppercase().take(17)
                }, label = { Text("Join code") }, singleLine = true, enabled = ready)
                Button(enabled = ready && vm != null && teamCodeFormat.matches(entered), onClick = {
                    if (vm != null) {
                        send(teamAction("review") { put("code", entered); put("vm", vm); put("role", role.wire) })
                        entered = ""
                    }
                }) { Text("Review access") }
            }
        }
        if (team.given.isEmpty()) item { Text("You haven’t shared any VMs.", color = Muted) }
        items(team.given, key = { it.id }) { grant ->
            Section(machineLabel(team.owned.getValue(grant.vm), grant.vm),
                "${grant.role.label} · ${grant.reference}") {
                OutlinedButton(enabled = ready, onClick = { revoke(grant) }) { Text("Revoke") }
            }
        }
    }
}

@Composable
private fun SharedMachines(team: GoogleTeam, code: TeamCode?, ready: Boolean, send: (JsonObject) -> Unit) {
    LazyColumn(Modifier.fillMaxWidth().testTag("team-shared"),
        contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Section("Join a VM", "Give a one-use code to the VM owner. It lasts five minutes.") {
                if (code != null) {
                    Text(code.code.chunked(4).joinToString(" "), style = MaterialTheme.typography.titleMedium)
                    Text("Verify ${code.reference} with the owner. Expires ${teamTime(code.expires)}.")
                }
                OutlinedButton(enabled = ready, onClick = { send(teamAction("code")) }) {
                    Text(if (code == null) "Get join code" else "Replace code")
                }
            }
        }
        if (!team.live) item { Notice("Monitoring is delayed. Shared VM status is unknown.", warning = true) }
        else if (team.received.isEmpty()) item { Text("No VMs shared with you.", color = Muted) }
        team.health.machines.values.forEach { vm ->
            val grant = team.received.getValue(vm.id)
            item(key = grant.id) {
                Section(vm.name, "${grant.role.label} · ${grant.reference}") {
                    Text(vm.contact.label)
                    Text("Last contact · ${vm.lastSeen?.let(::teamTime) ?: "Never"}", color = Muted)
                    Text("CPU ${percent(vm.cpu)}   RAM ${percent(vm.ram)}   Disk ${percent(vm.disk)}")
                    Text("${vm.openCount} open · Up to 12 recent incidents")
                }
            }
            items(team.health.incidents.filter { it.vm == vm.id }.sortedBy { it.resolved != null },
                key = { it.id }) { issue ->
                Section(issue.title, "${vm.name} · ${if (issue.critical) "Critical" else "Warning"}") {
                    Text("Opened · ${teamTime(issue.opened)}", color = Muted)
                    issue.acknowledged?.let { Text("Acknowledged · ${teamTime(it)}") }
                    issue.resolved?.let { Text("Resolved · ${teamTime(it)}") }
                    if (grant.canAck(issue)) OutlinedButton(enabled = ready, onClick = {
                        send(teamAction("ack") { put("grant", grant.id); put("incident", issue.id) })
                    }) { Text("Acknowledge") }
                }
            }
        }
    }
}
