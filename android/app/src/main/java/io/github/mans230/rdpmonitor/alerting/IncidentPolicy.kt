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
 * - The server muted flag suppresses every phone event, including critical ones, and the phone
 *   never overrides it. An explicit local mute suppresses warnings, danger and recoveries but not
 *   critical incidents. Quiet hours suppress everything except a critical incident while
 *   [PhoneRules.criticalBypass] is enabled.
 * - Disabled categories are filtered out before combined CPU/RAM severity and recovery, and a
 *   disabled disk category is not evaluated at all.
 * - Delivery is tracked per incident in [IncidentRecord.deliveredLevel], so a suppressed opening or
 *   a prolonged suppressed escalation notifies exactly once after the suppression ends while still
 *   present. [IncidentRecord.attemptedLevel] keeps a failed post from repeating on every sample.
 * - Every notification decision is recorded once in the bounded, sanitized [IncidentBook.history]
 *   with the actual post result; suppressed decisions are deduplicated across catch-up.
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
    /** Highest level whose delivery decision was recorded in history, delivered or suppressed. */
    val decidedLevel: String? = null,
    /** Highest level whose notification post was attempted; null until an attempt was allowed. */
    val attemptedLevel: String? = null,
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
    /** Sanitized notification history, oldest first; bounded by [HISTORY_LIMIT]. */
    val history: List<IncidentHistoryEntry> = emptyList(),
) {
    val activeSummary: String?
        get() = active.values.sortedBy(IncidentRecord::since).joinToString("; ") { it.summary }.ifEmpty { null }
}

internal enum class AlertLevel { Warning, Danger, Critical, Recovery }

/**
 * One reviewable notification decision. [metric] is sanitized to CPU, RAM, CPU/RAM, Disk or
 * Sampler so no mount, host payload or free-form text is retained. [AlertLevel.Recovery]
 * identifies a clear; [outcome] is delivered, muted, suppressed, server muted or android blocked.
 */
@Serializable
internal data class IncidentHistoryEntry(
    val time: Long,
    val metric: String,
    val level: AlertLevel,
    val outcome: String,
)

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

/** Retained notification-history entries; older decisions are dropped first. */
internal const val HISTORY_LIMIT = 50

internal const val KEY_RESOURCES = "resources"
internal const val KEY_SERVER = "server"
internal fun diskKey(mount: String) = "disk:$mount"

private fun rank(level: AlertLevel): Int = when (level) {
    AlertLevel.Warning -> 1
    AlertLevel.Danger -> 2
    AlertLevel.Critical -> 3
    AlertLevel.Recovery -> 0
}

private fun rank(name: String?): Int = if (name == null) 0 else rank(AlertLevel.valueOf(name))

private fun maxLevel(a: String?, b: AlertLevel): String = if (a == null || rank(b) > rank(a)) b.name else a

private const val METRIC_CPU = "CPU"
private const val METRIC_RAM = "RAM"
private const val METRIC_RESOURCES = "CPU/RAM"
private const val METRIC_DISK = "Disk"
private const val METRIC_SAMPLER = "Sampler"
private const val OUTCOME_DELIVERED = "delivered"
private const val OUTCOME_MUTED = "muted"
private const val OUTCOME_SERVER_MUTED = "server muted"
private const val OUTCOME_SUPPRESSED = "suppressed"
private const val OUTCOME_BLOCKED = "android blocked"

private fun percent(value: Double): String = value.roundToInt().toString()

private fun reading(value: Double?): String = value?.let { "${percent(it)}%" } ?: "n/a"

/**
 * Evaluates one alert-status sample. All holds use the server sample time `ts`, never `now`.
 * Stale, missing (ts == 0) and repeated/out-of-order samples evaluate nothing.
 *
 * [post] performs the actual notification. Its boolean result is authoritative: a false result is
 * recorded as `android blocked` and never counted as delivered. The returned list contains only
 * events that [post] accepted.
 */
