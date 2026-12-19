package io.github.mans230.rdpmonitor

import org.junit.Assert.*
import org.junit.Test

/** Pure pacing rules used by RdpViewModel; no Android or network involved. */
class PollingPolicyTest {
    @Test fun retriesBackOffFromFiveSecondsToACeilingOfSixty() {
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L, 60_000L),
            (0..6).map(::retryDelayMillis))
        assertEquals(5_000L, retryDelayMillis(-4))
        // A success resets the loop's attempt counter, so the schedule starts over.
        assertEquals(5_000L, retryDelayMillis(0))
    }

    @Test fun healthyPollingKeepsLivePagesAtTwoSecondsAndOthersAtFive() {
        assertEquals(2_000L, pollDelayMillis(livePage = true))
        assertEquals(5_000L, pollDelayMillis(livePage = false))
        assertEquals(setOf(Destination.Overview, Destination.Activity, Destination.Bandwidth, Destination.Disk), LIVE_POLL_PAGES)
        assertFalse(Destination.More in LIVE_POLL_PAGES)
        assertFalse(Destination.Files in LIVE_POLL_PAGES)
    }

    @Test fun historyIsRequestedOncePerMinuteInsteadOfOnEveryPoll() {
        val fetchedAt = mutableListOf<Long>()
        var last = 0L
        var tracked: String? = null
        for (now in 0L..180_000L step 2_000L) {
            if (historyRefreshDue("profile", tracked, last, now, inFlight = false)) {
                fetchedAt.add(now)
                tracked = "profile"
                last = now
            }
        }
        assertEquals(listOf(0L, 60_000L, 120_000L, 180_000L), fetchedAt)
    }

    @Test fun historyIsNotDuplicatedInFlightOrAfterAProfileSwitch() {
        assertFalse(historyRefreshDue("profile", "profile", 0L, 1_000L, inFlight = true))
        assertFalse(historyRefreshDue("profile", "profile", 0L, 59_999L, inFlight = false))
        assertTrue(historyRefreshDue("profile", "profile", 0L, 60_000L, inFlight = false))
        assertTrue("A new profile starts with a fresh history request",
            historyRefreshDue("other", "profile", 0L, 1_000L, inFlight = false))
    }
}
