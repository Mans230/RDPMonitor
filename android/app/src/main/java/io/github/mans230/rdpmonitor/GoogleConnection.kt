package io.github.mans230.rdpmonitor

import android.content.Context
import android.content.SharedPreferences

internal const val GOOGLE_RECEIPT_LIMIT = 50
private const val RECEIPTS = "receipts"
private const val DATA_SAVER = "data_saver"

private fun settings(context: Context) =
    context.getSharedPreferences("google_connection", Context.MODE_PRIVATE)

internal fun googleDataSaver(context: Context): Boolean =
    settings(context).all[DATA_SAVER] == true

internal fun saveGoogleDataSaver(context: Context, enabled: Boolean) {
    settings(context).edit().putBoolean(DATA_SAVER, enabled).apply()
}

internal fun googleConnectionQuality(latencyMs: Long?): String = when {
    latencyMs == null || latencyMs < 0 -> "No response time available"
    latencyMs < 300 -> "Fast · $latencyMs ms"
    latencyMs < 1000 -> "Moderate · $latencyMs ms"
    else -> "Slow · $latencyMs ms"
}

internal data class GoogleReceipt(val kind: String, val at: Long)

internal fun googleReceiptPreferences(context: Context): SharedPreferences =
    context.getSharedPreferences("google_notification_history", Context.MODE_PRIVATE)

private fun receipt(kind: String?, at: Long?): GoogleReceipt? {
    if (kind == null || (kind != "opened" && kind != "resolved")) return null
    if (at == null || at !in 1..253402300799L) return null
    return GoogleReceipt(kind, at)
}

// One atomic value. The first line is the existing one-way session tag. Subsequent
// lines contain only an allowlisted transition and the phone's Unix receipt time.
internal fun googleNotifications(context: Context, binding: String): List<GoogleReceipt> {
    val raw = googleReceiptPreferences(context).all[RECEIPTS] as? String ?: return emptyList()
    if (raw.length > 2048 || !raw.startsWith("$binding\n")) return emptyList()
    return raw.lineSequence().drop(1).take(GOOGLE_RECEIPT_LIMIT).mapNotNull { line ->
        receipt(line.substringBefore(':'), line.substringAfter(':').toLongOrNull())
    }.toList()
}

// Called inside the push service's notification lock. Preserve distinct pushes in the same second.
internal fun recordGoogleNotification(context: Context, binding: String, kind: String?, at: Long) {
    val latest = receipt(kind, at) ?: return
    if (!binding.matches(Regex("[A-Za-z0-9_-]{43}"))) return
    val previous = googleNotifications(context, binding).take(GOOGLE_RECEIPT_LIMIT - 1)
    val raw = (listOf(latest) + previous).joinToString("\n", prefix = "$binding\n") { "${it.kind}:${it.at}" }
    googleReceiptPreferences(context).edit().putString(RECEIPTS, raw).apply()
}

internal fun clearGoogleNotifications(context: Context) {
    googleReceiptPreferences(context).edit().remove(RECEIPTS).apply()
}

internal fun googleDeliveryStatus(delivery: String?): String = when (delivery) {
    "accepted" -> "Accepted by push provider"
    "partial" -> "Some pushes failed"
    "failed" -> "Push failed"
    "unconfigured" -> "Push unavailable on server"
    "no_devices" -> "No registered devices"
    "suppressed" -> "Notification suppressed"
    "maintenance" -> "Deferred for maintenance"
    "expired" -> "Notification expired"
    "snoozed" -> "Alerts snoozed"
    "resumed" -> "Alerts resumed"
    "sending" -> "Sending"
    "pending" -> "Pending"
    else -> "Status unavailable"
}
