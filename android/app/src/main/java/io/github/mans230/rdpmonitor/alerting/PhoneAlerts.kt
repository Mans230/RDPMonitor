package io.github.mans230.rdpmonitor.alerting

import android.app.NotificationManager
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import java.util.Calendar
import java.util.UUID

internal enum class CheckResult { Disabled, Checked, Failed }

@Serializable
internal enum class AlertMonitoring { Pending, Active, Unsupported, Unavailable, SignInRequired }

internal data class PhoneAlertState(
    val enabled: String?,
    val server: String?,
    val book: IncidentBook,
    val checked: Long,
    val mutedUntil: Long,
    val message: String?,
    val enabledIds: Set<String> = emptySet(),
    val monitoring: AlertMonitoring = AlertMonitoring.Pending,
)

/** Quiet hours are local wall-clock time, inclusive start and exclusive end. */
internal data class PhoneQuietHours(val enabled: Boolean = false, val startMinute: Int = 22 * 60, val endMinute: Int = 7 * 60) {
    fun includes(minuteOfDay: Int): Boolean {
        if (!enabled || startMinute == endMinute) return false
        return if (startMinute < endMinute) minuteOfDay in startMinute until endMinute
        else minuteOfDay >= startMinute || minuteOfDay < endMinute
    }
}

@Serializable
private data class AlertSubscription(
    val profileId: String,
    val name: String,
    val origin: String,
    val owner: String?,
    val generation: String,
    val book: IncidentBook = IncidentBook(),
    val checked: Long = 0,
    val mutedUntil: Long = 0,
    val message: String? = null,
    val monitoring: AlertMonitoring = AlertMonitoring.Pending,
)

/** One process, one subscription per saved server. No credentials in alert storage or intents. */
internal object PhoneAlerts {
    private val api = PanelApi()
    private val polls = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("phone_alerts", Context.MODE_PRIVATE)
    fun enabledId(c: Context): String? = readSubscriptions(c).keys.firstOrNull()
    fun enabledIds(c: Context): Set<String> = readSubscriptions(c).keys
    fun anyEnabled(c: Context): Boolean = readSubscriptions(c).isNotEmpty()

    fun serverEnabled(c: Context, profile: ServerProfile): Boolean = readSubscriptions(c).containsKey(profile.id)
    fun setServerEnabled(c: Context, profile: ServerProfile, enabled: Boolean): String? =
        if (enabled) enable(c, profile) else { disable(c, profile); null }

    private fun book(p: SharedPreferences) = p.getString("book", null)?.let { runCatching { json.decodeFromString<IncidentBook>(it) }.getOrNull() } ?: IncidentBook()
    private fun session(store: DeviceStore, profile: ServerProfile, fresh: Boolean = true) = store.session(profile.id)?.takeIf {
        it.profileId == profile.id && it.origin == profile.origin &&
            (!fresh || it.expiresAt > System.currentTimeMillis())
    }

    @Synchronized private fun readSubscriptions(c: Context): MutableMap<String, AlertSubscription> {
        val p = prefs(c)
        p.getString("subscriptions", null)?.let { raw ->
            return runCatching { json.decodeFromString<Map<String, AlertSubscription>>(raw).toMutableMap() }
                .getOrElse { mutableMapOf() }
        }
        // Migrate the single-server storage written by the previous phone-alert build.
        val id = p.getString("enabled", null) ?: return mutableMapOf()
        val legacy = AlertSubscription(
            profileId = id,
            name = p.getString("name", null) ?: id,
            origin = p.getString("origin", null).orEmpty(),
            owner = p.getString("owner", null),
            generation = p.getString("generation", null) ?: UUID.randomUUID().toString(),
            book = book(p),
            checked = p.getLong("checked", 0),
            mutedUntil = p.getLong("mute", 0),
            message = p.getString("message", null),
        )
        val map = mutableMapOf(id to legacy)
        writeSubscriptions(p, map)
        return map
    }

    private fun writeSubscriptions(p: SharedPreferences, map: Map<String, AlertSubscription>) {
        p.edit().putString("subscriptions", json.encodeToString(map)).apply()
    }

