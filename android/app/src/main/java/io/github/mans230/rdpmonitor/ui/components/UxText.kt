package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.mans230.rdpmonitor.R

import kotlinx.serialization.json.*
import java.text.DateFormat
import java.util.Date

@Composable fun scopeTitle(scope: String) =
    if (scope == "administration") stringResource(R.string.scope_administration) else stringResource(R.string.scope_monitoring_only)
fun diagnosticTitle(op: String) = mapOf("diagnose" to "Server health report", "logstats" to "Event log summary", "logs" to "Windows event logs",
    "firewall" to "Firewall status", "netstat" to "Network connections", "when" to "Session timeline", "ps" to "Process report", "bigfiles" to "Find large files",
    "temp" to "Temporary file usage", "startup" to "Startup programs", "updates" to "Windows updates", "sysinfo" to "System information", "harden" to "Security posture",
    "report" to "Monitoring report", "logins" to "Login history", "botlog" to "Bot log", "dumps" to "Recent crash reports", "speedtest" to "Network speed test", "nettest" to "Test a network host")[op] ?: op
fun diagnosticRequiresArgument(op: String) = op == "ps" || op == "nettest"
fun diagnosticHint(op: String) = when (op) {
    "nettest" -> "Required: a host name or IP address, for example 1.1.1.1."
    "ps" -> "Required: a process name, for example chrome. An empty value is rejected by the server."
    "logs" -> "Optional: days and severity, for example 7 error. Leave empty for 1 day at error level."
    "diagnose" -> "Optional: number of days (1–30). Leave empty for 1 day."
    "logstats" -> "Optional: number of days (1–30). Leave empty for 7 days."
    "logins" -> "Optional: how many recent sign-ins to list (1–30). Leave empty for 10. The lookup always covers the last 3 days."
    "when" -> "Optional: cpu or ram, and a percent, for example ram 90. Leave empty for CPU at 80% over the last 24 hours."
    "bigfiles" -> "Scans the system drive for the 20 largest files. Extra text is ignored, and this can take several minutes."
    "speedtest" -> "Measures server network speed. It can take a few minutes and uses network traffic. No parameters are needed."
    else -> "Leave parameters empty. This report does not use extra parameters."
}
fun readableValue(key: String, value: JsonPrimitive): String {
    if (value is JsonNull) return "Unavailable"
    val name = key.lowercase()
    value.booleanOrNull?.let { yes -> return when {
        name == "healthy" -> if (yes) "Healthy" else "Needs attention"
        name == "installed" -> if (yes) "Installed" else "Not installed"
        name.endsWith("enabled") -> if (yes) "Enabled" else "Disabled"
        else -> if (yes) "Yes" else "No"
    } }
    value.doubleOrNull?.let { number ->
        if (number.isFinite() && name in setOf("size", "rss", "free", "used", "avail", "quota_bytes", "quota_remaining") || number.isFinite() && name.endsWith("_bytes"))
            return bytes(number.toLong())
        if (number in 100_000_000.0..10_000_000_000.0 && name in setOf("t", "ts", "modified", "created", "started", "finished", "expires", "collected_at"))
            return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date((number * 1000).toLong()))
    }
    return value.content.ifBlank { "Not configured" }
}
