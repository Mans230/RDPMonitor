package io.github.mans230.rdpmonitor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.coroutines.delay

@Composable
internal fun GoogleWorkspace(
    health: GoogleHealth, token: String, latencyMs: Long?, go: (String, String?) -> Unit,
    back: () -> Unit, refresh: () -> Unit, options: @Composable () -> Unit
) {
    val context = LocalContext.current.applicationContext
    key(token) {
        val store = remember { GoogleWorkspaceStore(context, token) }
        var layout by remember { mutableStateOf(store.load()) }
        var saveFailed by remember { mutableStateOf(false) }
        val visible = remember(health, layout) {
            layout.copy(favorites = layout.favorites.filter { it.target.available(health) })
        }
        fun update(next: WorkspaceLayout) {
            layout = next
            saveFailed = !store.save(next)
        }

        // Do not put search text, VM identifiers, drafts or preview content in a saved-state bundle.
        var query by remember { mutableStateOf("") }
        var selection by remember { mutableStateOf<String?>(null) }
        val machines = remember(health) { health.machines.values.sortedByDescending { it.favorite } }
        val selected = selection?.let { health.machines[it] } ?: machines.firstOrNull()?.takeIf { selection == null }
        var wall by rememberSaveable { mutableStateOf(false) }
        var customizing by rememberSaveable { mutableStateOf(false) }
        var editing by remember { mutableStateOf<WorkspaceTarget?>(null) }
        var preview by remember { mutableStateOf<String?>(null) }
        val open: (WorkspaceTarget) -> Unit = { target ->
            if (target.available(health)) go(target.tool.action, target.vm)
        }
        val leave = {
            when {
                wall -> wall = false
                query.isNotEmpty() -> query = ""
                else -> back()
            }
        }
        BackHandler(onBack = leave)
        Surface(Modifier.fillMaxSize(), color = Ground) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = if (wall) 1920.dp else 1280.dp).fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (wall) {
                            TextButton(onClick = leave) { Text("Exit wall display") }
                        } else {
                            IconButton(onClick = back) {
                                Icon(Icons.Outlined.Home, "My VMs")
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (!wall) {
                            IconButton(onClick = { customizing = true }) {
                                Icon(Icons.Outlined.Tune, "Customize layout")
                            }
                            IconButton(onClick = { preview = health.workspaceDiagnostics(latencyMs, workspaceNow()) }) {
                                Icon(Icons.Outlined.Share, "Preview diagnostics")
                            }
                            IconButton(onClick = { wall = true }) {
                                Icon(Icons.Outlined.Tv, "Wall display")
                            }
                        }
                        IconButton(onClick = refresh) { Icon(Icons.Outlined.Refresh, "Refresh workspace") }
                    }
                    if (wall) {
                        WorkspaceWall(health, latencyMs, machines)
                    } else {
                        WorkspaceBoard(health, latencyMs, visible, saveFailed, machines, selected, { selection = it },
                            query, { query = it.take(100) }, open, { editing = it }, options)
                    }
                }
            }
        }
        if (customizing) WorkspaceLayoutDialog(visible, { customizing = false }) {
            update(it)
            customizing = false
        }
        editing?.let { target ->
            if (target.available(health)) {
                WorkspaceFavoriteDialog(target, health, visible, { editing = null }) { name ->
                    update(visible.withFavorite(target, name))
                    editing = null
                }
            } else LaunchedEffect(target) { editing = null }
        }
        preview?.let { WorkspaceDiagnosticsDialog(it) { preview = null } }
    }
}

private fun workspaceNow() = System.currentTimeMillis() / 1000L

