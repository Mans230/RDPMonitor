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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mans230.rdpmonitor.*
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.core.security.PrivateOrigin
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.coroutines.delay

internal fun serverFormErrorKey(name: String, address: String): Int? = when {
    name.trim().length > 60 -> R.string.error_name_too_long
    runCatching { PrivateOrigin.parse(address) }.isFailure -> R.string.error_invalid_private_address
    else -> null
}

/** Pure validation result, so journeys can assert rules without a resource environment. */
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
    val validationMessage = serverFormErrorKey(name, address)?.let { key -> stringResource(key) }
    fun submit(connectAction: (String, String) -> Unit) {
        error = validationMessage
        if (error == null) {
            focus.clearFocus()
            keyboard?.hide()
            val origin = PrivateOrigin.parse(address)
            val hostLabel = java.net.URI(origin).host.substringBefore('.').take(60)
            connectAction(name.trim().ifBlank { hostLabel }, origin)
        }
    }
    Box(modifier) {
        OnboardingScaffold(onBack = { if (available) { if (state.snapshot != null) model.closeConnections() else back() } }, actions = {
            if (state.profiles.isNotEmpty() && servers != null) MotionIconButton(onClick = servers, enabled = available, modifier = Modifier.size(44.dp)) { Icon(Icons.Outlined.Dns, stringResource(R.string.cd_saved_servers), Modifier.size(18.dp)) }
        }, footer = {
            when {
                state.pairingUrl != null -> OnboardingPrimary(stringResource(R.string.action_continue_in_browser), { openBrowser(state.pairingUrl) }, available)
                state.shortPairingCode != null -> OnboardingPrimary(stringResource(R.string.action_cancel_pairing), model::cancelPairing, available)
                else -> OnboardingPrimary(
                    if (state.requestedScope == "administration") stringResource(R.string.action_connect_server) else stringResource(R.string.action_get_pairing_code),
                    { submit(connect) }, available)
            }
        }) {
            OnboardingBody(scrollState = formScroll) {
                Spacer(Modifier.height(31.dp))
                OnboardingMark(small = true); Spacer(Modifier.height(22.dp))
                OnboardingHeadline(stringResource(R.string.connect_headline), server = true); Spacer(Modifier.height(32.dp))
                if (!awaitingApproval && state.requestedScope != "administration") {
                    Text(stringResource(R.string.connect_intro), color = Muted)
                    CossTextButton(onClick = {
                        val link = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                        error = null
                        model.receivePairingLink(link)
                    }, enabled = available) { Text(stringResource(R.string.action_paste_pairing_link)) }
                    Spacer(Modifier.height(12.dp))
                }
                BoxWithConstraints {
                val panelInset = if (maxWidth < 310.dp) 17.dp else 20.dp
                Surface(color = androidx.compose.ui.graphics.lerp(Ground, Tray, .72f), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(4.dp)) {
                        CossPanel(inset = panelInset) {
                            Column(verticalArrangement = Arrangement.spacedBy(25.dp)) {
                                CossField(stringResource(R.string.field_server_name), name, { name = it; error = null; model.clearMessage() }, placeholder = stringResource(R.string.placeholder_optional), labelStyle = MaterialTheme.typography.labelLarge.copy(fontSize = labelSize), enabled = available && !awaitingApproval)
                                CossField(stringResource(R.string.field_server_address), address, { address = it; error = null; model.clearMessage() }, placeholder = stringResource(R.string.placeholder_server_address), labelStyle = MaterialTheme.typography.labelLarge.copy(fontSize = labelSize),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = available && !awaitingApproval)
                            }
                        }
                    }
                }
                }
                (error ?: state.message)?.let { Spacer(Modifier.height(18.dp)); Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (state.actionBusy) { Spacer(Modifier.height(12.dp)); Text(stringResource(R.string.connect_busy), color = Muted) }
                state.shortPairingCode?.let { code ->
                    Spacer(Modifier.height(18.dp))
                    CossFrame(stringResource(R.string.pair_code_title), scopeTitle("monitoring:read")) { CossPanel {
                        Text(code, Modifier.bringIntoViewRequester(approvalView), style = ReadingStyle.copy(fontSize = 20.sp))
                        Text(stringResource(R.string.pair_code_hint), color = Muted)
                    } }
                }
                state.pairingUrl?.let {
                    Spacer(Modifier.height(18.dp))
                    CossFrame(stringResource(R.string.approve_connection_title), scopeTitle(state.requestedScope)) { CossPanel {
                        Text(state.pairingCode.orEmpty(), Modifier.bringIntoViewRequester(approvalView), style = ReadingStyle.copy(fontSize = 20.sp))
                        Text(stringResource(R.string.approve_connection_hint), color = Muted)
                        CossTextButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("Pairing code", state.pairingCode.orEmpty())) }) { Text(stringResource(R.string.action_copy_code)) }
                        CossTextButton(onClick = model::cancelPairing) { Text(stringResource(R.string.action_cancel_pairing)) }
                    } }
                }
                if (state.shortPairingCode != null || (!awaitingApproval && state.message != null && state.selected != null)) {
                    CossTextButton(onClick = { submit(model::connectInBrowser) }, enabled = available) { Text(stringResource(R.string.action_use_browser_approval)) }
                }
                if (state.message != null && state.selected != null && !awaitingApproval) CossTextButton(onClick = { openBrowser(state.selected.origin + "/") }) { Text(stringResource(R.string.action_open_web_panel)) }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
