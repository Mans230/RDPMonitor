package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.ui.theme.*

/** One corner-radius scale for every glass surface, tray, field and sheet. */
object LiquidRadius {
    val Card = 28.dp
    val Panel = 18.dp
    val Field = 12.dp
    val Icon = 10.dp
    val Dock = 38.dp
    val DockIndicator = 32.dp
    val Pill = 50
}

/** Native translucent material and lit rim from the approved Doop canvas. No WebView or fake data. */
@Composable fun LiquidCard(modifier: Modifier = Modifier, inset: Dp = 20.dp, hero: Boolean = false, radius: Dp = LiquidRadius.Card,
                          content: @Composable ColumnScope.() -> Unit) {
    val dark = LocalDarkAppearance.current
    val rim = Brush.verticalGradient(listOf(
        if (dark) Color.White.copy(alpha = if (hero) .72f else .34f) else Color.White,
        Rule.copy(alpha = .4f), Rule, if (dark) Color.White.copy(alpha = .3f) else Rule))
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(radius), color = Color.White.copy(alpha = if (dark) .085f else .78f),
        border = BorderStroke(1.dp, rim)) {
        val glow = Brush.verticalGradient(listOf(
            if (hero) Color.White.copy(alpha = if (dark) .08f else .85f) else Color.Transparent,
            Color.Transparent, if (hero && dark) Color.White.copy(alpha = .045f) else Color.Transparent))
        Box {
            if (hero) {
                HeroBands(Modifier.matchParentSize())
                Box(Modifier.matchParentSize().background(Color.White.copy(alpha = if (dark) .05f else .38f)))
            }
            Column(Modifier.background(glow).padding(inset), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
        }
    }
}

/** The approved hero composition: accent and ink bands held behind the frosted card face. */
@Composable private fun HeroBands(modifier: Modifier = Modifier) {
    val accent = Accent
    val ink = Signal
    androidx.compose.foundation.Canvas(modifier) {
        val band = size.width * .28f
        drawRoundRect(accent.copy(alpha = .62f), topLeft = androidx.compose.ui.geometry.Offset(size.width * .64f, -size.height * .25f),
            size = androidx.compose.ui.geometry.Size(band, size.height * .8f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(band / 2f))
        drawRoundRect(ink.copy(alpha = .50f), topLeft = androidx.compose.ui.geometry.Offset(size.width * .90f, -size.height * .25f),
            size = androidx.compose.ui.geometry.Size(size.width * .06f, size.height * .8f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(band / 2f))
        drawRoundRect(ink.copy(alpha = .28f), topLeft = androidx.compose.ui.geometry.Offset(size.width * .56f, size.height * .08f),
            size = androidx.compose.ui.geometry.Size(size.width * .025f, size.height * .35f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(band / 2f))
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun LiquidLabel(text: String, modifier: Modifier = Modifier, compact: Boolean = false) {
    Text(text, modifier, color = Muted, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall.copy(
        fontFamily = MonoFont, fontSize = if (compact) 9.sp else 10.sp, letterSpacing = if (compact) .2.sp else .4.sp),
        autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 6.sp, maxFontSize = if (compact) 9.sp else 10.sp))
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun LiquidBrand() {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Icon(androidx.compose.ui.res.painterResource(io.github.mans230.rdpmonitor.R.drawable.ic_liquid_mark),
            "RDPMonitor", Modifier.size(30.dp), tint = Accent)
        Text("RDP·MONITOR", Modifier.weight(1f, fill = false), maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFont, fontSize = 11.sp, letterSpacing = 1.5.sp),
            autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 7.sp, maxFontSize = 11.sp))
    }
}

@Composable fun LiquidScopeChoice(label: String, detail: String, selected: Boolean, enabled: Boolean,
                                onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interaction = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Surface(modifier.pressMotion(interaction, enabled).selectable(selected, enabled = enabled,
        interactionSource = interaction, indication = androidx.compose.foundation.LocalIndication.current,
        role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick).heightIn(min = 84.dp),
        shape = RoundedCornerShape(LiquidRadius.Panel),
        color = if (selected) Signal else Color.White.copy(alpha = .04f), border = BorderStroke(1.dp, Rule)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, color = if (selected) Ground else Signal,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp))
            Text(detail, color = if (selected) Ground.copy(alpha = .7f) else Muted,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 15.sp))
        }
    }
}

@Composable fun SampleDataChip(modifier: Modifier = Modifier) {
    Surface(modifier, shape = RoundedCornerShape(LiquidRadius.Pill), color = Tray, border = BorderStroke(1.dp, Rule)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(Accent, RoundedCornerShape(LiquidRadius.Pill)))
            Text("SAMPLE DATA", color = Muted, maxLines = 1, style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = MonoFont, fontSize = 9.sp, letterSpacing = .8.sp))
        }
    }
}

@Composable fun LiquidProgress(value: Double?, modifier: Modifier = Modifier) {
    val fraction = value?.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f)
    if (fraction != null) {
        val motion = LocalMotionEnabled.current
        val eased by androidx.compose.animation.core.animateFloatAsState(fraction,
            if (motion) androidx.compose.animation.core.tween(620, easing = LiquidMotion.EaseOut)
            else androidx.compose.animation.core.snap(), label = "Progress fill")
        LinearProgressIndicator(progress = { eased }, modifier = modifier.fillMaxWidth().height(5.dp)
            .clip(RoundedCornerShape(LiquidRadius.Pill)), color = Accent, trackColor = Rule, drawStopIndicator = {})
    }
}
