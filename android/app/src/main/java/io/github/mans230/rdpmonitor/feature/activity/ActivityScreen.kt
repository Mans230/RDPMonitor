package io.github.mans230.rdpmonitor.feature.activity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*

@Composable fun ActivityScreen(snapshot: Snapshot, incidents: List<Incident>, onStop: ((ProcessRow) -> Unit)? = null, processesOnly: Boolean = false, onStopMany: ((List<ProcessRow>) -> Unit)? = null, eventsHeader: @Composable () -> Unit = {},
    loadAppHistory: (suspend (String) -> DataResult<List<AppHistoryPoint>>)? = null, loadAppIcon: (suspend (String) -> String?)? = null) {
    var section by rememberSaveable(processesOnly) { mutableIntStateOf(if (processesOnly) 2 else 0) }
    PageTitle(if (processesOnly) "Processes" else "Activity", "Recorded server events and current process readings.")
    CossSegments(listOf("Events", "Apps", "Processes"), section, { section = it }, Modifier.fillMaxWidth())
    Column(pageMotion(section, fade = false), verticalArrangement = Arrangement.spacedBy(PageStackGap)) {
        if (section == 0) {
            eventsHeader()
            CossPanel(inset = 14.dp) {
                Text("Recent activity", style = MaterialTheme.typography.titleMedium)
                if (incidents.isEmpty()) Text("No recorded activity was returned for this server.", color = Muted)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) { itemsIndexed(incidents) { i, incident ->
                    if (i > 0) HorizontalDivider(color = Rule)
                    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(incident.title, color = if (incident.needsAttention) Warning else MaterialTheme.colorScheme.onSurface)
                            Text(incident.detail, color = Muted, style = MaterialTheme.typography.bodyMedium)
                        Text(incident.age, color = Muted, style = MaterialTheme.typography.bodyMedium)
                    }
                } }
            }
        } else if (section == 1) RunningApps(snapshot, loadHistory = loadAppHistory, loadIcon = loadAppIcon)
        else ProcessWorkspace(snapshot, onStop, onStopMany)
    }
}
