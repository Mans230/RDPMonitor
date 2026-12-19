package io.github.mans230.rdpmonitor.feature.more

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*

enum class Feature(val title: String, val summary: String) {
    Protection("Protection", "RDP policy, firewall and account safety"),
    Backups("Backups", "Archives, restore checks and schedules"),
    RdpAccess("RDP & users", "Sessions, access and local accounts"),
    Cloud("Cloud & images", "Guided cloud setup and system images"),
    Commands("Command center", "Commands grouped by their purpose"),
    Updates("Updates", "Validated bot and panel releases"),
    Access("Private access", "Tailscale, passkeys and owner approval"),
    Settings("Settings & alerts", "Monitoring thresholds, notifications and permissions"),
    Processes("Processes", "Current CPU, memory and process controls"),
    LocalUsers("Local users", "Local accounts and reviewed account changes"),
    History("Resource history", "Recorded CPU, memory, network and storage"),
    SystemTools("System tools", "Services and programs"),
    Automation("Automation", "Watch, keep alive and process rules"),
    Diagnostics("Diagnostics", "Read-only server reports"),
    Reference("Command reference", "Server command documentation"),
    Maintenance("Maintenance", "Cleanup, logs and power controls")
}


internal data class ServerTool(val title: String, val summary: String, val feature: Feature? = null,
    val admin: Boolean = false, val open: () -> Unit)

@Composable internal fun ServerToolList(tools: List<ServerTool>) {
    if (tools.isNotEmpty()) LiquidCard(inset = 18.dp) {
        Column {
            tools.forEachIndexed { index, tool ->
                if (index > 0) HorizontalDivider(color = Rule)
                val tag = tool.feature?.let { Modifier.testTag("feature-${it.name}") } ?: Modifier
                Row(Modifier.fillMaxWidth().then(tag).staggered(index, maxIndex = 7).motionClickable(onClick = tool.open)
                    .heightIn(min = 60.dp).padding(vertical = 9.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LiquidLabel("%02d".format((tool.feature?.ordinal ?: index) + 1), Modifier.widthIn(min = 22.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(tool.title, style = MaterialTheme.typography.titleMedium)
                        Text(tool.summary, style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 15.sp), color = Muted)
                    }
                    if (tool.admin) Text("Admin", color = Muted, style = MaterialTheme.typography.labelSmall)
                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, "Open ${tool.title}", Modifier.size(16.dp), tint = Muted)
                }
            }
        }
    }
}

@Composable fun MoreScreen(onFeature: (Feature) -> Unit, onConnections: () -> Unit,
    onBandwidth: () -> Unit = {}, onActivity: () -> Unit = {}, onFiles: () -> Unit = {},
    onAlerts: () -> Unit = {}, administration: Boolean = true, demo: Boolean = false, onDisk: () -> Unit = {}) {
    var search by rememberSaveable { mutableStateOf<String?>(null) }
    val query = search.orEmpty().trim()
    var advanced by rememberSaveable { mutableStateOf(false) }
    val account = LocalAppAccount.current
    val appearance = appearanceAction()
    val (primary, secondary) = Feature.entries.partition { it <= Feature.Settings }
    fun matches(text: String) = text.contains(query, ignoreCase = true)
    val shown = primary.filter { matches("${it.title} ${it.summary}") }
    val extras = secondary.filter { matches("${it.title} ${it.summary}") }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { PageTitle("Server tools", "") }
        MotionIconButton(onClick = { search = if (search == null) "" else null }, modifier = Modifier.size(44.dp)) {
            Icon(Icons.Outlined.Search, "Search tools")
        }
    }
    search?.let { CossField("Search functions", it, { value -> search = value }) }
    val connections = matches("Server connections")
    val files = matches("Server files upload download transfer")
    val utilities = listOf(
        Triple("Alerts", "phone notifications mute", onAlerts),
        Triple("Network & bandwidth", "recorded usage", onBandwidth),
        Triple("Storage & disks", "disk volumes capacity folders", onDisk),
        Triple("Activity", "Events Running apps", onActivity),
        Triple("Account", "", account ?: onConnections),
        Triple("Appearance", "", appearance)
    ).filter { (title, terms) -> matches("$title $terms") }
    if (connections || files) {
        androidx.compose.foundation.layout.FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val width = if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f)
                Modifier.fillMaxWidth() else Modifier.weight(1f)
            if (files) CossOutlinedButton(onClick = onFiles, modifier = width) { Text("Server files") }
            if (connections) CossOutlinedButton(onClick = onConnections, modifier = width) { Text("Connections") }
        }
    } else if (shown.isEmpty() && extras.isEmpty() && utilities.isEmpty()) {
        Notice("No matching tools.")
        CossTextButton(onClick = { search = "" }) { Text("Clear search") }
    }
    ServerToolList(shown.map { feature ->
        ServerTool(feature.title, feature.summary, feature, !administration && !demo && feature.requiresAdministration) {
            onFeature(feature)
        }
    })
    if (utilities.isNotEmpty() || extras.isNotEmpty()) CossPanel(inset = 16.dp) {
        utilities.forEach { (title, _, action) -> DirectoryRow(title, onClick = action) }
        if (extras.isNotEmpty()) {
            val expanded = advanced || query.isNotBlank()
            if (query.isBlank()) CossTextButton(onClick = { advanced = !advanced }) { Text(if (expanded) "Hide advanced tools" else "Advanced tools") }
            androidx.compose.animation.AnimatedVisibility(visible = expanded,
                enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(LiquidMotion.Standard)) +
                    androidx.compose.animation.expandVertically(androidx.compose.animation.core.tween(LiquidMotion.Standard, easing = LiquidMotion.EaseOut)),
                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(LiquidMotion.Fast)) +
                    androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(LiquidMotion.Fast))) {
                Column {
                    extras.forEach { feature ->
                        DirectoryRow(feature.title, Modifier.testTag("feature-${feature.name}"), administrationOnly = !administration && feature.requiresAdministration) { onFeature(feature) }
                    }
                }
            }
        }
    }
}

@Composable internal fun DirectoryRow(title: String, modifier: Modifier = Modifier, administrationOnly: Boolean = false, onClick: () -> Unit) {
    Row(modifier.fillMaxWidth().motionClickable(onClick = onClick).heightIn(min = 48.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        if (administrationOnly) Text("Admin", Modifier.padding(end = 8.dp), color = Muted, style = MaterialTheme.typography.labelSmall)
        Icon(Icons.AutoMirrored.Outlined.ArrowForward, "Open $title", Modifier.size(18.dp), tint = Muted)
    }
}
