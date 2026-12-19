package io.github.mans230.rdpmonitor

import java.time.ZoneId
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal fun policyFixture() = Json.parseToJsonElement("""
    {"vm":"local","name":"Local VM","now":1800000000,"versions":[
      {"version":1,"at":1799999999,"restored_from":null,
       "policy":{"alias":"Office","group":"Lab","favorite":true,"tags":["work"],
         "notifications":false,"windows":[{"start":1800001000,"end":1800004600}],
         "rules":{"ram":{"enabled":true,"severity":"critical","threshold":80,
           "recovery":72,"duration":60,"recovery_duration":30}}}},
      {"version":0,"at":null,"restored_from":null,
       "policy":{"alias":"","group":"","favorite":false,"tags":[],
         "notifications":true,"windows":[],"rules":{}}}]}
""").jsonObject

class GooglePolicyTest {
    private val saved = decodePolicy("local", policyFixture()).versions.first()

    @Test fun reviewedRestoreUsesOnlyTheSavedVersionAndOptimisticBase() {
        val restore = policyRequest("local", saved.version, restore = 0)
        assertEquals(setOf("op", "vm", "base", "version"), restore.keys)
        assertEquals("restore", restore.getValue("op").jsonPrimitive.content)
        assertEquals(1L, restore.getValue("base").jsonPrimitive.long)
        assertEquals(0L, restore.getValue("version").jsonPrimitive.long)
        val save = policyRequest("local", saved.version, save = saved.policy)
        assertEquals(policyFixture().getValue("versions").jsonArray[0].jsonObject["policy"], save["policy"])
        assertTrue(runCatching { policyRequest("local", 1, saved.policy, 0) }.isFailure)
        assertTrue(runCatching { policyRequest("local", save = saved.policy) }.isFailure)
    }

    @Test fun simulationUsesInclusiveBoundariesAndIndependentHoldTimes() {
        val rule = saved.policy.rules.getValue("ram")
        assertEquals("Opens after another 1 s.", rule.preview(80, 59))
        assertEquals("Opens a critical incident.", rule.preview(80, 60))
        assertTrue(rule.preview(79, 3600).startsWith("No change"))
        assertTrue(rule.preview(73, 600).startsWith("No change"))
        assertEquals("Resolves after another 10 s.", rule.preview(72, 20))
        assertEquals("Resolves an open incident.", rule.preview(72, 30))
        assertTrue(rule.copy(enabled = false).preview(100, 3600).startsWith("Disabled"))
        assertTrue(runCatching { rule.copy(recovery = rule.threshold) }.isFailure)
        assertTrue(runCatching { rule.copy(duration = -1) }.isFailure)
    }

    @Test fun rejectsUnknownRulesCrossVmResponsesAndInconsistentVersions() {
        val valid = policyFixture().toString()
        listOf(
            valid.replace("local", "a".repeat(32)),
            valid.replace("ram", "command"),
            valid.replace("\"version\":0", "\"version\":1"),
            valid.replace("\"threshold\":80", "\"threshold\":70")
        ).forEach { bad ->
            assertTrue(runCatching { decodePolicy("local", Json.parseToJsonElement(bad).jsonObject) }.isFailure)
        }
        assertNotNull(saved.policy.copy(tags = listOf("foo", "Foo")).problem())
        assertNotNull(saved.policy.copy(windows = saved.policy.windows + saved.policy.windows).problem())
    }

    @Test fun localWindowNeedsAUniqueTimeAndUsesAnExclusiveEnd() {
        val zone = ZoneId.of("America/Los_Angeles")
        assertNull(policyStart("2026-03-08 02:30", zone))
        assertNull(policyStart("2026-11-01 01:30", zone))
        assertNull(policyStart("2026-02-29 12:00", zone))
        val start = requireNotNull(policyStart("2026-03-08 03:00", zone))
        assertEquals(policyStart("2026-03-08 10:00", ZoneId.of("UTC")), start)
        val w = PolicyWindow(start, start + 900)
        assertFalse(w.overlaps(PolicyWindow(w.end, w.end + 1)))
        assertTrue(w.overlaps(PolicyWindow(w.end - 1, w.end + 1)))
    }
}
