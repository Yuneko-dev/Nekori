package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.isNovelSource
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.source.service.SourceManager

@AssistedInject
class NovelGlobalSearchViewModel(
    @Assisted initialQuery: String,
    private val preferences: SourcePreferences,
    private val basePreferences: BasePreferences,
    sourceManager: SourceManager,
    networkToLocalManga: NetworkToLocalManga,
    getManga: GetManga,
    jsPluginManager: JsPluginManager,
) : SearchViewModel(
    initialState = State(searchQuery = initialQuery),
    preferences = preferences,
    sourceManager = sourceManager,
    networkToLocalManga = networkToLocalManga,
    getManga = getManga,
    jsPluginManager = jsPluginManager,
) {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey(Factory::class)
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(initialQuery: String): NovelGlobalSearchViewModel
    }

    val recentSearches: StateFlow<List<String>> = preferences.novelRecentSearches.changes()
        .stateIn(viewModelScope, SharingStarted.Eagerly, preferences.novelRecentSearches.get())

    /** Runs the search and remembers its query, unless incognito mode is on. */
    fun searchAndRemember() {
        val query = state.value.searchQuery
        if (!query.isNullOrBlank() && !basePreferences.incognitoMode.get()) {
            preferences.novelRecentSearches.run { set(RecentSearches.add(get(), query)) }
        }
        search()
    }

    fun searchRecent(query: String) {
        updateSearchQuery(query)
        searchAndRemember()
    }

    fun removeRecentSearch(query: String) {
        preferences.novelRecentSearches.run { set(RecentSearches.remove(get(), query)) }
    }

    fun clearRecentSearches() {
        preferences.novelRecentSearches.delete()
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
