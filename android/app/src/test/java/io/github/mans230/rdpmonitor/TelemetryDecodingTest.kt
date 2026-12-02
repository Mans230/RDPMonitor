package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.HISTORY_RETENTION_SECONDS
import io.github.mans230.rdpmonitor.core.model.ResourcePoint
import io.github.mans230.rdpmonitor.core.model.isGap
import io.github.mans230.rdpmonitor.data.SnapshotDecoder
import org.junit.Assert.*
import org.junit.Test

/** Structured /api/stats and /api/history fields: a missing reading is null, a measured idle value is zero. */
class TelemetryDecodingTest {
    @Test fun processorSwapDiskAdapterAndProcessCountFieldsKeepMissingSeparateFromZero() {
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":1000,
            "cpu":{"pct":12.5,"cores":4,"per_core":[0,25.5,null,-1,101],"freq":3200,"freq_max":4200,"steal":0.0},
            "ram":{"pct":50,"used":100,"total":200,"swap_total":0,"swap_used":0,"swap_pct":0},
            "disk_r_bps":0,"disk_w_bps":null,
            "nics":[{"name":"Ethernet","recv":1000,"sent":2000,"errin":0,"errout":3,"dropin":0,"dropout":0,
                     "packets_sent":4,"packets_recv":5,"up":true,"speed":1000,"ips":["10.0.0.12"]}],
            "nic_rate":{"Ethernet":{"up":10.5,"down":20.0,"reset":false}},
            "rdp_ips":["10.0.0.50"],"network_error":"Network counters unavailable: AccessDenied",
            "proc_count":0,"procs":[]}""")
        assertEquals(listOf(0.0, 25.5, null, null, null), snapshot.perCore)
        assertEquals(3_200.0, snapshot.cpuFrequencyMhz!!, 0.0)
        assertEquals(4_200.0, snapshot.cpuFrequencyMaxMhz!!, 0.0)
        assertEquals(0.0, snapshot.stealPercent!!, 0.0)
        assertEquals(0L, snapshot.swapTotalBytes!!)
        assertEquals(0L, snapshot.swapUsedBytes!!)
        assertEquals(0.0, snapshot.swapPercent!!, 0.0)
        assertEquals(0.0, snapshot.diskReadBps!!, 0.0)
        assertNull(snapshot.diskWriteBps)
        assertEquals(0, snapshot.processCount)
        assertEquals(listOf("10.0.0.50"), snapshot.rdpIps)
        assertEquals("Network counters unavailable: AccessDenied", snapshot.networkError)
        val adapter = snapshot.adapters!!.single()
        assertEquals("Ethernet", adapter.name)
        assertEquals(20.0, adapter.downloadBps!!, 0.0)
        assertEquals(10.5, adapter.uploadBps!!, 0.0)
        assertEquals(0L, adapter.errorsIn)
        assertEquals(3L, adapter.errorsOut)
        assertEquals(3L, adapter.errorTotal)
        assertEquals(0L, adapter.dropTotal)
        assertEquals(true, adapter.isUp)
        assertEquals(1_000L, adapter.speedMbps)
        assertEquals(listOf("10.0.0.12"), adapter.addresses)
        assertEquals(1_000L, adapter.receivedBytes)
        assertEquals(2_000L, adapter.sentBytes)
    }

    @Test fun omittedTelemetryStaysUnknownInsteadOfBecomingZero() {
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":1,"cpu":{},"ram":{}}""")
        assertNull(snapshot.perCore)
        assertNull(snapshot.cpuFrequencyMhz)
        assertNull(snapshot.cpuFrequencyMaxMhz)
        assertNull(snapshot.stealPercent)
        assertNull(snapshot.swapTotalBytes)
        assertNull(snapshot.swapUsedBytes)
        assertNull(snapshot.swapPercent)
        assertNull(snapshot.diskReadBps)
        assertNull(snapshot.diskWriteBps)
        assertNull(snapshot.adapters)
        assertNull(snapshot.rdpIps)
        assertNull(snapshot.networkError)
        assertNull(snapshot.processCount)
        assertEquals(1, snapshot.cores)
    }

    @Test fun adapterResetAndStatusUnknownStayExplicitAndTheListIsBounded() {
        val nics = (1..20).joinToString(",") {
            """{"name":"nic$it","up":${it % 2 == 0},"errin":0,"errout":0,"dropin":0,"dropout":0}"""
        }
        val rates = (1..20).joinToString(",") {
            """"nic$it":{"up":${it}.0,"down":${it * 2}.0,"reset":${it == 1}}"""
        }
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":1,"cpu":{},"ram":{},
            "nics":[$nics],"nic_rate":{$rates}}""")
        val adapters = snapshot.adapters!!
        assertEquals(16, adapters.size)
        assertTrue(adapters[0].countersReset)
        assertNull(adapters[0].downloadBps)
        assertNull(adapters[0].uploadBps)
        assertEquals(0L, adapters[0].errorTotal)
        assertEquals(2.0, adapters[1].uploadBps!!, 0.0)
        assertEquals(4.0, adapters[1].downloadBps!!, 0.0)
        assertEquals(true, adapters[1].isUp)
        assertEquals(false, adapters[2].isUp)
        assertEquals(3.0, adapters[2].uploadBps!!, 0.0)

        // A measured rate without an adapter row keeps the link state and error counters unknown.
        val partial = SnapshotDecoder.decode("""{"hostname":"srv","ts":1,"cpu":{},"ram":{},
            "nics":[{"name":"Ethernet","up":null}],
            "nic_rate":{"Ethernet":{"up":1.0,"down":2.0,"reset":false},"Wi-Fi":{"up":null,"down":null,"reset":true}}}""")
        val partialAdapters = partial.adapters ?: error("Adapters were decoded as missing.")
        assertEquals(listOf("Ethernet", "Wi-Fi"), partialAdapters.map { it.name })
        val wifi = partialAdapters.last()
        assertNull(wifi.isUp)
        assertNull(wifi.errorTotal)
        assertNull(wifi.downloadBps)
        assertTrue(wifi.countersReset)
    }

    @Test fun processRowsCarryUserStatusAndIoAndNeverExceedTheClientBound() {
        val rows = (1..250).joinToString(",") {
            """{"pid":$it,"name":"p$it.exe","user":"operator","status":"running","cpu":4.0,"rss":100,"io_rps":2.0,"io_wps":3.0}"""
        }
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":1,"cpu":{"pct":0,"cores":4},
            "ram":{},"procs":[$rows]}""")
        assertEquals(200, snapshot.processes.size)
        val first = snapshot.processes.first()
        assertEquals("operator", first.user)
        assertEquals("running", first.status)
        assertEquals(1.0, first.cpu!!, 0.0)
        assertEquals(2.0, first.readBps!!, 0.0)
        assertEquals(3.0, first.writeBps!!, 0.0)

        val plain = SnapshotDecoder.decode("""{"hostname":"srv","ts":1,"cpu":{"pct":0},"ram":{},
            "procs":[{"pid":9,"name":"svc.exe","cpu":1.0,"rss":5}]}""").processes.single()
        assertNull(plain.user)
        assertNull(plain.status)
        assertNull(plain.readBps)
        assertNull(plain.writeBps)
    }

    @Test fun recordedHistoryCoversThreeDaysAndInsertsGapsInsteadOfZeros() {
        val capturedAt = 1_000_000_000_000L
        val now = capturedAt / 1000.0
        val batch = SnapshotDecoder.history("""{"points":[
            {"t":${now - 100},"c":1,"r":2},
            {"t":${now - 259200},"c":0,"r":null,"up":0,"down":0,"dr":0,"dw":0},
            {"t":${now - 259201},"c":9},
            {"t":${now + 5},"c":9}
        ]}""", capturedAt)
        assertEquals(listOf(259_200, 101, 100), batch.points.map { it.secondsAgo })
        val oldest = batch.points.first()
        assertEquals(0.0, oldest.cpu!!, 0.0)
        assertEquals(0.0, oldest.downloadBps!!, 0.0)
        assertEquals(0.0, oldest.diskWriteBps!!, 0.0)
        assertNull(oldest.ram)
        assertTrue(batch.points[1].isGap())
        assertEquals(now - 100, batch.latestAt!!, 0.0)
    }

    @Test fun mergingIncrementalHistoryRecomputesGapsAndDropsExpiredRows() {
        val merged = mergeHistory(
            listOf(ResourcePoint(10, 1.0, 1.0), ResourcePoint(500, 2.0, 2.0), ResourcePoint(0, 1.0, 1.0)),
            listOf(ResourcePoint(0, 3.0, 3.0), ResourcePoint(HISTORY_RETENTION_SECONDS + 1, 4.0, 4.0)))
        assertEquals(listOf(500, 11, 10, 0), merged.map { it.secondsAgo })
        assertTrue(merged[1].isGap())
        assertEquals(3.0, merged.last().cpu!!, 0.0)

        assertEquals(listOf(259_200),
            shiftHistory(listOf(ResourcePoint(0, 1.0, 1.0)), 0, 259_200_000).map { it.secondsAgo })
        assertTrue(shiftHistory(listOf(ResourcePoint(0, 1.0, 1.0)), 0, 259_201_000).isEmpty())
    }
}
