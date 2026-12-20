package io.github.mans230.rdpmonitor.data

import io.github.mans230.rdpmonitor.core.model.*
import kotlinx.serialization.json.*
import kotlin.math.abs

object SnapshotDecoder {
    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.doubleOrNull?.takeIf(Double::isFinite)
    private fun JsonObject.objectAt(key: String) = get(key) as? JsonObject ?: JsonObject(emptyMap())
    private fun JsonObject.arrayAt(key: String) = get(key) as? JsonArray ?: JsonArray(emptyList())
    private fun JsonObject.count(key: String) = number(key)?.takeIf { it >= 0 && it <= Int.MAX_VALUE.toDouble() }?.toInt()
    private fun JsonObject.bytes(key: String) = number(key)?.takeIf { it >= 0 && it <= Long.MAX_VALUE.toDouble() }?.toLong()
    private fun JsonObject.rate(key: String) = number(key)?.takeIf { it >= 0 }
    private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /**
     * /api/stats "apps" is optional. A missing field stays null (the server did not report groups), while an empty
     * array is a reported empty sample. Group CPU arrives as a summed per-process reading, so it is normalized by
     * core count to match [ProcessRow.cpu] instead of mixing two CPU scales in one app.
     */
    private fun appGroups(root: JsonObject, cores: Double): List<AppGroup>? = (root["apps"] as? JsonArray)?.mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        val name = (row["app"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        AppGroup(name, row.number("cpu")?.coerceAtLeast(0.0)?.div(cores), row.bytes("ram"), row.count("procs"),
            row.rate("io_rps"), row.rate("io_wps"), row["pids"]?.let { raw ->
                (raw as? JsonArray)?.takeIf { it.size <= 50 }?.map {
                    (it as? JsonPrimitive)?.takeUnless { id -> id.isString }?.intOrNull ?: -1
                }.orEmpty()
            })
    }?.distinctBy(AppGroup::name)

    /**
     * /api/stats "disk_io" is optional. A missing field stays null (the server did not report disk
     * performance); unknown statuses degrade to Unavailable instead of being read as zero.
     */
    private fun diskIo(stats: JsonObject): DiskIo? {
        if ("disk_io" !in stats) {
            val read = stats.rate("disk_r_bps")
            val write = stats.rate("disk_w_bps")
            if (read == null && write == null || stats["disk_rate"] == JsonObject(emptyMap())) return null
            return DiskIo(DiskIoStatus.Measured, read, write, null, null, null,
                detail = "Read and write speeds from server totals.")
        }
        val root = stats["disk_io"] as? JsonObject ?: return null
        val status = when (root.text("status")) {
            "measured" -> DiskIoStatus.Measured
            "warming_up" -> DiskIoStatus.WarmingUp
            "stale" -> DiskIoStatus.Stale
            "counter_reset" -> DiskIoStatus.CounterReset
            else -> DiskIoStatus.Unavailable
        }
        val devices = root.arrayAt("devices").mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val name = row.text("device") ?: return@mapNotNull null
            DiskDeviceIo(name, row.rate("read_bps"), row.rate("write_bps"), row.rate("read_iops"),
                row.rate("write_iops"), row.number("latency_ms")?.takeIf { it >= 0 })
        }.distinctBy(DiskDeviceIo::device)
        return DiskIo(status, root.rate("read_bps"), root.rate("write_bps"), root.rate("read_iops"),
            root.rate("write_iops"), root.number("latency_ms")?.takeIf { it >= 0 }, devices, root.text("detail"))
    }

