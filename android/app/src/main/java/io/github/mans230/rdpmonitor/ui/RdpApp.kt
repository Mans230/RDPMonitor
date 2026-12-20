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
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import io.github.mans230.rdpmonitor.*
import io.github.mans230.rdpmonitor.alerting.AlertsScreen
import io.github.mans230.rdpmonitor.data.DemoData
import io.github.mans230.rdpmonitor.feature.activity.ActivityScreen
import io.github.mans230.rdpmonitor.feature.bandwidth.BandwidthScreen
import io.github.mans230.rdpmonitor.feature.connect.ConnectScreen
import io.github.mans230.rdpmonitor.feature.files.ServerFilesScreen
import io.github.mans230.rdpmonitor.feature.more.*
import io.github.mans230.rdpmonitor.feature.overview.*
import io.github.mans230.rdpmonitor.feature.search.*
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun RdpApp(model: RdpViewModel, openBrowser: (String) -> Unit,
    workspaceContent: (@Composable () -> Unit)? = null, workspaceKey: String? = null, showShell: Boolean = false,
    alertLaunch: Int = 0, workspaceBack: (() -> Unit)? = null, onNavigate: () -> Unit = {}, navigationOrdinal: Int? = null) {
    val state by model.state.collectAsStateWithLifecycle()
    val search by model.search.collectAsStateWithLifecycle()
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var detailReturn by rememberSaveable { mutableStateOf(Destination.More) }
    var filesReturn by rememberSaveable { mutableStateOf(Destination.More) }
    var diskReturn by rememberSaveable { mutableStateOf(Destination.More) }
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
        val connectMotion = LocalMotionEnabled.current
        val connectReady = LocalMotionReady.current
        val connectVisible = remember { androidx.compose.animation.core.MutableTransitionState(!connectMotion || !connectReady) }
        LaunchedEffect(Unit) { connectVisible.targetState = true }
        androidx.compose.animation.AnimatedVisibility(visibleState = connectVisible,
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(LiquidMotion.Standard)) +
                androidx.compose.animation.scaleIn(initialScale = .985f, animationSpec = androidx.compose.animation.core.tween(LiquidMotion.Content, easing = LiquidMotion.EaseOut)) +
                androidx.compose.animation.slideInVertically(animationSpec = androidx.compose.animation.core.tween(LiquidMotion.Content, easing = LiquidMotion.EaseOut)) { it / 22 },
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(LiquidMotion.Fast))) {
            Surface(color = Color.Transparent) { ConnectScreen(state, model, openBrowser) }
        }
        return
    }
    val selected = detail?.let { name -> Feature.entries.firstOrNull { it.name == name } }
    LaunchedEffect(search.focus) { if (search.focus != null) detail = null }
    val back = rootBack(detail != null, state.destination)
    BackHandler(enabled = workspaceContent == null && back != RootBack.System) {
        if (back == RootBack.Tools) { detail = null; model.destination(detailReturn) }
        else model.destination(when (state.destination) {
            Destination.Files -> filesReturn
            Destination.Disk -> diskReturn
            else -> Destination.Overview
        })
    }
    BackHandler(enabled = search.open) { model.closeSearch() }
    val route = "${state.selected?.id}:${state.destination}:$detail:$workspaceKey"
    val scroll = rememberSaveable(route, saver = LazyListState.Saver) { LazyListState() }
    LaunchedEffect(search.open) { if (search.open) scroll.scrollToItem(0) }
    val open: (Feature) -> Unit = { model.closeForm(); if (detail == null) detailReturn = state.destination; model.destination(Destination.More); detail = it.name }
    val openFiles = { filesReturn = state.destination; detail = null; model.destination(Destination.Files) }
    val openDisk = { diskReturn = state.destination; detail = null; model.destination(Destination.Disk) }
    val directory: @Composable () -> Unit = {
        MoreScreen(open, { detail = null; connections() },
            { model.destination(Destination.Bandwidth) }, { model.destination(Destination.Activity) }, openFiles,
            onAlerts = { detailReturn = state.destination; detail = "PhoneAlerts" },
            administration = state.administration, demo = state.demo, onDisk = openDisk)
    }
    var handledAlert by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(alertLaunch) {
        if (alertLaunch > handledAlert) {
            detailReturn = state.destination; detail = "PhoneAlerts"; handledAlert = alertLaunch
        }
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
    val sectionPaths = if (state.demo || (state.destination == Destination.Disk && state.snapshot?.diskPolicy == null)) emptyList() else sectionDocumentPaths(selected, state.destination, state.administration)
    val refreshAll: () -> Unit = {
        model.refresh()
        if (sectionPaths.isNotEmpty()) model.loadDocuments(sectionPaths)
    }
    val backAction: (() -> Unit)? = when {
        search.open -> { { model.closeSearch() } }
        workspaceContent != null -> { { workspaceBack?.invoke() ?: onNavigate() } }
        back == RootBack.Tools -> { { detail = null; model.destination(detailReturn) } }
        back == RootBack.Overview -> { { model.destination(when (state.destination) {
            Destination.Files -> filesReturn
            Destination.Disk -> diskReturn
            else -> Destination.Overview
        }) } }
        else -> null
    }
    val routeOrdinal = navigationOrdinal ?: pageOrdinal(detail, state.destination, workspaceContent != null)
    Scaffold(containerColor = Color.Transparent, contentColor = Signal, bottomBar = {
        if (!search.open) Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp).testTag("section-navigation"), contentAlignment = Alignment.Center) {
            FunctionDock(if (workspaceContent != null) null else selected, if (workspaceContent != null) Destination.More else state.destination,
                { onNavigate(); detail = null; model.closeForm(); model.destination(Destination.Overview) }, { onNavigate(); open(it) },
                { onNavigate(); detail = null; model.closeForm(); model.destination(Destination.More) },
                bandwidth = { onNavigate(); detail = null; model.closeForm(); model.destination(Destination.Bandwidth) },
                scrolling = scroll.isScrollInProgress, activity = { onNavigate(); detail = null; model.destination(Destination.Activity) })
        }
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val motion = LocalMotionEnabled.current
            val headerInk by animateFloatAsState(if (scroll.canScrollBackward && motion) .28f else 0f,
                if (motion) tween(LiquidMotion.Fast) else snap(), label = "Header edge")
            val headerRule = Signal
            val edge = if (maxWidth < 351.dp) 16.dp else 24.dp
            val pullState = rememberPullToRefreshState()
            var pullRefreshing by remember { mutableStateOf(false) }
            LaunchedEffect(pullRefreshing) {
                if (pullRefreshing) { delay(1600); pullRefreshing = false }
            }
            LaunchedEffect(state.busy, state.documentLoading, pullRefreshing) {
                if (pullRefreshing && !state.busy && !state.documentLoading) {
                    delay(220); pullRefreshing = false
                }
            }
            Column(Modifier.align(Alignment.TopCenter).widthIn(max = 1104.dp).fillMaxHeight()) {
                Box(Modifier.fillMaxWidth().background(Ground.copy(alpha = .94f)).drawWithContent {
                        drawContent()
                        if (headerInk > 0f) drawRect(headerRule.copy(alpha = headerInk), size = Size(size.width, 1.dp.toPx()))
                    }.padding(start = edge, end = edge, top = 8.dp, bottom = 8.dp)) {
                    ShellTopBar(
                        name = if (workspaceContent != null) null else state.selected?.name ?: snapshot?.host ?: "No server connected",
                        status = status, caption = caption,
                        onServers = { detail = null; connections() }, serverEnabled = !state.busy && !state.actionBusy,
                        onBack = backAction,
                        onAccount = if (workspaceContent != null) LocalAppAccount.current else null,
                        accountEnabled = !state.busy && !state.actionBusy,
                        onRefresh = if (state.demo) null else ({ pullRefreshing = true; refreshAll() }), refreshEnabled = state.connected,
                        onSearch = if (workspaceContent == null) ({ model.openSearch() }) else null)
                }
                PullToRefreshBox(isRefreshing = pullRefreshing,
                    onRefresh = { if (!state.demo && state.connected) { pullRefreshing = true; refreshAll() } },
                    state = pullState, modifier = Modifier.fillMaxWidth().weight(1f),
                    indicator = {
                        PullToRefreshDefaults.Indicator(state = pullState, isRefreshing = pullRefreshing,
                            modifier = Modifier.align(Alignment.TopCenter), containerColor = Tray, color = Accent)
                    }) {
                    LazyColumn(Modifier.fillMaxSize().testTag("app-content"), state = scroll,
                        contentPadding = PaddingValues(start = edge, end = edge, top = 6.dp, bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(PageStackGap)) {
                        shellPageTitle(selected, state.destination)?.let { title -> item { PageTitle(title, "") } }
                        if (snapshot != null && !state.demo && (!state.connected || state.readingsStale)) item {
                            StaleReadingBanner(state, onRetry = model::refresh, onSignIn = model::reconnect)
                        }
                        if (samplesPaused && state.connected && !state.readingsStale) item {
                            Notice("The server is responding but has not sent a new monitoring sample in 15 seconds.", true)
                        }
                        state.message?.let { message -> item { Notice(message, true) } }
                        if (state.actionBusy || state.actionResult != null) item {
                            CossTextButton(onClick = model::showOperation) { Text("${state.operationTitle} · ${if (state.actionBusy) "Running — view progress" else "Result ready"}") }
                        }
                        if (state.diagnostics.isNotEmpty()) item { CossTextButton(onClick = { open(Feature.Diagnostics) }) { Text("Diagnostic running · view status") } }
                        item {
                            Box(pageMotion(route, ordinal = routeOrdinal).fillMaxWidth()) {
                            key(route) {
                                Column(verticalArrangement = Arrangement.spacedBy(PageStackGap)) {
                                    if (search.open) SearchScreen(state, search, model::searchInput, model::useRecentSearch,
                                        model::clearSearchQuery, model::openSearchHit)
                                    else if (workspaceContent != null) workspaceContent()
                                    else if (detail == "PhoneAlerts") AlertsScreen(state.profiles, state.selected, state.connected && !state.demo, state.alertFocus) { open(Feature.Settings) }
                                    else if (selected == null && state.destination == Destination.More) directory()
                                    else if (selected == null && state.destination == Destination.Files) ServerFilesScreen(state, model,
                                        focus = search.focus, onFocusConsumed = model::dismissSearchFocus)
                                    else if (snapshot == null) {
                                        PageTitle("Server disconnected", "")
                                        Notice("Choose a saved server to reconnect. No readings are displayed.")
                                        CossOutlinedButton(onClick = connections) { Text("Server connections") }
                                    } else when (selected) {
                                        Feature.Processes -> if (state.demo) ActivityScreen(snapshot, emptyList(), processesOnly = true, demo = true,
                                            focus = search.focus, onFocusConsumed = model::dismissSearchFocus)
                                            else LiveActivity(state, model, processesOnly = true, focus = search.focus, onFocusConsumed = model::dismissSearchFocus)
                                        Feature.History -> ResourceHistory(snapshot, state.readingsStale || state.snapshotFromCache || (!state.connected && !state.demo))
                                        null -> when (state.destination) {
                                            Destination.Overview -> OverviewScreen(snapshot, state,
                                                samplesPaused = samplesPaused,
                                                onBandwidth = { model.destination(Destination.Bandwidth) },
                                                onProtection = { open(Feature.Protection) }, onBackups = { open(Feature.Backups) }, onHistory = { open(Feature.History) })
                                            Destination.Bandwidth -> if (state.demo) BandwidthScreen(DemoData.traffic, snapshot, openFiles, demo = true,
                                                health = io.github.mans230.rdpmonitor.feature.bandwidth.NetworkHealth(
                                                    io.github.mans230.rdpmonitor.feature.bandwidth.NetworkHealthState.Live,
                                                    snapshot.capturedAt, snapshot.capturedAt, "Preview fixture; no server is contacted."))
                                            else LiveBandwidth(state, model, openBrowser, openFiles)
                                            Destination.Files -> ServerFilesScreen(state, model, focus = search.focus,
                                                onFocusConsumed = model::dismissSearchFocus)
                                            Destination.Disk -> LiveDisk(state, model)
                                            Destination.Activity -> if (state.demo) ActivityScreen(snapshot, DemoData.incidents, demo = true,
                                                focus = search.focus, onFocusConsumed = model::dismissSearchFocus)
                                                else LiveActivity(state, model, focus = search.focus, onFocusConsumed = model::dismissSearchFocus)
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
        }
    }
}
}

/** Tabs move laterally; a detail page or the files drawer is a forward push, Back reverses it. */
internal fun pageOrdinal(detail: String?, destination: Destination, workspace: Boolean): Int = when {
    workspace -> 4
    detail != null -> 5
    destination == Destination.Files -> 4
    destination == Destination.More -> 3
    destination == Destination.Activity -> 2
    destination == Destination.Bandwidth -> 1
    else -> 0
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
            CossTextButton(onClick = onRetry) { Text("Retry") }
            if (!state.connected) CossTextButton(onClick = onSignIn) { Text("Sign in again") }
        }
    }
}

/** Routes whose screen shows its own state notice instead of a heading; the shell names them once. */
internal fun shellPageTitle(selected: Feature?, destination: Destination): String? =
    if (selected == null && destination == Destination.Files) "Server files" else null

/** The documents a route owns; the single header refresh reloads exactly these. */
internal fun sectionDocumentPaths(selected: Feature?, destination: Destination, administration: Boolean): List<String> = when {
    selected != null -> ToolCatalog.documentsFor(selected, administration).map { it.second }
    destination == Destination.Activity -> activityDocumentPaths(administration)
    destination == Destination.Bandwidth -> bandwidthDocumentPaths(administration)
    destination == Destination.Disk -> diskDocumentPaths()
    destination == Destination.Overview -> if (administration) listOf("/api/backup", "/api/sysinfo") else emptyList()
    else -> emptyList()
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable internal fun FunctionDock(selected: Feature?, destination: Destination, overview: () -> Unit,
    open: (Feature) -> Unit, more: () -> Unit, scrolling: Boolean = false, activity: () -> Unit = {}, bandwidth: () -> Unit = {}) {
    val motion = LocalMotionEnabled.current
    val dockScale by animateFloatAsState(if (scrolling && motion) .985f else 1f,
        if (motion) spring(dampingRatio = 1f, stiffness = 550f) else snap(), label = "Dock scroll response")
    BoxWithConstraints {
        GlassSurface(Modifier.shadow(7.dp, RoundedCornerShape(LiquidRadius.Dock)).graphicsLayer { scaleX = dockScale; scaleY = dockScale }, radius = LiquidRadius.Dock, blur = 18.dp) {
            BoxWithConstraints(Modifier.widthIn(max = 380.dp).fillMaxWidth().padding(5.dp)) {
                val labels = listOf("Overview", "Bandwidth", "Activity", "Manage")
                val activeIndex = when {
                    selected != null -> 3
                    destination == Destination.Overview -> 0
                    destination == Destination.Bandwidth -> 1
                    destination == Destination.Activity -> 2
                    else -> 3
                }
                val cell = maxWidth / 4
                val position by animateDpAsState(cell * activeIndex,
                    if (motion) spring(dampingRatio = .86f, stiffness = 480f) else snap(), label = "Dock selection position")
                Box(Modifier.matchParentSize()) {
                    Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(position.roundToPx(), 0) }.width(cell).fillMaxHeight()
                        .background(Signal, RoundedCornerShape(LiquidRadius.DockIndicator)).testTag("dock-indicator"))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    labels.forEachIndexed { index, label ->
                        val active = index == activeIndex
                        val interaction = remember { MutableInteractionSource() }
                        val tint by animateColorAsState(if (active) Ground else Muted,
                            if (motion) tween(160) else snap(), label = "Navigation tint")
                        val glyphTint by animateColorAsState(if (active) Accent else Muted,
                            if (motion) tween(160) else snap(), label = "Navigation glyph")
                        val lift by animateFloatAsState(if (active && motion) -1.5f else 0f,
                            if (motion) spring(dampingRatio = .8f, stiffness = 600f) else snap(), label = "Navigation icon lift")
                        val icon = when (index) { 0 -> Icons.Outlined.Dashboard; 1 -> CossIcons.Activity; 2 -> Icons.AutoMirrored.Outlined.List; else -> Icons.Outlined.MoreHoriz }
                        Column(Modifier.weight(1f).pressMotion(interaction)
                            .selectable(active, interactionSource = interaction, indication = LocalIndication.current, role = Role.Tab,
                                onClick = { when (index) { 0 -> overview(); 1 -> bandwidth(); 2 -> activity(); else -> more() } })
                            .padding(horizontal = 2.dp, vertical = 8.dp).heightIn(min = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(icon, null, Modifier.size(18.dp).graphicsLayer { translationY = lift.dp.toPx() }, tint = glyphTint)
                            Text(label.uppercase(java.util.Locale.ROOT), maxLines = 1, overflow = TextOverflow.Ellipsis, color = tint,
                                modifier = Modifier.clearAndSetSemantics {
                                    this[androidx.compose.ui.semantics.SemanticsProperties.Text] = listOf(androidx.compose.ui.text.AnnotatedString(label))
                                },
                                fontFamily = MonoFont, letterSpacing = .6.sp,
                                fontSize = if (LocalDensity.current.fontScale >= 1.5f) 9.sp else 10.sp,
                                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(
                                    minFontSize = 6.sp, maxFontSize = if (LocalDensity.current.fontScale >= 1.5f) 9.sp else 10.sp))
                        }
                    }
                }
            }
        }
    }
}
