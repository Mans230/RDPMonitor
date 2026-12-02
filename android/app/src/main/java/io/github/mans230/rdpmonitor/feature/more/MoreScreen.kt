package io.github.mans230.rdpmonitor.feature.more

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.R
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
    Maintenance("Maintenance", "Cleanup, logs and power controls", emptyList()),
    Screen("Screen view", "Live server desktop capture", listOf("Administration-only desktop capture", "No caching or archiving of the image")),
    Hardening("RDP hardening", "NLA, lockout and administrator posture", listOf("Read-only hardening review", "Explicit unknown and error states", "Guidance instead of unreviewed changes"))
}


@Composable fun MoreScreen(onFeature: (Feature) -> Unit, onConnections: () -> Unit,
    onBandwidth: () -> Unit = {}, onActivity: () -> Unit = {}, onFiles: () -> Unit = {},
    onFleet: () -> Unit, onAlerts: () -> Unit = {}, administration: Boolean = true) {
    var query by rememberSaveable { mutableStateOf("") }
    val account = LocalAppAccount.current
    val appearance = appearanceAction()
    var advanced by rememberSaveable { mutableStateOf(false) }
    val primary = listOf(Feature.Processes, Feature.RdpAccess, Feature.Commands, Feature.Settings)
    val advancedTools = Feature.entries.filterNot { it in primary }
    fun matches(text: String) = text.contains(query.trim(), ignoreCase = true)
    fun features(rows: List<Feature>) = rows.filter { matches("${it.title} ${it.summary}") }
    val common = features(primary)
    val extras = features(advancedTools)
    val showNetwork = matches("Network bandwidth recorded usage upload download")
    val showAlerts = matches("Alerts phone notifications mute")
    val showFiles = matches("Server files upload download transfer")
    val showFleet = matches("Fleet saved servers cached readings")
    val showConnections = matches("Server connections")
    PageTitle(stringResource(R.string.page_server_tools), "")
    CossField(stringResource(R.string.field_search_functions), query, { query = it })
    if (common.isNotEmpty() || showFleet || showNetwork || showAlerts || showFiles || showConnections || matches("Activity Events Running apps")) {
        CossPanel(inset = 14.dp) {
            if (showFleet) DirectoryRow(stringResource(R.string.row_fleet), onClick = onFleet)
            if (showAlerts) DirectoryRow(stringResource(R.string.row_alerts), onClick = onAlerts)
            common.forEach { feature ->
                DirectoryRow(feature.title, Modifier.testTag("feature-${feature.name}"), administrationOnly = !administration && feature.requiresAdministration) { onFeature(feature) }
                if (feature == Feature.Processes && showNetwork)
                    DirectoryRow(stringResource(R.string.row_network_bandwidth), onClick = onBandwidth)
            }
            if (showNetwork && Feature.Processes !in common) DirectoryRow(stringResource(R.string.row_network_bandwidth), onClick = onBandwidth)
            if (showFiles) DirectoryRow(stringResource(R.string.row_server_files), onClick = onFiles)
            if (showConnections) DirectoryRow(stringResource(R.string.action_server_connections), onClick = onConnections)
            if (query.isNotBlank() && matches("Activity Events Running apps")) DirectoryRow(stringResource(R.string.row_activity), onClick = onActivity)
        }
    }
    if (extras.isNotEmpty()) {
        val expanded = advanced || query.isNotBlank()
        CossPanel(inset = 14.dp) {
            if (query.isBlank()) CossTextButton(onClick = { advanced = !advanced }) {
                Text(if (expanded) stringResource(R.string.action_hide_advanced_tools) else stringResource(R.string.action_advanced_tools))
            }
            if (expanded) extras.forEach { feature ->
                DirectoryRow(feature.title, Modifier.testTag("feature-${feature.name}"), administrationOnly = !administration && feature.requiresAdministration) { onFeature(feature) }
            }
        }
    }
    if (matches("Account") || matches("Appearance")) CossPanel(inset = 14.dp) {
        if (matches("Account")) DirectoryRow(stringResource(R.string.row_account), onClick = account ?: onConnections)
        if (matches("Appearance")) DirectoryRow(stringResource(R.string.cd_appearance), onClick = appearance)
    }
}

@Composable internal fun DirectoryRow(title: String, modifier: Modifier = Modifier, administrationOnly: Boolean = false, onClick: () -> Unit) {
    Row(modifier.fillMaxWidth().motionClickable(onClick = onClick).heightIn(min = 48.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        if (administrationOnly) Text(stringResource(R.string.admin_badge), Modifier.padding(end = 8.dp), color = Muted, style = MaterialTheme.typography.labelSmall)
        Icon(Icons.AutoMirrored.Outlined.ArrowForward, "Open $title", Modifier.size(18.dp), tint = Muted)
    }
}
