package io.github.mans230.rdpmonitor.ui.components

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.*
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.airbnb.lottie.compose.*
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.ui.theme.*

val LocalMotionEnabled = staticCompositionLocalOf { true }

/** Follow accessibility/Developer Options changes while the app is open. */
@Composable fun systemMotionEnabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun enabled() = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    var value by remember(resolver) { mutableStateOf(enabled()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { value = enabled() }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return value
}

/** Drawing-only feedback: no layout shifts, extra click handlers or delayed actions. */
@Composable fun Modifier.pressMotion(interaction: MutableInteractionSource, enabled: Boolean = true): Modifier {
    val pressed by interaction.collectIsPressedAsState()
    val motion = LocalMotionEnabled.current
    val scale by animateFloatAsState(if (pressed && enabled && motion) .965f else 1f,
        if (motion) spring(dampingRatio = .78f, stiffness = 700f) else snap(), label = "Control press")
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

fun Modifier.motionClickable(enabled: Boolean = true, onClickLabel: String? = null,
    role: Role? = null, onClick: () -> Unit): Modifier = composed {
    val interaction = remember { MutableInteractionSource() }
    pressMotion(interaction, enabled).clickable(interactionSource = interaction,
        indication = LocalIndication.current, enabled = enabled, onClickLabel = onClickLabel, role = role, onClick = onClick)
}

@Composable fun MotionIconButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    IconButton(onClick, modifier.pressMotion(interaction, enabled), enabled = enabled,
        interactionSource = interaction, content = content)
}

/** Keep one mounted destination: outgoing screens cannot repeat data effects or accept stale taps. */
@Composable fun pageMotion(key: Any?, fade: Boolean = true): Modifier {
    val progress = remember { Animatable(1f) }
    val motion = LocalMotionEnabled.current
    LaunchedEffect(key, motion) {
        if (motion) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(180, easing = FastOutSlowInEasing))
        } else progress.snapTo(1f)
    }
    return Modifier.graphicsLayer {
        alpha = if (fade) .90f + .10f * progress.value else 1f
        translationY = (1 - progress.value) * 5.dp.toPx()
    }
}

@Composable fun MotionButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.buttonColors(), content: @Composable RowScope.() -> Unit) {
    // CossButton is the single press-animation owner; do not double-scale onboarding CTAs.
    CossButton(onClick, modifier, enabled = enabled, colors = colors, content = content)
}

@Composable fun LoadingPage(title: String, detail: String) {
    val composition by rememberLottieComposition(LottieCompositionSpec.RawRes(R.raw.connection_pulse))
    val motion = LocalMotionEnabled.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val progress by animateLottieCompositionAsState(composition, isPlaying = motion && lifecycle.isAtLeast(Lifecycle.State.STARTED),
        iterations = LottieConstants.IterateForever)
    Surface(color = Ground, modifier = Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
                PulseMark()
                Box(Modifier.size(64.dp).clearAndSetSemantics {
                    testTag = if (composition != null) "lottie-loader" else "loading-fallback"
                    progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                    stateDescription = title
                }, contentAlignment = Alignment.Center) {
                    if (composition != null) LottieAnimation(composition, progress = { if (motion) progress else .35f },
                        modifier = Modifier.size(64.dp))
                    else if (!motion) PulseMark()
                    else CircularProgressIndicator(Modifier.size(32.dp), color = Signal, strokeWidth = 2.dp)
                }
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(detail, color = Muted, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
