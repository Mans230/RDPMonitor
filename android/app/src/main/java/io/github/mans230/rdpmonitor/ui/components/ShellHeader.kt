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
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
    onRefresh: (() -> Unit)? = null, refreshEnabled: Boolean = true) {
    Box(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().testTag("shell-top-bar"), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            onBack?.let { ShellIconButton(Icons.AutoMirrored.Outlined.ArrowBack, "Go back", "shell-back", it) }
            if (name != null) ServerSelector(name, status, caption, Modifier.weight(1f), serverEnabled, onServers)
            else Box(Modifier.weight(1f))
            onAccount?.let { ShellIconButton(Icons.Outlined.AccountCircle, "Account", "shell-account", it, accountEnabled) }
            ShellIconButton(if (LocalDarkAppearance.current) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                "Toggle theme", "shell-theme", LocalToggleAppearance.current, framed = true)
            onRefresh?.let { ShellIconButton(Icons.Outlined.Refresh, "Refresh readings", "shell-refresh", it, refreshEnabled) }
        }
    }
}

@Composable private fun ShellIconButton(icon: ImageVector, label: String, tag: String, onClick: () -> Unit,
    enabled: Boolean = true, framed: Boolean = false) {
    val button: @Composable () -> Unit = {
        MotionIconButton(onClick, modifier = Modifier.size(44.dp).testTag(tag), enabled = enabled) { Icon(icon, label) }
    }
    if (framed) Surface(shape = RoundedCornerShape(50.dp), color = Tray, border = BorderStroke(1.dp, Rule)) { button() } else button()
}

/** Tapping the selector opens the saved servers; its accessible name carries name and state. */
@Composable private fun ServerSelector(name: String, status: String, caption: String, modifier: Modifier,
    enabled: Boolean, onClick: () -> Unit) {
    Row(modifier.fillMaxWidth().testTag("shell-server")
        .semantics { contentDescription = "Server connections"; stateDescription = "$name \u00b7 $caption" }
        .motionClickable(enabled = enabled, onClick = onClick).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(name, style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFont, fontSize = 11.sp), color = Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(caption, style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp), color = Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Surface(shape = RoundedCornerShape(50.dp), color = Tray, border = BorderStroke(1.dp, Rule)) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(5.dp).background(if (status == "Connected") Color(0xFF6FC79A) else Accent, RoundedCornerShape(50)))
                Text(status, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp))
            }
        }
    }
}
