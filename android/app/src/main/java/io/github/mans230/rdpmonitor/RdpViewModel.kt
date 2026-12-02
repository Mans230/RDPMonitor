package io.github.mans230.rdpmonitor

import android.app.Application
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.mans230.rdpmonitor.alerting.PhoneAlerts
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.network.ShortCodePairing
import io.github.mans230.rdpmonitor.core.security.*
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.core.storage.SnapshotStore
import io.github.mans230.rdpmonitor.data.DemoData
import io.github.mans230.rdpmonitor.feature.fleet.FleetAlerts
import io.github.mans230.rdpmonitor.feature.fleet.FleetCardData
import io.github.mans230.rdpmonitor.feature.fleet.fleetCards
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import io.github.mans230.rdpmonitor.feature.more.Tool
import io.github.mans230.rdpmonitor.surface.SurfaceCache

enum class Destination(val title: String) { Overview("Overview"), Bandwidth("Bandwidth"), Activity("Activity"), Files("Files"), More("More"), Fleet("Fleet") }
data class ToolReview(val tool: Tool, val payload: JsonObject, val profileId: String, val nonce: String, val createdAt: Long)
data class AppState(val profiles: List<ServerProfile> = emptyList(), val selected: ServerProfile? = null,
    val demo: Boolean = false, val snapshot: Snapshot? = null, val destination: Destination = Destination.Overview,
    val busy: Boolean = false, val message: String? = null, val connected: Boolean = false,
    val documents: Map<String, JsonElement> = emptyMap(), val documentErrors: Map<String, String> = emptyMap(),
    val documentLoading: Boolean = false, val actionBusy: Boolean = false, val review: ToolReview? = null,
    val actionResult: JsonElement? = null, val administration: Boolean = false, val connectionScreen: Boolean = false,
    val requestedScope: String = "monitoring:read", val pairingCode: String? = null, val pairingUrl: String? = null,
    val operationTitle: String = "Operation", val operationServer: String = "", val operationVisible: Boolean = false,
    val diagnostics: Set<String> = emptySet(), val editingTool: Tool? = null, val formValues: Map<String, String> = emptyMap(),
    val diagnosticOp: String = "diagnose", val diagnosticArgument: String = "", val readingsStale: Boolean = false,
    val snapshotFromCache: Boolean = false, val pairingExpiresAt: Long = 0, val shortPairingCode: String? = null,
    val screen: ScreenState = ScreenState(), val hardening: HardeningState = HardeningState(),
    val connectPending: Boolean = false)

/** A disconnected transport must retain no observations or selections from its former server. */
internal fun AppState.disconnected(message: String? = null) = AppState(profiles = profiles, message = message)

/**
 * One in-memory screen capture lifecycle. Pixels live only here: no disk cache,
 * no persisted copy, no placeholder image kept between versions.
 */
data class ScreenState(val loading: Boolean = false, val image: ImageBitmap? = null,
    val capturedAt: Long? = null, val failure: String? = null) {
    val denied: Boolean get() = failure?.startsWith("Screen view requires") == true
}

/** Hardening posture parsed from the read-only `/api/diag?op=harden` report. */
data class HardeningCheck(val label: String, val status: HardeningStatus, val detail: String)
enum class HardeningStatus { Pass, Fail, Warn, Unknown }
data class HardeningState(val loading: Boolean = false, val checks: List<HardeningCheck> = emptyList(),
    val guidance: List<String> = emptyList(), val error: String? = null, val reportUnavailable: Boolean = false)

/**
 * Projection of the localized plain-text `/harden` report into checks.
 * Missing sections stay Unknown: the app never guesses a posture the server did not report.
 */
internal fun hardeningProjection(text: String): List<HardeningCheck> {
    val lines = text.lines()
    fun section(keyword: String) = lines.firstOrNull { keyword in it.lowercase() }?.trim()
    fun answer(line: String?): String? {
        line ?: return null
        // Keep what follows the report label: after a colon when present, else the whole line.
        return when (val colon = line.indexOf(':')) {
            -1 -> line.trimStart('[', 'X', '!', 'W', 'A', 'R', 'N', 'O', 'K', ']', ' ')
            else -> line.substring(colon + 1).trim()
        }.take(160)
    }
    fun check(keyword: String, label: String, pass: Regex, fail: Regex?, warn: Regex?, unknownDetail: String): HardeningCheck {
        val answerText = answer(section(keyword)) ?: return HardeningCheck(label, HardeningStatus.Unknown, unknownDetail)
        val status = when {
            answerText.isEmpty() -> HardeningStatus.Unknown
            pass.containsMatchIn(answerText) -> HardeningStatus.Pass
            warn != null && warn.containsMatchIn(answerText) -> HardeningStatus.Warn
            fail != null && fail.containsMatchIn(answerText) -> HardeningStatus.Fail
            else -> HardeningStatus.Unknown
        }
        return HardeningCheck(label, status, answerText)
    }
    // Numeric lockout thresholds override the keywords: 0 is a fail, any positive value is a pass.
    val lockoutAnswer = answer(section("lock"))
    val lockoutStatus = when {
        lockoutAnswer == null || lockoutAnswer.isEmpty() -> HardeningStatus.Unknown
        Regex("""\b0\b|disab|no limits""", RegexOption.IGNORE_CASE).containsMatchIn(lockoutAnswer) -> HardeningStatus.Fail
        Regex("""\d*[1-9]\d*""").containsMatchIn(lockoutAnswer) -> HardeningStatus.Pass
        else -> HardeningStatus.Unknown
    }
    val lockoutDetail = lockoutAnswer ?: "The report did not include a lockout threshold."
    return listOf(
        check("nla", "Network Level Authentication",
            pass = Regex("""\b1\b|activ|enab""", RegexOption.IGNORE_CASE),
            fail = Regex("""\b0\b|disab|off""", RegexOption.IGNORE_CASE),
            warn = null,
            unknownDetail = "The report did not include an NLA answer."),
        HardeningCheck("Account lockout policy", lockoutStatus,
            if (lockoutDetail.isEmpty()) "The report did not include a lockout threshold." else lockoutDetail),
        check("administrat", "Administrator account",
            pass = Regex("""renamed|not found|no default|OK""", RegexOption.IGNORE_CASE),
            fail = null,
            warn = Regex("""default name|original name|rename""", RegexOption.IGNORE_CASE),
            unknownDetail = "The report did not include an administrator-name answer."))
}