internal fun evaluate(
    book: IncidentBook,
    status: JsonObject,
    locallyMuted: Boolean,
    rules: PhoneRules = PhoneRules(),
    post: (AlertEvent) -> Boolean = { true },
): Pair<IncidentBook, List<AlertEvent>> {
    val sample = IncidentPolicy.parse(status)

    // No sample in this envelope: freeze everything, touch nothing.
    if (sample.ts == 0L || sample.ts < book.lastTs) return book to emptyList()
    // Even an unchanged ts can cross the staleness deadline as server time advances.
    if (sample.ts == book.lastTs && sample.now - sample.ts <= IncidentPolicy.STALE_SERVER_LIMIT) return book to emptyList()

    val events = mutableListOf<AlertEvent>()
    val history = mutableListOf<IncidentHistoryEntry>()
    val active = LinkedHashMap(book.active)

    /** Why this level must stay silent, in the order the server and user rules apply. */
    fun suppression(level: AlertLevel): String? = when {
        sample.muted -> OUTCOME_SERVER_MUTED
        rules.quietAt(sample.now) && !(level == AlertLevel.Critical && rules.criticalBypass) -> OUTCOME_SUPPRESSED
        locallyMuted && level != AlertLevel.Critical -> OUTCOME_MUTED
        else -> null
    }

    fun addHistory(time: Long, metric: String, level: AlertLevel, outcome: String) {
        history += IncidentHistoryEntry(time, metric, level, outcome)
    }

    /**
     * Applies one notification decision. Suppressed decisions are recorded once per level so
     * catch-up cannot duplicate history; posts are attempted once per level so a failed post is
     * never assumed delivered and never repeats on every sample.
     */
    fun decide(
        record: IncidentRecord,
        key: String,
        metric: String,
        level: AlertLevel,
        text: String,
        time: Long,
    ): IncidentRecord {
        // Never evaluate suppression for a level that was already delivered or attempted: entering
        // quiet hours on an unchanged incident must not create a phantom suppressed entry. Recovery
        // is exempt because it is a clear, not an escalation, and the caller removes it.
        if (level != AlertLevel.Recovery &&
            (rank(level) <= rank(record.attemptedLevel) || rank(level) <= rank(record.deliveredLevel))) {
            return record
        }
        val reason = suppression(level)
        if (level == AlertLevel.Recovery) {
            // The caller removes the incident afterwards, so a clear is recorded and delivered at
            // most once and only when the opening was announced.
            if (reason != null) {
                addHistory(time, metric, level, reason)
                return record
            }
            val event = AlertEvent(key, level, text)
            val delivered = post(event)
            if (delivered) events += event
            addHistory(time, metric, level, if (delivered) OUTCOME_DELIVERED else OUTCOME_BLOCKED)
            return record.copy(decidedLevel = maxLevel(record.decidedLevel, level))
        }
        if (reason != null) {
            if (rank(level) > rank(record.decidedLevel)) {
                addHistory(time, metric, level, reason)
                return record.copy(decidedLevel = maxLevel(record.decidedLevel, level))
            }
            return record
        }
        val event = AlertEvent(key, level, text)
        val delivered = post(event)
        if (delivered) events += event
        addHistory(time, metric, level, if (delivered) OUTCOME_DELIVERED else OUTCOME_BLOCKED)
        return record.copy(
            attemptedLevel = maxLevel(record.attemptedLevel, level),
            decidedLevel = maxLevel(record.decidedLevel, level),
            delivered = if (delivered) time else record.delivered,
            deliveredLevel = if (delivered) maxLevel(record.deliveredLevel, level) else record.deliveredLevel,
        )
    }

    // --- Server sampler staleness, keyed on envelope freshness, never on the host state. ---
    val stale = sample.now - sample.ts > IncidentPolicy.STALE_SERVER_LIMIT
    when (val server = active[KEY_SERVER]) {
        null -> if (stale) {
            val record = IncidentRecord(
                level = AlertLevel.Critical.name, since = sample.now, lastObserved = sample.now,
                detail = "last sample ${sample.now - sample.ts}s old",
            )
            active[KEY_SERVER] = decide(
                record, KEY_SERVER, METRIC_SAMPLER, AlertLevel.Critical,
                "Server samples are stale — no fresh sample for ${sample.now - sample.ts}s.", sample.now,
            )
        }
        else -> when {
            stale -> {
                val record = server.copy(lastObserved = sample.now)
                active[KEY_SERVER] = decide(
                    record, KEY_SERVER, METRIC_SAMPLER, AlertLevel.Critical,
                    "Server samples are stale — no fresh sample for ${sample.now - sample.ts}s.", sample.now,
                )
            }
            else -> {
                // Fresh envelope clears the staleness incident.
                active.remove(KEY_SERVER)
                if (server.announced) {
                    decide(
                        server, KEY_SERVER, METRIC_SAMPLER, AlertLevel.Recovery,
                        "Server samples are fresh again after ${sample.now - server.since}s.", sample.now,
                    )
                }
            }
        }
    }
    // A stale envelope evaluates nothing else: resources and disks below only ever run on a fresh,
    // unseen ts. The seen ts still advances so the next sample is never treated as a repeat.
    if (stale) return incidentBook(book, active, sample.ts, events, history, sample.now)

    // --- ONE combined CPU/RAM incident: the worse enabled reading drives severity. ---
    fun levelOf(value: Double, warning: Double): AlertLevel? = when {
        value >= sample.critical -> AlertLevel.Critical
        value >= sample.danger -> AlertLevel.Danger
        value >= warning -> AlertLevel.Warning
        else -> null
    }

    val cpuEnabled = rules.cpu
    val ramEnabled = rules.ram
    if (cpuEnabled || ramEnabled) {
        val cpuValue = if (cpuEnabled) sample.cpu else null
        val ramValue = if (ramEnabled) sample.ram else null
        val cpuLevel = cpuValue?.let { levelOf(it, sample.cpuWarning) }
        val ramLevel = ramValue?.let { levelOf(it, sample.ramWarning) }
        val measured = listOfNotNull(cpuLevel, ramLevel).maxByOrNull(::rank)
        val metric = resourceMetric(cpuEnabled, ramEnabled, cpuLevel, ramLevel)
        val readings = listOfNotNull(
            if (cpuEnabled) "CPU ${reading(cpuValue)}" else null,
            if (ramEnabled) "RAM ${reading(ramValue)}" else null,
        ).joinToString(", ")
        val key = KEY_RESOURCES

        if (measured == null) {
            val existing = active[key]
            when {
                existing == null -> Unit
                // Any missing enabled reading cannot verify health: freeze, never recover.
                (!cpuEnabled || cpuValue != null) && (!ramEnabled || ramValue != null) -> {
                    val healthy = (!cpuEnabled ||
                        cpuValue!! <= (sample.cpuWarning - IncidentPolicy.RECOVERY_MARGIN).coerceAtLeast(0.0)) &&
                        (!ramEnabled ||
                            ramValue!! <= (sample.ramWarning - IncidentPolicy.RECOVERY_MARGIN).coerceAtLeast(0.0))
                    if (healthy) {
                        val healthySince = existing.healthySince ?: sample.ts
                        if (sample.ts - healthySince >= IncidentPolicy.RECOVERY_HOLD) {
                            active.remove(key)
                            if (existing.announced) {
                                decide(
                                    existing, key, metric, AlertLevel.Recovery,
                                    "Resources recovered after ${sample.ts - existing.since}s (peak CPU ${reading(existing.peakCpu)}, RAM ${reading(existing.peakRam)}).",
                                    sample.ts,
                                )
                            }
                        } else {
                            active[key] = existing.copy(lastObserved = sample.ts, healthySince = healthySince, warningSince = null)
                        }
                    } else {
                        active[key] = existing.copy(lastObserved = sample.ts, healthySince = null, warningSince = null)
                    }
                }
                else -> active[key] = existing.copy(lastObserved = sample.ts, healthySince = null, warningSince = null)
            }
        } else {
            val existing = active[key]
            var record = if (existing == null) {
                IncidentRecord(
                    level = measured.name, since = sample.ts, lastObserved = sample.ts,
                    detail = readings, peakCpu = sample.cpu, peakRam = sample.ram, warningSince = sample.ts,
                )
            } else {
                existing.copy(
                    lastObserved = sample.ts,
                    healthySince = null,
                    warningSince = existing.warningSince ?: sample.ts,
                    peakCpu = listOfNotNull(existing.peakCpu, sample.cpu).maxOrNull(),
                    peakRam = listOfNotNull(existing.peakRam, sample.ram).maxOrNull(),
                    detail = readings,
                    level = maxLevel(existing.level, measured),
                )
            }
            // Delivery decision for this sample, on Warning channel rules.
            val holdServed = measured != AlertLevel.Warning ||
                sample.ts - (record.warningSince ?: sample.ts) >= IncidentPolicy.WARNING_HOLD
            if (holdServed && rank(measured) > rank(record.deliveredLevel)) {
                record = decide(
                    record, key, metric, measured,
                    "Resources at $readings (${measured.name.lowercase()}).", sample.ts,
                )
            }
            active[key] = record
        }
    }

    // --- Per-disk incidents on the Warning channel; crossing back below limit - 5 recovers. ---
    if (rules.disk) {
        for ((mount, value) in sample.disks) {
            val disk = diskKey(mount)
            val existing = active[disk]
            val over = value >= sample.disk
            val recovered = value < sample.disk - IncidentPolicy.RECOVERY_MARGIN
            when {
                existing == null && over -> {
                    val record = IncidentRecord(
                        level = AlertLevel.Warning.name, since = sample.ts, lastObserved = sample.ts,
                        detail = "Disk $mount ${percent(value)}%",
                    )
                    active[disk] = decide(
                        record, disk, METRIC_DISK, AlertLevel.Warning,
                        "Disk $mount is ${percent(value)}% (limit ${percent(sample.disk)}%).", sample.ts,
                    )
                }
                existing != null && !recovered -> {
                    // Inside the incident band (limit - 5 .. 100): dedupe, no reminders.
                    var record = existing.copy(lastObserved = sample.ts, detail = "Disk $mount ${percent(value)}%")
                    if (over && rank(AlertLevel.Warning) > rank(record.deliveredLevel)) {
                        // Opening was suppressed; deliver once while still over.
                        record = decide(
                            record, disk, METRIC_DISK, AlertLevel.Warning,
                            "Disk $mount is ${percent(value)}% (limit ${percent(sample.disk)}%).", sample.ts,
                        )
                    }
                    active[disk] = record
                }
                existing != null && recovered -> {
                    active.remove(disk)
                    if (existing.announced) {
                        decide(
                            existing, disk, METRIC_DISK, AlertLevel.Recovery,
                            "Disk $mount is back to ${percent(value)}% after ${sample.ts - existing.since}s.", sample.ts,
                        )
                    }
                }
            }
        }
    }
    // A disk absent from this envelope has no measurement: its record freezes until it reappears.

    return incidentBook(book, active, sample.ts, events, history)
}

