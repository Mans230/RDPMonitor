package io.github.mans230.rdpmonitor

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class GooglePrivacyTest {
    private val now = 1_700_000_000L

    @Test fun everyPauseRevokesAccessAndLateBiometricSuccessCannotUnlock() {
        val grant = GooglePrivacyGrant()
        grant.resume(deviceUnlocked = true)
        assertFalse(grant.visible)
        grant.complete(success = false, legacyCredential = false)
        assertFalse(grant.visible)
        grant.complete(success = true, legacyCredential = false)
        assertTrue(grant.visible)
        grant.pause()
        assertFalse(grant.visible)
        assertFalse(grant.complete(success = true, legacyCredential = false))
        grant.resume(deviceUnlocked = true)
        assertFalse(grant.visible)
    }

    @Test fun legacyCredentialRequiresSuccessfulResultAndAnUnlockedForeground() {
        val grant = GooglePrivacyGrant()
        grant.complete(success = true, legacyCredential = true)
        assertFalse(grant.visible)
        grant.resume(deviceUnlocked = false)
        assertFalse(grant.visible)
        grant.pause()
        grant.complete(success = true, legacyCredential = true)
        grant.resume(deviceUnlocked = true)
        assertTrue(grant.visible)
        grant.pause()
        grant.resume(deviceUnlocked = true)
        assertFalse(grant.visible)
    }

    @Test fun onlyNumericAggregatesFromTheHealthResponseAreCached() {
        val body = healthFixture().replace("\"name\":\"Office\"", """
            "name":"Office","policy":{"group":"Private","alias":"Machine","tags":["sensitive"]},
            "insights":{"detail":"never store this"}
        """.trimIndent())
        val data = requireNotNull(googleOfflineReading(body, now))
        assertEquals(GoogleOfflineReading(now, 2, 1, 1, 0, 0, 1L, 0, 43, 98), data)
        val encoded = Json.encodeToString(data)
        assertEquals(setOf("at", "total", "online", "waiting", "delayed", "offline", "open",
            "cpu", "ram", "disk"), Json.parseToJsonElement(encoded).jsonObject.keys)
        listOf(remoteVm, "local", "Office", "Build", "Private", "Machine", "sensitive",
            "never store this", "Disk full", "Disk alert").forEach { assertFalse(encoded.contains(it)) }
        assertEquals(data, Json.decodeFromString<GoogleOfflineReading>(encoded))
    }

    @Test fun staleMachinesNeverContributeToThePeakAndMissingIsDifferentFromZero() {
        val body = healthFixture().replace("\"online\"", "\"stale\"")
            .replace("\"waiting\"", "\"offline\"")
        assertEquals(GoogleOfflineReading(now, 2, 0, 0, 1, 1, 1L, null, null, null),
            googleOfflineReading(body, now))
        val many = healthFixture().replace("\"open_count\":1", "\"open_count\":2147483647")
            .replace("\"open_count\":0", "\"open_count\":2")
        assertEquals(2_147_483_649L, requireNotNull(googleOfflineReading(many, now)).open)
    }

    @Test fun expirationUsesTheReportTimestampAndRejectsFutureOrInconsistentData() {
        val data = requireNotNull(googleOfflineReading(healthFixture(), now + GOOGLE_OFFLINE_TTL - 1))
        assertNull(googleOfflineReading(healthFixture(), now - 1))
        assertNull(googleOfflineReading(healthFixture(), now + GOOGLE_OFFLINE_TTL))
        assertNull(googleOfflineReading("{}", now))
        assertNull(googleOfflineReading(" ".repeat(1_048_577), now))
        assertFalse(data.copy(total = 0).validAt(now))
        assertFalse(data.copy(open = -1).validAt(now))
        assertFalse(data.copy(cpu = 101).validAt(now))
        assertFalse(data.copy(at = 0).validAt(now))
    }

    @Test fun widgetShowsNothingOnLockMissingSessionOrExpiry() {
        val data = requireNotNull(googleOfflineReading(healthFixture(), now))
        assertEquals(data, googleWidgetReading(data, locked = false, now = now))
        assertNull(googleWidgetReading(null, locked = false, now = now))
        assertNull(googleWidgetReading(data, locked = true, now = now))
        assertNull(googleWidgetReading(data, locked = false, now = now + GOOGLE_OFFLINE_TTL))
        assertNull(googleWidgetReading(data, locked = false, now = now - 1))
    }
}
