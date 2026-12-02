package io.github.mans230.rdpmonitor.alerting

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId

/** Wall-clock minutes in a fixed named zone, not a cached UTC offset or the current handset zone. */
@Serializable
internal data class PhoneRules(
    val cpu: Boolean = true,
    val ram: Boolean = true,
    val disk: Boolean = true,
    val quiet: Boolean = false,
    val startMinute: Int = 22 * 60,
    val endMinute: Int = 7 * 60,
    val zone: String = "UTC",
    val criticalBypass: Boolean = true,
) {
    init {
        require(startMinute in 0..1439 && endMinute in 0..1439 && startMinute != endMinute)
    }
    private val timeZone by lazy { ZoneId.of(zone) }

    fun quietAt(epochSeconds: Long): Boolean {
        if (!quiet) return false
        val time = Instant.ofEpochSecond(epochSeconds).atZone(timeZone)
        val minute = time.hour * 60 + time.minute
        return if (startMinute < endMinute) minute in startMinute until endMinute
            else minute >= startMinute || minute < endMinute
    }
}

internal fun clockMinute(text: String): Int? {
    if (text.length != 5 || text[2] != ':' || text.any { it != ':' && it !in '0'..'9' }) return null
    val hour = text.substring(0, 2).toIntOrNull() ?: return null
    val minute = text.substring(3).toIntOrNull() ?: return null
    return if (hour in 0..23 && minute in 0..59) hour * 60 + minute else null
}

internal fun clockLabel(minute: Int) = "%02d:%02d".format(java.util.Locale.ROOT, minute / 60, minute % 60)
