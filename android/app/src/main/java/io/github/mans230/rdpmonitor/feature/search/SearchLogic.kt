package io.github.mans230.rdpmonitor.feature.search

import io.github.mans230.rdpmonitor.core.model.*
import kotlinx.serialization.json.*

/** Debounce before a typed query is sent; long enough to skip keystrokes, short enough to feel live. */
const val SEARCH_DEBOUNCE_MILLIS = 275L
const val SEARCH_MIN_CHARS = 2
const val SEARCH_MAX_CHARS = 64
const val SEARCH_GROUP_LIMIT = 20
const val RECENT_SEARCH_LIMIT = 8

enum class SearchAvailability { Ready, Preview, Disconnected }

/** One truthful search state: no server call happens while the shell is disconnected. */
internal fun searchAvailability(connected: Boolean, demo: Boolean): SearchAvailability = when {
    demo -> SearchAvailability.Preview
    connected -> SearchAvailability.Ready
    else -> SearchAvailability.Disconnected
}

internal fun normalizedSearchQuery(raw: String): String =
    raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").take(SEARCH_MAX_CHARS)

internal fun searchQueryUsable(query: String): Boolean = query.length >= SEARCH_MIN_CHARS

internal fun localSearchHits(snapshot: Snapshot?, query: String): List<SearchHit> {
    val term = normalizedSearchQuery(query)
    if (!searchQueryUsable(term) || snapshot == null) return emptyList()
    val processes = snapshot.processes.mapNotNull { row ->
        val rank = searchRank(row.name, term) ?: searchRank(row.pid.toString(), term) ?: return@mapNotNull null
        SearchHit(SearchKind.Process, row.name, "PID ${row.pid}", rank, pid = row.pid,
            cpu = row.cpu, memoryBytes = row.memoryBytes, searchableText = row.name)
    }
    val apps = snapshot.apps.orEmpty().mapNotNull { row ->
        val rank = searchRank(row.name, term) ?: return@mapNotNull null
        SearchHit(SearchKind.App, row.name, row.processCount?.let { "$it processes" }.orEmpty(), rank,
            app = row.name, cpu = row.cpu, memoryBytes = row.memoryBytes, searchableText = row.name)
    }
    return processes + apps
}

/** Recorded activity already loaded for the Activity screen; server search covers the older tail. */
internal fun auditSearchHits(items: List<JsonObject>, query: String): List<SearchHit> {
    val term = normalizedSearchQuery(query)
    if (!searchQueryUsable(term)) return emptyList()
    return items.mapNotNull { latest ->
        val action = latest["action"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        val rawDetail = latest["detail"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val actor = latest["actor"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val rank = searchRank(action, term) ?: searchRank(rawDetail, term)
        ?: searchRank(actor, term) ?: return@mapNotNull null
        val shown = listOfNotNull(actor.takeIf { it.isNotBlank() }?.let { "Actor: $it" },
            rawDetail.takeIf { it.isNotBlank() }).joinToString(" · ")
        SearchHit(SearchKind.Event, action.replace('_', ' '), shown, rank,
            eventAt = latest["t"]?.jsonPrimitive?.doubleOrNull,
            eventAction = action, eventActor = actor.takeIf { it.isNotBlank() },
            eventNeedsAttention = rawDetail.contains("failed", true) || rawDetail.contains("blocked", true),
            searchableText = listOf(action, rawDetail, actor).joinToString(" "))
    }
}

private fun hitIdentity(hit: SearchHit): String = when (hit.kind) {
    SearchKind.Process -> "p:${hit.pid ?: hit.title.lowercase()}"
    SearchKind.App -> "a:${hit.title.lowercase()}"
    SearchKind.File -> "f:${hit.root.orEmpty()}/${hit.path.orEmpty()}".lowercase()
    SearchKind.Event -> "e:${hit.eventAt?.toLong() ?: 0}:${hit.eventAction.orEmpty()}:${hit.detail}"
}

private fun hitOrder(kind: SearchKind): Comparator<SearchHit> = when (kind) {
    SearchKind.Event -> compareBy<SearchHit> { it.rank }.thenByDescending { it.eventAt ?: 0.0 }
        .thenBy { it.title.lowercase() }
    else -> compareBy<SearchHit> { it.rank }.thenBy { it.title.length }
        .thenByDescending { it.cpu ?: -1.0 }.thenBy { it.title.lowercase() }
}

data class SearchGroup(
    val kind: SearchKind,
    val hits: List<SearchHit>,
    val total: Int,
    val truncated: Boolean,
    val available: Boolean = true,
    val error: String? = null,
)

data class SearchResults(
    val query: String,
    val groups: List<SearchGroup>,
    val serverError: String? = null,
    val serverResponded: Boolean = false,
) {
    val isEmpty: Boolean get() = groups.all { it.hits.isEmpty() }
    val totalHits: Int get() = groups.sumOf { it.hits.size }
}

/**
 * Local snapshot rows win over the server copy of the same process/app; server rows fill the
 * long tail the phone never received. Totals stay the server's measured counts, and any
 * truncated group says so instead of passing a bounded page off as everything found.
 */
internal fun mergeSearchHits(query: String, local: List<SearchHit>, server: ServerSearchPayload?,
    serverError: String? = null): SearchResults {
    val seen = HashSet<String>()
    val grouped = LinkedHashMap<SearchKind, MutableList<SearchHit>>()
    fun add(hit: SearchHit) {
        if (!seen.add(hitIdentity(hit))) return
        grouped.getOrPut(hit.kind) { mutableListOf() }.add(hit)
    }
    local.sortedBy { it.rank }.forEach(::add)
    server?.groups?.forEach { (_, group) -> group.hits.forEach(::add) }
    val groups = SearchKind.entries.mapNotNull { kind ->
        val serverGroup = server?.groups?.get(kind)
        val hits = grouped[kind].orEmpty()
        if (hits.isEmpty() && serverGroup == null) return@mapNotNull null
        val ordered = hits.sortedWith(hitOrder(kind))
        val shown = ordered.take(SEARCH_GROUP_LIMIT)
        val total = maxOf(ordered.size, serverGroup?.total ?: 0)
        SearchGroup(kind, shown, total,
            truncated = serverGroup?.truncated == true || total > shown.size,
            available = serverGroup?.available != false,
            error = serverGroup?.error)
    }
    return SearchResults(query, groups, serverError, server != null)
}

internal fun updatedRecentSearches(existing: List<String>, query: String,
    limit: Int = RECENT_SEARCH_LIMIT): List<String> {
    val term = normalizedSearchQuery(query)
    if (!searchQueryUsable(term)) return existing.take(limit)
    return (listOf(term) + existing.filterNot { it.equals(term, ignoreCase = true) })
        .distinctBy { it.lowercase() }.take(limit)
}

/** The one state the search screen renders; owned by the view model so rotation keeps the query. */
data class SearchUiState(
    val open: Boolean = false,
    val query: String = "",
    val loading: Boolean = false,
    val tooShort: Boolean = false,
    val results: SearchResults? = null,
    val serverError: String? = null,
    val recent: List<String> = emptyList(),
    val focus: SearchHit? = null,
)
