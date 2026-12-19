package io.github.mans230.rdpmonitor

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.ui.theme.Muted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.roundToInt

internal const val GOOGLE_OFFLINE_TTL = 24 * 60 * 60L
private val changes = MutableStateFlow(0L)

// The only persisted payload. Never serialize GoogleHealth itself, identifiers or free text.
@Serializable
internal data class GoogleOfflineReading(
    val at: Long, val total: Int, val online: Int, val waiting: Int, val delayed: Int,
    val offline: Int, val open: Long, val cpu: Int?, val ram: Int?, val disk: Int?
) {
    fun validAt(now: Long): Boolean =
        at in 1..now && now - at < GOOGLE_OFFLINE_TTL &&
            listOf(online, waiting, delayed, offline).all { it >= 0 } &&
            online.toLong() + waiting + delayed + offline == total.toLong() && open >= 0 &&
            listOfNotNull(cpu, ram, disk).all { online > 0 && it in 0..100 }

    fun date(): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
        .format(Instant.ofEpochSecond(at).atZone(ZoneId.systemDefault()))
}

internal fun googleOfflineReading(body: String, now: Long): GoogleOfflineReading? = runCatching {
    require(body.length <= 1_048_576)
    googleOfflineReading(decodeGoogleHealth(body), now)
}.getOrNull()

private fun googleOfflineReading(health: GoogleHealth, now: Long): GoogleOfflineReading? {
    val machines = health.machines.values
    fun count(status: Contact) = machines.count { it.contact == status }
    fun peak(read: (HealthVm) -> Double?) = machines.mapNotNull(read).maxOrNull()?.roundToInt()
    return GoogleOfflineReading(
        health.now, machines.size, count(Contact.ONLINE), count(Contact.WAITING),
        count(Contact.STALE) + count(Contact.LOCAL_STALE), count(Contact.OFFLINE),
        machines.sumOf { it.openCount.toLong() }, peak { it.cpu }, peak { it.ram }, peak { it.disk }
    ).takeIf { it.validAt(now) }
}

// Call only under googleDataLock after matching the active session.
private fun cachedReading(store: DeviceStore, token: String, now: Long): GoogleOfflineReading? {
    val raw = store.googleSnapshot(token) ?: return null
    val snapshot = runCatching { Json.decodeFromString<GoogleOfflineReading>(raw) }.getOrNull()
    if (snapshot?.validAt(now) == true) return snapshot
    store.clearGoogleSnapshot()
    return null
}

// All cache, session replacement and widget publication operations share one IO-side monitor.
internal fun readGoogleOffline(store: DeviceStore, token: String, now: Long): GoogleOfflineReading? =
    synchronized(DeviceStore.googleDataLock) {
        if (token.isBlank() || token != store.googleAccess()) return null
        cachedReading(store, token, now)
    }

internal fun readGoogleWidgetSnapshot(context: Context): GoogleOfflineReading? =
    synchronized(DeviceStore.googleDataLock) {
        if (widgetLocked(context)) return null
        val store = DeviceStore(context)
        val token = store.googleAccess()?.takeIf { it.isNotBlank() } ?: return null
        cachedReading(store, token, Instant.now().epochSecond)
    }

/** Call on IO after a successful /google/health response. Cache failures never fail a live refresh. */
internal fun saveGoogleOffline(context: Context, token: String, health: GoogleHealth) {
    if (token.isBlank()) return
    runCatching {
        val reading = googleOfflineReading(health, Instant.now().epochSecond) ?: return
        synchronized(DeviceStore.googleDataLock) {
            val store = DeviceStore(context)
            if (store.googleAccess() != token) return
            val now = Instant.now().epochSecond
            if (!reading.validAt(now)) return
            val previous = cachedReading(store, token, now)
            if (previous != null && previous.at > reading.at) return
            if (reading != previous) {
                store.saveGoogleSnapshot(token, Json.encodeToString(reading))
                changes.update { it + 1 }
            }
            updateGoogleWidget(context, reading)
        }
    }
}

/** Redact first, including on offline logout. The device's lock preference survives sign-out. */
internal fun clearGoogleOffline(context: Context) {
    synchronized(DeviceStore.googleDataLock) {
        updateGoogleWidget(context, null)
        DeviceStore(context).clearGoogleSnapshot()
        changes.update { it + 1 }
    }
}

@Composable
internal fun GoogleOfflineSummary(token: String) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var snapshot by remember(token) { mutableStateOf<GoogleOfflineReading?>(null) }
    LaunchedEffect(token, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                changes.collectLatest {
                    snapshot = withContext(Dispatchers.IO) {
                        readGoogleOffline(DeviceStore(context), token, Instant.now().epochSecond)
                    }
                    val reading = snapshot ?: return@collectLatest
                    delay((reading.at + GOOGLE_OFFLINE_TTL) * 1000 - System.currentTimeMillis())
                    snapshot = null
                }
            } finally {
                snapshot = null
            }
        }
    }

    val data = snapshot?.takeIf { it.validAt(Instant.now().epochSecond) }
    if (data == null) {
        Text("No offline reading from the last 24 hours. Open Fleet health while connected to save one.",
            style = MaterialTheme.typography.bodyMedium, color = Muted)
        return
    }
    fun percent(value: Int?) = value?.let { "$it%" } ?: "—"
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Offline snapshot · ${data.date()}", style = MaterialTheme.typography.titleMedium)
        Text("${data.online} of ${data.total} online · ${data.open} open incidents")
        Text("${data.offline} offline · ${data.delayed} delayed · ${data.waiting} waiting")
        Text("Highest usage across online VMs", color = Muted)
        Text("CPU ${percent(data.cpu)}   RAM ${percent(data.ram)}   Disk ${percent(data.disk)}")
        Text("Saved for 24 hours. Readings are historical.", color = Muted,
            style = MaterialTheme.typography.bodySmall)
    }
}
