package eu.kanade.tachiyomi.ui.browse.source.browse

import android.content.res.Configuration
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import eu.kanade.core.preference.asState
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.interactor.ManageFilterPresets
import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.translation.PendingTitleTranslations
import eu.kanade.tachiyomi.data.translation.TranslationEngineManager
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.isNovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.FilterSuggestion
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import logcat.logcat
import mihon.core.viewmodel.StateViewModel
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.model.toMangaUpdate
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.repository.SourcePagingSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.model.TranslationPurpose
import tachiyomi.domain.translation.model.TranslationRequest
import tachiyomi.domain.translation.model.TranslationResult
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.LocalNovelSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.time.Clock
import eu.kanade.tachiyomi.source.model.Filter as SourceModelFilter

class BrowseSourceViewModel(
    private val sourceId: Long,
    listingQuery: String?,
    sourceManager: SourceManager = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val coverCache: CoverCache = Injekt.get(),
    private val getRemoteManga: GetRemoteManga = Injekt.get(),
    private val getDuplicateLibraryManga: GetDuplicateLibraryManga = Injekt.get(),
    private val getCategories: GetCategories = Injekt.get(),
    private val setMangaCategories: SetMangaCategories = Injekt.get(),
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getFavorites: GetFavorites = Injekt.get(),
    private val getLibraryManga: GetLibraryManga = Injekt.get(),
    private val updateManga: UpdateManga = Injekt.get(),
    private val addTracks: AddTracks = Injekt.get(),
    private val getIncognitoState: GetIncognitoState = Injekt.get(),
    private val manageFilterPresets: ManageFilterPresets = Injekt.get(),
    private val translationEngineManager: TranslationEngineManager = Injekt.get(),
    private val translationPreferences: TranslationPreferences = Injekt.get(),
) : StateViewModel<BrowseSourceViewModel.State>(State(Listing.valueOf(listingQuery))) {

    companion object {
        val SOURCE_ID_KEY = CreationExtras.Key<Long>()
        val LISTING_QUERY_KEY = CreationExtras.Key<String?>()

        val Factory = viewModelFactory {
            initializer {
                BrowseSourceViewModel(
                    sourceId = get(SOURCE_ID_KEY)!!,
                    listingQuery = get(LISTING_QUERY_KEY),
                )
            }
        }
    }

    var displayMode by sourcePreferences.sourceDisplayMode.asState(viewModelScope)

    val titleMaxLines by libraryPreferences.titleMaxLines.asState(viewModelScope)

    val source = sourceManager.getOrStub(sourceId)

    // Current page number from paging source
    val currentPage: StateFlow<Int> = tachiyomi.data.source.BaseSourcePagingSource.currentPage

    // Initial page for jump-to-page feature - triggers pager recreation when changed
    private val _initialPage = MutableStateFlow(1L)
    val initialPage: StateFlow<Long> = _initialPage.asStateFlow()

    // Target end page for page range loading - when set, pages will auto-load until this page is reached
    private val _targetEndPage = MutableStateFlow<Int?>(null)
    val targetEndPage: StateFlow<Int?> = _targetEndPage.asStateFlow()

    // Forces pager recreation after file-system updates or repeated local browse submissions.
    private val refreshGeneration = MutableStateFlow(0L)

    private val localBrowseLock = Any()
    private var localPagerToken: Any? = null
    private var localPagingToken: Any? = null
    private var localBrowseSnapshot: LocalNovelBrowseSnapshot? = null

    /**
     * Jump to a specific page. This recreates the pager starting from that page.
     * Note: Previous pages won't be loaded, so scrolling up will stop at the jump point.
     */
    fun jumpToPage(page: Int) {
        if (page > 0) {
            invalidateLocalBrowseSelection()
            _initialPage.value = page.toLong()
            refreshLocalBrowsePager()
        }
    }

    /**
     * Load a range of pages from startPage to endPage.
     * This sets the initial page and a target end page which signals the UI to continue loading.
     */
    fun loadPageRange(startPage: Int, endPage: Int) {
        if (startPage > 0 && endPage >= startPage) {
            _targetEndPage.value = endPage
            jumpToPage(startPage)
        }
    }

    /**
     * Clear the target end page (called when range loading is complete or cancelled).
     */
    fun clearTargetEndPage() {
        _targetEndPage.value = null
    }

    // Filter Preset Management - declared before init to avoid NPE
    private val _filterPresets = MutableStateFlow<List<FilterPreset>>(emptyList())
    val filterPresets: StateFlow<List<FilterPreset>> = _filterPresets.asStateFlow()

    // Early chips remain usable before JS filter definitions arrive. Replay only these state
    // transitions (never requests or preference writes) against the hydrated definitions once.
    private val filterInitializationLock = Any()
    private val filterInitializationUpdates = mutableListOf<(State) -> State>()

    // Cached categories for fast access - loaded once and kept in memory
    private val cachedCategories = MutableStateFlow<List<Category>>(emptyList())

    // Remember last selected category IDs for re-use
    private var lastSelectedCategoryIds: List<Long> = emptyList()

    // Auto-apply filter presets as a StateFlow that updates when preference changes
    val autoApplyFilterPresets: StateFlow<Boolean> = sourcePreferences.autoApplyFilterPresets
        .changes()
        .stateIn(viewModelScope, SharingStarted.Lazily, sourcePreferences.autoApplyFilterPresets.get())

    init {
        // Load filter presets from storage
        refreshFilterPresets()

        // Preload categories in background for fast access when adding favorites
        viewModelScope.launch {
            cachedCategories.value = getCategories.subscribe()
                .firstOrNull()
                ?.filterNot { it.isSystemCategory }
                .orEmpty()
        }

        // Sync page load delay preference with paging source
        viewModelScope.launch {
            sourcePreferences.pageLoadDelay.changes().collect { delaySeconds ->
                tachiyomi.data.source.BaseSourcePagingSource.pageLoadDelayMs = delaySeconds * 1000L
            }
        }

        if (source is CatalogueSource) {
            val initialState = state.value
            viewModelScope.launchIO {
                val initialFilters = if (source is JsSource) {
                    source.getFilterListAsync()
                } else {
                    source.getFilterList()
                }

                withUIContext {
                    synchronized(filterInitializationLock) {
                        val defaultPreset = _filterPresets.value
                            .firstOrNull { it.isDefault }
                            ?.takeIf { manageFilterPresets.getAutoApplyEnabled() }
                        if (defaultPreset != null) {
                            ManageFilterPresets.applyPresetState(initialFilters, defaultPreset.filterState)
                            logcat(LogPriority.INFO) { "BrowseSource: Default preset applied on init" }
                        }
                        val query = (initialState.listing as? Listing.Search)?.query
                        val listing = when {
                            defaultPreset != null -> Listing.Search(query, initialFilters, defaultPreset.id)
                            initialState.listing is Listing.Search ->
                                initialState.listing.copy(filters = initialFilters)
                            else -> initialState.listing
                        }
                        val initialized = initialState.copy(
                            listing = listing,
                            filters = initialFilters,
                            pendingFilters = initialFilters,
                            toolbarQuery = query,
                        )
                        val replayed = filterInitializationUpdates.fold(initialized) { state, transition ->
                            transition(state)
                        }
                        filterInitializationUpdates.clear()
                        mutableState.update {
                            // Keep unrelated live state, including whichever sheet is currently open.
                            it.copy(
                                listing = replayed.listing,
                                filters = replayed.filters,
                                pendingFilters = replayed.pendingFilters,
                                toolbarQuery = replayed.toolbarQuery,
                                pendingPreset = replayed.pendingPreset,
                                appliedPresetQuery = replayed.appliedPresetQuery,
                                filtersInitialized = true,
                            )
                        }
                    }
                }
            }
        }

        if (!getIncognitoState.await(source.id)) {
            sourcePreferences.lastUsedSource.set(source.id)
        }
    }

    /**
     * Flow of Pager flow tied to [State.listing] and [State.filters].
     *
     * Filters are stored in [State.filters] (the single source of truth). Historically,
     * [Listing.Search.filters] could get out of sync, causing default presets to not apply
     * until the user performed a new search.
     *
     * Note: We use hashCode for comparison because FilterList.equals() always returns false
     * to force recomposition, but we only want new Pagers when filters actually change.
     */
    private val hideInLibraryItems = sourcePreferences.hideInLibraryItems.get()

    val mangaPagerFlowFlow = kotlinx.coroutines.flow.combine(
        state.map { Triple(it.listing.query, it.filters, it.filters.hashCode()) }
            .distinctUntilChanged { old, new -> old.first == new.first && old.third == new.third },
        _initialPage,
        refreshGeneration,
    ) { (query, filters, _), startPage, _ ->
        logcat(LogPriority.DEBUG) {
            "Creating new Pager for query='$query', filters=${filters.hashCode()}, startPage=$startPage"
        }
        // Set both generation and displayed current page to this pager's start page.
        tachiyomi.data.source.BaseSourcePagingSource.setInitialPage(startPage.toInt())
        val localPager = beginLocalNovelPager()
        Pager(
            PagingConfig(pageSize = 25),
            initialKey = startPage,
        ) {
            prepareLocalNovelPagingSource(getRemoteManga(sourceId, query ?: "", filters), localPager)
        }.flow.map { pagingData ->
            pagingData.map { manga ->
                observeManga(manga)
            }
                .filter { !hideInLibraryItems || !it.value.favorite }
        }
            .cachedIn(viewModelScope)
    }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyFlow())

    internal fun beginLocalNovelPager(): Any? {
        if (source !is LocalNovelSource) return null
        return synchronized(localBrowseLock) {
            invalidateLocalBrowseSelection()
            Any().also { localPagerToken = it }
        }
    }

    internal fun prepareLocalNovelPagingSource(
        pagingSource: SourcePagingSource,
        pager: Any?,
    ): SourcePagingSource {
        if (source !is LocalNovelSource) return pagingSource
        val token = synchronized(localBrowseLock) {
            if (pager == null || localPagerToken !== pager) return pagingSource
            invalidateLocalBrowseSelection(invalidatePager = false)
            Any().also { localPagingToken = it }
        }
        pagingSource.registerInvalidatedCallback {
            synchronized(localBrowseLock) {
                if (localPagingToken === token) invalidateLocalBrowseSelection(invalidatePager = false)
            }
        }
        (pagingSource as? tachiyomi.data.source.BaseSourcePagingSource)?.onPageReceived = { page, mangas ->
            synchronized(localBrowseLock) {
                if (localPagingToken === token && !pagingSource.invalid) {
                    localBrowseSnapshot?.invalidate()
                    localBrowseSnapshot = LocalNovelBrowseSnapshot(page, mangas)
                    clearLocalBrowseSelection()
                }
            }
        }
        return pagingSource
    }

    internal suspend fun observeManga(manga: Manga): StateFlow<Manga> {
        val flow = getManga.subscribe(manga.url, manga.source)
            .map { current ->
                val row = current ?: manga
                // Keep local row identity generation-owned even when the repository reuses a model instance.
                if (source is LocalNovelSource) row.copy() else row
            }
            .stateIn(viewModelScope)
        synchronized(localBrowseLock) { localBrowseSnapshot?.bind(manga, flow) }
        return flow
    }

    private fun invalidateLocalBrowseSelection(invalidatePager: Boolean = true) {
        if (source !is LocalNovelSource) return
        synchronized(localBrowseLock) {
            if (invalidatePager) localPagerToken = null
            localPagingToken = null
            localBrowseSnapshot?.invalidate()
            localBrowseSnapshot = null
            clearLocalBrowseSelection()
        }
    }

    private fun refreshLocalBrowsePager() {
        // Revoked local authority needs a replacement owner even when distinct query/filter/page inputs are unchanged.
        if (source is LocalNovelSource) refreshGeneration.update { it + 1 }
    }

    private fun clearLocalBrowseSelection() {
        mutableState.update {
            it.copy(selection = emptySet(), dialog = it.dialog.takeUnless { it is Dialog.ConfirmDeleteLocalNovels })
        }
    }

    fun getColumnsPreference(orientation: Int): GridCells {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        val columns = if (isLandscape) {
            libraryPreferences.landscapeColumns
        } else {
            libraryPreferences.portraitColumns
        }.get()
        return if (columns == 0) GridCells.Adaptive(128.dp) else GridCells.Fixed(columns)
    }

    fun resetFilters() {
        if (source !is CatalogueSource) return

        val presetState = manageFilterPresets.getDefaultPresetState(sourceId)
            .takeIf { manageFilterPresets.getAutoApplyEnabled() }

        // Reset pendingFilters to the potentially preset-applied filters. A query introduced by
        // an applied preset is staged for the same Apply/Cancel decision as the filter reset.
        updateFilterState { BrowseSourcePresetState.reset(it, filtersWithState(presetState)) }
    }

    fun setListing(listing: Listing) {
        invalidateLocalBrowseSelection()
        // Reset initial page to 1 when listing changes (e.g., switching between Popular, Latest, Search)
        _initialPage.value = 1L
        _targetEndPage.value = null
        updateFilterState { BrowseSourcePresetState.listingChanged(it, listing) }
        refreshLocalBrowsePager()
    }

    fun setFilters(filters: FilterList) {
        if (source !is CatalogueSource) return
        logcat(LogPriority.DEBUG) {
            "setFilters called (updating pendingFilters), filters hashCode: ${filters.hashCode()}"
        }

        // Snapshot mutable draft inputs only while replay is needed. Updating pendingFilters
        // still does not submit a search.
        val filterState = filters.takeUnless { state.value.filtersInitialized }
            ?.let(ManageFilterPresets::serializeFilters)
        updateFilterState(
            replay = filterState?.let { saved ->
                { state: State -> state.copy(pendingFilters = filtersWithState(saved)) }
            },
        ) {
            it.copy(pendingFilters = filters)
        }
    }

    /** Autocomplete entries for a JS plugin filter; plain sources have none. */
    suspend fun fetchFilterSuggestions(filterKey: String, query: String): List<FilterSuggestion> =
        (source as? JsSource)?.getFilterSuggestions(filterKey, query, state.value.pendingFilters).orEmpty()

    /**
     * Open the filter dialog and copy current applied filters to pendingFilters for editing.
     * Creates a fresh FilterList with copied state to avoid reference sharing issues.
     */
    fun openFilterDialog() {
        if (source !is CatalogueSource) return

        updateFilterState {
            val freshFilters = filtersWithState(ManageFilterPresets.serializeFilters(it.filters))
            it.copy(
                pendingFilters = freshFilters, // Use fresh filters with copied state
                dialog = Dialog.Filter,
            )
        }
    }

    fun search(query: String? = null, filters: FilterList? = null, filterPresetId: Long? = null) {
        if (source !is CatalogueSource) return
        invalidateLocalBrowseSelection()
        logcat(LogPriority.DEBUG) { "search called: query='$query', filters=${filters?.hashCode()}" }

        // Reset initial page to 1 when search/filters change
        _initialPage.value = 1L
        _targetEndPage.value = null

        fun submit(state: State, searchFilters: FilterList?): State = BrowseSourcePresetState.search(
            state,
            query,
            searchFilters,
            filterPresetId,
            (state.listing as? Listing.Search)?.filters ?: source.getFilterList(),
        )
        val filterState = filters.takeUnless { state.value.filtersInitialized }
            ?.let(ManageFilterPresets::serializeFilters)
        updateFilterState(replay = { submit(it, filterState?.let(::filtersWithState)) }) {
            submit(it, filters)
        }
        refreshLocalBrowsePager()
    }

    /** Applies the filter-sheet draft without submitting uncommitted toolbar text. */
    fun applyFilters() {
        if (source !is CatalogueSource) return
        invalidateLocalBrowseSelection()
        _initialPage.value = 1L
        _targetEndPage.value = null
        updateFilterState { BrowseSourcePresetState.apply(it) }
        refreshLocalBrowsePager()
    }

    /** Discards a staged preset and restores the query/filter draft from before the first load. */
    fun dismissFilterDialog() {
        updateFilterState { BrowseSourcePresetState.dismiss(it) }
    }

    fun searchGenre(genreName: String) {
        invalidateLocalBrowseSelection()
        // Reset initial page to 1 when genre search changes
        _initialPage.value = 1L
        _targetEndPage.value = null

        updateFilterState {
            val defaultFilters = source.getFilterList()
            var genreExists = false

            filter@ for (sourceFilter in defaultFilters) {
                if (sourceFilter is SourceModelFilter.Group<*>) {
                    for (filter in sourceFilter.state) {
                        if (filter is SourceModelFilter<*> && filter.name.equals(genreName, true)) {
                            when (filter) {
                                is SourceModelFilter.TriState -> filter.state = 1
                                is SourceModelFilter.CheckBox -> filter.state = true
                                else -> {}
                            }
                            genreExists = true
                            break@filter
                        }
                    }
                } else if (sourceFilter is SourceModelFilter.Select<*>) {
                    val index = sourceFilter.values.filterIsInstance<String>()
                        .indexOfFirst { it.equals(genreName, true) }

                    if (index != -1) {
                        sourceFilter.state = index
                        genreExists = true
                        break
                    }
                }
            }

            val listing = if (genreExists) {
                Listing.Search(query = null, filters = defaultFilters)
            } else {
                Listing.Search(query = genreName, filters = defaultFilters)
            }
            BrowseSourcePresetState.listingChanged(it, listing).copy(
                filters = defaultFilters,
                pendingFilters = defaultFilters,
                toolbarQuery = listing.query,
            )
        }
        refreshLocalBrowsePager()
    }

    /**
     * Adds or removes a manga from the library.
     *
     * @param manga the manga to update.
     */
    fun changeMangaFavorite(manga: Manga) {
        viewModelScope.launch {
            var new = manga.copy(
                favorite = !manga.favorite,
                dateAdded = when (manga.favorite) {
                    true -> 0
                    false -> Clock.System.now().toEpochMilliseconds()
                },
            )

            if (!new.favorite) {
                new = new.removeCovers(coverCache)
            } else {
                setMangaDefaultChapterFlags.await(manga)
                addTracks.bindEnhancedTrackers(manga, source)
            }

            updateManga.await(new.toMangaUpdate())

            if (new.favorite) {
                getLibraryManga.addToLibrary(new.id)
            } else {
                getLibraryManga.removeFromLibrary(new.id)
            }
        }
    }

    fun addFavorite(manga: Manga) {
        viewModelScope.launch {
            // Determine the appropriate content type based on source
            val isNovel = source.isNovelSource()
            val contentType = if (isNovel) Category.CONTENT_TYPE_NOVEL else Category.CONTENT_TYPE_MANGA

            // Use cached categories for instant response, filtered by content type
            val allCategories = cachedCategories.value.ifEmpty { getCategories() }
            // Filter categories: show content-type specific + universal (CONTENT_TYPE_ALL) categories
            val categories = allCategories.filter {
                it.contentType == contentType || it.contentType == Category.CONTENT_TYPE_ALL
            }

            val defaultCategoryId = libraryPreferences.defaultCategory.get()
            val defaultCategory = categories.find { it.id == defaultCategoryId.toLong() }

            when {
                // Default category set and matches content type
                defaultCategory != null -> {
                    moveMangaToCategories(manga, defaultCategory)

                    changeMangaFavorite(manga)
                }

                // Automatic 'Default' or no matching categories
                defaultCategoryId == 0 || categories.isEmpty() -> {
                    moveMangaToCategories(manga)

                    changeMangaFavorite(manga)
                }

                // Choose a category - show only matching content type categories
                else -> {
                    // Use last selected categories if available, otherwise fetch from DB
                    val preselectedIds = if (lastSelectedCategoryIds.isNotEmpty()) {
                        lastSelectedCategoryIds
                    } else {
                        getCategories.await(manga.id).map { it.id }
                    }
                    setDialog(
                        Dialog.ChangeMangaCategory(
                            manga,
                            categories.mapAsCheckboxState { it.id in preselectedIds },
                        ),
                    )
                }
            }
        }
    }

    /**
     * Save selected category IDs for re-use in subsequent category selections.
     */
    fun rememberCategorySelection(categoryIds: List<Long>) {
        lastSelectedCategoryIds = categoryIds
    }

    /**
     * Get user categories.
     *
     * @return List of categories, not including the default category
     */
    suspend fun getCategories(): List<Category> {
        // Use cached categories for fast access - they're preloaded in init
        val cached = cachedCategories.value
        return if (cached.isNotEmpty()) {
            cached
        } else {
            // Fallback to fresh query if cache not yet populated
            getCategories.subscribe()
                .firstOrNull()
                ?.filterNot { it.isSystemCategory }
                .orEmpty()
        }
    }

    suspend fun getDuplicateLibraryManga(manga: Manga): List<MangaWithChapterCount> {
        return getDuplicateLibraryManga.invoke(manga)
    }

    private fun moveMangaToCategories(manga: Manga, vararg categories: Category) {
        moveMangaToCategories(manga, categories.filter { it.id != 0L }.map { it.id })
    }

    fun moveMangaToCategories(manga: Manga, categoryIds: List<Long>) {
        viewModelScope.launchIO {
            setMangaCategories.await(
                mangaId = manga.id,
                categoryIds = categoryIds.toList(),
            )
        }
    }

    fun openFilterSheet() {
        openFilterDialog()
    }

    fun openPresetSheet() {
        // Refresh presets from storage when opening sheet
        refreshFilterPresets()
        setDialog(Dialog.FilterPresets)
    }

    /** The preset list is opened from the filter sheet; dismissing it returns to that draft. */
    fun closePresetSheet() {
        setDialog(Dialog.Filter)
    }

    private fun refreshFilterPresets() {
        _filterPresets.value = manageFilterPresets.getPresets(sourceId).presets
    }

    fun saveFilterPreset(name: String, setAsDefault: Boolean, includeSearchText: Boolean) {
        if (source !is CatalogueSource) return

        logcat(LogPriority.DEBUG) {
            "BrowseSource: saveFilterPreset name=$name, setAsDefault=$setAsDefault, sourceId=$sourceId"
        }
        manageFilterPresets.savePreset(
            sourceId = sourceId,
            name = name,
            filters = state.value.pendingFilters, // Save pendingFilters (what user is editing)
            setAsDefault = setAsDefault,
            searchQuery = if (includeSearchText && !setAsDefault) {
                state.value.pendingQuery?.takeIf { it.isNotBlank() }
            } else {
                null
            },
        )
        // Immediately refresh the presets list
        refreshFilterPresets()
        logcat(LogPriority.INFO) { "BrowseSource: Preset '$name' saved" }
    }

    fun loadFilterPreset(presetId: Long) {
        if (source !is CatalogueSource) return
        val preset = manageFilterPresets.getPreset(sourceId, presetId) ?: return
        updateFilterState { BrowseSourcePresetState.stage(it, preset, filtersWithState(preset.filterState)) }
    }

    fun applyFilterPreset(presetId: Long) {
        if (source !is CatalogueSource) return
        val preset = manageFilterPresets.getPreset(sourceId, presetId) ?: return
        invalidateLocalBrowseSelection()
        _initialPage.value = 1L
        _targetEndPage.value = null
        updateFilterState { BrowseSourcePresetState.applyPreset(it, preset, filtersWithState(preset.filterState)) }
        refreshLocalBrowsePager()
    }

    private fun filtersWithState(filterState: String?): FilterList = source.getFilterList().also { filters ->
        if (filterState != null) ManageFilterPresets.applyPresetState(filters, filterState)
    }

    private fun updateFilterState(
        replay: ((State) -> State)? = null,
        transition: (State) -> State,
    ) = synchronized(filterInitializationLock) {
        if (source is CatalogueSource && !state.value.filtersInitialized) {
            filterInitializationUpdates += replay ?: transition
        }
        mutableState.update(transition)
    }

    fun deleteFilterPreset(presetId: Long) {
        logcat(LogPriority.DEBUG) { "BrowseSource: deleteFilterPreset presetId=$presetId" }
        manageFilterPresets.deletePreset(sourceId, presetId)
        // Immediately refresh the presets list
        refreshFilterPresets()
        updateFilterState { state ->
            val listing = state.listing as? Listing.Search
            if (listing?.filterPresetId == presetId) {
                state.copy(listing = listing.copy(filterPresetId = null))
            } else {
                state
            }
        }
        logcat(LogPriority.INFO) { "BrowseSource: Preset deleted" }
    }

    fun setDefaultFilterPreset(presetId: Long?) {
        logcat(LogPriority.DEBUG) { "BrowseSource: setDefaultFilterPreset presetId=$presetId" }
        manageFilterPresets.setDefaultPreset(sourceId, presetId)
        // Immediately refresh the presets list
        refreshFilterPresets()
        logcat(LogPriority.INFO) { "BrowseSource: Default preset set" }
    }

    fun setAutoApplyPresets(enabled: Boolean) {
        logcat(LogPriority.DEBUG) { "BrowseSource: setAutoApplyPresets=$enabled" }
        manageFilterPresets.setAutoApplyEnabled(enabled)
    }

    fun setDialog(dialog: Dialog?) {
        logcat(LogPriority.DEBUG) { "setDialog: ${dialog?.javaClass?.simpleName}" }
        mutableState.update { it.copy(dialog = dialog) }
    }

    fun setToolbarQuery(query: String?) {
        // This is only the unsubmitted toolbar draft; it does not transfer query ownership.
        updateFilterState { it.copy(toolbarQuery = query) }
    }

    sealed class Listing(open val query: String?, open val filters: FilterList) {
        data object Popular : Listing(query = GetRemoteManga.QUERY_POPULAR, filters = FilterList())
        data object Latest : Listing(query = GetRemoteManga.QUERY_LATEST, filters = FilterList())
        data class Search(
            override val query: String?,
            override val filters: FilterList,
            val filterPresetId: Long? = null,
        ) : Listing(query = query, filters = filters)

        companion object {
            fun valueOf(query: String?): Listing {
                return when (query) {
                    GetRemoteManga.QUERY_POPULAR -> Popular
                    GetRemoteManga.QUERY_LATEST -> Latest
                    else -> Search(query = query, filters = FilterList()) // filters are filled in later
                }
            }
        }
    }

    sealed interface Dialog {
        data object Filter : Dialog
        data object FilterPresets : Dialog
        data class RemoveManga(val manga: Manga) : Dialog
        data class AddDuplicateManga(val manga: Manga, val duplicates: List<MangaWithChapterCount>) : Dialog
        data class ChangeMangaCategory(
            val manga: Manga,
            val initialSelection: List<CheckboxState.State<Category>>,
        ) : Dialog
        data class Migrate(val target: Manga, val current: Manga) : Dialog
        data class BulkAddLocalNovels(val categories: List<Category>) : Dialog
        data class ConfirmDeleteLocalNovels(val selection: LocalNovelDeleteSelection) : Dialog
    }

    // Translation
    private var translationJob: kotlinx.coroutines.Job? = null
    private val pendingTranslationIds = PendingTitleTranslations()
    private val translationChannel = Channel<Manga>(Channel.BUFFERED)

    init {
        viewModelScope.launch {
            translationPreferences.translationEnabled().changes().collect { enabled ->
                if (!enabled && state.value.translateTitles) stopTitleTranslation()
            }
        }
    }

    fun toggleTranslateTitles() {
        if (!translationPreferences.translationEnabled().get()) return
        val newState = !state.value.translateTitles
        logcat(LogPriority.DEBUG) { "toggleTranslateTitles: $newState" }
        mutableState.update { it.copy(translateTitles = newState) }

        if (newState) {
            translateCurrentTitles()
        } else {
            stopTitleTranslation()
        }
    }

    /**
     * Called when translate titles is toggled on.
     * Actual translation is UI-driven: when translateTitles=true, grid items call
     * onMangaVisible(manga) on recomposition, which feeds the translation channel.
     * This method clears any stale translations and validates engine readiness.
     */
    private fun translateCurrentTitles() {
        translationJob?.cancel()
        translationJob = viewModelScope.launchIO {
            try {
                val engine = translationEngineManager.getEngine(TranslationPurpose.BROWSE_TITLE)
                    ?: error("Translation engine is not configured")
                val targetLang = translationPreferences.targetLanguage().get()
                logcat { "Translation enabled: engine=${engine.name}, target=$targetLang" }

                // Clear stale translations so items get re-translated with current settings
                mutableState.update { it.copy(translatedTitles = emptyMap(), translationError = null) }
                runTitleTranslationWorker()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                logcat(LogPriority.ERROR) { "Failed to initialize translation: ${e.message}" }
                pendingTranslationIds.clear()
                mutableState.update {
                    it.copy(translateTitles = false, translatingTitles = false, translationError = e.message)
                }
            }
        }
    }

    private suspend fun runTitleTranslationWorker() {
        while (state.value.translateTitles) {
            val batch = mutableListOf(translationChannel.receive())
            delay(500)
            while (batch.size < 10) {
                batch += translationChannel.tryReceive().getOrNull() ?: break
            }
            if (!state.value.translateTitles) continue

            val engine = translationEngineManager.resolve(TranslationPurpose.BROWSE_TITLE).engine
            val toTranslate = batch.filterNot { state.value.translatedTitles.containsKey(it.id) }.distinctBy { it.id }
            if (toTranslate.isEmpty()) continue

            mutableState.update { it.copy(translatingTitles = true) }
            val result = translationEngineManager.translate(
                TranslationPurpose.BROWSE_TITLE,
                TranslationRequest(
                    texts = toTranslate.map { it.title },
                    sourceLanguage = translationPreferences.sourceLanguage().get(),
                    targetLanguage = translationPreferences.targetLanguage().get(),
                ),
            )
            when (result) {
                is TranslationResult.Success -> {
                    val translated = toTranslate.mapIndexedNotNull { index, manga ->
                        result.translatedTexts.getOrNull(index)?.trim()
                            ?.takeIf { it.isNotEmpty() && it != manga.title }
                            ?.let { manga.id to it }
                    }.toMap()
                    mutableState.update { it.copy(translatedTitles = it.translatedTitles + translated) }
                }
                is TranslationResult.Error -> error(result.message)
            }
            pendingTranslationIds.complete(toTranslate.map { it.id })
            mutableState.update { it.copy(translatingTitles = false) }
            if (engine.isRateLimited) {
                delay(translationPreferences.rateLimitDelayMs().get().toLong())
            }
        }
    }

    private fun stopTitleTranslation() {
        translationJob?.cancel()
        translationJob = null
        while (translationChannel.tryReceive().isSuccess) {
            // Drain queued items so enabling again starts from the visible list.
        }
        pendingTranslationIds.clear()
        mutableState.update { it.copy(translateTitles = false, translatingTitles = false) }
    }

    fun clearTranslationError() {
        mutableState.update { it.copy(translationError = null) }
    }

    /**
     * Translate a single manga title
     */
    fun translateManga(manga: Manga) {
        if (!state.value.translateTitles || !translationPreferences.translationEnabled().get()) return
        if (state.value.translatedTitles.containsKey(manga.id)) return
        if (!pendingTranslationIds.add(manga.id)) return
        if (translationChannel.trySend(manga).isFailure) pendingTranslationIds.complete(listOf(manga.id))
    }

    /**
     * Translate a batch of manga titles (Deprecated, use translateManga)
     */
    fun translateTitles(mangaList: List<Manga>) {
        mangaList.forEach { translateManga(it) }
    }

    // Mass Import / Selection Mode
    fun toggleSelectionMode() {
        mutableState.update { it.copy(selectionMode = !it.selectionMode, selection = emptySet()) }
    }

    fun toggleSelection(manga: Manga) {
        mutableState.update { state ->
            val newSelection = state.selection.toMutableSet()
            if (manga in newSelection) {
                newSelection.remove(manga)
            } else {
                newSelection.add(manga)
            }
            state.copy(selection = newSelection)
        }
    }

    fun selectAll(mangaList: List<Manga>) {
        mutableState.update { state ->
            // For local novel source include all items (favorites too, for delete/refresh operations).
            val candidates = if (source is LocalNovelSource) mangaList else mangaList.filter { !it.favorite }
            state.copy(selection = state.selection + candidates)
        }
    }

    fun clearSelection() {
        mutableState.update { it.copy(selection = emptySet()) }
    }

    fun openMassImportDialog() {
        mutableState.update { it.copy(selection = emptySet(), selectionMode = false) }
        setDialog(null)
    }

    fun showBulkAddLocalNovelsDialog() {
        viewModelScope.launchIO {
            val cats = getCategories.await().filter {
                it.contentType == Category.CONTENT_TYPE_ALL || it.contentType == Category.CONTENT_TYPE_NOVEL
            }
            setDialog(Dialog.BulkAddLocalNovels(cats.toList()))
        }
    }

    fun showDeleteLocalNovelsDialog(): Boolean {
        if (source !is LocalNovelSource) return false
        val shown = synchronized(localBrowseLock) {
            val selected = state.value.selection
            val snapshot = localBrowseSnapshot?.takeIf { it.isCurrent() }
            val targets = selected.mapNotNull { snapshot?.target(it) }
            if (snapshot == null || selected.isEmpty() || targets.size != selected.size) {
                invalidateLocalBrowseSelection()
                false
            } else {
                setDialog(Dialog.ConfirmDeleteLocalNovels(LocalNovelDeleteSelection(snapshot, targets.toList())))
                true
            }
        }
        if (!shown) refreshBrowseResults()
        return shown
    }

    fun deleteLocalNovels(
        selection: LocalNovelDeleteSelection,
        onComplete: (LocalNovelDeleteResult) -> Unit = {},
    ): Job? {
        val localSource = source as? LocalNovelSource ?: return null
        val accepted = synchronized(localBrowseLock) {
            val dialog = state.value.dialog as? Dialog.ConfirmDeleteLocalNovels
            val current = dialog?.selection === selection && localBrowseSnapshot === selection.snapshot &&
                selection.snapshot.isCurrent()
            clearLocalBrowseSelection()
            current
        }
        if (!accepted) {
            onComplete(LocalNovelDeleteResult(failed = selection.targets.size))
            return null
        }
        return viewModelScope.launchIO {
            try {
                val result = LocalNovelDeletion(localSource, updateManga, getLibraryManga, coverCache)
                    .delete(selection.targets) {
                        synchronized(localBrowseLock) {
                            localBrowseSnapshot === selection.snapshot && selection.snapshot.isCurrent()
                        }
                    }
                onComplete(result)
            } finally {
                refreshBrowseResults()
            }
        }
    }

    fun refreshLocalNovelCovers(mangas: Set<Manga>, onComplete: (Int) -> Unit) {
        val localSource = source as? LocalNovelSource ?: return
        viewModelScope.launchIO {
            var refreshed = 0
            mangas.forEach { manga ->
                val coverUri = localSource.refreshCover(manga.toSManga())
                if (coverUri != null) {
                    updateManga.await(
                        MangaUpdate(
                            id = manga.id,
                            thumbnailUrl = coverUri,
                            coverLastModified = java.time.Instant.now().toEpochMilli(),
                        ),
                    )
                    refreshed++
                }
            }
            clearSelection()
            refreshBrowseResults()
            onComplete(refreshed)
        }
    }

    fun refreshBrowseResults() {
        invalidateLocalBrowseSelection()
        refreshGeneration.update { it + 1 }
    }

    fun massImportToCategory(categoryId: Long?) {
        viewModelScope.launchIO {
            val selection = state.value.selection
            selection.forEach { manga ->
                // Add to favorites
                val newManga = manga.copy(
                    favorite = true,
                    dateAdded = java.time.Instant.now().toEpochMilli(),
                )
                updateManga.await(newManga.toMangaUpdate())
                setMangaDefaultChapterFlags.await(manga)
                addTracks.bindEnhancedTrackers(manga, source)

                // Set category if specified
                if (categoryId != null && categoryId != 0L) {
                    setMangaCategories.await(manga.id, listOf(categoryId))
                }
            }
            // Clear selection and exit selection mode
            mutableState.update { it.copy(selection = emptySet(), selectionMode = false) }
            setDialog(null)
        }
    }

    @Immutable
    data class State(
        val listing: Listing,
        val filters: FilterList = FilterList(),
        val pendingFilters: FilterList = FilterList(), // Filters being edited in dialog
        val filtersInitialized: Boolean = false, // An empty filter definition list is also ready.
        val toolbarQuery: String? = null,
        val pendingPreset: PendingPreset? = null,
        val appliedPresetQuery: String? = null,
        val dialog: Dialog? = null,
        val selectionMode: Boolean = false,
        val selection: Set<Manga> = emptySet(),
        val translateTitles: Boolean = false,
        val translatedTitles: Map<Long, String> = emptyMap(),
        val translatingTitles: Boolean = false,
        val translationError: String? = null,
    ) {
        val isUserQuery get() = listing is Listing.Search && !listing.query.isNullOrEmpty()

        /** Query the filter sheet would apply; unsubmitted toolbar text is deliberately excluded. */
        val pendingQuery get() = BrowseSourcePresetState.pendingQuery(this)
    }

    @Immutable
    data class PendingPreset(
        val presetId: Long? = null,
        val query: String?,
        val previousToolbarQuery: String?,
        val previousFilters: FilterList,
        val dropsQuery: Boolean = false,
    )
}
