package io.github.mans230.rdpmonitor.feature.connect

import android.content.ClipboardManager
import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mans230.rdpmonitor.*
import io.github.mans230.rdpmonitor.core.security.PrivateOrigin
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.coroutines.delay

internal fun serverFormError(name: String, address: String): String? = when {
    name.trim().length > 60 -> "Use 60 characters or fewer for the name."
    runCatching { PrivateOrigin.parse(address) }.isFailure -> "Use your server's private HTTPS address."
    else -> null
}

@Composable fun ConnectScreen(state: AppState, model: RdpViewModel, openBrowser: (String) -> Unit, modifier: Modifier = Modifier,
                              connect: (String, String) -> Unit = { name, address -> model.connect(name, address) }) {
    var name by rememberSaveable(state.selected?.id) { mutableStateOf(state.selected?.name.orEmpty()) }
    var address by rememberSaveable(state.selected?.id) { mutableStateOf(state.selected?.origin.orEmpty()) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val approvalView = remember { BringIntoViewRequester() }
    val formScroll = rememberScrollState()
    LaunchedEffect(error, state.message) {
        if (error != null || state.message != null) formScroll.scrollTo(0)
    }
    val available = !state.busy && !state.actionBusy
    val awaitingApproval = state.pairingUrl != null || state.shortPairingCode != null
    val labelSize = if (LocalConfiguration.current.screenWidthDp < 640) 16.sp else 14.sp
    val back = LocalOnboardingBack.current
    val servers = LocalServerWorkspace.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model, lifecycle, state.shortPairingCode) {
        if (state.shortPairingCode != null) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            model.pollShortCodePairing()
        }
    }
    LaunchedEffect(state.pairingUrl, state.pairingExpiresAt) {
        if (state.pairingUrl != null) { delay((state.pairingExpiresAt - System.currentTimeMillis()).coerceAtLeast(0)); model.expirePairing() }
    }
    LaunchedEffect(awaitingApproval) {
        if (awaitingApproval) { withFrameNanos { }; approvalView.bringIntoView() }
    }
    fun submit(connectAction: (String, String) -> Unit) {
        error = serverFormError(name, address)
        if (error == null) {
            focus.clearFocus()
            keyboard?.hide()
            val origin = PrivateOrigin.parse(address)
            val hostLabel = java.net.URI(origin).host.substringBefore('.').take(60)
            connectAction(name.trim().ifBlank { hostLabel }, origin)
        }
    }
    Box(modifier) {
        OnboardingScaffold(headerTitle = "PAIRING", onBack = { if (available) { if (state.snapshot != null) model.closeConnections() else back() } }, actions = {
            Surface(shape = RoundedCornerShape(LiquidRadius.Pill), color = Tray, border = androidx.compose.foundation.BorderStroke(1.dp, Rule)) {
                Text(if (state.connected) "Connected" else "Not connected", Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = Muted)
            }
        }, footer = {
            when {
                state.pairingUrl != null -> OnboardingPrimary("Continue in browser", { openBrowser(state.pairingUrl) }, available)
                state.shortPairingCode != null -> OnboardingPrimary("Cancel pairing", model::cancelConnectionApproval, available)
                else -> OnboardingPrimary(if (state.requestedScope == "administration") "Request administration" else "Check private connection", { submit(connect) }, available)
            }
        }) {
            OnboardingBody(scrollState = formScroll) {
                Spacer(Modifier.height(31.dp))
                LiquidBrand(); Spacer(Modifier.height(22.dp))
                OnboardingHeadline(if (state.requestedScope == "administration") "Approve server tools." else "Connect your server", server = true)
                Spacer(Modifier.height(20.dp))
                if (state.requestedScope == "administration") {
                    Text("Approve administration with the Windows owner passkey. Google sign-in does not grant server permissions.", color = Muted)
                    Spacer(Modifier.height(12.dp))
                }
                if (!awaitingApproval && state.requestedScope != "administration") {
                    Text("Enter the private HTTPS address shown in Pair Phone on Windows, or use its one-time link.", color = Muted)
                    CossTextButton(onClick = {
                        val link = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                        error = null
                        model.receivePairingLink(link)
                    }, enabled = available) { Text("Paste pairing link") }
                    Spacer(Modifier.height(12.dp))
                }
                CossPanel(inset = 16.dp) {
                    LiquidLabel("ACCESS REQUESTED")
                    val stackChoices = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.5f
                    if (stackChoices) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LiquidScopeChoice("Administration", "Manage settings and operations after owner confirmation.",
                            state.requestedScope == "administration", available && !awaitingApproval,
                            { model.chooseScope("administration") }, Modifier.fillMaxWidth())
                        LiquidScopeChoice("Monitoring", "Read readings without management rights.",
                            state.requestedScope == "monitoring:read", available && !awaitingApproval,
                            { model.chooseScope("monitoring:read") }, Modifier.fillMaxWidth())
                    } else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LiquidScopeChoice("Administration", "Manage settings and operations after owner confirmation.",
                            state.requestedScope == "administration", available && !awaitingApproval,
                            { model.chooseScope("administration") }, Modifier.weight(1f).fillMaxHeight())
                        LiquidScopeChoice("Monitoring", "Read readings without management rights.",
                            state.requestedScope == "monitoring:read", available && !awaitingApproval,
                            { model.chooseScope("monitoring:read") }, Modifier.weight(1f).fillMaxHeight())
                    }
                    CossField("Server name", name, { name = it; error = null; model.clearMessage() }, placeholder = "Optional",
                        labelStyle = MaterialTheme.typography.labelLarge.copy(fontFamily = MonoFont, fontSize = 12.sp), enabled = available && !awaitingApproval)
                    CossField("Server address", address, { address = it; error = null; model.clearMessage() }, placeholder = "https://server.example.net",
                        labelStyle = MaterialTheme.typography.labelLarge.copy(fontFamily = MonoFont, fontSize = 12.sp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = available && !awaitingApproval)
                }
                if (BuildConfig.GOOGLE_MONITOR && !awaitingApproval && state.requestedScope != "administration" && state.snapshot == null) {
                    io.github.mans230.rdpmonitor.ui.RelayEntry(available)
                }
                if (state.profiles.isNotEmpty() && servers != null && !awaitingApproval) {
                    Spacer(Modifier.height(12.dp))
                    CossTextButton(onClick = servers, enabled = available) { Text("Saved servers") }
                }
                (error ?: state.message)?.let { Spacer(Modifier.height(18.dp)); Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (state.actionBusy) { Spacer(Modifier.height(12.dp)); Text("Finish the current server operation first.", color = Muted) }
                state.shortPairingCode?.let { code ->
                    Spacer(Modifier.height(18.dp))
                    CossFrame("Pair your phone", scopeTitle("monitoring:read")) { CossPanel {
                        Text(code, Modifier.bringIntoViewRequester(approvalView), style = ReadingStyle.copy(fontSize = 20.sp))
                        Text("Open Pair Phone on Windows and enter this code.", color = Muted)
                    } }
                }
                state.pairingUrl?.let {
                    Spacer(Modifier.height(18.dp))
                    CossFrame("Approve connection", scopeTitle(state.requestedScope)) { CossPanel {
                        Text(state.pairingCode.orEmpty(), Modifier.bringIntoViewRequester(approvalView), style = ReadingStyle.copy(fontSize = 20.sp))
                        Text("Match this code in the browser, then approve.", color = Muted)
                        CossTextButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("Pairing code", state.pairingCode.orEmpty())) }) { Text("Copy code") }
                        CossTextButton(onClick = model::cancelConnectionApproval) { Text("Cancel pairing") }
                    } }
                }
                if (state.shortPairingCode != null || (!awaitingApproval && state.message != null && state.selected != null)) {
                    CossTextButton(onClick = { submit(model::connectInBrowser) }, enabled = available) { Text("Use browser approval") }
                }
                if (state.message != null && state.selected != null && !awaitingApproval) CossTextButton(onClick = { openBrowser(state.selected.origin + "/") }) { Text("Open web panel") }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
