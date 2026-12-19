package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import java.util.Locale

/** A number that can ease between readings, with any unit suffix kept verbatim. */
internal data class ParsedReading(val number: Double, val decimals: Int, val suffix: String)

private val readingPattern = Regex("^([-+]?\\d+(?:\\.\\d+)?)(\\D*)$")

internal fun parseReading(text: String): ParsedReading? {
    val match = readingPattern.matchEntire(text.trim()) ?: return null
    val number = match.groupValues[1].toDoubleOrNull() ?: return null
    val decimals = match.groupValues[1].substringAfter('.', "").length
    return ParsedReading(number, decimals, match.groupValues[2])
}

internal fun formatReading(value: Double, parsed: ParsedReading): String =
    String.format(Locale.US, "%.${parsed.decimals}f", value) + parsed.suffix

/**
 * Reading text that eases to a new sample instead of snapping. Non-numeric labels stay static,
 * the first value is painted settled, and reduced motion writes the target immediately.
 */
@Composable fun AnimatedReading(value: String, style: TextStyle, modifier: Modifier = Modifier,
                                color: Color = Color.Unspecified, maxLines: Int = Int.MAX_VALUE,
                                textAlign: TextAlign? = null) {
    val target = remember(value) { parseReading(value) }
    val motion = LocalMotionEnabled.current
    val progress = remember { Animatable(target?.number?.toFloat() ?: 0f) }
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(value, motion) {
        val next = target ?: return@LaunchedEffect
        if (!motion || !started) {
            progress.snapTo(next.number.toFloat())
            started = true
            return@LaunchedEffect
        }
        progress.animateTo(next.number.toFloat(), tween(620, easing = LiquidMotion.EaseOut))
    }
    val shown = if (target == null) value else formatReading(progress.value.toDouble(), target)
    Text(shown, modifier, color = color, style = style, maxLines = maxLines, textAlign = textAlign ?: TextAlign.Unspecified)
}
