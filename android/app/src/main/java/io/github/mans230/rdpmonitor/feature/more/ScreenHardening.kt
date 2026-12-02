package io.github.mans230.rdpmonitor.feature.more

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.HardeningCheck
import io.github.mans230.rdpmonitor.HardeningState
import io.github.mans230.rdpmonitor.HardeningStatus
import io.github.mans230.rdpmonitor.ScreenState
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.*

@Composable internal fun ScreenView(state: ScreenState, allowed: Boolean, canRequest: Boolean, model: io.github.mans230.rdpmonitor.RdpViewModel) {
    Section("Server screen", "A fresh capture on every request; nothing is stored on this device.") {
        when {
            !allowed -> {
                Notice("Screen view needs administration access. Monitoring sessions cannot capture the desktop.", warning = true)
                CossOutlinedButton(onClick = { model.reconnect(management = true) }) { Text("Approve administration for this server") }
            }
            state.loading -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Capturing the server desktop…", color = Muted)
            }
            state.denied -> {
                Notice("This server refused the capture for monitoring sessions. Approve administration access and retry.", warning = true)
                CossOutlinedButton(onClick = model::loadScreen) { Text("Retry after approving access") }
            }
            state.failure != null -> {
                Notice(state.failure, warning = true)
                CossOutlinedButton(onClick = model::loadScreen) { Text("Try again") }
            }
            state.image != null -> {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Image(state.image, contentDescription = "Server desktop capture",
                        modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).clip(RoundedCornerShape(10.dp)),
                        contentScale = ContentScale.Fit)
                    state.capturedAt?.let {
                        Text("Captured at ${android.text.format.DateFormat.getTimeFormat(androidx.compose.ui.platform.LocalContext.current).format(java.util.Date(it))}.",
                            color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    CossOutlinedButton(onClick = model::loadScreen, enabled = canRequest) { Text("Refresh capture") }
                }
            }
            else -> {
                Text("No capture loaded.", color = Muted)
                CossOutlinedButton(onClick = model::loadScreen, enabled = canRequest) { Text("Capture screen") }
            }
        }
        Text("The image is never cached to disk or written to the app log.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun hardeningColor(status: HardeningStatus): Color = when (status) {
    HardeningStatus.Pass -> Signal
    HardeningStatus.Fail, HardeningStatus.Warn -> Warning
    HardeningStatus.Unknown -> Muted
}

@Composable
private fun hardeningLabel(status: HardeningStatus): String = when (status) {
    HardeningStatus.Pass -> "OK"
    HardeningStatus.Fail -> "Needs fixing"
    HardeningStatus.Warn -> "Review"
    HardeningStatus.Unknown -> "Unknown"
}

@Composable internal fun HardeningView(state: HardeningState, allowed: Boolean, canRequest: Boolean, model: io.github.mans230.rdpmonitor.RdpViewModel) {
    Section("RDP hardening", "Read from the server's hardening report; no changes are made from this page.") {
        when {
            !allowed -> {
                Notice("The hardening report is an administration diagnostic. Approve administration for this server.", warning = true)
                CossOutlinedButton(onClick = { model.reconnect(management = true) }) { Text("Approve administration for this server") }
            }
            state.loading -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Reading the hardening report… This diagnostic can take up to two minutes.", color = Muted)
            }
            state.error != null -> {
                Notice(state.error, warning = true)
                CossOutlinedButton(onClick = model::loadHardening, enabled = canRequest) { Text("Retry") }
            }
            state.reportUnavailable -> {
                Notice("The server answered without report text. Run the 'harden' diagnostic in Diagnostics for the raw result.", warning = true)
                CossOutlinedButton(onClick = model::loadHardening, enabled = canRequest) { Text("Retry") }
            }
            state.checks.isNotEmpty() -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                state.checks.forEach { check -> HardeningRow(check) }
                if (state.guidance.isNotEmpty()) {
                    HorizontalDivider(color = Rule)
                    Text("How to fix findings", style = MaterialTheme.typography.titleSmall)
                    state.guidance.forEach { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
                }
                Text("Findings come from the last report, not a live probe. Confirm each fix on the server before applying it.",
                    color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            else -> {
                Text("No report loaded.", color = Muted)
                CossOutlinedButton(onClick = model::loadHardening, enabled = canRequest) { Text("Read hardening report") }
            }
        }
    }
}

@Composable private fun HardeningRow(check: HardeningCheck) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        Text(hardeningLabel(check.status), color = hardeningColor(check.status),
            style = MaterialTheme.typography.labelLarge, modifier = Modifier.widthIn(min = 84.dp))
        Column(Modifier.weight(1f)) {
            Text(check.label, style = MaterialTheme.typography.bodyLarge)
            Text(check.detail, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}
