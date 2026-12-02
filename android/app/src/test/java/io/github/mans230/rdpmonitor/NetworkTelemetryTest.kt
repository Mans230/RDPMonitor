package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.NetworkStatus
import io.github.mans230.rdpmonitor.data.SnapshotDecoder
import org.junit.Assert.*
import org.junit.Test

class NetworkTelemetryTest {
    @Test fun samplerFreshnessAndLiveTelemetrySurviveInTheSameSnapshot() {
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":1100,"cpu":{},"ram":{},
            "stale":true,"sample_age":25,"proc_count":3,"apps":[],
            "live_history":[{"t":1100,"c":20,"r":50}],
            "network":{"status":"stale","sampled_at":1100,"as_of":1125,"points":[]}}""")
        assertTrue(snapshot.stale)
        assertEquals(25.0, snapshot.sampleAgeSeconds!!, 0.0)
        assertEquals(3, snapshot.processCount)
        assertEquals(emptyList<Any>(), snapshot.apps)
        assertEquals(20.0, snapshot.liveHistory.single().cpu!!, 0.0)
        assertEquals(NetworkStatus.Stale, snapshot.network!!.status)
    }

    @Test fun liveResourcesKeepRecordedSamplesAndBreakAcrossMissingIntervals() {
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":1100,"cpu":{},"ram":{},"live_history":[
            {"t":1070,"c":10,"r":40},{"t":1098,"c":20,"r":50},{"t":1100,"c":101,"r":55},
            {"t":1101,"c":30,"r":60},{"t":700,"c":5,"r":25}
        ]}""")
        assertEquals(listOf(30, 3, 2, 0), snapshot.liveHistory.map { it.secondsAgo })
        assertNull(snapshot.liveHistory[1].cpu)
        assertNull(snapshot.liveHistory.last().cpu)
        assertEquals(55.0, snapshot.liveHistory.last().ram!!, 0.0)
    }

    private val base = """{"hostname":"srv","ts":1100,"cpu":{},"ram":{},"down_bps":123,"up_bps":456"""

    @Test fun legacySnapshotKeepsItsRatesAndReportsNoHistorySupport() {
        val snapshot = SnapshotDecoder.decode("$base}")
        assertNull(snapshot.network)
        assertEquals(123.0, snapshot.downloadBps!!, 0.0)
        assertEquals(456.0, snapshot.uploadBps!!, 0.0)
    }

    @Test fun ratesUseMeasuredDurationAndShorterWindowsExcludePartialIntervals() {
        val snapshot = SnapshotDecoder.decode("""$base,"network":{"status":"measured","sampled_at":1100.125,"as_of":1100.125,"points":[
            {"start":1069,"t":1071,"seconds":2,"down_bytes":9000,"up_bytes":8000},
            {"start":1095,"t":1097,"seconds":2,"down_bytes":40,"up_bytes":0},
            {"start":1097.625,"t":1100.125,"seconds":2,"down_bytes":100,"up_bytes":150}
        ]}}""")
        val telemetry = snapshot.network!!
        assertEquals(NetworkStatus.Measured, telemetry.status)
        assertEquals(1_100_125L, telemetry.current!!.endAt)
        assertEquals(50.0, telemetry.current!!.downloadBps, 0.0)
        assertEquals(75.0, telemetry.current!!.uploadBps, 0.0)
        val visible = telemetry.window(30)
        assertEquals(listOf(1_095_000L, 1_097_625L), visible.map { it.startAt })
        assertEquals(4.0, visible.sumOf { it.seconds }, 0.0)
        assertEquals(140L, visible.sumOf { it.downloadBytes })
        assertEquals(150L, visible.sumOf { it.uploadBytes })
    }

    @Test fun staleRatesStayUnknownWhileRealIdleIntervalsRemainInHistory() {
        val telemetry = SnapshotDecoder.decode("""$base,"network":{"status":"stale","sampled_at":1090,"as_of":1100,"points":[
            {"start":1088,"t":1090,"seconds":2,"down_bytes":0,"up_bytes":0},
            {"start":1089,"t":1090,"seconds":1,"down_bytes":5,"up_bytes":5},
            {"start":1092,"t":1094,"seconds":2,"down_bytes":-1,"up_bytes":5}
        ]}}""").network!!
        assertEquals(NetworkStatus.Stale, telemetry.status)
        assertNull(telemetry.current)
        assertEquals(0.0, telemetry.points.single().uploadBps, 0.0)
    }

    @Test fun malformedTelemetryDoesNotInvalidateAnOtherwiseUsableSnapshot() {
        val telemetry = SnapshotDecoder.decode("""$base,"network":{"status":"measured","points":{}}}""").network!!
        assertEquals(NetworkStatus.Unavailable, telemetry.status)
        assertNull(telemetry.current)
        assertTrue(telemetry.points.isEmpty())
    }
}
