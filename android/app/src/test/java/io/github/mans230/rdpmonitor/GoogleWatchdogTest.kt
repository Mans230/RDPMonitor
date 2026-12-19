package io.github.mans230.rdpmonitor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class GoogleWatchdogTest {
    private val service = """
        {"id":"db","label":"Database","type":"service","status":"running",
         "uptime_s":0,"cpu":0,"memory_mb":92.5,"growth":true,"over_budget":true,"exits":0}
    """.trimIndent()
    private val app = """
        {"id":"editor","label":"Editor","type":"app","status":"stopped",
         "uptime_s":null,"cpu":null,"memory_mb":null,"growth":false,"over_budget":false,"exits":1}
    """.trimIndent()

    private fun report(items: String = "$service,$app", history: String = "null") =
        decodeGoogleWatchdog(Json.parseToJsonElement(
            """{"at":1800000000,"items":[$items],"recovery":$history}"""
        ).jsonObject)

    @Test fun freshnessExpiresAtTheEarlierContactOrSourceDeadline() {
        val now = 1800000000L
        assertEquals(46L, toolLifetime("inventory", now, now, now))
        assertEquals(1L, toolLifetime("inventory", now, now, now - 900))
        assertEquals(0L, toolLifetime("inventory", now, now, now - 901))
        assertEquals(1L, toolLifetime("watchdog", now, now, now - 90))
        assertEquals(0L, toolLifetime("watchdog", now, now, now - 91))
        assertEquals(1L, toolLifetime("watchdog", now, now - 45, now))
        for (invalid in listOf(null, now + 1, now - 46)) {
            assertEquals(0L, toolLifetime("watchdog", now, invalid, now))
        }
        assertEquals(0L, toolLifetime("inventory", now, now, now + 1))
    }

    @Test fun distinguishesZerosFromMissingMetricsAndRetainsWarnings() {
        val report = requireNotNull(report())
        assertEquals(1800000000L, report.at)
        val db = report.items.first()
        assertFalse(db.app)
        assertEquals(0L, db.uptime)
        assertEquals(0.0, requireNotNull(db.cpu), 0.0)
        assertEquals(92.5, requireNotNull(db.memory), 0.0)
        assertTrue(db.growth && db.overBudget)
        val desktop = report.items.last()
        assertTrue(desktop.app)
        assertEquals("Stopped", desktop.status)
        assertNull(desktop.uptime)
        assertNull(desktop.cpu)
        assertNull(desktop.memory)
        assertEquals(1, desktop.exits)
        assertNull(report.history)
    }

    @Test fun onlyStoppedTargetsHaveBoundedObservedDowntime() {
        fun downtime(row: String, raw: String) = requireNotNull(report(
            row.replace("\"uptime_s\"", "\"downtime_s\":$raw,\"uptime_s\"")
        )).items.single().downtime
        assertNull(requireNotNull(report(app)).items.single().downtime)
        assertEquals(0L, downtime(app, "0"))
        assertEquals(90L, downtime(app.replace("\"app\"", "\"service\""), "90"))
        assertNull(downtime(service, "30"))
        assertNull(downtime(app.replace("stopped", "unknown"), "30"))
        for (invalid in listOf("-1", "1800000001", "null", "1.5", "\"30\"")) {
            assertNull(downtime(app, invalid))
        }
    }

    @Test fun unavailableAmbiguousOrUnsafeReadingsStayUnavailable() {
        assertNull(decodeGoogleWatchdog(null))
        assertNull(report(""))
        assertNull(report("$service,$service"))
        assertNull(report(service.replace("Database", "private/path")))
        assertNull(report(service.replace("db", "bad.id")))
        assertNull(report(service.replace("service", "command")))
        assertNull(report(List(9) { service.replace("db", "db$it") }.joinToString(",")))
        val unknown = requireNotNull(report(service.replace("running", "invalid"))).items.single()
        assertEquals("Unknown", unknown.status)
        assertNull(unknown.cpu)
        assertNull(unknown.memory)
        assertFalse(unknown.growth || unknown.overBudget)
    }

    @Test fun recoveryUsesAliasesAndDoesNotClaimSuccess() {
        val history = """{"history":[
            {"id":"editor","at":1800000000,"result":"manual"},
            {"id":"db","at":1799999900,"result":"requested"},
            {"id":"db","at":1799999000,"result":"reserved"}
        ]}"""
        val events = requireNotNull(report(history = history)?.history)
        assertEquals(listOf("Editor", "Database", "Database"), events.map { it.label })
        assertTrue(events.first().description.contains("manual"))
        assertEquals("Start requested", events[1].description)
        assertTrue(events.last().description.contains("unknown"))
        assertTrue(requireNotNull(report(history = """{"history":[]}""")?.history).isEmpty())
    }

    @Test fun badHistoryDoesNotHideAValidSnapshotOrExposeRawMessages() {
        val row = """{"id":"db","at":100,"result":"failed"}"""
        for (invalid in listOf(
            row.replace("db", "unlisted"), row.replace("failed", "private"),
            row.replace("failed", "manual"), row.replace("100", "-1"),
            "$row,${row.replace("100", "200")}", List(9) { row }.joinToString(",")
        )) {
            val parsed = requireNotNull(report(history = """{"history":[$invalid]}"""))
            assertNull(parsed.history)
            assertEquals(2, parsed.items.size)
        }
    }
}
