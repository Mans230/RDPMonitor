package io.github.mans230.rdpmonitor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.feature.bandwidth.NetworkChart
import io.github.mans230.rdpmonitor.feature.overview.LiveTransferRates
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.serialization.json.*

internal data class Machine(val id: String, val name: String, val online: Boolean,
                            val cpu: Double?, val ram: Double?)
internal data class MachineDirectory(val account: String, val machines: List<Machine>)

private val machineId = Regex("[a-f0-9]{32}")
internal fun validMachineId(id: String) = id == "local" || machineId.matches(id)

internal fun decodeMachines(body: String): MachineDirectory {
    val root = Json.parseToJsonElement(body).jsonObject
    val machines = root.getValue("machines").jsonArray.map {
        val row = it.jsonObject
        val id = row.getValue("id").jsonPrimitive.content
        require(validMachineId(id))
        Machine(id, row.getValue("name").jsonPrimitive.content,
            row.getValue("online").jsonPrimitive.boolean,
            row["cpu"]?.jsonPrimitive?.doubleOrNull, row["ram"]?.jsonPrimitive?.doubleOrNull)
    }
    require(machines.distinctBy { it.id }.size == machines.size)
    return MachineDirectory(root["email"]?.jsonPrimitive?.contentOrNull.orEmpty(), machines)
}

@Composable
internal fun MachinePicker(directory: MachineDirectory?, error: String?,
                           onOpen: (String) -> Unit, retry: () -> Unit, logout: () -> Unit, add: () -> Unit,
                           health: (() -> Unit)? = null, workspace: (() -> Unit)? = null,
                           exit: (() -> Unit)? = null, offline: @Composable () -> Unit = {}) {
    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize().padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Dns, null, tint = Accent, modifier = Modifier.size(26.dp))
                    Spacer(Modifier.width(10.dp))
                    if (exit == null) Text("RDPMonitor", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    else TextButton(onClick = exit, modifier = Modifier.weight(1f)) { Text("Back") }
                    TextButton(onClick = logout) { Text("Sign out", color = Muted) }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    item(key = "header", contentType = "header") {
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Spacer(Modifier.height(6.dp))
                            PageTitle("My VMs", directory?.account?.ifBlank { "Google account" } ?: "")
                            if (workspace != null) {
                                Button(onClick = workspace, modifier = Modifier.fillMaxWidth()) {
                                    Icon(Icons.Outlined.Dashboard, null, Modifier.size(20.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Workspace")
                                }
                            }
                            if (health != null) {
                                OutlinedButton(onClick = health, modifier = Modifier.fillMaxWidth()) {
                                    Icon(Icons.Outlined.MonitorHeart, null, Modifier.size(20.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Fleet health & incidents")
                                }
                            }
                            if (error != null) {
                                Text(error, color = Muted)
                                offline()
                                OutlinedButton(onClick = retry) { Text("Retry now") }
                            } else if (directory == null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            } else if (directory.machines.isEmpty()) {
                                Spacer(Modifier.height(24.dp))
                                Icon(Icons.Outlined.DesktopWindows, null, tint = Muted, modifier = Modifier.size(54.dp))
                                Text("Connect your first VM", style = MaterialTheme.typography.titleLarge)
                                Text("Run one command in Windows and confirm the code here. Linked machines appear on every phone signed in with this account.", color = Muted)
                            } else {
                                val machines = directory.machines
                                val up = machines.count { it.online }
                                Text("$up online   ·   ${machines.size - up} without fresh readings", color = Muted,
                                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 4.dp))
                            }
                        }
                    }
                    if (directory != null && error == null) {
                        items(directory.machines, key = { it.id }, contentType = { "machine" }) { vm ->
                            Surface(shape = RoundedCornerShape(20.dp), color = Panel,
                                modifier = Modifier.fillMaxWidth().clickable { onOpen(vm.id) }) {
                                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                            Text(vm.name, style = MaterialTheme.typography.titleMedium,
                                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Box(Modifier.size(8.dp).background(if (vm.online) Color(0xFF49B981) else Muted, CircleShape))
                                                Spacer(Modifier.width(7.dp))
                                                Text(if (vm.online) "Online" else "No fresh reading", color = Muted,
                                                    style = MaterialTheme.typography.bodySmall)
                                            }
                                        }
                                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Open dashboard", tint = Muted)
                                    }
                                    if (vm.online) Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                        MachineMetric("CPU", vm.cpu, Modifier.weight(1f))
                                        MachineMetric("RAM", vm.ram, Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                    item(key = "footer", contentType = "footer") { Spacer(Modifier.height(8.dp)) }
                }
                Button(onClick = add, enabled = directory != null, shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Signal, contentColor = Ground),
                    modifier = Modifier.padding(vertical = 18.dp).fillMaxWidth().heightIn(min = 56.dp)) {
                    Icon(Icons.Outlined.Add, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Add VM")
                }
            }
        }
    }
}

@Composable
internal fun MachineMetric(label: String, value: Double?, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = Muted, style = MaterialTheme.typography.labelMedium)
        Text(percent(value), style = MaterialTheme.typography.titleLarge)
        LiquidProgress(value?.div(100.0))
    }
}

@Composable
internal fun MachineStorage(sample: Snapshot) {
    PageTitle("Storage", sample.host)
    if (sample.disks.isEmpty()) Text("No mounted volumes reported.", color = Muted)
    sample.disks.forEach { disk ->
        Section(disk.name) {
            LiquidProgress(disk.usedPercent?.div(100.0))
            MetricRow("Used", percent(disk.usedPercent))
            MetricRow("Available", bytes(disk.freeBytes))
            MetricRow("Capacity", bytes(disk.totalBytes))
        }
    }
}

@Composable
internal fun MachineNetwork(sample: Snapshot, receivedAt: Long) {
    PageTitle("Network & bandwidth", sample.host)
    Section("Transfer rates") { LiveTransferRates(sample, receivedAt = receivedAt) }
    val points = sample.network?.points.orEmpty()
    if (points.isNotEmpty()) {
        val end = points.last().endAt
        val peak = points.maxOf { maxOf(it.downloadBps, it.uploadBps, 1.0) }
        Section("Last five minutes") {
            NetworkChart(points, end - 300000, end, peak)
            MetricRow("Received", bytes(points.sumOf { it.downloadBytes }))
            MetricRow("Sent", bytes(points.sumOf { it.uploadBytes }))
        }
    }
}
