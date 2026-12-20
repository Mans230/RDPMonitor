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

/** Whole-host measured transfer since the panel's network sampler started, or null when the panel is older. */
data class NetworkSession(val startedAt: Long, val downloadBytes: Long, val uploadBytes: Long)

/** A per-adapter rate from the server's latest sampler interval. Null rates are unmeasured, never zero. */
data class NetworkAdapter(val name: String, val downloadBps: Double?, val uploadBps: Double?,
                          val reset: Boolean = false, val up: Boolean? = null, val speedMbps: Double? = null)

enum class NetworkStatus {
    Measured, WarmingUp, Unavailable, Stale, SamplingGap, AdaptersChanged, CounterReset, ClockChanged
}

data class NetworkTelemetry(val sampledAt: Long?, val asOf: Long?, val status: NetworkStatus, val points: List<NetworkInterval>,
                            val session: NetworkSession? = null) {
    val current get() = points.lastOrNull()?.takeIf { status == NetworkStatus.Measured && it.endAt == sampledAt }

    fun window(seconds: Int): List<NetworkInterval> {
        val end = asOf ?: return emptyList()
        val start = end - seconds * 1000L
        return points.filter { it.startAt >= start && it.endAt <= end }
    }
}

/** One lightweight /api/network response. [telemetry] is null when the panel has no network section. */
data class NetworkProbeSample(val telemetry: NetworkTelemetry?, val adapters: List<NetworkAdapter>?)

/** The latest 1 Hz sample held by the app, with the phone clock time it arrived. */
data class NetworkLiveSample(val telemetry: NetworkTelemetry?, val adapters: List<NetworkAdapter>?, val receivedAt: Long)

data class ProcessRow(val pid: Int, val name: String, val cpu: Double?, val memoryBytes: Long?)
/**
 * One executable group from /api/stats "apps", where the server combines every process sharing a name.
 * [cpu] is divided by server core count exactly like [ProcessRow.cpu], so both screens read as a share of total capacity.
 * [readBps] and [writeBps] are server-measured rates between samples; they are not cumulative totals.
 */
data class AppGroup(val name: String, val cpu: Double?, val memoryBytes: Long?, val processCount: Int?,
                    val readBps: Double?, val writeBps: Double?, val pids: List<Int>? = null)
/**
 * One mounted volume. [usedBytes] is the server's used value; [freeBytes] is not derived from it,
 * because reserved blocks and filesystem accounting can make the two differ.
 */
data class DiskRow(val name: String, val usedPercent: Double?, val freeBytes: Long?, val totalBytes: Long? = null,
                   val device: String? = null, val mount: String? = null, val fsType: String? = null,
                   val usedBytes: Long? = null)

enum class DiskIoStatus { Measured, WarmingUp, Stale, Unavailable, CounterReset }

/** One device's measured rates from psutil counters. Null fields were not reported by the platform. */
data class DiskDeviceIo(val device: String, val readBps: Double?, val writeBps: Double?,
                        val readIops: Double?, val writeIops: Double?, val latencyMs: Double?)

/**
 * Whole-host disk performance for one sample. [detail] explains a degraded status; it is never
 * used to replace a missing measurement with a value. [latencyMs] is average service time per I/O
 * when psutil exposes read/write times, and queue depth is not exposed by psutil at all.
 */
data class DiskIo(val status: DiskIoStatus, val readBps: Double?, val writeBps: Double?,
                  val readIops: Double?, val writeIops: Double?, val latencyMs: Double?,
                  val devices: List<DiskDeviceIo> = emptyList(), val detail: String? = null) {
    val measured get() = status == DiskIoStatus.Measured
}

/** One server sample of disk rates, [secondsAgo] from the sample that carried it. Gaps are null, never zero. */
data class DiskPoint(val secondsAgo: Int, val readBps: Double?, val writeBps: Double?,
                     val readIops: Double?, val writeIops: Double?)

/** The monitor's disk alert threshold; [source] names a configured value or the monitor default. */
data class DiskPolicy(val thresholdPercent: Double, val source: String)

enum class DiskEntryKind { Directory, File, Other }

/** One immediate child of a scanned folder. [sizeBytes] is null when it could not be measured. */
data class DiskUsageEntry(val path: String, val name: String, val kind: DiskEntryKind, val sizeBytes: Long?,
                          val complete: Boolean, val denied: Int, val linked: Boolean)

/** A bounded folder report. [complete] is false when any size is a lower bound. */
data class DiskUsage(val path: String, val name: String, val readable: Boolean, val totalBytes: Long?,
                     val complete: Boolean, val truncated: Boolean, val depthLimited: Boolean, val denied: Int,
                     val scannedEntries: Int?, val childrenTotal: Int?, val childrenTruncated: Int?,
                     val elapsedMs: Long?, val children: List<DiskUsageEntry>)

enum class CwdStatus { Reported, Denied, Unknown }

/** A process with the working directory psutil reported, or null when it could not be obtained. */
data class ProcessDirectory(val pid: Int, val name: String, val user: String, val cwd: String?,
                            val status: CwdStatus)

enum class DiskScanStatus { Ok, Partial, Unavailable }

/** Bounded process working-directory report; counts describe the scan, not an inference. */
data class ProcessDirectories(val status: DiskScanStatus, val scanned: Int?, val attempted: Int?,
                              val returned: Int?, val denied: Int?, val unknown: Int?, val truncated: Boolean,
                              val items: List<ProcessDirectory>)
data class RemoteSession(val user: String, val name: String, val id: String, val state: String)
data class Incident(val title: String, val detail: String, val age: String, val needsAttention: Boolean = false)
/** A server sample. [apps] is null when the payload omitted application groups; an empty list is a measured empty sample. */
data class Snapshot(val host: String, val cpu: Double?, val ram: Double?, val ramUsed: Long?, val ramTotal: Long?,
                    val downloadBps: Double?, val uploadBps: Double?, val sessions: Int?, val disks: List<DiskRow>,
                    val processes: List<ProcessRow>, val history: List<ResourcePoint>, val capturedAt: Long,
                    val cores: Int? = null, val remoteSessions: List<RemoteSession> = emptyList(),
                    val apps: List<AppGroup>? = null, val processCount: Int? = null,
                    val network: NetworkTelemetry? = null, val liveHistory: List<ResourcePoint> = emptyList(),
                    val stale: Boolean = false, val sampleAgeSeconds: Double? = null,
                    val adapters: List<NetworkAdapter>? = null,
                    val diskIo: DiskIo? = null, val diskHistory: List<DiskPoint> = emptyList(),
                    val diskPolicy: DiskPolicy? = null)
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
    data class Failed(val message: String, val accessDenied: Boolean = false): DataResult<Nothing>
}

/** Instantaneous rates share the same freshness rules on every screen. */
data class TransferRates(val download: Double?, val upload: Double?)
fun Snapshot.currentTransferRates(readingsStale: Boolean = false): TransferRates = when {
    readingsStale || stale -> TransferRates(null, null)
    network == null -> TransferRates(downloadBps, uploadBps) // Compatibility with older servers.
    else -> TransferRates(network.current?.downloadBps, network.current?.uploadBps)
}
