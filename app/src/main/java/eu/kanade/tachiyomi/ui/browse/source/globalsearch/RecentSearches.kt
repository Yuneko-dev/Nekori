package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import kotlinx.serialization.json.Json

/** Rules for the novel global search's list of recent searches, newest first. */
object RecentSearches {

    const val MAX = 10

    /** [query] trimmed and put first; a blank one changes nothing, a repeat in any case moves up. */
    fun add(searches: List<String>, query: String): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return searches
        return (listOf(trimmed) + searches.filterNot { it.equals(trimmed, ignoreCase = true) }).take(MAX)
    }

    fun remove(searches: List<String>, query: String): List<String> = searches.filterNot { it == query }

    fun encode(searches: List<String>): String = Json.encodeToString(searches)

    /** A stored value that cannot be read gives an empty list rather than an error. */
    fun decode(stored: String): List<String> = runCatching { Json.decodeFromString<List<String>>(stored) }
        .getOrDefault(emptyList())
}
