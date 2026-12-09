package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.isNovelSource
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class NovelGlobalSearchViewModel(
    initialQuery: String,
    initialExtensionFilter: String?,
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val basePreferences: BasePreferences = Injekt.get(),
) : SearchViewModel(State(searchQuery = initialQuery)) {

    val recentSearches: StateFlow<List<String>> = sourcePreferences.novelRecentSearches.changes()
        .stateIn(viewModelScope, SharingStarted.Eagerly, sourcePreferences.novelRecentSearches.get())

    /** Runs the search and remembers its query, unless incognito mode is on. */
    fun searchAndRemember() {
        val query = state.value.searchQuery
        if (!query.isNullOrBlank() && !basePreferences.incognitoMode.get()) {
            sourcePreferences.novelRecentSearches.run { set(RecentSearches.add(get(), query)) }
        }
        search()
    }

    fun searchRecent(query: String) {
        updateSearchQuery(query)
        searchAndRemember()
    }

    fun removeRecentSearch(query: String) {
        sourcePreferences.novelRecentSearches.run { set(RecentSearches.remove(get(), query)) }
    }

    fun clearRecentSearches() {
        sourcePreferences.novelRecentSearches.delete()
    }

    companion object {
        val INITIAL_QUERY_KEY = CreationExtras.Key<String>()
        val INITIAL_EXTENSION_FILTER_KEY = CreationExtras.Key<String?>()

        val Factory = viewModelFactory {
            initializer {
                NovelGlobalSearchViewModel(
                    initialQuery = get(INITIAL_QUERY_KEY)!!,
                    initialExtensionFilter = get(INITIAL_EXTENSION_FILTER_KEY),
                )
            }
        }
    }

    init {
        if (initialQuery.isNotBlank()) {
            searchAndRemember()
        }
    }

    override fun getEnabledSources(): List<CatalogueSource> {
        val filter = state.value.sourceFilter
        return super.getEnabledSources()
            .filterIsInstance<CatalogueSource>()
            .filter { it.isNovelSource() }
            .filter {
                when (filter) {
                    SourceFilter.All -> true
                    SourceFilter.PinnedOnly -> "${it.id}" in pinnedSources
                    is SourceFilter.Group -> "${it.id}" in sourceGroups.getOrElse(filter.name) { emptySet() }
                }
            }
    }
}
