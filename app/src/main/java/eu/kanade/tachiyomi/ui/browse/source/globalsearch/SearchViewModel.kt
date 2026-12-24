package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.produceState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.isNovelSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.domain.manga.model.toDomainManga
import tachiyomi.core.common.preference.toggle
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal

abstract class SearchViewModel(
    initialState: State = State(),
    private val preferences: SourcePreferences,
    private val sourceManager: SourceManager,
    private val networkToLocalManga: NetworkToLocalManga,
    private val getManga: GetManga,
    private val jsPluginManager: JsPluginManager,
    private val filterNsfwSources: Boolean = true,
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow(initialState)

    // Subclasses can't touch the backing field (Kotlin forbids a visibility modifier on one),
    // so state writes from them go through here.
    protected fun updateState(function: (State) -> State) {
        state.update(function)
    }

    private val coroutineDispatcher = Dispatchers.IO.limitedParallelism(5)
    private var searchJob: Job? = null

    private val enabledLanguages = preferences.enabledLanguages.get()
    private val disabledSources = preferences.disabledSources.get()
    protected val pinnedSources = preferences.pinnedSources.get()

    // Group name -> member source ids
    protected val sourceGroups: Map<String, Set<String>> =
        preferences.groupPinnedSources.get()
            .groupBy({ it.substringBeforeLast("|") }, { it.substringAfterLast("|") })
            .mapValues { (_, ids) -> ids.toSet() }

    private var lastQuery: String? = null
    private var lastSourceFilter: SourceFilter? = null

    open val sortComparator = { map: Map<Source, SearchItemResult> ->
        compareBy<Source>(
            { (map[it] as? SearchItemResult.Success)?.isEmpty ?: true },
            { "${it.id}" !in pinnedSources },
            { "${it.name.lowercase()} (${it.lang})" },
        )
    }

    init {
        state.update { it.copy(pinGroups = sourceGroups.keys.sorted()) }
        viewModelScope.launch {
            preferences.globalSearchFilterState.changes().collectLatest { filterState ->
                state.update { it.copy(onlyShowHasResults = filterState) }
            }
        }
        if (filterNsfwSources) {
            var lastShowNsfw = preferences.showNsfwSource.get()
            viewModelScope.launch {
                preferences.showNsfwSource.changes()
                    .distinctUntilChanged()
                    .collectLatest { showNsfw ->
                        if (showNsfw == lastShowNsfw) return@collectLatest
                        lastShowNsfw = showNsfw
                        lastQuery = null
                        if (!showNsfw) {
                            state.update { current ->
                                val filteredItems = current.items.filterKeys(::isSourceAllowedByNsfw)
                                if (filteredItems.size == current.items.size) {
                                    current
                                } else {
                                    current.copy(items = filteredItems.toSortedMap(sortComparator(filteredItems)))
                                }
                            }
                        }
                    }
            }
        }
    }

    private fun isSourceAllowedByNsfw(source: Source): Boolean {
        return source.isLocal() || (jsPluginManager.contentWarningForSource(source.id) ?: 0) < 2
    }

    @Composable
    fun getManga(initialManga: Manga): androidx.compose.runtime.State<Manga> {
        return produceState(initialValue = initialManga) {
            getManga.subscribe(initialManga.url, initialManga.source)
                .filterNotNull()
                .collectLatest { manga ->
                    value = manga
                }
        }
    }

    open fun getEnabledSources(): List<Source> {
        val showNsfw = !filterNsfwSources || preferences.showNsfwSource.get()
        return sourceManager.getAll()
            .filter { (it.lang in enabledLanguages || it.isLocal()) && "${it.id}" !in disabledSources }
            .filter { showNsfw || isSourceAllowedByNsfw(it) }
            .sortedWith(
                compareBy(
                    { "${it.id}" !in pinnedSources },
                    { "${it.name.lowercase()} (${it.lang})" },
                ),
            )
    }

    fun updateSearchQuery(query: String?) {
        // Clearing global search returns to history. Migration keeps its source results.
        if (query.isNullOrEmpty() && state.value.from == null) {
            searchJob?.cancel()
            lastQuery = null
            state.update { it.copy(searchQuery = query, items = emptyMap()) }
            return
        }
        state.update { it.copy(searchQuery = query) }
    }

    fun setSourceFilter(filter: SourceFilter) {
        state.update { it.copy(sourceFilter = filter) }
        search()
    }

    fun toggleFilterResults() {
        preferences.globalSearchFilterState.toggle()
    }

    fun search() = search(getEnabledSources())

    protected fun search(sources: List<Source>) {
        val query = state.value.searchQuery
        val sourceFilter = state.value.sourceFilter

        if (query.isNullOrBlank()) return

        val sameQuery = this.lastQuery == query
        if (sameQuery && this.lastSourceFilter == sourceFilter) return

        this.lastQuery = query
        this.lastSourceFilter = sourceFilter

        searchJob?.cancel()

        // Reuse previous results if possible
        if (sameQuery) {
            val existingResults = state.value.items
            updateItems(
                sources
                    .associateWith { existingResults[it] ?: SearchItemResult.Loading },
            )
        } else {
            updateItems(
                sources
                    .associateWith { SearchItemResult.Loading },
            )
        }

        searchJob = viewModelScope.launchIO {
            sources.map { source ->
                async {
                    if (state.value.items[source] !is SearchItemResult.Loading) {
                        return@async
                    }

                    try {
                        val page = withContext(coroutineDispatcher) {
                            source.getSearchManga(1, query, source.getFilterList())
                        }

                        val titles = page.mangas
                            .map { it.toDomainManga(source.id, source.isNovelSource()) }
                            .distinctBy { it.url }
                            .let { networkToLocalManga(it) }

                        updateItem(source, SearchItemResult.Success(titles))
                    } catch (e: Exception) {
                        updateItem(source, SearchItemResult.Error(e))
                    } catch (e: LinkageError) {
                        // Outdated/incompatible extensions throw LinkageError subtypes
                        // (NoClassDefFoundError, NoSuchMethodError, etc.) rather than Exception.
                        // Catching only Exception let one broken source crash the whole global
                        // search instead of failing just that source.
                        updateItem(source, SearchItemResult.Error(e))
                    }
                }
            }
                .awaitAll()
        }
    }

    private fun updateItems(items: Map<Source, SearchItemResult>) {
        state.update {
            it.copy(
                items = items
                    .toSortedMap(sortComparator(items)),
            )
        }
    }

    private fun CoroutineScope.updateItem(source: Source, result: SearchItemResult) {
        if (!isActive || source !in getEnabledSources()) return
        state.update { currentState ->
            if (!isActive) return@update currentState
            if (filterNsfwSources && !preferences.showNsfwSource.get() && !isSourceAllowedByNsfw(source)) {
                return@update currentState
            }
            val items = currentState.items + (source to result)
            currentState.copy(items = items.toSortedMap(sortComparator(items)))
        }
    }

    fun setMigrateDialog(currentId: Long, target: Manga) {
        viewModelScope.launchIO {
            val current = getManga.await(currentId) ?: return@launchIO
            state.update { it.copy(dialog = Dialog.Migrate(target, current)) }
        }
    }

    fun clearDialog() {
        state.update { it.copy(dialog = null) }
    }

    @Immutable
    data class State(
        val from: Manga? = null,
        val searchQuery: String? = null,
        val sourceFilter: SourceFilter = SourceFilter.PinnedOnly,
        val pinGroups: List<String> = emptyList(),
        val onlyShowHasResults: Boolean = false,
        val items: Map<Source, SearchItemResult> = mapOf(),
        val dialog: Dialog? = null,
    ) {
        val progress: Int = items.count { it.value !is SearchItemResult.Loading }
        val total: Int = items.size
        val filteredItems = items.filter { (_, result) -> result.isVisible(onlyShowHasResults) }
    }

    sealed interface Dialog {
        data class Migrate(val target: Manga, val current: Manga) : Dialog
    }
}

sealed interface SourceFilter {
    data object All : SourceFilter
    data object PinnedOnly : SourceFilter
    data class Group(val name: String) : SourceFilter
}

sealed interface SearchItemResult {
    data object Loading : SearchItemResult

    data class Error(
        val throwable: Throwable,
    ) : SearchItemResult

    data class Success(
        val result: List<Manga>,
    ) : SearchItemResult {
        val isEmpty: Boolean
            get() = result.isEmpty()
    }

    fun isVisible(onlyShowHasResults: Boolean): Boolean {
        return !onlyShowHasResults || (this is Success && !this.isEmpty)
    }
}
