package io.github.mans230.rdpmonitor

import org.junit.Assert.*
import org.junit.Test

internal const val remoteVm = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

internal fun healthFixture(ack: Long? = null) = """
    {"now":1700000000,"push_available":true,
     "machines":[
       {"id":"local","name":"Office","status":"online","last_seen":1699999997,
        "cpu":0,"ram":42.5,"disk":98,"open_count":1,
        "backup":{"last_success":1699999900,"last_failure":1699999800,
                  "last_drill":1699999950,"drill_ok":false}},
       {"id":"$remoteVm","name":"Build","status":"waiting","last_seen":null,
        "cpu":null,"ram":null,"disk":null,"open_count":0,"backup":null}],
     "incidents":[
       {"id":4000000000,"vm":"local","kind":"disk","severity":"warning","title":"Disk full",
        "opened_at":1699999900,"acknowledged_at":$ack,"resolved_at":null},
       {"id":2,"vm":"$remoteVm","kind":"availability","severity":"critical","title":"Publisher late",
        "opened_at":1699999800,"acknowledged_at":1699999810,"resolved_at":1699999850}],
     "events":[
       {"id":7,"vm":"local","kind":"opened","title":"Disk alert","at":1699999900},
       {"id":9,"vm":"$remoteVm","kind":"connected","title":"First contact","at":1699999950}]}
""".trimIndent()

class GoogleHealthTest {
    @Test fun claimOpensOnlyTheReturnedRemoteMachine() {
        assertEquals(remoteVm, claimedMachine("""{"id":"$remoteVm"}"""))
        for (invalid in listOf("local", "", "remote", "A".repeat(32)))
            assertTrue(runCatching { claimedMachine("""{"id":"$invalid"}""") }.isFailure)
        val report = decodeGoogleHealth(healthFixture())
        val scoped = report.onlyMachine(remoteVm)
        assertEquals(listOf(remoteVm), scoped.machines.keys.toList())
        assertEquals(listOf("First contact"), scoped.events.map { it.title })
        assertEquals(listOf("Publisher late"), scoped.incidents.map { it.title })
        assertTrue(runCatching { report.onlyMachine("b".repeat(32)) }.isFailure)
    }
    @Test fun policyAndIncidentStatusRespectTheServerClock() {
        val json = healthFixture().replace("\"push_available\":true", "\"push_available\":true,\"teams_available\":true")
            .replace("\"name\":\"Office\"", """
                "name":"Office","policy":{"group":"East","tags":["prod"],"favorite":true,
                "notifications":false,"alias":"Main","maintenance":true,"maintenance_until":1700000300}
            """.trimIndent())
            .replace("\"kind\":\"disk\"", """
                "kind":"disk","delivery":"snoozed","muted_until":1700000100
            """.trimIndent())
        val health = decodeGoogleHealth(json)
        val machine = health.machines.getValue("local")
        assertTrue(health.teamsAvailable)
        assertEquals("Office", machine.originalName)
        assertEquals("Main", machine.name)
        assertEquals("East", machine.group)
        assertEquals(listOf("prod"), machine.tags)
        assertTrue(machine.favorite)
        assertFalse(machine.notifications)
        assertEquals(1700000300L, machine.maintenanceUntil)
        assertEquals("snoozed", health.incidents.single(InboxFilter.SNOOZED::matches).delivery)
        val later = decodeGoogleHealth(json.replace("1700000000", "1700000400"))
        assertNull(later.machines.getValue("local").maintenanceUntil)
        assertTrue(later.incidents.none(InboxFilter.SNOOZED::matches))
    }

    @Test fun secondsNullsAndRealZeroAreDistinct() {
        val report = decodeGoogleHealth(healthFixture())
        assertEquals(1700000000L, report.now)
        assertTrue(report.pushAvailable)
        val office = report.machines.getValue("local")
        assertEquals(Contact.ONLINE, office.contact)
        assertEquals(1699999997L, office.lastSeen)
        assertEquals(0.0, office.cpu!!, 0.0)
        assertEquals(42.5, office.ram!!, 0.0)
        assertEquals(98.0, office.disk!!, 0.0)
        assertEquals(1, office.openCount)
        val build = report.machines.getValue(remoteVm)
        assertEquals(Contact.WAITING, build.contact)
        assertNull(build.lastSeen)
        assertNull(build.cpu)
        assertEquals(listOf(9L, 7L), report.events.map { it.id })
    }

