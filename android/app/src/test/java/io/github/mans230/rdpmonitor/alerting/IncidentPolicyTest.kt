package io.github.mans230.rdpmonitor.alerting

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Focused tests for the pure incident state machine in [evaluate] and its envelope parsing. */
class IncidentPolicyTest {
    private val base = 1_000_000L

    private fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneId.of("UTC")).toEpochSecond()

    private val quiet = PhoneRules(
        quiet = true, startMinute = 22 * 60, endMinute = 7 * 60, zone = "UTC",
    )

    private fun outcomes(events: IncidentBook) = events.history.map { it.outcome }

    private fun envelope(
        now: Long = base,
        ts: Long = base,
        cpu: Double? = 10.0,
        ram: Double? = 30.0,
        disks: Map<String, Double> = mapOf("C" to 40.0),
        muted: Boolean = false,
        noTs: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("version", 1)
        put("now", now)
        if (!noTs) put("ts", ts)
        if (cpu == null) put("cpu", JsonNull) else put("cpu", cpu)
        if (ram == null) put("ram", JsonNull) else put("ram", ram)
        putJsonObject("disks") { disks.forEach { (m, p) -> put(m, p) } }
        putJsonObject("policy") {
            put("cpu", 60.0)
            put("ram", 70.0)
            put("danger", 85.0)
            put("critical", 95.0)
            put("disk", 90.0)
        }
        put("muted", muted)
    }

    private fun levels(events: List<AlertEvent>) = events.map { it.level }
    private fun keys(events: List<AlertEvent>) = events.map { it.key }

    // --- envelope parsing ---

    @Test fun invalidEnvelopesAreRejected() {
        val cases = listOf(
            buildJsonObject { put("now", base); put("ts", base) }, // version missing
            buildJsonObject { put("version", 2); put("now", base); put("ts", base) }, // wrong version
            envelope().let { JsonObject(it - "now") }, // now missing
            envelope().let { JsonObject(it - "policy") }, // policy missing
            envelope().let { JsonObject(it - "muted") }, // muted missing
            envelope().let { JsonObject(it - "disks") }, // disks missing
            envelope(muted = false).let { JsonObject(it + ("muted" to kotlinx.serialization.json.JsonPrimitive("yes"))) }, // wrong muted type
            envelope(cpu = 140.0), // cpu out of range
            envelope(ram = -1.0), // ram out of range
            envelope(disks = mapOf("C" to 101.0)), // disk out of range
        )
        for (bad in cases) {
            val result = runCatching { IncidentPolicy.parse(bad) }
            assertTrue("expected rejection for $bad", result.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun missingMeasurementsParseAsNullAndTsDefaultsToZero() {
        val parsed = IncidentPolicy.parse(envelope(cpu = null, ram = null, noTs = true))
        assertNull(parsed.cpu)
        assertNull(parsed.ram)
        assertEquals(0L, parsed.ts)
    }

    // --- ts gating: missing, stale, repeated samples ---

    @Test fun missingSampleTsEvaluatesNothing() {
        val (book, events) = evaluate(IncidentBook(), envelope(now = base + 999, ts = 0), false)
        assertTrue(events.isEmpty())
        assertTrue(book.active.isEmpty())
        assertEquals(0L, book.lastTs)
    }

    @Test fun repeatedOrOlderSampleIsSkipped() {
        val first = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0), false)
        assertTrue(first.second.isNotEmpty())
        // Same ts again: fully skipped, no repeats, book unchanged.
        val (book2, events2) = evaluate(first.first, envelope(ts = base, cpu = 90.0), false)
        assertTrue(events2.isEmpty())
        assertEquals(first.first, book2)
        // Older ts: also skipped.
        val (book3, events3) = evaluate(book2, envelope(ts = base - 5, cpu = 99.0), false)
        assertTrue(events3.isEmpty())
        assertEquals(book2, book3)
    }

    // --- ONE combined CPU/RAM incident ---

    @Test fun warningBelowHoldEmitsNothingButKeepsIncident() {
        val (book1, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 65.0), false)
        assertTrue(e1.isEmpty())
        assertEquals(setOf(KEY_RESOURCES), book1.active.keys)
        val (book2, e2) = evaluate(book1, envelope(ts = base + 60, cpu = 65.0), false)
        assertTrue(e2.isEmpty())
        assertEquals(AlertLevel.Warning.name, book2.active.getValue(KEY_RESOURCES).level)
    }

    @Test fun warningHeldTwoMinutesAnnouncesThenDedupes() {
        var book = IncidentBook()
        val (b1, e1) = evaluate(book, envelope(ts = base, cpu = 65.0), false)
        assertTrue(e1.isEmpty())
        book = b1
        val (b2, e2) = evaluate(book, envelope(ts = base + 119, cpu = 65.0), false)
        assertTrue(e2.isEmpty())
        book = b2
        val (b3, e3) = evaluate(book, envelope(ts = base + 120, cpu = 65.0), false)
        assertEquals(listOf(AlertLevel.Warning), levels(e3))
        book = b3
        // Repeated samples at the same level: no reminders.
        val (b4, e4) = evaluate(book, envelope(ts = base + 240, cpu = 66.0), false)
        assertTrue(e4.isEmpty())
        assertEquals(setOf(KEY_RESOURCES), b4.active.keys)
    }

    @Test fun dangerAndCriticalNotifyImmediately() {
        val (_, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0), false)
        assertEquals(listOf(AlertLevel.Danger), levels(e1))
        val (_, e2) = evaluate(IncidentBook(), envelope(ts = base, ram = 99.0), false)
        assertEquals(listOf(AlertLevel.Critical), levels(e2))
    }

    @Test fun eitherResourceDrivesCombinedIncident() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 10.0, ram = 90.0), false)
        assertEquals(listOf(AlertLevel.Danger), levels(e1))
        assertTrue(b1.active.containsKey(KEY_RESOURCES))
        // RAM falls healthy while CPU crosses: still one incident, escalation fires once.
        val (b2, e2) = evaluate(b1, envelope(ts = base + 5, cpu = 99.0, ram = 30.0), false)
        assertEquals(listOf(AlertLevel.Critical), levels(e2))
        assertEquals(KEY_RESOURCES, keys(e2).single())
        // Both settle: one recovery for the one incident.
        val (b3, e3) = evaluate(b2, envelope(ts = base + 10, cpu = 40.0, ram = 40.0), false)
        assertTrue(e3.isEmpty())
        val (b4, e4) = evaluate(b3, envelope(ts = base + 250, cpu = 40.0, ram = 40.0), false)
        assertEquals(listOf(AlertLevel.Recovery), levels(e4))
        assertEquals(KEY_RESOURCES, keys(e4).single())
        assertTrue(b4.active.isEmpty())
    }

    @Test fun escalationFromOpenWarningIsImmediate() {
        var book = IncidentBook()
        val (b1, _) = evaluate(book, envelope(ts = base, cpu = 65.0), false)
        book = b1
        val (b2, e2) = evaluate(book, envelope(ts = base + 30, cpu = 90.0), false)
        assertEquals(listOf(AlertLevel.Danger), levels(e2))
        book = b2
        val (b3, e3) = evaluate(book, envelope(ts = base + 40, cpu = 99.0), false)
        assertEquals(listOf(AlertLevel.Critical), levels(e3))
        book = b3
        // Downgrade never re-notifies.
        val (b4, e4) = evaluate(book, envelope(ts = base + 50, cpu = 88.0), false)
        assertTrue(e4.isEmpty())
        assertEquals(AlertLevel.Critical.name, b4.active.getValue(KEY_RESOURCES).level)
    }

    // --- recovery: margin, hold, both readings required ---

    @Test fun recoveryNeedsMarginOnBothReadingsAndHold() {
        var book = IncidentBook()
        val (b1, e1) = evaluate(book, envelope(ts = base, cpu = 90.0), false)
        assertEquals(listOf(AlertLevel.Danger), levels(e1))
        book = b1
        // Inside the 5-point margin under the warning line (58 < 60-5 is false): no timer.
        val (b2, e2) = evaluate(book, envelope(ts = base + 10, cpu = 58.0), false)
        assertTrue(e2.isEmpty())
        assertEquals(setOf(KEY_RESOURCES), b2.active.keys)
        book = b2
        // RAM unhealthy keeps the incident open even though CPU is well below.
        val (b3, e3) = evaluate(book, envelope(ts = base + 20, cpu = 40.0, ram = 78.0), false)
        assertTrue(e3.isEmpty())
        assertEquals(setOf(KEY_RESOURCES), b3.active.keys)
        book = b3
        // Healthy: hold starts, too early to close.
        val (b4, e4) = evaluate(book, envelope(ts = base + 30, cpu = 40.0, ram = 40.0), false)
        assertTrue(e4.isEmpty())
        book = b4
        val (b5, e5) = evaluate(book, envelope(ts = base + 150, cpu = 40.0, ram = 40.0), false)
        assertTrue(e5.isEmpty())
        book = b5
        val (b6, e6) = evaluate(book, envelope(ts = base + 210, cpu = 40.0, ram = 40.0), false)
        assertEquals(listOf(AlertLevel.Recovery), levels(e6))
        assertNull(b6.activeSummary)
        assertTrue(b6.lastSummary!!.contains("recovered"))
    }

    @Test fun dipBeforeFirstWarningRestartsTheWarningHold() {
        var book = IncidentBook()
        // 100 s into a warning hold...
        val (b1, _) = evaluate(book, envelope(ts = base, cpu = 65.0), false)
        book = b1
        val (b2, _) = evaluate(book, envelope(ts = base + 100, cpu = 65.0), false)
        book = b2
        // ...a single healthy-ish (inside margin) sample passes through...
        val (b3, e3) = evaluate(book, envelope(ts = base + 110, cpu = 58.0), false)
        assertTrue(e3.isEmpty())
        book = b3
        val (b4, e4) = evaluate(book, envelope(ts = base + 120, cpu = 65.0), false)
        assertTrue(e4.isEmpty())
        assertEquals(listOf(AlertLevel.Warning), levels(evaluate(b4, envelope(ts = base + 240, cpu = 65.0), false).second))
    }

    // --- missing readings freeze, never recover ---

    @Test fun missingReadingsNeverStartEscalateOrRecover() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = null, ram = null), false)
        assertTrue(e1.isEmpty())
        assertTrue(b1.active.isEmpty())
        var book = b1
        val (b2, e2) = evaluate(book, envelope(ts = base + 1, cpu = 90.0), false)
        assertEquals(listOf(AlertLevel.Danger), levels(e2))
        book = b2
        // cpu missing: frozen, not recovered even far past the recovery hold.
        val (b3, e3) = evaluate(book, envelope(ts = base + 2, cpu = null), false)
        assertTrue(e3.isEmpty())
        assertEquals(setOf(KEY_RESOURCES), b3.active.keys)
        book = b3
        // Fresh readings return, hold runs once, recovery fires.
        val (b4, e4) = evaluate(book, envelope(ts = base + 3, cpu = 40.0), false)
        assertTrue(e4.isEmpty())
        book = b4
        val (b5, e5) = evaluate(book, envelope(ts = base + 250, cpu = 40.0), false)
        assertEquals(listOf(AlertLevel.Recovery), levels(e5))
    }

    // --- disk incidents ---

    @Test fun perDiskCrossingAlertsOnWarningChannelAndRecoversBelowMargin() {
        var book = IncidentBook()
        val (b1, e1) = evaluate(book, envelope(ts = base, disks = mapOf("C" to 92.0)), false)
        assertEquals(listOf(AlertLevel.Warning), levels(e1))
        assertEquals("disk:C", keys(e1).single())
        book = b1
        val (b2, e2) = evaluate(book, envelope(ts = base + 5, disks = mapOf("C" to 92.0)), false)
        assertTrue(e2.isEmpty()) // no reminders
        book = b2
        // 86 is below the 90 limit but inside the 5-point band: still open, no recovery.
        val (b3, e3) = evaluate(book, envelope(ts = base + 10, disks = mapOf("C" to 86.0)), false)
        assertTrue("inside margin band must not recover", e3.isEmpty())
        assertTrue(b3.active.containsKey("disk:C"))
        book = b3
        val (b4, e4) = evaluate(book, envelope(ts = base + 15, disks = mapOf("C" to 60.0)), false)
        assertEquals(listOf(AlertLevel.Recovery), levels(e4))
        assertTrue(b4.active.isEmpty())
        book = b4
        // A fresh incident re-alerts; dedupe is per-incident, not forever.
        val (b5, e5) = evaluate(book, envelope(ts = base + 20, disks = mapOf("C" to 95.0)), false)
        assertEquals(listOf(AlertLevel.Warning), levels(e5))
    }

    @Test fun disksTrackIndependentlyPerMount() {
        val (_, e) = evaluate(IncidentBook(), envelope(ts = base, disks = mapOf("C" to 95.0, "D" to 50.0)), false)
        assertEquals(listOf("disk:C"), keys(e))
    }

    // --- server staleness ---

    @Test fun staleSamplerOpensServerIncidentWithoutClaimingHostDown() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(now = base + 200, ts = base), false)
        assertEquals(listOf(AlertLevel.Critical), levels(e1))
        val text = e1.single().text.lowercase()
        assertTrue("'sample' must be named", "sample" in text)
        assertTrue("never claim the host is down", "down" !in text)
        // Stale envelope does not evaluate resources or disks.
        val (b2, e2) = evaluate(b1, envelope(now = base + 300, ts = base, cpu = 99.0, disks = mapOf("C" to 99.0)), false)
        assertTrue(e2.isEmpty())
        assertNull(b2.active[KEY_RESOURCES])
        assertNull(b2.active["disk:C"])
        assertTrue(b2.active.containsKey(KEY_SERVER))
        val fresh = evaluate(IncidentBook(), envelope(ts = base), false).first
        assertEquals(listOf(AlertLevel.Critical), levels(evaluate(fresh, envelope(now = base + 121, ts = base), false).second))
    }

    @Test fun samplerUnderLimitNeverAlerts() {
        val (_, e) = evaluate(IncidentBook(), envelope(now = base + 120, ts = base), false)
        assertTrue(e.isEmpty())
    }

    @Test fun freshSampleRecoversServerIncident() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(now = base + 200, ts = base), false)
        assertEquals(listOf(AlertLevel.Critical), levels(e1))
        val (b2, e2) = evaluate(b1, envelope(now = base + 210, ts = base + 205), false)
        assertEquals(listOf(AlertLevel.Recovery), levels(e2))
        assertTrue(b2.active.isEmpty())
    }

    // --- muting and post-unmute delivery ---

    @Test fun serverMuteSuppressesOpeningAndRecoveryQuietly() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(now = base + 200, ts = base, muted = true), false)
        assertTrue(e1.isEmpty())
        assertTrue(b1.active.containsKey(KEY_SERVER))
        val (b2, e2) = evaluate(b1, envelope(now = base + 210, ts = base + 205, muted = true), false)
        assertTrue("suppressed opening must not emit orphan recovery", e2.isEmpty())
        assertTrue(b2.active.isEmpty())
    }

    @Test fun localMuteSuppressesNonCriticalButNotCritical() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0), locallyMuted = true)
        assertTrue(e1.isEmpty())
        assertTrue(b1.active.containsKey(KEY_RESOURCES))
        assertEquals(listOf("muted"), outcomes(b1))
        // Repeating the same suppressed decision does not grow history or notify.
        val (b2, e2) = evaluate(b1, envelope(ts = base + 5, cpu = 90.0), locallyMuted = true)
        assertTrue(e2.isEmpty())
        assertEquals(listOf("muted"), outcomes(b2))
        // Unmuting catches up exactly once while the danger persists.
        val (b3, e3) = evaluate(b2, envelope(ts = base + 10, cpu = 90.0), locallyMuted = false)
        assertEquals(listOf(AlertLevel.Danger), levels(e3))
        assertEquals(listOf("muted", "delivered"), outcomes(b3))

        // A critical incident is never silenced by an explicit local mute.
        val (c1, e4) = evaluate(IncidentBook(), envelope(ts = base, cpu = 99.0), locallyMuted = true)
        assertEquals(listOf(AlertLevel.Critical), levels(e4))
        assertEquals(listOf("delivered"), outcomes(c1))
    }

    @Test fun suppressedDeliveriesCatchUpOnceAfterUnmute() {
        // Server incident opened during a full mute window...
        val (b1, _) = evaluate(IncidentBook(), envelope(now = base + 200, ts = base, muted = true), false)
        // ...deliver exactly once on the first unmuted stale sample...
        val (b2, e2) = evaluate(b1, envelope(now = base + 300, ts = base), false)
        assertEquals(listOf(AlertLevel.Critical), levels(e2))
        assertEquals(KEY_SERVER, keys(e2).single())
        // ...and never again while the situation persists.
        val (b3, e3) = evaluate(b2, envelope(now = base + 400, ts = base), false)
        assertTrue(e3.isEmpty())

        // Disk opening suppressed by mute delivers once after unmute.
        val (d1, _) = evaluate(IncidentBook(), envelope(ts = base, disks = mapOf("C" to 95.0), muted = true), false)
        assertTrue(d1.active.getValue("disk:C").announced.not())
        val (d2, d2e) = evaluate(d1, envelope(ts = base + 5, disks = mapOf("C" to 95.0)), false)
        assertEquals(listOf(AlertLevel.Warning), levels(d2e))
        val (d3, d3e) = evaluate(d2, envelope(ts = base + 10, disks = mapOf("C" to 95.0)), false)
        assertTrue(d3e.isEmpty())

        // Resource opening suppressed by mute delivers once after unmute; a suppressed escalation
        // (danger was never delivered, then critical persists past unmute) delivers exactly once.
        val (r1, _) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0, muted = true), false)
        val (r2, r2e) = evaluate(r1, envelope(ts = base + 5, cpu = 99.0, muted = true), false)
        assertTrue(r2e.isEmpty())
        val (r3, r3e) = evaluate(r2, envelope(ts = base + 10, cpu = 99.0), false)
        assertEquals(listOf(AlertLevel.Critical), levels(r3e))
        assertEquals(AlertLevel.Critical.name, r3.active.getValue(KEY_RESOURCES).deliveredLevel)
        val (r4, r4e) = evaluate(r3, envelope(ts = base + 15, cpu = 90.0), false)
        assertTrue("downgrade after catch-up must not notify", r4e.isEmpty())
        // A recovery still fires for the announced incident afterwards.
        val (r5, _) = evaluate(r4, envelope(ts = base + 20, cpu = 40.0), false)
        val (r6, r6e) = evaluate(r5, envelope(ts = base + 250, cpu = 40.0), false)
        assertEquals(listOf(AlertLevel.Recovery), levels(r6e))
    }

    // --- summaries and persistence ---

    @Test fun activeSummaryJoinsOpenIncidentsAndLastSummaryTracksEvents() {
        val (b1, _) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0, disks = mapOf("C" to 95.0)), false)
        val summary = b1.activeSummary
        assertTrue(summary != null && "CPU" in summary && "Disk" in summary)
        assertNull(IncidentBook().activeSummary)
        // lastSummary follows the most recent event and survives unchanged samples.
        val (b2, _) = evaluate(b1, envelope(ts = base + 5, cpu = 90.0, disks = mapOf("C" to 95.0)), false)
        assertEquals(b1.lastSummary, b2.lastSummary)
        assertTrue(b2.lastSummary != null)
    }

    @Test fun booksRoundTripThroughJsonWithTimes() {
        val (b1, _) = evaluate(IncidentBook(), envelope(ts = base, cpu = 99.0, disks = mapOf("C" to 95.0)), false)
        val decoded = decodeIncidentBook(b1.encode())
        assertEquals(b1, decoded)
        val record = decoded.active.getValue(KEY_RESOURCES)
        assertEquals(base, record.since)
        assertEquals(base, record.lastObserved)
        assertEquals(base, record.delivered)
        assertEquals(AlertLevel.Critical.name, record.deliveredLevel)
        // lastTs gating persists across restarts: replays of the same sample do nothing.
        val (b2, e2) = evaluate(decoded, envelope(ts = base, cpu = 90.0), false)
        assertTrue(e2.isEmpty())
        assertEquals(decoded, b2)
    }

    // --- idempotence over repeated samples ---

    @Test fun repeatedFreshSamplesNeverDuplicateEvents() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0, ram = 92.0), false)
        val (b2, e2) = evaluate(b1, envelope(ts = base + 2, cpu = 90.0, ram = 92.0), false)
        val (b3, e3) = evaluate(b2, envelope(ts = base + 4, cpu = 90.0, ram = 92.0), false)
        assertTrue(e1.isNotEmpty())
        assertTrue(e2.isEmpty() && e3.isEmpty())
        assertEquals(b1.active.keys, b2.active.keys)
        assertEquals(b2.lastTs + 2, b3.lastTs)
    }

    // --- server mute authority and critical bypass ---

    @Test fun serverMuteSuppressesCriticalAndCannotBeOverridden() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 99.0, muted = true), false)
        assertTrue(e1.isEmpty())
        assertEquals(listOf("server muted"), outcomes(b1))
        assertEquals(AlertLevel.Critical.name, b1.active.getValue(KEY_RESOURCES).level)
        // Repeated suppressed samples do not grow history, and no local state overrides the server.
        val (b2, e2) = evaluate(b1, envelope(ts = base + 5, cpu = 99.0, muted = true), false)
        assertTrue(e2.isEmpty())
        assertEquals(1, b2.history.size)
        // Once the server stops muting, the still-present incident catches up once.
        val (b3, e3) = evaluate(b2, envelope(ts = base + 10, cpu = 99.0), false)
        assertEquals(listOf(AlertLevel.Critical), levels(e3))
        assertEquals(listOf("server muted", "delivered"), outcomes(b3))
    }

    @Test fun quietHoursSuppressNonCriticalUnlessCriticalBypass() {
        val early = utc(2026, 1, 2, 1, 58)
        val night = utc(2026, 1, 2, 2, 0)
        val noon = utc(2026, 1, 2, 12, 0)
        // Seed the warning before quiet suppression is evaluated, so the full 120 s hold runs.
        val (w0, e0) = evaluate(IncidentBook(), envelope(now = early, ts = early, cpu = 65.0), false, quiet)
        assertTrue(e0.isEmpty())
        assertTrue(w0.history.isEmpty())
        val (w1, e1) = evaluate(w0, envelope(now = night, ts = night, cpu = 65.0), false, quiet)
        assertTrue(e1.isEmpty())
        assertEquals(listOf("suppressed"), outcomes(w1))
        // The warning hold still runs; it is delivered once quiet hours end while still present.
        val (w2, e2) = evaluate(w1, envelope(now = noon, ts = noon, cpu = 65.0), false, quiet)
        assertEquals(listOf(AlertLevel.Warning), levels(e2))
        // Critical bypasses quiet hours by default...
        val (c1, e3) = evaluate(IncidentBook(), envelope(now = night, ts = night, cpu = 99.0), false, quiet)
        assertEquals(listOf(AlertLevel.Critical), levels(e3))
        assertEquals(listOf("delivered"), outcomes(c1))
        // ...and can be disabled independently.
        val noBypass = quiet.copy(criticalBypass = false)
        val (c2, e4) = evaluate(IncidentBook(), envelope(now = night, ts = night, cpu = 99.0), false, noBypass)
        assertTrue(e4.isEmpty())
        assertEquals(listOf("suppressed"), outcomes(c2))
    }

    @Test fun quietWindowBoundariesAreInclusiveAtStartAndExclusiveAtEnd() {
        assertTrue(quiet.quietAt(utc(2026, 1, 2, 22, 0)))
        assertFalse(quiet.quietAt(utc(2026, 1, 2, 21, 59)))
        assertTrue(quiet.quietAt(utc(2026, 1, 3, 6, 59)))
        assertFalse(quiet.quietAt(utc(2026, 1, 3, 7, 0)))
    }

    // --- per-category filtering ---

    @Test fun disabledCategoriesFilterMeasurementsBeforeSeverity() {
        val (cpuOff, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 99.0, ram = 30.0), false, PhoneRules(cpu = false))
        assertTrue(e1.isEmpty())
        assertTrue(cpuOff.active.isEmpty())
        val (ramOff, e2) = evaluate(IncidentBook(), envelope(ts = base, cpu = 10.0, ram = 99.0), false, PhoneRules(ram = false))
        assertTrue(e2.isEmpty())
        assertTrue(ramOff.active.isEmpty())
        val (diskOff, e3) = evaluate(IncidentBook(), envelope(ts = base, disks = mapOf("C" to 99.0)), false, PhoneRules(disk = false))
        assertTrue(e3.isEmpty())
        assertTrue(diskOff.active.isEmpty())
    }

    @Test fun disabledMetricDoesNotFreezeEnabledRecovery() {
        val (open, _) = evaluate(IncidentBook(), envelope(ts = base, cpu = 10.0, ram = 90.0), false)
        assertEquals(AlertLevel.Danger.name, open.active.getValue(KEY_RESOURCES).level)
        // CPU is disabled and unavailable; only the enabled RAM reading decides health.
        val rules = PhoneRules(cpu = false)
        val (b1, e1) = evaluate(open, envelope(ts = base + 5, cpu = null, ram = 40.0), false, rules)
        assertTrue(e1.isEmpty())
        val (b2, e2) = evaluate(b1, envelope(ts = base + 190, cpu = null, ram = 40.0), false, rules)
        assertEquals(listOf(AlertLevel.Recovery), levels(e2))
    }

    // --- bounded, sanitized notification history ---

    @Test fun historyRecordsSanitizedDeliveryAndRecovery() {
        val (b1, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0, ram = 90.0), false)
        assertEquals(listOf(AlertLevel.Danger), levels(e1))
        val entry = b1.history.single()
        assertEquals(base, entry.time)
        assertEquals("CPU/RAM", entry.metric)
        assertEquals(AlertLevel.Danger, entry.level)
        assertEquals("delivered", entry.outcome)
        // A CPU-driven incident names only CPU.
        val (b2, _) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0, ram = 20.0), false)
        assertEquals("CPU", b2.history.single().metric)
        // Recovery is recorded as a clear, and history stays chronological.
        val (b3, _) = evaluate(b1, envelope(ts = base + 5, cpu = 40.0, ram = 40.0), false)
        val (b4, e4) = evaluate(b3, envelope(ts = base + 200, cpu = 40.0, ram = 40.0), false)
        assertEquals(listOf(AlertLevel.Recovery), levels(e4))
        assertEquals(AlertLevel.Recovery, b4.history.last().level)
        assertEquals("delivered", b4.history.last().outcome)
        assertEquals(b4.history.map { it.time }.sorted(), b4.history.map { it.time })
    }

    @Test fun historyIsBoundedChronologicalAndHasNoMounts() {
        val mounts = (0 until 60).associate { "M$it" to 95.0 }
        val (book, events) = evaluate(IncidentBook(), envelope(ts = base, disks = mounts), false)
        assertEquals(60, events.size)
        assertEquals(HISTORY_LIMIT, book.history.size)
        assertEquals(book.history.map { it.time }.sorted(), book.history.map { it.time })
        assertTrue(book.history.all { it.metric == "Disk" })
        assertTrue(book.history.none { entry -> mounts.keys.any { it in entry.metric } })
    }

    // --- actual post result and process-death persistence ---

    @Test fun failedPostIsRecordedAsBlockedAndNotRetried() {
        var calls = 0
        val (b1, e1) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0), false,
            post = { calls++; false })
        assertTrue(e1.isEmpty())
        assertEquals(1, calls)
        assertNull(b1.active.getValue(KEY_RESOURCES).deliveredLevel)
        assertNull(b1.lastEventLevel)
        assertEquals(listOf("android blocked"), outcomes(b1))
        // The same level is not retried on every sample.
        val (b2, e2) = evaluate(b1, envelope(ts = base + 5, cpu = 90.0), false,
            post = { calls++; true })
        assertTrue(e2.isEmpty())
        assertEquals(1, calls)
        assertEquals(listOf("android blocked"), outcomes(b2))
        // An escalation is a new decision and can deliver.
        val (b3, e3) = evaluate(b2, envelope(ts = base + 10, cpu = 99.0), false,
            post = { calls++; true })
        assertEquals(listOf(AlertLevel.Critical), levels(e3))
        assertEquals(2, calls)
        assertEquals(listOf("android blocked", "delivered"), outcomes(b3))
    }

    @Test fun successfulPostsReturnEventsAndAlreadyDeliveredLevelsIgnoreQuietHours() {
        val day = utc(2026, 1, 3, 12, 0)
        val night = utc(2026, 1, 3, 23, 0)
        val posted = mutableListOf<AlertEvent>()
        val (b1, e1) = evaluate(IncidentBook(), envelope(now = day, ts = day, cpu = 90.0), false, quiet,
            post = { posted += it; true })
        assertEquals(1, e1.size)
        assertEquals(posted, e1)
        assertEquals(listOf("delivered"), outcomes(b1))
        assertEquals(AlertLevel.Danger.name, b1.active.getValue(KEY_RESOURCES).decidedLevel)
        // Entering quiet hours with an unchanged, already-delivered level is not a new decision.
        val (b2, e2) = evaluate(b1, envelope(now = night, ts = night, cpu = 90.0), false, quiet)
        assertTrue(e2.isEmpty())
        assertEquals(listOf("delivered"), outcomes(b2))
    }

    @Test fun historyAndDedupeSurviveProcessDeath() {
        val early = utc(2026, 1, 2, 1, 58)
        val night = utc(2026, 1, 2, 2, 0)
        val noon = utc(2026, 1, 2, 12, 0)
        // Seed the warning at night-120 so the 120 s hold is served by the quiet sample.
        val (seed, seedEvents) = evaluate(IncidentBook(), envelope(now = early, ts = early, cpu = 65.0), false, quiet)
        assertTrue(seedEvents.isEmpty())
        val (b1, e1) = evaluate(seed, envelope(now = night, ts = night, cpu = 65.0), false, quiet)
        assertTrue(e1.isEmpty())
        assertEquals(listOf("suppressed"), outcomes(b1))
        // A restarted process must not duplicate the suppressed decision.
        val revived = decodeIncidentBook(b1.encode())
        val (b2, e2) = evaluate(revived, envelope(now = night + 60, ts = night + 60, cpu = 65.0), false, quiet)
        assertTrue(e2.isEmpty())
        assertEquals(listOf("suppressed"), outcomes(b2))
        // Catch-up after quiet hours still happens once.
        val again = decodeIncidentBook(b2.encode())
        val (b3, e3) = evaluate(again, envelope(now = noon, ts = noon, cpu = 65.0), false, quiet)
        assertEquals(listOf(AlertLevel.Warning), levels(e3))
        assertEquals(listOf("suppressed", "delivered"), outcomes(b3))

        // A failed post and its dedupe marker also survive a restart.
        var calls = 0
        val (a1, _) = evaluate(IncidentBook(), envelope(ts = base, cpu = 90.0), false,
            post = { calls++; false })
        assertEquals(1, calls)
        val restarted = decodeIncidentBook(a1.encode())
        val (a2, e4) = evaluate(restarted, envelope(ts = base + 5, cpu = 90.0), false,
            post = { calls++; true })
        assertTrue(e4.isEmpty())
        assertEquals(1, calls)
        assertEquals(listOf("android blocked"), outcomes(a2))
    }
}

private operator fun JsonObject.minus(key: String): Map<String, kotlinx.serialization.json.JsonElement> =
    filterKeys { it != key }

private operator fun JsonObject.plus(pair: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject =
    JsonObject(toMap() + pair)