@Composable
private fun WorkspaceStatus(health: GoogleHealth, latencyMs: Long?, wall: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var now by remember { mutableLongStateOf(workspaceNow()) }
    LaunchedEffect(lifecycle, health.now) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = workspaceNow()
                delay(5000L)
            }
        }
    }
    val machines = health.machines.values
    val online = machines.count { it.contact == Contact.ONLINE }
    val open = machines.sumOf { it.openCount.toLong() }
    val old = health.now <= 0 || now - health.now !in -5L..90L
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!wall) PageTitle("Workspace", "")
        Text("$online of ${machines.size} online   ·   $open open incidents",
            style = if (wall) MaterialTheme.typography.titleLarge.copy(fontSize = 30.sp, lineHeight = 36.sp)
                else MaterialTheme.typography.titleMedium)
        Text("Report · ${workspaceAge(health.now, now)}   ·   ${workspaceLatency(latencyMs)}",
            style = if (wall) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            color = if (old) Warning else Muted)
        if (old) Text("Current status is unconfirmed. Refresh to check.", color = Warning)
        if (machines.isEmpty()) Notice("No VMs in this report. Link a VM from My VMs or refresh.")
    }
}

@Composable
private fun WorkspaceBoard(
    health: GoogleHealth, latencyMs: Long?, layout: WorkspaceLayout, saveFailed: Boolean, machines: List<HealthVm>,
    selected: HealthVm?, select: (String) -> Unit, query: String, search: (String) -> Unit,
    open: (WorkspaceTarget) -> Unit, edit: (WorkspaceTarget) -> Unit, options: @Composable () -> Unit
) {
    val hits = remember(health, layout.favorites, query) { health.workspaceSearch(query, layout.favorites) }
    val minWidth = (292 * LocalDensity.current.fontScale.coerceIn(1f, 1.5f)).dp
    val full: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
    LazyVerticalGrid(GridCells.Adaptive(minWidth), Modifier.fillMaxSize().testTag("google-workspace"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item("status", span = full) { WorkspaceStatus(health, latencyMs, false) }
        item("search", span = full) {
            OutlinedTextField(query, search, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("workspace-search"),
                label = { Text("Search VMs, tags, incidents, events or tools") },
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { search("") }) {
                        Icon(Icons.Outlined.Close, "Clear search")
                    }
                })
        }
        if (saveFailed) item("error", span = full) {
            Notice("Changes are available for this visit only. Couldn’t save this layout.", warning = true)
        }
        if (query.isNotBlank()) {
            item("matches", span = full) {
                Text(if (hits.isEmpty()) "No matches in this report." else "${hits.size} results across all VMs",
                    color = Muted)
            }
            items(hits) { hit ->
                Surface(shape = MaterialTheme.shapes.medium, color = Panel) {
                    WorkspaceLink(hit, open, Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
                }
            }
        } else {
            if (machines.isNotEmpty()) item("switch", span = full) {
                Column {
                    Text("Active VM", Modifier.semantics { heading() }, style = MaterialTheme.typography.labelLarge)
                    LazyRow(Modifier.fillMaxWidth().testTag("workspace-switch"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        rowItems(machines, key = { it.id }) { vm ->
                            FilterChip(selected = selected?.id == vm.id, onClick = { select(vm.id) },
                                label = { Text(vm.name, Modifier.widthIn(max = 240.dp)) },
                                leadingIcon = if (vm.favorite) {
                                    { Icon(Icons.Outlined.Star, "Favorite VM", Modifier.size(18.dp)) }
                                } else null)
                        }
                    }
                    if (selected == null) Notice("The selected VM is no longer linked. Choose another VM.", true)
                }
            }
            items(layout.order.filter { it !in layout.hidden &&
                (selected != null || it !in setOf(WorkspaceSection.READING, WorkspaceSection.TOOLS)) },
                key = { it.name }) { section ->
                WorkspaceCard(section, health, selected, layout, open, edit)
            }
            item("options", span = full) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { options() }
            }
        }
    }
}

