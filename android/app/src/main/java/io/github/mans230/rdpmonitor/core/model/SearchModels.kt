package io.github.mans230.rdpmonitor.core.model

import kotlinx.serialization.json.*

/** One searchable surface. Order is the order groups appear in the search screen. */
enum class SearchKind(val label: String) {
    Process("Processes"), App("Apps"), File("Files"), Event("Activity")
}

/**
 * One result row. Only the fields relevant to [kind] are set; a row always carries the
 * destination data its screen needs (PID, executable name, folder path or event time).
 */
data class SearchHit(
    val kind: SearchKind,
    val title: String,
    val detail: String,
    val rank: Int,
    val pid: Int? = null,
    val cpu: Double? = null,
    val memoryBytes: Long? = null,
    val app: String? = null,
    val root: String? = null,
    val path: String? = null,
    val folder: Boolean = false,
    val sizeBytes: Long? = null,
    val eventAt: Double? = null,
    val eventAction: String? = null,
    val eventActor: String? = null,
    val eventNeedsAttention: Boolean = false,
    val searchableText: String = "",
)

/** One bounded server group: the rows plus the count the server actually matched. */
data class ServerSearchGroup(
    val hits: List<SearchHit>,
    val total: Int,
    val truncated: Boolean,
    val available: Boolean = true,
    val error: String? = null,
)

data class ServerSearchPayload(
    val query: String,
    val elapsedMs: Long?,
    val groups: Map<SearchKind, ServerSearchGroup>,
)

internal const val SERVER_GROUP_LIMIT = 50

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

private fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

private fun JsonObject.double(key: String): Double? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

private fun JsonObject.flag(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

internal fun searchRank(text: String, query: String): Int? {
    val value = text.trim().lowercase()
    val needle = query.trim().lowercase()
    if (needle.isEmpty() || value.isEmpty()) return null
    if (value == needle) return 0
    if (value.startsWith(needle)) return 1
    if (needle in value) return 2
    return null
}

private fun eventTitle(action: String) = action.replace('_', ' ')

/**
 * Parses the bounded /api/search payload. Unknown or malformed entries are skipped rather
 * than invented, and a missing group stays absent instead of reading as a measured zero.
 * Older servers answer 404/501 to the endpoint and never reach this parser.
 */
fun parseServerSearch(data: JsonObject): ServerSearchPayload {
    val query = data.string("query").orEmpty()
    val groups = mutableMapOf<SearchKind, ServerSearchGroup>()
    fun group(key: String, kind: SearchKind, map: (JsonObject) -> SearchHit?) {
        val objectGroup = data[key] as? JsonObject ?: return
        val items = objectGroup["items"] as? JsonArray ?: JsonArray(emptyList())
        val hits = items.mapNotNull { element -> (element as? JsonObject)?.let(map) }.take(SERVER_GROUP_LIMIT)
        val total = (objectGroup.int("total") ?: hits.size).coerceAtLeast(hits.size)
        groups[kind] = ServerSearchGroup(
            hits = hits,
            total = total,
            truncated = objectGroup.flag("truncated") == true,
            available = objectGroup.flag("available") != false,
            error = objectGroup.string("error")?.takeIf { it.isNotBlank() },
        )
    }
    group("processes", SearchKind.Process) { row ->
        val pid = row.int("pid") ?: return@group null
        val name = row.string("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@group null
        SearchHit(SearchKind.Process, name, "PID $pid", searchRank(name, query) ?: searchRank(pid.toString(), query) ?: 2,
            pid = pid, cpu = row.double("cpu"), memoryBytes = row.long("rss"), searchableText = name)
    }
    group("apps", SearchKind.App) { row ->
        val name = row.string("app")?.trim()?.takeIf { it.isNotEmpty() } ?: return@group null
        val count = row.int("procs")
        SearchHit(SearchKind.App, name, count?.let { "$it processes" }.orEmpty(), searchRank(name, query) ?: 2,
            app = name, cpu = row.double("cpu"), memoryBytes = row.long("ram"), searchableText = name)
    }
    group("files", SearchKind.File) { row ->
        val name = row.string("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@group null
        val path = row.string("path")?.trim()?.takeIf { it.isNotEmpty() } ?: return@group null
        val folder = row.flag("folder") == true
        SearchHit(SearchKind.File, name, if (folder) "Folder · /$path" else "/$path", searchRank(name, query) ?: 2,
            root = "transfer", path = path, folder = folder, sizeBytes = row.long("size"), searchableText = name)
    }
    group("events", SearchKind.Event) { row ->
        val action = row.string("action")?.trim()?.takeIf { it.isNotEmpty() } ?: return@group null
        val detail = row.string("detail").orEmpty()
        val actor = row.string("actor").orEmpty()
        val shown = listOfNotNull(actor.takeIf { it.isNotBlank() }?.let { "Actor: $it" },
            detail.takeIf { it.isNotBlank() }).joinToString(" · ")
        SearchHit(SearchKind.Event, eventTitle(action), shown,
            searchRank(action, query) ?: searchRank(detail, query) ?: searchRank(actor, query) ?: 2,
            eventAt = row.double("t"), eventAction = action, eventActor = actor.takeIf { it.isNotBlank() },
            eventNeedsAttention = detail.contains("failed", true) || detail.contains("blocked", true),
            searchableText = listOf(action, detail, actor).joinToString(" "))
    }
    val elapsed = (data["elapsed_ms"] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
    return ServerSearchPayload(query, elapsed?.toLong(), groups)
}
