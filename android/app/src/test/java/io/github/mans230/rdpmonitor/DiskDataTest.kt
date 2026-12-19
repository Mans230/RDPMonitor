package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.data.SnapshotDecoder
import io.github.mans230.rdpmonitor.feature.disk.capacitySummary
import io.github.mans230.rdpmonitor.feature.disk.isInsideVolume
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DiskDataTest {
    private fun json(value: String) = Json.parseToJsonElement(value)

    private fun stats(diskIo: String = "", policy: String = "") = """
        {"hostname":"srv","cpu":{"pct":1.0,"cores":4},"ram":{"pct":2.0,"used":1,"total":2},"ts":1000,
         "disks":[{"dev":"C:\\","mount":"C:\\","fstype":"NTFS","total":1000,"used":250,"free":750,"pct":25.0},
                  {"dev":"D:","mount":"D:","fstype":"exFAT","free":10,"pct":40.0}],
         "live_history":[{"t":990,"c":1.0,"r":2.0,"dr":1000.0,"dw":500.0,"ir":10.0,"iw":5.0},
                         {"t":980,"c":1.0,"r":2.0},
                         {"t":970,"c":1.0,"r":2.0,"dr":3000.0,"dw":1500.0}]$diskIo$policy}
    """

    @Test fun volumesCarryMountFilesystemAndMeasuredSizes() {
        val snapshot = SnapshotDecoder.decode(stats())
        assertEquals(2, snapshot.disks.size)
        val system = snapshot.disks[0]
        assertEquals("C:\\", system.mount)
        assertEquals("C:\\", system.device)
        assertEquals("NTFS", system.fsType)
        assertEquals(250L, system.usedBytes)
        assertEquals(750L, system.freeBytes)
        assertEquals(1000L, system.totalBytes)
        assertEquals(25.0, system.usedPercent!!, 0.0)
        assertNull(snapshot.disks[1].totalBytes)
        assertNull(snapshot.disks[1].usedBytes)
        assertEquals("exFAT", snapshot.disks[1].fsType)
    }

    @Test fun diskIoDecodesMeasuredRatesIopsAndAverageLatency() {
        val snapshot = SnapshotDecoder.decode(stats(
            diskIo = ""","disk_io":{"status":"measured","read_bps":1000.0,"write_bps":500.0,"read_iops":10.0,
                "write_iops":5.0,"latency_ms":0.4,"detail":null,"devices":[{"device":"PhysicalDrive0",
                "read_bps":1000.0,"write_bps":500.0,"read_iops":10.0,"write_iops":5.0,"latency_ms":0.4}]}""",
            policy = ""","disk_policy":{"threshold_pct":93,"source":"configured"}"""))
        val io = snapshot.diskIo!!
        assertEquals(DiskIoStatus.Measured, io.status)
        assertTrue(io.measured)
        assertEquals(1000.0, io.readBps!!, 0.0)
        assertEquals(500.0, io.writeBps!!, 0.0)
        assertEquals(10.0, io.readIops!!, 0.0)
        assertEquals(0.4, io.latencyMs!!, 0.0)
        assertEquals(1, io.devices.size)
        assertEquals("PhysicalDrive0", io.devices[0].device)
        assertEquals(DiskPolicy(93.0, "configured"), snapshot.diskPolicy)
    }

    @Test fun missingOrDegradedDiskIoIsNeverReadAsZero() {
        val snapshot = SnapshotDecoder.decode(stats())
        assertNull(snapshot.diskIo)
        assertNull(snapshot.diskPolicy)
        val degraded = SnapshotDecoder.decode(stats(
            diskIo = ""","disk_io":{"status":"unavailable","read_bps":-5,"write_bps":null,
                "read_iops":null,"write_iops":null,"latency_ms":null,"detail":"Counters unavailable"}"""))
        assertEquals(DiskIoStatus.Unavailable, degraded.diskIo!!.status)
        assertNull(degraded.diskIo!!.readBps)
        assertNull(degraded.diskIo!!.writeBps)
        assertEquals("Counters unavailable", degraded.diskIo!!.detail)
    }

    @Test fun unknownDiskIoStatusDegradesToUnavailableInsteadOfMeasured() {
        val snapshot = SnapshotDecoder.decode(stats(diskIo = ""","disk_io":{"status":"something_new","read_bps":4.0}"""))
        assertEquals(DiskIoStatus.Unavailable, snapshot.diskIo!!.status)
        assertEquals(4.0, snapshot.diskIo!!.readBps!!, 0.0)
    }

    @Test fun diskHistoryRetainsGapsAtTheirActualTime() {
        val snapshot = SnapshotDecoder.decode(stats())
        assertEquals(listOf(30, 20, 10), snapshot.diskHistory.map { it.secondsAgo })
        assertNull(snapshot.diskHistory[1].readBps)
        assertEquals(3000.0, snapshot.diskHistory[0].readBps!!, 0.0)
        assertEquals(1000.0, snapshot.diskHistory[2].readBps!!, 0.0)
        assertEquals(5.0, snapshot.diskHistory[2].writeIops!!, 0.0)
    }

    @Test fun diskUsageDecodesPartialAndDeniedEntriesWithoutInventingSizes() {
        val usage = SnapshotDecoder.diskUsage(json("""
            {"path":"C:\\Users","name":"Users","readable":true,"total_bytes":5000,"complete":false,
             "truncated":true,"depth_limited":true,"denied":2,"scanned_entries":900,"children_total":3,
             "children_truncated":0,
             "children":[{"path":"C:\\Users\\a","name":"a","kind":"dir","size_bytes":4000,
                          "complete":false,"denied":2,"linked":false},
                         {"path":"C:\\Users\\b.txt","name":"b.txt","kind":"file","size_bytes":1000,
                          "complete":true,"denied":0,"linked":false},
                         {"path":"C:\\Users\\link","name":"link","kind":"dir","size_bytes":null,
                          "complete":false,"denied":0,"linked":true}]}
        """))
        assertEquals("C:\\Users", usage.path)
        assertEquals(5000L, usage.totalBytes)
        assertFalse(usage.complete)
        assertTrue(usage.truncated)
        assertTrue(usage.depthLimited)
        assertEquals(2, usage.denied)
        assertEquals(3, usage.children.size)
        assertEquals(DiskEntryKind.Directory, usage.children[0].kind)
        assertFalse(usage.children[0].complete)
        assertEquals(2, usage.children[0].denied)
        assertEquals(DiskEntryKind.File, usage.children[1].kind)
        assertTrue(usage.children[1].complete)
        assertNull(usage.children[2].sizeBytes)
        assertTrue(usage.children[2].linked)
    }

    @Test fun unreadableUsageHasNullTotalAndNoChildren() {
        val usage = SnapshotDecoder.diskUsage(json("""{"path":"C:\\secret","name":"secret","readable":false,
            "denied":1,"total_bytes":null,"children":[]}"""))
        assertFalse(usage.readable)
        assertNull(usage.totalBytes)
        assertTrue(usage.children.isEmpty())
        assertFalse(usage.complete)
    }

    @Test fun usageWithoutCompletenessFlagsIsNotAssumedExact() {
        val usage = SnapshotDecoder.diskUsage(json("""{"path":"C:\\x","children":[
            {"path":"C:\\x\\f","name":"f","kind":"file","size_bytes":7}]}"""))
        assertNull(usage.totalBytes)
        assertFalse(usage.complete)
        assertEquals(7L, usage.children[0].sizeBytes)
        assertFalse(usage.children[0].complete)
    }

    @Test fun processDirectoriesDistinguishReportedDeniedAndUnknown() {
        val report = SnapshotDecoder.diskProcesses(json("""
            {"status":"partial","scanned":10,"attempted":10,"returned":4,"denied":1,"unknown":2,"truncated":false,
             "items":[{"pid":1,"name":"a.exe","user":"u","cwd":"C:\\work","cwd_status":"ok"},
                      {"pid":2,"name":"b.exe","user":"u","cwd":null,"cwd_status":"denied"},
                      {"pid":3,"name":"c.exe","user":"u","cwd":null,"cwd_status":"ok"},
                      {"pid":0,"name":"invalid","cwd":"C:\\never"}]}
        """))
        assertEquals(DiskScanStatus.Partial, report.status)
        assertEquals(3, report.items.size)
        assertEquals(CwdStatus.Reported, report.items[0].status)
        assertEquals("C:\\work", report.items[0].cwd)
        assertEquals(CwdStatus.Denied, report.items[1].status)
        assertNull(report.items[1].cwd)
        assertEquals(CwdStatus.Unknown, report.items[2].status)
        assertNull(report.items[2].cwd)
        assertEquals(10, report.scanned)
    }

    @Test fun capacitySummaryUsesOnlyMeasuredVolumesAndFlagsPartialOnes() {
        val measured = capacitySummary(listOf(
            DiskRow("C:\\", 50.0, 500, 1000, usedBytes = 500),
            DiskRow("D:\\", null, 100, 200, usedBytes = null)))
        assertEquals(1200L, measured.total)
        assertEquals(500L, measured.used)
        assertEquals(50.0, measured.percent!!, 0.0)
        assertEquals(1, measured.partialVolumes)
        assertFalse(measured.complete)
        val unknown = capacitySummary(listOf(DiskRow("E:\\", null, null, null)))
        assertNull(unknown.total)
        assertNull(unknown.percent)
        assertNull(unknown.used)
    }

    @Test fun volumeContainmentHandlesWindowsRootsAndPosixRoot() {
        assertTrue(isInsideVolume("C:\\Users\\maro", "C:\\"))
        assertTrue(isInsideVolume("c:/users/maro", "C:\\"))
        assertTrue(isInsideVolume("C:\\", "C:"))
        assertFalse(isInsideVolume("D:\\Users", "C:\\"))
        assertFalse(isInsideVolume("C:\\Users\\match", "C:\\Use"))
        assertTrue(isInsideVolume("/var/log", "/"))
        assertFalse(isInsideVolume("relative/path", "/"))
    }

    @Test fun legacyThroughputAndShortGapsPreserveOnlyMeasuredValues() {
        val extra = ""","disk_r_bps":4096,"disk_w_bps":8192"""
        val snap = SnapshotDecoder.decode(stats(extra).replace("990,", "998,").replace("980,", "996,").replace("970,", "994,"))
        assertEquals(4096.0, snap.diskIo?.readBps)
        assertEquals(8192.0, snap.diskIo?.writeBps)
        assertNull(snap.diskIo?.readIops)
        assertNull(snap.diskIo?.latencyMs)
        assertEquals(listOf(6, 4, 2), snap.diskHistory.map { it.secondsAgo })
        assertNull(snap.diskHistory[1].readBps)
        assertNull(snap.diskHistory[1].writeIops)
        assertNull(SnapshotDecoder.decode(stats(extra + ""","disk_io":{"status":"warming_up"}""")).diskIo?.readBps)
    }
}