    /** Disk points share the live-history window and gap rules; a sample without disk fields is a gap. */
    private fun diskHistory(root: JsonObject): List<DiskPoint> {
        val at = root.number("ts") ?: return emptyList()
        val points = root.arrayAt("live_history").takeLast(301).mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val age = at - (row.number("t") ?: return@mapNotNull null)
            if (age !in 0.0..300.0) return@mapNotNull null
            val readBps = row.rate("dr"); val writeBps = row.rate("dw")
            val readIops = row.rate("ir"); val writeIops = row.rate("iw")
            DiskPoint(age.toInt(), readBps, writeBps, readIops, writeIops)
        }.distinctBy { it.secondsAgo }.sortedByDescending { it.secondsAgo }
        if (points.none { it.readBps != null || it.writeBps != null || it.readIops != null || it.writeIops != null }) return emptyList()
        val result = mutableListOf<DiskPoint>()
        points.forEach { point ->
            if (result.lastOrNull()?.let { it.secondsAgo - point.secondsAgo > 10 } == true)
                result.add(DiskPoint(point.secondsAgo + 1, null, null, null, null))
            result.add(point)
        }
        return result
    }

    private fun diskPolicy(root: JsonObject): DiskPolicy? {
        val policy = root["disk_policy"] as? JsonObject ?: return null
        val threshold = policy.number("threshold_pct")?.takeIf { it > 0 && it <= 100 } ?: return null
        return DiskPolicy(threshold, policy.text("source") ?: "reported")
    }

    /** A bounded folder report; missing sizes stay null and an absent "complete" is not assumed exact. */
    fun diskUsage(input: JsonElement): DiskUsage {
        val root = input.jsonObject
        val path = root.text("path") ?: error("The server did not name the folder.")
        val children = root.arrayAt("children").mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val childPath = row.text("path") ?: return@mapNotNull null
            val name = row.text("name") ?: childPath.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
            DiskUsageEntry(childPath, name, when (row.text("kind")) {
                "dir" -> DiskEntryKind.Directory; "file" -> DiskEntryKind.File; else -> DiskEntryKind.Other
            }, row.bytes("size_bytes"), row.flag("complete") == true, row.count("denied") ?: 0,
                row.flag("linked") == true)
        }
        return DiskUsage(path, root.text("name") ?: path, root.flag("readable") != false, root.bytes("total_bytes"),
            root.flag("complete") == true, root.flag("truncated") == true, root.flag("depth_limited") == true,
            root.count("denied") ?: 0, root.count("scanned_entries"), root.count("children_total"),
            root.count("children_truncated"), root.number("elapsed_ms")?.takeIf { it >= 0 }?.toLong(), children)
    }

    /** Process working directories; a cwd is shown only when the server actually returned one. */
    fun diskProcesses(input: JsonElement): ProcessDirectories {
        val root = input.jsonObject
        val status = when (root.text("status")) {
            "ok" -> DiskScanStatus.Ok; "partial" -> DiskScanStatus.Partial; else -> DiskScanStatus.Unavailable
        }
        val items = root.arrayAt("items").mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val pid = row.count("pid") ?: return@mapNotNull null
            if (pid <= 0) return@mapNotNull null
            val cwd = row.text("cwd")
            val reported = when (row.text("cwd_status")) {
                "ok" -> CwdStatus.Reported; "denied" -> CwdStatus.Denied; else -> CwdStatus.Unknown
            }
            ProcessDirectory(pid, row.text("name") ?: "Unavailable", row.text("user") ?: "", cwd,
                if (cwd != null) CwdStatus.Reported else reported.takeUnless { it == CwdStatus.Reported }
                    ?: CwdStatus.Unknown)
        }
        return ProcessDirectories(status, root.count("scanned"), root.count("attempted"), root.count("returned"),
            root.count("denied"), root.count("unknown"), root.flag("truncated") == true, items)
    }

    fun traffic(input: JsonElement): Traffic {
        val root = input.jsonObject
        require(root["days"] is JsonArray) { "No accounting ledger was received." }
        val days = root.arrayAt("days").map { item ->
            val row = item.jsonObject
            val date = row.getValue("date").jsonPrimitive.content
            java.time.LocalDate.parse(date)
            fun amount(key: String): Long = row.number(key)?.takeIf { it >= 0 && it <= Long.MAX_VALUE.toDouble() }?.toLong() ?: error("Invalid accounting value")
            TrafficDay(date, amount("down"), amount("up"))
        }.sortedBy { it.label }
        return Traffic(days, root.number("quota_bytes")?.takeIf { it > 0 }?.toLong(),
            root["cycle_start"]?.jsonPrimitive?.contentOrNull, root["cycle_end"]?.jsonPrimitive?.contentOrNull,
            root["scope"]?.jsonPrimitive?.contentOrNull)
    }
    fun appHistory(input: String): List<AppHistoryPoint> {
        val root = Json.parseToJsonElement(input).jsonObject
        require(root["points"] is JsonArray)
        return root.arrayAt("points").takeLast(1440).mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val epoch = row.number("t")?.takeIf { it > 0 && it <= 253_402_300_799 } ?: return@mapNotNull null
            AppHistoryPoint((epoch * 1_000).toLong(), row.number("cpu")?.takeIf { it in 0.0..100.0 }, row.bytes("ram"))
        }.distinctBy { it.capturedAt }.sortedBy { it.capturedAt }
    }

    fun withHistory(snapshot: Snapshot, input: String): Snapshot =
        withHistory(snapshot, Json.parseToJsonElement(input).jsonObject)

    internal fun withHistory(snapshot: Snapshot, root: JsonObject): Snapshot {
        if ("points" !in root) return if (snapshot.history.isEmpty()) snapshot else snapshot.copy(history = emptyList())
        val points = root.arrayAt("points").takeLast(1500).mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val time = row.number("t") ?: return@mapNotNull null
            val age = snapshot.capturedAt / 1000.0 - time
            if (age !in 0.0..86_400.0) return@mapNotNull null
            ResourcePoint(age.toInt(), row.number("c"), row.number("r"))
        }.sortedByDescending { it.secondsAgo }
        val withGaps = mutableListOf<ResourcePoint>()
        points.forEach { point ->
            val previous = withGaps.lastOrNull()
            if (previous != null && previous.secondsAgo - point.secondsAgo > 90)
                withGaps.add(ResourcePoint(point.secondsAgo + 1, null, null))
            withGaps.add(point)
        }
        return snapshot.copy(history = withGaps)
    }
    private fun liveResources(root: JsonObject): List<ResourcePoint> {
        val at = root.number("ts") ?: return emptyList()
        val points = root.arrayAt("live_history").takeLast(301).mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val age = at - (row.number("t") ?: return@mapNotNull null)
            if (age !in 0.0..300.0) return@mapNotNull null
            ResourcePoint(age.toInt(), row.number("c")?.takeIf { it in 0.0..100.0 },
                row.number("r")?.takeIf { it in 0.0..100.0 })
        }.distinctBy { it.secondsAgo }.sortedByDescending { it.secondsAgo }
        val result = mutableListOf<ResourcePoint>()
        points.forEach { point ->
            if (result.lastOrNull()?.let { it.secondsAgo - point.secondsAgo > 10 } == true)
                result.add(ResourcePoint(point.secondsAgo + 1, null, null))
            result.add(point)
        }
        return result
    }
    private fun JsonObject.epochMillis(key: String) = number(key)
        ?.takeIf { it > 0 && it <= 253_402_300_799 }?.times(1_000)?.toLong()

    private fun networkSession(root: JsonObject): NetworkSession? {
        val session = root["session"] as? JsonObject ?: return null
        val startedAt = session.epochMillis("start") ?: return null
        fun amount(key: String) = (session[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
        return NetworkSession(startedAt, amount("down_bytes") ?: return null, amount("up_bytes") ?: return null)
    }

    private fun snapshotAdapters(network: JsonObject?): List<NetworkAdapter>? {
        val rows = network?.get("adapters") as? JsonArray ?: return null
        return rows.mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val name = (row["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            NetworkAdapter(name, row.number("down")?.takeIf { it >= 0 }, row.number("up")?.takeIf { it >= 0 },
                (row["reset"] as? JsonPrimitive)?.booleanOrNull == true,
                (row["link_up"] as? JsonPrimitive)?.booleanOrNull,
                row.number("speed")?.takeIf { it > 0 })
        }.sortedBy { it.name.lowercase() }
    }

    private fun nicRateAdapters(root: JsonObject): List<NetworkAdapter>? {
        val rates = root["nic_rate"] as? JsonObject ?: return null
        val metadata = root.arrayAt("nics").mapNotNull { it as? JsonObject }.mapNotNull { row ->
            ((row["name"] as? JsonPrimitive)?.contentOrNull)?.let { it to row }
        }.toMap()
        return rates.entries.mapNotNull { (name, value) ->
            val row = value as? JsonObject ?: return@mapNotNull null
            val reset = (row["reset"] as? JsonPrimitive)?.booleanOrNull == true
            val down = row.number("down")?.takeIf { it >= 0 }
            val up = row.number("up")?.takeIf { it >= 0 }
            if (down == null && up == null && !reset) return@mapNotNull null
            val nic = metadata[name]
            NetworkAdapter(name, down, up, reset,
                (nic?.get("up") as? JsonPrimitive)?.booleanOrNull,
                nic?.number("speed")?.takeIf { it > 0 })
        }.sortedBy { it.name.lowercase() }
    }

    /** /api/network: the lightweight 1 Hz probe. Missing network data stays null instead of becoming a zero sample. */
    fun networkProbe(input: String): NetworkProbeSample {
        val root = Json.parseToJsonElement(input).jsonObject
        val network = root["network"] as? JsonObject
        return NetworkProbeSample(networkTelemetry(network, requireCurrent = false),
            snapshotAdapters(network).takeUnless { it.isNullOrEmpty() } ?: nicRateAdapters(root))
    }

    private fun networkTelemetry(input: JsonElement?, requireCurrent: Boolean = true): NetworkTelemetry? {
        if (input == null || input == JsonNull) return null
        val root = input as? JsonObject ?: return NetworkTelemetry(null, null, NetworkStatus.Unavailable, emptyList())
        val sampledAt = root.epochMillis("sampled_at")
        val asOf = root.epochMillis("as_of")?.takeIf { sampledAt == null || it >= sampledAt }
        val status = when ((root["status"] as? JsonPrimitive)?.contentOrNull) {
            "measured" -> NetworkStatus.Measured
            "warming_up" -> NetworkStatus.WarmingUp
            "stale" -> NetworkStatus.Stale
            "sampling_gap" -> NetworkStatus.SamplingGap
            "adapters_changed" -> NetworkStatus.AdaptersChanged
            "counter_reset" -> NetworkStatus.CounterReset
            "clock_changed" -> NetworkStatus.ClockChanged
            else -> NetworkStatus.Unavailable
        }
        val points = mutableListOf<NetworkInterval>()
        if (asOf != null && sampledAt != null) {
            root.arrayAt("points").takeLast(300).mapNotNull { item ->
                val row = item as? JsonObject ?: return@mapNotNull null
                val start = row.epochMillis("start") ?: return@mapNotNull null
                val end = row.epochMillis("t") ?: return@mapNotNull null
                if (start < asOf - 300_000L || end <= start || end > sampledAt) return@mapNotNull null
                val duration = row.number("seconds")?.takeIf { it > 0 && abs((end - start) / 1000.0 - it) <= 1.001 }
                    ?: return@mapNotNull null
                fun delta(key: String) = (row[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
                val down = delta("down_bytes") ?: return@mapNotNull null
                val up = delta("up_bytes") ?: return@mapNotNull null
                NetworkInterval(start, end, duration, down, up).takeIf { it.downloadBps.isFinite() && it.uploadBps.isFinite() }
            }.sortedBy { it.startAt }.forEach { point ->
                if (point.startAt >= (points.lastOrNull()?.endAt ?: 0L)) points.add(point)
            }
        }
        val telemetry = NetworkTelemetry(sampledAt, asOf, status, points, networkSession(root))
        return if (requireCurrent && status == NetworkStatus.Measured && telemetry.current == null)
            telemetry.copy(status = NetworkStatus.Unavailable) else telemetry
    }

    fun decode(input: String): Snapshot = decode(Json.parseToJsonElement(input).jsonObject)

    internal fun decode(root: JsonObject): Snapshot {
        require(root["hostname"] is JsonPrimitive && root["cpu"] is JsonObject && root["ram"] is JsonObject) { "Server returned incomplete monitoring data." }
        val cores = root.objectAt("cpu").number("cores")?.coerceAtLeast(1.0) ?: 1.0
        return Snapshot(
            root.getValue("hostname").jsonPrimitive.content,
            root.objectAt("cpu").number("pct"), root.objectAt("ram").number("pct"),
            root.objectAt("ram").number("used")?.toLong(), root.objectAt("ram").number("total")?.toLong(),
            root.number("down_bps"), root.number("up_bps"), (root["sessions"] as? JsonArray)?.size,
            root.arrayAt("disks").mapNotNull { it as? JsonObject }.map { row ->
                val mount = row.text("mount"); val device = row.text("dev")
                DiskRow(mount ?: device ?: "Disk", row.number("pct"), row.bytes("free"), row.bytes("total"),
                    device, mount, row.text("fstype"), row.bytes("used"))
            }, root.arrayAt("procs").mapNotNull { it as? JsonObject }.filter { (it.number("pid") ?: 0.0) > 0 }.map {
                ProcessRow(it.number("pid")?.toInt() ?: -1, it["name"]?.jsonPrimitive?.content ?: "Unavailable",
                    it.number("cpu")?.div(cores), it.number("rss")?.toLong())
            }, emptyList(), root.number("ts")?.times(1000)?.toLong() ?: error("Server sample time is missing."),
            root.objectAt("cpu").number("cores")?.toInt(), root.arrayAt("sessions").mapNotNull { it as? JsonObject }.map { row ->
                fun text(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull ?: "Unavailable"
                RemoteSession(text("user"), text("session"), text("id"), text("state"))
            },
            appGroups(root, cores),
            root.count("proc_count"),
            networkTelemetry(root["network"]), liveResources(root),
            stale = root.flag("stale") == true,
            sampleAgeSeconds = root.number("sample_age")?.takeIf { it >= 0 },
            adapters = snapshotAdapters(root["network"] as? JsonObject).takeUnless { it.isNullOrEmpty() }
                ?: nicRateAdapters(root),
            diskIo = diskIo(root), diskHistory = diskHistory(root), diskPolicy = diskPolicy(root)
        )
    }
}
