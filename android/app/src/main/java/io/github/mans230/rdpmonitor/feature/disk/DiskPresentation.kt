package io.github.mans230.rdpmonitor.feature.disk

import io.github.mans230.rdpmonitor.core.model.*
import java.util.Locale

/** Formatting and threshold rules for the Disk section. Pure functions so they are unit-testable. */

enum class DiskHealth { Healthy, AboveThreshold, Unknown }

internal fun diskBytes(value: Long?): String {
    if (value == null || value < 0) return "—"
    if (value < 1024) return "$value B"
    val units = listOf("KiB", "MiB", "GiB", "TiB", "PiB")
    var amount = value / 1024.0
    var index = 0
    while (amount >= 1024 && index < units.lastIndex) {
        amount /= 1024
        index++
    }
    return String.format(Locale.US, "%.1f %s", amount, units[index])
}

internal fun diskPercentText(value: Double?): String =
    if (value == null || !value.isFinite() || value < 0) "—" else String.format(Locale.US, "%.1f%%", value)

internal fun diskRateText(value: Double?): String {
    if (value == null || !value.isFinite() || value < 0) return "—"
    return when {
        value < 1024 -> String.format(Locale.US, "%.0f B/s", value)
        value < 1024.0 * 1024 -> String.format(Locale.US, "%.1f KiB/s", value / 1024)
        value < 1024.0 * 1024 * 1024 -> String.format(Locale.US, "%.1f MiB/s", value / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.2f GiB/s", value / (1024.0 * 1024 * 1024))
    }
}

internal fun diskIopsText(value: Double?): String {
    if (value == null || !value.isFinite() || value < 0) return "—"
    val format = when {
        value >= 100 -> "%.0f"
        value >= 10 -> "%.1f"
        else -> "%.2f"
    }
    return String.format(Locale.US, "$format IOPS", value)
}

internal fun diskLatencyText(value: Double?): String {
    if (value == null || !value.isFinite() || value < 0) return "—"
    return when {
        value < 0.01 -> "<0.01 ms"
        value < 1 -> String.format(Locale.US, "%.2f ms", value)
        else -> String.format(Locale.US, "%.1f ms", value)
    }
}

/** The monitor's own threshold decides health; without a threshold the state is unknown, not healthy. */
internal fun diskHealth(usedPercent: Double?, thresholdPercent: Double?): DiskHealth = when {
    usedPercent == null || !usedPercent.isFinite() || usedPercent < 0 -> DiskHealth.Unknown
    thresholdPercent == null || !thresholdPercent.isFinite() || thresholdPercent <= 0 -> DiskHealth.Unknown
    usedPercent >= thresholdPercent -> DiskHealth.AboveThreshold
    else -> DiskHealth.Healthy
}

internal fun diskHealthText(health: DiskHealth, thresholdPercent: Double?): String {
    val threshold = thresholdPercent?.takeIf { it.isFinite() && it > 0 }?.let { String.format(Locale.US, "%.0f%%", it) }
    return when (health) {
        DiskHealth.Healthy -> "Healthy · below ${threshold ?: "the"} threshold"
        DiskHealth.AboveThreshold -> "Above the $threshold threshold"
        DiskHealth.Unknown -> "Threshold state unavailable"
    }
}

internal fun diskFreeText(free: Long?, total: Long?): String = when {
    free != null && total != null -> "${diskBytes(free)} free of ${diskBytes(total)}"
    free != null -> "${diskBytes(free)} free · total not reported"
    total != null -> "Total ${diskBytes(total)} · free not reported"
    else -> "Capacity not reported"
}

internal fun diskUsedText(used: Long?, total: Long?): String = when {
    used != null && total != null -> "${diskBytes(used)} used of ${diskBytes(total)}"
    used != null -> "${diskBytes(used)} used"
    else -> "Used space not reported"
}

internal fun diskMountLabel(row: DiskRow): String = row.mount ?: row.device ?: row.name

internal fun diskFilesystemLabel(row: DiskRow): String = row.fsType ?: "Filesystem not reported"

/** A partial size is shown as a lower bound instead of implying an exact measurement. */
internal fun diskUsageSizeLabel(sizeBytes: Long?, complete: Boolean): String = when {
    sizeBytes == null -> "Not measured"
    complete -> diskBytes(sizeBytes)
    else -> "≥ ${diskBytes(sizeBytes)}"
}

internal fun diskShare(sizeBytes: Long?, totalBytes: Long?): Double? {
    if (sizeBytes == null || totalBytes == null || sizeBytes < 0 || totalBytes <= 0) return null
    return (sizeBytes.toDouble() / totalBytes).takeIf { it in 0.0..1.0 }
}

/** Parent of an absolute folder path; null at a volume root. */
internal fun parentFolder(path: String): String? {
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isEmpty()) return null
    val cut = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
    if (cut < 0) return null
    val parent = trimmed.substring(0, cut)
    return when {
        parent.isEmpty() -> "/"
        parent.length == 2 && parent[1] == ':' -> parent + "\\"
        else -> parent
    }
}

internal fun diskCwdText(row: ProcessDirectory): String = row.cwd ?: when (row.status) {
    CwdStatus.Denied -> "Unknown — access denied"
    CwdStatus.Unknown -> "Unknown — not reported"
    CwdStatus.Reported -> "Unknown — no directory returned"
}

internal fun processDirectorySummary(report: ProcessDirectories): String {
    val scanned = report.scanned?.let { "$it processes scanned" } ?: "Process count not reported"
    val denied = report.denied?.takeIf { it > 0 }?.let { " · $it access denied" } ?: ""
    val unknown = report.unknown?.takeIf { it > 0 }?.let { " · $it not reported" } ?: ""
    val shown = report.returned?.let { " · $it listed" } ?: ""
    return scanned + denied + unknown + shown
}

internal fun diskIoStatusText(io: DiskIo?, stale: Boolean): String = when {
    stale -> "Disk performance is not live. Showing the last measured sample."
    io == null -> "This server does not report disk performance."
    io.status == DiskIoStatus.WarmingUp -> io.detail ?: "Waiting for a second disk counter reading."
    io.status == DiskIoStatus.Unavailable -> io.detail ?: "Disk performance counters are unavailable."
    io.status == DiskIoStatus.CounterReset -> io.detail ?: "Disk counters reset. Measuring again."
    io.status == DiskIoStatus.Stale -> io.detail ?: "The server's disk sample is delayed."
    io.detail != null -> io.detail
    else -> "Measured between the last two server samples."
}
