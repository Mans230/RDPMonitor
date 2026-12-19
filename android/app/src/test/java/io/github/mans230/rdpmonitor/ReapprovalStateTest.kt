package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.data.DemoData
import org.junit.Assert.*
import org.junit.Test

class ReapprovalStateTest {
    private val profile = ServerProfile(id = "a", name = "Work", origin = "https://work.fixture.ts.net")
    private val monitoring = AppState(selected = profile, profiles = listOf(profile), connected = true,
        administration = false, snapshot = DemoData.snapshot(), requestedScope = "administration", connectionScreen = true)

    @Test fun requestingAdministrationKeepsMonitoringWithoutGrantingNewPermissions() {
        val pending = monitoring.startingConnection(profile, listOf(profile), reapproval = true)
        assertEquals(monitoring.snapshot, pending.snapshot)
        assertTrue(pending.connected)
        assertFalse(pending.administration)
        assertTrue(pending.connectionScreen)
        assertEquals("administration", pending.requestedScope)
    }

    @Test fun aDifferentServerOrOriginNeverReceivesThePreviousServersReadingsOrGrant() {
        listOf(profile.copy(id = "b"), profile.copy(origin = "https://other.fixture.ts.net")).forEach { other ->
            val pending = monitoring.copy(administration = true).startingConnection(other, listOf(other), reapproval = true)
            assertNull(pending.snapshot)
            assertFalse(pending.connected)
            assertFalse(pending.administration)
        }
        assertNull(monitoring.startingConnection(profile, listOf(profile), reapproval = false).snapshot)
        assertNull(monitoring.copy(demo = true).startingConnection(profile, listOf(profile), reapproval = true).snapshot)
    }
}
