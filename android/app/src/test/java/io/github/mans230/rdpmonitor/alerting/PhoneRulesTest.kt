package io.github.mans230.rdpmonitor.alerting

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class PhoneRulesTest {
    private fun PhoneRules.at(instant: String) = quietAt(Instant.parse(instant).epochSecond)

    @Test fun overnightWindowUsesSavedZoneNotPhoneOrUtcOffset() {
        val rules = PhoneRules(quiet = true, zone = "America/New_York")
        assertFalse(rules.at("2026-07-02T01:59:59Z")) // 21:59 EDT
        assertTrue(rules.at("2026-07-02T02:00:00Z"))
        assertTrue(rules.at("2026-07-02T10:59:59Z"))
        assertFalse(rules.at("2026-07-02T11:00:00Z"))
        assertFalse(rules.at("2026-12-02T02:00:00Z")) // 21:00 EST
        assertTrue(rules.at("2026-12-02T03:00:00Z"))
        assertFalse(rules.copy(quiet = false).at("2026-12-02T03:00:00Z"))
    }

    @Test fun repeatedAutumnHourUsesLocalWallTimeBothTimes() {
        val rules = PhoneRules(quiet = true, zone = "America/New_York", startMinute = 60, endMinute = 90)
        assertTrue(rules.at("2026-11-01T05:00:00Z"))
        assertFalse(rules.at("2026-11-01T05:30:00Z"))
        assertTrue(rules.at("2026-11-01T06:00:00Z"))
        assertFalse(rules.at("2026-11-01T06:30:00Z"))
    }

    @Test fun acceptsOnlyMinutePrecisionOn24HourClock() {
        assertEquals(0, clockMinute("00:00"))
        assertEquals(1439, clockMinute("23:59"))
        for (bad in listOf("24:00", "07:60", "8:00", "09:01:00", "+1:00", "1::00")) assertNull(clockMinute(bad))
        assertThrows(IllegalArgumentException::class.java) { PhoneRules(startMinute = 60, endMinute = 60) }
    }
}
