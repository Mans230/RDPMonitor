package io.github.mans230.rdpmonitor

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.mans230.rdpmonitor.ui.theme.*

@Composable
private fun WorkspaceDialog(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = MaterialTheme.shapes.large, color = Panel) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                content()
            }
        }
    }
}

@Composable
internal fun WorkspaceLayoutDialog(layout: WorkspaceLayout, dismiss: () -> Unit, save: (WorkspaceLayout) -> Unit) {
    var draft by remember { mutableStateOf(layout) }
    WorkspaceDialog("Customize layout", dismiss) {
        Text("Choose sections and move them into reading order.", color = Muted)
        draft.order.forEachIndexed { index, section ->
            val shown = section !in draft.hidden
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(shown, onCheckedChange = { show ->
                    draft = draft.copy(hidden = if (show) draft.hidden - section else draft.hidden + section)
                }, enabled = !shown || draft.hidden.size < draft.order.size - 1,
                    modifier = Modifier.semantics { contentDescription = "Show ${section.title}" })
                Text(section.title, Modifier.weight(1f))
                IconButton(onClick = { draft = draft.move(section, -1) }, enabled = index > 0) {
                    Icon(Icons.Outlined.KeyboardArrowUp, "Move ${section.title} up")
                }
                IconButton(onClick = { draft = draft.move(section, 1) }, enabled = index < draft.order.lastIndex) {
                    Icon(Icons.Outlined.KeyboardArrowDown, "Move ${section.title} down")
                }
            }
        }
        Text("Rows per incident and event section", style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (1..5).forEach { count ->
                FilterChip(draft.rows == count, { draft = draft.copy(rows = count) }, label = { Text("$count") })
            }
        }
        TextButton(onClick = { draft = WorkspaceLayout(favorites = layout.favorites) }) { Text("Reset layout") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = dismiss) { Text("Cancel") }
            Button(onClick = { save(draft.copy(favorites = layout.favorites)) },
                colors = ButtonDefaults.buttonColors(containerColor = AccentFill, contentColor = OnAccent)) {
                Text("Apply layout")
            }
        }
    }
}

@Composable
internal fun WorkspaceFavoriteDialog(
    target: WorkspaceTarget, health: GoogleHealth, layout: WorkspaceLayout,
    dismiss: () -> Unit, save: (String?) -> Unit
) {
    val existing = layout.favorites.find { it.target == target }
    var name by remember(target) { mutableStateOf(existing?.name.orEmpty()) }
    val full = existing == null && layout.favorites.size >= workspaceFavoriteLimit
    val duplicate = layout.favorites.any { it.target != target && it.name.equals(name.trim(), ignoreCase = true) }
    WorkspaceDialog(if (existing == null) "New shortcut" else "Edit shortcut", dismiss) {
        Text(target.description(health), color = Muted)
        if (full) {
            Text("Remove a shortcut before adding another. You can save up to $workspaceFavoriteLimit.", color = Warning)
        } else {
            OutlinedTextField(name, { name = it.filterNot(Char::isISOControl).take(workspaceNameLimit) },
                Modifier.fillMaxWidth(), singleLine = true, label = { Text("Shortcut name") },
                isError = duplicate, supportingText = {
                    Text(if (duplicate) "Choose a different name." else "Saved on this device until sign-out.")
                })
        }
        if (existing != null) TextButton(onClick = { save(null) }) {
            Text("Remove shortcut", color = MaterialTheme.colorScheme.error)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = dismiss) { Text("Cancel") }
            if (!full) Button(onClick = { save(name.trim()) }, enabled = name.isNotBlank() && !duplicate,
                colors = ButtonDefaults.buttonColors(containerColor = AccentFill, contentColor = OnAccent)) {
                Text("Save shortcut")
            }
        }
    }
}

internal fun workspaceChooser(preview: String): Intent {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, preview)
    return Intent.createChooser(send, "Share diagnostics")
}

@Composable
internal fun WorkspaceDiagnosticsDialog(preview: String, dismiss: () -> Unit) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    WorkspaceDialog("Diagnostics preview", dismiss) {
        Text("Only the text below will be shared. VM names, identifiers and account details are excluded.", color = Muted)
        Surface(shape = MaterialTheme.shapes.medium, color = Tray) {
            Text(preview, Modifier.fillMaxWidth().padding(14.dp), style = MaterialTheme.typography.bodyLarge)
        }
        if (failed) Text("Sharing is unavailable on this device.", color = Warning)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = dismiss) { Text("Cancel") }
            Button(onClick = {
                try {
                    context.startActivity(workspaceChooser(preview))
                    dismiss()
                } catch (_: ActivityNotFoundException) {
                    failed = true
                } catch (_: SecurityException) {
                    failed = true
                }
            }, colors = ButtonDefaults.buttonColors(containerColor = AccentFill, contentColor = OnAccent)) {
                Text("Share diagnostics")
            }
        }
    }
}