    @Synchronized private fun mutate(c: Context, transform: (MutableMap<String, AlertSubscription>) -> Unit) {
        val map = readSubscriptions(c)
        transform(map)
        writeSubscriptions(prefs(c), map)
        removeLegacyIfEmpty(c, map)
    }

    private fun removeLegacyIfEmpty(c: Context, map: Map<String, AlertSubscription>) {
        val p = prefs(c)
        if (map.isEmpty()) {
            p.edit().remove("enabled").remove("id").remove("name").remove("origin").remove("generation")
                .remove("book").remove("checked").remove("mute").remove("message").remove("owner").apply()
        } else {
            val first = map.values.first()
            p.edit().putString("enabled", first.profileId).putString("id", first.profileId)
                .putString("name", first.name).putString("origin", first.origin)
                .putString("generation", first.generation).putString("owner", first.owner)
                .putString("book", json.encodeToString(first.book)).putLong("checked", first.checked)
                .putLong("mute", first.mutedUntil).putString("message", first.message).apply()
        }
    }

    @Synchronized fun state(c: Context, profile: ServerProfile?): PhoneAlertState {
        val subs = readSubscriptions(c)
        if (profile == null) return PhoneAlertState(null, null, IncidentBook(), 0, 0, null, subs.keys)
        val sub = subs[profile.id]?.takeIf { it.origin == profile.origin }
        return PhoneAlertState(
            enabled = subs.keys.firstOrNull(), server = sub?.name ?: subs.values.firstOrNull()?.name,
            book = sub?.book ?: IncidentBook(), checked = sub?.checked ?: 0,
            mutedUntil = sub?.mutedUntil ?: 0,
            message = sub?.message, enabledIds = subs.keys, monitoring = sub?.monitoring ?: AlertMonitoring.Pending,
        )
    }

    @Synchronized fun enable(c: Context, profile: ServerProfile): String? {
        val store = DeviceStore(c)
        val owner = store.accountOwner() ?: return "Sign in to enable alerts."
        if (profile !in store.profiles() || session(store, profile, fresh = false) == null) return "Reconnect this server first."
        if (!AlertNotifications.allowed(c)) return "Allow RDPMonitor notifications in Android settings."
        val existing = readSubscriptions(c)[profile.id]
        val sub = AlertSubscription(
            profileId = profile.id, name = profile.name, origin = profile.origin, owner = owner,
            generation = existing?.generation ?: UUID.randomUUID().toString(),
            book = existing?.book ?: IncidentBook(), checked = existing?.checked ?: 0,
            mutedUntil = existing?.mutedUntil ?: 0, message = "Verifying server alert support. Incidents are not being evaluated yet.",
        )
        mutate(c) { it[profile.id] = sub }
        AlertNotifications.clear(c, profile.id)
        AlertNotifications.summary(c, summaryItems(c))
        AlertNotifications.channels(c)
        AlertWork.schedule(c)
        try { ContextCompat.startForegroundService(c, Intent(c, LiveAlertService::class.java)) }
        catch (_: IllegalStateException) { return "Live checks are unavailable. Periodic checks remain enabled." }
        catch (_: SecurityException) { return "Android did not allow live checks. Periodic checks remain enabled." }
        return null
    }

    @Synchronized fun disable(c: Context, profile: ServerProfile? = null) {
        val enabledBefore = readSubscriptions(c).isNotEmpty()
        val removed = if (profile == null) readSubscriptions(c).keys.toList() else listOf(profile.id)
        if (removed.isEmpty()) return
        mutate(c) { map -> removed.forEach { map.remove(it) } }
        removed.forEach { AlertNotifications.clear(c, it) }
        if (enabledBefore && !anyEnabled(c)) {
            c.stopService(Intent(c, LiveAlertService::class.java)); AlertWork.cancel(c)
        }
        AlertNotifications.summary(c, summaryItems(c))
    }

