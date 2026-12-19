package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.data.DemoData
import org.junit.Assert.*
import org.junit.Test

/** Pure state rules for snapshot refreshes; no Android or network involved. */
class ApprovalRefreshStateTest {
    private val profile = ServerProfile(id = "work", name = "Work", origin = "https://work.fixture.ts.net")
    private val sample = DemoData.snapshot().copy(capturedAt = 1_790_000_000_000L)

    @Test fun monitoringRefreshKeepsPendingAdministrationApprovalOpenWithoutGrantingAdministration() {
        val pending = AppState(profiles = listOf(profile), selected = profile, connected = true,
            snapshot = DemoData.snapshot(), requestedScope = "administration", connectionScreen = true,
            connectPending = true, pairingCode = "ABCD-1234", pairingUrl = "https://work.fixture.ts.net/approve",
            pairingExpiresAt = 1_234L, message = "Waiting for approval.")
        val refreshed = pending.applyingSnapshot(profile.id, "monitoring:read", sample, 2_000L)
        assertEquals("ABCD-1234", refreshed.pairingCode)
        assertEquals("https://work.fixture.ts.net/approve", refreshed.pairingUrl)
        assertEquals(1_234L, refreshed.pairingExpiresAt)
        assertEquals("administration", refreshed.requestedScope)
        assertTrue(refreshed.connectionScreen)
        assertTrue(refreshed.connectPending)
        assertEquals("Waiting for approval.", refreshed.message)
        assertFalse(refreshed.administration)
        assertTrue(refreshed.connected)
        assertEquals(sample, refreshed.snapshot)
        assertEquals(2_000L, refreshed.readingsAt)
    }

    @Test fun refreshStillClosesAConnectionScreenWaitingOnlyForReadings() {
        val connecting = AppState(selected = profile, connectionScreen = true, connectPending = true, message = "old")
        val refreshed = connecting.applyingSnapshot(profile.id, "administration", sample, 2_000L)
        assertFalse(refreshed.connectionScreen)
        assertFalse(refreshed.connectPending)
        assertNull(refreshed.message)
        assertTrue(refreshed.connected)
        assertTrue(refreshed.administration)
    }

    @Test fun expiryMessageSurvivesMonitoringRefreshAfterApprovalIsNoLongerPending() {
        val expired = AppState(selected = profile, connectionScreen = true, connectPending = false,
            message = "Approval expired. Connect again.")
        val refreshed = expired.applyingSnapshot(profile.id, "monitoring:read", sample, 2_000L)
        assertTrue(refreshed.connectionScreen)
        assertEquals("Approval expired. Connect again.", refreshed.message)
        assertFalse(refreshed.administration)
    }

    @Test fun refreshForAnotherProfileOrDemoChangesNothing() {
        val pending = AppState(selected = profile, connectionScreen = true, pairingUrl = "https://work.fixture.ts.net/approve")
        assertSame(pending, pending.applyingSnapshot("other", "monitoring:read", sample, 2_000L))
        val demo = pending.copy(demo = true)
        assertSame(demo, demo.applyingSnapshot(profile.id, "monitoring:read", sample, 2_000L))
    }
}