/** Fix guidance mirroring /harden fix; shown instead of wiring an unreviewed mutation. */
private val hardeningGuidance = listOf(
    "NLA: run '/harden fix' on the server console or in the web panel to enable Network Level Authentication.",
    "Lockout: '/harden fix' sets a lockout threshold of 10 failed attempts; choose your own policy with 'net accounts /lockoutthreshold:<n>'.",
    "Administrator name: rename the built-in Administrator account in Windows (lusrmgr.msc) after checking nothing depends on the old name.",
    "Each change requires a reviewed confirmation on the server; re-run the hardening report afterwards to verify.")

internal fun savedConnectionScope(profile: ServerProfile, session: AppSession?, now: Long): String =
    session?.takeIf { it.profileId == profile.id && it.origin == profile.origin && it.expiresAt > now && it.scope in setOf("monitoring:read", "administration") }?.scope ?: "monitoring:read"

internal fun shiftHistory(points: List<ResourcePoint>, from: Long, to: Long): List<ResourcePoint> {
    val delta = (to / 1000) - (from / 1000)
    if (delta == 0L) return points
    if (delta < 0 || delta > HISTORY_RETENTION_SECONDS) return emptyList()
    return points.mapNotNull { point ->
        val age = point.secondsAgo + delta.toInt()
        point.copy(secondsAgo = age).takeIf { age <= HISTORY_RETENTION_SECONDS }
    }
}

/**
 * Merges an incremental /api/history page into the recorded series. Existing gap markers are dropped and
 * recalculated so a server restart or a long closed app still renders as a gap instead of a joined line.
 */
internal fun mergeHistory(existing: List<ResourcePoint>, incoming: List<ResourcePoint>): List<ResourcePoint> {
    val ordered = (existing + incoming).filterNot { it.isGap() }
        .filter { it.secondsAgo in 0..HISTORY_RETENTION_SECONDS }
        .associateBy { it.secondsAgo }.values.sortedByDescending { it.secondsAgo }
    val result = mutableListOf<ResourcePoint>()
    ordered.forEach { point ->
        val previous = result.lastOrNull()
        if (previous != null && previous.secondsAgo - point.secondsAgo > HISTORY_GAP_SECONDS)
            result.add(ResourcePoint(point.secondsAgo + 1, null, null))
        result.add(point)
    }
    return result
}

/** Healthy foreground polling only: live pages read the server's two-second sampler, other pages idle at five. */
internal const val LIVE_POLL_MILLIS = 2_000L
internal const val IDLE_POLL_MILLIS = 5_000L
internal const val POLL_BACKOFF_CAP_MILLIS = 60_000L
internal const val HISTORY_CACHE_MILLIS = 60_000L
internal val LIVE_POLL_PAGES = setOf(Destination.Overview, Destination.Activity, Destination.Bandwidth)

/** 5s → 10s → 20s → 40s → 60s, then 60s. The polling loop resets the attempt counter after a success. */
internal fun retryDelayMillis(attempt: Int): Long =
    minOf(POLL_BACKOFF_CAP_MILLIS, 5_000L shl attempt.coerceIn(0, 4))

internal fun pollDelayMillis(livePage: Boolean): Long = if (livePage) LIVE_POLL_MILLIS else IDLE_POLL_MILLIS

/** /api/history is cached for at least a minute, and one in-flight request is never duplicated. */
internal fun historyRefreshDue(profileId: String, trackedProfileId: String?, lastFetchedAt: Long, now: Long,
    inFlight: Boolean): Boolean =
    !inFlight && (trackedProfileId != profileId || now - lastFetchedAt >= HISTORY_CACHE_MILLIS)

internal class InvitationPrompt(
    val invitation: PhoneInvitation,
    val working: Boolean = false,
    val error: String? = null,
)

