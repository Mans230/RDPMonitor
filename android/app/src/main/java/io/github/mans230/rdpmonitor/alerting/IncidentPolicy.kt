package io.github.mans230.rdpmonitor.alerting

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToInt

/**
 * Pure incident policy for the phone, fed by GET /api/stats?view=alert-status.
 *
 * One [evaluate] call per sample. The exact envelope is:
 * {version:1, now:<epoch s>, ts:<sample epoch s, 0 if no sample>, cpu:<0..100|null>,
 * ram:<0..100|null>, disks:{<mount>:<0..100>}, policy:{cpu,ram,danger,critical,disk},
 * muted:boolean}. Anything else throws [IllegalArgumentException]; the caller must keep the
 * previous [IncidentBook] untouched, so a rejected sample never notifies and never changes state.
 *
 * Timing rules (all holds run on the server sample time `ts`, never on `now`):
 * - CPU and RAM are ONE combined incident: the worse of the two readings sets its severity, a
 *   warning must hold 120 s before the first notification, danger/critical notify immediately and
 *   escalations notify immediately; a downgrade never re-notifies. It closes only when both
 *   readings stay 5 points below their warning thresholds for 180 s; a brief dip in the margin
 *   band does not recover and does not reset notification timing.
 * - Each disk is its own incident on the Warning channel, no hold; recovery needs a reading
 *   strictly below limit - 5 (crossings inside the margin band stay open, no reminders).
 * - Stale sampler (fresh ts older than now - 120 s) opens one server incident about sample
 *   freshness — it never claims the host is down. Samples with ts == 0, stale samples and
 *   repeated/out-of-order ts (ts <= book.lastTs) evaluate nothing: no openings, no recoveries.
 * - Missing measurements (cpu/ram null, disk absent) freeze their incident: never recover, never
 *   start a recovery timer; recovery also needs BOTH readings present and healthy.
 * - Either the server muted flag or the phone's local mute suppresses every event. Delivery is
 *   tracked per incident in [IncidentRecord.deliveredLevel], so a suppressed opening or a
 *   prolonged suppressed escalation notifies exactly once after unmute while still present.
 * - There are no reminders: an open incident with a fresh unchanged reading emits nothing.
 */

@Serializable
internal data class IncidentRecord(
    /** Peak severity reached in the currently open incident (never downgraded while open). */
    val level: String,
    /** Sample time (server `now` for the server incident) when the incident was first observed. */
    val since: Long,
    /** Sample time of the most recent evaluation that saw this resource. */
    val lastObserved: Long,
    /** Sample time when both resource readings last became healthy; null otherwise. */
    val healthySince: Long? = null,
    val warningSince: Long? = null,
    /** Sample time of the most recent delivery; null until something was delivered. */
    val delivered: Long? = null,
    /** Highest [AlertLevel] name actually delivered; null while nothing was delivered. */
    val deliveredLevel: String? = null,
    val peakCpu: Double? = null,
    val peakRam: Double? = null,
    val detail: String = "",
) {
    val announced: Boolean get() = deliveredLevel != null

    val summary: String
        get() = "$detail (${level.lowercase()})"
}

@Serializable
internal data class IncidentBook(
    val active: Map<String, IncidentRecord> = emptyMap(),
    val lastSummary: String? = null,
    val lastEventKey: String? = null,
    val lastEventLevel: AlertLevel? = null,
    val lastEventTime: Long? = null,
    /** Sample ts of the last evaluated fresh sample; everything at or below it is skipped. */
    val lastTs: Long = 0,
) {
    val activeSummary: String?
        get() = active.values.sortedBy(IncidentRecord::since).joinToString("; ") { it.summary }.ifEmpty { null }
}

internal enum class AlertLevel { Warning, Danger, Critical, Recovery }

internal data class AlertEvent(val key: String, val level: AlertLevel, val text: String)

internal object IncidentPolicy {
    const val STALE_SERVER_LIMIT = 120L
    const val WARNING_HOLD = 120L
    const val RECOVERY_HOLD = 180L
    const val RECOVERY_MARGIN = 5.0

    private fun JsonObject.num(key: String): Double? = when (val element = get(key)) {
        null, is JsonNull -> null
        is JsonPrimitive -> {
            require(!element.isString) { "$key must be a number" }
            element.doubleOrNull?.takeIf(Double::isFinite)
                ?: throw IllegalArgumentException("$key must be a finite number")
        }
        else -> throw IllegalArgumentException("$key must be a number")
    }

