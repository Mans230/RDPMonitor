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

    /**
     * /api/stats "apps" is optional. A missing field stays null (the server did not report groups), while an empty
     * array is a reported empty sample. Group CPU arrives as a summed per-process reading, so it is normalized by
     * core count to match [ProcessRow.cpu] instead of mixing two CPU scales in one app.
     */
    private fun appGroups(root: JsonObject, cores: Double): List<AppGroup>? = (root["apps"] as? JsonArray)?.mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        val name = (row["app"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        AppGroup(name, row.number("cpu")?.coerceAtLeast(0.0)?.div(cores), row.bytes("ram"), row.count("procs"),
            row.rate("io_rps"), row.rate("io_wps"))
    }?.distinctBy(AppGroup::name)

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

    fun withHistory(snapshot: Snapshot, input: String): Snapshot {
        val root = Json.parseToJsonElement(input).jsonObject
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
        val cores = root.objectAt("cpu").number("cores")?.coerceAtLeast(1.0) ?: 1.0
        return Snapshot(
            root.getValue("hostname").jsonPrimitive.content,
            root.objectAt("cpu").number("pct"), root.objectAt("ram").number("pct"),
            root.objectAt("ram").number("used")?.toLong(), root.objectAt("ram").number("total")?.toLong(),
            root.number("down_bps"), root.number("up_bps"), (root["sessions"] as? JsonArray)?.size,
            root.arrayAt("disks").mapNotNull { it as? JsonObject }.map {
                DiskRow((it["mount"] ?: it["dev"])?.jsonPrimitive?.content ?: "Disk", it.number("pct"), it.number("free")?.toLong(), it.number("total")?.toLong())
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
            stale = (root["stale"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true,
            sampleAgeSeconds = root.number("sample_age")?.takeIf { it >= 0 }
        )
    }
}