    @Test fun missingOrMalformedEvidenceNeverVerifiesRestore() {
        val report = decodeGoogleHealth(healthFixture())
        assertEquals(BackupEvidence(1699999900L, 1699999800L, 1699999950L, false),
            report.machines.getValue("local").backup)
        val unknown = BackupEvidence(null, null, null, null)
        assertEquals(unknown, report.machines.getValue(remoteVm).backup)
        val invalid = healthFixture().replace("\"last_success\":1699999900", "\"last_success\":1700000001")
            .replace("\"last_failure\":1699999800", "\"last_failure\":1700000002")
            .replace("\"last_drill\":1699999950", "\"last_drill\":-1")
            .replace("false", "true")
        assertEquals(unknown, decodeGoogleHealth(invalid).machines.getValue("local").backup)
        val noDrill = healthFixture().replace("\"last_drill\":1699999950", "\"last_drill\":null")
        val evidence = decodeGoogleHealth(noDrill).machines.getValue("local").backup
        assertNotNull(evidence.success)
        assertNull(evidence.drillOk)
        val invalidFlag = healthFixture().replace("false", "\"true\"")
        assertNull(decodeGoogleHealth(invalidFlag).machines.getValue("local").backup.drillOk)
    }

    @Test fun distinguishesStaleSamplerAndPublisherAndSuppressesOldMetrics() {
        val report = decodeGoogleHealth(healthFixture().replace("online", "stale").replace("waiting", "offline"))
        val local = report.machines.getValue("local")
        assertEquals(Contact.LOCAL_STALE, local.contact)
        assertNull(local.cpu)
        assertNull(local.ram)
        assertNull(local.disk)
        assertEquals(Contact.OFFLINE, report.machines.getValue(remoteVm).contact)
        assertEquals(Contact.STALE, decodeGoogleHealth(healthFixture().replace("waiting", "stale"))
            .machines.getValue(remoteVm).contact)
    }

    @Test fun acknowledgedStaysOpenAndResolvedCannotBeAcknowledged() {
        val initial = decodeGoogleHealth(healthFixture()).incidents
        val open = initial.single(InboxFilter.OPEN::matches)
        assertEquals(4000000000L, open.id)
        assertTrue(open.canAcknowledge)
        assertEquals(listOf(open), initial.filter(InboxFilter.NEW::matches))
        assertTrue(initial.filter(InboxFilter.ACKED::matches).isEmpty())
        val resolved = initial.single(InboxFilter.RESOLVED::matches)
        assertTrue(resolved.critical)
        assertFalse(resolved.canAcknowledge)
        val after = decodeGoogleHealth(healthFixture(1699999980L)).incidents
        assertEquals(after.single(InboxFilter.OPEN::matches), after.single(InboxFilter.ACKED::matches))
        assertTrue(after.none { it.canAcknowledge })
    }

    @Test fun unknownVmDataIsHiddenAndAmbiguousRowsAreRejected() {
        val hidden = decodeGoogleHealth(healthFixture().replace("\"vm\":\"$remoteVm\"", "\"vm\":\"unknown\""))
        assertEquals(listOf("local"), hidden.incidents.map { it.vm })
        assertEquals(listOf("local"), hidden.events.map { it.vm })
        for (invalid in listOf(
            healthFixture().replace(remoteVm, "local"),
            healthFixture().replace(remoteVm, "bad"),
            healthFixture().replace("4000000000", "2"),
            healthFixture().replace("4000000000", "0"),
            healthFixture().replace("\"acknowledged_at\":null", "\"acknowledged_at\":false")
        )) assertTrue(runCatching { decodeGoogleHealth(invalid) }.isFailure)
    }
}
