package io.github.mans230.rdpmonitor.data

import io.github.mans230.rdpmonitor.core.model.*
import kotlinx.serialization.json.*
import kotlin.math.abs

object SnapshotDecoder {
    private const val MAX_HISTORY_POINTS = 4_500
    private const val MAX_PROCESS_ROWS = 200
    private const val MAX_APP_ROWS = 60
    private const val MAX_ADAPTERS = 16
    private const val MAX_ADAPTER_ADDRESSES = 8
    private const val MAX_RDP_IPS = 12

    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.doubleOrNull?.takeIf(Double::isFinite)
    private fun JsonObject.objectAt(key: String) = get(key) as? JsonObject ?: JsonObject(emptyMap())
    private fun JsonObject.arrayAt(key: String) = get(key) as? JsonArray ?: JsonArray(emptyList())
    private fun JsonObject.count(key: String) = number(key)?.takeIf { it >= 0 && it <= Int.MAX_VALUE.toDouble() }?.toInt()
    private fun JsonObject.bytes(key: String) = number(key)?.takeIf { it >= 0 && it <= Long.MAX_VALUE.toDouble() }?.toLong()
    private fun JsonObject.rate(key: String) = number(key)?.takeIf { it >= 0 }
    private fun JsonObject.percent(key: String) = number(key)?.takeIf { it in 0.0..100.0 }
    private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.text(key: String, max: Int = 120) = (get(key) as? JsonPrimitive)?.contentOrNull
        ?.trim()?.takeIf { it.isNotEmpty() }?.take(max)
    private fun JsonObject.strings(key: String, max: Int, maxChars: Int = 64): List<String> =
        arrayAt(key).mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { value -> value.isNotEmpty() } }
            .map { it.take(maxChars) }.distinct().take(max)

    /**
     * /api/stats "apps" is optional. A missing field stays null (the server did not report groups), while an empty
     * array is a reported empty sample. Group CPU arrives as a summed per-process reading, so it is normalized by
     * core count to match [ProcessRow.cpu] instead of mixing two CPU scales in one app.
     */
    private fun appGroups(root: JsonObject, cores: Double): List<AppGroup>? = (root["apps"] as? JsonArray)?.mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        val name = row.text("app") ?: return@mapNotNull null
        AppGroup(name, row.number("cpu")?.coerceAtLeast(0.0)?.div(cores), row.bytes("ram"), row.count("procs"),
            row.rate("io_rps"), row.rate("io_wps"))
    }?.distinctBy(AppGroup::name)?.take(MAX_APP_ROWS)

    /**
     * Adapters merge the bounded /api/stats "nics" rows with the measured "nic_rate" deltas by name.
     * An absent "nics" array means the server did not report adapters; an empty array is a measured empty set.
     * A rate-only entry keeps a null state instead of assuming the link is up.
     */
    private fun adapters(root: JsonObject): List<NetworkAdapter>? {
        val rows = root["nics"] as? JsonArray ?: return null
        val rates = root.objectAt("nic_rate")
        fun rateRow(name: String) = rates[name] as? JsonObject
        val named = rows.mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val name = row.text("name", 80) ?: return@mapNotNull null
            val rate = rateRow(name)
            val reset = rate?.flag("reset") == true
            NetworkAdapter(name, if (reset) null else rate?.rate("down"), if (reset) null else rate?.rate("up"),
                row.bytes("errin"), row.bytes("errout"), row.bytes("dropin"), row.bytes("dropout"),
                row.flag("up"), row.number("speed")?.takeIf { it > 0 && it <= Long.MAX_VALUE.toDouble() }?.toLong(),
                row.strings("ips", MAX_ADAPTER_ADDRESSES), row.bytes("recv"), row.bytes("sent"), reset)
        }
        val known = named.map(NetworkAdapter::name).toSet()
        val extra = rates.jsonObject.keys.filterNot { it in known }.mapNotNull { name ->
            val rate = rateRow(name) ?: return@mapNotNull null
            val reset = rate.flag("reset") == true
            NetworkAdapter(name.take(80), if (reset) null else rate.rate("down"), if (reset) null else rate.rate("up"),
                null, null, null, null, null, null, emptyList(), null, null, reset)
        }
        return (named + extra).distinctBy(NetworkAdapter::name).take(MAX_ADAPTERS)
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

    /** Recorded samples ordered newest first with explicit gaps, deduplicated by age. */
    private fun withGaps(points: List<ResourcePoint>): List<ResourcePoint> {
        val ordered = points.distinctBy { it.secondsAgo }.sortedByDescending { it.secondsAgo }
        val result = mutableListOf<ResourcePoint>()
        ordered.forEach { point ->
            val previous = result.lastOrNull()
            if (previous != null && previous.secondsAgo - point.secondsAgo > HISTORY_GAP_SECONDS)
                result.add(ResourcePoint(point.secondsAgo + 1, null, null))
            result.add(point)
        }
        return result
    }

    /**
     * /api/history points are absolute server seconds; ages are measured against [capturedAt] so a phone clock
     * offset cannot shift the series. Points older than the server's three-day retention or newer than the sample
     * are dropped. A missing metric stays null and a point with every metric missing is an explicit gap.
     */
    fun history(input: String, capturedAt: Long): ResourceHistoryBatch {
        val root = Json.parseToJsonElement(input).jsonObject
        val now = capturedAt / 1000.0
        var latest: Double? = null
        val points = root.arrayAt("points").takeLast(MAX_HISTORY_POINTS).mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val time = row.number("t") ?: return@mapNotNull null
            val age = now - time
            if (age !in 0.0..HISTORY_RETENTION_SECONDS.toDouble()) return@mapNotNull null
            latest = maxOf(latest ?: time, time)
            ResourcePoint(age.toInt(), row.percent("c"), row.percent("r"),
                row.rate("down"), row.rate("up"), row.percent("steal"), row.rate("dr"), row.rate("dw"))
        }
        return ResourceHistoryBatch(withGaps(points), latest)
    }

    fun withHistory(snapshot: Snapshot, input: String): Snapshot =
        snapshot.copy(history = history(input, snapshot.capturedAt).points)

    private fun liveResources(root: JsonObject): List<ResourcePoint> {
        val at = root.number("ts") ?: return emptyList()
        val points = root.arrayAt("live_history").takeLast(301).mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val age = at - (row.number("t") ?: return@mapNotNull null)
            if (age !in 0.0..300.0) return@mapNotNull null
            ResourcePoint(age.toInt(), row.percent("c"), row.percent("r"))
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

    private fun networkTelemetry(input: JsonElement?): NetworkTelemetry? {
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
        val telemetry = NetworkTelemetry(sampledAt, asOf, status, points)
        return if (status == NetworkStatus.Measured && telemetry.current == null)
            telemetry.copy(status = NetworkStatus.Unavailable) else telemetry
    }

    fun decode(input: String): Snapshot {
        val root = Json.parseToJsonElement(input).jsonObject
        require(root["hostname"] is JsonPrimitive && root["cpu"] is JsonObject && root["ram"] is JsonObject) { "Server returned incomplete monitoring data." }
        val cpu = root.objectAt("cpu")
        val ram = root.objectAt("ram")
        val perCore = (cpu["per_core"] as? JsonArray)?.map { item ->
            (item as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 0.0..100.0 }
        }?.take(256)
        val cores = cpu.number("cores")?.coerceAtLeast(1.0) ?: perCore?.size?.toDouble()?.takeIf { it > 0 } ?: 1.0
        return Snapshot(
            host = root.getValue("hostname").jsonPrimitive.content,
            cpu = cpu.number("pct"),
            ram = ram.percent("pct"),
            ramUsed = ram.bytes("used"),
            ramTotal = ram.bytes("total"),
            downloadBps = root.number("down_bps"),
            uploadBps = root.number("up_bps"),
            sessions = (root["sessions"] as? JsonArray)?.size,
            disks = root.arrayAt("disks").mapNotNull { it as? JsonObject }.map {
                DiskRow((it["mount"] ?: it["dev"])?.jsonPrimitive?.content ?: "Disk", it.percent("pct"),
                    it.bytes("free"), it.bytes("total"))
            },
            processes = root.arrayAt("procs").mapNotNull { it as? JsonObject }.filter { (it.number("pid") ?: 0.0) > 0 }
                .take(MAX_PROCESS_ROWS).map {
                    ProcessRow(it.number("pid")?.toInt() ?: -1, it.text("name") ?: "Unavailable",
                        it.number("cpu")?.div(cores), it.bytes("rss"),
                        it.text("user", 80), it.text("status", 40), it.rate("io_rps"), it.rate("io_wps"))
                },
            history = emptyList(),
            capturedAt = root.number("ts")?.times(1000)?.toLong() ?: error("Server sample time is missing."),
            cores = cores.toInt(),
            remoteSessions = root.arrayAt("sessions").mapNotNull { it as? JsonObject }.map { row ->
                fun text(key: String) = row.text(key) ?: "Unavailable"
                RemoteSession(text("user"), text("session"), text("id"), text("state"))
            },
            apps = appGroups(root, cores),
            processCount = root.count("proc_count"),
            network = networkTelemetry(root["network"]),
            liveHistory = liveResources(root),
            perCore = perCore,
            cpuFrequencyMhz = cpu.number("freq")?.takeIf { it > 0 },
            cpuFrequencyMaxMhz = cpu.number("freq_max")?.takeIf { it > 0 },
            stealPercent = cpu.percent("steal"),
            swapTotalBytes = ram.bytes("swap_total"),
            swapUsedBytes = ram.bytes("swap_used"),
            swapPercent = ram.percent("swap_pct"),
            diskReadBps = root.rate("disk_r_bps"),
            diskWriteBps = root.rate("disk_w_bps"),
            adapters = adapters(root),
            rdpIps = (root["rdp_ips"] as? JsonArray)?.let { list ->
                list.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { value -> value.isNotEmpty() } }
                    .map { it.take(64) }.distinct().take(MAX_RDP_IPS)
            },
            networkError = root.text("network_error", 200),
            stale = (root["stale"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true,
            sampleAgeSeconds = root.number("sample_age")?.takeIf { it >= 0 }
        )
    }
}
