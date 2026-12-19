package io.github.mans230.rdpmonitor

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.ui.theme.Muted
import io.github.mans230.rdpmonitor.ui.theme.Rule
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import kotlinx.serialization.json.*

private val utcFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.US)
    .withResolverStyle(ResolverStyle.STRICT)
private val weekdayFormat = DateTimeFormatter.ofPattern("EEEE", Locale.US)
private const val maxEpoch = 253402300799L

private fun utc(seconds: Long) = Instant.ofEpochSecond(seconds).atOffset(ZoneOffset.UTC)
private fun stamp(seconds: Long) = utcFormat.format(utc(seconds))

internal fun historyTarget(text: String, now: Long): Long? = runCatching {
    LocalDateTime.parse(text, utcFormat).toEpochSecond(ZoneOffset.UTC)
}.getOrNull()?.takeIf { it in 1..minOf(now, maxEpoch) }

private fun JsonElement?.number() = (this as? JsonPrimitive)?.takeUnless { it.isString }
private fun JsonObject.long(key: String, max: Long = maxEpoch) =
    get(key).number()?.longOrNull?.takeIf { it in 0..max }
private fun JsonObject.time(key: String, now: Long) = long(key, now)?.takeIf { it > 0 }
private fun JsonObject.value(key: String, max: Double = 100.0) =
    get(key).number()?.doubleOrNull?.takeIf { it in 0.0..max }

private fun decimal(value: Double) = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
private fun duration(seconds: Long) = buildList {
    if (seconds >= 86400) add("${seconds / 86400} d")
    if (seconds / 3600 % 24 > 0) add("${seconds / 3600 % 24} h")
    if (seconds / 60 % 60 > 0) add("${seconds / 60 % 60} min")
    if (seconds % 60 > 0 || seconds == 0L) add("${seconds % 60} s")
}.joinToString(" ")

private fun JsonObject.rate(key: String): String {
    val rate = value(key, 1e14) ?: return "unknown"
    return when {
        rate >= 1e6 -> "${decimal(rate / 1e6)} MB/s"
        rate >= 1e3 -> "${decimal(rate / 1e3)} kB/s"
        else -> "${decimal(rate)} B/s"
    }
}

private data class SessionInterval(val activeSeconds: Long, val disconnects: Long)

private fun JsonObject.intervals(key: String): List<SessionInterval>? {
    val rows = get(key) as? JsonArray ?: return null
    if (rows.size > 56) return null
    return rows.map {
        val pair = it as? JsonArray ?: return null
        if (pair.size != 2) return null
        val seconds = pair[0].number()?.longOrNull?.takeIf { n -> n in 0..maxEpoch } ?: return null
        val drops = pair[1].number()?.longOrNull?.takeIf { n -> n in 0..maxEpoch } ?: return null
        SessionInterval(seconds, drops)
    }
}

@Composable
private fun HistoryHeading(title: String) {
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Detail(text: String) {
    Text(text, color = Muted, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun TimeControls(data: JsonObject, now: Long, at: Long?, pivot: Long, select: (Long?) -> Unit) {
    val previous = data.time("previous", now)?.takeIf { it < pivot }
    val next = data.time("next", now)?.takeIf { it > pivot }
    var editing by remember(at) { mutableStateOf(false) }
    var input by remember(at) { mutableStateOf(stamp(pivot)) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { previous?.let(select) }, enabled = previous != null) { Text("Earlier") }
        TextButton(onClick = { select(null) }, enabled = at != null) { Text("Latest") }
        TextButton(onClick = { next?.let(select) }, enabled = next != null) { Text("Later") }
    }
    if (editing) {
        val target = historyTarget(input, now)
        OutlinedTextField(
            value = input, onValueChange = { input = it.take(19) },
            label = { Text("Date and time in UTC") }, singleLine = true,
            isError = target == null, modifier = Modifier.fillMaxWidth(),
            supportingText = { Text("YYYY-MM-DD HH:MM:SS · Past times only") }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { target?.let(select); editing = false }, enabled = target != null) { Text("Go to time") }
            TextButton(onClick = { editing = false }) { Text("Cancel") }
        }
    } else {
        OutlinedButton(onClick = { input = stamp(pivot); editing = true }, modifier = Modifier.fillMaxWidth()) {
            Text("Choose date and time")
        }
        val jumps = data["jumps"] as? JsonObject
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            for ((seconds, unit) in listOf(3600L to "hour", 86400L to "day", 604800L to "week")) {
                val target = pivot - seconds
                val stored = jumps?.time(unit, now)?.takeIf { target - it in 0L..299L }
                TextButton(onClick = { select(stored ?: target) }, enabled = target > 0,
                    modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 2.dp)) {
                    Text("1 $unit back")
                }
            }
        }
    }
}

