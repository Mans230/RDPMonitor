package io.github.mans230.rdpmonitor.feature.bandwidth

import io.github.mans230.rdpmonitor.core.model.NetworkAdapter
import io.github.mans230.rdpmonitor.core.model.NetworkStatus
import io.github.mans230.rdpmonitor.core.model.NetworkTelemetry
import io.github.mans230.rdpmonitor.core.network.NetworkProbeFailure
import io.github.mans230.rdpmonitor.core.network.NetworkProbeFailureKind

internal const val MaxNetworkIncidents = 8

/** A rate older than this is history, not the current rate. */
internal const val MaxLiveSampleAgeSeconds = 5L

enum class NetworkHealthState { Unknown, Live, Degraded, Down, Paused }

enum class NetworkIncidentCause(val label: String) {
    NetworkUnreachable("Network unreachable"),
    ServerDown("Server down"),
    AuthExpired("Sign-in expired"),
    RelayPanelSlow("Panel or relay slow"),
    AppPaused("App paused"),
    Unknown("Unknown"),
}

data class NetworkIncident(
    val startedAt: Long,
    val endedAt: Long? = null,
    val cause: NetworkIncidentCause,
    val evidence: String,
    val serverReachable: Boolean? = null,
) {
    fun durationSeconds(nowMillis: Long): Long = ((endedAt ?: nowMillis) - startedAt).coerceAtLeast(0L) / 1_000
    val isOpen get() = endedAt == null
}

data class NetworkHealth(
    val state: NetworkHealthState = NetworkHealthState.Unknown,
    val since: Long = 0,
    val lastSuccessAt: Long = 0,
    val detail: String = "Waiting for the first network sample.",
    val incidents: List<NetworkIncident> = emptyList(),
)

internal data class NetworkProblem(val cause: NetworkIncidentCause, val evidence: String, val serverReachable: Boolean?)

internal fun NetworkProbeFailure.asProblem(): NetworkProblem = when (kind) {
    NetworkProbeFailureKind.Dns ->
        NetworkProblem(NetworkIncidentCause.NetworkUnreachable, evidence, serverReachable = false)
    NetworkProbeFailureKind.Connect -> {
        val lower = evidence.lowercase()
        val cause = when {
            "refused" in lower -> NetworkIncidentCause.ServerDown
            "unreachable" in lower || "no route" in lower -> NetworkIncidentCause.NetworkUnreachable
            else -> NetworkIncidentCause.Unknown
        }
        NetworkProblem(cause, evidence, serverReachable = cause == NetworkIncidentCause.ServerDown)
    }
    NetworkProbeFailureKind.AuthExpired ->
        NetworkProblem(NetworkIncidentCause.AuthExpired, evidence, serverReachable = true)
    NetworkProbeFailureKind.ServerError ->
        NetworkProblem(NetworkIncidentCause.ServerDown, evidence, serverReachable = true)
    NetworkProbeFailureKind.Busy ->
        NetworkProblem(NetworkIncidentCause.RelayPanelSlow, evidence, serverReachable = true)
    NetworkProbeFailureKind.Timeout ->
        NetworkProblem(NetworkIncidentCause.Unknown, evidence, serverReachable = null)
    NetworkProbeFailureKind.Tls ->
        NetworkProblem(NetworkIncidentCause.Unknown, evidence, serverReachable = null)
    NetworkProbeFailureKind.Unknown ->
        NetworkProblem(NetworkIncidentCause.Unknown, evidence, serverReachable = null)
}

/**
 * A successful HTTP response can still carry a stopped sampler. Only states with actual evidence become incidents;
 * measurement resets stay degraded detail so they are not mislabelled as a link outage.
 */
internal fun networkSampleProblem(telemetry: NetworkTelemetry, adapters: List<NetworkAdapter>?): NetworkProblem? {
    if (adapters != null && adapters.isNotEmpty() && adapters.all { it.up == false })
        return NetworkProblem(NetworkIncidentCause.NetworkUnreachable,
            "Server reachable · all ${adapters.size} reported interfaces are down", serverReachable = true)
    return when (telemetry.status) {
        NetworkStatus.Stale -> {
            val age = telemetry.sampledAt?.let { sampled ->
                ((telemetry.asOf ?: sampled) - sampled).coerceAtLeast(0L) / 1_000
            }
            NetworkProblem(NetworkIncidentCause.RelayPanelSlow,
                "Server reachable · network sample ${age?.let { "$it s old" } ?: "delayed"}", serverReachable = true)
        }
        else -> null
    }
}

