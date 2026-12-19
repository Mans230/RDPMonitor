package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.data.DemoData
import io.github.mans230.rdpmonitor.feature.search.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SearchLogicTest {
    private val snapshot = DemoData.snapshot(now = 1_000_000L)

    @Test fun queryNormalizationCollapsesWhitespaceAndBoundsLength() {
        assertEquals("chrome exe", normalizedSearchQuery("  chrome   exe  "))
        assertEquals("x".repeat(SEARCH_MAX_CHARS), normalizedSearchQuery("x".repeat(200)))
        assertEquals("", normalizedSearchQuery("   "))
        assertFalse(searchQueryUsable("c"))
        assertTrue(searchQueryUsable("ch"))
    }

    @Test fun availabilityNeverAllowsSearchingDisconnected() {
        assertEquals(SearchAvailability.Disconnected, searchAvailability(connected = false, demo = false))
        assertEquals(SearchAvailability.Ready, searchAvailability(connected = true, demo = false))
        assertEquals(SearchAvailability.Preview, searchAvailability(connected = false, demo = true))
    }

    @Test fun localSearchFindsProcessesByPidAndNameAndAppsByName() {
        val hits = localSearchHits(snapshot, "python")
        assertEquals(setOf(SearchKind.Process, SearchKind.App), hits.map { it.kind }.toSet())
        assertTrue(hits.all { it.title == "pythonw.exe" })
        assertEquals(3320, hits.first { it.kind == SearchKind.Process }.pid)
        assertEquals(1, localSearchHits(snapshot, "3320").size)
        assertTrue(localSearchHits(snapshot, "p").isEmpty())
    }

    @Test fun auditRowsSearchActionDetailAndActor() {
        val items = listOf(
            Json.parseToJsonElement("""{"t":1200,"action":"login","detail":"failed from 10.0.0.2","actor":"owner"}""").jsonObject,
            Json.parseToJsonElement("""{"t":1300,"action":"backup","detail":"archive verified","actor":"owner"}""").jsonObject)
        val failed = auditSearchHits(items, "failed")
        assertEquals(1, failed.size)
        assertEquals("login", failed.single().eventAction)
        assertTrue(failed.single().eventNeedsAttention)
        assertEquals(1300.0, auditSearchHits(items, "verified").single().eventAt!!, 0.0)
        assertEquals(2, auditSearchHits(items, "owner").size)
    }

    @Test fun serverPayloadParsesGroupsAndSkipsMalformedRows() {
        val payload = parseServerSearch(Json.parseToJsonElement("""
            {"query":"report","elapsed_ms":18.6,
             "processes":{"items":[{"pid":7,"name":"report.exe","cpu":2.5,"rss":1024},{"pid":"bad"}],
                          "total":4,"truncated":true},
             "files":{"items":[{"name":"report.pdf","path":"docs/report.pdf","folder":false,"size":9}],
                      "total":1,"truncated":false,"available":true},
             "events":{"items":[],"total":0,"truncated":false,"available":false,"error":"admin only"}}
        """).jsonObject)
        assertEquals("report", payload.query)
        assertEquals(18L, payload.elapsedMs)
        val process = payload.groups.getValue(SearchKind.Process)
        assertEquals(1, process.hits.size)
        assertEquals(7, process.hits.single().pid)
        assertEquals(4, process.total)
        assertTrue(process.truncated)
        assertEquals("docs/report.pdf", payload.groups.getValue(SearchKind.File).hits.single().path)
        val events = payload.groups.getValue(SearchKind.Event)
        assertFalse(events.available)
        assertEquals("admin only", events.error)
        assertNull(payload.groups[SearchKind.App])
    }

    private fun server(hits: List<SearchHit>, total: Int, truncated: Boolean = false,
        available: Boolean = true, error: String? = null) =
        ServerSearchPayload("python", 5L, mapOf(SearchKind.Process to ServerSearchGroup(hits, total, truncated, available, error)))

    @Test fun mergeKeepsLocalRowsAndAddsOnlyNewServerRows() {
        val local = localSearchHits(snapshot, "python")
        val duplicate = SearchHit(SearchKind.Process, "pythonw.exe", "PID 3320", 1, pid = 3320)
        val extra = SearchHit(SearchKind.Process, "python-helper.exe", "PID 9001", 1, pid = 9001)
        val merged = mergeSearchHits("python", local, server(listOf(duplicate, extra), total = 6, truncated = true))
        val processes = merged.groups.single { it.kind == SearchKind.Process }
        assertEquals(2, processes.hits.size)
        assertTrue(processes.hits.any { it.pid == 3320 })
        assertTrue(processes.hits.any { it.pid == 9001 })
        assertEquals(6, processes.total)
        assertTrue(processes.truncated)
        assertEquals("python", merged.query)
        assertTrue(merged.serverResponded)
    }

    @Test fun mergeKeepsUnavailableGroupsAndServerErrors() {
        val unavailable = ServerSearchPayload("report", null, mapOf(
            SearchKind.File to ServerSearchGroup(emptyList(), 0, false, available = false, error = "File search needs the transfer folder.")))
        val merged = mergeSearchHits("report", emptyList(), unavailable, "Server search failed.")
        val files = merged.groups.single { it.kind == SearchKind.File }
        assertFalse(files.available)
        assertEquals("File search needs the transfer folder.", files.error)
        assertEquals("Server search failed.", merged.serverError)
        assertFalse(merged.serverResponded.not())
    }

    @Test fun localOnlyResultsAreTruthfulWithoutAServer() {
        val merged = mergeSearchHits("python", localSearchHits(snapshot, "python"), null)
        assertFalse(merged.serverResponded)
        assertEquals(2, merged.groups.size)
        assertTrue(merged.groups.all { it.available })
        assertFalse(merged.isEmpty)
        assertTrue(mergeSearchHits("absent", emptyList(), null).isEmpty)
    }

    @Test fun recentSearchesAreBoundedDedupedAndNewestFirst() {
        var recent = emptyList<String>()
        recent = updatedRecentSearches(recent, "chrome")
        recent = updatedRecentSearches(recent, "python")
        recent = updatedRecentSearches(recent, "Chrome")
        assertEquals(listOf("Chrome", "python"), recent)
        val bounded = updatedRecentSearches(List(RECENT_SEARCH_LIMIT) { "q$it" }, "new")
        assertEquals(RECENT_SEARCH_LIMIT, bounded.size)
        assertEquals("new", bounded.first())
        assertEquals("q${RECENT_SEARCH_LIMIT - 2}", bounded.last())
        assertEquals(recent, updatedRecentSearches(recent, "c"))
    }
}
