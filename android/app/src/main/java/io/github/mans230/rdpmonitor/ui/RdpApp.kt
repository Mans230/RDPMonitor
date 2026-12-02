package io.github.mans230.rdpmonitor.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import io.github.mans230.rdpmonitor.*
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.alerting.AlertsScreen
import io.github.mans230.rdpmonitor.data.DemoData
import io.github.mans230.rdpmonitor.feature.activity.ActivityScreen
import io.github.mans230.rdpmonitor.feature.bandwidth.BandwidthScreen
import io.github.mans230.rdpmonitor.feature.connect.ConnectScreen
import io.github.mans230.rdpmonitor.feature.files.ServerFilesScreen
import io.github.mans230.rdpmonitor.feature.fleet.*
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
    val isFleet = workspaceContent == null && state.destination == Destination.Fleet
    val samplesPaused by produceState(false, state.selected?.id, snapshot?.capturedAt, state.connected, state.demo) {
        value = false
        if (snapshot != null && state.connected && !state.demo) {
            delay(15_000)
            value = true
        }
    }
    val serverWorkspace = LocalServerWorkspace.current
    val connections = { if (serverWorkspace != null && !state.demo) serverWorkspace() else model.connectScreen() }
    if (workspaceContent == null && (state.connectionScreen || snapshot == null && !showShell && !isFleet)) {
        BackHandler(enabled = snapshot != null && state.connectionScreen) { model.closeConnections() }
        Surface(color = Color.Transparent) { ConnectScreen(state, model, openBrowser) }
        return
    }
    val selected = detail?.let { name -> Feature.entries.firstOrNull { it.name == name } }
    val back = rootBack(detail != null, state.destination)
    val backDestination = if (isFleet) Destination.More else Destination.Overview
    BackHandler(enabled = workspaceContent == null && back != RootBack.System) {
        if (back == RootBack.Tools) detail = null else model.destination(backDestination)
    }
    val route = "${state.selected?.id}:${state.destination}:$detail:$workspaceKey"
    val scroll = rememberSaveable(route, saver = LazyListState.Saver) { LazyListState() }
    val open: (Feature) -> Unit = { model.closeForm(); model.destination(Destination.More); detail = it.name }
    val openFiles = { detail = null; model.destination(Destination.Files) }
    val directory: @Composable () -> Unit = {
        MoreScreen(open, { detail = null; connections() },
            { model.destination(Destination.Bandwidth) }, { model.destination(Destination.Activity) }, openFiles,
            onFleet = { detail = null; model.destination(Destination.Fleet) },
            onAlerts = { detail = "PhoneAlerts" },
            administration = state.administration)
    }
    ActionReviewDialog(state, model)
    OperationFeedback(state, model, openBrowser)
    val isOverview = selected == null && state.destination == Destination.Overview
    LaunchedEffect(state.selected?.id, state.demo, state.administration, state.connected, isOverview) {
        if (isOverview && !state.demo && state.administration && state.connected)
            model.loadDocuments(listOf("/api/backup", "/api/sysinfo"))
    }
    val status = serverStatus(state.demo, state.connected, state.readingsStale, samplesPaused)
    val caption = serverCaption(status, if (LocalDensity.current.fontScale >= 1.5f) null else snapshot?.capturedAt)
    val sectionPaths = if (state.demo) emptyList() else sectionDocumentPaths(selected, state.destination, state.administration)
    val refreshAll: () -> Unit = {
        model.refresh()
        if (sectionPaths.isNotEmpty()) model.loadDocuments(sectionPaths)
    }
    val backAction: (() -> Unit)? = when {
        workspaceContent != null -> { { workspaceBack?.invoke() ?: onNavigate() } }
        back == RootBack.Tools -> { { detail = null } }
        back == RootBack.Overview -> { { model.destination(backDestination) } }
        else -> null
    }
    val fleetOwner = if (isFleet && !state.demo) model.fleetOwner() else null
    var fleetRefresh by remember(isFleet, fleetOwner) { mutableIntStateOf(0) }
    var cards by remember(fleetOwner, state.profiles, state.selected, state.connected, fleetRefresh) {
        mutableStateOf<List<FleetCardData>?>(null)
    }
    LaunchedEffect(fleetOwner, state.profiles, state.selected, state.connected, fleetRefresh) {
        if (fleetOwner != null) cards = model.loadFleet(fleetOwner)
    }
    val fleetNow = if (isFleet) fleetClock(cards) else 0L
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
            val edge = if (maxWidth < 351.dp) 16.dp else 24.dp
            val columns = if (isFleet) fleetColumns(maxWidth.coerceAtMost(1104.dp) - edge * 2, LocalDensity.current.fontScale) else 1
            LazyColumn(Modifier.align(Alignment.TopCenter).widthIn(max = 1104.dp).fillMaxHeight().testTag("app-content").drawWithContent {
                    drawContent()
                    if (scroll.canScrollBackward) drawRect(edgeInk.copy(alpha = scrollingInk), size = Size(size.width, 1.dp.toPx()))
                }, state = scroll,
                contentPadding = PaddingValues(start = edge, end = edge, top = 10.dp, bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(PageStackGap)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        ShellTopBar(
                            name = if (workspaceContent != null || isFleet) null else state.selected?.name ?: snapshot?.host
                                ?: stringResource(R.string.no_server_connected),
                            status = status, caption = caption,
                            onServers = { detail = null; connections() }, serverEnabled = !state.busy && !state.actionBusy,
                            onBack = backAction,
                            onAccount = if (workspaceContent != null) LocalAppAccount.current else null,
                            accountEnabled = !state.busy && !state.actionBusy,
                            onRefresh = if (state.demo || isFleet) null else refreshAll, refreshEnabled = state.connected)
                    shellPageTitle(selected, state.destination)?.let { PageTitle(it, "") }
                    }
                }
                if (isFleet) {
                    fleetContent(cards, fleetOwner != null, state.demo, columns, fleetNow, state.selected, state.connected,
                        unreachable = !state.busy && (state.readingsStale || !state.connected && state.message != null),
                        enabled = !state.busy && !state.actionBusy, onRefresh = { fleetRefresh++ }, onConnections = connections,
                        onSelect = { profile -> model.destination(Destination.Overview); model.connectSaved(profile) })
                    return@LazyColumn
                }
                if (snapshot != null && !state.demo && (!state.connected || state.readingsStale)) item {
                    StaleReadingBanner(state, onRetry = model::refresh, onSignIn = model::reconnect)
                }
                if (samplesPaused && state.connected && !state.readingsStale) item {
                    Notice(stringResource(R.string.notice_stale_samples), true)
                }
                state.message?.let { message -> item { Notice(message, true) } }
                if (state.actionBusy || state.actionResult != null) item {
                    CossTextButton(onClick = model::showOperation) {
                    Text("${state.operationTitle} · ${if (state.actionBusy) stringResource(R.string.operation_running) else stringResource(R.string.operation_result_ready)}")
                }
                }
                if (state.diagnostics.isNotEmpty()) item { CossTextButton(onClick = { open(Feature.Diagnostics) }) { Text(stringResource(R.string.diagnostic_running)) } }
                item {
                    Column(pageMotion(route), verticalArrangement = Arrangement.spacedBy(PageStackGap)) {
                        if (workspaceContent != null) workspaceContent()
                        else if (detail == "PhoneAlerts") key(state.selected?.id, state.selected?.origin, state.administration, state.connected, state.demo) {
                            AlertsScreen(state.selected, state.connected && !state.demo, state.administration && !state.demo) { open(Feature.Settings) }
                        }
                        else if (selected == null && state.destination == Destination.More) directory()
                        else if (selected == null && state.destination == Destination.Files) ServerFilesScreen(state, model)
                        else if (snapshot == null) {
                            PageTitle(stringResource(R.string.page_server_disconnected), "")
                            Notice(stringResource(R.string.disconnected_body))
                            CossOutlinedButton(onClick = connections) { Text(stringResource(R.string.action_server_connections)) }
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
                                Destination.Fleet -> Unit // Fleet owns the list above, even without a selected server.
                                Destination.More -> {
                                    directory()
                                }
                            }
                            else -> ManagementScreen(selected, state, model, openBrowser, open)
                        }
                    }
                }
            }
        }
    }
}

