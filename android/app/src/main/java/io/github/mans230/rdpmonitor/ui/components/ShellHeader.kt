package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.ui.theme.*
import java.text.DateFormat
import java.util.Date

/** One exclusive connection state for the shell header. */
fun serverStatus(demo: Boolean, connected: Boolean, readingsStale: Boolean, readingsPaused: Boolean): String = when {
    demo -> "Sample data"
    connected && readingsStale -> "Stale"
    readingsPaused -> "Readings paused"
    connected -> "Connected"
    else -> "Disconnected"
}

/** State first so the header still reads the connection before the newest sample time. */
fun serverCaption(status: String, capturedAt: Long?): String =
    if (capturedAt == null) status else "$status · ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(capturedAt))}"

/**
 * The whole shell header: the selected server with its connection state, then the appearance
 * controls and the single refresh affordance, in one row that never repeats below.
 * A null [name] is a page that already lists the servers, so no selector is drawn there.
 */
@Composable fun ShellTopBar(name: String?, status: String, caption: String, modifier: Modifier = Modifier,
    onServers: () -> Unit = {}, serverEnabled: Boolean = true, onBack: (() -> Unit)? = null,
    onAccount: (() -> Unit)? = null, accountEnabled: Boolean = true,
    onRefresh: (() -> Unit)? = null, refreshEnabled: Boolean = true,
    onSearch: (() -> Unit)? = null) {
    // At 200% text the header keeps one primary action plus overflow, so the server title and
    // refresh stay reachable instead of collapsing behind repeated icon buttons.
    val compact = LocalDensity.current.fontScale > 1.6f
    Box(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().testTag("shell-top-bar"), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            onBack?.let { ShellIconButton(Icons.AutoMirrored.Outlined.ArrowBack, "Go back", "shell-back", it) }
            if (name != null) ServerSelector(name, status, caption, Modifier.weight(1f), serverEnabled, onServers)
            else Box(Modifier.weight(1f))
            if (compact) {
                onRefresh?.let { ShellIconButton(Icons.Outlined.Refresh, "Refresh readings", "shell-refresh", it, refreshEnabled) }
                ShellOverflow(onAccount, accountEnabled, onSearch, serverEnabled)
            } else {
                onSearch?.let { ShellIconButton(Icons.Outlined.Search, "Search this server", "shell-search", it, serverEnabled) }
                onAccount?.let { ShellIconButton(Icons.Outlined.AccountCircle, "Account", "shell-account", it, accountEnabled) }
                ShellIconButton(if (LocalDarkAppearance.current) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                    "Toggle theme", "shell-theme", LocalToggleAppearance.current, framed = true)
                onRefresh?.let { ShellIconButton(Icons.Outlined.Refresh, "Refresh readings", "shell-refresh", it, refreshEnabled) }
            }
        }
    }
}

@Composable private fun ShellOverflow(onAccount: (() -> Unit)?, accountEnabled: Boolean,
    onSearch: (() -> Unit)? = null, searchEnabled: Boolean = true) {
    var expanded by remember { mutableStateOf(false) }
    val toggle = LocalToggleAppearance.current
    val dark = LocalDarkAppearance.current
    Box {
        MotionIconButton(onClick = { expanded = true }, modifier = Modifier.size(48.dp).testTag("shell-overflow")) {
            Icon(Icons.Outlined.MoreVert, "More header actions")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, containerColor = Panel) {
            onSearch?.let { search ->
                DropdownMenuItem(text = { Text("Search this server") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    enabled = searchEnabled, modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { expanded = false; search() })
            }
            onAccount?.let { account ->
                DropdownMenuItem(text = { Text("Account") }, leadingIcon = { Icon(Icons.Outlined.AccountCircle, null) },
                    enabled = accountEnabled, modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { expanded = false; account() })
            }
            DropdownMenuItem(text = { Text("Toggle theme") },
                leadingIcon = { Icon(if (dark) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, null) },
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = { expanded = false; toggle() })
        }
    }
}

@Composable private fun ShellIconButton(icon: ImageVector, label: String, tag: String, onClick: () -> Unit,
    enabled: Boolean = true, framed: Boolean = false) {
    val button: @Composable () -> Unit = {
        MotionIconButton(onClick, modifier = Modifier.size(48.dp).testTag(tag), enabled = enabled) { Icon(icon, label) }
    }
    if (framed) Surface(shape = RoundedCornerShape(LiquidRadius.Pill), color = Tray, border = BorderStroke(1.dp, Rule)) { button() } else button()
}

/** Tapping the selector opens the saved servers; its accessible name carries name and state. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable private fun ServerSelector(name: String, status: String, caption: String, modifier: Modifier,
    enabled: Boolean, onClick: () -> Unit) {
    Row(modifier.fillMaxWidth().testTag("shell-server")
        .semantics { contentDescription = "Server connections"; stateDescription = "$name \u00b7 $caption" }
        .motionClickable(enabled = enabled, onClick = onClick).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(name, style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFont, fontSize = 11.sp), color = Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 7.sp, maxFontSize = 11.sp))
            Text(caption, style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp), color = Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 7.sp, maxFontSize = 10.sp))
        }
        Box(Modifier.size(20.dp).semantics { contentDescription = "Connection status: $status" }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(7.dp).background(if (status == "Connected") Color(0xFF6FC79A) else Accent, RoundedCornerShape(LiquidRadius.Pill)))
        }
    }
}
