package io.github.mans230.rdpmonitor.data

import io.github.mans230.rdpmonitor.core.model.*
import kotlin.math.cos
import kotlin.math.sin

/** Deliberate offline fixture. Never mixed with real server observations. */
object DemoData {
    private const val GiB = 1_073_741_824L
    val incidents = listOf(
        Incident("Memory back to normal", "Recovered to 49%. One incident, no repeated notifications.", "8 min ago"),
        Incident("Backup verified", "Local archive completed and passed verification.", "03:00"),
        Incident("New device approval", "A registered device is waiting for the owner in Telegram.", "3 min ago", true)
    )
    val traffic = Traffic(listOf(6, 4, 8, 5, 9, 3, 7, 8, 4, 10, 6, 4, 7, 3).mapIndexed { i, gb ->
        val total = gb * GiB
        TrafficDay("${i + 1}", total * 4 / 5, total - total * 4 / 5)
    }, 500 * GiB)
    fun snapshot(now: Long = System.currentTimeMillis()) = Snapshot(
        host = "Preview Windows server", cpu = 8.5, ram = 49.0, ramUsed = (12 * GiB * .49).toLong(), ramTotal = 12 * GiB,
        downloadBps = 150_000.0, uploadBps = 37_500.0, sessions = 1,
        disks = listOf(DiskRow("C:\\", 34.0, 132 * GiB, 200 * GiB, "C:", "C:\\", "NTFS", 68 * GiB)),
        processes = listOf(ProcessRow(3320, "pythonw.exe", 2.3, 87L * 1_048_576),
            ProcessRow(560, "svchost.exe", 1.1, 123L * 1_048_576), ProcessRow(3180, "explorer.exe", .6, 67L * 1_048_576)),
        history = List(31) { i -> ResourcePoint((30 - i) * 60,
            listOf(5.0, 7.0, 4.0, 12.0, 9.0, 6.0, 15.0, 8.5)[i % 8],
            if (i == 12 || i == 13) null else 46.0 + (i % 6)) }, capturedAt = now,
        liveHistory = List(31) { i -> ResourcePoint((30 - i) * 2,
            listOf(8.5, 14.0, 7.0, 36.0, 23.0, 10.0)[i % 6], 49.0 + (i % 5)) },
        cores = 8, processCount = 3,
        apps = listOf(AppGroup("pythonw.exe", 2.3, 87L * 1_048_576, 1, 1200.0, 340.0),
            AppGroup("svchost.exe", 1.1, 123L * 1_048_576, 1, 0.0, 0.0),
            AppGroup("explorer.exe", .6, 67L * 1_048_576, 1, 0.0, 120.0)),
        remoteSessions = listOf(RemoteSession("demo-user", "rdp-tcp#1", "2", "active")),
        network = telemetry(now),
        adapters = listOf(NetworkAdapter("Ethernet", 120_000.0, 18_000.0, up = true, speedMbps = 1_000.0),
            NetworkAdapter("Wi-Fi", 8_000.0, 1_200.0, up = true, speedMbps = 300.0)),
        diskIo = DiskIo(DiskIoStatus.Measured, 4_200_000.0, 1_800_000.0, 210.0, 95.0, 0.72,
            listOf(DiskDeviceIo("PhysicalDrive0", 4_200_000.0, 1_800_000.0, 210.0, 95.0, 0.72))),
        diskHistory = List(31) { i ->
            DiskPoint((30 - i) * 4, 3_200_000.0 + (i % 5) * 410_000, 1_100_000.0 + (i % 3) * 260_000,
                180.0 + (i % 4) * 12, 70.0 + (i % 3) * 9)
        },
        diskPolicy = DiskPolicy(90.0, "monitor-default")
    )

    private fun telemetry(now: Long): NetworkTelemetry {
        val sampled = now - now % 1_000
        val points = (0 until 60).map { index ->
            val start = sampled - (60 - index) * 1_000L
            val down = (120_000 + 40_000 * sin(index / 3.0)).toLong().coerceAtLeast(0)
            val up = (18_000 + 7_000 * cos(index / 4.0)).toLong().coerceAtLeast(0)
            NetworkInterval(start, start + 1_000, 1.0, down, up)
        }
        return NetworkTelemetry(sampled, sampled, NetworkStatus.Measured, points,
            NetworkSession(sampled - 3_600_000, 1_200_000_000L, 240_000_000L))
    }
}
