package io.github.mans230.rdpmonitor.alerting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mans230.rdpmonitor.core.model.AppSession
import io.github.mans230.rdpmonitor.core.model.DataResult
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.ui.components.CossButton
import io.github.mans230.rdpmonitor.ui.components.CossDialog
import io.github.mans230.rdpmonitor.ui.components.CossField
import io.github.mans230.rdpmonitor.ui.components.CossOutlinedButton
import io.github.mans230.rdpmonitor.ui.components.CossPanel
import io.github.mans230.rdpmonitor.ui.components.CossTextButton
import io.github.mans230.rdpmonitor.ui.components.MetricRow
import io.github.mans230.rdpmonitor.ui.components.Notice
import io.github.mans230.rdpmonitor.ui.components.PageTitle
import io.github.mans230.rdpmonitor.ui.components.axisAgeLabel
import io.github.mans230.rdpmonitor.ui.components.percent
import io.github.mans230.rdpmonitor.ui.theme.Muted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

private const val STATUS_PATH = "/api/stats?view=alert-status"

private const val RECONNECT_MESSAGE = "Reconnect this server to see alert thresholds."
private const val UNREADABLE_MESSAGE = "Alert status from this server could not be read."
private const val SESSION_MESSAGE = "Reconnect this server to manage alert thresholds."
private const val SCOPE_MESSAGE = "An administration connection is required to change alert thresholds."
private const val SINGLE_USE_MESSAGE = "This exact change was already submitted or is no longer the prepared one. Review a fresh change."
private const val CONFIRM_EXPIRED_MESSAGE = "Confirmation expired. Review the change again."
private const val NOT_CONFIRMED_MESSAGE = "The server did not confirm the change."
private const val WRITE_FAILED_MESSAGE = "The server request could not be completed."
private const val UNREADABLE_REPLY_MESSAGE = "The server reply could not be understood."

/** Editable server alert thresholds; the id, label and bounds mirror the server's own settings schema. */
internal enum class ThresholdKey(val id: String, val label: String, val min: Int, val max: Int) {
    Cpu("cpu", "CPU warning", 1, 100),
    Ram("ram", "RAM warning", 1, 100),
    Disk("disk", "Disk warning", 10, 99);
}

internal fun ParsedStatus.threshold(key: ThresholdKey): Double = when (key) {
    ThresholdKey.Cpu -> cpuWarning
    ThresholdKey.Ram -> ramWarning
    ThresholdKey.Disk -> disk
}

/**
 * Client-side mirror of the server's schema bounds; anything else is rejected before any network
 * call, so an invalid draft never reaches the server and nothing can be assumed sent.
 */
internal fun validateThreshold(key: ThresholdKey, raw: String): Int {
    val value = raw.trim()
    if (!Regex("""\d+""").matches(value)) {
        throw IllegalArgumentException("${key.label} must be a whole number between ${key.min} and ${key.max}.")
    }
    val parsed = value.toInt()
    if (parsed !in key.min..key.max) {
        throw IllegalArgumentException("${key.label} must be between ${key.min} and ${key.max}. Nothing was sent.")
    }
    return parsed
}

/** Fresh server state after any operation; also the screen's only trusted display source. */
internal sealed interface ThresholdReadback {
    data class Ready(val sample: ParsedStatus) : ThresholdReadback
    data class Unavailable(val message: String) : ThresholdReadback
}

/** Read the authoritative alert status over this exact session, or say why it is unavailable. */
internal suspend fun alertStatus(api: PanelApi, profile: ServerProfile, session: AppSession): ThresholdReadback =
    when (val result = api.document(profile, session, STATUS_PATH)) {
        is DataResult.Ready -> {
            val body = result.value as? JsonObject
            if (body == null) ThresholdReadback.Unavailable(UNREADABLE_MESSAGE)
            else runCatching { IncidentPolicy.parse(body) }
                .fold(onSuccess = { ThresholdReadback.Ready(it) }, onFailure = { ThresholdReadback.Unavailable(UNREADABLE_MESSAGE) })
        }
        is DataResult.Failed -> ThresholdReadback.Unavailable(result.message)
        else -> ThresholdReadback.Unavailable(RECONNECT_MESSAGE)
    }

