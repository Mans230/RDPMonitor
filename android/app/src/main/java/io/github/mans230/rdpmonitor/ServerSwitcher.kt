package io.github.mans230.rdpmonitor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal fun MachineDirectory.resumeServer(last: String?): String? =
    machines.firstOrNull { it.id == last }?.id ?: machines.singleOrNull()?.id

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerSwitcher(directory: MachineDirectory?, selected: String, error: String?,
                            choose: (String) -> Unit, add: () -> Unit, dismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Switch server", style = MaterialTheme.typography.headlineSmall)
            directory?.account?.takeIf { it.isNotBlank() }?.let { Text(it) }
            if (error != null) Text(error)
            else if (directory == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(directory?.machines.orEmpty(), key = { it.id }) { server ->
                    val active = server.id == selected
                    ListItem(
                        headlineContent = { Text(server.name) },
                        supportingContent = { Text(if (server.online) "Online" else "No fresh reading") },
                        trailingContent = { RadioButton(active, onClick = null) },
                        modifier = Modifier.selectable(active, role = Role.RadioButton) { choose(server.id) }
                    )
                }
            }
            Button(onClick = add, modifier = Modifier.fillMaxWidth()) { Text("Add server") }
        }
    }
}
