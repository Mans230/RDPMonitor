package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.NetworkAdapter
import io.github.mans230.rdpmonitor.core.model.NetworkStatus
import io.github.mans230.rdpmonitor.core.model.NetworkTelemetry
import io.github.mans230.rdpmonitor.core.network.NetworkProbeFailure
import io.github.mans230.rdpmonitor.core.network.NetworkProbeFailureKind
import io.github.mans230.rdpmonitor.feature.bandwidth.MaxNetworkIncidents
import io.github.mans230.rdpmonitor.feature.bandwidth.NetworkHealth
import io.github.mans230.rdpmonitor.feature.bandwidth.NetworkHealthState
import io.github.mans230.rdpmonitor.feature.bandwidth.NetworkIncidentCause
import io.github.mans230.rdpmonitor.feature.bandwidth.asProblem
import io.github.mans230.rdpmonitor.feature.bandwidth.networkDurationLabel
import io.github.mans230.rdpmonitor.feature.bandwidth.networkHealthPaused
import io.github.mans230.rdpmonitor.feature.bandwidth.networkHealthProblem
import io.github.mans230.rdpmonitor.feature.bandwidth.networkHealthSuccess
import io.github.mans230.rdpmonitor.feature.bandwidth.networkPollDelayMillis
import io.github.mans230.rdpmonitor.feature.bandwidth.networkSampleProblem
import org.junit.Assert.*
import org.junit.Test

class NetworkHealthTest {
    private fun failure(kind: NetworkProbeFailureKind, evidence: String, status: Int? = null) =
        NetworkProbeFailure(kind, status, evidence)

    @Test fun transportEvidenceMapsToTheCauseItActuallySupports() {
        assertEquals(NetworkIncidentCause.NetworkUnreachable,
            failure(NetworkProbeFailureKind.Dns, "DNS lookup failed").asProblem().cause)
        assertEquals(NetworkIncidentCause.ServerDown,
            failure(NetworkProbeFailureKind.Connect, "Connection failed: Connection refused").asProblem().cause)
        assertEquals(NetworkIncidentCause.NetworkUnreachable,
            failure(NetworkProbeFailureKind.Connect, "Connection failed: Network is unreachable").asProblem().cause)
        assertEquals(NetworkIncidentCause.Unknown,
            failure(NetworkProbeFailureKind.Timeout, "Request timed out").asProblem().cause)
        assertEquals(NetworkIncidentCause.AuthExpired,
            failure(NetworkProbeFailureKind.AuthExpired, "HTTP 401 sign-in expired", 401).asProblem().cause)
        assertEquals(NetworkIncidentCause.ServerDown,
            failure(NetworkProbeFailureKind.ServerError, "HTTP 500 server error", 500).asProblem().cause)
        assertEquals(NetworkIncidentCause.RelayPanelSlow,
            failure(NetworkProbeFailureKind.Busy, "HTTP 503 panel busy", 503).asProblem().cause)
    }

    @Test fun reachableButStaleOrLinkDownSamplesBecomeIncidentsWithTheirEvidence() {
        val stale = NetworkTelemetry(1_000_000, 1_025_000, NetworkStatus.Stale, emptyList())
        val staleProblem = networkSampleProblem(stale, null)!!
        assertEquals(NetworkIncidentCause.RelayPanelSlow, staleProblem.cause)
        assertEquals(true, staleProblem.serverReachable)
        assertTrue(staleProblem.evidence.contains("25 s old"))

        val downAdapters = listOf(NetworkAdapter("eth0", 0.0, 0.0, up = false),
            NetworkAdapter("wifi", null, null, up = false))
        val linkProblem = networkSampleProblem(NetworkTelemetry(1_000, 1_000, NetworkStatus.Measured, emptyList()),
            downAdapters)!!
        assertEquals(NetworkIncidentCause.NetworkUnreachable, linkProblem.cause)
        assertTrue(linkProblem.evidence.contains("all 2"))
    }

    @Test fun oneFailedPollIsDegradedAndRepeatedEvidenceBecomesDown() {
        val live = networkHealthSuccess(NetworkHealth(), 1_000, "Samples arriving.")
        assertEquals(NetworkHealthState.Live, live.state)
        assertEquals(1_000L, live.lastSuccessAt)

        val first = networkHealthProblem(live, 2_000,
            failure(NetworkProbeFailureKind.Dns, "DNS lookup failed").asProblem(), 1)
        assertEquals(NetworkHealthState.Degraded, first.state)
        val incident = first.incidents.single()
        assertTrue(incident.isOpen)
        assertEquals(2_000L, incident.startedAt)
        assertEquals(NetworkIncidentCause.NetworkUnreachable, incident.cause)

        val down = (2..3).fold(first) { health, count ->
            networkHealthProblem(health, 2_000L + count * 1_000,
                failure(NetworkProbeFailureKind.Dns, "DNS lookup failed").asProblem(), count)
        }
        assertEquals(NetworkHealthState.Down, down.state)
        assertEquals(2_000L, down.since)
        assertEquals(1, down.incidents.count { it.isOpen })
    }

