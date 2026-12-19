package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.NetworkAdapter
import io.github.mans230.rdpmonitor.core.model.NetworkInterval
import io.github.mans230.rdpmonitor.core.model.NetworkSession
import io.github.mans230.rdpmonitor.core.model.NetworkStatus
import io.github.mans230.rdpmonitor.core.model.NetworkTelemetry
import io.github.mans230.rdpmonitor.data.SnapshotDecoder
import io.github.mans230.rdpmonitor.feature.bandwidth.MaxLiveSampleAgeSeconds
import io.github.mans230.rdpmonitor.feature.bandwidth.transferAgeLabel
import io.github.mans230.rdpmonitor.feature.bandwidth.transferAgeSeconds
import io.github.mans230.rdpmonitor.feature.bandwidth.transferBytes
import io.github.mans230.rdpmonitor.feature.bandwidth.transferRate
import io.github.mans230.rdpmonitor.feature.bandwidth.mergeNetworkPoints
import io.github.mans230.rdpmonitor.feature.bandwidth.transferStats
import io.github.mans230.rdpmonitor.feature.bandwidth.transferStatus
import org.junit.Assert.*
import org.junit.Test

class NetworkTransferTest {
    @Test fun binaryUnitsStayExactAndUseTheirOwnScale() {
        assertEquals("0 B", transferBytes(0))
        assertEquals("1023 B", transferBytes(1_023))
        assertEquals("1.0 KiB", transferBytes(1_024))
        assertEquals("1.5 KiB", transferBytes(1_536))
        assertEquals("5.0 MiB", transferBytes(5L * 1_048_576))
        assertEquals("2.0 GiB", transferBytes(2L * 1_073_741_824))
        assertEquals("—", transferBytes(null))
        assertEquals("—", transferBytes(-1))
    }

    @Test fun ratesAreBytesPerSecondAndNeverTreatUnknownAsZero() {
        assertEquals("0 B/s", transferRate(0.0))
        assertEquals("<0.1 B/s", transferRate(0.05))
        assertEquals("512 B/s", transferRate(512.0))
        assertEquals("1.0 KiB/s", transferRate(1_024.0))
        assertEquals("1.5 MiB/s", transferRate(1.5 * 1_048_576))
        assertEquals("—", transferRate(null))
        assertEquals("—", transferRate(-1.0))
        assertEquals("—", transferRate(Double.NaN))
    }

    @Test fun windowPeakAndAverageUseMeasuredSecondsOnly() {
        val telemetry = NetworkTelemetry(3_000, 3_000, NetworkStatus.Measured, listOf(
            NetworkInterval(0, 1_000, 1.0, 100, 50),
            NetworkInterval(1_000, 2_000, 1.0, 300, 25),
            NetworkInterval(2_000, 3_000, 2.0, 200, 100),
        ))
        val stats = telemetry.window(3).transferStats()
        assertEquals(4.0, stats.measuredSeconds, 0.0)
        assertEquals(600L, stats.downloadBytes)
        assertEquals(175L, stats.uploadBytes)
        assertEquals(300.0, stats.peakDownloadBps!!, 0.0)
        assertEquals(50.0, stats.peakUploadBps!!, 0.0)
        assertEquals(150.0, stats.averageDownloadBps!!, 0.0)
        assertEquals(43.75, stats.averageUploadBps!!, 0.0)
    }

    @Test fun incrementalProbePointsMergeWithoutDuplicatesOrStaleEntries() {
        val kept = NetworkInterval(1_000, 2_000, 1.0, 10, 5)
        val replaced = NetworkInterval(2_000, 3_000, 1.0, 20, 10)
        val newer = NetworkInterval(2_000, 3_000, 1.0, 30, 15)
        val tooOld = NetworkInterval(-400_000, -399_000, 1.0, 1, 1)
        val merged = mergeNetworkPoints(listOf(kept, replaced, tooOld), listOf(newer), asOf = 3_000)
        assertEquals(listOf(2_000L, 3_000L), merged.map { it.endAt })
        assertEquals(30L, merged.last().downloadBytes)
    }

    @Test fun emptyWindowHasNoInventedRates() {
        val stats = NetworkTelemetry(null, null, NetworkStatus.WarmingUp, emptyList()).window(60).transferStats()
        assertEquals(0.0, stats.measuredSeconds, 0.0)
        assertNull(stats.peakDownloadBps)
        assertNull(stats.averageDownloadBps)
    }

