package io.github.mans230.rdpmonitor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.ui.theme.Muted
import io.github.mans230.rdpmonitor.ui.theme.Rule
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.*

private fun JsonObject.numeric(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }
private fun JsonObject.duration(key: String) = numeric(key)?.intOrNull?.takeIf { it in 0..86400 }
private fun decimal(value: Double) = String.format(Locale.US, "%.3f", value).trimEnd('0').trimEnd('.')

private fun elapsed(seconds: Int) = buildList {
    if (seconds >= 3600) add("${seconds / 3600} h")
    if (seconds / 60 % 60 > 0) add("${seconds / 60 % 60} min")
    if (seconds % 60 > 0 || seconds == 0) add("${seconds % 60} s")
}.joinToString(" ")

private fun JsonObject.coverage(): String {
    val unknown = "Reporting availability unknown."
    val observed = duration("observed_s") ?: return unknown
    val down = duration("downtime_s")?.takeIf { it <= observed } ?: return unknown
    val gap = duration("unknown_s")?.takeIf { it + observed <= 86400 } ?: return unknown
    val pct = numeric("uptime_pct")?.doubleOrNull?.takeIf {
        observed > 0 && it in 0.0..100.0 && abs(it - 100.0 * (observed - down) / observed) < 0.001
    }
    val summary = pct?.let { "${decimal(it)}% reporting availability over ${elapsed(observed)} measured." }
        ?: return "$unknown ${elapsed(gap)} unmeasured."
    return "$summary Reporting downtime ${elapsed(down)}. Unmeasured ${elapsed(gap)}."
}

private fun trend(label: String, data: JsonObject?): String {
    val unknown = "$label trend unavailable."
    if (data == null) return unknown
    val rate = data.numeric("rate_pph")?.doubleOrNull?.takeIf { it in -1000.0..1000.0 }
    val span = data.duration("span_s")?.takeIf { it in 600..7200 }
    val change = when {
        rate == null || span == null -> label
        rate == 0.0 -> "$label showed no net trend over ${elapsed(span)}."
        else -> {
            val direction = if (rate > 0) "rose" else "fell"
            val unit = if (abs(rate) == 1.0) "point" else "points"
            "$label $direction ${decimal(abs(rate))} percentage $unit per hour over ${elapsed(span)}."
        }
    }
    val outlook = when ((data["outlook"] as? JsonPrimitive)?.contentOrNull) {
        "at_limit" -> "Usage is already at or above 90%."
        "need_data" -> "More continuous readings needed."
        "no_rise" -> "Too little growth to estimate when usage might reach 90%."
        "unstable" -> "Too variable for an estimate."
        "too_far" -> "90% is beyond the forecast window."
        "estimated" -> {
            val eta = data.duration("eta_s") ?: return unknown
            if (rate == null || rate <= 0 || span == null || span < 1500 ||
                eta !in 1..minOf(7200, span * 2)) return unknown
            val minutes = (eta / 60.0).roundToInt()
            val interval = when {
                eta < 60 -> "under a minute"
                minutes == 1 -> "about a minute"
                else -> "about $minutes minutes"
            }
            "Could reach 90% in $interval if this rise continues."
        }
        else -> return unknown
    }
    return if (change == label) "$label · $outlook" else "$change $outlook"
}

@Composable
private fun InsightHeading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun GoogleInsights(data: JsonObject?) {
    if (data == null) return
    val reasons = (data["reasons"] as? JsonArray).orEmpty().take(6).mapNotNull { item ->
        (item as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() && it.length <= 160 }
    }
    val score = data.numeric("score")?.intOrNull?.takeIf { it in 0..100 && reasons.isNotEmpty() }
    val trends = data["trends"] as? JsonObject
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(color = Rule)
        InsightHeading(score?.let { "Health score $it out of 100" } ?: "Health score unavailable")
        reasons.forEach { Text(it) }
        HorizontalDivider(color = Rule)
        InsightHeading("Reporting in the past 24 hours")
        Text(data.coverage())
        val month = data.numeric("month_uptime_pct")?.doubleOrNull?.takeIf { it in 0.0..100.0 }
        val measured = data.numeric("month_observed_s")?.intOrNull?.takeIf { it in 1..2592000 }
        if (month != null && measured != null) {
            Text("Last 30 days (UTC) · ${decimal(month)}% over ${elapsed(measured)} measured")
        }
        Text("Downtime starts after 90 seconds of silence. It doesn’t tell us whether Windows stopped. " +
            "Gaps in monitoring are excluded.", color = Muted, style = MaterialTheme.typography.bodySmall)
        HorizontalDivider(color = Rule)
        InsightHeading("Resource trends")
        if (trends.isNullOrEmpty()) {
            Text("Waiting for fresh readings.", color = Muted)
        } else {
            Text(trend("CPU", trends["cpu"] as? JsonObject))
            Text(trend("RAM", trends["ram"] as? JsonObject))
            Text(trend("Fullest disk", trends["disk"] as? JsonObject))
            Text("Estimates use at least 25 minutes of continuous readings and look ahead at most two hours.",
                color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}
