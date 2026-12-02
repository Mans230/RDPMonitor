package io.github.mans230.rdpmonitor.alerting

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.content.ContextCompat
import io.github.mans230.rdpmonitor.core.model.AppSession
import io.github.mans230.rdpmonitor.core.model.DataResult
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.UUID

internal enum class CheckResult { Disabled, Checked, Failed }
internal data class PhoneAlertState(val enabled: String?, val server: String?, val book: IncidentBook,
    val checked: Long, val mutedUntil: Long, val message: String?)

/** Single process, one explicit server subscription. No credentials in alert storage, intents or WorkData. */
internal object PhoneAlerts {
    private val api = PanelApi()
    private val polls = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("phone_alerts", Context.MODE_PRIVATE)
    fun enabledId(c: Context): String? = prefs(c).getString("enabled", null)
    private fun book(p: SharedPreferences) = p.getString("book", null)?.let { json.decodeFromString<IncidentBook>(it) } ?: IncidentBook()
    private fun session(store: DeviceStore, profile: ServerProfile) = store.session(profile.id)?.takeIf {
        it.profileId == profile.id && it.origin == profile.origin && it.expiresAt > System.currentTimeMillis()
    }

    @Synchronized fun state(c: Context, profile: ServerProfile?, owner: String? = DeviceStore(c).accountOwner()): PhoneAlertState {
        val p = prefs(c)
        if (owner == null || owner != p.getString("owner", null) || profile == null)
            return PhoneAlertState(null, null, IncidentBook(), 0, 0, null)
        val mine = profile.id == p.getString("id", null) && profile.origin == p.getString("origin", null)
        return PhoneAlertState(enabledId(c), p.getString("name", null), if (mine) book(p) else IncidentBook(),
            if (mine) p.getLong("checked", 0) else 0, if (mine) p.getLong("mute", 0) else 0,
            if (mine) p.getString("message", null) else null)
    }

    @Synchronized fun enable(c: Context, profile: ServerProfile): String? {
        val store = DeviceStore(c)
        val owner = store.accountOwner() ?: return "Sign in to enable alerts."
        if (profile !in store.profiles() || session(store, profile) == null) return "Reconnect this server first."
        if (!AlertNotifications.allowed(c)) return "Allow RDPMonitor notifications in Android settings."
        val p = prefs(c)
        val editor = p.edit()
        if (owner != p.getString("owner", null) || profile.id != p.getString("id", null) || profile.origin != p.getString("origin", null)) {
            if (enabledId(c) != null) disable(c)
            AlertNotifications.clear(c, null)
            editor.clear()
        }
        editor.putString("owner", owner).putString("id", profile.id).putString("name", profile.name)
            .putString("origin", profile.origin).putString("generation", UUID.randomUUID().toString())
            .putString("enabled", profile.id).apply()
        AlertNotifications.channels(c)
        AlertWork.schedule(c)
        try { ContextCompat.startForegroundService(c, Intent(c, LiveAlertService::class.java)) }
        catch (_: IllegalStateException) { return "Live checks are unavailable. Periodic checks remain enabled." }
        catch (_: SecurityException) { return "Android did not allow live checks. Periodic checks remain enabled." }
        return null
    }

    @Synchronized fun disable(c: Context) {
        val id = enabledId(c) ?: return
        prefs(c).edit().remove("enabled").remove("generation").remove("mute").apply()
        c.stopService(Intent(c, LiveAlertService::class.java)); AlertWork.cancel(c)
        AlertNotifications.clear(c, id)
    }

    /** Called at the local session-removal boundary, including account sign-out and profile removal. */
    @Synchronized fun sessionEnding(c: Context, id: String?) {
        val p = prefs(c)
        if (id != null && id != p.getString("id", null)) {
            AlertNotifications.clear(c, id)
            return
        }
        disable(c)
        p.edit().clear().apply()
        AlertNotifications.clear(c, id)
    }

    @Synchronized fun mute(c: Context, profile: ServerProfile, hours: Int) {
        require(hours in setOf(0, 1, 8, 24))
        if (enabledId(c) == profile.id && notificationTarget(c, profile.id) == profile)
            prefs(c).edit().putLong("mute", if (hours == 0) 0 else System.currentTimeMillis() + hours * 3_600_000L).apply()
    }

    fun notificationTarget(c: Context, id: String?): ServerProfile? {
        val store = DeviceStore(c)
        if (id == null || store.accountOwner() == null) return null
        return store.profiles().find { it.id == id }?.takeIf { session(store, it) != null }
    }

    private data class Target(val generation: String, val profile: ServerProfile, val session: AppSession)
    @Synchronized private fun target(c: Context): Target? {
        val p = prefs(c)
        val id = enabledId(c) ?: return null
        val store = DeviceStore(c)
        val profile = store.profiles().find { it.id == id && it.origin == p.getString("origin", null) }
        val current = profile?.let { session(store, it) }
        if (profile == null || current == null || store.accountOwner() != p.getString("owner", null) || !AlertNotifications.allowed(c)) {
            sessionEnding(c, id); return null
        }
        return Target(p.getString("generation", null) ?: return null, profile, current)
    }

    suspend fun check(c: Context): CheckResult = withContext(Dispatchers.IO) {
        polls.withLock {
            val requested = target(c) ?: return@withLock CheckResult.Disabled
            val result = api.document(requested.profile, requested.session, "/api/stats?view=alert-status")
            currentCoroutineContext().ensureActive()
            synchronized(this@PhoneAlerts) {
                // Disable, logout, server switch or session replacement during I/O wins over the reply.
                if (target(c) != requested) return@synchronized if (enabledId(c) == null) CheckResult.Disabled else CheckResult.Checked
                if (result == DataResult.SignInRequired) {
                    sessionEnding(c, requested.profile.id); return@synchronized CheckResult.Disabled
                }
                val p = prefs(c)
                val now = System.currentTimeMillis()
                val edit = p.edit().putLong("checked", now)
                val status = (result as? DataResult.Ready)?.value as? JsonObject
                if (status == null || "version" !in status) {
                    edit.putString("message", if (status == null) "Check failed. Verify the private connection and server alert policy."
                        else "Update the private panel to support phone alert status.").apply()
                    return@synchronized CheckResult.Failed
                }
                val (next, events) = try { evaluate(book(p), status, p.getLong("mute", 0) > now) }
                    catch (_: IllegalArgumentException) {
                        edit.putString("message", "Invalid alert status. No incidents changed.").apply()
                        return@synchronized CheckResult.Failed
                    }
                AlertNotifications.channels(c)
                var channelBlocked = false
                for (event in events) if (!AlertNotifications.post(c, requested.profile, event)) channelBlocked = true
                edit.putString("book", json.encodeToString(next))
                    .putString("message", if (channelBlocked) "Android blocked an incident notification. Check channel settings." else null)
                    .apply()
                CheckResult.Checked
            }
        }
    }
}
