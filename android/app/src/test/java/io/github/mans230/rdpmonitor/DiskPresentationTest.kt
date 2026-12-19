package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.feature.disk.*
import org.junit.Assert.*
import org.junit.Test

class DiskPresentationTest {
    @Test fun byteUnitsUseReadableBinarySizesAndKeepUnknownSeparate() {
        assertEquals("—", diskBytes(null))
        assertEquals("—", diskBytes(-1))
        assertEquals("0 B", diskBytes(0))
        assertEquals("1023 B", diskBytes(1023))
        assertEquals("1.0 KiB", diskBytes(1024))
        assertEquals("1.5 GiB", diskBytes(1_610_612_736))
        assertEquals("2.0 TiB", diskBytes(2_199_023_255_552))
    }

    @Test fun percentAndRateFormattingNeverTurnsUnknownIntoZero() {
        assertEquals("—", diskPercentText(null))
        assertEquals("0.0%", diskPercentText(0.0))
        assertEquals("12.3%", diskPercentText(12.34))
        assertEquals("—", diskRateText(null))
        assertEquals("0 B/s", diskRateText(0.0))
        assertEquals("2.0 KiB/s", diskRateText(2048.0))
        assertEquals("5.0 MiB/s", diskRateText(5.0 * 1024 * 1024))
        assertEquals("—", diskRateText(Double.NaN))
    }

    @Test fun iopsAndLatencyFormattingKeepsNullAsUnknown() {
        assertEquals("—", diskIopsText(null))
        assertEquals("0.00 IOPS", diskIopsText(0.0))
        assertEquals("5.25 IOPS", diskIopsText(5.25))
        assertEquals("120 IOPS", diskIopsText(120.0))
        assertEquals("—", diskLatencyText(null))
        assertEquals("<0.01 ms", diskLatencyText(0.002))
        assertEquals("0.46 ms", diskLatencyText(0.456))
        assertEquals("12.3 ms", diskLatencyText(12.34))
    }

    @Test fun healthUsesTheConfiguredThresholdAndIsUnknownWithoutOne() {
        assertEquals(DiskHealth.Unknown, diskHealth(null, 90.0))
        assertEquals(DiskHealth.Unknown, diskHealth(50.0, null))
        assertEquals(DiskHealth.Unknown, diskHealth(50.0, 0.0))
        assertEquals(DiskHealth.Healthy, diskHealth(89.9, 90.0))
        assertEquals(DiskHealth.AboveThreshold, diskHealth(90.0, 90.0))
        assertEquals(DiskHealth.AboveThreshold, diskHealth(99.5, 90.0))
    }

    @Test fun healthTextNamesTheThresholdAndNeverCallsUnknownHealthy() {
        assertEquals("Healthy · below 90% threshold", diskHealthText(DiskHealth.Healthy, 90.0))
        assertEquals("Above the 93% threshold", diskHealthText(DiskHealth.AboveThreshold, 93.0))
        assertEquals("Threshold state unavailable", diskHealthText(DiskHealth.Unknown, null))
    }

    @Test fun capacityTextKeepsUsedAndFreeIndependent() {
        assertEquals("10.0 KiB free of 20.0 KiB", diskFreeText(10_240, 20_480))
        assertEquals("10.0 KiB free · total not reported", diskFreeText(10_240, null))
        assertEquals("Total 20.0 KiB · free not reported", diskFreeText(null, 20_480))
        assertEquals("Capacity not reported", diskFreeText(null, null))
        assertEquals("10.0 KiB used of 20.0 KiB", diskUsedText(10_240, 20_480))
        assertEquals("10.0 KiB used", diskUsedText(10_240, null))
        assertEquals("Used space not reported", diskUsedText(null, 20_480))
    }

    @Test fun partialFolderSizesAreShownAsLowerBounds() {
        assertEquals("Not measured", diskUsageSizeLabel(null, false))
        assertEquals("1000 B", diskUsageSizeLabel(1000, true))
        assertEquals("≥ 1000 B", diskUsageSizeLabel(1000, false))
        assertEquals(0.25, diskShare(25, 100)!!, 0.0)
        assertEquals(0.0, diskShare(0, 100)!!, 0.0)
        assertNull(diskShare(null, 100))
        assertNull(diskShare(150, 100))
        assertNull(diskShare(10, 0))
    }

    @Test fun parentFolderStopsAtVolumeRootsAndPosixRoot() {
        assertEquals("C:\\", parentFolder("C:\\Users"))
        assertEquals("C:\\Users", parentFolder("C:\\Users\\maro"))
        assertNull(parentFolder("C:\\"))
        assertNull(parentFolder("C:"))
        assertEquals("/var", parentFolder("/var/log"))
        assertNull(parentFolder("/"))
        assertNull(parentFolder("relative"))
    }

    @Test fun workingDirectoryTextNamesTheReasonItIsUnknown() {
        assertEquals("C:\\work", diskCwdText(ProcessDirectory(1, "a.exe", "u", "C:\\work", CwdStatus.Reported)))
        assertEquals("Unknown — access denied",
            diskCwdText(ProcessDirectory(2, "b.exe", "u", null, CwdStatus.Denied)))
        assertEquals("Unknown — not reported",
            diskCwdText(ProcessDirectory(3, "c.exe", "u", null, CwdStatus.Unknown)))
        val report = ProcessDirectories(DiskScanStatus.Partial, 10, 10, 3, 2, 1, true,
            listOf(ProcessDirectory(1, "a.exe", "u", "C:\\work", CwdStatus.Reported)))
        assertEquals("10 processes scanned · 2 access denied · 1 not reported · 3 listed",
            processDirectorySummary(report))
    }

    @Test fun degradedDiskPerformanceTextIsExplicitAboutTheMissingSource() {
        assertTrue(diskIoStatusText(null, false).contains("does not report"))
        assertTrue(diskIoStatusText(null, true).contains("not live"))
        val warming = DiskIo(DiskIoStatus.WarmingUp, null, null, null, null, null, detail = "Waiting for a second reading.")
        assertEquals("Waiting for a second reading.", diskIoStatusText(warming, false))
        val unavailable = DiskIo(DiskIoStatus.Unavailable, null, null, null, null, null, detail = "Counters unavailable.")
        assertEquals("Counters unavailable.", diskIoStatusText(unavailable, false))
    }
}
