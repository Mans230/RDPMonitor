package io.github.mans230.rdpmonitor.feature.more

import androidx.compose.foundation.clickable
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

enum class Feature(val title: String, val summary: String, val capabilities: List<String>) {
    Protection("Protection", "RDP policy, firewall and account safety", listOf("RDP connectivity diagnostics", "Failed logins and grouped incidents", "Trusted IPs and blocked addresses", "Review before changing access")),
    Backups("Backups", "Archives, restore checks and schedules", listOf("Verified backup status", "Sources, retention and schedules", "Cloud destinations", "Restore and recovery review")),
    RdpAccess("RDP & users", "Sessions, access and local accounts", listOf("Active Windows sessions", "Local user inventory", "Session and account auditing", "Explicit confirmation for account changes")),
    Cloud("Cloud & images", "Guided cloud setup and system images", listOf("rclone account setup", "Backup and image upload destinations", "System image progress", "Archive and image verification")),
    Commands("Command center", "Commands grouped by their purpose", listOf("CPU & RAM", "Network & bandwidth", "Protection & accounts", "Programs & services", "Backups & recovery", "Settings & maintenance")),
    Updates("Updates", "Validated bot and panel releases", listOf("Current release and health", "Checksummed suite updates", "Installation status and rollback", "Preserve approved passkeys")),
    Access("Private access", "Tailscale, passkeys and owner approval", listOf("HTTPS over the private tailnet", "Passkey sign-in in the system browser", "Owner approval in Telegram", "No chat login tokens or public IP fallback")),
    Settings("Settings & alerts", "Monitoring thresholds, notifications and permissions", emptyList()),
    Processes("Processes", "Current CPU, memory and process controls", emptyList()),
    LocalUsers("Local users", "Local accounts and reviewed account changes", emptyList()),
    History("Resource history", "Recorded CPU, memory, network and storage", emptyList()),
    SystemTools("System tools", "Services and programs", emptyList()),
    Automation("Automation", "Watch, keep alive and process rules", emptyList()),
    Diagnostics("Diagnostics", "Read-only server reports", emptyList()),
    Reference("Command reference", "Server command documentation", emptyList()),
    Maintenance("Maintenance", "Cleanup, logs and power controls", emptyList())
}


@Composable fun MoreScreen(onFeature: (Feature) -> Unit, onConnections: () -> Unit,
    onBandwidth: () -> Unit = {}, onActivity: () -> Unit = {}, onFiles: () -> Unit = {},
    onAlerts: () -> Unit = {}, administration: Boolean = true, demo: Boolean = false) {
    var query by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val account = LocalAppAccount.current
    val appearance = appearanceAction()
    val primary = Feature.entries.take(8)
    fun matches(text: String) = text.contains(query.trim(), ignoreCase = true)
    val shown = primary.filter { matches("${it.title} ${it.summary}") }
    val extras = Feature.entries.drop(8).filter { matches("${it.title} ${it.summary}") }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        LiquidLabel("EIGHT DESTINATIONS \u00b7 ONE SERVER")
        MotionIconButton(onClick = { searchOpen = !searchOpen }, modifier = Modifier.size(44.dp)) {
            Icon(androidx.compose.material.icons.Icons.Outlined.Search, "Search tools")
        }
    }
    PageTitle("Manage & maintain", "Same feature groups as the bot and web panel")
    if (searchOpen) CossField("Search functions", query, { query = it })
    val utilitiesMatch = matches("Server connections") || matches("Server files upload download transfer") ||
        matches("Alerts phone notifications mute") || matches("Network bandwidth recorded usage") ||
        matches("Activity Events Running apps") || matches("Account") || matches("Appearance")
    if (query.isNotBlank() && shown.isEmpty() && extras.isEmpty() && !utilitiesMatch) {
        Notice("No matching tools.")
        CossTextButton(onClick = { query = "" }) { Text("Clear search") }
    }
    if (shown.isNotEmpty()) LiquidCard(inset = 18.dp) {
        Column {
            shown.forEachIndexed { index, feature ->
                if (index > 0) androidx.compose.material3.HorizontalDivider(color = Rule)
                Row(Modifier.fillMaxWidth().testTag("feature-${feature.name}").motionClickable { onFeature(feature) }
                    .heightIn(min = 60.dp).padding(vertical = 9.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LiquidLabel("%02d".format(primary.indexOf(feature) + 1), Modifier.width(22.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(feature.title, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
                        Text(feature.summary, style = androidx.compose.material3.MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 15.sp), color = Muted)
                    }
                    if (!administration && !demo && feature.requiresAdministration) Text("Admin", color = Muted,
                        style = androidx.compose.material3.MaterialTheme.typography.labelSmall)
                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, "Open ${feature.title}", Modifier.size(16.dp), tint = Muted)
                }
            }
        }
    }
    if (matches("Server connections") || matches("Server files upload download transfer")) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (matches("Server connections")) CossOutlinedButton(onClick = onConnections, modifier = Modifier.weight(1f)) { Text("Server connections") }
            if (matches("Server files upload download transfer")) CossOutlinedButton(onClick = onFiles, modifier = Modifier.weight(1f)) { Text("Server files") }
        }
    }
    CossPanel(inset = 16.dp) {
        if (matches("Alerts phone notifications mute")) DirectoryRow("Alerts", onClick = onAlerts)
        if (matches("Network bandwidth recorded usage")) DirectoryRow("Network & bandwidth", onClick = onBandwidth)
        if (matches("Activity Events Running apps")) DirectoryRow("Activity", onClick = onActivity)
        if (extras.isNotEmpty()) {
            val expanded = advanced || query.isNotBlank()
            if (query.isBlank()) CossTextButton(onClick = { advanced = !advanced }) { Text(if (expanded) "Hide advanced tools" else "Advanced tools") }
            if (expanded) extras.forEach { feature ->
                DirectoryRow(feature.title, Modifier.testTag("feature-${feature.name}"), administrationOnly = !administration && feature.requiresAdministration) { onFeature(feature) }
            }
        }
        if (matches("Account")) DirectoryRow("Account", onClick = account ?: onConnections)
        if (matches("Appearance")) DirectoryRow("Appearance", onClick = appearance)
    }
}

@Composable internal fun DirectoryRow(title: String, modifier: Modifier = Modifier, administrationOnly: Boolean = false, onClick: () -> Unit) {
    Row(modifier.fillMaxWidth().motionClickable(onClick = onClick).heightIn(min = 48.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        if (administrationOnly) Text("Admin", Modifier.padding(end = 8.dp), color = Muted, style = MaterialTheme.typography.labelSmall)
        Icon(Icons.AutoMirrored.Outlined.ArrowForward, "Open $title", Modifier.size(18.dp), tint = Muted)
    }
}
