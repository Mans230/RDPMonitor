package io.github.mans230.rdpmonitor

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.network.ShortCodePairing
import io.github.mans230.rdpmonitor.core.security.*
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.core.storage.SearchHistoryStore
import io.github.mans230.rdpmonitor.core.storage.SnapshotStore
import io.github.mans230.rdpmonitor.data.DemoData
import io.github.mans230.rdpmonitor.feature.search.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import io.github.mans230.rdpmonitor.feature.bandwidth.NetworkHealth
import io.github.mans230.rdpmonitor.feature.bandwidth.asProblem
import io.github.mans230.rdpmonitor.feature.bandwidth.networkHealthPaused
import io.github.mans230.rdpmonitor.feature.bandwidth.networkHealthProblem
import io.github.mans230.rdpmonitor.feature.bandwidth.networkHealthSuccess
import io.github.mans230.rdpmonitor.feature.bandwidth.networkHealthUnsupported
import io.github.mans230.rdpmonitor.feature.bandwidth.mergeNetworkPoints
import io.github.mans230.rdpmonitor.feature.bandwidth.networkPollDelayMillis
import io.github.mans230.rdpmonitor.feature.bandwidth.networkSampleDetail
import io.github.mans230.rdpmonitor.feature.bandwidth.networkSampleProblem
import io.github.mans230.rdpmonitor.core.network.NetworkProbeFailure
import io.github.mans230.rdpmonitor.core.network.NetworkProbeFailureKind
import io.github.mans230.rdpmonitor.core.network.NetworkProbeResult
import io.github.mans230.rdpmonitor.feature.more.Tool

enum class Destination(val title: String) { Overview("Overview"), Bandwidth("Bandwidth"), Activity("Activity"), Files("Files"), Disk("Disk"), More("More") }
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
    val connectPending: Boolean = false, val networkLive: NetworkLiveSample? = null,
    val networkHealth: NetworkHealth = NetworkHealth(), val readingsAt: Long = 0,
    val alertFocus: String? = null)

/** Reapproval of this server keeps its current grant; switching servers never keeps observations. */
internal fun AppState.startingConnection(profile: ServerProfile, saved: List<ServerProfile>, reapproval: Boolean): AppState {
    val keep = reapproval && connected && !demo && selected?.id == profile.id && selected.origin == profile.origin
    return copy(profiles = saved, selected = profile, snapshot = if (keep) snapshot else null,
        demo = false, connected = keep, administration = keep && administration, busy = true, message = null,
        documents = emptyMap(), documentErrors = emptyMap(), actionResult = null, review = null,
        diagnostics = emptySet(), documentLoading = false, operationVisible = false, editingTool = null,
        formValues = emptyMap(), snapshotFromCache = false, readingsStale = keep && readingsStale,
        networkLive = if (keep) networkLive else null, networkHealth = if (keep) networkHealth else NetworkHealth(),
        readingsAt = if (keep) readingsAt else 0)
}

/** A disconnected transport must retain no observations or selections from its former server. */
internal fun AppState.disconnected(message: String? = null) = AppState(profiles = profiles, message = message)

/** A monitoring refresh may restore readings behind a pending approval, but must never dismiss it. */
internal fun AppState.applyingSnapshot(profileId: String, scope: String, sample: Snapshot, now: Long): AppState {
    if (demo || selected?.id != profileId) return this
    val awaitingApproval = pairingUrl != null || shortPairingCode != null
    val dismissConnection = connectPending && !awaitingApproval
    return copy(snapshot = sample, demo = false, connected = true, readingsStale = sample.stale,
        snapshotFromCache = false, message = if (connectionScreen && !dismissConnection) message else null,
        administration = scope == "administration", readingsAt = now,
        connectionScreen = if (dismissConnection) false else connectionScreen,
        connectPending = if (awaitingApproval) connectPending else false)
}
internal fun savedConnectionScope(profile: ServerProfile, session: AppSession?, now: Long): String =
    session?.takeIf { it.profileId == profile.id && it.origin == profile.origin && it.expiresAt > now && it.scope in setOf("monitoring:read", "administration") }?.scope ?: "monitoring:read"

