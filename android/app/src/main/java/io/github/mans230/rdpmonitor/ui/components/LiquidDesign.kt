package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.ui.theme.*

/** Native translucent material and lit rim from the approved Doop canvas. No WebView or fake data. */
@Composable fun LiquidCard(modifier: Modifier = Modifier, inset: Dp = 20.dp, hero: Boolean = false, radius: Dp = 28.dp,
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
        Column(Modifier.background(glow).padding(inset), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}

@Composable fun LiquidLabel(text: String, modifier: Modifier = Modifier, compact: Boolean = false) {
    Text(text, modifier, color = Muted, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall.copy(
        fontFamily = MonoFont, fontSize = if (compact) 9.sp else 10.sp, letterSpacing = if (compact) .2.sp else .4.sp))
}

@Composable fun LiquidBrand() {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Icon(androidx.compose.ui.res.painterResource(io.github.mans230.rdpmonitor.R.drawable.ic_liquid_mark),
            "RDPMonitor", Modifier.size(30.dp), tint = Accent)
        Text("RDP·MONITOR", style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFont,
            fontSize = 11.sp, letterSpacing = 1.5.sp))
    }
}

@Composable fun LiquidScopeChoice(label: String, detail: String, selected: Boolean, enabled: Boolean,
                                onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.selectable(selected, enabled = enabled, role = androidx.compose.ui.semantics.Role.RadioButton,
        onClick = onClick).heightIn(min = 84.dp), shape = RoundedCornerShape(18.dp),
        color = if (selected) Signal else Color.White.copy(alpha = .04f), border = BorderStroke(1.dp, Rule)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, color = if (selected) Ground else Signal,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp))
            Text(detail, color = if (selected) Ground.copy(alpha = .7f) else Muted,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 15.sp))
        }
    }
}

@Composable fun LiquidProgress(value: Double?, modifier: Modifier = Modifier) {
    val fraction = value?.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f)
    if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = modifier.fillMaxWidth().height(5.dp)
        .clip(RoundedCornerShape(50.dp)), color = Accent, trackColor = Rule, drawStopIndicator = {})
}
