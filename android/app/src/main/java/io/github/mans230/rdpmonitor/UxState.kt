package io.github.mans230.rdpmonitor

import java.text.DateFormat
import java.util.Date

enum class RootBack { System, Tools, Overview }
fun rootBack(hasDetail: Boolean, destination: Destination): RootBack = when {
    hasDetail -> RootBack.Tools
    destination != Destination.Overview -> RootBack.Overview
    else -> RootBack.System
}
fun AppState.sessionEnded() = copy(connected = false, administration = false, readingsStale = true, review = null, connectPending = false,
    message = "Your session ended. Sign in again to resume live readings.")

/** The exact wall-clock time of the last reading, so a stale banner never hides its age. */
fun readingTimestamp(capturedAt: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(capturedAt))

/**
 * A cached reading is only ever called cached; a live session whose newest fetch failed is called
 * interrupted. Both name the timestamp instead of presenting old numbers as current.
 */
fun staleReadingNotice(connected: Boolean, fromCache: Boolean, capturedAt: Long): String {
    val at = readingTimestamp(capturedAt)
    return if (fromCache) "Disconnected · cached reading. Last reading at $at."
    else if (!connected) "Disconnected \u00b7 last reading. Last reading at $at."
    else "Connection interrupted · current reading is stale. Last reading at $at."
}
