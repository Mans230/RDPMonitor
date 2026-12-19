package io.github.mans230.rdpmonitor.feature.search

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import io.github.mans230.rdpmonitor.AppState
import io.github.mans230.rdpmonitor.core.model.SearchHit
import io.github.mans230.rdpmonitor.core.model.SearchKind
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import java.text.DateFormat
import java.util.Date

internal fun searchEventTime(at: Double?): String? = at?.takeIf { it > 0 }?.let {
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date((it * 1000).toLong()))
}

/** One honest line under a group heading; never claims a bounded page is everything found. */
internal fun searchGroupCount(group: SearchGroup): String = when {
    !group.available -> "unavailable"
    group.hits.isEmpty() -> "none"
    group.total > group.hits.size -> "${group.hits.size} of ${group.total}"
    group.truncated -> "first ${group.hits.size}"
    else -> group.hits.size.toString()
}

internal fun searchHitSummary(hit: SearchHit): String = when (hit.kind) {
    SearchKind.Process -> listOfNotNull(hit.detail.takeIf { it.isNotBlank() },
        hit.cpu?.let { "CPU ${percent(it)}" }, hit.memoryBytes?.let { bytes(it) }).joinToString(" · ")
    SearchKind.App -> listOfNotNull(hit.cpu?.let { "CPU ${percent(it)}" },
        hit.memoryBytes?.let { bytes(it) }, hit.detail.takeIf { it.isNotBlank() }).joinToString(" · ")
    SearchKind.File -> listOfNotNull(
        if (hit.folder) "Folder" else hit.sizeBytes?.let { bytes(it) } ?: "Size unavailable",
        "/${hit.path.orEmpty()}").joinToString(" · ")
    SearchKind.Event -> listOfNotNull(searchEventTime(hit.eventAt),
        hit.detail.takeIf { it.isNotBlank() }).joinToString(" · ")
}

/**
 * One search surface for the selected server. The field is debounced by the view model; this
 * screen only renders the state it is handed, including disconnected, too-short, searching,
 * partial and empty states.
 */
@Composable
internal fun SearchScreen(state: AppState, search: SearchUiState, onQueryChange: (String) -> Unit,
    onRecent: (String) -> Unit, onClear: () -> Unit, onOpen: (SearchHit) -> Unit) {
    val availability = searchAvailability(state.connected, state.demo)
    val serverName = state.selected?.name ?: state.snapshot?.host ?: "this server"
    var restored by rememberSaveable { mutableStateOf(search.query) }
    LaunchedEffect(search.query) { restored = search.query }
    LaunchedEffect(Unit) { if (restored != search.query) onQueryChange(restored) }
    LaunchedEffect(availability, search.query) {
        if (availability != SearchAvailability.Disconnected && search.results == null &&
            !search.loading && searchQueryUsable(normalizedSearchQuery(search.query)))
            onQueryChange(search.query)
    }
    PageTitle("Search", "Processes, apps, server files and activity for $serverName.")
    if (availability == SearchAvailability.Disconnected) {
        Notice("Search is unavailable while disconnected. Reconnect to $serverName to search its processes, apps, files and activity.", true)
    } else if (availability == SearchAvailability.Preview) {
        Notice("Preview search uses the sample process and app list on this device. Files and recorded activity need a live server.")
    }
    CossFrame("Find on this server", "One search covers every surface the connection allows.") {
        CossPanel(inset = 14.dp) {
            CossField("Search processes, apps, files and activity", search.query, onQueryChange,
                enabled = availability != SearchAvailability.Disconnected,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.testTag("search-field"))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (search.query.isBlank()) "Type at least $SEARCH_MIN_CHARS characters." else
                    "Searches this server only.", color = Muted, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f))
                if (search.query.isNotBlank()) CossTextButton(onClick = onClear) { Text("Clear") }
            }
        }
        if (search.query.isBlank() && search.recent.isNotEmpty()) {
            CossPanel(inset = 14.dp) {
                Text("Recent searches", style = MaterialTheme.typography.titleMedium)
                Text("Kept only on this phone, newest first, up to $RECENT_SEARCH_LIMIT.", color = Muted,
                    style = MaterialTheme.typography.bodySmall)
                search.recent.forEachIndexed { index, term ->
                    CossTextButton(onClick = { onRecent(term) },
                        modifier = Modifier.fillMaxWidth().testTag("recent-search-$index")) {
                        Text(term, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (availability != SearchAvailability.Disconnected) {
            CossPanel(inset = 14.dp) {
                when {
                    search.tooShort -> Text("Type at least $SEARCH_MIN_CHARS characters to search.", color = Muted)
                    search.loading -> {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.testTag("search-progress")) {
                            CircularProgressIndicator(Modifier.size(18.dp), color = Signal, strokeWidth = 2.dp)
                            Text("Searching processes, apps, files and activity…")
                        }
                    }
                    search.results == null -> Text("Results appear here as you type.", color = Muted)
                    else -> Unit
                }
                search.serverError?.let { Notice(it, true) }
                val results = search.results
                if (results != null && !search.loading) {
                    if (results.isEmpty && results.groups.none { it.error != null || !it.available }) {
                        Text("No matches for \u201C${results.query}\u201D in processes, apps, files or activity.", color = Muted)
                    }
                    results.groups.forEach { group ->
                        if (group.hits.isNotEmpty() || group.error != null || !group.available) {
                            SearchGroupBlock(group, onOpen)
                        }
                    }
                    if (!results.serverResponded && availability == SearchAvailability.Preview) {
                        Text("Files and recorded activity were not searched in preview.", color = Muted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    if (availability == SearchAvailability.Preview) {
        Text("Preview results come from sample data and never from a server.", color = Muted,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SearchGroupBlock(group: SearchGroup, onOpen: (SearchHit) -> Unit) {
    HorizontalDivider(color = Rule)
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(group.kind.label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        Text(searchGroupCount(group), color = Muted, style = MaterialTheme.typography.bodySmall)
    }
    group.error?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
    if (!group.available && group.error == null) {
        Text("This connection cannot search ${group.kind.label.lowercase()}.", color = Muted,
            style = MaterialTheme.typography.bodySmall)
    }
    group.hits.forEachIndexed { index, hit ->
        Column(Modifier.fillMaxWidth().motionClickable { onOpen(hit) }
            .padding(vertical = 10.dp).testTag("search-hit-${hit.kind.name.lowercase()}-$index"),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(hit.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium)
            Text(searchHitSummary(hit), color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (group.truncated && group.hits.isNotEmpty()) {
        Text(if (group.total > group.hits.size)
            "Showing ${group.hits.size} of ${group.total} matches. Refine the search to narrow this list."
            else "Showing the first ${group.hits.size} matches; more may exist. Refine the search.",
            color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}
