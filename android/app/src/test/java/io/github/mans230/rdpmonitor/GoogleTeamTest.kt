package io.github.mans230.rdpmonitor

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal const val teamFixtureId = "1234567890abcdef1234567890abcdef"

internal fun teamFixture(role: String = "viewer"): JsonObject = Json.parseToJsonElement(
    """{"enabled":true,"live":true,"now":1800000000,
       "owned":[{"id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","name":"Office"}],"given":[],
       "machines":[{"id":"local","name":"Front desk","status":"online","last_seen":1799999998,
       "open_count":1,"cpu":21,"ram":34,"disk":56,"role":"$role","reference":"AABBCCDD","grant":"$teamFixtureId"}],
       "incidents":[{"id":4000000000,"kind":"cpu","severity":"warning","title":"High CPU","vm":"local",
       "opened_at":1799999990,"acknowledged_at":null,"resolved_at":null}],
       "events":[]}"""
).jsonObject

class GoogleTeamTest {
    @Test fun onlyRespondersCanAcknowledgeTheirOwnOpenIssues() {
        val viewer = requireNotNull(decodeGoogleTeam(teamFixture()))
        val responder = requireNotNull(decodeGoogleTeam(teamFixture("responder")))
        val issue = responder.health.incidents.single()
        val grant = responder.received.getValue("local")
        assertFalse(viewer.received.getValue("local").canAck(issue))
        assertTrue(grant.canAck(issue))
        assertFalse(grant.canAck(issue.copy(vm = "a".repeat(32))))
        assertFalse(grant.canAck(issue.copy(acknowledged = 1799999992)))
        assertFalse(grant.canAck(issue.copy(resolved = 1799999992)))
        assertEquals(4000000000L, issue.id)
        assertEquals(listOf("Office"), responder.owned.values.toList())
    }

    @Test fun disabledUnavailableMalformedAndUnrelatedData() {
        assertNull(decodeGoogleTeam(buildJsonObject { put("enabled", false) }))
        val body = teamFixture().toString()
        for (invalid in listOf(
            body.replace("viewer", "admin"), body.replace("AABBCCDD", "unknown"),
            body.replace(teamFixtureId, "bad"), body.replace("a".repeat(32), "local"),
            body.replace("\"live\":true", "\"live\":false")
        )) assertTrue(runCatching { decodeGoogleTeam(Json.parseToJsonElement(invalid).jsonObject) }.isFailure)
        val hidden = body.replace("\"vm\":\"local\"", "\"vm\":\"other\"")
        assertTrue(requireNotNull(decodeGoogleTeam(Json.parseToJsonElement(hidden).jsonObject)).health.incidents.isEmpty())
    }

    @Test fun reviewMustMatchChosenMachineAndRole() {
        val request = teamAction("review") {
            put("vm", "local")
            put("role", "viewer")
            put("code", "ABCD2345EFGH6722")
        }
        val response = buildJsonObject {
            put("vm", "local")
            put("role", "viewer")
            put("review", teamFixtureId)
            put("reference", "AABBCCDD")
            put("expires", 1800000300)
        }
        assertEquals("AABBCCDD", decodeTeamReview(response, request).reference)
        for ((key, value) in listOf("role" to "responder", "vm" to "b".repeat(32))) {
            val changed = JsonObject(response + (key to JsonPrimitive(value)))
            assertTrue(runCatching { decodeTeamReview(changed, request) }.isFailure)
        }
    }
}