    private fun JsonObject.requireNum(key: String): Double =
        num(key) ?: throw IllegalArgumentException("$key is required")

    private fun JsonObject.requirePercent(key: String): Double {
        val value = requireNum(key)
        if (value !in 0.0..100.0) throw IllegalArgumentException("$key must be a percent in 0..100")
        return value
    }

    /** Throws [IllegalArgumentException] on any envelope violation. */
    fun parse(status: JsonObject): ParsedStatus {
        require(status.requireNum("version") == 1.0) { "Unsupported alert status version" }
        val now = status.requireNum("now").toLong()
        if (now < 0) throw IllegalArgumentException("now must not be negative")
        val ts = (status.num("ts") ?: 0.0).toLong()
        if (ts < 0) throw IllegalArgumentException("ts must not be negative")
        val muted = when (val element = status["muted"]) {
            is JsonPrimitive -> if (element.isString) null else element.booleanOrNull
            else -> null
        } ?: throw IllegalArgumentException("muted must be a boolean")
        val policy = status["policy"] as? JsonObject ?: throw IllegalArgumentException("policy must be an object")
        val cpuWarning = policy.requirePercent("cpu")
        val ramWarning = policy.requirePercent("ram")
        val danger = policy.requirePercent("danger")
        val critical = policy.requirePercent("critical")
        val disk = policy.requirePercent("disk")
        val disksElement = status["disks"] as? JsonObject ?: throw IllegalArgumentException("disks must be an object")
        val disks = LinkedHashMap<String, Double>()
        for ((mount, element) in disksElement) {
            val percent = when (element) {
                is JsonPrimitive -> if (element.isString) null else element.doubleOrNull
                else -> null
            }?.takeIf { it.isFinite() } ?: throw IllegalArgumentException("disks.$mount must be a number")
            if (percent !in 0.0..100.0) throw IllegalArgumentException("disks.$mount must be a percent in 0..100")
            disks[mount] = percent
        }
        val cpu = status.num("cpu")?.also { if (it !in 0.0..100.0) throw IllegalArgumentException("cpu must be a percent in 0..100") }
        val ram = status.num("ram")?.also { if (it !in 0.0..100.0) throw IllegalArgumentException("ram must be a percent in 0..100") }
        return ParsedStatus(now, ts, cpu, ram, disks, cpuWarning, ramWarning, danger, critical, disk, muted)
    }
}

internal data class ParsedStatus(
    val now: Long,
    val ts: Long,
    val cpu: Double?,
    val ram: Double?,
    val disks: Map<String, Double>,
    val cpuWarning: Double,
    val ramWarning: Double,
    val danger: Double,
    val critical: Double,
    val disk: Double,
    val muted: Boolean,
)

internal const val KEY_RESOURCES = "resources"
internal const val KEY_SERVER = "server"
internal fun diskKey(mount: String) = "disk:$mount"

private fun rank(level: AlertLevel): Int = when (level) {
    AlertLevel.Warning -> 1
    AlertLevel.Danger -> 2
    AlertLevel.Critical -> 3
    AlertLevel.Recovery -> 0
}

private fun rank(name: String): Int = rank(AlertLevel.valueOf(name))

private fun maxLevel(a: String, b: AlertLevel): String = if (rank(b) > rank(a)) b.name else a


private fun percent(value: Double): String = value.roundToInt().toString()

private fun reading(value: Double?): String = value?.let { "${percent(it)}%" } ?: "n/a"

/**
 * Evaluates one alert-status sample. All holds use the server sample time `ts`, never `now`.
 * Stale, missing (ts == 0) and repeated/out-of-order samples evaluate nothing.
 */
