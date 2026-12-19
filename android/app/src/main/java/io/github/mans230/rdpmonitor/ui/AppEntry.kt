package io.github.mans230.rdpmonitor.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mans230.rdpmonitor.*
import io.github.mans230.rdpmonitor.core.security.*
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive

internal enum class EntryPage { Welcome, Servers, Account, Connection }
internal fun visibleEntryPage(page: EntryPage, hasAccount: Boolean, fixture: Boolean = false): EntryPage = when {
    fixture -> page
    !hasAccount -> EntryPage.Welcome
    else -> page
}

/** Workspace identity stays on the phone; only owner approval grants a server session. */
@Composable fun AppEntry(model: RdpViewModel, openBrowser: (String) -> Unit, openOverview: Boolean = false,
    alertLaunch: Int = 0, signIn: suspend (Context, String) -> GoogleProfile = GoogleIdentity::signIn) {
    val context = LocalContext.current
    val switchSource = LocalSwitchSource.current
    val preferences = remember { context.getSharedPreferences("app_identity", Context.MODE_PRIVATE) }
    val store = remember { DeviceStore(context) }
    var owner by remember { mutableStateOf(store.accountOwner()) }
    var profile by remember { mutableStateOf(preferences.getString("subject", null)?.takeIf { it == owner }?.let {
        GoogleProfile(it, preferences.getString("email", "").orEmpty(), preferences.getString("name", "").orEmpty())
    }) }
    val state by model.state.collectAsStateWithLifecycle()
    val invitation by model.invitationPrompt.collectAsStateWithLifecycle()
    var page by key("account-entry-route-v3") { rememberSaveable { mutableStateOf(if (openOverview || model.hasPendingPairing()) EntryPage.Connection else EntryPage.Welcome) } }
    var workspaceShell by key("account-shell-v1") { rememberSaveable { mutableStateOf(false) } }
    var handledAlert by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(alertLaunch) {
        if (alertLaunch > handledAlert) {
            workspaceShell = true; page = EntryPage.Connection; handledAlert = alertLaunch
        }
    }
    var signingIn by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var account by rememberSaveable { mutableStateOf(false) }
    var signInJob by remember { mutableStateOf<Job?>(null) }
    var signInGeneration by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var hadSnapshot by remember { mutableStateOf(false) }
    LaunchedEffect(state.snapshot != null, state.pairingUrl) {
        if (state.snapshot != null && !hadSnapshot || state.pairingUrl != null) page = EntryPage.Connection
        else if (hadSnapshot && state.snapshot == null && !state.busy) page = EntryPage.Servers
        hadSnapshot = state.snapshot != null
        if (state.snapshot != null) workspaceShell = true
    }
    fun leaveConnection() { if (!state.busy && !state.actionBusy) { model.cancelPairing(); model.closeConnections(); workspaceShell = true; page = EntryPage.Servers; message = null } }
    BackHandler(enabled = signingIn) { signInGeneration++; signInJob?.cancel(); signingIn = false; message = null }
    BackHandler(enabled = !signingIn && !state.busy && !state.actionBusy && page == EntryPage.Connection && state.snapshot == null) { leaveConnection() }
    fun backFromWorkspace() { page = if (state.snapshot != null) EntryPage.Connection else if (page == EntryPage.Account) EntryPage.Servers else EntryPage.Welcome; message = null }
    BackHandler(enabled = !signingIn && page in setOf(EntryPage.Servers, EntryPage.Account)) { backFromWorkspace() }
    fun selectLocalOwner(): Boolean {
        if (owner != null) return true
        if (!store.useLocalOwner()) {
            message = "Could not save the device workspace. Try again."
            return false
        }
        owner = store.accountOwner()
        model.appIdentityChanged()
        return owner != null
    }

    fun openWorkspace(firstUse: Boolean) {
        message = null
        val hasServers = model.state.value.profiles.isNotEmpty()
        workspaceShell = hasServers
        page = if (firstUse && !hasServers) EntryPage.Connection else EntryPage.Servers
    }

    fun authenticate() {
        if (profile != null || signingIn || state.busy || state.actionBusy) return
        signingIn = true; message = null
        val generation = ++signInGeneration
        signInJob = scope.launch {
            try {
                val identity = signIn(context, BuildConfig.GOOGLE_WEB_CLIENT_ID)
                coroutineContext.ensureActive()
                if (generation != signInGeneration) return@launch
                if (owner != null && !model.signOutApp()) { message = "Finish the current operation first."; return@launch }
                if (!preferences.edit().putString("connector_owner", identity.subject).putString("subject", identity.subject)
                        .putString("email", identity.email).putString("name", identity.name).commit()) {
                    message = "Could not save the Google workspace. Try again."
                    return@launch
                }
                profile = identity
                owner = store.accountOwner()
                model.appIdentityChanged()
                openWorkspace(firstUse = true)
            } catch (_: GetCredentialCancellationException) { message = "Sign-in cancelled. Try again." }
            catch (_: NoCredentialException) { message = "Add a Google account to this device, then try again." }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "Couldn't sign in. Check your connection and try again." }
            finally { if (generation == signInGeneration) signingIn = false }
        }
    }
    CompositionLocalProvider(LocalOnboardingBack provides ::leaveConnection, LocalAppAccount provides { page = EntryPage.Account },
        LocalServerWorkspace provides { if (!state.busy && !state.actionBusy) { model.cancelPairing(); model.closeConnections(); page = EntryPage.Servers } }) {
        Box(Modifier.fillMaxSize()) {
            // Restored navigation is not proof of account ownership.
            val visiblePage = visibleEntryPage(page, owner != null, state.demo)
            Box(Modifier.fillMaxSize().then(pageMotion(visiblePage, ordinal = visiblePage.ordinal))) {
                when (visiblePage) {
                    EntryPage.Welcome -> WelcomePage(
                        returning = owner != null,
                        enabled = !signingIn && !state.busy && !state.actionBusy,
                        onStart = {
                            if (!signingIn && !state.busy && !state.actionBusy) {
                                val firstUse = owner == null
                                if (selectLocalOwner()) openWorkspace(firstUse)
                            }
                        },
                        onGoogle = if (profile == null && BuildConfig.GOOGLE_WEB_CLIENT_ID.isNotBlank()) ::authenticate else null,
                        error = message,
                        back = if (BuildConfig.DIRECT_PHONE && !signingIn && !state.busy && !state.actionBusy)
                            ({ switchSource(Source.Direct) }) else null,
                    )
                    EntryPage.Servers, EntryPage.Account -> {
                        val content: @Composable () -> Unit = {
                            if (page == EntryPage.Account) AccountContent(profile?.name.orEmpty(), profile?.email.orEmpty(), local = profile == null,
                                onServers = { page = EntryPage.Servers }, onSignOut = { account = true })
                            else ServerWorkspaceContent(state, model,
                                onAdd = { model.startNewServer(); page = EntryPage.Connection },
                                onReconnect = { model.connectSaved(it); page = EntryPage.Connection })
                        }
                        if (workspaceShell) RdpApp(model, openBrowser, content, workspaceKey = page.name, showShell = true,
                            alertLaunch = alertLaunch, workspaceBack = ::backFromWorkspace,
                            navigationOrdinal = if (page == EntryPage.Account) 3 else 2,
                            onNavigate = { page = EntryPage.Connection })
                        else OnboardingScaffold(onBack = ::backFromWorkspace, actions = {
                            if (page == EntryPage.Servers) MotionIconButton(onClick = { page = EntryPage.Account }, modifier = Modifier.size(48.dp)) {
                                Icon(androidx.compose.material.icons.Icons.Outlined.AccountCircle, "Account")
                            }
                        }) { OnboardingBody { Spacer(Modifier.height(24.dp)); content() } }
                    }
                    EntryPage.Connection -> RdpApp(model, openBrowser, showShell = workspaceShell, alertLaunch = alertLaunch)
                }
            }
            if (signingIn) LoadingPage("Signing in", "Choose your Google account.")
            else if (page == EntryPage.Connection && state.busy && state.snapshot == null) LoadingPage("Connecting", state.selected?.name.orEmpty())
            invitation?.takeIf { !signingIn && !account }?.let { prompt ->
                CossDialog(onDismissRequest = model::dismissInvitation,
                    title = { Text("Confirm connection") }, text = {
                        Text(prompt.invitation.origin.removePrefix("https://"))
                        Text(prompt.error ?: if (prompt.working) "Verifying the invitation with this server."
                            else "Allow this Android device to read monitoring data from this server.")
                        if (owner == null && message != null) Text(message.orEmpty())
                    }, confirmButton = {
                        CossButton(accent = true, onClick = {
                            if (prompt.error != null) model.dismissInvitation()
                            else if (selectLocalOwner()) {
                                page = EntryPage.Connection
                                model.acceptInvitation()
                            }
                        }, enabled = !prompt.working && !state.actionBusy && !state.busy,
                            modifier = Modifier.fillMaxWidth()) { Text(if (prompt.error == null) "Connect" else "Close") }
                    }, dismissButton = {
                        if (prompt.error == null) CossOutlinedButton(onClick = model::dismissInvitation,
                            enabled = !prompt.working, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
                    })
            }
            if (account) CossDialog(onDismissRequest = { account = false }, title = { Text("Sign out of RDPMonitor?") }, text = {
                Text(profile?.email.orEmpty())
                Text("Ends this app's server sessions. Saved servers stay in this workspace on this device.")
            }, confirmButton = {
                CossButton(onClick = {
                    if (model.signOutApp()) {
                        model.dismissInvitation()
                        preferences.edit().remove("connector_owner").remove("subject").remove("email").remove("name").commit()
                        if (profile != null) scope.launch { runCatching { GoogleIdentity.clear(context) } }
                        model.appIdentityChanged(); owner = null; profile = null; workspaceShell = false; page = EntryPage.Welcome; account = false
                    }
                }, enabled = !state.actionBusy && !state.busy, modifier = Modifier.fillMaxWidth().testTag("confirm-account-signout")) { Text("Sign out") }
            }, dismissButton = { CossOutlinedButton(onClick = { account = false }, modifier = Modifier.fillMaxWidth()) { Text("Cancel") } })
        }
    }
}
