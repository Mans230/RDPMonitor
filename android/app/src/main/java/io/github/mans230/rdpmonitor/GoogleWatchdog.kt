package io.github.mans230.rdpmonitor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.ui.components.Section
import io.github.mans230.rdpmonitor.ui.theme.Muted
import io.github.mans230.rdpmonitor.ui.theme.Rule
import io.github.mans230.rdpmonitor.ui.theme.Warning
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.serialization.json.*

internal data class WatchdogReport(
    val at: Long, val items: List<WatchdogItem>, val history: List<WatchdogEvent>?
)

internal data class WatchdogItem(
    val id: String, val label: String, val app: Boolean, val status: String,
    val uptime: Long?, val cpu: Double?, val memory: Double?, val exits: Int?,
    val growth: Boolean, val overBudget: Boolean, val downtime: Long?
)

internal data class WatchdogEvent(val at: Long, val label: String, val description: String)

private val watchId = Regex("[a-z0-9][a-z0-9_-]{0,31}")
private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.value(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }
private fun JsonObject.stamp() = value("at")?.longOrNull?.takeIf { it in 1..253402300799L }

private fun JsonObject.observation(at: Long): WatchdogItem? {
    val id = string("id")?.takeIf(watchId::matches) ?: return null
    val label = string("label")?.takeIf { name ->
        name.codePointCount(0, name.length) in 1..32 && Character.isLetterOrDigit(name.codePointAt(0)) &&
            name == name.trim() && name.codePoints().allMatch {
                Character.isLetterOrDigit(it) || it == ' '.code || it == '_'.code || it == '-'.code
            }
    } ?: return null
    val app = when (string("type")) {
        "app" -> true
        "service" -> false
        else -> return null
    }
    val status = when (string("status")) {
        "running" -> "Running"
        "stopped" -> "Stopped"
        else -> "Unknown"
    }
    val live = takeIf { status == "Running" }
    val cpu = live?.value("cpu")?.doubleOrNull?.takeIf { it in 0.0..100.0 }
    val memory = live?.value("memory_mb")?.doubleOrNull?.takeIf { it in 0.0..1073741824.0 }
    return WatchdogItem(
        id, label, app, status, live?.value("uptime_s")?.longOrNull?.takeIf { it in 0..at },
        cpu, memory, value("exits")?.intOrNull?.takeIf { it in 0..120 },
        memory != null && value("growth")?.booleanOrNull == true,
        (memory != null || cpu != null) && value("over_budget")?.booleanOrNull == true,
        value("downtime_s")?.longOrNull?.takeIf { status == "Stopped" && it in 0..at }
    )
}

private fun JsonObject.recovery(items: List<WatchdogItem>): List<WatchdogEvent>? {
    val rows = (get("recovery") as? JsonObject)?.get("history") as? JsonArray ?: return null
    if (rows.size > 8) return null
    var previous = Long.MAX_VALUE
    return rows.map { element ->
        val row = element as? JsonObject ?: return null
        val at = row.stamp()?.takeIf { it <= previous } ?: return null
        previous = at
        val target = items.singleOrNull { it.id == row.string("id") } ?: return null
        val message = when (row.string("result")) {
            "reserved" -> "Attempt recorded, outcome unknown"
            "requested" -> if (!target.app) "Start requested" else return null
            "failed" -> if (!target.app) "Service check or start failed" else return null
            "skipped" -> if (!target.app) "Start skipped" else return null
            "manual" -> if (target.app) "Local notice logged for manual recovery" else return null
            "notice_failed" -> if (target.app) "Local notice failed" else return null
            else -> return null
        }
        WatchdogEvent(at, target.label, message)
    }
}

internal fun decodeGoogleWatchdog(data: JsonObject?): WatchdogReport? {
    val at = data?.stamp() ?: return null
    val rows = data["items"] as? JsonArray ?: return null
    if (rows.size !in 1..8) return null
    val items = rows.map { (it as? JsonObject)?.observation(at) ?: return null }
    if (items.distinctBy { it.id }.size != items.size) return null
    return WatchdogReport(at, items, data.recovery(items))
}

private fun watchTime(seconds: Long) = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
    .format(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))

private fun watchNumber(value: Double?, unit: String) =
    value?.let { String.format(Locale.getDefault(), "%.1f", it) + unit } ?: "unknown"

private fun watchDuration(seconds: Long?) = when {
    seconds == null -> "unknown"
    seconds >= 86400 -> "${seconds / 86400} d ${seconds / 3600 % 24} h"
    seconds >= 3600 -> "${seconds / 3600} h ${seconds / 60 % 60} min"
    seconds >= 60 -> "${seconds / 60} min ${seconds % 60} s"
    else -> "$seconds s"
}

@Composable
private fun WatchdogRow(item: WatchdogItem) {
    val kind = if (item.app) "Desktop app" else "Windows service"
    val count = item.exits?.let { if (it == 1) "1 interruption" else "$it interruptions" }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(item.label, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text("$kind · ${item.status}", color = when (item.status) {
            "Stopped" -> Warning
            "Running" -> MaterialTheme.colorScheme.onSurface
            else -> Muted
        })
        if (item.status == "Running") {
            Text("Process uptime ${watchDuration(item.uptime)}")
            Text("CPU ${watchNumber(item.cpu, "%")} · Memory ${watchNumber(item.memory, " MiB")}")
        } else if (item.status == "Stopped") {
            item.downtime?.let { Text("Observed downtime ${watchDuration(it)}") }
            if (item.app) Text("Check the desktop session and reopen the app there if needed.", color = Warning)
        }
        if (item.overBudget) Text("Resource budget exceeded", color = Warning)
        if (item.growth) Text("Sustained memory growth observed", color = Warning)
        Text(count?.let { "$it observed in the past hour" } ?: "Interruption count unavailable",
            style = MaterialTheme.typography.bodySmall, color = Muted)
    }
}

@Composable
internal fun GoogleWatchdog(data: JsonObject?, current: Boolean) {
    val report = decodeGoogleWatchdog(data)
    if (report == null) {
        Section("Watchdog") {
            Text("No usable reading. Check the local watch list on this VM.", color = Muted)
        }
        return
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val running = report.items.count { it.status == "Running" }
        if (!current) {
            Text("Watchdog readings are stale. Current app and service status is unknown.", color = Warning)
        } else Section("Apps and services", "$running of ${report.items.size} running at the last observation") {
            report.items.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider(color = Rule)
                WatchdogRow(item)
            }
            Text("Sampling can miss short stops. An interruption count alone can’t establish downtime.",
                color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        Section("Recovery history", "Only a local Windows operator can enable recovery.") {
            val history = report.history
            when {
                history == null -> Text("Recovery history unavailable.", color = Muted)
                history.isEmpty() -> Text("No attempts recorded for these targets.", color = Muted)
                else -> {
                    history.forEachIndexed { index, event ->
                        if (index > 0) HorizontalDivider(color = Rule)
                        Column {
                            Text("${event.label} · ${event.description}")
                            Text(watchTime(event.at), color = Muted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text("Check the next reading to confirm a service started.",
                        color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
