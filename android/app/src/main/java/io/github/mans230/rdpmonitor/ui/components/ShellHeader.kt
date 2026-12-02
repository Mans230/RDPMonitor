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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.ui.theme.*
import java.text.DateFormat
import java.util.Date

/** One exclusive connection state for the shell header. */
@Composable fun serverStatus(demo: Boolean, connected: Boolean, readingsStale: Boolean, readingsPaused: Boolean): String = when {
    demo -> stringResource(R.string.status_sample_data)
    connected && readingsStale -> stringResource(R.string.status_stale)
    readingsPaused -> stringResource(R.string.status_readings_paused)
    connected -> stringResource(R.string.status_connected)
    else -> stringResource(R.string.status_disconnected)
}

/** State first so the header still reads the connection before the newest sample time. */
@Composable fun serverCaption(status: String, capturedAt: Long?): String =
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
    Row(modifier.fillMaxWidth().testTag("shell-top-bar"), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        onBack?.let { ShellIconButton(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.cd_go_back), "shell-back", it) }
        if (name != null) ServerSelector(name, status, caption, Modifier.weight(1f), serverEnabled, onServers)
        else Box(Modifier.weight(1f))
        onAccount?.let { ShellIconButton(Icons.Outlined.AccountCircle, stringResource(R.string.cd_account), "shell-account", it, accountEnabled) }
        ShellIconButton(if (LocalDarkAppearance.current) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
            stringResource(R.string.cd_toggle_theme), "shell-theme", LocalToggleAppearance.current, framed = true)
        ShellIconButton(Icons.Outlined.Tune, stringResource(R.string.cd_appearance), "shell-appearance", appearanceAction(), framed = true)
        onRefresh?.let { ShellIconButton(Icons.Outlined.Refresh, stringResource(R.string.cd_refresh_readings), "shell-refresh", it, refreshEnabled) }
    }
}

@Composable private fun ShellIconButton(icon: ImageVector, label: String, tag: String, onClick: () -> Unit,
    enabled: Boolean = true, framed: Boolean = false) {
    val button: @Composable () -> Unit = {
        MotionIconButton(onClick, modifier = Modifier.size(44.dp).testTag(tag), enabled = enabled) { Icon(icon, label) }
    }
    if (framed) Surface(shape = RoundedCornerShape(6.dp), color = Tray, border = BorderStroke(1.dp, Rule)) { button() } else button()
}

/** Tapping the selector opens the saved servers; its accessible name carries name and state. */
@Composable private fun ServerSelector(name: String, status: String, caption: String, modifier: Modifier,
    enabled: Boolean, onClick: () -> Unit) {
    val selectorDescription = stringResource(R.string.cd_server_connections)
    BoxWithConstraints(modifier) {
        val compact = maxWidth < 140.dp
        GlassSurface(Modifier.fillMaxWidth(), radius = 24.dp, blur = 12.dp) {
            Row(Modifier.fillMaxWidth().testTag("shell-server")
                .semantics { contentDescription = selectorDescription; stateDescription = "$name · $caption" }
                .motionClickable(enabled = enabled, onClick = onClick)
                .heightIn(min = 48.dp).padding(horizontal = if (compact) 6.dp else 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!compact) Icon(CossIcons.Server, null, Modifier.size(17.dp), tint = Signal)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (status == stringResource(R.string.status_connected)) Box(Modifier.size(5.dp).background(Color(0xFF249259), RoundedCornerShape(50)))
                        Text(caption, style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = Muted,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!compact) Icon(Icons.Outlined.ChevronRight, null, Modifier.size(15.dp), tint = Muted)
            }
        }
    }
}