    /** Called only for a real sign-out or profile removal; local expiry must never land here. */
    @Synchronized fun sessionEnding(c: Context, id: String?) {
        val p = prefs(c)
        val ids = readSubscriptions(c).keys
        if (id == null) {
            p.edit().clear().apply()
            ids.forEach { AlertNotifications.clear(c, it) }
            AlertNotifications.clear(c, null)
            if (ids.isNotEmpty()) {
                c.stopService(Intent(c, LiveAlertService::class.java)); AlertWork.cancel(c)
            }
            return
        }
        if (id !in ids) return
        mutate(c) { it.remove(id) }
        AlertNotifications.clear(c, id)
        AlertNotifications.summary(c, summaryItems(c))
        if (!anyEnabled(c)) {
            c.stopService(Intent(c, LiveAlertService::class.java)); AlertWork.cancel(c)
        }
    }

    @Synchronized fun mute(c: Context, profile: ServerProfile, hours: Int) {
        require(hours in setOf(0, 1, 8, 24))
        mutate(c) { map ->
            map[profile.id]?.let { sub ->
                map[profile.id] = sub.copy(mutedUntil = if (hours == 0) 0 else System.currentTimeMillis() + hours * 3_600_000L)
            }
        }
    }

    fun notificationTarget(c: Context, id: String?): ServerProfile? {
        val store = DeviceStore(c)
        if (id == null || store.accountOwner() == null) return null
        return store.profiles().find { it.id == id }
    }

    fun acknowledge(c: Context, profile: ServerProfile) {
        AlertNotifications.clear(c, profile.id)
        AlertNotifications.summary(c, summaryItems(c))
    }

    fun quietHours(c: Context): PhoneQuietHours {
        val p = prefs(c)
        return PhoneQuietHours(
            enabled = p.getBoolean("quiet_enabled", false),
            startMinute = p.getInt("quiet_start", 22 * 60).coerceIn(0, 1439),
            endMinute = p.getInt("quiet_end", 7 * 60).coerceIn(0, 1439),
        )
    }

    fun setQuietHours(c: Context, value: PhoneQuietHours) {
        prefs(c).edit().putBoolean("quiet_enabled", value.enabled)
            .putInt("quiet_start", value.startMinute.coerceIn(0, 1439))
            .putInt("quiet_end", value.endMinute.coerceIn(0, 1439)).apply()
    }

    fun respectDnd(c: Context): Boolean = prefs(c).getBoolean("respect_dnd", true)
    fun setRespectDnd(c: Context, value: Boolean) { prefs(c).edit().putBoolean("respect_dnd", value).apply() }

    fun summaryItems(c: Context): List<AlertSummaryItem> = readSubscriptions(c).values.mapNotNull { sub ->
        if (sub.monitoring != AlertMonitoring.Active) return@mapNotNull null
        if (sub.mutedUntil > System.currentTimeMillis()) return@mapNotNull null
        val record = sub.book.active.values.maxByOrNull { rankLevel(it.level) } ?: return@mapNotNull null
        AlertSummaryItem(sub.name, record.summary, sub.profileId)
    }

    private fun rankLevel(name: String): Int = when (name) {
        AlertLevel.Critical.name -> 3
        AlertLevel.Danger.name -> 2
        AlertLevel.Warning.name -> 1
        else -> 0
    }

    private data class Target(val subscription: AlertSubscription, val profile: ServerProfile, val session: AppSession)

    private fun targets(c: Context): List<Target> {
        val store = DeviceStore(c)
        val owner = store.accountOwner()
        val profiles = store.profiles()
        return readSubscriptions(c).values.mapNotNull { sub ->
            val profile = profiles.find { it.id == sub.profileId && it.origin == sub.origin } ?: return@mapNotNull null
            if (sub.owner != owner) return@mapNotNull null
            val session = session(store, profile, fresh = false) ?: return@mapNotNull null
            Target(sub, profile, session)
        }
    }