private fun JsonObject?.mean(group: String, key: String): String {
    val metric = (this?.get(group) as? JsonObject)?.get(key) as? JsonObject
    val count = metric?.long("samples", 2419200)
    val mean = metric?.value("mean")
    if (count == null || mean == null || count == 0L) return "no data"
    return "${decimal(mean)}% ($count)"
}

@Composable
private fun Performance(point: JsonObject, baselines: JsonObject?, ts: Long) {
    val time = utc(ts)
    val weekday = weekdayFormat.format(time)
    val hour = time.hour.toString().padStart(2, '0')
    HistoryHeading("Performance")
    for ((key, title) in listOf("cpu" to "CPU", "ram" to "RAM", "disk" to "Fullest disk")) {
        val reading = point.value(key)?.let { "${decimal(it)}%" } ?: "unknown"
        Column {
            Text("$title · $reading", style = MaterialTheme.typography.titleSmall)
            Detail("$hour:00 UTC average · ${baselines.mean("hour", key)}")
            Detail("$weekday average · ${baselines.mean("weekday", key)}")
        }
    }
    Detail("Averages use earlier days in the 28-day history. Counts in parentheses show how many readings contributed.")
    Text("Uptime · " + (point.long("uptime_s")?.let(::duration) ?: "unknown"))
    Text("Download · ${point.rate("down_bps")}   Upload · ${point.rate("up_bps")}")
}

@Composable
private fun SessionDetails(rdp: JsonObject?, now: Long) {
    val sampled = rdp?.time("ts", now)
    val active = rdp?.intervals("active")
    val disconnected = rdp?.intervals("disconnected")
    if (sampled == null || active == null || disconnected == null || active.size + disconnected.size > 56) {
        Text("No RDP observation for this reading.")
        return
    }
    Text("${active.size} active · ${disconnected.size} disconnected")
    Detail("Observed at ${stamp(sampled)} UTC")
    if (active.isEmpty() && disconnected.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "Hide sessions" else "Show anonymous sessions")
    }
    if (expanded) {
        Detail("Each row shows active time and disconnects since uninterrupted observations began. Order can change.")
        for ((label, rows) in listOf("Active" to active, "Disconnected" to disconnected)) {
            rows.forEachIndexed { index, session ->
                val count = if (session.disconnects == 1L) "1 disconnect" else "${session.disconnects} disconnects"
                Text("$label ${index + 1} · ${duration(session.activeSeconds)} active · $count")
            }
        }
    }
}

@Composable
private fun SessionTotals(summary: JsonObject?, ts: Long) {
    if (summary == null) return
    val since = summary.long("since", ts) ?: return
    val peak = summary.long("peak", 56) ?: return
    val measured = summary.long("observed_s", 86500) ?: return
    val active = summary.long("active_s", measured * 56) ?: return
    val drops = summary.long("disconnects", measured * 56) ?: return
    Text("Peak concurrent sessions · $peak")
    if (measured > 0) {
        Text("Combined active time · ${duration(active)}")
        Text("Observed disconnects · $drops")
        Detail("Measured ${duration(measured)} between ${stamp(since)} UTC and this reading. " +
            "Overlapping sessions add to combined time. Gaps and sessions that disappear do not count as disconnects.")
    } else {
        Detail("No consecutive RDP observations in this window. Duration and disconnects are unknown.")
    }
}

@Composable
internal fun GoogleHistoryExplorer(data: JsonObject?, select: (Long?) -> Unit) {
    val now = data?.time("now", maxEpoch)
    val at = now?.let { data?.time("at", it) }
    if (data == null || now == null || (at == null && data["at"] != null && data["at"] != JsonNull)) {
        Text("History unavailable.")
        return
    }
    val point = data["snapshot"] as? JsonObject
    val ts = point?.time("ts", at ?: now)?.takeIf { at == null || at - it < 10 }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HistoryHeading(if (at == null) "Latest recorded reading" else "Historical reading")
        if (at != null && at != ts) Detail("Requested ${stamp(at)} UTC")
        if (ts != null) Text("${stamp(ts)} UTC", style = MaterialTheme.typography.titleLarge)
        else Text(if (at == null) "No readings stored yet." else "No stored reading in the 10 seconds ending here.")
        TimeControls(data, now, at, ts ?: at ?: now, select)
        Detail("After one hour, one reading per five minutes remains for up to 28 days. " +
            "Quick jumps can land up to five minutes earlier. Earlier and Later step between stored readings.")
        if (point != null && ts != null) {
            HorizontalDivider(color = Rule)
            Performance(point, data["baselines"] as? JsonObject, ts)
            HorizontalDivider(color = Rule)
            HistoryHeading("Remote Desktop sessions")
            SessionDetails(point["rdp"] as? JsonObject, ts)
            SessionTotals(data["sessions"] as? JsonObject, ts)
        }
    }
}
