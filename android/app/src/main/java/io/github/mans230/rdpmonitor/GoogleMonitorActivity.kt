package io.github.mans230.rdpmonitor

import android.content.Context
import androidx.lifecycle.LifecycleEventObserver
import androidx.activity.compose.BackHandler
import io.github.mans230.rdpmonitor.ui.FunctionDock
import io.github.mans230.rdpmonitor.feature.more.DirectoryRow
import io.github.mans230.rdpmonitor.feature.overview.OverviewScreen
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import io.github.mans230.rdpmonitor.feature.more.ServerTool
import io.github.mans230.rdpmonitor.feature.more.ServerToolList
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mans230.rdpmonitor.core.security.GoogleIdentity
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.core.model.ResourcePoint
import io.github.mans230.rdpmonitor.core.model.Incident
import io.github.mans230.rdpmonitor.feature.activity.RecentActivity
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.data.SnapshotDecoder
import io.github.mans230.rdpmonitor.feature.overview.ResourceHistory
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.*
import io.github.mans230.rdpmonitor.core.security.awaitText
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal class Rejected(val status: Int) : Exception()

internal class MonitorApi(context: Context) {
    private val appContext = context.applicationContext
    private val config = Json.parseToJsonElement(context.assets.open("endpoint.json").bufferedReader().use { it.readText() }).jsonObject
    private val origin = config.getValue("origin").jsonPrimitive.content
    private val http: OkHttpClient
    private val cert: X509Certificate

    init {
        cert = CertificateFactory.getInstance("X.509").generateCertificate(
            Base64.getDecoder().decode(config.getValue("cert").jsonPrimitive.content).inputStream()) as X509Certificate
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("monitor", cert)
        }
        val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trust)
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        http = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, manager)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(12, TimeUnit.SECONDS).build()
    }

    private suspend fun call(path: String, token: String? = null, nonce: String? = null,
                             vm: String? = null, link: String? = null, view: String? = null,
                             incident: Long? = null, registration: String? = null, payload: JsonObject? = null): String = withContext(Dispatchers.IO) {
        cert.checkValidity()
        val request = Request.Builder().url("$origin/google/$path").apply {
            when {
                payload != null -> {
                    val bytes = payload.toString().encodeToByteArray()
                    require(bytes.size <= 16384)
                    post(bytes.toRequestBody("application/json".toMediaType()))
                }
                path == "push" && registration == null -> delete()
                path in listOf("overview", "machines", "health", "policy", "team", "planner") -> get()
                else -> post(ByteArray(0).toRequestBody())
            }
            token?.let { header("Authorization", "Bearer $it") }
            nonce?.let { header("X-Login-Nonce", it) }
            view?.let { header("X-VM-View", it) }
            vm?.let { header("X-VM-Id", it) }
            link?.let { header("X-VM-Link", it) }
            incident?.let { header("X-Incident-Id", it.toString()) }
            registration?.let { header("X-Push-Token", it) }
        }.build()
        require(request.isHttps)
        http.newCall(request).awaitText(if (path in setOf("health", "team", "policy", "tools", "planner")) 1048576L else 262144L, ::Rejected)
    }

    suspend fun extension(token: String, path: String, body: JsonObject? = null): JsonObject =
        withContext(Dispatchers.Default) {
            require(path in setOf("policy", "team", "snooze", "tools", "planner"))
            Json.parseToJsonElement(call(path, token, payload = body)).jsonObject
        }

    suspend fun login(context: Context): String {
        val nonce = Json.parseToJsonElement(call("challenge")).jsonObject.getValue("nonce").jsonPrimitive.content
        val (_, idToken) = GoogleIdentity.verifiedCredential(context, BuildConfig.GOOGLE_WEB_CLIENT_ID, nonce)
        return Json.parseToJsonElement(call("login", idToken, nonce)).jsonObject.getValue("session").jsonPrimitive.content
    }

    suspend fun machines(token: String) = withContext(Dispatchers.Default) { decodeMachines(call("machines", token)) }
    suspend fun health(token: String) = withContext(Dispatchers.Default) {
        val body = call("health", token)
        val health = decodeGoogleHealth(body)
        withContext(Dispatchers.IO) { saveGoogleOffline(appContext, token, health) }
        health
    }
    suspend fun acknowledge(token: String, id: Long) {
        require(id > 0)
        call("ack", token, incident = id)
    }
    suspend fun setPush(token: String, registration: String?) {
        try {
            call("push", token, registration = registration)
        } catch (e: Rejected) {
            // The refresh worker can be the first client to learn of a revoked session.
            if (e.status == 401 || e.status == 403) withContext(Dispatchers.IO) {
                DeviceStore(appContext).endGoogleSession(token)
            }
            throw e
        }
    }
    suspend fun invitation(token: String, renew: Boolean) = withContext(Dispatchers.Default) {
        val response = Json.parseToJsonElement(call("invite", token, link = if (renew) "new" else null)).jsonObject
        val command = if (response["can_download"]?.jsonPrimitive?.booleanOrNull == false) null else
            setupCommand(origin, config.getValue("cert").jsonPrimitive.content,
                response.getValue("ticket").jsonPrimitive.content, response.getValue("sha256").jsonPrimitive.content)
        Invitation(command, response["pending"]?.jsonPrimitive?.booleanOrNull == true,
            response["expires_in"]?.jsonPrimitive?.intOrNull ?: 600)
    }
    suspend fun claim(token: String, code: String): String =
        claimedMachine(call("claim", token, link = code))
    suspend fun read(token: String, id: String, view: String): AppState = withContext(Dispatchers.IO) {
        decodeOverview(call("overview", token, vm = id, view = view), System.currentTimeMillis())
    }
    suspend fun logout(token: String) { call("logout", token) }
}

