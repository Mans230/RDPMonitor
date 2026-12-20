package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import io.github.mans230.rdpmonitor.core.model.ResourcePoint
import io.github.mans230.rdpmonitor.ui.theme.*
import java.util.Locale

fun percent(value: Double?) = value?.let { String.format(Locale.US, "%.1f%%", it) } ?: "—"
fun bytes(value: Long?): String {
    if (value == null) return "—"
    val unit = if (value >= 1_073_741_824L) 1_073_741_824.0 else 1_048_576.0
    return String.format(Locale.US, "%.1f %s", value / unit, if (unit > 1_048_576) "GiB" else "MiB")
}
fun rate(value: Double?) = value?.let { String.format(Locale.US, "%.1f Mbps", it * 8 / 1_000_000) } ?: "—"

@Composable fun Section(title: String, subtitle: String? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    LiquidCard(modifier) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        subtitle?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
        content()
    }
}
@Composable fun MetricRow(label: String, value: String, detail: String? = null) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(.45f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            detail?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodyMedium) }
        }
        AnimatedReading(value, modifier = Modifier.weight(.55f), textAlign = androidx.compose.ui.text.style.TextAlign.End,
            style = ReadingStyle.copy(fontSize = 16.sp), color = if (value == "—") Muted else MaterialTheme.colorScheme.onSurface)
    }
}
/** Page-level vertical rhythm shared by every route so pages do not stack their own gaps. */
val PageStackGap = 12.dp

@Composable fun PageTitle(title: String, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, Modifier.testTag("page-title-$title"), style = MaterialTheme.typography.titleLarge.copy(fontSize = 32.sp, lineHeight = 36.sp, letterSpacing = (-.5).sp))
        if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = Muted)
    }
}
@Composable fun Notice(text: String, warning: Boolean = false) {
    Row(Modifier.fillMaxWidth().border(1.dp, Rule, RoundedCornerShape(LiquidRadius.Field)).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (warning) "!" else "·", color = if (warning) Warning else Signal, fontWeight = FontWeight.Bold)
        Text(text, color = Muted, style = MaterialTheme.typography.bodyMedium)
    }
}
@Composable fun EmptyState(title: String, detail: String, modifier: Modifier = Modifier) {
    LiquidCard(modifier, inset = 20.dp) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Surface(Modifier.size(42.dp), shape = RoundedCornerShape(LiquidRadius.Field), color = Tray) {
                Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                    Icon(androidx.compose.material.icons.Icons.Outlined.Inbox, null, Modifier.size(20.dp), tint = Muted)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(detail, color = Muted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable fun PulseMark() {
    Icon(CossIcons.Server, "RDPMonitor server", Modifier.size(20.dp), tint = Signal)
}

/** Compact age text for a chart axis. A window is never labelled with time that was not sampled. */
fun axisAgeLabel(seconds: Int): String = when {
    seconds <= 0 -> "Now"
    seconds < 60 -> "$seconds s ago"
    seconds < 3_600 -> if (seconds % 60 == 0) "${seconds / 60} min ago" else String.format(Locale.US, "%.1f min ago", seconds / 60.0)
    seconds <= 86_400 -> if (seconds % 3_600 == 0) "${seconds / 3_600} hr ago" else String.format(Locale.US, "%.1f hr ago", seconds / 3_600.0)
    else -> "${seconds / 86_400} d ago"
}

/** Three axis labels for one chart window: the full window, its midpoint and now. */
fun chartAxisLabels(seconds: Int): List<String> =
    listOf(axisAgeLabel(seconds), axisAgeLabel(seconds / 2).removeSuffix(" ago"), "Now")

@Composable internal fun rememberChartShiftSeconds(liveSampleAt: Long?): State<Float> {
    val sample = if (LocalMotionEnabled.current) liveSampleAt else null
    val previous = remember { mutableStateOf<Long?>(null) }
    val shift = remember(sample) {
        val elapsed = previous.value?.let { last -> sample?.minus(last) }
        // Direct publishes every ten seconds. Longer interruptions should still snap.
        Animatable((elapsed?.takeIf { it in 1L..15000L } ?: 0L) / 1000f)
    }
    SideEffect { previous.value = sample }
    LaunchedEffect(shift) {
        if (shift.value > 0f) shift.animateTo(0f, tween(350))
    }
    return shift.asState()
}

@Composable fun ResourceChart(points: List<ResourcePoint>, cpuOnly: Boolean = false, seriesName: String = "CPU",
    day: Boolean = false, maxReading: Double = 100.0,
    label: (Double) -> String = { "${it.toInt()}%" }, wideScale: Boolean = false, timeRangeSeconds: Int? = null,
    liveSampleAt: Long? = null, endLabel: String = "Now") {
    val shift = rememberChartShiftSeconds(liveSampleAt)
    val timeRange = timeRangeSeconds ?: if (day) 86_400 else 1_800
    val visible = remember(points, timeRange) { points.filter { it.secondsAgo in 0..timeRange } }
    val ink = Accent; val muted = Muted; val rule = Rule
    val axisScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.height(if (cpuOnly) 90.dp else 160.dp).widthIn(min = ((if (wideScale) 60f else 32f) * axisScale).dp),
            verticalArrangement = Arrangement.SpaceBetween) {
            listOf(maxReading, maxReading / 2, 0.0).forEach {
                Text(label(it), color = Muted, fontSize = 11.sp, maxLines = 1,
                    autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 7.sp, maxFontSize = 11.sp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.fillMaxWidth().height(if (cpuOnly) 90.dp else 160.dp).semantics {
                contentDescription = "${if (cpuOnly) seriesName else "CPU and memory"} history, ${label(0.0)} to ${label(maxReading)}. Missing samples are gaps."
            }.drawWithCache {
                fun line(get: (ResourcePoint) -> Double?): Pair<Path, List<Offset>> {
                    val dots = mutableListOf<Offset>()
                    val path = Path(); var started = false
                    visible.forEach { point ->
                        val value = get(point)
                        if (value == null) started = false else {
                            val x = size.width * (1 - point.secondsAgo.toFloat() / timeRange)
                            val y = size.height * (1 - (value.coerceIn(0.0, maxReading) / maxReading).toFloat())
                            if (!started) path.moveTo(x, y) else path.lineTo(x, y)
                            if (timeRange == 60 && (!started || point == visible.last())) dots.add(Offset(x,y))
                            started = true
                        }
                    }
                    return path to dots
                }
                val cpu = line { it.cpu }
                val ram = if (cpuOnly) null else line { it.ram }
                val stroke = Stroke(2.dp.toPx())
                onDrawBehind {
                    repeat(3) { i -> drawLine(rule, Offset(0f, size.height * i / 2), Offset(size.width, size.height * i / 2), 1.dp.toPx()) }
                    if (timeRange == 60) repeat(7) { i ->
                        val x = size.width * i / 6
                        drawLine(rule, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                    }
                    clipRect {
                        translate(left = size.width * shift.value / timeRange) {
                            if (ram != null) {
                                drawPath(ram.first, muted, style = stroke)
                                ram.second.forEach { drawCircle(muted, 2.dp.toPx(), it) }
                            }
                            drawPath(cpu.first, ink, style = stroke)
                            cpu.second.forEach { drawCircle(ink, 2.dp.toPx(), it) }
                        }
                    }
                }
            })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                chartAxisLabels(timeRange).forEach { Text(if (it == "Now") endLabel else it, color = Muted, fontSize = 11.sp) }
            }
        }
    }
}
