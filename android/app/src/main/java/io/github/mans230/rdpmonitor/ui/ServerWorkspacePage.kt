package io.github.mans230.rdpmonitor.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.AppState
import io.github.mans230.rdpmonitor.RdpViewModel
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*

@Composable fun WorkspaceLink(title: String, onClick: () -> Unit, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).motionClickable(enabled = enabled, onClick = onClick),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Icon(CossIcons.ArrowRight, null, Modifier.size(18.dp), tint = Muted)
    }
}

@Composable fun AccountContent(name: String, email: String, local: Boolean, onServers: () -> Unit, onSignOut: () -> Unit) {
    PageTitle(stringResource(R.string.page_account), "")
    CossFrame(stringResource(R.string.frame_your_account)) { CossPanel {
        Text(if (local) stringResource(R.string.account_this_device) else name.ifBlank { stringResource(R.string.account_google) }, style = MaterialTheme.typography.titleMedium)
        if (email.isNotBlank()) Text(email, color = Muted)
        WorkspaceLink(stringResource(R.string.action_server_connections), onServers)
        val appearance = appearanceAction()
        WorkspaceLink(stringResource(R.string.cd_appearance), appearance)
    } }
    Spacer(Modifier.height(18.dp))
    CossFrame(stringResource(R.string.frame_app_access)) { CossPanel {
        CossOutlinedButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_sign_out)) }
    } }
}

@Composable fun ServerWorkspaceContent(state: AppState, model: RdpViewModel,
    onAdd: () -> Unit, onReconnect: (ServerProfile) -> Unit) {
    val available = !state.busy && !state.actionBusy
    var inspected by remember { mutableStateOf<ServerProfile?>(null) }
    var removing by remember { mutableStateOf<ServerProfile?>(null) }
    var disconnecting by remember { mutableStateOf(false) }
    PageTitle(stringResource(R.string.action_server_connections), "")
    Spacer(Modifier.height(18.dp))
    CossFrame(stringResource(R.string.frame_your_servers), headerActions = { CossOutlinedButton(onClick = onAdd, enabled = available) { Text(stringResource(R.string.action_add_server)) } }) { CossPanel {
        if (state.profiles.isEmpty()) Text(stringResource(R.string.servers_empty), color = Muted)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).testTag("saved-servers-list")) { items(state.profiles, key = { it.id }) { server ->
            Row(Modifier.fillMaxWidth().testTag("server-${server.id}").heightIn(min = 56.dp).motionClickable(enabled = available) { inspected = server },
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(server.name)
                    Text(server.origin.removePrefix("https://"), color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                Icon(CossIcons.ArrowRight, stringResource(R.string.cd_server_settings_for, server.name), Modifier.size(18.dp))
            }
        } }
    } }
    state.selected?.takeIf { current -> state.profiles.any { it.id == current.id } }?.let { server ->
        Spacer(Modifier.height(18.dp))
        CossFrame(stringResource(R.string.frame_selected_connection)) { CossPanel {
            MetricRow(stringResource(R.string.field_server), server.name)
            MetricRow(stringResource(R.string.field_state), if (state.connected) stringResource(R.string.status_connected) else if (state.busy) stringResource(R.string.status_connecting) else stringResource(R.string.status_disconnected))
            CossOutlinedButton(onClick = { onReconnect(server) }, enabled = available) { Text(stringResource(R.string.action_reconnect)) }
            CossOutlinedButton(onClick = { disconnecting = true }, enabled = available && state.connected) { Text(stringResource(R.string.action_disconnect)) }
        } }
    }
    inspected?.let { server ->
        CossDialog(onDismissRequest = { inspected = null }, title = { Text(server.name) }, text = {
            Text(server.origin, color = Muted)
            WorkspaceLink(stringResource(R.string.action_reconnect), { inspected = null; onReconnect(server) }, available)
            if (state.connected && state.selected?.id == server.id) WorkspaceLink(stringResource(R.string.action_disconnect), { inspected = null; disconnecting = true }, available)
            WorkspaceLink(stringResource(R.string.remove_saved_server), { inspected = null; removing = server }, available)
        }, confirmButton = { CossOutlinedButton(onClick = { inspected = null }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_done)) } })
    }
    removing?.let { server -> CossDialog(onDismissRequest = { removing = null }, title = { Text(stringResource(R.string.remove_server_title, server.name)) },
        text = { Text(stringResource(R.string.remove_server_body)) },
        confirmButton = { CossButton(onClick = { model.remove(server); removing = null }, enabled = available, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_remove_server)) } },
        dismissButton = { CossOutlinedButton(onClick = { removing = null }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) } }) }
    if (disconnecting) CossDialog(onDismissRequest = { disconnecting = false }, title = { Text(stringResource(R.string.disconnect_server_title, state.selected?.name.orEmpty())) },
        text = { Text(stringResource(R.string.disconnect_server_body)) },
        confirmButton = { CossButton(onClick = { model.disconnect(); disconnecting = false }, enabled = available, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_disconnect)) } },
        dismissButton = { CossOutlinedButton(onClick = { disconnecting = false }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) } })
}