/** The session this screen may read with: signed-in owner, stored profile membership, exact profile,
 *  origin, live expiry. The scope comes on top through [administrationSession]. */
internal fun storedSession(store: DeviceStore, profile: ServerProfile): AppSession? {
    if (store.accountOwner() == null) return null
    if (store.profiles().none { it.id == profile.id && it.origin == profile.origin }) return null
    return store.session(profile.id)?.takeIf {
        it.profileId == profile.id && it.origin == profile.origin && it.expiresAt > System.currentTimeMillis()
    }
}

internal fun administrationSession(store: DeviceStore, profile: ServerProfile): AppSession? =
    storedSession(store, profile)?.takeIf { it.scope == "administration" }

internal suspend fun alertStatusReadback(api: PanelApi, store: DeviceStore, profile: ServerProfile): ThresholdReadback {
    val session = storedSession(store, profile) ?: return ThresholdReadback.Unavailable(RECONNECT_MESSAGE)
    return alertStatus(api, profile, session)
}

private class ThresholdChangeException(message: String) : IllegalArgumentException(message)

private fun JsonObject.replyText(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal const val CONFIRM_WINDOW_MILLIS = 55_000L

/** One prepared server change. Held in memory only: after process death it is gone and must be reviewed again. */
internal data class ThresholdPending(val key: ThresholdKey, val value: Int, val nonce: String, val createdAt: Long)

internal sealed interface ThresholdPreparation {
    data class Prepared(val pending: ThresholdPending) : ThresholdPreparation
    data class Denied(val message: String) : ThresholdPreparation
}

internal sealed interface ThresholdWriteResult {
    /** The only outcome that means saved: explicit ok:true plus a fresh readback matching the request. */
    data class Confirmed(val key: ThresholdKey, val value: Int) : ThresholdWriteResult

    /** Known before or at the server boundary that nothing was sent or the server refused. */
    data class NotSaved(val message: String) : ThresholdWriteResult

    /** A write was attempted but the outcome could not be verified; never claim saved or rejected. */
    data class Unconfirmed(val key: ThresholdKey, val message: String) : ThresholdWriteResult

    /** The server answered ok:true and a fresh authoritative read stores a different value. */
    data class Mismatch(val key: ThresholdKey, val requested: Int, val stored: Double) : ThresholdWriteResult
}

internal fun formatThresholdPercent(value: Double): String =
    if (value % 1.0 == 0.0) "${value.toInt()}%" else String.format(java.util.Locale.US, "%.1f%%", value)

/** Truthful outcome text: only [ThresholdWriteResult.Confirmed] may claim a save happened. */
internal fun thresholdOutcomeText(result: ThresholdWriteResult, serverName: String): String = when (result) {
    is ThresholdWriteResult.Confirmed -> "Saved. ${result.key.label} is now ${result.value}% on $serverName."
    is ThresholdWriteResult.NotSaved -> "Not saved. ${result.message}"
    is ThresholdWriteResult.Unconfirmed ->
        "Not confirmed. ${result.message} The change may or may not have been applied; the readings shown come from a fresh server read."
    is ThresholdWriteResult.Mismatch ->
        "Not stored as requested. $serverName reports ${formatThresholdPercent(result.stored)} for ${result.key.label}; you requested ${result.requested}%."
}

/**
 * Admin write engine for one threshold at a time. One instance per profile: the latest successful
 * preparation is the only submittable change, and it submits exactly once. The stored session
 * (owner, profile membership, profile id, origin, scope, expiry) is re-checked immediately before
 * preparation and again at submit; nothing optimistic is ever reported, and no payload is persisted.
 */
internal class ThresholdWriteEngine(
    private val authorize: () -> String?,
    private val readback: suspend () -> ThresholdReadback,
    private val prepare: suspend (key: ThresholdKey, value: Int) -> String,
    private val execute: suspend (key: ThresholdKey, value: Int, nonce: String) -> JsonObject,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var pending: ThresholdPending? = null

    suspend fun requestPreparation(key: ThresholdKey, value: Int): ThresholdPreparation {
        authorize()?.let { return ThresholdPreparation.Denied(it) }
        return try {
            val next = ThresholdPending(key, value, prepare(key, value), now())
            // A new preparation always replaces a previous one: only the latest nonce is submittable.
            pending = next
            ThresholdPreparation.Prepared(next)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            pending = null
            ThresholdPreparation.Denied(e.message ?: WRITE_FAILED_MESSAGE)
        }
    }

    fun discard(requested: ThresholdPending) {
        if (requested == pending) pending = null
    }

    suspend fun commit(requested: ThresholdPending): ThresholdWriteResult {
        // No write is ever replayed: only the latest successfully prepared change passes, once.
        if (requested != pending) return ThresholdWriteResult.NotSaved(SINGLE_USE_MESSAGE)
        pending = null
        authorize()?.let { return ThresholdWriteResult.NotSaved(it) }
        if (now() - requested.createdAt > CONFIRM_WINDOW_MILLIS) return ThresholdWriteResult.NotSaved(CONFIRM_EXPIRED_MESSAGE)
        return try {
            val reply = execute(requested.key, requested.value, requested.nonce)
            if ((reply["ok"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull != true) {
                ThresholdWriteResult.NotSaved(reply.replyText("out") ?: reply.replyText("error") ?: NOT_CONFIRMED_MESSAGE)
            } else {
                confirmFromReadback(requested)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The request may have reached the server; only a fresh readback can tell.
            ThresholdWriteResult.Unconfirmed(requested.key, e.message ?: WRITE_FAILED_MESSAGE)
        }
    }

    private suspend fun confirmFromReadback(requested: ThresholdPending): ThresholdWriteResult {
        // Explicit ok:true alone is not success: read the stored value back before confirming.
        return when (val fresh = readback()) {
            is ThresholdReadback.Ready -> {
                val stored = fresh.sample.threshold(requested.key)
                if (stored == requested.value.toDouble()) ThresholdWriteResult.Confirmed(requested.key, requested.value)
                else ThresholdWriteResult.Mismatch(requested.key, requested.value, stored)
            }
            is ThresholdReadback.Unavailable -> ThresholdWriteResult.Unconfirmed(requested.key, fresh.message)
        }
    }
}

/** Transports over PanelApi, isolated so tests can assert the exact production request. */
internal suspend fun prepareThresholdCall(api: PanelApi, profile: ServerProfile, session: AppSession,
                                          key: ThresholdKey, value: Int): String {
    val body = buildJsonObject {
        put("action", "prepare")
        put("target", "settings_set")
        put("key", key.id)
        put("value", value.toString())
    }
    val result = api.action(profile, session, body)
    return when (result) {
        is DataResult.Ready -> result.value["nonce"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw ThresholdChangeException(UNREADABLE_REPLY_MESSAGE)
        is DataResult.Failed -> throw ThresholdChangeException(result.message)
        else -> throw ThresholdChangeException("Reconnect to the server and review the change again.")
    }
}

internal suspend fun executeThresholdCall(api: PanelApi, profile: ServerProfile, session: AppSession,
                                          key: ThresholdKey, value: Int, nonce: String): JsonObject {
    val body = buildJsonObject {
        put("action", "settings_set")
        put("key", key.id)
        put("value", value.toString())
        put("nonce", nonce)
    }
    val result = api.action(profile, session, body)
    return when (result) {
        is DataResult.Ready -> result.value
        is DataResult.Failed -> throw ThresholdChangeException(result.message)
        else -> throw ThresholdChangeException("Session expired. Sign in again and review the change.")
    }
}

internal fun thresholdEngine(store: DeviceStore, profile: ServerProfile, api: PanelApi) = ThresholdWriteEngine(
    authorize = {
        when {
            storedSession(store, profile) == null -> SESSION_MESSAGE
            administrationSession(store, profile) == null -> SCOPE_MESSAGE
            else -> null
        }
    },
    readback = { alertStatusReadback(api, store, profile) },
    prepare = { key, value ->
        val session = administrationSession(store, profile) ?: throw ThresholdChangeException(SCOPE_MESSAGE)
        prepareThresholdCall(api, profile, session, key, value)
    },
    execute = { key, value, nonce ->
        val session = administrationSession(store, profile) ?: throw ThresholdChangeException(SCOPE_MESSAGE)
        executeThresholdCall(api, profile, session, key, value, nonce)
    },
)

/** Readings and read-only policy for every role, from /api/stats?view=alert-status. */
@Composable internal fun AlertThresholds(profile: ServerProfile, administration: Boolean) {
    val context = LocalContext.current
    val store = remember(profile) { DeviceStore(context.applicationContext) }
    val api = remember(profile) { PanelApi() }
    // One engine per profile: it owns the only submittable preparation across this screen's lifetime.
    val engine = remember(profile) { thresholdEngine(store, profile, api) }
    var status by remember(profile) { mutableStateOf<ThresholdReadback?>(null) }
    var busy by remember(profile) { mutableStateOf(false) }
    var feedback by remember(profile) { mutableStateOf<String?>(null) }
    var editing by remember(profile) { mutableStateOf<ThresholdKey?>(null) }
    // In-memory only: a process death drops the prepared change and the review, so a write can
    // never be replayed. The authoritative status is refetched on the next composition.
    var review by remember(profile) { mutableStateOf<ThresholdPending?>(null) }
    val scope = rememberCoroutineScope()

    fun refresh() {
        scope.launch { status = alertStatusReadback(api, store, profile) }
    }

    LifecycleResumeEffect(profile) {
        refresh()
        onPauseOrDispose { }
    }

    fun prepareChange(key: ThresholdKey, raw: String) {
        val value = try {
            validateThreshold(key, raw)
        } catch (e: IllegalArgumentException) {
            editing = null
            feedback = "Not saved. ${e.message}"
            return
        }
        busy = true
        scope.launch {
            val outcome = engine.requestPreparation(key, value)
            busy = false
            when (outcome) {
                is ThresholdPreparation.Prepared -> {
                    editing = null
                    review = outcome.pending
                    feedback = null
                }
                is ThresholdPreparation.Denied -> {
                    editing = null
                    feedback = "Not saved. ${outcome.message}"
                }
            }
        }
    }

    fun confirmChange(pending: ThresholdPending) {
        busy = true
        review = null
        scope.launch {
            val result = engine.commit(pending)
            feedback = thresholdOutcomeText(result, profile.name)
            // Never optimistic: whatever the outcome, the screen re-renders from a fresh read.
            refresh()
            busy = false
        }
    }

    PageTitle("Alert thresholds", "CPU, RAM and disk alert limits")
    feedback?.let { message -> CossPanel { Text(message) } }
    when (val current = status) {
        null -> CossPanel { Text("Reading alert status…") }
        is ThresholdReadback.Unavailable -> CossPanel {
            Text(current.message)
            CossTextButton(onClick = ::refresh, enabled = !busy) { Text("Try again") }
        }
        is ThresholdReadback.Ready -> {
            ThresholdReadingsPanel(current.sample)
            if (administration) {
                ThresholdAdminPanel(current.sample, busy, onSave = { key ->
                    feedback = null
                    editing = key
                })
            } else {
                CossPanel {
                    Text("Threshold changes need an administration connection. These limits are shown read-only.")
                }
            }
        }
    }
    val ready = status as? ThresholdReadback.Ready
    if (administration) {
        editing?.let { key -> ready?.let { latest ->
            ThresholdEditorDialog(key, latest.sample.threshold(key).roundToInt(), busy,
                onCancel = { editing = null },
                onReview = { raw -> prepareChange(key, raw) })
        } }
        review?.let { pending -> ready?.let { latest ->
            ThresholdReviewDialog(profile, pending, latest.sample.threshold(pending.key).roundToInt(),
                onConfirm = { confirmChange(pending) },
                onCancel = { engine.discard(pending); review = null })
        } }
    }
}

@Composable private fun ThresholdReadingsPanel(sample: ParsedStatus) {
    CossPanel {
        Text(sample.freshnessNote())
        MetricRow("CPU", "Reading ${percent(sample.cpu)} · warning from ${sample.threshold(ThresholdKey.Cpu).let(::formatThresholdPercent)}")
        MetricRow("RAM", "Reading ${percent(sample.ram)} · warning from ${sample.threshold(ThresholdKey.Ram).let(::formatThresholdPercent)}")
        // The threshold is policy, not a measurement: it shows even with no disk readings reported.
        val disks = sample.disks
        MetricRow("Disk warning",
            "Warning from ${formatThresholdPercent(sample.threshold(ThresholdKey.Disk))}" +
                if (disks.isEmpty()) " · no disk readings reported" else "")
        for ((mount, used) in disks) MetricRow("Disk $mount", "Reading ${percent(used)}")
        MetricRow("Danger escalation", "From ${formatThresholdPercent(sample.danger)}")
        MetricRow("Critical escalation", "From ${formatThresholdPercent(sample.critical)}")
        if (sample.muted) Notice("Alerts are muted on the server. Nothing notifies from this phone until the server unmutes.")
    }
}

private fun ParsedStatus.freshnessNote(): String = when {
    ts == 0L -> "The server has not taken a reading yet."
    now - ts > IncidentPolicy.STALE_SERVER_LIMIT -> "Readings are stale. Check the sampler on the server."
    else -> "Readings from ${axisAgeLabel((now - ts).toInt())}."
}

@Composable private fun ThresholdAdminPanel(sample: ParsedStatus, busy: Boolean, onSave: (ThresholdKey) -> Unit) {
    CossPanel {
        Text("Change one threshold at a time. The server reviews and confirms before anything is saved.")
        for (key in ThresholdKey.entries) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text(key.label, style = MaterialTheme.typography.labelLarge)
                    Text("${formatThresholdPercent(sample.threshold(key))} · allowed ${key.min}–${key.max}",
                        color = Muted, style = MaterialTheme.typography.bodyMedium)
                }
                CossOutlinedButton(onClick = { onSave(key) }, enabled = !busy) { Text("Edit") }
            }
        }
    }
}

@Composable private fun ThresholdEditorDialog(key: ThresholdKey, initial: Int, busy: Boolean,
                                              onCancel: () -> Unit, onReview: (String) -> Unit) {
    var text by remember(key, initial) { mutableStateOf(initial.toString()) }
    CossDialog(onDismissRequest = onCancel, title = { Text("Change ${key.label}") }, text = {
        Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("A whole number between ${key.min} and ${key.max}.", color = Muted, style = MaterialTheme.typography.bodyMedium)
            CossField("${key.label} (%)", text, onValueChange = { text = it },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        }
    }, confirmButton = {
        CossButton(onClick = { onReview(text) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Review change") }
    }, dismissButton = {
        CossOutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
    })
}

@Composable private fun ThresholdReviewDialog(profile: ServerProfile, pending: ThresholdPending, stored: Int,
                                              onConfirm: () -> Unit, onCancel: () -> Unit) {
    CossDialog(onDismissRequest = onCancel, title = { Text("Confirm ${pending.key.label}") }, text = {
        Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Server: ${profile.name}", color = Muted)
            Text("Address: ${profile.origin}", color = Muted, style = MaterialTheme.typography.bodyMedium)
            Text("Change ${pending.key.label} from ${stored}% to ${pending.value}%. Nothing is sent until you confirm, and this review works exactly once.")
        }
    }, confirmButton = {
        CossButton(onClick = onConfirm, modifier = Modifier.fillMaxWidth()) { Text("Confirm and run") }
    }, dismissButton = {
        CossOutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
    })
}
