package io.github.mans230.rdpmonitor

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GooglePlannerContractTest {
    private val vm = PlannerVm("local", 4, "USD", null, 0, 86400, mapOf("access" to 90000L))

    @Test fun editPreservesUnknownZeroAndServerAssignedTimes() {
        val body = vm.draft().request(vm)
        assertEquals(JsonNull, body["subscription"])
        assertEquals(JsonPrimitive(0L), body["storage"])
        assertEquals(JsonPrimitive(4L), body["base"])
        assertEquals(JsonPrimitive(86400L), body["renewal"])
        assertEquals(JsonArray(listOf(JsonPrimitive("access"))), body["steps"])
        assertEquals(JsonPrimitive(1205L),
            vm.draft().copy(subscription = "12,05").request(vm)["subscription"])
    }

    @Test fun invalidDatesPrecisionAndStepsCannotBeSaved() {
        val draft = vm.draft()
        for (invalid in listOf(draft.copy(renewal = "2026-02-29"), draft.copy(storage = "0.001"),
            draft.copy(currency = ""), draft.copy(steps = setOf("unrecognized")))) {
            assertNotNull(invalid.problem())
            assertTrue(runCatching { invalid.request(vm) }.isFailure)
        }
    }

    @Test fun reportTotalsCannotSilentlyCombineCurrencies() {
        val euro = vm.copy(vm = "a".repeat(32), currency = "EUR", subscription = 1234)
        val report = PlannerReport(100000, listOf(vm, euro),
            mapOf("USD" to PlannerTotal(0, 0, 0), "EUR" to PlannerTotal(1234, 0, 1234)))
        fun parse(value: PlannerReport) = decodePlanner(Json.encodeToJsonElement(value).jsonObject)
        assertEquals(report, parse(report))
        assertTrue(runCatching {
            parse(report.copy(totals = mapOf("USD" to PlannerTotal(1234, 0, 1234))))
        }.isFailure)
    }

    @Test fun assistantDeclinesUnrelatedRequests() {
        assertNull(PlannerAssistant.classify("rotate credentials"))
        assertNull(PlannerAssistant.classify("x".repeat(161)))
        assertEquals(PlannerTopic.RESOURCES, PlannerAssistant.classify("cpu ram and disk"))
    }
}