    @Test fun betterEvidenceRelabelsOneOpenIncidentInsteadOfSplittingIt() {
        val live = networkHealthSuccess(NetworkHealth(), 1_000, null)
        val first = networkHealthProblem(live, 2_000,
            failure(NetworkProbeFailureKind.Timeout, "Request timed out").asProblem(), 1)
        assertEquals(NetworkIncidentCause.Unknown, first.incidents.single().cause)

        val dns = networkHealthProblem(first, 3_000,
            failure(NetworkProbeFailureKind.Dns, "DNS lookup failed").asProblem(), 2)
        assertEquals(1, dns.incidents.count { it.isOpen })
        assertEquals(2_000L, dns.incidents.single().startedAt)
        assertEquals(NetworkIncidentCause.NetworkUnreachable, dns.incidents.single().cause)
        assertEquals("DNS lookup failed", dns.incidents.single().evidence)

        val refused = networkHealthProblem(dns, 4_000,
            failure(NetworkProbeFailureKind.Connect, "Connection failed: Connection refused").asProblem(), 3)
        assertEquals(NetworkHealthState.Down, refused.state)
        assertEquals(1, refused.incidents.count { it.isOpen })
        assertEquals(2_000L, refused.incidents.single().startedAt)
        assertEquals(NetworkIncidentCause.ServerDown, refused.incidents.single().cause)
        assertEquals(true, refused.incidents.single().serverReachable)
    }

    @Test fun recoveryClosesTheIncidentAndKeepsItsDurationAndCause() {
        val first = networkHealthProblem(NetworkHealth(lastSuccessAt = 1_000), 2_000,
            failure(NetworkProbeFailureKind.Connect, "Connection refused").asProblem(), 1)
        val recovered = networkHealthSuccess(first, 12_000, "Samples arriving.")
        assertEquals(NetworkHealthState.Live, recovered.state)
        val incident = recovered.incidents.single()
        assertEquals(12_000L, incident.endedAt!!)
        assertEquals(10L, incident.durationSeconds(12_000))
        assertEquals(NetworkIncidentCause.ServerDown, incident.cause)
    }

    @Test fun backgroundPauseIsRecordedAsItsOwnCauseAndResumeClosesIt() {
        val live = networkHealthSuccess(NetworkHealth(), 1_000, null)
        val paused = networkHealthPaused(live, 5_000)
        assertEquals(NetworkHealthState.Paused, paused.state)
        assertEquals(NetworkIncidentCause.AppPaused, paused.incidents.single().cause)
        val resumed = networkHealthSuccess(paused, 8_000, "Samples arriving.")
        assertEquals(NetworkHealthState.Live, resumed.state)
        assertEquals(3L, resumed.incidents.single().durationSeconds(8_000))
    }

    @Test fun aFailureAfterResumeDoesNotBorrowThePausedCause() {
        val live = networkHealthSuccess(NetworkHealth(), 1_000, null)
        val paused = networkHealthPaused(live, 5_000)
        val failed = networkHealthProblem(paused, 8_000,
            failure(NetworkProbeFailureKind.Dns, "DNS lookup failed").asProblem(), 1)
        assertEquals(NetworkHealthState.Degraded, failed.state)
        assertEquals(8_000L, failed.since)
        val pausedIncident = failed.incidents.first { it.cause == NetworkIncidentCause.AppPaused }
        assertEquals(8_000L, pausedIncident.endedAt!!)
        val outage = failed.incidents.first { it.isOpen }
        assertEquals(NetworkIncidentCause.NetworkUnreachable, outage.cause)
        assertEquals(8_000L, outage.startedAt)
    }

    @Test fun incidentListIsBoundedAndDurationsUseWholeSeconds() {
        var health = NetworkHealth()
        repeat(MaxNetworkIncidents + 3) { index ->
            health = networkHealthProblem(health, index * 10_000L,
                failure(NetworkProbeFailureKind.Timeout, "Request timed out").asProblem(), 3)
            health = networkHealthSuccess(health, index * 10_000L + 2_000, null)
        }
        assertEquals(MaxNetworkIncidents, health.incidents.size)
        assertEquals("1 s", networkDurationLabel(1))
        assertEquals("2 min 5 s", networkDurationLabel(125))
        assertEquals("0 s", networkDurationLabel(0))
        assertEquals(1_000L, networkPollDelayMillis(0))
        assertEquals(700L, networkPollDelayMillis(300))
        assertEquals(0L, networkPollDelayMillis(1_500))
    }
}