internal fun claimedMachine(body: String): String {
    val id = Json.parseToJsonElement(body).jsonObject.getValue("id").jsonPrimitive
    require(id.isString && id.content != "local" && validMachineId(id.content))
    return id.content
}

internal fun decodeOverview(body: String, now: Long): AppState {
    val root = Json.parseToJsonElement(body).jsonObject
    val reading = SnapshotDecoder.withHistory(SnapshotDecoder.decode(root), root)
    val age = reading.sampleAgeSeconds
    require(!reading.stale && age != null && age in 0.0..45.0 && now - reading.capturedAt in -60000L..45000L)
    val uptime = root.getValue("uptime_s").jsonPrimitive.long
    return AppState(snapshot = reading, connected = true, readingsAt = now,
        documents = mapOf("/api/sysinfo" to buildJsonObject { put("uptime_s", uptime) }))
}

@Composable
internal fun GoogleMonitor(back: (() -> Unit)?) {
    val context = LocalContext.current
    val app = context.applicationContext
    var ready by remember { mutableStateOf<Pair<MonitorApi, DeviceStore>?>(null) }
    var setupFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var access by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh) {
        if (ready != null) return@LaunchedEffect
        setupFailed = false
        try {
            val api = async(Dispatchers.IO) { runCatching { MonitorApi(app) } }
            val (store, token) = withContext(Dispatchers.IO) { DeviceStore(app).let { it to it.googleAccess() } }
            ready = api.await().getOrThrow() to store
            access = token
            busy = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { setupFailed = true }
    }
    val services = ready
    if (services == null) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            if (setupFailed) Button(onClick = { refresh++ }) { Text("Retry loading monitor") }
            else CircularProgressIndicator()
        }
        return
    }
    val (api, store) = services
    val session = access
    if (session == null) {
        GoogleWelcome(busy, message, back) {
            busy = true
            message = null
            scope.launch {
                try {
                    val token = api.login(context).also { require(it.isNotBlank()) }
                    withContext(Dispatchers.IO) { store.saveGoogleAccess(token) }
                    access = token
                } catch (e: CancellationException) { throw e }
                catch (_: GetCredentialCancellationException) { message = "Sign-in cancelled." }
                catch (_: NoCredentialException) { message = "Add your Google account to this phone and try again." }
                catch (e: Rejected) {
                    message = when (e.status) {
                        403 -> "Choose the Google account linked to this Windows VM."
                        401 -> "Sign-in expired. Please try again."
                        else -> "Windows is unavailable. Try again shortly."
                    }
                } catch (_: Exception) { message = "Couldn’t complete sign-in. Check your connection and try again." }
                finally { busy = false }
            }
        }
        return
    }

    LaunchedEffect(store, session) {
        DeviceStore.googleSessionChanges.collectLatest {
            val current = withContext(Dispatchers.IO) { store.googleAccess() }
            if (access == session && current != session) {
                access = null
                message = "Session ended. Sign in with Google again."
            }
        }
    }
    fun endSession(reason: String? = null) {
        if (access != session) return
        busy = true
        access = null
        message = reason
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.IO) {
                val removed = store.endGoogleSession(session)
                if (removed && reason == null) {
                    runCatching { api.logout(session) }.onFailure {
                        message = "Signed out here. Windows couldn’t confirm session removal."
                    }
                    runCatching { GoogleIdentity.clear(context) }
                }
            }
            busy = false
        }
    }
    val expired = { endSession("Session ended. Sign in with Google again.") }
    val logout = { endSession() }
    GooglePrivacyGate(session, logout) {
        key(session) { GoogleSignedIn(api, store, session, expired, logout) }
    }
}

