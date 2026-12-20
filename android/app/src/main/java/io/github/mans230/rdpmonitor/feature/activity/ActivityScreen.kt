package io.github.mans230.rdpmonitor.feature.activity

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.feature.search.searchEventTime
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*

@Composable fun ActivityScreen(snapshot: Snapshot, incidents: List<Incident>, onStop: ((ProcessRow) -> Unit)? = null, processesOnly: Boolean = false, onStopMany: ((List<ProcessRow>) -> Unit)? = null, eventsHeader: @Composable () -> Unit = {},
    loadAppHistory: (suspend (String) -> DataResult<List<AppHistoryPoint>>)? = null, loadAppIcon: (suspend (String) -> String?)? = null, demo: Boolean = false,
    focus: SearchHit? = null, onFocusConsumed: () -> Unit = {}) {
    var section by rememberSaveable(processesOnly) { mutableIntStateOf(if (processesOnly) 2 else 0) }
    var target by remember { mutableStateOf<SearchHit?>(null) }
    var focusedEvent by remember { mutableStateOf<SearchHit?>(null) }
    LaunchedEffect(focus) {
        val hit = focus ?: return@LaunchedEffect
        when (hit.kind) {
            SearchKind.Process -> { section = 2; target = hit }
            SearchKind.App -> { section = 1; target = hit }
            SearchKind.Event -> { section = 0; focusedEvent = hit }
            SearchKind.File -> Unit
        }
        onFocusConsumed()
    }
    PageTitle(if (processesOnly) "Processes" else "Activity", "Recorded server events and current process readings.")
    if (demo) SampleDataChip()
    CossSegments(listOf("Events", "Apps", "Processes"), section, { section = it }, Modifier.fillMaxWidth().staggered(0))
    Column(pageMotion(section, fade = false, ordinal = section), verticalArrangement = Arrangement.spacedBy(PageStackGap)) {
        if (section == 0) {
            eventsHeader()
            RecentActivity(incidents)
        } else if (section == 1) RunningApps(snapshot, loadHistory = loadAppHistory, loadIcon = loadAppIcon,
            focus = target?.takeIf { it.kind == SearchKind.App }, onEnd = onStopMany)
        else ProcessWorkspace(snapshot, onStop, onStopMany, focus = target?.takeIf { it.kind == SearchKind.Process })
    }
    focusedEvent?.let { event ->
        CossDialog(onDismissRequest = { focusedEvent = null }, title = { Text(event.title) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Recorded activity", color = Muted)
                Text(searchEventTime(event.eventAt) ?: "Time unavailable", color = Muted)
                if (event.detail.isNotBlank()) Text(event.detail)
                if (event.eventNeedsAttention) Text("This event needs attention.", color = Warning)
            }
        }, confirmButton = {
            CossOutlinedButton(onClick = { focusedEvent = null }, modifier = Modifier.fillMaxWidth()) { Text("Done") }
        })
    }
}

@Composable internal fun RecentActivity(incidents: List<Incident>) {
    CossPanel(Modifier.staggered(1), inset = 14.dp) {
        Text("Recent activity", style = MaterialTheme.typography.titleMedium)
        if (incidents.isEmpty()) Text("No recorded activity was returned for this server.", color = Muted)
        Column(Modifier.fillMaxWidth().testTag("activity-events-list")) {
            incidents.forEachIndexed { i, event ->
                if (i > 0) HorizontalDivider(color = Rule)
                Column(Modifier.fillMaxWidth().staggered(i, maxIndex = 7).padding(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(event.title, Modifier.fillMaxWidth(), color = if (event.needsAttention) Warning else Signal,
                        style = MaterialTheme.typography.titleMedium)
                    if (event.detail.isNotBlank()) {
                        Text(event.detail, Modifier.fillMaxWidth(), color = Muted, style = MaterialTheme.typography.bodyMedium)
                    }
                    Text(event.age, Modifier.fillMaxWidth(), color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
