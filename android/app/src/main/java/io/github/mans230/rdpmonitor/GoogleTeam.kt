package io.github.mans230.rdpmonitor

import kotlinx.serialization.json.*

internal enum class TeamRole(val wire: String, val label: String) {
    VIEWER("viewer", "Viewer"), RESPONDER("responder", "Responder")
}

internal data class TeamGrant(val id: String, val vm: String, val role: TeamRole, val reference: String) {
    fun canAck(issue: GoogleIncident) = role == TeamRole.RESPONDER && issue.vm == vm && issue.canAcknowledge
}

internal data class GoogleTeam(
    val live: Boolean,
    val owned: Map<String, String>,
    val given: List<TeamGrant>,
    val received: Map<String, TeamGrant>,
    val health: GoogleHealth
)

internal data class TeamCode(val code: String, val reference: String, val expires: Long)
internal data class TeamReview(val id: String, val vm: String, val role: TeamRole, val reference: String, val expires: Long)

internal val teamCodeFormat = Regex("[A-Z2-7]{16}")
private val grantFormat = Regex("[a-f0-9]{32}")
private val referenceFormat = Regex("[A-F0-9]{8}")

private fun JsonObject.stringField(key: String) = getValue(key).jsonPrimitive.let {
    require(it.isString && it.content.isNotBlank())
    it.content
}

private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.let {
    require(!it.isString)
    it.boolean
}

private fun JsonObject.expiry() = getValue("expires").jsonPrimitive.let {
    require(!it.isString && it.long in 1..253402300799L)
    it.long
}

private fun JsonObject.reference() = stringField("reference").also { require(referenceFormat.matches(it)) }
private fun JsonObject.grantId(key: String) = stringField(key).also { require(grantFormat.matches(it)) }
private fun JsonObject.role() = TeamRole.entries.single { it.wire == stringField("role") }

internal fun decodeTeamCode(body: JsonObject) = TeamCode(
    body.stringField("code").also { require(teamCodeFormat.matches(it)) }, body.reference(), body.expiry()
)

internal fun decodeTeamReview(body: JsonObject, request: JsonObject): TeamReview {
    val vm = body.stringField("vm")
    val role = body.role()
    require(validMachineId(vm) && vm == request.stringField("vm") && role.wire == request.stringField("role"))
    return TeamReview(body.grantId("review"), vm, role, body.reference(), body.expiry())
}

internal fun decodeGoogleTeam(body: JsonObject): GoogleTeam? {
    if (!body.flag("enabled")) return null
    val live = body.flag("live")
    val ownedRows = body.getValue("owned").jsonArray
    val owned = ownedRows.associate {
        val row = it.jsonObject
        val id = row.stringField("id")
        require(validMachineId(id))
        id to row.stringField("name")
    }
    require(owned.size == ownedRows.size)
    val given = body.getValue("given").jsonArray.map {
        val row = it.jsonObject
        val vm = row.stringField("vm")
        require(vm in owned)
        TeamGrant(row.grantId("id"), vm, row.role(), row.reference())
    }
    val health = decodeGoogleHealth(body.toString())
    val received = body.getValue("machines").jsonArray.associate {
        val row = it.jsonObject
        val vm = row.stringField("id")
        require(live && vm !in owned)
        vm to TeamGrant(row.grantId("grant"), vm, row.role(), row.reference())
    }
    val all = given + received.values
    require(all.distinctBy { it.id }.size == all.size)
    return GoogleTeam(live, owned, given, received, health)
}

internal fun teamAction(action: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("action", action)
    fields()
}