@Composable
private fun GoogleSignedIn(api: MonitorApi, store: DeviceStore, session: String, expired: () -> Unit, logout: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var message by remember { mutableStateOf<String?>(null) }
    var directory by remember { mutableStateOf<MachineDirectory?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var switching by remember { mutableStateOf(false) }
    var restored by remember { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var showingHealth by remember { mutableStateOf(false) }
    var saver by remember { mutableStateOf(googleDataSaver(context)) }
    var refresh by remember { mutableIntStateOf(0) }
    val machine = selected
    var page by rememberSaveable { mutableIntStateOf(0) }
    var tool by remember { mutableStateOf<String?>(null) }
    fun choose(id: String) {
        selected = id
        restored = true
        switching = false
        tool = null
        message = null
    }
    LaunchedEffect(machine) {
        if (machine != null) withContext(Dispatchers.IO) {
            runCatching { store.rememberServer(session, machine) }
        }
    }
    val label = directory?.machines?.find { it.id == machine }?.name
    var plan by remember(machine) { mutableStateOf<GoogleHealth?>(null) }
    plan?.let { GooglePlannerScreen(api, session, it, expired) { plan = null }; return }
    val activeTool = tool
    if (machine != null && activeTool != null) {
        BackHandler { tool = null }
        if (activeTool == "settings") GooglePolicyScreen(api, session, machine, expired) { tool = null }
        else if (activeTool == "team") GoogleTeamScreen(api, session, expired) { tool = null }
        else GoogleMachineTools(api, session, machine, activeTool, saver, expired, { tool = null }, label)
        return
    }
    if (adding) {
        key(session) {
            AddMachine(load = { api.invitation(session, it) }, confirm = {
                choose(api.claim(session, it))
                page = 0
            },
                close = { adding = false; refresh++ },
                expired = expired)
        }
        return
    }
    val view = monitorView(page)
    var state by remember(session, machine) { mutableStateOf<AppState?>(null) }
    val recent = remember(session, machine) { mutableStateMapOf<String, AppState>() }
    var activity by remember(session, machine) { mutableStateOf<GoogleHealth?>(null) }
    var basicActivity by remember(session, machine) { mutableStateOf(false) }
    var availableTools by remember(session, machine) { mutableStateOf<Set<String>?>(null) }
    var toolError by remember(session, machine) { mutableStateOf<String?>(null) }
    LaunchedEffect(machine, page, refresh, lifecycle) {
        if (machine == null || page != 5) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                try {
                    val result = api.extension(session, "tools", buildJsonObject { put("vm", machine) })
                    availableTools = result.serverTools(machine)
                    toolError = null
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    availableTools = emptySet()
                    when ((e as? Rejected)?.status) {
                        401, 403 -> { expired(); break }
                        404, 405 -> {
                            toolError = "This bridge does not provide inventory, session history or watchdog data for this server."
                            break
                        }
                        else -> toolError = "Couldn’t load server tools. Tap Refresh to retry."
                    }
                }
                delay(60000L)
            }
        }
    }
    val openHealth = {
        state = null
        message = null
        showingHealth = true
    }
    if (showingHealth) {
        key(session) {
            var destination by remember(session) { mutableStateOf<String?>(null) }
            val screen = destination
            if (screen == "team") GoogleTeamScreen(api, session, expired) { destination = null }
            else if (screen != null) GooglePolicyScreen(api, session, screen, expired) { destination = null }
            else GoogleHealthScreen(initialVm = machine, saver = saver, load = {
                val data = api.health(session)
                if (machine == null) data else data.onlyMachine(machine)
            },
                manage = { destination = it }, team = { destination = "team" },
                snooze = { id, seconds ->
                    api.extension(session, "snooze", buildJsonObject { put("id", id); put("seconds", seconds) })
                },
                acknowledge = { api.acknowledge(session, it) }, expired = expired,
                back = { showingHealth = false }, logout = logout,
                push = { GooglePushControl(api, session, it) })
        }
        return
    }
    var directoryError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(lifecycle, refresh, switching, machine) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                try {
                    val rows = api.machines(session)
                    directory = rows
                    directoryError = null
                    if (!restored) {
                        val last = withContext(Dispatchers.IO) { store.currentServer(session) }
                        restored = true
                        rows.resumeServer(last)?.let { choose(it) }
                    } else if (machine != null && rows.machines.none { it.id == machine }) {
                        selected = null
                        switching = false
                        page = 0
                        message = null
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (e is Rejected && e.status in listOf(401, 403)) { expired(); break }
                    directoryError = "Couldn’t refresh servers. Check your connection."
                }
                delay(if (saver || machine != null && !switching) 60000L else 15000L)
            } while (isActive)
        }
    }
    DisposableEffect(lifecycle, session, machine) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                state = null
                recent.clear()
                activity = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val needsActivity = page == 4 || page == 5
    val overview = page == 0
    LaunchedEffect(session, lifecycle, refresh, machine, view, saver, needsActivity, overview) {
        if (machine == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var failures = 0
            var historyAt = 0L
            while (isActive) {
                try {
                    if (needsActivity) {
                        if (!basicActivity) {
                            try { activity = api.health(session).onlyMachine(machine) }
                            catch (e: Rejected) {
                                if (e.status !in listOf(404, 405)) throw e
                                activity = null
                                basicActivity = true
                            }
                        }
                        if (basicActivity) state = api.read(session, machine, "history")
                    } else {
                        // Keep two-second polls small. Reconcile with server history once a minute.
                        val previous = state?.snapshot
                        val requestView = if (overview && (previous == null || historyAt == 0L ||
                            previous.capturedAt - historyAt >= 60000L)) "history" else view
                        val received = api.read(session, machine, requestView)
                        val next = requireNotNull(received.snapshot)
                        if (requestView == "history") historyAt = next.capturedAt
                        val updated = if (overview && requestView == "summary" && previous != null)
                            received.copy(snapshot = next.withOverviewSamples(previous)) else received
                        state = updated
                        recent[requestView] = updated
                    }
                    message = null
                    failures = 0
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    state = null
                    activity = null
                    recent.clear()
                    if (e is Rejected && (e.status == 401 || e.status == 403)) {
                        expired()
                        break
                    }
                    if (e is Rejected && e.status in listOf(404, 405)) {
                        message = if (needsActivity) "Activity is unavailable from this bridge. Server monitoring is still available."
                            else "Reading unavailable. Check the server list or retry."
                        if (!needsActivity) switching = true
                        delay(60000L)
                        continue
                    }
                    failures = (failures + 1).coerceAtMost(4)
                    val problem = if (needsActivity) "Couldn’t refresh activity." else "No fresh reading."
                    message = "$problem Retrying in ${monitorDelay(failures, saver)} seconds."
                }
                delay(if (overview && !saver && failures == 0) 2000L else monitorDelay(failures, saver) * 1000L)
            }
        }
    }
    if (machine == null) {
        MachinePicker(directory, directoryError, onOpen = ::choose, retry = { refresh++ }, logout = logout,
            add = { adding = true }, offline = { GoogleOfflineSummary(session) })
    } else key(machine) {
        val candidate = if (view == "summary") state else recent[view]
        val visible by key(view, candidate?.readingsAt) {
            val remaining = (candidate?.snapshot?.capturedAt ?: 0) + 45_000L - System.currentTimeMillis()
            produceState(candidate?.takeIf { remaining in 1..105_000L }, candidate) {
                if (value != null) { delay(remaining); value = null }
            }
        }
        val name = label ?: state?.snapshot?.host ?: activity?.machines?.get(machine)?.name ?: "Connecting…"
        val expiredMessage = if (!needsActivity && candidate != null && visible == null)
            "Reading expired. Waiting for the next update." else null
        VmDashboard(visible, message ?: expiredMessage, { basicActivity = false; refresh++ }, onMachines = { switching = true },
            logout = logout, page = page, select = { if (monitorView(page) != monitorView(it) || (page >= 4) != (it >= 4)) message = null; page = it },
            health = if (basicActivity) null else openHealth, basicActivity = basicActivity,
            name = name, activity = activity, openTool = { tool = it }, tools = availableTools.orEmpty(), options = {
                if (availableTools == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                toolError?.let { Text(it, color = Muted) }
                activity?.let { snapshot -> DirectoryRow("Maintenance planner") { plan = snapshot } }
                if (activity?.teamsAvailable == true) DirectoryRow("Team access") { tool = "team" }
                GoogleConnectionSettings(null, saver) { saver = it; saveGoogleDataSaver(context, it) }
                GooglePrivacySettings(session)
            })
        if (switching) ServerSwitcher(directory, machine, directoryError, ::choose,
            add = { switching = false; adding = true }, dismiss = { switching = false })
    }
}

