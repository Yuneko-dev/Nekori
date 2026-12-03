package eu.kanade.tachiyomi.ui.library

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest
import tachiyomi.domain.chapter.interactor.SearchChapterNames
import tachiyomi.domain.manga.interactor.SearchMangaMetadata

internal data class LibrarySearchPreferences(
    val searchChapters: Boolean,
    val searchContent: Boolean,
    val useRegex: Boolean,
    val searchAltTitles: Boolean,
    val searchByUrl: Boolean,
)

private data class LibrarySearchSnapshot(val query: String?, val preferences: LibrarySearchPreferences)

internal data class SearchConfig(
    val spec: LibrarySearchSpec?,
    val chapterMatchIds: Set<Long>,
    val metadataMatchIds: LibraryViewModel.MetadataMatchIds,
    // Gates default in-memory tag/genre matching as well as the DB description lookup.
    val searchContent: Boolean,
)

/**
 * Publishes only complete query/preference snapshots. A newer snapshot cancels both old lookups,
 * rather than pairing a new spec with independently emitted match IDs from a previous search.
 * Lookups inherit the collector's IO context in LibraryViewModel.
 */
internal fun librarySearchConfigFlow(
    queries: Flow<String?>,
    preferences: Flow<LibrarySearchPreferences>,
    searchChapterNames: SearchChapterNames,
    searchMangaMetadata: SearchMangaMetadata,
): Flow<SearchConfig> = combine(queries, preferences, ::LibrarySearchSnapshot)
    .distinctUntilChanged()
    .mapLatest { (query, prefs) ->
        coroutineScope {
            val spec = query?.let { LibrarySearchSpec.parse(it, prefs.useRegex, prefs.searchByUrl) }
            val chapterIds = async {
                val term = when (spec?.field) {
                    LibrarySearchSpec.Field.CHAPTER -> spec.term
                    LibrarySearchSpec.Field.DEFAULT -> query
                    else -> null
                }
                if (term.isNullOrEmpty() || !prefs.searchChapters) {
                    emptySet()
                } else {
                    searchChapterNames.await(term).toSet()
                }
            }
            val metadataIds = async {
                if (query.isNullOrEmpty() || spec == null) {
                    LibraryViewModel.MetadataMatchIds()
                } else {
                    metadataMatchIds(spec, prefs, searchMangaMetadata)
                }
            }
            SearchConfig(spec, chapterIds.await(), metadataIds.await(), prefs.searchContent)
        }
    }

private suspend fun metadataMatchIds(
    spec: LibrarySearchSpec,
    prefs: LibrarySearchPreferences,
    searchMangaMetadata: SearchMangaMetadata,
): LibraryViewModel.MetadataMatchIds {
    // Heavy fields stay out of resident Library rows; the existing interactor streams DB matches
    // using the same parsed term and compiled regex that the in-memory matcher receives.
    suspend fun ids(
        author: Boolean = false,
        artist: Boolean = false,
        description: Boolean = false,
        altTitle: Boolean = false,
    ): LibraryViewModel.MetadataMatchIds {
        val matches = searchMangaMetadata.await(
            term = spec.term,
            regex = spec.termRegex,
            searchAuthor = author,
            searchArtist = artist,
            searchDescription = description,
            searchAltTitle = altTitle,
        )
        return LibraryViewModel.MetadataMatchIds(
            author = matches.author,
            artist = matches.artist,
            description = matches.description,
            altTitle = matches.altTitle,
        )
    }
    return when (spec.field) {
        LibrarySearchSpec.Field.AUTHOR -> ids(author = true)
        LibrarySearchSpec.Field.ARTIST -> ids(artist = true)
        // Explicit description:/desc: bypasses the default-description checkbox.
        LibrarySearchSpec.Field.DESCRIPTION -> ids(description = true)
        LibrarySearchSpec.Field.DEFAULT ->
            ids(author = true, artist = true, description = prefs.searchContent, altTitle = prefs.searchAltTitles)
        else -> LibraryViewModel.MetadataMatchIds()
    }
}