    suspend fun check(
        c: Context,
        fetch: suspend (ServerProfile, AppSession) -> DataResult<JsonElement> = { profile, session ->
            api.document(profile, session, "/api/stats?view=alert-status")
        },
    ): CheckResult = withContext(Dispatchers.IO) {
        polls.withLock {
            val requested = targets(c)
            if (requested.isEmpty()) return@withLock CheckResult.Disabled
            var checked = 0
            var failed = 0
            val store = DeviceStore(c)
            for (target in requested) {
                val result = fetch(target.profile, target.session)
                currentCoroutineContext().ensureActive()
                synchronized(this@PhoneAlerts) {
                    val current = readSubscriptions(c)[target.subscription.profileId]
                    if (current == null || current.generation != target.subscription.generation) return@synchronized
                    if (result == DataResult.SignInRequired) {
                        setMessage(c, target.profile.id, "Monitoring paused. Reconnect this server to restore alerts.", AlertMonitoring.SignInRequired)
                        AlertNotifications.clear(c, target.profile.id)
                        failed++
                        return@synchronized
                    }
                    val status = (result as? DataResult.Ready)?.value as? JsonObject
                    if (status == null || "version" !in status) {
                        setMessage(c, target.profile.id, if (status == null) "Monitoring unavailable. Check the private connection and server alert policy, then retry."
                            else "Monitoring unsupported. Update the private panel to provide version 1 alert status and configured thresholds, then retry.",
                            if (status == null) AlertMonitoring.Unavailable else AlertMonitoring.Unsupported); failed++
                        return@synchronized
                    }
                    val muted = current.mutedUntil > System.currentTimeMillis()
                    val (evaluated, events) = try { evaluate(current.book, status, muted) }
                    catch (_: IllegalArgumentException) {
                        setMessage(c, target.profile.id, "Monitoring unavailable. The server alert status is incompatible or invalid. Update the panel or correct its alert policy, then retry. No incidents changed.", AlertMonitoring.Unavailable); failed++
                        return@synchronized
                    }
                    // A successful alert-status request proves the cookie is still accepted. Slide the
                    // local idle deadline here, not only in the foreground snapshot loop.
                    val savedSession = store.session(target.profile.id)
                    if (savedSession?.cookie == target.session.cookie) {
                        store.session(savedSession.copy(expiresAt = System.currentTimeMillis() + savedSession.idleSeconds * 1000L))
                    }
                    AlertNotifications.channels(c)
                    val quiet = quietHours(c)
                    val dnd = respectDnd(c) && isDnd(c)
                    val minute = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
                    var channelBlocked = false
                    var next = evaluated
                    val deliveredEvents = mutableListOf<AlertEvent>()
                    for (event in events) {
                        val silent = event.level == AlertLevel.Recovery || event.level != AlertLevel.Critical && (quiet.includes(minute) || dnd)
                        if (AlertNotifications.post(c, target.profile, event, silent)) deliveredEvents += event
                        else {
                            channelBlocked = true
                            // The policy marks an event delivered before the system accepts it. Roll that
                            // marker back so the next sample retries instead of silently losing the alert.
                            val previous = current.book.active[event.key]
                            val active = next.active.toMutableMap()
                            if (previous == null) active.remove(event.key) else active[event.key] = previous
                            next = next.copy(active = active)
                        }
                    }
                    if (deliveredEvents.isNotEmpty()) {
                        val last = deliveredEvents.last()
                        next = next.copy(lastSummary = last.text, lastEventKey = last.key, lastEventLevel = last.level)
                    } else if (events.isNotEmpty()) {
                        next = next.copy(lastSummary = current.book.lastSummary, lastEventKey = current.book.lastEventKey,
                            lastEventLevel = current.book.lastEventLevel, lastEventTime = current.book.lastEventTime)
                    }
                    mutate(c) { map ->
                        map[target.profile.id]?.let { sub ->
                            map[target.profile.id] = sub.copy(book = next, checked = System.currentTimeMillis(),
                                message = if (channelBlocked) "Android blocked an incident notification. Check channel settings." else null,
                                monitoring = AlertMonitoring.Active)
                        }
                    }
                    checked++
                }
            }
            AlertNotifications.summary(c, summaryItems(c))
            when {
                checked > 0 -> CheckResult.Checked
                failed > 0 -> CheckResult.Failed
                else -> CheckResult.Disabled
            }
        }
    }

    private fun setMessage(c: Context, id: String, message: String, monitoring: AlertMonitoring) = mutate(c) { map ->
        map[id]?.let { map[id] = it.copy(message = message, monitoring = monitoring) }
    }

    private fun isDnd(c: Context): Boolean {
        val manager = c.getSystemService(NotificationManager::class.java) ?: return false
        return manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
    }
}