internal fun Snapshot.withOverviewSamples(previous: Snapshot): Snapshot {
    val elapsed = capturedAt / 1000 - previous.capturedAt / 1000
    if (elapsed !in 0L..60L || host != previous.host) return this
    val delta = elapsed.toInt()
    val live = buildList {
        previous.liveHistory.forEach {
            val age = it.secondsAgo + delta
            if (age in 1..60) add(it.copy(secondsAgo = age))
        }
        if (delta > 10) add(ResourcePoint(1, null, null))
        add(ResourcePoint(0, cpu, ram))
    }
    return copy(liveHistory = live, history = previous.history.map { it.copy(secondsAgo = it.secondsAgo + delta) })
}

internal fun JsonObject.serverTools(id: String): Set<String> {
    require(get("vm")?.jsonPrimitive?.content == id)
    return setOf("history", "inventory", "watchdog").filterTo(mutableSetOf()) { get(it) is JsonObject }
}

internal fun GoogleHealth.onlyMachine(id: String): GoogleHealth {
    if (id !in machines) throw Rejected(404)
    return copy(machines = mapOf(id to machines.getValue(id)), incidents = incidents.filter { it.vm == id },
        events = events.filter { it.vm == id })
}

@Composable
internal fun GoogleWelcome(busy: Boolean, message: String?, back: (() -> Unit)? = null, login: () -> Unit) {
    OnboardingScaffold(onBack = back, footer = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            message?.let { Text(it, color = Signal) }
            CossOutlinedButton(onClick = login, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Image(GoogleMark, null, Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text(if (busy) "Connecting…" else "Continue with Google")
            }
        }
    }) {
        OnboardingBody(centered = true) {
            OnboardingHeadline("RDPMonitor")
            Spacer(Modifier.height(10.dp))
            Text("Sign in to see your servers.", color = Muted)
        }
    }
}

