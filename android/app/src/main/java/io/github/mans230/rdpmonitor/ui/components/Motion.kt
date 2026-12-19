package io.github.mans230.rdpmonitor.ui.components

import android.animation.ValueAnimator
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.airbnb.lottie.compose.*
import io.github.mans230.rdpmonitor.R
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.coroutines.delay

/** One duration/easing vocabulary for navigation, content and feedback motion. */
internal object LiquidMotion {
    const val Fast = 140
    const val Standard = 220
    const val Content = 260
    val EaseOut = CubicBezierEasing(.16f, 1f, .3f, 1f)
}

val LocalMotionEnabled = staticCompositionLocalOf { true }

/**
 * False until the first frame has been drawn. Entry animations read it so a restored process
 * paints its first frame without moving anything.
 */
val LocalMotionReady = staticCompositionLocalOf { true }

/** Follow Developer Options / Remove animations changes while the app is open. */
@Composable fun systemMotionEnabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun enabled() = ValueAnimator.areAnimatorsEnabled() &&
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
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

/**
 * Entrance motion for one mounted destination. The old destination is never kept composed:
 * background loads cannot run twice and a stale tap cannot reach a page that is leaving.
 * A route's first appearance (cold start, process restore, rotation) is painted settled.
 */
@Composable fun pageMotion(key: Any?, fade: Boolean = true, ordinal: Int = 0): Modifier {
    val motion = LocalMotionEnabled.current
    var hasKey by remember { mutableStateOf(false) }
    var previousOrdinal by remember { mutableIntStateOf(ordinal) }
    val direction = remember(key) { if (hasKey && ordinal < previousOrdinal) -1 else 1 }
    val progress = remember(key) { Animatable(if (hasKey && motion) 0f else 1f) }
    LaunchedEffect(key, motion) {
        if (!hasKey) {
            hasKey = true; previousOrdinal = ordinal
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        previousOrdinal = ordinal
        if (motion) progress.animateTo(1f, tween(LiquidMotion.Content, easing = LiquidMotion.EaseOut))
        else progress.snapTo(1f)
    }
    return Modifier.graphicsLayer {
        alpha = if (fade) .82f + .18f * progress.value else 1f
        translationX = direction * (1 - progress.value) * 12.dp.toPx()
        translationY = (1 - progress.value) * 4.dp.toPx()
        scaleX = .985f + .015f * progress.value
        scaleY = .985f + .015f * progress.value
    }
}

/**
 * Staggered entrance for cards and list rows. Only the leading rows animate so a fast fling
 * through a long process or file list never fades content underneath the finger.
 */
@Composable fun Modifier.staggered(index: Int = 0, key: Any? = null, distance: Dp = 7.dp, maxIndex: Int = 8): Modifier {
    val motion = LocalMotionEnabled.current
    val ready = LocalMotionReady.current
    val progress = remember(key) { Animatable(1f) }
    LaunchedEffect(key, motion) {
        if (!motion || !ready || index > maxIndex) {
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        progress.snapTo(0f)
        delay(index.coerceAtLeast(0) * 26L)
        progress.animateTo(1f, tween(200, easing = LiquidMotion.EaseOut))
    }
    return graphicsLayer {
        alpha = .35f + .65f * progress.value
        translationY = (1 - progress.value) * distance.toPx()
        scaleX = .99f + .01f * progress.value
        scaleY = .99f + .01f * progress.value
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
