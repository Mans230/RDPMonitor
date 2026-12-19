package io.github.mans230.rdpmonitor.core.storage

import android.content.Context
import io.github.mans230.rdpmonitor.feature.search.RECENT_SEARCH_LIMIT
import io.github.mans230.rdpmonitor.feature.search.updatedRecentSearches
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Bounded recent searches on this device; never sent to a server as history. */
internal class SearchHistoryStore(context: Context) {
    private val preferences = context.getSharedPreferences("search_history", Context.MODE_PRIVATE)

    fun load(): List<String> {
        val raw = preferences.getString(KEY, null) ?: return emptyList()
        return runCatching { Json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
            .map { it.trim() }.filter { it.isNotEmpty() }.take(RECENT_SEARCH_LIMIT)
    }

    fun remember(query: String): List<String> {
        val updated = updatedRecentSearches(load(), query)
        preferences.edit().putString(KEY, Json.encodeToString(updated)).apply()
        return updated
    }

    fun clear() {
        preferences.edit().remove(KEY).apply()
    }

    private companion object {
        const val KEY = "queries"
    }
}