internal fun monitorView(page: Int) = when (page) {
    1 -> "history"
    2 -> "network"
    else -> "summary"
}

internal fun pollSeconds(failures: Int) = when (failures) {
    0, 1 -> 10
    2 -> 20
    3 -> 40
    else -> 60
}

@Composable
internal fun VmDashboard(state: AppState?, message: String?, retry: () -> Unit,
                             onMachines: () -> Unit = {}, logout: (() -> Unit)? = null,
                             page: Int, select: (Int) -> Unit, health: (() -> Unit)? = null,
                             name: String = state?.snapshot?.host ?: "Selected VM", activity: GoogleHealth? = null,
                             openTool: ((String) -> Unit)? = null, direct: Boolean = false,
                             privateServers: (() -> Unit)? = null, basicActivity: Boolean = false,
                             tools: Set<String> = setOf("history", "inventory", "watchdog"),
                             options: @Composable () -> Unit = {}) {
    val switch = LocalSwitchSource.current
    val connect = privateServers ?: { switch(Source.Private) }
    BackHandler(enabled = page != 0) { select(0) }
    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.safeDrawingPadding().fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 18.dp)) {
                if (direct) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (page != 0) TextButton(onClick = { select(0) }) { Text("Back") }
                    else TextButton(onClick = onMachines) { Text("Linked VMs") }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = retry) { Text("Refresh") }
                } else {
                    val healthVm = activity?.machines?.values?.singleOrNull()
                    val status = when {
                        page >= 4 && healthVm != null -> if (healthVm.contact == Contact.ONLINE) "Connected" else healthVm.contact.label
                        state?.snapshot != null -> "Connected"
                        message != null -> "No fresh reading"
                        else -> "Connecting…"
                    }
                    val time = if (page >= 4 && healthVm != null) healthVm.lastSeen?.times(1000L) else state?.snapshot?.capturedAt
                    ShellTopBar(name, status, serverCaption(status, time), onServers = onMachines,
                        onBack = if (page in 1..3) ({ select(0) }) else null, onRefresh = retry)
                }
                if (direct && (page in 1..3 || page == 0 && state?.snapshot == null)) Text(name, style = MaterialTheme.typography.titleMedium)
                key(page) {
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        val sample = state?.snapshot
                        if (page == 5) {
                            var search by remember { mutableStateOf<String?>(null) }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) { PageTitle("Server tools", "") }
                                IconButton(onClick = { search = if (search == null) "" else null }) {
                                    Icon(Icons.Outlined.Search, "Search tools")
                                }
                            }
                            search?.let { CossField("Search functions", it, { value -> search = value }) }
                            if (!direct && search == null) CossOutlinedButton(onClick = onMachines, modifier = Modifier.fillMaxWidth()) {
                                Text("Switch server")
                            }
                            val entries = buildList {
                                add(ServerTool("Resource history", "CPU and memory over time") { select(1) })
                                add(ServerTool("Disks", "Storage and free space") { select(3) })
                                if (openTool != null) {
                                    if ("history" in tools) add(ServerTool("History & sessions", "Recorded readings and sessions") { openTool("history") })
                                    if ("inventory" in tools) add(ServerTool("Windows inventory", "System and installed software") { openTool("inventory") })
                                    if ("watchdog" in tools) add(ServerTool("Application watchdog", "Monitored programs and services") { openTool("watchdog") })
                                    if (!basicActivity) add(ServerTool("Settings & alerts", "Thresholds and maintenance") { openTool("settings") })
                                }
                                health?.let { add(ServerTool("Health & incidents", "Review and acknowledge alerts", open = it)) }
                            }
                            val filtered = entries.filter { "${it.title} ${it.summary}".contains(search.orEmpty().trim(), ignoreCase = true) }
                            if (filtered.isEmpty()) Notice("No matching tools.") else ServerToolList(filtered)
                            activity?.machines?.values?.singleOrNull()?.let { BackupCard(it); GoogleInsights(it.insights) }
                            if (direct) DirectoryRow("Linked VM tools", onClick = onMachines)
                            if (!direct) message?.let { Notice(it, true) }
                            if (direct) Section("Private administration", "Files, backups and remote actions require a separate passkey approval. Check the server address before continuing.") {
                                OutlinedButton(onClick = connect) { Text("Private server connections") }
                            }
                            options()
                            logout?.let { TextButton(onClick = it) { Text("Sign out") } }
                        } else if (page == 4) {
                            PageTitle("Activity", "")
                            if (activity != null) {
                                val vm = activity.machines.values.single()
                                Text("${vm.contact.label} · ${vm.openCount} open incidents")
                                activity.incidents.filter { it.resolved == null }.forEach { Notice(it.title, it.critical) }
                                health?.let { DirectoryRow("Review incidents", onClick = it) }
                                RecentActivity(remember(activity.events) {
                                    val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                                    activity.events.map {
                                        Incident(it.title, "", format.format(java.util.Date(it.at * 1000)) + " · device time")
                                    }
                                })
                            } else if (basicActivity) {
                                Text("Incident history is unavailable on this bridge.", color = Muted)
                                if (sample != null) {
                                    MetricRow("Sessions", sample.sessions?.toString() ?: "Unavailable")
                                    ResourceHistory(sample, receivedAt = state.readingsAt)
                                } else Text(message ?: "Waiting for a fresh reading.")
                            } else if (direct) {
                                Text("Direct reports resource readings only. Select the corresponding linked VM for events and incidents.")
                                OutlinedButton(onClick = onMachines) { Text("Linked VMs") }
                            } else Text(message ?: "Loading activity…")
                        } else if (sample == null) {
                            Text(message ?: "Connecting to Windows…")
                            if (direct) OutlinedButton(onClick = connect) { Text("Private server connections") }
                            else if (message != null) OutlinedButton(onClick = retry) { Text("Retry now") }
                            else LinearProgressIndicator(Modifier.fillMaxWidth())
                        } else when (page) {
                            1 -> ResourceHistory(sample, receivedAt = state.readingsAt)
                            2 -> {
                                if (direct) {
                                    Text("Direct does not report bandwidth. Choose a linked VM for network readings.")
                                    OutlinedButton(onClick = onMachines) { Text("Linked VMs") }
                                } else MachineNetwork(sample, state.readingsAt)
                            }
                            3 -> MachineStorage(sample)
                            else -> {
                                OverviewScreen(sample, state, onBandwidth = { select(2) }, onHistory = { select(1) }, monitoringOnly = true)
                                DirectoryRow("Disks") { select(3) }
                                if (direct) OutlinedButton(onClick = connect) { Text("Private server connections") }
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("section-navigation"), contentAlignment = Alignment.Center) {
                    FunctionDock(null, when (page) {
                        2 -> Destination.Bandwidth
                        4 -> Destination.Activity
                        5 -> Destination.More
                        else -> Destination.Overview
                    }, overview = { select(0) }, open = { select(5) }, more = { select(5) },
                        bandwidth = { select(2) }, activity = { select(4) })
                }
            }
        }
    }
}