/**
 * The one stale-reading banner. It names the exact last-reading time and never lets old values
 * read as live; Retry is available even while disconnected so a restored session can resume.
 */
@Composable internal fun StaleReadingBanner(state: AppState, onRetry: () -> Unit, onSignIn: () -> Unit) {
    val snapshot = state.snapshot ?: return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val paused = state.connected && !state.snapshotFromCache && snapshot.stale
        val age = snapshot.sampleAgeSeconds?.let { (it + 0.5).toLong() }
        val message = if (paused) {
            val detail = if (age != null) "no new sample for $age s" else "no new sample was reported"
            "Server paused — $detail. Last reading at ${readingTimestamp(snapshot.capturedAt)}."
        } else staleReadingNotice(state.connected, state.snapshotFromCache, snapshot.capturedAt)
        Notice(message, true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CossTextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
            if (!state.connected) CossTextButton(onClick = onSignIn) { Text(stringResource(R.string.action_sign_in_again)) }
        }
    }
}

/** Routes whose screen shows its own state notice instead of a heading; the shell names them once. */
@Composable internal fun shellPageTitle(selected: Feature?, destination: Destination): String? =
    if (selected == null && destination == Destination.Files) stringResource(R.string.row_server_files) else null

/** The documents a route owns; the single header refresh reloads exactly these. */
internal fun sectionDocumentPaths(selected: Feature?, destination: Destination, administration: Boolean): List<String> = when {
    selected != null -> ToolCatalog.documentsFor(selected, administration).map { it.second }
    destination == Destination.Activity -> activityDocumentPaths(administration)
    destination == Destination.Bandwidth -> bandwidthDocumentPaths(administration)
    destination == Destination.Overview -> if (administration) listOf("/api/backup", "/api/sysinfo") else emptyList()
    else -> emptyList()
}

@Composable internal fun FunctionDock(selected: Feature?, destination: Destination, overview: () -> Unit,
    open: (Feature) -> Unit, more: () -> Unit, scrolling: Boolean = false, activity: () -> Unit = {}) {
    val motion = LocalMotionEnabled.current
    val dockScale by animateFloatAsState(if (scrolling && motion) .985f else 1f,
        if (motion) spring(dampingRatio = 1f, stiffness = 550f) else snap(), label = "Dock scroll response")
    BoxWithConstraints {
        GlassSurface(Modifier.shadow(7.dp, RoundedCornerShape(38.dp)).graphicsLayer { scaleX = dockScale; scaleY = dockScale }, radius = 38.dp, blur = 18.dp) {
            BoxWithConstraints(Modifier.widthIn(max = 380.dp).fillMaxWidth().padding(5.dp)) {
                val labels = listOf(
                    stringResource(R.string.nav_overview), stringResource(R.string.nav_protection),
                    stringResource(R.string.nav_backups), stringResource(R.string.nav_activity),
                    stringResource(R.string.nav_more))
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