internal fun evaluate(book: IncidentBook, status: JsonObject, locallyMuted: Boolean): Pair<IncidentBook, List<AlertEvent>> {
    val sample = IncidentPolicy.parse(status)
    val muted = sample.muted || locallyMuted

    // No sample in this envelope: freeze everything, touch nothing.
    if (sample.ts == 0L || sample.ts < book.lastTs) return book to emptyList()
    // Even an unchanged ts can cross the staleness deadline as server time advances.
    if (sample.ts == book.lastTs && sample.now - sample.ts <= IncidentPolicy.STALE_SERVER_LIMIT) return book to emptyList()

    val events = mutableListOf<AlertEvent>()
    val active = LinkedHashMap(book.active)

    // --- Server sampler staleness, keyed on envelope freshness, never on the host state. ---
    val stale = sample.now - sample.ts > IncidentPolicy.STALE_SERVER_LIMIT
    when (val server = active[KEY_SERVER]) {
        null -> if (stale) {
            var record = IncidentRecord(
                level = AlertLevel.Critical.name, since = sample.now, lastObserved = sample.now,
                detail = "last sample ${sample.now - sample.ts}s old",
            )
            if (!muted) {
                record = record.copy(delivered = sample.now, deliveredLevel = AlertLevel.Critical.name)
                events += AlertEvent(KEY_SERVER, AlertLevel.Critical, "Server samples are stale — no fresh sample for ${sample.now - sample.ts}s.")
            }
            active[KEY_SERVER] = record
        }
        else -> when {
            stale -> {
                var record = server.copy(lastObserved = sample.now)
                // The opening happened during a mute; report it once once unmuted, while still stale.
                if (!muted && server.deliveredLevel == null) {
                    record = record.copy(delivered = sample.now, deliveredLevel = AlertLevel.Critical.name)
                    events += AlertEvent(KEY_SERVER, AlertLevel.Critical, "Server samples are stale — no fresh sample for ${sample.now - sample.ts}s.")
                }
                active[KEY_SERVER] = record
            }
            else -> {
                // Fresh envelope clears the staleness incident.
                active.remove(KEY_SERVER)
                if (server.announced && !muted) {
                    events += AlertEvent(KEY_SERVER, AlertLevel.Recovery, "Server samples are fresh again after ${sample.now - server.since}s.")
                }
            }
        }
    }
    // A stale envelope evaluates nothing else: resources and disks below only ever run on a fresh,
    // unseen ts. The seen ts still advances so the next sample is never treated as a repeat.
    if (stale) {
        // Keep the incident and its delivery record, but restart both observation periods.
        active[KEY_RESOURCES]?.let { active[KEY_RESOURCES] = it.copy(healthySince = null, warningSince = null) }
        return incidentBook(book, active, sample.ts, events, sample.now)
    }

    // --- ONE combined CPU/RAM incident: the worse reading drives severity. ---
    fun levelOf(value: Double, warning: Double): AlertLevel? = when {
        value >= sample.critical -> AlertLevel.Critical
        value >= sample.danger -> AlertLevel.Danger
        value >= warning -> AlertLevel.Warning
        else -> null
    }

    val cpuLevel = sample.cpu?.let { levelOf(it, sample.cpuWarning) }
    val ramLevel = sample.ram?.let { levelOf(it, sample.ramWarning) }
    val measured = listOfNotNull(cpuLevel, ramLevel).maxByOrNull(::rank)
    val key = KEY_RESOURCES

    if (measured == null) {
        val existing = active[key]
        when {
            existing == null -> Unit
            // Any missing reading cannot verify health: freeze, never recover on missing data.
            sample.cpu == null || sample.ram == null -> active[key] = existing.copy(healthySince = null, warningSince = null)
            else -> {
                val healthy = sample.cpu <= (sample.cpuWarning - IncidentPolicy.RECOVERY_MARGIN).coerceAtLeast(0.0) &&
                    sample.ram <= (sample.ramWarning - IncidentPolicy.RECOVERY_MARGIN).coerceAtLeast(0.0)
                if (healthy) {
                    val healthySince = existing.healthySince ?: sample.ts
                    if (sample.ts - healthySince >= IncidentPolicy.RECOVERY_HOLD) {
                        active.remove(key)
                        if (existing.announced && !muted) {
                            events += AlertEvent(
                                key, AlertLevel.Recovery,
                                "Resources recovered after ${sample.ts - existing.since}s (peak CPU ${reading(existing.peakCpu)}, RAM ${reading(existing.peakRam)}).",
                            )
                        }
                    } else {
                        active[key] = existing.copy(lastObserved = sample.ts, healthySince = healthySince, warningSince = null)
                    }
                } else {
                    active[key] = existing.copy(lastObserved = sample.ts, healthySince = null, warningSince = null)
                }
            }
        }
    } else {
        val existing = active[key]
        var record: IncidentRecord
        if (existing == null) {
            record = IncidentRecord(
                level = measured.name, since = sample.ts, lastObserved = sample.ts,
                detail = "CPU ${reading(sample.cpu)}, RAM ${reading(sample.ram)}",
                peakCpu = sample.cpu, peakRam = sample.ram, warningSince = sample.ts,
            )
        } else {
            record = existing.copy(
                lastObserved = sample.ts,
                healthySince = null,
                warningSince = existing.warningSince ?: sample.ts,
                peakCpu = listOfNotNull(existing.peakCpu, sample.cpu).maxOrNull(),
                peakRam = listOfNotNull(existing.peakRam, sample.ram).maxOrNull(),
                detail = "CPU ${reading(sample.cpu)}, RAM ${reading(sample.ram)}",
                level = maxLevel(existing.level, measured),
            )
        }
        // Delivery decision for this sample, on Warning channel rules.
        val holdServed = measured != AlertLevel.Warning || sample.ts - (record.warningSince ?: sample.ts) >= IncidentPolicy.WARNING_HOLD
        val higherThanDelivered = record.deliveredLevel?.let { rank(measured) > rank(it) } ?: true
        if (!muted && holdServed && higherThanDelivered) {
            record = record.copy(
                delivered = sample.ts,
                deliveredLevel = measured.name,
            )
            events += AlertEvent(key, measured, "Resources at CPU ${reading(sample.cpu)}, RAM ${reading(sample.ram)} (${measured.name.lowercase()}).")
        }
        active[key] = record
    }

    // --- Per-disk incidents on the Warning channel; crossing back below limit - 5 recovers. ---
    for ((mount, value) in sample.disks) {
        val disk = diskKey(mount)
        val existing = active[disk]
        val over = value >= sample.disk
        val recovered = value < sample.disk - IncidentPolicy.RECOVERY_MARGIN
        when {
            existing == null && over -> {
                var record = IncidentRecord(
                    level = AlertLevel.Warning.name, since = sample.ts, lastObserved = sample.ts,
                    detail = "Disk $mount ${percent(value)}%",
                )
                if (!muted) {
                    record = record.copy(delivered = sample.ts, deliveredLevel = AlertLevel.Warning.name)
                    events += AlertEvent(disk, AlertLevel.Warning, "Disk $mount is ${percent(value)}% (limit ${percent(sample.disk)}%).")
                }
                active[disk] = record
            }
            existing != null && !recovered -> {
                // Inside the incident band (limit - 5 .. 100): dedupe, no reminders.
                var record = existing.copy(lastObserved = sample.ts, detail = "Disk $mount ${percent(value)}%")
                if (over && !muted && existing.deliveredLevel == null) {
                    // Opening was suppressed by a mute; deliver once while still over.
                    record = record.copy(delivered = sample.ts, deliveredLevel = AlertLevel.Warning.name)
                    events += AlertEvent(disk, AlertLevel.Warning, "Disk $mount is ${percent(value)}% (limit ${percent(sample.disk)}%).")
                }
                active[disk] = record
            }
            existing != null && recovered -> {
                active.remove(disk)
                if (existing.announced && !muted) {
                    events += AlertEvent(disk, AlertLevel.Recovery, "Disk $mount is back to ${percent(value)}% after ${sample.ts - existing.since}s.")
                }
            }
        }
    }
    // A disk absent from this envelope has no measurement: its record freezes until it reappears.

    return incidentBook(book, active, sample.ts, events)
}

private fun incidentBook(book: IncidentBook, active: Map<String, IncidentRecord>, ts: Long, events: List<AlertEvent>,
                         eventTime: Long = ts): Pair<IncidentBook, List<AlertEvent>> {
    val event = events.lastOrNull()
    return book.copy(active = active, lastTs = ts, lastSummary = event?.text ?: book.lastSummary,
        lastEventKey = event?.key ?: book.lastEventKey, lastEventLevel = event?.level ?: book.lastEventLevel,
        lastEventTime = if (event != null) eventTime else book.lastEventTime) to events
}

private val bookJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

internal fun IncidentBook.encode(): String = bookJson.encodeToString(IncidentBook.serializer(), this)

internal fun decodeIncidentBook(text: String): IncidentBook = bookJson.decodeFromString(IncidentBook.serializer(), text)