@Composable
private fun WorkspaceCard(
    section: WorkspaceSection, health: GoogleHealth, selected: HealthVm?, layout: WorkspaceLayout,
    open: (WorkspaceTarget) -> Unit, edit: (WorkspaceTarget) -> Unit
) {
    LiquidCard(inset = 16.dp, hero = section == WorkspaceSection.READING) {
        Text(section.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        when (section) {
            WorkspaceSection.READING -> selected?.let { vm ->
                WorkspaceReading(vm, false)
                OutlinedButton(onClick = { open(WorkspaceTarget(WorkspaceTool.DASHBOARD, vm.id)) },
                    modifier = Modifier.fillMaxWidth()) { Text("Open dashboard") }
            }
            WorkspaceSection.FAVORITES -> {
                if (layout.favorites.isEmpty()) Text("Tap the star beside a tool to name a shortcut for this device.", color = Muted)
                layout.favorites.forEach { favorite ->
                    WorkspaceLink(WorkspaceHit(favorite.name, favorite.target.description(health), favorite.target),
                        open, edit = edit, favorite = true)
                }
            }
            WorkspaceSection.TOOLS, WorkspaceSection.FLEET -> {
                val vm = if (section == WorkspaceSection.TOOLS) selected else null
                if (vm != null) Text(vm.name, color = Muted)
                health.workspaceTools(vm?.id).forEach { target ->
                    WorkspaceLink(WorkspaceHit(target.tool.label, "", target), open, edit = edit,
                        favorite = layout.favorites.any { it.target == target })
                }
            }
            WorkspaceSection.INCIDENTS, WorkspaceSection.EVENTS -> {
                val issues = section == WorkspaceSection.INCIDENTS
                val records = if (issues) health.incidents.filter { it.resolved == null }.mapNotNull { issue ->
                    health.machines[issue.vm]?.let { issue.workspaceHit(it) }
                } else health.events.mapNotNull { event ->
                    health.machines[event.vm]?.let { event.workspaceHit(it) }
                }
                if (records.isEmpty()) Text(if (issues) "No open incidents in this report." else "No events in this report.", color = Muted)
                records.take(layout.rows).forEach { WorkspaceLink(it, open) }
                TextButton(onClick = { open(WorkspaceTarget(WorkspaceTool.HEALTH)) }) { Text("View fleet health") }
            }
        }
    }
}

@Composable
private fun WorkspaceLink(
    hit: WorkspaceHit, open: (WorkspaceTarget) -> Unit, modifier: Modifier = Modifier,
    edit: ((WorkspaceTarget) -> Unit)? = null, favorite: Boolean = false
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(role = Role.Button) { open(hit.target) }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(hit.title, style = MaterialTheme.typography.bodyLarge)
                if (hit.detail.isNotEmpty()) Text(hit.detail, color = Muted, style = MaterialTheme.typography.bodyMedium)
            }
            if (edit == null) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = Muted)
        }
        if (edit != null) IconButton(onClick = { edit(hit.target) }) {
            Icon(if (favorite) Icons.Outlined.Star else Icons.Outlined.StarBorder,
                if (favorite) "Edit shortcut for ${hit.title}" else "Save shortcut for ${hit.title}",
                tint = if (favorite) AccentText else Muted)
        }
    }
}

@Composable
private fun WorkspaceReading(vm: HealthVm, wall: Boolean) {
    Text(vm.name, style = MaterialTheme.typography.titleLarge)
    Text(vm.contact.label + "   ·   ${vm.openCount} open",
        color = if (vm.contact != Contact.ONLINE || vm.openCount > 0) Warning else Signal,
        style = if (wall) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium)
    if (vm.contact == Contact.ONLINE) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("CPU" to vm.cpu, "RAM" to vm.ram, "Disk" to vm.disk).forEach { (label, reading) ->
                Column(Modifier.semantics(mergeDescendants = true) {}) {
                    Text(label, style = MaterialTheme.typography.labelMedium, color = Muted)
                    Text(percent(reading), style = ReadingStyle.copy(fontSize = if (wall) 28.sp else 20.sp))
                }
            }
        }
    }
}

@Composable
private fun WorkspaceWall(health: GoogleHealth, latencyMs: Long?, machines: List<HealthVm>) {
    val view = LocalView.current
    LifecycleStartEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onStopOrDispose { view.keepScreenOn = previous }
    }
    LazyVerticalGrid(GridCells.Adaptive((300 * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp),
        Modifier.fillMaxSize().testTag("workspace-wall"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) { WorkspaceStatus(health, latencyMs, true) }
        items(machines, key = { it.id }) { vm ->
            LiquidCard { WorkspaceReading(vm, true) }
        }
    }
}
