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

/** The server retains three days of one-minute resource samples; windows must not claim more. */
const val HISTORY_RETENTION_SECONDS = 259_200

/** Consecutive one-minute samples further apart than this are separated by an explicit gap, never a zero. */
const val HISTORY_GAP_SECONDS = 90

/**
 * One recorded sample, oldest data expressed as an age relative to the snapshot. The server records CPU, memory,
 * steal, whole-host network and whole-host disk rates in the same row; an omitted field stays null. A point whose
 * every metric is null is the explicit gap marker inserted where the sampler missed minutes.
 */
data class ResourcePoint(val secondsAgo: Int, val cpu: Double?, val ram: Double?,
                         val downloadBps: Double? = null, val uploadBps: Double? = null,
                         val stealPercent: Double? = null, val diskReadBps: Double? = null,
                         val diskWriteBps: Double? = null)

fun ResourcePoint.isGap(): Boolean = cpu == null && ram == null && downloadBps == null && uploadBps == null &&
    stealPercent == null && diskReadBps == null && diskWriteBps == null

/** One /api/history request: decoded points plus the newest server timestamp for incremental refreshes. */
data class ResourceHistoryBatch(val points: List<ResourcePoint>, val latestAt: Double?)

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

/**
 * A bounded server process row. [cpu] is divided by logical cores so every CPU reading is a share of host capacity.
 * [user], [status] and per-process IO are optional: older servers omit them and they must stay null, not zero.
 */
data class ProcessRow(val pid: Int, val name: String, val cpu: Double?, val memoryBytes: Long?,
                      val user: String? = null, val status: String? = null,
                      val readBps: Double? = null, val writeBps: Double? = null)

/** One network adapter from /api/stats "nics" merged with its measured "nic_rate" delta. */
data class NetworkAdapter(val name: String, val downloadBps: Double?, val uploadBps: Double?,
                          val errorsIn: Long?, val errorsOut: Long?, val dropsIn: Long?, val dropsOut: Long?,
                          val isUp: Boolean?, val speedMbps: Long?, val addresses: List<String>,
                          val receivedBytes: Long?, val sentBytes: Long?, val countersReset: Boolean = false) {
    val errorTotal get() = errorsIn?.let { incoming -> errorsOut?.let { outgoing -> incoming + outgoing } }
    val dropTotal get() = dropsIn?.let { incoming -> dropsOut?.let { outgoing -> incoming + outgoing } }
}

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
                    val perCore: List<Double?>? = null, val cpuFrequencyMhz: Double? = null,
                    val cpuFrequencyMaxMhz: Double? = null, val stealPercent: Double? = null,
                    val swapTotalBytes: Long? = null, val swapUsedBytes: Long? = null,
                    val swapPercent: Double? = null, val diskReadBps: Double? = null,
                    val diskWriteBps: Double? = null, val adapters: List<NetworkAdapter>? = null,
                    val rdpIps: List<String>? = null, val networkError: String? = null, val stale: Boolean = false, val sampleAgeSeconds: Double? = null)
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