/** Sanitized history metric for the combined CPU/RAM incident; never includes readings or mounts. */
private fun resourceMetric(
    cpuEnabled: Boolean,
    ramEnabled: Boolean,
    cpuLevel: AlertLevel?,
    ramLevel: AlertLevel?,
): String = when {
    cpuEnabled && ramEnabled -> when {
        cpuLevel == null && ramLevel == null -> METRIC_RESOURCES
        cpuLevel == null -> METRIC_RAM
        ramLevel == null -> METRIC_CPU
        rank(cpuLevel) > rank(ramLevel) -> METRIC_CPU
        rank(ramLevel) > rank(cpuLevel) -> METRIC_RAM
        else -> METRIC_RESOURCES
    }
    cpuEnabled -> METRIC_CPU
    else -> METRIC_RAM
}

private fun incidentBook(
    book: IncidentBook,
    active: Map<String, IncidentRecord>,
    ts: Long,
    events: List<AlertEvent>,
    history: List<IncidentHistoryEntry> = emptyList(),
    eventTime: Long = ts,
): Pair<IncidentBook, List<AlertEvent>> {
    val event = events.lastOrNull()
    val retained = if (history.isEmpty()) book.history
    else (book.history + history).sortedWith(compareBy(IncidentHistoryEntry::time))
        .takeLast(HISTORY_LIMIT)
    return book.copy(
        active = active,
        lastTs = ts,
        lastSummary = event?.text ?: book.lastSummary,
        lastEventKey = event?.key ?: book.lastEventKey,
        lastEventLevel = event?.level ?: book.lastEventLevel,
        lastEventTime = if (event != null) eventTime else book.lastEventTime,
        history = retained,
    ) to events
}

private val bookJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

internal fun IncidentBook.encode(): String = bookJson.encodeToString(IncidentBook.serializer(), this)

internal fun decodeIncidentBook(text: String): IncidentBook = bookJson.decodeFromString(IncidentBook.serializer(), text)
