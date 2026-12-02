package io.github.mans230.rdpmonitor.feature.fleet

import io.github.mans230.rdpmonitor.core.model.AppSession
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.storage.CachedDisk
import io.github.mans230.rdpmonitor.core.storage.CachedSnapshot
import io.github.mans230.rdpmonitor.readingTimestamp

internal const val FLEET_STALE_MILLIS = 30_000L

internal data class FleetReading(
    val cpu: Double?, val ram: Double?, val disks: List<CachedDisk>, val capturedAt: Long,
)

internal data class FleetAlerts(val active: String?, val lastIncident: String?, val mutedUntil: Long)

internal data class FleetCardData(
    val profile: ServerProfile,
    val sessionExpiresAt: Long? = null,
    val reading: FleetReading? = null,
    val alerts: FleetAlerts? = null,
) {
    fun signedInAt(now: Long): Boolean = sessionExpiresAt?.let { it > now } == true

    fun nextChangeAfter(now: Long): Long = minOf(
        sessionExpiresAt?.takeIf { it > now } ?: Long.MAX_VALUE,
        reading?.let { it.capturedAt + FLEET_STALE_MILLIS }?.takeIf { it > now } ?: Long.MAX_VALUE,
        alerts?.mutedUntil?.takeIf { it > now } ?: Long.MAX_VALUE,
    )
}

private val fleetOrder = compareBy<ServerProfile, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
    .thenBy { it.origin }.thenBy { it.id }

internal fun fleetCards(
    profiles: List<ServerProfile>,
    now: Long,
    sessionFor: (ServerProfile) -> AppSession?,
    snapshotFor: (ServerProfile) -> CachedSnapshot?,
    alertsFor: (ServerProfile) -> FleetAlerts?,
): List<FleetCardData> = profiles.sortedWith(fleetOrder).map { profile ->
    val session = sessionFor(profile)?.takeIf {
        it.profileId == profile.id && it.origin == profile.origin && it.expiresAt > now &&
            (it.scope == "monitoring:read" || it.scope == "administration")
    } ?: return@map FleetCardData(profile)
    val snapshot = snapshotFor(profile)
    FleetCardData(profile, session.expiresAt,
        snapshot?.let { FleetReading(it.cpu, it.ram, it.disks, it.capturedAt) }, alertsFor(profile))
}

internal fun fleetReadingLabel(reading: FleetReading, now: Long, unreachable: Boolean): String {
    val label = if (unreachable || now - reading.capturedAt >= FLEET_STALE_MILLIS) "Stale cached reading" else "Cached reading"
    return "$label · Last reading: ${readingTimestamp(reading.capturedAt)}"
}
