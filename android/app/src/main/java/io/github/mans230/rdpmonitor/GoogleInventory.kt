package io.github.mans230.rdpmonitor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.ui.theme.Muted
import io.github.mans230.rdpmonitor.ui.theme.Rule
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

private fun JsonElement?.scalar() = (this as? JsonPrimitive)?.takeUnless { it.isString }
private fun JsonElement?.seconds() = scalar()?.longOrNull?.takeIf { it in 1..253402300799L }
private fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private val versionPattern = Regex("""[0-9]{1,8}(\.[0-9]{1,8}){0,5}""")
private val productPattern = Regex("""[A-Za-z0-9][A-Za-z0-9 .+\-]{0,47}""")

private fun dateTime(seconds: Long): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(seconds))

private fun temperature(value: JsonElement?, limit: Int): String {
    val c = value.scalar()?.intOrNull?.takeIf { it in 1..150 } ?: return "unknown or unsupported"
    return if (c >= limit) "$c °C · high" else "$c °C"
}

@Composable
private fun InventoryHeading(title: String) {
    HorizontalDivider(color = Rule)
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Certificates(data: JsonElement?, at: Long) {
    InventoryHeading("Selected certificates")
    val certs = data as? JsonArray
    when {
        certs == null || certs.size > 8 -> Text("Certificate readings unavailable", color = Muted)
        certs.isEmpty() -> Text("No certificates selected on this VM", color = Muted)
        else -> certs.forEachIndexed { index, value ->
            val expiry = value.seconds()
            val status = when {
                expiry == null -> "expiry unknown"
                expiry <= at -> "expired on ${dateTime(expiry)}"
                expiry - at <= 30L * 86400 -> "expires within 30 days · ${dateTime(expiry)}"
                else -> "expires on ${dateTime(expiry)}"
            }
            Text("Certificate ${index + 1} · $status")
        }
    }
}

@Composable
private fun Software(data: JsonObject) {
    InventoryHeading("Machine-wide software")
    val apps = data["software"] as? JsonObject
    val other = data["other"].scalar()?.intOrNull?.takeIf { it in 0..8192 }
    if (apps == null || apps.size > 72 || other == null || apps.keys.any { !productPattern.matches(it) }) {
        Text("Software inventory unavailable", color = Muted)
        return
    }
    val rows = remember(apps) { apps.entries.sortedBy { it.key } }
    var expanded by remember(apps) { mutableStateOf(false) }
    if (rows.isEmpty()) Text("No tracked products detected")
    rows.take(if (expanded) rows.size else 6).forEach { (name, value) ->
        val version = value.text()?.takeIf { it.length <= 32 && versionPattern.matches(it) }
        Text("$name · ${version ?: "version unknown"}")
    }
    if (rows.size > 6) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Show fewer products" else "Show all ${rows.size} products")
        }
    }
    Text("Other registry entries omitted for privacy · $other. Changes appear in the timeline.",
        color = Muted, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun GoogleInventory(data: JsonObject?, current: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val at = data?.get("at").seconds()
        if (data == null || at == null) {
            Text("Inventory unavailable. Collection is optional on each VM.", color = Muted)
            return@Column
        }
        if (!current) {
            Text("Inventory readings are stale. Current software and hardware status is unknown.",
                color = MaterialTheme.colorScheme.error)
            return@Column
        }
        Text("All statuses refer to the last observation.", color = Muted)
        InventoryHeading("Windows Update")
        val pending = data["pending"].scalar()?.intOrNull?.takeIf { it in 0..100000 }
        val reboot = when (data["reboot"].scalar()?.booleanOrNull) {
            true -> "required"
            false -> "not indicated"
            null -> "unknown"
        }
        Text("Pending software updates · ${pending ?: "unknown"}")
        Text("Update restart · $reboot")
        Text("Windows checks its local cache, which may be outdated. Hidden updates and drivers are excluded.",
            color = Muted, style = MaterialTheme.typography.bodySmall)
        InventoryHeading("Hardware")
        val disk = when (data["disk"].text()) {
            "healthy" -> "healthy"
            "warning" -> "warning"
            "unhealthy" -> "unhealthy"
            else -> "unknown or unsupported"
        }
        Text("Disk health · $disk")
        Text("Hottest reporting disk · ${temperature(data["disk_c"], 60)}")
        Text("Hottest reporting thermal zone · ${temperature(data["zone_c"], 90)}")
        Text("A VM may expose only virtual disks or a subset of sensors.",
            color = Muted, style = MaterialTheme.typography.bodySmall)
        Certificates(data["certs"], at)
        Software(data)
    }
}
