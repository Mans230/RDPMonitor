package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.ui.theme.*

val LocalOnboardingBack = staticCompositionLocalOf<() -> Unit> { {} }
val LocalAppAccount = staticCompositionLocalOf<(() -> Unit)?> { null }
val LocalServerWorkspace = staticCompositionLocalOf<(() -> Unit)?> { null }

/** Native insets replace the reference's fixed artboard height; its content geometry is preserved. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun OnboardingScaffold(onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {},
                                  footer: (@Composable () -> Unit)? = null, headerTitle: String = "RDPMonitor", content: @Composable BoxScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Ground).safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
        val narrow = maxWidth < 350.dp
        Column(Modifier.widthIn(max = 410.dp).fillMaxSize().padding(horizontal = if (narrow) 20.dp else 24.dp, vertical = 24.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                if (onBack != null) MotionIconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Go back", Modifier.size(18.dp))
                } else Icon(CossIcons.Server, null, Modifier.size(21.dp))
                Text(headerTitle, Modifier.weight(1f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium.copy(fontFamily = if (headerTitle == "PAIRING") MonoFont else InterfaceFont, fontSize = if (headerTitle == "PAIRING") 10.sp else if (narrow) 14.sp else 15.sp, letterSpacing = (-.4).sp),
                    autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = if (headerTitle == "PAIRING") 8.sp else 10.sp,
                        maxFontSize = if (headerTitle == "PAIRING") 10.sp else if (narrow) 14.sp else 15.sp))
                actions()
                val toggle = LocalToggleAppearance.current; val dark = LocalDarkAppearance.current
                MotionIconButton(onClick = toggle, modifier = Modifier.size(48.dp)) {
                    Icon(if (dark) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, "Toggle appearance", Modifier.size(18.dp))
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), content = content)
            footer?.let { Box(Modifier.fillMaxWidth().padding(top = 26.dp)) { it() } }
        }
    }
}

@Composable fun OnboardingBody(bottomInset: Int = 0, centered: Boolean = false,
                              scrollState: ScrollState = rememberScrollState(), content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val bodyHeight = maxHeight
        Column(Modifier.fillMaxWidth().verticalScroll(scrollState).heightIn(min = bodyHeight).padding(bottom = bottomInset.dp),
            verticalArrangement = if (centered) Arrangement.Center else Arrangement.Top, content = content)
    }
}

@Composable fun OnboardingHeadline(text: String, server: Boolean = false) {
    BoxWithConstraints {
        Text(text, Modifier.testTag(if (server) "add-server-heading" else "onboarding-heading"),
            style = MaterialTheme.typography.titleLarge.copy(fontSize = if (server) { if (maxWidth < 310.dp) 26.sp else 28.sp } else { if (maxWidth < 310.dp) 29.sp else 31.sp },
                lineHeight = if (server) 34.sp else 37.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1.1).sp))
    }
}

@Composable fun WelcomePage(returning: Boolean, enabled: Boolean, onStart: () -> Unit,
                            onGoogle: (() -> Unit)?, error: String?, back: (() -> Unit)? = null) {
    OnboardingScaffold(onBack = back, footer = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            error?.let { Text(it, color = Signal) }
            OnboardingPrimary(if (returning) "Open my servers" else "Continue without Google", onStart, enabled)
            if (onGoogle != null) CossOutlinedButton(onClick = onGoogle, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Image(GoogleMark, null, Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text("Continue with Google")
            }
        }
    }) {
        OnboardingBody(centered = true) {
            if (back == null) {
                Image(serverArtwork(), null, Modifier.fillMaxWidth().height(190.dp))
                Spacer(Modifier.height(24.dp))
            }
            OnboardingHeadline(if (returning) "Your servers" else "Add your server")
            Spacer(Modifier.height(10.dp))
            Text(if (returning) "Open your saved connections on this device."
                else "Pair with Windows to see live readings. Google is optional and cannot grant server access.", color = Muted)
        }
    }
}

@Composable fun OnboardingPrimary(label: String, action: () -> Unit, enabled: Boolean = true) {
    val phone = LocalConfiguration.current.screenWidthDp < 640
    CossButton(onClick = action, enabled = enabled, accent = true, modifier = Modifier.fillMaxWidth().heightIn(min = if (phone) 44.dp else 40.dp)) {
        Text(label, Modifier.weight(1f)); Icon(CossIcons.ArrowRight, null, Modifier.size(18.dp))
    }
}