/** Non-outage measurement states still deserve an honest explanation instead of a stale-looking rate. */
internal fun networkSampleDetail(telemetry: NetworkTelemetry): String? = when (telemetry.status) {
    NetworkStatus.WarmingUp -> "Waiting for two consecutive counter readings."
    NetworkStatus.SamplingGap -> "Waiting for a new interval after a sampling gap."
    NetworkStatus.AdaptersChanged -> "Network adapters changed. Measuring again."
    NetworkStatus.CounterReset -> "Network counters reset. Measuring again."
    NetworkStatus.ClockChanged -> "The server clock changed. Measuring again."
    NetworkStatus.Unavailable -> "Network counters are unavailable on this server."
    NetworkStatus.Stale -> "The server's network samples are delayed."
    NetworkStatus.Measured -> null
}

internal fun networkHealthSuccess(previous: NetworkHealth, nowMillis: Long, detail: String?,
                                  degraded: Boolean = false): NetworkHealth {
    val open = previous.incidents.firstOrNull { it.isOpen }
    val incidents = (listOfNotNull(open?.copy(endedAt = nowMillis)) +
        previous.incidents.filter { it !== open }).take(MaxNetworkIncidents)
    val state = if (degraded) NetworkHealthState.Degraded else NetworkHealthState.Live
    return previous.copy(
        state = state,
        since = if (previous.state == state) previous.since else nowMillis,
        lastSuccessAt = nowMillis,
        detail = detail ?: "Samples arriving once per second.",
        incidents = incidents,
    )
}

internal fun networkHealthProblem(previous: NetworkHealth, nowMillis: Long, problem: NetworkProblem,
                                  consecutiveFailures: Int): NetworkHealth {
    val priorOpen = previous.incidents.firstOrNull { it.isOpen }
    val pausedIncident = priorOpen?.takeIf {
        it.cause == NetworkIncidentCause.AppPaused && previous.state == NetworkHealthState.Paused
    }
    val baseIncidents = if (pausedIncident == null) previous.incidents
    else listOf(pausedIncident.copy(endedAt = nowMillis)) + previous.incidents.filter { it !== pausedIncident }
    val open = if (pausedIncident == null) priorOpen else null
    val startedAt = open?.startedAt ?: nowMillis
    val incident = open?.copy(cause = problem.cause, evidence = problem.evidence,
        serverReachable = problem.serverReachable)
        ?: NetworkIncident(startedAt, cause = problem.cause,
            evidence = problem.evidence, serverReachable = problem.serverReachable)
    val down = consecutiveFailures >= 3 || (previous.lastSuccessAt > 0 && nowMillis - previous.lastSuccessAt >= 10_000)
    val state = if (down) NetworkHealthState.Down else NetworkHealthState.Degraded
    val since = when {
        state == NetworkHealthState.Down && previous.state == NetworkHealthState.Down -> previous.since
        state == NetworkHealthState.Down -> startedAt
        previous.state == state -> previous.since
        else -> nowMillis
    }
    return previous.copy(
        state = state,
        since = since,
        detail = problem.evidence,
        incidents = if (open == null) (listOf(incident) + baseIncidents).take(MaxNetworkIncidents)
        else (listOf(incident) + baseIncidents.filter { it !== open }).take(MaxNetworkIncidents),
    )
}

internal fun networkHealthUnsupported(previous: NetworkHealth, nowMillis: Long, detail: String): NetworkHealth =
    previous.copy(state = NetworkHealthState.Degraded, since = nowMillis, detail = detail)

internal fun networkHealthPaused(previous: NetworkHealth, nowMillis: Long): NetworkHealth {
    if (previous.incidents.any { it.isOpen }) {
        return previous.copy(state = NetworkHealthState.Paused, since = nowMillis,
            detail = "App paused; outage detection is suspended.")
    }
    val incident = NetworkIncident(
        startedAt = nowMillis,
        cause = NetworkIncidentCause.AppPaused,
        evidence = "App moved to the background; network polling stopped.",
        serverReachable = null,
    )
    return previous.copy(state = NetworkHealthState.Paused, since = nowMillis,
        detail = "App paused; network polling stopped.",
        incidents = (listOf(incident) + previous.incidents).take(MaxNetworkIncidents))
}

internal fun networkDurationLabel(seconds: Long): String = when {
    seconds <= 0 -> "0 s"
    seconds == 1L -> "1 s"
    seconds < 60 -> "$seconds s"
    seconds < 3_600 -> "${seconds / 60} min ${seconds % 60} s"
    else -> "${seconds / 3_600} hr ${(seconds % 3_600) / 60} min"
}

/** Remaining distance to the next 1 Hz poll, never negative and never faster than the server sampler. */
internal fun networkPollDelayMillis(elapsedMillis: Long): Long = (1_000L - elapsedMillis).coerceAtLeast(0L)
