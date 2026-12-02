package io.github.mans230.rdpmonitor.feature.more

import kotlinx.serialization.json.*

/** Reported automatic-ban duration; zero means the ban does not expire. */
fun banDuration(minutes: Long?): String = when {
    minutes == null -> "Unavailable"
    minutes == 0L -> "Permanent"
    minutes == 1L -> "1 minute"
    minutes < 60 -> "$minutes minutes"
    minutes == 60L -> "1 hour"
    minutes % 60 == 0L -> "${minutes / 60} hours"
    else -> "${minutes / 60} hr ${minutes % 60} min"
}

/** A ban expiry is an epoch second count, an ISO timestamp, or reported text. */
fun banExpiry(value: JsonElement?): String =
    if ((value as? JsonPrimitive)?.doubleOrNull != null) deviceTimestamp(value) else windowsLogon(value)

/**
 * Compact automatic-ban policy taken from the reported /api/rdp object. Null when the server does
 * not report the object, so the page never guesses a policy from raw keys.
 */
fun failedLoginCard(rdp: JsonObject): DetailCard? {
    val policy = rdp["failed_login_policy"].obj() ?: return null
    val bans = policy["automatic_bans"].rows()
    val fields = mutableListOf(
        DetailField("Automatic bans", yesNo(policy.flag("enabled"))),
        DetailField("Failed sign-ins before a ban", policy.count("attempts")?.toString() ?: "Unavailable"),
        DetailField("Attempt window (minutes)", policy.count("window_minutes")?.toString() ?: "Unavailable"),
        DetailField("Automatic ban duration", banDuration(policy.count("ban_minutes"))),
        DetailField("Active automatic bans", bans?.let { if (it.isEmpty()) "None active" else it.size.toString() } ?: "Unavailable"))
    bans.orEmpty().take(5).forEach { ban ->
        fields += DetailField("Active ban", "${shown(ban.text("ip"))} · ends ${banExpiry(ban["expires_at"])}")
    }
    return DetailCard("Failed-login protection", fields,
        "Reported policy for automatically banned addresses. Manually blocked addresses are listed separately.")
}
