package io.github.mans230.rdpmonitor.surface

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.service.quicksettings.TileService
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.core.storage.SnapshotStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

internal data class SurfaceSummary(val server: String, val metrics: String, val status: String, val lastReading: String, val setup: Boolean)

internal const val STALE_AFTER_MILLIS = 120_000L

internal fun surfaceSummary(profile: ServerProfile?, snapshot: Snapshot?, now: Long): SurfaceSummary {
    if (profile == null || snapshot == null) return SurfaceSummary("Set up a server", "Open RDPMonitor to connect", "No cached reading", "", true)
    fun percent(value: Double?): String = value?.takeIf { it.isFinite() && it in 0.0..100.0 }?.let { "${it.roundToInt()}%" } ?: "—"
    val disk = snapshot.disks.mapNotNull { it.usedPercent?.takeIf { n -> n.isFinite() && n in 0.0..100.0 } }.maxOrNull()
    val stale = snapshot.capturedAt <= 0 || now < snapshot.capturedAt || now - snapshot.capturedAt >= STALE_AFTER_MILLIS
    val time = if (snapshot.capturedAt > 0) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(snapshot.capturedAt)) else "Unknown"
    return SurfaceSummary(profile.name, "CPU ${percent(snapshot.cpu)} · RAM ${percent(snapshot.ram)} · Disk ${percent(disk)}",
        if (stale) "Stale · connection unknown" else "Cached · connection unknown", "Last reading: $time", false)
}

/** Only the selected profile ID is persisted; owner-scoped cache and profiles remain authoritative. */
internal object SurfaceCache {
    private fun key(owner: String): String = MessageDigest.getInstance("SHA-256")
        .digest(owner.toByteArray()).joinToString("") { "%02x".format(it) }

    fun select(context: Context, profile: ServerProfile?) {
        val owner = DeviceStore(context).accountOwner() ?: run { refresh(context); return }
        val editor = context.getSharedPreferences("surface_selection", Context.MODE_PRIVATE).edit()
        if (profile == null) editor.remove(key(owner)) else editor.putString(key(owner), profile.id)
        editor.apply()
        refresh(context)
    }

    suspend fun load(context: Context): SurfaceSummary = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (app.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return@withContext surfaceSummary(null, null, 0)
        runCatching {
            val store = DeviceStore(app)
            val owner = store.accountOwner() ?: return@runCatching surfaceSummary(null, null, 0)
            val prefs = app.getSharedPreferences("surface_selection", Context.MODE_PRIVATE)
            val id = prefs.getString(key(owner), null)
            val profile = store.profiles().firstOrNull { it.id == id }
            val snapshot = profile?.let { SnapshotStore(app).load(it) }
            if (store.accountOwner() != owner || prefs.getString(key(owner), null) != id) surfaceSummary(null, null, 0)
            else surfaceSummary(profile, snapshot, System.currentTimeMillis())
        }.getOrElse { surfaceSummary(null, null, 0) }
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        val component = ComponentName(app, ServerWidget::class.java)
        val ids = AppWidgetManager.getInstance(app).getAppWidgetIds(component)
        if (ids.isNotEmpty()) app.sendBroadcast(Intent(app, ServerWidget::class.java)
            .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE).putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids))
        runCatching { TileService.requestListeningState(app, ComponentName(app, ServerTileService::class.java)) }
    }
}

internal object SurfaceLaunch {
    const val COMPONENT = "io.github.mans230.rdpmonitor.surface.SurfaceOverview"
    const val ACTION = "io.github.mans230.rdpmonitor.OPEN_SURFACE_OVERVIEW"
    fun intent(context: Context): Intent = Intent(ACTION).setClassName(context, COMPONENT)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}
