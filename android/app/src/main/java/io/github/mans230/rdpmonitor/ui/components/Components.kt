package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import io.github.mans230.rdpmonitor.core.model.HISTORY_RETENTION_SECONDS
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
    Box(modifier) { CossFrame(title, subtitle) { CossPanel(content = content) } }
}
@Composable fun MetricRow(label: String, value: String, detail: String? = null) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(.45f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            detail?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodyMedium) }
        }
        Text(value, Modifier.weight(.55f), textAlign = androidx.compose.ui.text.style.TextAlign.End,
            style = ReadingStyle.copy(fontSize = 16.sp), color = if (value == "—") Muted else MaterialTheme.colorScheme.onSurface)
    }
}
/** Page-level vertical rhythm shared by every route so pages do not stack their own gaps. */
val PageStackGap = 12.dp

@Composable fun PageTitle(title: String, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, Modifier.testTag("page-title-$title"), style = MaterialTheme.typography.titleLarge.copy(fontSize = 23.sp, lineHeight = 27.sp, letterSpacing = (-.5).sp))
        if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = Muted)
    }
}
@Composable fun Notice(text: String, warning: Boolean = false) {
    Row(Modifier.fillMaxWidth().border(1.dp, Rule, RoundedCornerShape(8.dp)).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (warning) "!" else "·", color = if (warning) Warning else Signal, fontWeight = FontWeight.Bold)
        Text(text, color = Muted, style = MaterialTheme.typography.bodyMedium)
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
    seconds <= HISTORY_RETENTION_SECONDS ->
        if (seconds % 3_600 == 0) "${seconds / 3_600} hr ago" else String.format(Locale.US, "%.1f hr ago", seconds / 3_600.0)
    else -> "${seconds / 86_400} d ago"
}

/** Three axis labels for one chart window: the full window, its midpoint and now. */
fun chartAxisLabels(seconds: Int): List<String> =
    listOf(axisAgeLabel(seconds), axisAgeLabel(seconds / 2).removeSuffix(" ago"), "Now")

@Composable fun ResourceChart(points: List<ResourcePoint>, cpuOnly: Boolean = false, seriesName: String = "CPU",
    day: Boolean = false, maxReading: Double = 100.0,
    label: (Double) -> String = { "${it.toInt()}%" }, wideScale: Boolean = false, timeRangeSeconds: Int? = null) {
    val timeRange = timeRangeSeconds ?: if (day) 86_400 else 1_800
    val visible = remember(points, timeRange) { points.filter { it.secondsAgo in 0..timeRange } }
    val ink = Signal; val muted = Muted; val rule = Rule
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.height(if (cpuOnly) 90.dp else 160.dp).width(if (wideScale) 60.dp else 32.dp),
            verticalArrangement = Arrangement.SpaceBetween) {
            listOf(maxReading, maxReading / 2, 0.0).forEach { Text(label(it), color = Muted, fontSize = 11.sp) }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Canvas(Modifier.fillMaxWidth().height(if (cpuOnly) 90.dp else 160.dp).semantics {
                contentDescription = "${if (cpuOnly) seriesName else "CPU and memory"} history, ${label(0.0)} to ${label(maxReading)}. Missing samples are gaps."
            }) {
                repeat(3) { i -> drawLine(rule, Offset(0f, size.height * i / 2), Offset(size.width, size.height * i / 2), 1.dp.toPx()) }
                fun line(color: Color, get: (ResourcePoint) -> Double?) {
                    val path = Path(); var started = false
                    visible.forEach { point ->
                        val value = get(point)
                        if (value == null) started = false else {
                            val x = size.width * (1 - point.secondsAgo.toFloat() / timeRange)
                            val y = size.height * (1 - (value.coerceIn(0.0, maxReading) / maxReading).toFloat())
                            if (!started) path.moveTo(x, y) else path.lineTo(x, y)
                            started = true
                        }
                    }
                    drawPath(path, color, style = Stroke(2.dp.toPx()))
                }
                line(ink) { it.cpu }; if (!cpuOnly) line(muted) { it.ram }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                chartAxisLabels(timeRange).forEach { Text(it, color = Muted, fontSize = 11.sp) }
            }
        }
    }
}

/**
 * Rate series from recorded history. A null reading breaks the line, so a sampler gap is never drawn as zero.
 * The axis scales to the largest measured rate in the window instead of a fixed percentage.
 */
@Composable fun RateHistoryChart(points: List<ResourcePoint>, timeRangeSeconds: Int,
    primary: (ResourcePoint) -> Double?, primaryLabel: String,
    secondary: ((ResourcePoint) -> Double?)? = null, secondaryLabel: String? = null) {
    val visible = remember(points, timeRangeSeconds) { points.filter { it.secondsAgo in 0..timeRangeSeconds } }
    val maximum = visible.flatMap { point -> listOfNotNull(primary(point), secondary?.invoke(point)) }
        .maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
    val ink = Signal; val muted = Muted; val rule = Rule
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("— $primaryLabel", color = ink, style = MaterialTheme.typography.bodySmall)
            secondaryLabel?.let { Text("— $it", color = muted, style = MaterialTheme.typography.bodySmall) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.height(110.dp).width(64.dp), verticalArrangement = Arrangement.SpaceBetween) {
                listOf(maximum, maximum / 2, 0.0).forEach { Text(rate(it), color = Muted, fontSize = 11.sp) }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Canvas(Modifier.fillMaxWidth().height(110.dp).semantics {
                    contentDescription = "$primaryLabel history, 0 to ${rate(maximum)}. Missing samples are gaps."
                }) {
                    repeat(3) { index ->
                        val y = size.height * index / 2
                        drawLine(rule, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                    }
                    fun line(color: Color, get: (ResourcePoint) -> Double?) {
                        val path = Path(); var started = false
                        visible.forEach { point ->
                            val value = get(point)
                            if (value == null) started = false else {
                                val x = size.width * (1 - point.secondsAgo.toFloat() / timeRangeSeconds)
                                val y = size.height * (1 - (value.coerceIn(0.0, maximum) / maximum).toFloat())
                                if (!started) path.moveTo(x, y) else path.lineTo(x, y)
                                started = true
                            }
                        }
                        drawPath(path, color, style = Stroke(2.dp.toPx()))
                    }
                    line(ink, primary)
                    secondary?.let { line(muted, it) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    chartAxisLabels(timeRangeSeconds).forEach { Text(it, color = Muted, fontSize = 11.sp) }
                }
            }
        }
    }
}
