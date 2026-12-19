package io.github.mans230.rdpmonitor.feature.bandwidth

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.mans230.rdpmonitor.core.model.NetworkInterval
import io.github.mans230.rdpmonitor.core.model.NetworkStatus
import io.github.mans230.rdpmonitor.core.model.NetworkTelemetry
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val TransferUnitsNote = "Binary units: 1 KiB = 1,024 B. Rates are bytes per second."

/** One visible chart window. Averages divide by measured interval seconds, never by wall-clock coverage. */
internal data class TransferWindowStats(
    val measuredSeconds: Double,
    val downloadBytes: Long,
    val uploadBytes: Long,
    val peakDownloadBps: Double?,
    val peakUploadBps: Double?,
    val averageDownloadBps: Double?,
    val averageUploadBps: Double?,
)

internal fun List<NetworkInterval>.transferStats(): TransferWindowStats {
    val measured = sumOf { it.seconds }
    val download = sumOf { it.downloadBytes }
    val upload = sumOf { it.uploadBytes }
    return TransferWindowStats(
        measuredSeconds = measured,
        downloadBytes = download,
        uploadBytes = upload,
        peakDownloadBps = maxOfOrNull { it.downloadBps },
        peakUploadBps = maxOfOrNull { it.uploadBps },
        averageDownloadBps = measured.takeIf { it > 0 }?.let { download / it },
        averageUploadBps = measured.takeIf { it > 0 }?.let { upload / it },
    )
}

internal fun NetworkTelemetry.transferStats(seconds: Int): TransferWindowStats = window(seconds).transferStats()

/** Merge incremental probe points with the points already displayed. The newest sample wins for a shared end time. */
internal fun mergeNetworkPoints(previous: List<NetworkInterval>, incoming: List<NetworkInterval>,
                                asOf: Long?): List<NetworkInterval> {
    val cutoff = asOf?.minus(300_000L)
    if (incoming.size == 1 && previous.size <= 300) {
        val next = incoming.first()
        var end = Long.MIN_VALUE
        var first = 0
        for (row in previous) {
            if (row.startAt < end || row.endAt <= row.startAt) { end = Long.MAX_VALUE; break }
            end = row.endAt
            if (cutoff != null && end <= cutoff) first++
        }
        if (next.startAt >= end && next.endAt > next.startAt &&
            (asOf == null || next.endAt <= asOf && next.endAt > requireNotNull(cutoff))) {
            val start = maxOf(first, previous.size - 299)
            return ArrayList<NetworkInterval>(previous.size - start + 1).apply {
                addAll(previous.subList(start, previous.size))
                add(next)
            }
        }
    }
    // Merge ordered probe windows, preferring a corrected value from the new
    // window. Fall through to the stable sort for irregular or duplicate rows.
    if (previous.size <= 300 && incoming.size <= 300) {
        val result = ArrayList<NetworkInterval>(previous.size + incoming.size)
        var i = 0
        var j = 0
        var lastEnd = Long.MIN_VALUE
        while (i < previous.size || j < incoming.size) {
            val old = previous.getOrNull(i)
            val new = incoming.getOrNull(j)
            val point = if (new == null || old != null && old.endAt < new.endAt) previous[i++] else {
                if (old?.endAt == new.endAt) i++
                incoming[j++]
            }
            if (point.startAt < lastEnd || point.endAt <= point.startAt) break
            lastEnd = point.endAt
            if ((cutoff == null || lastEnd > cutoff) && (asOf == null || lastEnd <= asOf)) result.add(point)
            if (i == previous.size && j == incoming.size)
                return if (result.size <= 300) result else result.takeLast(300)
        }
    }
    return (incoming + previous).distinctBy { it.endAt }.sortedBy { it.startAt }
        .filter { (cutoff == null || it.endAt > cutoff) && (asOf == null || it.endAt <= asOf) }
        .takeLast(300)
}

internal fun transferBytes(value: Long?): String {
    if (value == null || value < 0) return "—"
    if (value == 0L) return "0 B"
    if (value < 1_024L) return "$value B"
    val amount = value.toDouble()
    val unit = when {
        amount < 1_048_576.0 -> 1_024.0 to "KiB"
        amount < 1_073_741_824.0 -> 1_048_576.0 to "MiB"
        amount < 1_099_511_627_776.0 -> 1_073_741_824.0 to "GiB"
        else -> 1_099_511_627_776.0 to "TiB"
    }
    return String.format(Locale.US, "%.1f %s", amount / unit.first, unit.second)
}