internal fun shiftHistory(points: List<ResourcePoint>, from: Long, to: Long): List<ResourcePoint> {
    val delta = (to / 1000) - (from / 1000)
    if (delta == 0L) return points
    if (delta < 0 || delta > 86_400) return emptyList()
    return points.mapNotNull { point ->
        val age = point.secondsAgo + delta.toInt()
        point.copy(secondsAgo = age).takeIf { age <= 86_400 }
    }
}

/** Healthy foreground polling only: live pages read the server's two-second sampler, other pages idle at five. */
internal const val LIVE_POLL_MILLIS = 2_000L
internal const val IDLE_POLL_MILLIS = 5_000L
internal const val POLL_BACKOFF_CAP_MILLIS = 60_000L
internal const val HISTORY_CACHE_MILLIS = 60_000L
internal val LIVE_POLL_PAGES = setOf(Destination.Overview, Destination.Activity, Destination.Bandwidth, Destination.Disk)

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
    private val snapshots: SnapshotStore = SnapshotStore(application),
    private val searchHistory: SearchHistoryStore = SearchHistoryStore(application)): AndroidViewModel(application) {
    constructor(application: Application) : this(application, PanelApi(), SnapshotStore(application))

    private class ShortCodeAttempt(val pairing: ShortCodePairing, val owner: String, val deadline: Long)

    private val store = DeviceStore(application)
    private val _state = MutableStateFlow(AppState(profiles = store.profiles()))
    val state = _state.asStateFlow()
    private val _invitationPrompt = MutableStateFlow<InvitationPrompt?>(null)
    internal val invitationPrompt = _invitationPrompt.asStateFlow()
    private val _search = MutableStateFlow(SearchUiState(recent = searchHistory.load()))
    internal val search = _search.asStateFlow()

    private var pollJob: Job? = null
    private var manualRefreshJob: Job? = null
    private var networkJob: Job? = null
    private var networkFailures = 0
    private var networkProbeUnsupportedFor: String? = null
    private var resourceHistoryJob: Job? = null
    private var searchJob: Job? = null
    private var searchGeneration = 0
    private var historyProfileId: String? = null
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
                pairingCode = BrowserPairing.matchCode(BrowserPairing.challenge(pending.verifier)), pairingUrl = store.pendingUrl(),
                pairingExpiresAt = pending.createdAt + 600_000, connectionScreen = true, connectPending = false) }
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
                        } catch (error: Exception) {
                            api.logout(profile, result.value)
                            throw error
                        }
                        cancelPairing()
                        documentJob?.cancel(); documentGeneration++
                        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
                        _state.value = AppState(profiles = store.profiles(), selected = profile,
                            connectionScreen = true, busy = true)
                        resetSearch()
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
        cancelPairing(); cancelPolling(); cancelNetworkPolling(); documentJob?.cancel(); documentGeneration++
        networkFailures = 0; networkProbeUnsupportedFor = null
        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
        _state.value = AppState(profiles = store.profiles(), demo = true, snapshot = DemoData.snapshot())
        resetSearch()
    }
    fun appIdentityChanged() {
        clearShortCodePairing()
        appIcons.clear()
        iconUnavailable.clear()
        persistedProfileId = null; persistedAt = 0
        historyProfileId = null; historyFetchedAt = 0
        cancelPolling(); cancelNetworkPolling(); networkFailures = 0; networkProbeUnsupportedFor = null
        documentJob?.cancel(); documentGeneration++
        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
        _state.value = AppState(profiles = store.profiles())
        resetSearch(clearHistory = true)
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
    fun connectScreen() { cancelPolling(); cancelNetworkPolling(); documentJob?.cancel(); documentGeneration++; _state.update { it.copy(connectionScreen = true, connectPending = false, message = null, documents = emptyMap(), documentErrors = emptyMap(), review = null, actionResult = null, operationVisible = false, editingTool = null, formValues = emptyMap(), documentLoading = false) } }
    fun closeConnections() { cancelPairing(); _state.update { it.copy(connectionScreen = false) }; foreground(foreground) }
    /** Opens the saved server that produced a notification and focuses the alert screen. */
    fun openAlert(profileId: String, incident: String?) {
        if (_state.value.busy || _state.value.actionBusy) return
        val profile = store.profiles().firstOrNull { it.id == profileId } ?: return
        _state.update { it.copy(destination = Destination.Overview, connectionScreen = false, alertFocus = incident) }
        if (_state.value.selected?.id == profile.id && _state.value.connected && !_state.value.demo) return
        connectSaved(profile)
    }
    fun destination(value: Destination) {
        _state.update { it.copy(destination = value, editingTool = null, formValues = emptyMap()) }
        syncNetworkPolling()
    }
    fun chooseScope(scope: String) { if (scope !in setOf("monitoring:read", "administration")) return; cancelPairing(); _state.update { it.copy(requestedScope = scope) } }
    fun cancelConnectionApproval() {
        cancelPairing()
        if (_state.value.connected && _state.value.snapshot != null) closeConnections()
    }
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
            cancelPairing(); _state.update { it.copy(connectPending = false, message = "Approval expired. Connect again.") }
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
        cancelNetworkPolling(); networkFailures = 0; networkProbeUnsupportedFor = null
        val profile = store.profiles().firstOrNull { it.origin == origin }?.copy(name = name.trim())
            ?: ServerProfile(name = name.trim(), origin = origin)
        store.save(profile)
        cancelPairing()
        cancelPolling()
        documentJob?.cancel(); documentGeneration++
        diagnosticJobs.values.forEach { it.cancel() }; diagnosticJobs.clear()
        viewModelScope.launch {
            _state.update { it.startingConnection(profile, store.profiles(), forcePair) }
            searchContextChanged()
            // A still-valid saved session must show its last reading immediately, never as live data.
            if (!_state.value.connected && store.session(profile.id)?.let { it.profileId == profile.id && it.origin == profile.origin &&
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
                                    _state.update { it.copy(connectionScreen = true, connectPending = false,
                                        shortPairingCode = launch.value.confirmationCode) }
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
            } finally {
                _state.update {
                    val awaitingApproval = it.pairingUrl != null || it.shortPairingCode != null
                    it.copy(busy = false, connectionScreen = awaitingApproval || (!it.connected && it.snapshot == null),
                        connectPending = !awaitingApproval && it.message == null && !it.connected && it.snapshot == null)
                }
                foreground(foreground)
            }
        }
    }

    private suspend fun beginBrowserPairing(profile: ServerProfile, scope: String) {
        when (val launch = api.beginPairing(profile, scope)) {
            is DataResult.Ready -> {
                store.pending(launch.value.pending)
                store.pendingUrl(launch.value.url)
                val code = BrowserPairing.matchCode(BrowserPairing.challenge(launch.value.pending.verifier))
                _state.update { it.copy(connectionScreen = true, connectPending = false, pairingCode = code,
                    pairingUrl = launch.value.url, message = null, pairingExpiresAt = launch.value.pending.createdAt + 600_000) }
            }
            is DataResult.Failed -> _state.update { it.copy(connectionScreen = true, connectPending = false, message = launch.message) }
            DataResult.PairingUnavailable -> _state.update { it.copy(connectionScreen = true, connectPending = false,
                message = "App pairing is unavailable. Check that the server supports pairing and has it enabled.") }
            DataResult.SignInRequired -> _state.update { it.copy(connectionScreen = true, connectPending = false,
                message = "App sign-in could not be started. Connect again.") }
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
        viewModelScope.launch {
            _state.update { it.startingConnection(profile, store.profiles(), reapproval = true).copy(pairingCode = null, pairingUrl = null) }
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
        // The cached deadline is local bookkeeping, not proof the server revoked the cookie. Let the
        // request decide: a real 401 clears the session, while a still-valid idle session slides here.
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
                _state.update { it.applyingSnapshot(profile.id, session.scope, shown, System.currentTimeMillis()) }
                persistSnapshot(profile, shown)
                loadResourceHistory(profile, active, sample)
                syncNetworkPolling()
                RefreshOutcome.Live
            }
            DataResult.SignInRequired -> {
                cancelNetworkPolling()
                if (stillCurrent()) {
                    val problem = NetworkProbeFailure(NetworkProbeFailureKind.AuthExpired, 401,
                        "HTTP 401 sign-in expired").asProblem()
                    store.clearSession(profile.id)
                    _state.update { state ->
                        val ended = state.sessionEnded()
                        ended.copy(networkHealth = networkHealthProblem(ended.networkHealth,
                            System.currentTimeMillis(), problem, consecutiveFailures = 3))
                    }
                    searchContextChanged()
                }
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
        persistedProfileId = profile.id
        persistedAt = now
    }

    private fun loadResourceHistory(profile: ServerProfile, session: AppSession, sample: Snapshot) {
        val now = SystemClock.elapsedRealtime()
        if (!historyRefreshDue(profile.id, historyProfileId, historyFetchedAt, now,
                resourceHistoryJob?.isActive == true)) return
        historyProfileId = profile.id
        historyFetchedAt = now
        resourceHistoryJob = viewModelScope.launch {
            val result = api.resourceHistory(profile, session, sample)
            if (result is DataResult.Ready && store.session(profile.id)?.cookie == session.cookie) {
                _state.update { state ->
                    val current = state.snapshot
                    if (state.demo || state.selected?.id != profile.id || current == null) state
                    else state.copy(snapshot = current.copy(history = shiftHistory(result.value, sample.capturedAt, current.capturedAt)))
                }
            }
        }
    }

    internal fun filesConnection(): PanelApi.FilesConnection? {
        val profile = _state.value.selected ?: return null
        return api.FilesConnection(profile) {
            val current = _state.value
            if (current.demo || current.selected?.id != profile.id || current.selected.origin != profile.origin || !current.connected) null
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

    // ------------------------------------------------------------ search
    internal fun openSearch() {
        _search.update { it.copy(open = true, recent = searchHistory.load()) }
        val term = normalizedSearchQuery(_search.value.query)
        if (_search.value.results == null && searchQueryUsable(term) &&
            searchAvailability(_state.value.connected, _state.value.demo) != SearchAvailability.Disconnected)
            scheduleSearch()
    }

    internal fun closeSearch() {
        searchJob?.cancel(); searchJob = null; searchGeneration++
        _search.update { it.copy(open = false, loading = false) }
    }

    internal fun dismissSearchFocus() { _search.update { it.copy(focus = null) } }

    internal fun searchInput(raw: String) {
        _search.update { it.copy(query = raw.take(SEARCH_MAX_CHARS)) }
        scheduleSearch()
    }

    internal fun useRecentSearch(query: String) {
        _search.update { it.copy(query = query.take(SEARCH_MAX_CHARS)) }
        scheduleSearch()
    }

    internal fun clearSearchQuery() {
        searchJob?.cancel(); searchJob = null; searchGeneration++
        _search.update { it.copy(query = "", loading = false, tooShort = false, results = null, serverError = null) }
    }

    /** A different server, a disconnect or a session change invalidates every pending search result. */
    internal fun searchContextChanged() {
        searchJob?.cancel(); searchJob = null; searchGeneration++
        _search.update { it.copy(loading = false, tooShort = false, results = null, serverError = null, focus = null) }
        if (searchQueryUsable(normalizedSearchQuery(_search.value.query)) &&
            searchAvailability(_state.value.connected, _state.value.demo) != SearchAvailability.Disconnected)
            scheduleSearch()
    }

    private fun localHits(term: String, state: AppState): List<SearchHit> {
        val audit = ((state.documents["/api/audit"] as? JsonObject)?.get("items") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        return localSearchHits(state.snapshot, term) + auditSearchHits(audit, term)
    }

    /**
     * Every keystroke cancels the previous job and generation. The delay is the debounce; the
     * generation check plus OkHttp cancellation keep a stale answer from replacing a newer one.
     */
    private fun scheduleSearch() {
        searchJob?.cancel()
        val generation = ++searchGeneration
        val state = _state.value
        val term = normalizedSearchQuery(_search.value.query)
        if (!searchQueryUsable(term)) {
            _search.update { it.copy(loading = false, tooShort = term.isNotEmpty(), results = null, serverError = null) }
            return
        }
        if (searchAvailability(state.connected, state.demo) == SearchAvailability.Disconnected) {
            _search.update { it.copy(loading = false, tooShort = false, results = null, serverError = null) }
            return
        }
        _search.update { it.copy(loading = true, tooShort = false) }
        searchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE_MILLIS)
            if (generation != searchGeneration) return@launch
            val current = _state.value
            if (searchAvailability(current.connected, current.demo) == SearchAvailability.Disconnected) {
                _search.update { it.copy(loading = false) }
                return@launch
            }
            val local = localHits(term, current)
            val profile = current.selected
            val session = profile?.let { active ->
                store.session(active.id)?.takeIf {
                    it.profileId == active.id && it.origin == active.origin && it.expiresAt > System.currentTimeMillis()
                }
            }
            val result = if (!current.demo && profile != null && session != null)
                api.search(profile, session, term) else null
            if (generation != searchGeneration) return@launch
            val server = (result as? DataResult.Ready)?.value
            val error = when (result) {
                null -> if (current.demo) null else "Sign in again to search this server."
                is DataResult.Failed -> result.message
                DataResult.SignInRequired -> "Sign in again to search this server."
                DataResult.PairingUnavailable -> "This server version cannot search server-side data. Local matches are shown."
                is DataResult.Ready -> null
            }
            val merged = mergeSearchHits(term, local, server, error)
            val recent = searchHistory.remember(term)
            if (generation != searchGeneration) return@launch
            _search.update { it.copy(loading = false, tooShort = false, results = merged,
                serverError = error, recent = recent) }
        }
    }

    internal fun openSearchHit(hit: SearchHit) {
        searchJob?.cancel(); searchJob = null; searchGeneration++
        _search.update { it.copy(open = false, loading = false, focus = hit) }
        _state.update {
            it.copy(destination = if (hit.kind == SearchKind.File) Destination.Files else Destination.Activity)
        }
    }

    private fun resetSearch(clearHistory: Boolean = false) {
        searchJob?.cancel(); searchJob = null; searchGeneration++
        if (clearHistory) searchHistory.clear()
        _search.value = SearchUiState(recent = if (clearHistory) emptyList() else searchHistory.load())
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
        cancelPolling(); cancelNetworkPolling(); networkFailures = 0
        documentJob?.cancel(); documentGeneration++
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
                snapshots.clear(profile.id)
                persistedProfileId = null; persistedAt = 0
                historyProfileId = null; historyFetchedAt = 0
                _state.update { it.disconnected(message).copy(profiles = store.profiles()) }
                resetSearch()
            }
        }
    }
    private fun cancelNetworkPolling() {
        networkJob?.cancel()
        networkJob = null
    }

    /** Poll only while a network screen is visible and the app is foregrounded. */
    private fun syncNetworkPolling() {
        val current = _state.value
        val profile = current.selected
        val liveDestination = current.destination in setOf(Destination.Overview, Destination.Bandwidth)
        if (!foreground || current.demo || !current.connected || profile == null || !liveDestination ||
            current.connectionScreen || networkProbeUnsupportedFor == profile.id ||
            store.session(profile.id) == null) {
            cancelNetworkPolling()
            return
        }
        if (networkJob?.isActive == true) return
        networkJob = viewModelScope.launch { networkLoop(profile) }
    }

    private suspend fun networkLoop(profile: ServerProfile) {
        val job = currentCoroutineContext()[Job]
        try {
            while (true) {
                val current = _state.value
                if (!foreground || current.demo || current.selected?.id != profile.id || current.connectionScreen ||
                    current.destination !in setOf(Destination.Overview, Destination.Bandwidth)) break
                val session = store.session(profile.id) ?: break
                if (session.expiresAt <= System.currentTimeMillis()) break
                val started = SystemClock.elapsedRealtime()
                val since = _state.value.networkLive?.telemetry?.points?.lastOrNull()?.endAt ?: 0L
                val keepGoing = when (val result = api.networkProbe(profile, session, since)) {
                    is NetworkProbeResult.Ready -> {
                        applyNetworkSample(result.sample)
                        true
                    }
                    is NetworkProbeResult.Unsupported -> {
                        networkProbeUnsupportedFor = profile.id
                        networkFailures = 0
                        _state.update { state ->
                            state.copy(networkHealth = networkHealthUnsupported(state.networkHealth,
                                System.currentTimeMillis(),
                                "This server does not provide the 1 Hz network probe; using the two-second snapshot."))
                        }
                        false
                    }
                    is NetworkProbeResult.Failed -> applyNetworkFailure(result.failure)
                }
                if (!keepGoing) break
                val elapsed = SystemClock.elapsedRealtime() - started
                delay(if (networkFailures == 0) networkPollDelayMillis(elapsed) else 2_000L)
            }
        } finally {
            if (networkJob === job) networkJob = null
        }
    }

    private fun applyNetworkSample(sample: NetworkProbeSample) {
        val now = System.currentTimeMillis()
        val telemetry = sample.telemetry
        if (telemetry == null) {
            networkFailures = 0
            _state.update { state ->
                state.copy(networkLive = NetworkLiveSample(null, sample.adapters, now),
                    networkHealth = networkHealthSuccess(state.networkHealth, now,
                        "This server does not report live transfer history."))
            }
            return
        }
        val previousPoints = _state.value.networkLive?.telemetry?.points.orEmpty()
        val merged = telemetry.copy(points = mergeNetworkPoints(previousPoints, telemetry.points, telemetry.asOf))
        val problem = networkSampleProblem(merged, sample.adapters)
        if (problem != null) {
            networkFailures += 1
            val health = networkHealthProblem(_state.value.networkHealth, now, problem, networkFailures)
            _state.update { it.copy(networkLive = NetworkLiveSample(merged, sample.adapters, now), networkHealth = health) }
            return
        }
        networkFailures = 0
        val detail = networkSampleDetail(merged)
        _state.update { state ->
            state.copy(networkLive = NetworkLiveSample(merged, sample.adapters, now),
                networkHealth = networkHealthSuccess(state.networkHealth, now, detail, degraded = detail != null))
        }
    }

    /** Returns false only when retrying cannot help without a new sign-in. */
    private fun applyNetworkFailure(failure: NetworkProbeFailure): Boolean {
        networkFailures += 1
        val health = networkHealthProblem(_state.value.networkHealth, System.currentTimeMillis(),
            failure.asProblem(), networkFailures)
        _state.update { it.copy(networkHealth = health) }
        return failure.kind != NetworkProbeFailureKind.AuthExpired
    }

    private fun markNetworkPaused() {
        val current = _state.value
        if (current.demo || current.networkHealth.lastSuccessAt == 0L) return
        _state.update {
            it.copy(networkHealth = networkHealthPaused(it.networkHealth, System.currentTimeMillis()))
        }
    }

    fun foreground(active: Boolean) {
        foreground = active
        if (!active) {
            cancelPolling()
            cancelNetworkPolling()
            markNetworkPaused()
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
        if (!foreground || _state.value.demo) return
        val profile = _state.value.selected ?: return
        if (!hasLiveSession(profile)) return
        if (pollJob?.isActive == true) { syncNetworkPolling(); return }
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
        syncNetworkPolling()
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
