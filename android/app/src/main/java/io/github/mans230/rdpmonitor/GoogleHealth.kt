package io.github.mans230.rdpmonitor

import kotlinx.serialization.json.*

internal data class GoogleHealth(
    val now: Long, val pushAvailable: Boolean, val machines: Map<String, HealthVm>,
    val incidents: List<GoogleIncident>, val events: List<GoogleEvent>, val teamsAvailable: Boolean = false
)

internal enum class Contact(val label: String) {
    ONLINE("Online"), WAITING("Waiting for first reading"), STALE("Reading delayed"),
    LOCAL_STALE("Local sampler delayed"), OFFLINE("Publisher stopped reporting")
}

internal data class HealthVm(
    val id: String, val name: String, val contact: Contact, val lastSeen: Long?,
    val cpu: Double?, val ram: Double?, val disk: Double?, val openCount: Int,
    val backup: BackupEvidence, val insights: JsonObject? = null, val group: String = "",
    val tags: List<String> = emptyList(), val favorite: Boolean = false, val maintenanceUntil: Long? = null,
    val notifications: Boolean = true, val originalName: String = name
)

internal data class BackupEvidence(
    val success: Long?, val failure: Long?, val drill: Long?, val drillOk: Boolean?
)

internal data class GoogleIncident(
    val id: Long, val vm: String, val kind: String, val critical: Boolean, val title: String,
    val opened: Long, val acknowledged: Long?, val resolved: Long?, val mutedUntil: Long? = null,
    val delivery: String? = null
) {
    val canAcknowledge get() = resolved == null && acknowledged == null
}

internal data class GoogleEvent(
    val id: Long, val vm: String, val kind: String, val title: String, val at: Long
)

internal enum class InboxFilter(val label: String) {
    OPEN("Open"), NEW("Unacknowledged"), ACKED("Acknowledged"), SNOOZED("Snoozed"), RESOLVED("Resolved");

    fun matches(issue: GoogleIncident) = when (this) {
        OPEN -> issue.resolved == null
        NEW -> issue.canAcknowledge
        ACKED -> issue.acknowledged != null && issue.resolved == null
        SNOOZED -> issue.mutedUntil != null && issue.resolved == null
        RESOLVED -> issue.resolved != null
    }
}

private fun JsonObject.text(key: String) =
    getValue(key).jsonPrimitive.let { require(it.isString && it.content.isNotBlank()); it.content }

private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }
private fun JsonObject.requiredId() = requireNotNull(number("id")?.longOrNull).also { require(it > 0) }
private fun JsonObject.seconds(key: String) = number(key)?.longOrNull?.takeIf { it in 1..253402300799L }
private fun JsonObject.optionalTime(key: String): Long? =
    if (get(key) == null || get(key) == JsonNull) null else requireNotNull(seconds(key))

// Backup evidence is optional. A result without a valid drill time cannot verify a restore.
private fun JsonObject.evidence(now: Long): BackupEvidence {
    val backup = get("backup") as? JsonObject
    fun time(key: String) = backup?.seconds(key)?.takeIf { it <= now }
    val drill = time("last_drill")
    return BackupEvidence(time("last_success"), time("last_failure"), drill,
        drill?.let { backup?.number("drill_ok")?.booleanOrNull })
}

internal fun decodeGoogleHealth(body: String): GoogleHealth {
    val root = Json.parseToJsonElement(body).jsonObject
    val now = requireNotNull(root.seconds("now"))
    val machines = root.getValue("machines").jsonArray.map { element ->
        val row = element.jsonObject
        val id = row.text("id")
        require(validMachineId(id))
        val contact = when (row.text("status")) {
            "online" -> Contact.ONLINE
            "waiting" -> Contact.WAITING
            "stale" -> if (id == "local") Contact.LOCAL_STALE else Contact.STALE
            "offline" -> Contact.OFFLINE
            else -> error("Unknown VM status")
        }
        fun metric(key: String) = row.number(key)?.doubleOrNull
            ?.takeIf { contact == Contact.ONLINE && it in 0.0..100.0 }
        val policy = row["policy"] as? JsonObject
        val alias = policy?.get("alias")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        HealthVm(id, alias ?: row.text("name"), contact, row.optionalTime("last_seen"), metric("cpu"), metric("ram"),
            metric("disk"), requireNotNull(row.number("open_count")?.intOrNull).also { require(it >= 0) },
            row.evidence(now), row["insights"] as? JsonObject,
            policy?.get("group")?.jsonPrimitive?.contentOrNull.orEmpty(),
            (policy?.get("tags") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            policy?.number("favorite")?.booleanOrNull == true,
            policy?.seconds("maintenance_until")?.takeIf { it > now && policy?.number("maintenance")?.booleanOrNull == true },
            policy?.number("notifications")?.booleanOrNull != false, row.text("name"))
    }
    val byId = machines.associateBy { it.id }
    require(byId.size == machines.size)
    val incidents = root.getValue("incidents").jsonArray.mapNotNull { element ->
        val row = element.jsonObject
        val vm = row.text("vm")
        if (vm !in byId) return@mapNotNull null
        val severity = row.text("severity")
        require(severity == "warning" || severity == "critical")
        GoogleIncident(row.requiredId(), vm, row.text("kind"), severity == "critical", row.text("title"),
            requireNotNull(row.seconds("opened_at")), row.optionalTime("acknowledged_at"), row.optionalTime("resolved_at"),
            row.optionalTime("muted_until")?.takeIf { it > now }, row["delivery"]?.jsonPrimitive?.contentOrNull)
    }
    val events = root.getValue("events").jsonArray.mapNotNull { element ->
        val row = element.jsonObject
        val vm = row.text("vm")
        if (vm !in byId) return@mapNotNull null
        GoogleEvent(row.requiredId(), vm, row.text("kind"), row.text("title"), requireNotNull(row.seconds("at")))
    }
    require(incidents.distinctBy { it.id }.size == incidents.size && events.distinctBy { it.id }.size == events.size)
    return GoogleHealth(now, root.number("push_available")?.booleanOrNull == true, byId,
        incidents.sortedWith(compareByDescending<GoogleIncident> { it.critical }.thenByDescending { it.opened }),
        events.sortedWith(compareByDescending<GoogleEvent> { it.at }.thenByDescending { it.id }),
        root.number("teams_available")?.booleanOrNull == true)
}