class RdpViewModel internal constructor(application: Application, private val api: PanelApi,
    private val snapshots: SnapshotStore = SnapshotStore(application)): AndroidViewModel(application) {
    constructor(application: Application) : this(application, PanelApi(), SnapshotStore(application))

    private class ShortCodeAttempt(val pairing: ShortCodePairing, val owner: String, val deadline: Long)

    private val store = DeviceStore(application)
    private val _state = MutableStateFlow(AppState(profiles = store.profiles()))
    val state = _state.asStateFlow()
    private val _invitationPrompt = MutableStateFlow<InvitationPrompt?>(null)
    internal val invitationPrompt = _invitationPrompt.asStateFlow()

    private var pollJob: Job? = null
    private var manualRefreshJob: Job? = null
    private var resourceHistoryJob: Job? = null
    private var historyProfileId: String? = null
    private var historyLatestAt: Double? = null
    private var historyFetchedAt = 0L
    private var persistedProfileId: String? = null
    private var persistedAt = 0L
    private val refreshSignal = Channel<Unit>(Channel.CONFLATED)
    private var documentJob: Job? = null
    private var documentGeneration = 0
    private val diagnosticJobs = mutableMapOf<String, Job>()
    private val iconFetches = Semaphore(2)
    private val appIcons = LinkedHashMap<Pair<String, String>, Pair<Long, String?>>(24, .75f, true)
    private val iconUnavailable = mutableSetOf<String>()
    private var shortCodeAttempt: ShortCodeAttempt? = null
    private var foreground = false
    init {
        val pending = store.pending()
        if (pending != null && System.currentTimeMillis() - pending.createdAt in 0..600_000) {
            val profile = store.profiles().firstOrNull { it.id == pending.profileId && it.origin == pending.origin }
            if (profile != null && store.accountOwner() != null) _state.update { it.copy(selected = profile, requestedScope = pending.scope,
                pairingCode = BrowserPairing.matchCode(BrowserPairing.challenge(pending.verifier)), pairingUrl = store.pendingUrl(), pairingExpiresAt = pending.createdAt + 600_000) }
        } else { store.pending(null); store.pendingUrl(null) }
    }

    internal fun receivePairingLink(link: String) {
        if (_state.value.busy || _state.value.actionBusy) return
        val invite = runCatching { PhoneInvitation.parse(link) }.getOrNull()
        if (invite == null) {
            _state.update { it.copy(message = "This is not a valid RDPMonitor pairing link.") }
            return
        }
        _invitationPrompt.value = InvitationPrompt(invite)
    }

    internal fun dismissInvitation() {
        if (_invitationPrompt.value?.working != true) _invitationPrompt.value = null
    }

    internal fun acceptInvitation() {
        val owner = store.accountOwner() ?: return
        val prompt = _invitationPrompt.value ?: return
        if (prompt.working || prompt.error != null || _state.value.busy || _state.value.actionBusy) return
        val invite = prompt.invitation
        val profile = store.profiles().firstOrNull { it.origin == invite.origin }
            ?: ServerProfile(name = java.net.URI(invite.origin).host.substringBefore('.').take(60),
                origin = invite.origin)
        val prior = store.session(profile.id)
        if (prior?.scope == "administration" && prior.expiresAt > System.currentTimeMillis()) {
            _invitationPrompt.value = InvitationPrompt(invite, error = "This server already has an administration connection. Use it from Server connections.")
            return
        }

        clearShortCodePairing()
        _invitationPrompt.value = InvitationPrompt(invite, working = true)
        _state.update { it.copy(busy = true) }
        cancelPolling()
        viewModelScope.launch {
            try {
                when (val result = api.claimInvitation(profile, invite)) {
                    is DataResult.Ready -> {
                        if (store.accountOwner() != owner) {
                            _invitationPrompt.value = null
                            api.logout(profile, result.value)
                            return@launch
                        }
                        try {
                            store.session(result.value)
                            store.save(profile)
                            SurfaceCache.select(getApplication(), profile)
                        } catch (error: Exception) {
                            api.logout(profile, result.value)
                            throw error
                        }
                        cancelPairing()
                        documentJob?.cancel(); documentGeneration++
                        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
                        _state.value = AppState(profiles = store.profiles(), selected = profile,
                            connectionScreen = true, busy = true)
                        _invitationPrompt.value = null
                        refresh(profile)
                        _state.update { it.copy(connectionScreen = !it.connected, connectPending = !it.connected) }
                    }
                    else -> {
                        val message = when (result) {
                            is DataResult.Failed -> result.message
                            else -> (api.health(profile) as? DataResult.Ready)?.value?.takeIf { it.pairingDisabled }?.pairingMessage
                                ?: "This server does not support invitation pairing. Enter its private address to pair."
                        }
                        _invitationPrompt.value = InvitationPrompt(invite, error = message)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _invitationPrompt.value = InvitationPrompt(invite, error = "Could not save this connection securely. Create a fresh pairing link and try again.")
            } finally {
                _state.update { it.copy(busy = false) }
                foreground(foreground)
            }
        }
    }

    fun preview() {
        if (_state.value.actionBusy) return
        SurfaceCache.select(getApplication(), null)
        cancelPairing(); cancelPolling(); documentJob?.cancel(); documentGeneration++
        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
        _state.value = AppState(profiles = store.profiles(), demo = true, snapshot = DemoData.snapshot())
    }
    fun appIdentityChanged() {
        clearShortCodePairing()
        SurfaceCache.select(getApplication(), null)
        appIcons.clear()
        iconUnavailable.clear()
        persistedProfileId = null; persistedAt = 0
        historyProfileId = null; historyLatestAt = null; historyFetchedAt = 0
        cancelPolling(); documentJob?.cancel(); documentGeneration++
        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
        _state.value = AppState(profiles = store.profiles())
    }
    fun signOutApp(): Boolean {
        if (_state.value.actionBusy || _state.value.busy) return false
        cancelPairing()
        val sessions = store.profiles().mapNotNull { profile -> store.session(profile.id)?.let { profile to it } }
        store.clearSessions()
        snapshots.clearAll()
        appIdentityChanged()
        viewModelScope.launch { sessions.forEach { (profile, session) -> api.logout(profile, session) } }
        return true
    }
    fun connectScreen() { cancelPolling(); documentJob?.cancel(); documentGeneration++; _state.update { it.copy(connectionScreen = true, connectPending = false, message = null, documents = emptyMap(), documentErrors = emptyMap(), review = null, actionResult = null, operationVisible = false, editingTool = null, formValues = emptyMap(), documentLoading = false) } }
    fun closeConnections() { clearShortCodePairing(); _state.update { it.copy(connectionScreen = false) }; foreground(foreground) }
    fun destination(value: Destination) { _state.update { it.copy(destination = value, editingTool = null, formValues = emptyMap()) } }
    fun chooseScope(scope: String) { if (scope !in setOf("monitoring:read", "administration")) return; cancelPairing(); _state.update { it.copy(requestedScope = scope) } }
    fun cancelPairing() {
        clearShortCodePairing()
        store.pending(null); store.pendingUrl(null)
        _state.update { it.copy(pairingCode = null, pairingUrl = null, pairingExpiresAt = 0, message = null) }
    }

    private fun clearShortCodePairing() {
        shortCodeAttempt = null
        _state.update { it.copy(shortPairingCode = null) }
    }
    fun expirePairing() {
        if (_state.value.pairingUrl != null && System.currentTimeMillis() >= _state.value.pairingExpiresAt) {
            cancelPairing(); _state.update { it.copy(message = "Approval expired. Connect again.") }
        }
    }
    fun reconnect(management: Boolean = false) {
        val profile = _state.value.selected ?: return
        val scope = if (management) "administration" else store.session(profile.id)?.scope ?: _state.value.requestedScope
        _state.update { it.copy(requestedScope = scope, connectionScreen = true) }
        connect(profile.name, profile.origin, forcePair = true)
    }
    fun editTool(tool: Tool, initial: Map<String, String>) { _state.update { it.copy(editingTool = tool, formValues = tool.fields.associate { field -> field.key to initial[field.key].orEmpty() }) } }
    fun updateForm(key: String, value: String) { _state.update { it.copy(formValues = it.formValues + (key to value)) } }
    fun closeForm() { _state.update { it.copy(editingTool = null, formValues = emptyMap()) } }
    fun dismissOperation() { if (!_state.value.actionBusy) _state.update { it.copy(operationVisible = false, actionResult = null) } }
    fun showOperation() { _state.update { it.copy(operationVisible = true) } }
    fun hideOperation() { _state.update { it.copy(operationVisible = false) } }
    fun diagnosticInput(op: String, argument: String) { _state.update { it.copy(diagnosticOp = op, diagnosticArgument = argument) } }
    fun remove(profile: ServerProfile) {
        if (_state.value.busy || _state.value.actionBusy) return
        if (store.profiles().none { it.id == profile.id && it.origin == profile.origin }) return
        if (store.pending()?.profileId == profile.id) cancelPairing()
        val session = store.session(profile.id)
        store.remove(profile.id)
        snapshots.clear(profile.id)
        if (_state.value.selected?.id == profile.id) appIdentityChanged()
        else _state.update { it.copy(profiles = store.profiles()) }
        if (session != null && session.expiresAt > System.currentTimeMillis()) viewModelScope.launch { api.logout(profile, session) }
    }
    fun clearMessage() { _state.update { it.copy(message = null) } }

    fun startNewServer() {
        if (_state.value.busy || _state.value.actionBusy) return
        cancelPairing()
        appIdentityChanged()
        _state.update { it.copy(connectionScreen = true) }
    }

    fun connectSaved(profile: ServerProfile) {
        if (_state.value.busy || _state.value.actionBusy) return
        if (store.accountOwner() == null) { _state.update { it.copy(message = "Choose a workspace first.") }; return }
        val owned = store.profiles().firstOrNull { it.id == profile.id && it.origin == profile.origin } ?: return
        val session = store.session(owned.id)
        _state.update { it.copy(requestedScope = savedConnectionScope(owned, session, System.currentTimeMillis())) }
        connect(owned.name, owned.origin)
    }

    internal fun fleetOwner(): String? = store.accountOwner()

    internal suspend fun loadFleet(owner: String): List<FleetCardData>? {
        if (owner != store.accountOwner() || _state.value.demo) return null
        val cards = withContext(Dispatchers.IO) {
            fleetCards(store.profiles(owner), System.currentTimeMillis(),
                sessionFor = { store.session(it.id, owner) },
                snapshotFor = { snapshots.loadCached(it, owner) },
                alertsFor = { profile ->
                    val alerts = runCatching { PhoneAlerts.state(getApplication(), profile, owner) }.getOrNull()
                    alerts?.let { FleetAlerts(it.book.activeSummary, it.book.lastSummary, it.mutedUntil) }
                        ?.takeIf { it.active != null || it.lastIncident != null || it.mutedUntil > 0 }
                })
        }
        return cards.takeIf { owner == store.accountOwner() && !_state.value.demo }
    }

    fun connect(name: String, input: String, forcePair: Boolean = false) =
        connect(name, input, forcePair, browserOnly = false)

    internal fun connectInBrowser(name: String, input: String) =
        connect(name, input, forcePair = false, browserOnly = true)

    private fun connect(name: String, input: String, forcePair: Boolean, browserOnly: Boolean) {
        if (_state.value.busy || _state.value.actionBusy) return
        val owner = store.accountOwner()
        if (owner == null) { _state.update { it.copy(message = "Choose a workspace first.") }; return }
        val scope = _state.value.requestedScope
        val origin = runCatching { PrivateOrigin.parse(input) }.getOrElse {
            _state.update { state -> state.copy(message = "Enter a valid private HTTPS server address.") }; return
        }
        if (name.trim().length !in 1..60) { _state.update { it.copy(message = "Enter a server name (1–60 characters).") }; return }
        val profile = store.profiles().firstOrNull { it.origin == origin }?.copy(name = name.trim())
            ?: ServerProfile(name = name.trim(), origin = origin)
        store.save(profile)
        SurfaceCache.select(getApplication(), profile)
        cancelPairing()
        cancelPolling()
        documentJob?.cancel(); documentGeneration++
        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
        viewModelScope.launch {
            _state.update { it.copy(profiles = store.profiles(), selected = profile, snapshot = null, demo = false, connected = false, busy = true, message = null,
                documents = emptyMap(), documentErrors = emptyMap(), actionResult = null, review = null, diagnostics = emptySet(), documentLoading = false,
                operationVisible = false, editingTool = null, formValues = emptyMap(), snapshotFromCache = false, readingsStale = false) }
            // A still-valid saved session must show its last reading immediately, never as live data.
            if (store.session(profile.id)?.let { it.profileId == profile.id && it.origin == profile.origin &&
                    it.expiresAt > System.currentTimeMillis() } == true) hydrateCache(profile)
            try {
                when (val health = api.health(profile)) {
                    is DataResult.Ready -> {
                        val session = store.session(profile.id)
                        if ((!forcePair && session != null && session.profileId == profile.id && session.scope == scope &&
                                session.origin == profile.origin && session.expiresAt > System.currentTimeMillis()) ||
                            (scope == "monitoring:read" && hasActiveAdministration(profile))) {
                            refresh(profile)
                        } else if (!health.value.pairingAvailable) {
                            _state.update { it.copy(message = health.value.pairingMessage) }
                        } else if (browserOnly || scope == "administration") {
                            beginBrowserPairing(profile, scope)
                        } else {
                            val started = SystemClock.elapsedRealtime()
                            when (val launch = api.beginShortCodePairing(profile)) {
                                is DataResult.Ready -> {
                                    if (store.accountOwner() != owner || _state.value.selected != profile) return@launch
                                    shortCodeAttempt = ShortCodeAttempt(launch.value, owner, started + launch.value.expiresIn * 1000L)
                                    _state.update { it.copy(shortPairingCode = launch.value.confirmationCode) }
                                }
                                DataResult.PairingUnavailable -> beginBrowserPairing(profile, scope)
                                is DataResult.Failed -> _state.update { it.copy(message = launch.message) }
                                DataResult.SignInRequired -> _state.update { it.copy(message = "Sign-in is required.") }
                            }
                        }
                    }
                    is DataResult.Failed -> _state.update { it.copy(message = health.message) }
                    else -> _state.update { it.copy(message = "Sign-in is required.") }
                }
            } finally { _state.update { it.copy(busy = false, connectionScreen = !it.connected && it.snapshot == null, connectPending = !it.connected && it.snapshot == null) }; foreground(foreground) }
        }
    }

    private suspend fun beginBrowserPairing(profile: ServerProfile, scope: String) {
        when (val launch = api.beginPairing(profile, scope)) {
            is DataResult.Ready -> {
                store.pending(launch.value.pending)
                store.pendingUrl(launch.value.url)
                val code = BrowserPairing.matchCode(BrowserPairing.challenge(launch.value.pending.verifier))
                _state.update { it.copy(pairingCode = code, pairingUrl = launch.value.url, message = null, pairingExpiresAt = launch.value.pending.createdAt + 600_000) }
            }
            else -> _state.update { it.copy(message = "App pairing is unavailable on this server.") }
        }
    }

    private fun hasActiveAdministration(profile: ServerProfile) =
        savedConnectionScope(profile, store.session(profile.id), System.currentTimeMillis()) == "administration"

    private fun isCurrent(attempt: ShortCodeAttempt): Boolean {
        val pending = attempt.pairing.pending
        val profile = _state.value.selected
        return shortCodeAttempt === attempt && store.accountOwner() == attempt.owner &&
            profile?.id == pending.profileId && profile.origin == pending.origin && !_state.value.demo
    }

    internal suspend fun pollShortCodePairing() {
        val attempt = shortCodeAttempt ?: return
        if (_state.value.shortPairingCode == null) return
        while (isCurrent(attempt)) {
            val remaining = attempt.deadline - SystemClock.elapsedRealtime()
            val result = if (remaining > 0) withTimeoutOrNull(remaining) { api.shortCodeStatus(attempt.pairing) } else null
            currentCoroutineContext().ensureActive()
            if (!isCurrent(attempt)) return
            when (result) {
                is DataResult.Ready -> result.value?.let {
                    finishShortCodePairing(attempt, it)
                    return
                }
                else -> {
                    clearShortCodePairing()
                    val message = when (result) {
                        null -> "Pairing code expired. Connect again for a new code."
                        is DataResult.Failed -> result.message
                        else -> "The server could not check code pairing. Start again."
                    }
                    _state.update { it.copy(message = message) }
                    return
                }
            }
            delay(minOf(3_000, (attempt.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)))
        }
    }

    private fun finishShortCodePairing(attempt: ShortCodeAttempt, callback: PairingCallback) {
        val profile = _state.value.selected ?: return
        _state.update { it.copy(shortPairingCode = null, busy = true) }
        viewModelScope.launch {
            try {
                if (!isCurrent(attempt)) return@launch
                if (hasActiveAdministration(profile)) {
                    refresh(profile)
                    return@launch
                }
                when (val result = api.exchange(callback)) {
                    is DataResult.Ready -> {
                        if (!isCurrent(attempt) || hasActiveAdministration(profile)) {
                            api.logout(profile, result.value)
                            if (isCurrent(attempt)) refresh(profile)
                            return@launch
                        }
                        try {
                            store.session(result.value)
                        } catch (_: Exception) {
                            api.logout(profile, result.value)
                            if (isCurrent(attempt)) _state.update { it.copy(message = "Could not save this connection securely. Connect again.") }
                            return@launch
                        }
                        refresh(profile)
                    }
                    else -> if (isCurrent(attempt)) {
                        val message = (result as? DataResult.Failed)?.message ?: "App sign-in could not be completed."
                        _state.update { it.copy(message = message) }
                    }
                }
            } finally {
                if (isCurrent(attempt)) {
                    clearShortCodePairing()
                    _state.update { it.copy(busy = false, connectionScreen = !it.connected, connectPending = !it.connected) }
                    foreground(foreground)
                }
            }
        }
    }

    fun hasPendingPairing() = store.accountOwner() != null && store.pending() != null
    fun callback(uri: String) {
        if (store.accountOwner() == null) { _state.update { it.copy(message = "Choose a workspace before approving a server.") }; return }
        val pending = store.pending()
        if (pending == null && shortCodeAttempt != null) return
        val parsed = runCatching { BrowserPairing.callback(uri, pending, System.currentTimeMillis()) }.getOrElse {
            _state.update { state -> state.copy(message = it.message ?: "Invalid sign-in response.") }; return
        }
        store.pending(null) // One callback attempt; a failed exchange starts a fresh sign-in.
        store.pendingUrl(null)
        val profile = store.profiles().firstOrNull { it.id == parsed.pending.profileId && it.origin == parsed.pending.origin }
            ?: run { _state.update { it.copy(message = "The server profile changed. Start sign-in again.") }; return }
        SurfaceCache.select(getApplication(), profile)
        viewModelScope.launch {
            _state.update { it.copy(busy = true, selected = profile, demo = false, snapshot = null, connected = false, pairingCode = null, pairingUrl = null) }
            try {
                if (parsed.pending.scope == "monitoring:read" && hasActiveAdministration(profile)) {
                    refresh(profile)
                    return@launch
                }
                when (val result = api.exchange(parsed)) {
                    is DataResult.Ready -> { store.session(result.value); refresh(profile) }
                    is DataResult.Failed -> _state.update { it.copy(message = result.message) }
                    else -> _state.update { it.copy(message = "App sign-in could not be completed.") }
                }
            } finally { _state.update { it.copy(busy = false, connectionScreen = !it.connected, connectPending = !it.connected) }; foreground(foreground) }
        }
    }
    private enum class RefreshOutcome { Live, AuthRequired, Unavailable, Cancelled }

    /** One snapshot request. Callers never run two of these concurrently: the polling loop owns the pacing. */
    private suspend fun refreshOnce(profile: ServerProfile): RefreshOutcome {
        val session = store.session(profile.id) ?: return RefreshOutcome.Cancelled
        fun stillCurrent() = !_state.value.demo && _state.value.selected?.id == profile.id &&
            store.session(profile.id)?.cookie == session.cookie
        if (session.expiresAt <= System.currentTimeMillis()) {
            if (stillCurrent()) {
                store.clearSession(profile.id)
                _state.update { it.sessionEnded() }
            }
            return RefreshOutcome.AuthRequired
        }
        val result = api.snapshot(profile, session)
        if (!stillCurrent()) return RefreshOutcome.Cancelled
        return when (result) {
            is DataResult.Ready -> {
                val active = session.copy(expiresAt = System.currentTimeMillis() + session.idleSeconds * 1000L)
                store.session(active)
                val sample = result.value
                val previous = _state.value.snapshot
                val history = previous?.let { shiftHistory(it.history, it.capturedAt, sample.capturedAt) }.orEmpty()
                val shown = sample.copy(history = history)
                _state.update {
                    if (it.demo || it.selected?.id != profile.id) it
                    else it.copy(snapshot = shown, demo = false, connected = true, readingsStale = sample.stale,
                        snapshotFromCache = false, message = null, administration = session.scope == "administration",
                        connectionScreen = if (it.connectPending) false else it.connectionScreen, connectPending = false)
                }
                persistSnapshot(profile, shown)
                loadResourceHistory(profile, active, sample)
                RefreshOutcome.Live
            }
            DataResult.SignInRequired -> {
                store.clearSession(profile.id)
                _state.update { it.sessionEnded() }
                RefreshOutcome.AuthRequired
            }
            is DataResult.Failed -> {
                _state.update { it.copy(message = result.message, readingsStale = true) }
                RefreshOutcome.Unavailable
            }
            else -> RefreshOutcome.Unavailable
        }
    }

    /** Kept for the pairing flows, which refresh once and then let [foreground] own the loop. */
    private suspend fun refresh(profile: ServerProfile) { refreshOnce(profile) }

    /** Shows the encrypted last reading for this exact profile, always marked stale. */
    private fun hydrateCache(profile: ServerProfile) {
        if (_state.value.demo) return
        val cached = snapshots.load(profile) ?: return
        _state.update { state ->
            if (state.demo || state.selected?.id != profile.id || state.snapshot != null) state
            else state.copy(snapshot = cached, readingsStale = true, snapshotFromCache = true, connectionScreen = false)
        }
    }

    /**
     * Persist the last live reading at most every 30 seconds; backgrounding forces the newest one.
     * A cached or demo reading never overwrites the cache it came from.
     */
    private fun persistSnapshot(profile: ServerProfile, snapshot: Snapshot, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && persistedProfileId == profile.id && now - persistedAt < 30_000L) return
        snapshots.save(profile, snapshot)
        SurfaceCache.refresh(getApplication())
        persistedProfileId = profile.id
        persistedAt = now
    }

    private fun loadResourceHistory(profile: ServerProfile, session: AppSession, sample: Snapshot) {
        val now = SystemClock.elapsedRealtime()
        if (!historyRefreshDue(profile.id, historyProfileId, historyFetchedAt, now,
                resourceHistoryJob?.isActive == true)) return
        val since = if (historyProfileId == profile.id) historyLatestAt else null
        historyLatestAt = since
        historyProfileId = profile.id
        historyFetchedAt = now
        resourceHistoryJob = viewModelScope.launch {
            val result = api.resourceHistory(profile, session, sample, since)
            if (result is DataResult.Ready && store.session(profile.id)?.cookie == session.cookie) {
                val batch = result.value
                _state.update { state ->
                    val current = state.snapshot
                    if (state.demo || state.selected?.id != profile.id || current == null) state
                    else {
                        val incoming = shiftHistory(batch.points, sample.capturedAt, current.capturedAt)
                        state.copy(snapshot = current.copy(history = mergeHistory(current.history, incoming)))
                    }
                }
                historyLatestAt = when {
                    batch.latestAt == null -> null
                    since != null && batch.latestAt < since -> null // Server counters or clock restarted: refetch fully.
                    else -> batch.latestAt
                }
            }
        }
    }

    internal fun filesConnection(): PanelApi.FilesConnection? {
        val profile = _state.value.selected ?: return null
        return api.FilesConnection(profile) {
            val current = _state.value
            if (current.demo || current.selected?.id != profile.id || !current.connected) null
            else store.session(profile.id)
        }
    }

    suspend fun applicationHistory(name: String): DataResult<List<AppHistoryPoint>> {
        val profile = _state.value.selected ?: return DataResult.SignInRequired
        val session = store.session(profile.id) ?: return DataResult.SignInRequired
        val result = api.appHistory(profile, session, name)
        return if (_state.value.demo || _state.value.selected?.id != profile.id || store.session(profile.id)?.cookie != session.cookie)
            DataResult.SignInRequired else result
    }

    suspend fun applicationIcon(name: String): String? {
        val profile = _state.value.selected ?: return null
        val session = store.session(profile.id) ?: return null
        return iconFetches.withPermit {
            if (_state.value.selected?.id != profile.id || profile.id in iconUnavailable) return@withPermit null
            val key = profile.id to name
            val now = android.os.SystemClock.elapsedRealtime()
            appIcons[key]?.takeIf { now < it.first }?.let { return@withPermit it.second }
            when (val result = api.appIcon(profile, session, name)) {
                is DataResult.Ready -> {
                    if (_state.value.selected?.id != profile.id || store.session(profile.id)?.cookie != session.cookie)
                        return@withPermit null
                    appIcons[key] = now + 300_000 to result.value
                    if (appIcons.size > 120) appIcons.remove(appIcons.entries.first().key)
                    result.value
                }
                DataResult.PairingUnavailable -> {
                    if (_state.value.selected?.id == profile.id) iconUnavailable.add(profile.id)
                    null
                }
                else -> null
            }
        }
    }

    fun refresh() {
        if (_state.value.demo) return
        val profile = _state.value.selected ?: return
        if (pollJob?.isActive == true) { refreshSignal.trySend(Unit); return }
        if (manualRefreshJob?.isActive == true) return
        manualRefreshJob = viewModelScope.launch {
            refreshOnce(profile)
            if (foreground && _state.value.connected && !_state.value.demo) startPolling()
        }
    }
    fun loadDocuments(paths: List<String>) {
        if (_state.value.demo) return
        if (paths.size == 1 && paths[0].startsWith("/api/diag?")) { loadDiagnostic(paths[0]); return }
        val profile = _state.value.selected ?: return
        val session = store.session(profile.id) ?: return
        val generation = ++documentGeneration
        documentJob?.cancel()
        documentJob = viewModelScope.launch {
            _state.update { it.copy(documentLoading = true) }
            try {
                val results = coroutineScope { paths.distinct().map { path -> async { path to api.document(profile, session, path) } }.awaitAll() }
                if (generation != documentGeneration || _state.value.selected?.id != profile.id || _state.value.demo) return@launch
                _state.update { current ->
                    val docs = current.documents.toMutableMap(); val errors = current.documentErrors.toMutableMap()
                    results.forEach { (path, result) -> when (result) {
                        is DataResult.Ready -> { docs[path] = result.value; errors.remove(path) }
                        is DataResult.Failed -> errors[path] = result.message
                        else -> errors[path] = "Session expired. Reconnect to sign in."
                    } }
                    current.copy(documents = docs, documentErrors = errors)
                }
            } finally { if (generation == documentGeneration) _state.update { it.copy(documentLoading = false) } }
        }
    }
    private fun loadDiagnostic(path: String) {
        if (diagnosticJobs[path]?.isActive == true || _state.value.demo) return
        val profile = _state.value.selected ?: return
        val session = store.session(profile.id) ?: return
        diagnosticJobs[path] = viewModelScope.launch {
            _state.update { it.copy(diagnostics = it.diagnostics + path, documentErrors = it.documentErrors - path) }
            try {
                val result = api.document(profile, session, path)
                if (_state.value.selected?.id != profile.id || _state.value.demo) return@launch
                _state.update { when (result) {
                    is DataResult.Ready -> it.copy(documents = it.documents + (path to result.value))
                    is DataResult.Failed -> it.copy(documentErrors = it.documentErrors + (path to result.message))
                    else -> it.copy(documentErrors = it.documentErrors + (path to "Sign in again to run this diagnostic."))
                } }
            } finally { if (_state.value.selected?.id == profile.id) _state.update { it.copy(diagnostics = it.diagnostics - path) } }
        }
    }

    /** One bounded desktop capture. Pixels stay in memory for this view only. */
    fun loadScreen() {
        if (_state.value.demo || _state.value.screen.loading) return
        val profile = _state.value.selected ?: return
        val session = store.session(profile.id)?.takeIf { it.scope == "administration" } ?: run {
            _state.update { it.copy(screen = ScreenState(failure = "Screen view requires administration access.")) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(screen = it.screen.copy(loading = true, failure = null)) }
            val outcome = when (val result = api.screenshotBytes(profile, session)) {
                is DataResult.Ready -> {
                    val image = withContext(Dispatchers.Default) {
                        runCatching { BitmapFactory.decodeByteArray(result.value, 0, result.value.size) }
                            .getOrNull()?.asImageBitmap()
                    }
                    if (image == null) ScreenState(failure = "The screen capture could not be decoded.")
                    else ScreenState(image = image, capturedAt = System.currentTimeMillis())
                }
                is DataResult.Failed -> ScreenState(failure = result.message)
                DataResult.SignInRequired -> ScreenState(failure = "Session ended. Sign in again.")
                else -> ScreenState(failure = "Screen view is unavailable on this server connection.")
            }
            if (_state.value.selected?.id == profile.id && !_state.value.demo && store.session(profile.id)?.cookie == session.cookie)
                _state.update { it.copy(screen = outcome) }
        }
    }

    /** Requests the read-only hardening report and projects it into posture checks. */
    fun loadHardening() {
        if (_state.value.demo || _state.value.hardening.loading) return
        val profile = _state.value.selected ?: return
        val session = store.session(profile.id)?.takeIf { it.scope == "administration" } ?: run {
            _state.update { it.copy(hardening = HardeningState(error = "RDP hardening requires administration access.")) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(hardening = HardeningState(loading = true)) }
            // /api/diag backgrounds on the server (up to 150 s) and answers {"text": ...}.
            val result = api.document(profile, session, "/api/diag?op=harden&arg=")
            if (_state.value.selected?.id != profile.id || _state.value.demo) return@launch
            _state.update { current ->
                when (result) {
                    is DataResult.Ready -> {
                        val text = (result.value as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
                        if (text.isNullOrBlank()) current.copy(hardening = HardeningState(reportUnavailable = true,
                            error = "The hardening report returned no readable text."))
                        else current.copy(hardening = HardeningState(checks = hardeningProjection(text), guidance = hardeningGuidance))
                    }
                    is DataResult.Failed -> current.copy(hardening = HardeningState(error = result.message))
                    else -> current.copy(hardening = HardeningState(error = "Sign in again to read the hardening report."))
                }
            }
        }
    }
    fun review(tool: Tool, payload: JsonObject) {
        if (_state.value.demo || _state.value.actionBusy) return
        val profile = _state.value.selected ?: return
        val session = store.session(profile.id)?.takeIf { it.scope == "administration" } ?: return
        if (tool.action == "mobile_revoke") {
            _state.update { it.copy(review = ToolReview(tool, payload, profile.id, "local", System.currentTimeMillis())) }; return
        }
        viewModelScope.launch {
            _state.update { it.copy(actionBusy = true, actionResult = null, operationTitle = "Preparing ${tool.title}", operationServer = profile.name, operationVisible = true) }
            try {
                val prepare = JsonObject(payload.filterKeys { it != "action" } + mapOf("action" to JsonPrimitive("prepare"), "target" to JsonPrimitive(tool.action)))
                when (val result = api.action(profile, session, prepare)) {
                    is DataResult.Ready -> {
                        val nonce = result.value["nonce"]?.jsonPrimitive?.content
                        if (nonce != null && _state.value.connected && _state.value.selected?.id == profile.id && !_state.value.demo)
                            _state.update { it.copy(review = ToolReview(tool, payload, profile.id, nonce, System.currentTimeMillis()), operationVisible = false) }
                    }
                    is DataResult.Failed -> _state.update { it.copy(actionResult = buildJsonObject { put("error", result.message) }) }
                    else -> _state.update { it.copy(actionResult = buildJsonObject { put("error", "Reconnect to sign in again.") }) }
                }
            } finally { _state.update { it.copy(actionBusy = false) } }
        }
    }
    fun cancelReview() { _state.update { it.copy(review = null) } }
    fun confirmAction() {
        val review = _state.value.review ?: return
        _state.update { it.copy(review = null) }
        val profile = _state.value.selected?.takeIf { it.id == review.profileId } ?: return
        val session = store.session(profile.id)?.takeIf { it.scope == "administration" } ?: return
        if (_state.value.demo || _state.value.actionBusy) return
        if (System.currentTimeMillis() - review.createdAt > 55_000) {
            _state.update { it.copy(actionResult = buildJsonObject { put("error", "Confirmation expired. Review the operation again.") }, operationTitle = review.tool.title, operationServer = profile.name, operationVisible = true) }; return
        }
        viewModelScope.launch {
            _state.update { it.copy(actionBusy = true, operationTitle = review.tool.title, operationServer = profile.name, operationVisible = true, actionResult = null) }
            try {
                val body = JsonObject(review.payload + ("nonce" to JsonPrimitive(review.nonce)))
                when (val result = api.action(profile, session, body)) {
                    is DataResult.Ready -> _state.update { it.copy(actionResult = result.value) }
                    is DataResult.Failed -> _state.update { it.copy(actionResult = buildJsonObject { put("error", result.message) }) }
                    else -> _state.update { it.copy(actionResult = buildJsonObject { put("error", "Session expired. Reconnect.") }) }
                }
            } finally { _state.update { it.copy(actionBusy = false) } }
        }
    }
    fun disconnect() {
        val profile = _state.value.selected ?: return
        if (_state.value.busy || _state.value.actionBusy) return
        clearShortCodePairing()
        cancelPolling(); documentJob?.cancel(); documentGeneration++
        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            var message = "Disconnected. Your saved server address is kept."
            try {
                store.session(profile.id)?.let { session ->
                    if (session.expiresAt > System.currentTimeMillis()) {
                        val result = api.logout(profile, session)
                        if (result is DataResult.Failed) message = result.message
                    }
                }
            } finally {
                store.clearSession(profile.id); store.pending(null); store.pendingUrl(null)
                SurfaceCache.select(getApplication(), null)
                snapshots.clear(profile.id)
                persistedProfileId = null; persistedAt = 0
                historyProfileId = null; historyLatestAt = null; historyFetchedAt = 0
                _state.update { it.disconnected(message).copy(profiles = store.profiles()) }
            }
        }
    }
    fun foreground(active: Boolean) {
        foreground = active
        if (!active) {
            cancelPolling()
            resourceHistoryJob?.cancel()
            resourceHistoryJob = null
            val state = _state.value
            val snapshot = state.snapshot
            if (!state.demo && snapshot != null && !state.snapshotFromCache) state.selected?.let {
                persistSnapshot(it, snapshot, force = true)
            }
            return
        }
        startPolling()
    }

    /**
     * The only polling loop. A failed page backs off 5→10→20→40→60 seconds; a live page returns to
     * its 2 s cadence (5 s elsewhere). Stopping the loop on background, disconnect or a session end
     * leaves no refresher running, and [refresh] never launches a second concurrent snapshot request.
     */
    private fun startPolling() {
        if (pollJob?.isActive == true || !foreground || _state.value.demo) return
        val profile = _state.value.selected ?: return
        if (!hasLiveSession(profile)) return
        val job = viewModelScope.launch {
            var failures = 0
            while (isActive && foreground && !_state.value.demo) {
                val current = _state.value.selected ?: break
                if (current.id != profile.id || current.origin != profile.origin) break
                if (!hasLiveSession(current)) break
                when (refreshOnce(current)) {
                    RefreshOutcome.Live -> {
                        failures = 0
                        val livePage = _state.value.destination in LIVE_POLL_PAGES
                        signalOrWait(pollDelayMillis(livePage))
                    }
                    RefreshOutcome.Unavailable -> {
                        signalOrWait(retryDelayMillis(failures))
                        failures++
                    }
                    else -> break
                }
            }
        }
        pollJob = job
        job.invokeOnCompletion { if (pollJob === job) pollJob = null }
    }

    private suspend fun signalOrWait(millis: Long) {
        while (refreshSignal.tryReceive().isSuccess) { }
        withTimeoutOrNull(millis) { refreshSignal.receive() }
    }

    private fun cancelPolling() {
        pollJob?.cancel()
        pollJob = null
        while (refreshSignal.tryReceive().isSuccess) { }
    }

    private fun hasLiveSession(profile: ServerProfile): Boolean {
        val session = store.session(profile.id) ?: return false
        return session.profileId == profile.id && session.origin == profile.origin &&
            session.expiresAt > System.currentTimeMillis()
    }
}
