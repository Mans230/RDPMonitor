package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.AppGroup
import io.github.mans230.rdpmonitor.core.model.ResourcePoint
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.data.SnapshotDecoder
import io.github.mans230.rdpmonitor.feature.activity.appCpuText
import io.github.mans230.rdpmonitor.feature.activity.diskRate
import io.github.mans230.rdpmonitor.feature.activity.matchingApps
import io.github.mans230.rdpmonitor.feature.activity.processCountText
import io.github.mans230.rdpmonitor.feature.activity.sortedApps
import org.junit.Assert.*
import org.junit.Test

class RunningAppsDataTest {
    private val base = """{"hostname":"srv","ts":100,"cpu":{"pct":12.0},"ram":{"pct":30}"""

    @Test fun appGroupsComeFromTheServerSampleOnTheSameCpuScaleAsProcesses() {
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":100,"cpu":{"pct":12.0,"cores":4},"ram":{"pct":30},
            "procs":[{"pid":10,"name":"chrome.exe","cpu":8.0,"rss":1024}],
            "apps":[{"app":"chrome.exe","cpu":120.0,"ram":314572800,"procs":6,"io_rps":2048.0,"io_wps":1024.0,
                     "io_r_total":999,"io_w_total":888},
                    {"app":"pythonw.exe","cpu":8.0,"ram":1048576,"procs":1,"io_rps":0.0,"io_wps":0.0}],
            "proc_count":7}""")
        val apps = snapshot.apps!!
        assertEquals(2, apps.size)
        val chrome = apps[0]
        assertEquals("chrome.exe", chrome.name)
        assertEquals(30.0, chrome.cpu!!, 1e-9)
        assertEquals(314572800L, chrome.memoryBytes)
        assertEquals(6, chrome.processCount)
        assertEquals(2048.0, chrome.readBps!!, 1e-9)
        assertEquals(1024.0, chrome.writeBps!!, 1e-9)
        assertEquals(7, snapshot.processCount)
        assertEquals(2.0, snapshot.processes.single().cpu!!, 1e-9)
        assertEquals(4, snapshot.cores)
    }

    @Test fun omittedAppsStayUnknownWhileAnEmptyArrayIsAMeasuredEmptySample() {
        val omitted = SnapshotDecoder.decode("$base}")
        assertNull(omitted.apps)
        assertNull(omitted.processCount)
        val empty = SnapshotDecoder.decode("$base,\"apps\":[],\"proc_count\":0}")
        assertNotNull(empty.apps)
        assertTrue(empty.apps!!.isEmpty())
        assertEquals(0, empty.processCount)
    }

    @Test fun unnamedOrInvalidGroupsAreDroppedWithoutInventingValues() {
        val snapshot = SnapshotDecoder.decode("""{"hostname":"srv","ts":100,"cpu":{"pct":1.0},"ram":{"pct":2},
            "apps":["not-an-object",{"app":"   ","cpu":5.0},{"cpu":1.0},
                    {"app":"valid.exe","cpu":-4,"ram":-1,"procs":-2,"io_rps":-5,"io_wps":null}],
            "proc_count":-3}""")
        val row = snapshot.apps!!.single()
        assertEquals("valid.exe", row.name)
        assertEquals(0.0, row.cpu!!, 0.0)
        assertNull(row.memoryBytes)
        assertNull(row.processCount)
        assertNull(row.readBps)
        assertNull(row.writeBps)
        assertNull(snapshot.processCount)
    }

    @Test fun searchIsCaseInsensitiveAndSortingKeepsMissingReadingsLast() {
        val rows = listOf(
            AppGroup("chrome.exe", 2.5, 300L, 4, 10.0, 5.0),
            AppGroup("pythonw.exe", 12.0, 100L, 2, 0.0, 0.0),
            AppGroup("idle.exe", null, null, null, null, null))
        assertEquals(listOf("pythonw.exe", "chrome.exe", "idle.exe"), sortedApps(rows, byMemory = false).map { it.name })
        assertEquals(listOf("chrome.exe", "pythonw.exe", "idle.exe"), sortedApps(rows, byMemory = true).map { it.name })
        assertEquals(listOf("chrome.exe"), matchingApps(rows, " CHROME ").map { it.name })
        assertEquals(rows, matchingApps(rows, "   "))
        assertTrue(matchingApps(rows, "no-such-app").isEmpty())
    }

    @Test fun readingsFormatMeasuredZerosAndMissingValuesDifferently() {
        assertEquals("0 B/s", diskRate(0.0))
        assertEquals("—", diskRate(null))
        assertEquals("—", diskRate(Double.NaN))
        assertEquals("1.5 KiB/s", diskRate(1536.0))
        assertEquals("2.0 MiB/s", diskRate(2097152.0))
        assertEquals("0.0%", appCpuText(0.0))
        assertEquals("0.04%", appCpuText(0.04))
        assertEquals("12.3%", appCpuText(12.34))
        assertEquals("—", appCpuText(null))
        assertEquals("1 process", processCountText(1))
        assertEquals("6 processes", processCountText(6))
        assertEquals("Process count not reported", processCountText(null))
    }

    @Test fun appHistoryPreservesMeasuredZerosAndServerCpuScale() {
        val history = SnapshotDecoder.appHistory("""{"points":[{"t":181,"cpu":8.5,"ram":1234},
            {"t":61,"cpu":0.0,"ram":0},{"t":121,"cpu":-2,"ram":-7},{"t":-1,"cpu":10,"ram":5}]}""")
        assertEquals(listOf(61000L, 121000L, 181000L), history.map { it.capturedAt })
        assertEquals(0.0, history[0].cpu!!, 0.0)
        assertEquals(0L, history[0].memoryBytes)
        assertNull(history[1].cpu)
        assertNull(history[1].memoryBytes)
        assertEquals(8.5, history[2].cpu!!, 0.0)
        assertEquals(1234L, history[2].memoryBytes)
    }

    @Test fun cachedHostHistoryMovesWithTheSampleAndExpiresOldPoints() {
        val readings = listOf(ResourcePoint(86_390, 40.0, 65.0), ResourcePoint(60, null, null), ResourcePoint(0, 30.0, 65.0))
        val moved = shiftHistory(readings, 1_100, 12_050)
        assertEquals(listOf(86_401, 71, 11), moved.map { it.secondsAgo })
        assertNull(moved[1].cpu)
        assertTrue(shiftHistory(readings, 12_050, 1_100).isEmpty())
    }

    @Test fun olderSnapshotConstructorsKeepWorkingWithoutApps() {
        val legacy = Snapshot("host", null, null, null, null, null, null, null, emptyList(), emptyList(), emptyList(), 0L,
            null, emptyList())
        assertNull(legacy.apps)
        assertNull(legacy.processCount)
    }
}