internal fun transferRate(value: Double?): String {
    if (value == null || !value.isFinite() || value < 0) return "—"
    if (value == 0.0) return "0 B/s"
    if (value < 0.1) return "<0.1 B/s"
    if (value < 1_024.0) return String.format(Locale.US, "%.0f B/s", value)
    val unit = when {
        value < 1_048_576.0 -> 1_024.0 to "KiB"
        value < 1_073_741_824.0 -> 1_048_576.0 to "MiB"
        value < 1_099_511_627_776.0 -> 1_073_741_824.0 to "GiB"
        else -> 1_099_511_627_776.0 to "TiB"
    }
    return String.format(Locale.US, "%.1f %s/s", value / unit.first, unit.second)
}

private val transferClock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

internal fun transferClock(epochMillis: Long?): String =
    epochMillis?.takeIf { it > 0 }?.let { transferClock.format(Instant.ofEpochMilli(it)) } ?: "Unavailable"

/**
 * Age of the server sample. [NetworkTelemetry.asOf] already carries the server's own delay, so a stale sampler keeps
 * aging even while polling continues. [receivedAtMillis] adds time elapsed since this app received the payload.
 */
internal fun transferAgeSeconds(
    telemetry: NetworkTelemetry?,
    sampleAgeSeconds: Double?,
    receivedAtMillis: Long,
    nowMillis: Long,
): Long? {
    val base = if (telemetry?.sampledAt != null) {
        ((telemetry.asOf ?: telemetry.sampledAt) - telemetry.sampledAt).coerceAtLeast(0L) / 1_000.0
    } else {
        sampleAgeSeconds?.takeIf { it >= 0 } ?: return null
    }
    val sinceReceived = if (receivedAtMillis > 0 && nowMillis > receivedAtMillis)
        (nowMillis - receivedAtMillis) / 1_000.0 else 0.0
    return (base + sinceReceived).coerceAtLeast(0.0).toLong()
}

internal fun transferAgeLabel(seconds: Long?): String = when {
    seconds == null -> "Last updated time unavailable"
    seconds <= 1L -> "Last updated just now"
    seconds < 60L -> "Last updated $seconds s ago"
    seconds < 3_600L -> "Last updated ${seconds / 60} min ago"
    seconds < 86_400L -> "Last updated ${seconds / 3_600} hr ago"
    else -> "Last updated ${seconds / 86_400} d ago"
}

internal fun transferLinkSpeed(speedMbps: Double?): String? = speedMbps?.takeIf { it > 0 }?.let {
    if (it >= 1_000) String.format(Locale.US, "%.1f Gbps", it / 1_000) else String.format(Locale.US, "%.0f Mbps", it)
}

/**
 * Why live rates are withheld. A measured current interval returns null so the caller can describe that interval.
 * History remains visible in every state; this text never presents it as the current rate.
 */
internal fun transferStatus(
    telemetry: NetworkTelemetry?,
    hasSnapshot: Boolean,
    readingsStale: Boolean,
    connected: Boolean,
    paused: Boolean,
    sampleAgeSeconds: Long?,
    legacyRateAvailable: Boolean = false,
): String? {
    val live = telemetry?.current
    return when {
        !connected -> "Session ended. Live rates are paused; the history below is the last measured data."
        paused -> sampleAgeSeconds?.takeIf { it > 1 }?.let {
            "Server paused — no new sample for $it s. Live rates are not shown."
        } ?: "Server paused — no new sample reported. Live rates are not shown."
        readingsStale -> "Connection interrupted — reconnecting. Live rates are paused; the history below is the last measured data."
        !hasSnapshot -> "Waiting for the first server sample."
        telemetry == null && legacyRateAvailable ->
            "This server reports only the current sample; trend and session totals are unavailable."
        telemetry == null -> "This server does not report live transfer history."
        live != null && (sampleAgeSeconds == null || sampleAgeSeconds <= MaxLiveSampleAgeSeconds) -> null
        live != null -> "No new network sample for ${sampleAgeSeconds ?: 0} s. Live rate withheld."
        else -> when (telemetry.status) {
            NetworkStatus.WarmingUp -> "Waiting for two consecutive counter readings."
            NetworkStatus.Stale -> "The server's network samples are delayed. Live rates are not shown."
            NetworkStatus.SamplingGap -> "Waiting for a new interval after a sampling gap."
            NetworkStatus.AdaptersChanged -> "Network adapters changed. Measuring again."
            NetworkStatus.CounterReset -> "Network counters reset. Measuring again."
            NetworkStatus.ClockChanged -> "The server clock changed. Measuring again."
            NetworkStatus.Unavailable -> "Network counters are unavailable on this server."
            NetworkStatus.Measured -> "Waiting for the next measured interval."
        }
    }
}

/** A one-second clock only while a server snapshot is visible, so "last updated" cannot freeze while disconnected. */
@Composable
internal fun rememberNetworkNow(active: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    return now
}
