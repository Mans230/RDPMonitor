package io.github.mans230.rdpmonitor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import io.github.mans230.rdpmonitor.*
import io.github.mans230.rdpmonitor.data.DemoData
import io.github.mans230.rdpmonitor.feature.activity.ActivityScreen
import io.github.mans230.rdpmonitor.feature.bandwidth.BandwidthScreen
import io.github.mans230.rdpmonitor.feature.connect.ConnectScreen
import io.github.mans230.rdpmonitor.feature.files.ServerFilesScreen
import io.github.mans230.rdpmonitor.feature.more.*
import io.github.mans230.rdpmonitor.feature.overview.*
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*

@Composable fun RdpApp(model: RdpViewModel, openBrowser: (String) -> Unit,
    workspaceContent: (@Composable () -> Unit)? = null, workspaceKey: String? = null, showShell: Boolean = false,
    workspaceBack: (() -> Unit)? = null, onNavigate: () -> Unit = {}) {
    val state by model.state.collectAsStateWithLifecycle()
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    val appearance = appearanceAction()
    val snapshot = state.snapshot
    val samplesPaused by produceState(false, state.selected?.id, snapshot?.capturedAt, state.connected, state.demo) {
        value = false
        if (snapshot != null && state.connected && !state.demo) {
            delay(15_000)
            value = true
        }
    }
    val serverWorkspace = LocalServerWorkspace.current
    val connections = { if (serverWorkspace != null && !state.demo) serverWorkspace() else model.connectScreen() }
    if (workspaceContent == null && (state.connectionScreen || snapshot == null && !showShell)) {
        BackHandler(enabled = snapshot != null && state.connectionScreen) { model.closeConnections() }
        Surface(color = Color.Transparent) { ConnectScreen(state, model, openBrowser) }
        return
    }
    val selected = detail?.let { name -> Feature.entries.firstOrNull { it.name == name } }
    val back = rootBack(detail != null, state.destination)
    BackHandler(enabled = workspaceContent == null && back != RootBack.System) {
        if (back == RootBack.Tools) detail = null else model.destination(Destination.Overview)
    }
    val route = "${state.selected?.id}:${state.destination}:$detail:$workspaceKey"
    val scroll = rememberSaveable(route, saver = LazyListState.Saver) { LazyListState() }
    val open: (Feature) -> Unit = { model.closeForm(); model.destination(Destination.More); detail = it.name }
    val openFiles = { detail = null; model.destination(Destination.Files) }
    val directory: @Composable () -> Unit = {
        MoreScreen(open, { detail = null; connections() },
            { model.destination(Destination.Bandwidth) }, { model.destination(Destination.Activity) }, openFiles)
    }
    ActionReviewDialog(state, model)
    OperationFeedback(state, model, openBrowser)
    val isOverview = selected == null && state.destination == Destination.Overview
    LaunchedEffect(state.selected?.id, state.demo, state.administration, state.connected, isOverview) {
        if (isOverview && !state.demo && state.administration && state.connected)
            model.loadDocuments(listOf("/api/backup", "/api/sysinfo"))
    }
    Scaffold(containerColor = Color.Transparent, contentColor = Signal, bottomBar = {
        Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp).testTag("section-navigation"), contentAlignment = Alignment.Center) {
            FunctionDock(if (workspaceContent != null) null else selected, if (workspaceContent != null) Destination.More else state.destination,
                { onNavigate(); detail = null; model.closeForm(); model.destination(Destination.Overview) }, { onNavigate(); open(it) },
                { onNavigate(); detail = null; model.closeForm(); model.destination(Destination.More) },
                scrolling = scroll.isScrollInProgress, activity = { onNavigate(); detail = null; model.destination(Destination.Activity) })
        }
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val scrollingInk by animateFloatAsState(if (scroll.isScrollInProgress && LocalMotionEnabled.current) .32f else 0f, if (LocalMotionEnabled.current) tween(140) else snap(), label = "Scroll edge")
            val edgeInk = Signal
            val showSampleBadge = state.demo && maxWidth >= 365.dp
            val edge = if (maxWidth < 351.dp) 16.dp else 24.dp
            LazyColumn(Modifier.align(Alignment.TopCenter).widthIn(max = 1104.dp).fillMaxHeight().testTag("app-content").drawWithContent {
                    drawContent()
                    if (scroll.canScrollBackward) drawRect(edgeInk.copy(alpha = scrollingInk), size = Size(size.width, 1.dp.toPx()))
                }, state = scroll,
                contentPadding = PaddingValues(start = edge, end = edge, top = 12.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("RDPMonitor", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (showSampleBadge) Text("Sample workspace", Modifier.padding(end = 4.dp),
                            color = Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val toggleTheme = LocalToggleAppearance.current
                        val darkAppearance = LocalDarkAppearance.current
                        Surface(shape = RoundedCornerShape(6.dp), color = Tray, border = BorderStroke(1.dp, Rule)) {
                            MotionIconButton(onClick = toggleTheme) { Icon(if (darkAppearance) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, "Toggle theme") }
                        }
                        Surface(shape = RoundedCornerShape(6.dp), color = Tray, border = BorderStroke(1.dp, Rule)) {
                            MotionIconButton(onClick = appearance) { Icon(Icons.Outlined.Tune, "Appearance") }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ServerStrip(state.selected?.name ?: snapshot?.host ?: "No server connected",
                            when {
                                state.demo -> "Sample data"
                                state.connected && state.readingsStale -> "Stale"
                                samplesPaused -> "Readings paused"
                                state.connected -> "Connected"
                                else -> "Disconnected"
                            }, Modifier.weight(1f), enabled = !state.busy && !state.actionBusy) { detail = null; connections() }
                        if (workspaceContent != null) LocalAppAccount.current?.let { account ->
                            MotionIconButton(onClick = account, enabled = !state.busy && !state.actionBusy) {
                                Icon(Icons.Outlined.AccountCircle, "Account")
                            }
                        }
                        if (!state.demo) MotionIconButton(onClick = {
                            model.refresh()
                            if (isOverview && state.administration) model.loadDocuments(listOf("/api/backup", "/api/sysinfo"))
                        }, enabled = state.connected) { Icon(Icons.Outlined.Refresh, "Refresh readings") }
                    }
                    }
                }
                if (!state.demo && snapshot != null) item { Text("Last reading ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(snapshot.capturedAt))}", color = Muted, fontSize = 12.sp) }
                if (snapshot != null && !state.demo && (!state.connected || state.readingsStale)) item {
                    Notice(if (!state.connected) "Session ended · readings are stale" else "Connection interrupted · readings are stale", true)
                    CossTextButton(onClick = { if (state.connected) model.refresh() else model.reconnect() }) { Text(if (state.connected) "Retry" else "Sign in again") }
                }
                if (samplesPaused && state.connected && !state.readingsStale) item {
                    Notice("The server is responding but has not sent a new monitoring sample in 15 seconds.", true)
                }
                state.message?.let { message -> item { Notice(message, true) } }
                if (workspaceContent != null) item { MotionIconButton(onClick = { workspaceBack?.invoke() ?: onNavigate() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Go back") } }
                if (state.actionBusy || state.actionResult != null) item {
                    CossTextButton(onClick = model::showOperation) { Text("${state.operationTitle} · ${if (state.actionBusy) "Running — view progress" else "Result ready"}") }
                }
                if (state.diagnostics.isNotEmpty()) item { CossTextButton(onClick = { open(Feature.Diagnostics) }) { Text("Diagnostic running · view status") } }
                item {
                    Column(pageMotion(route), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (workspaceContent != null) workspaceContent()
                        else if (selected == null && state.destination == Destination.More) directory()
                        else if (selected == null && state.destination == Destination.Files) ServerFilesScreen(state, model)
                        else if (snapshot == null) {
                            PageTitle("Server disconnected", "")
                            Notice("Choose a saved server to reconnect. No readings are displayed.")
                            CossOutlinedButton(onClick = connections) { Text("Server connections") }
                        } else when (selected) {
                            Feature.Processes -> if (state.demo) ActivityScreen(snapshot, emptyList(), processesOnly = true) else LiveActivity(state, model, processesOnly = true)
                            Feature.History -> ResourceHistory(snapshot)
                            null -> when (state.destination) {
                                Destination.Overview -> OverviewScreen(snapshot, state,
                                    onBandwidth = { model.destination(Destination.Bandwidth) },
                                    onProtection = { open(Feature.Protection) }, onBackups = { open(Feature.Backups) })
                                Destination.Bandwidth -> if (state.demo) BandwidthScreen(DemoData.traffic, snapshot, openFiles) else LiveBandwidth(state, model, openBrowser, openFiles)
                                Destination.Files -> ServerFilesScreen(state, model)
                                Destination.Activity -> if (state.demo) ActivityScreen(snapshot, DemoData.incidents) else LiveActivity(state, model)
                                Destination.More -> {
                                    directory()
                                }
                            }
                            else -> ManagementScreen(selected, state, model, { detail = null }, openBrowser, open)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun ServerStrip(name: String, status: String, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    GlassSurface(modifier, radius = 28.dp, blur = 12.dp) {
        Row(Modifier.fillMaxWidth().semantics { contentDescription = "Server connections" }
            .motionClickable(enabled = enabled, onClick = onClick).heightIn(min = 50.dp).padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(CossIcons.Server, null, Modifier.size(17.dp), tint = Signal)
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (status == "Connected") Box(Modifier.size(5.dp).background(Color(0xFF249259), RoundedCornerShape(50)))
            Text(status, style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1)
            Icon(Icons.Outlined.ChevronRight, null, Modifier.size(15.dp), tint = Muted)
        }
    }
}

@Composable internal fun FunctionDock(selected: Feature?, destination: Destination, overview: () -> Unit,
    open: (Feature) -> Unit, more: () -> Unit, scrolling: Boolean = false, activity: () -> Unit = {}) {
    val motion = LocalMotionEnabled.current
    val dockScale by animateFloatAsState(if (scrolling && motion) .985f else 1f,
        if (motion) spring(dampingRatio = 1f, stiffness = 550f) else snap(), label = "Dock scroll response")
    BoxWithConstraints {
        GlassSurface(Modifier.shadow(7.dp, RoundedCornerShape(38.dp)).graphicsLayer { scaleX = dockScale; scaleY = dockScale }, radius = 38.dp, blur = 18.dp) {
            BoxWithConstraints(Modifier.widthIn(max = 380.dp).fillMaxWidth().padding(5.dp)) {
                val labels = listOf("Overview", "Protection", "Backups", "Activity", "More")
                val features = listOf(null, Feature.Protection, Feature.Backups, null, null)
                val activeIndex = when {
                    selected == null && destination == Destination.Overview -> 0
                    selected == Feature.Protection -> 1
                    selected == Feature.Backups -> 2
                    selected == null && destination == Destination.Activity -> 3
                    else -> 4
                }
                val cell = maxWidth / 5
                val position by animateDpAsState(cell * activeIndex,
                    if (motion) spring(dampingRatio = .86f, stiffness = 480f) else snap(), label = "Dock selection position")
                Box(Modifier.matchParentSize()) {
                    Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(position.roundToPx(), 0) }.width(cell).fillMaxHeight()
                        .background(if (LocalDarkAppearance.current) Ground else Color.White, RoundedCornerShape(32.dp)).testTag("dock-indicator"))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    labels.forEachIndexed { index, label ->
                        val active = index == activeIndex
                        val interaction = remember { MutableInteractionSource() }
                        val tint by animateColorAsState(if (active) Signal else Muted,
                            if (motion) tween(160) else snap(), label = "Navigation tint")
                        val lift by animateFloatAsState(if (active && motion) -1.5f else 0f,
                            if (motion) spring(dampingRatio = .8f, stiffness = 600f) else snap(), label = "Navigation icon lift")
                        val icon = when (index) { 0 -> Icons.Outlined.Dashboard; 1 -> Icons.Outlined.VerifiedUser; 2 -> CossIcons.Archive; 3 -> CossIcons.Activity; else -> Icons.Outlined.Apps }
                        Column(Modifier.weight(1f).pressMotion(interaction)
                            .selectable(active, interactionSource = interaction, indication = LocalIndication.current, role = Role.Tab,
                                onClick = { when (index) { 0 -> overview(); 3 -> activity(); 4 -> more(); else -> features[index]?.let(open) } })
                            .padding(horizontal = 2.dp, vertical = 8.dp).heightIn(min = 44.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(icon, null, Modifier.size(18.dp).graphicsLayer { translationY = lift.dp.toPx() }, tint = tint)
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 10.sp, color = tint)
                        }
                    }
                }
            }
        }
    }
}
