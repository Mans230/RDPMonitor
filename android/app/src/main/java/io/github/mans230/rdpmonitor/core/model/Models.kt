package io.github.mans230.rdpmonitor.core.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class ServerProfile(val id: String = UUID.randomUUID().toString(), val name: String, val origin: String)

@Serializable
data class AppSession(val profileId: String, val origin: String, val cookie: String, val csrf: String,
                      val actor: String, val expiresAt: Long, val idleSeconds: Int = 1800,
                      val scope: String = "monitoring:read")

data class AppHistoryPoint(val capturedAt: Long, val cpu: Double?, val memoryBytes: Long?)
data class ResourcePoint(val secondsAgo: Int, val cpu: Double?, val ram: Double?)
data class NetworkInterval(val startAt: Long, val endAt: Long, val seconds: Double,
                           val downloadBytes: Long, val uploadBytes: Long) {
    val downloadBps get() = downloadBytes / seconds
    val uploadBps get() = uploadBytes / seconds
}

enum class NetworkStatus {
    Measured, WarmingUp, Unavailable, Stale, SamplingGap, AdaptersChanged, CounterReset, ClockChanged
}

data class NetworkTelemetry(val sampledAt: Long?, val asOf: Long?, val status: NetworkStatus, val points: List<NetworkInterval>) {
    val current get() = points.lastOrNull()?.takeIf { status == NetworkStatus.Measured && it.endAt == sampledAt }

    fun window(seconds: Int): List<NetworkInterval> {
        val end = asOf ?: return emptyList()
        val start = end - seconds * 1000L
        return points.filter { it.startAt >= start && it.endAt <= end }
    }
}

data class ProcessRow(val pid: Int, val name: String, val cpu: Double?, val memoryBytes: Long?)
/**
 * One executable group from /api/stats "apps", where the server combines every process sharing a name.
 * [cpu] is divided by server core count exactly like [ProcessRow.cpu], so both screens read as a share of total capacity.
 * [readBps] and [writeBps] are server-measured rates between samples; they are not cumulative totals.
 */
data class AppGroup(val name: String, val cpu: Double?, val memoryBytes: Long?, val processCount: Int?,
                    val readBps: Double?, val writeBps: Double?)
data class DiskRow(val name: String, val usedPercent: Double?, val freeBytes: Long?, val totalBytes: Long? = null)
data class RemoteSession(val user: String, val name: String, val id: String, val state: String)
data class Incident(val title: String, val detail: String, val age: String, val needsAttention: Boolean = false)
/** A server sample. [apps] is null when the payload omitted application groups; an empty list is a measured empty sample. */
data class Snapshot(val host: String, val cpu: Double?, val ram: Double?, val ramUsed: Long?, val ramTotal: Long?,
                    val downloadBps: Double?, val uploadBps: Double?, val sessions: Int?, val disks: List<DiskRow>,
                    val processes: List<ProcessRow>, val history: List<ResourcePoint>, val capturedAt: Long,
                    val cores: Int? = null, val remoteSessions: List<RemoteSession> = emptyList(),
                    val apps: List<AppGroup>? = null, val processCount: Int? = null,
                    val network: NetworkTelemetry? = null, val liveHistory: List<ResourcePoint> = emptyList(),
                    val stale: Boolean = false, val sampleAgeSeconds: Double? = null)
data class TrafficDay(val label: String, val downloadBytes: Long, val uploadBytes: Long) {
    val totalBytes get() = downloadBytes + uploadBytes
}
data class Traffic(val days: List<TrafficDay>, val quotaBytes: Long?, val cycleStart: String? = null,
                   val cycleEnd: String? = null, val scope: String? = null) {
    private val billingDays get() = days.filter { (cycleStart == null || it.label >= cycleStart) && (cycleEnd == null || it.label < cycleEnd) }
    val downloadBytes get() = billingDays.sumOf { it.downloadBytes }
    val uploadBytes get() = billingDays.sumOf { it.uploadBytes }
    val totalBytes get() = downloadBytes + uploadBytes
    val quotaFraction get() = quotaBytes?.takeIf { it > 0 }?.let { totalBytes.toDouble() / it }
}

sealed interface DataResult<out T> {
    data class Ready<T>(val value: T): DataResult<T>
    data object SignInRequired: DataResult<Nothing>
    data object PairingUnavailable: DataResult<Nothing>
    data class Failed(val message: String): DataResult<Nothing>
}

/** Instantaneous rates share the same freshness rules on every screen. */
data class TransferRates(val download: Double?, val upload: Double?)
fun Snapshot.currentTransferRates(readingsStale: Boolean = false): TransferRates = when {
    readingsStale || stale -> TransferRates(null, null)
    network == null -> TransferRates(downloadBps, uploadBps) // Compatibility with older servers.
    else -> TransferRates(network.current?.downloadBps, network.current?.uploadBps)
}