    @Test fun staleSampleIsNeverCurrentAndItsAgeKeepsGrowing() {
        val telemetry = NetworkTelemetry(1_000_000, 1_030_000, NetworkStatus.Stale, listOf(
            NetworkInterval(999_000, 1_000_000, 1.0, 5, 5),
        ))
        assertNull(telemetry.current)
        assertEquals(30L, transferAgeSeconds(telemetry, null, 10_000, 10_000))
        assertEquals(35L, transferAgeSeconds(telemetry, null, 10_000, 15_000))
        assertTrue(transferAgeLabel(35).contains("35"))
        assertTrue(transferStatus(telemetry, true, false, true, false, 35)!!.contains("delayed"))
    }

    @Test fun aMeasuredRateOlderThanTheLiveWindowIsWithheld() {
        val telemetry = NetworkTelemetry(1_000_000, 1_000_000, NetworkStatus.Measured, listOf(
            NetworkInterval(999_000, 1_000_000, 1.0, 50, 20),
        ))
        assertNotNull(telemetry.current)
        assertEquals(MaxLiveSampleAgeSeconds + 1L, transferAgeSeconds(telemetry, null, 1_000, 7_000)!!)
        val status = transferStatus(telemetry, true, false, true, false, MaxLiveSampleAgeSeconds + 1)
        assertNotNull(status)
        assertTrue(status!!.contains("withheld"))
    }

    @Test fun pausedServerIsNotDescribedAsAReconnectingConnection() {
        val telemetry = NetworkTelemetry(1_000_000, 1_040_000, NetworkStatus.Stale, emptyList())
        val status = transferStatus(telemetry, true, readingsStale = true, connected = true,
            paused = true, sampleAgeSeconds = 40)
        assertNotNull(status)
        assertTrue(status!!.startsWith("Server paused"))
        assertFalse(status.contains("reconnecting"))
        assertEquals("Server paused — no new sample reported. Live rates are not shown.",
            transferStatus(telemetry, true, readingsStale = true, connected = true,
                paused = true, sampleAgeSeconds = 0))
    }

    @Test fun decoderKeepsSessionTotalsAndPerAdapterLinkState() {
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":1100,"cpu":{},"ram":{},
            "network":{"status":"measured","sampled_at":1100,"as_of":1100,
              "session":{"start":1000,"down_bytes":1234,"up_bytes":567},
              "adapters":[{"name":"eth0","up":10.5,"down":20.0,"reset":false,"link_up":true,"speed":1000}],
              "points":[{"start":1099,"t":1100,"seconds":1,"down_bytes":20,"up_bytes":10}]}}""")
        assertEquals(NetworkSession(1_000_000L, 1_234, 567), snapshot.network!!.session)
        val adapter = snapshot.adapters!!.single()
        assertEquals("eth0", adapter.name)
        assertEquals(20.0, adapter.downloadBps!!, 0.0)
        assertEquals(10.5, adapter.uploadBps!!, 0.0)
        assertEquals(true, adapter.up)
        assertEquals(1000.0, adapter.speedMbps!!, 0.0)
    }

    @Test fun incrementalProbeWithNoNewPointsKeepsItsMeasuredStatus() {
        val probe = SnapshotDecoder.networkProbe("""{"ts":1100,"network":{"status":"measured","sampled_at":1100,
            "as_of":1100,"points":[]}}""")
        val telemetry = probe.telemetry!!
        assertEquals(NetworkStatus.Measured, telemetry.status)
        assertNull(telemetry.current)
    }

    @Test fun probeDecoderUsesOnlyTheNetworkPayload() {
        val probe = SnapshotDecoder.networkProbe("""{"ts":1100,"network":{"status":"measured","sampled_at":1100,
            "as_of":1100,"points":[{"start":1099,"t":1100,"seconds":1,"down_bytes":20,"up_bytes":10}],
            "adapters":[{"name":"eth0","up":10,"down":20,"reset":false}]}}""")
        assertEquals(20.0, probe.telemetry!!.current!!.downloadBps, 0.0)
        assertEquals(listOf(NetworkAdapter("eth0", 20.0, 10.0)), probe.adapters)
    }
}
