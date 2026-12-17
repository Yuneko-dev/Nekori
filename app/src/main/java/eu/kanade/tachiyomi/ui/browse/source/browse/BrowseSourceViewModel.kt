package eu.kanade.tachiyomi.ui.browse.source.browse

import android.content.res.Configuration
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.core.preference.asState
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.interactor.ManageFilterPresets
import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.translation.PendingTitleTranslations
import eu.kanade.tachiyomi.data.translation.TranslationEngineManager
import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.isNovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.FilterSuggestion
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import mihon.data.source.PluginSourcePagingSource
import mihon.domain.source.CanonicalPluginPresets
import mihon.presentation.source.PluginSuggestions
import mihon.source.model.CanonicalPluginInputs
import mihon.source.model.PluginBrowseState
import mihon.source.model.PluginHomepage
import mihon.source.model.PluginHomepageAction
import mihon.source.model.PluginHomepageEntry
import mihon.source.model.PluginInputKind
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.PluginInputValues
import mihon.source.model.PluginPendingText
import mihon.source.model.SubmittedPluginListing
import mihon.source.model.inputFields
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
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
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.model.toMangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.repository.SourcePagingSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.model.TranslationPurpose
import tachiyomi.domain.translation.model.TranslationRequest
import tachiyomi.domain.translation.model.TranslationResult
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.LocalNovelSource
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import eu.kanade.tachiyomi.source.model.Filter as SourceModelFilter

@AssistedInject
class BrowseSourceViewModel(
    @Assisted private val sourceId: Long,
    @Assisted listingQuery: String?,
    sourceManager: SourceManager,
    private val sourcePreferences: SourcePreferences,
    private val libraryPreferences: LibraryPreferences,
    private val coverCache: CoverCache,
    private val getRemoteManga: GetRemoteManga,
    private val getDuplicateLibraryManga: GetDuplicateLibraryManga,
    private val getCategories: GetCategories,
    private val setMangaCategories: SetMangaCategories,
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags,
    private val getManga: GetManga,
    private val getFavorites: GetFavorites,
    private val getLibraryManga: GetLibraryManga,
    private val updateManga: UpdateManga,
    private val getIncognitoState: GetIncognitoState,
    private val manageFilterPresets: ManageFilterPresets,
    private val translationEngineManager: TranslationEngineManager,
    private val translationPreferences: TranslationPreferences,
    @Assisted private val inheritedSessionId: String?,
    private val workflowSessions: PluginWorkflowSessions,
    private val mangaRepository: MangaRepository,
    private val networkToLocalManga: NetworkToLocalManga,
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow(State(Listing.valueOf(listingQuery)))

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey(Factory::class)
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(
            sourceId: Long,
            listingQuery: String?,
            inheritedSessionId: String? = null,
        ): BrowseSourceViewModel
    }

    var displayMode by sourcePreferences.sourceDisplayMode.asState(viewModelScope)

    val titleMaxLines by libraryPreferences.titleMaxLines.asState(viewModelScope)

    val source = sourceManager.getOrStub(sourceId)

    private var pluginLease: PluginWorkflowSessions.Lease? = null
    val sessionId: String? get() = pluginLease?.sessionId
    val foregroundSource get() = pluginLease?.source ?: source
    internal var pluginSuggestions: PluginSuggestions? = null
        private set
    private var pluginLoadJob: Job? = null
    private var failedFilterStamp: Long? = null
    private var rawPluginHomepage: PluginHomepage? = null

    @Volatile
    private var loadedContextStamp: Long? = null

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
    private val _filterPresets = MutableStateFlow(manageFilterPresets.getPresets(sourceId).presets)
    val filterPresets: StateFlow<List<FilterPreset>> = _filterPresets.asStateFlow()

    // Early chips remain usable before JS filter definitions arrive. Replay only these state
    // transitions (never requests or preference writes) against the hydrated definitions once.
    private val filterInitializationLock = Any()
    private val filterInitializationUpdates = mutableListOf<(State) -> State>()

    // Cached categories for fast access - loaded once and kept in memory
    private val cachedCategories = MutableStateFlow<List<Category>>(emptyList())

    // Remember last selected category IDs for re-use
    private var lastSelectedCategoryIds: List<Long> = emptyList()

    /**
     * Reloads plugin inputs only when the source context stamp changed (e.g. after editing plugin
     * settings), preventing full list reloads and scroll resets when returning from a novel screen.
     */
    fun reloadPluginInputsIfContextChanged() {
        val plugin = source as? JsSource ?: return
        if (pluginLoadJob?.isActive == true) return
        val loadedStamp = loadedContextStamp
        val currentStamp = runCatching { plugin.contextStamp(sessionId) }.getOrNull()
        val currentState = state.value
        val retryFilters = currentState.pluginFilterError &&
            currentStamp != null &&
            currentStamp == failedFilterStamp
        if (currentState.pluginLoadError || retryFilters || loadedStamp == null || currentStamp != loadedStamp) {
            reloadPluginInputs(retryFilters = retryFilters)
        }
    }

    /** Explicit reload after returning from settings; old requests/suggestions cannot acquire the new context. */
    fun reloadPluginInputs(retryFilters: Boolean = false) {
        val plugin = source as? JsSource ?: return
        pluginLoadJob?.cancel()
        pluginSuggestions?.clear()
        val retry = state.value.takeIf { retryFilters && it.pluginFilterError }?.pluginBrowse
        state.update {
            // An editor belongs to one schema; a late Apply must not submit its old options.
            it.copy(
                dialog = it.dialog.takeUnless { dialog -> dialog == Dialog.Filter || dialog == Dialog.FilterPresets },
                pluginBrowse = it.pluginBrowse?.dismiss(),
                pluginUncommittedText = emptyMap(),
                pluginFormError = false,
                filtersInitialized = false,
                pluginLoading = retry == null || retry.request?.filters != null || retry.filtersNeedReview,
                pluginLoadError = false,
                pluginFilterError = false,
            )
        }
        pluginLoadJob = viewModelScope.launch {
            try {
                if (pluginLease == null) {
                    pluginLease = workflowSessions.acquire(plugin, inheritedSessionId)
                }
                if (pluginSuggestions == null) {
                    pluginSuggestions = PluginSuggestions(
                        viewModelScope,
                        plugin,
                        sessionId,
                        PluginInputSchemaKind.FILTER,
                        contextStamp = { plugin.contextStamp(sessionId) },
                        read = { key, query, values ->
                            plugin.readSuggestions(PluginInputSchemaKind.FILTER, key, query, values, sessionId)
                        },
                    )
                }
                val stamp = plugin.contextStamp(sessionId)
                // A filter-only retry must not restart an unfiltered pager or reuse a stale homepage.
                val homepage = if (retry != null && stamp == failedFilterStamp) {
                    rawPluginHomepage ?: retry.homepage
                } else {
                    if (retry != null) state.update { it.copy(pluginLoading = true) }
                    withIOContext { plugin.readHomepage(sessionId) }
                }
                val preset = manageFilterPresets.getPresets(sourceId).presets.firstOrNull { it.isDefault }

                suspend fun publish(schema: CanonicalPluginInputs?, pending: Boolean = false) {
                    currentCoroutineContext().ensureActive()
                    check(stamp == plugin.contextStamp(sessionId)) { "Source context changed during input loading" }
                    synchronized(filterInitializationLock) {
                        rawPluginHomepage = homepage
                        val visibleHomepage = visiblePluginHomepage(homepage, hideCustomHomepageChips())
                        val current = state.value
                        val previous = current.pluginBrowse
                        // A failed refresh never silently widens a previously filtered search.
                        val inputs = schema ?: previous?.inputs ?: CanonicalPluginInputs(
                            persistentListOf(),
                            persistentMapOf(),
                        )
                        var loaded = if (previous == null) {
                            val preferred = when (current.listing) {
                                Listing.Latest -> PluginHomepageAction.Latest
                                else -> null // Ordinary row open is neutral, never an invented Popular action.
                            }
                            PluginBrowseState.initial(
                                visibleHomepage,
                                inputs,
                                (current.listing as? Listing.Search)?.query,
                                preferred,
                            )
                        } else {
                            fun retain(values: PluginInputValues) = CanonicalPluginPresets.restore(
                                inputs,
                                CanonicalPluginPresets.encode(previous.inputs, values),
                            )
                            val action = visibleHomepage.initialAction(previous.rememberedAction)
                            val old = previous.request
                            val applied = old?.filters?.takeUnless { previous.filtersNeedReview }?.let(::retain)
                            val review = previous.filtersNeedReview || (
                                applied != null &&
                                    (applied.incompatibleKeys.isNotEmpty() || inputs.missingChoice(applied.values))
                                )
                            // The previous explicit request may no longer fit the new form. Never run a subset.
                            val request = when {
                                review -> old
                                old is SubmittedPluginListing.Search -> old.copy(filters = applied?.values)
                                else -> action?.let { SubmittedPluginListing.Homepage(it, applied?.values) }
                            }
                            previous.copy(
                                homepage = visibleHomepage,
                                inputs = inputs,
                                request = request,
                                rememberedAction = action,
                                filtersNeedReview = review,
                                draftValues = request?.filters?.takeUnless { review } ?: inputs.values,
                                pending = null,
                            )
                        }
                        if (previous == null && preset != null) {
                            loaded = if (schema == null) {
                                loaded.copy(filtersNeedReview = true)
                            } else {
                                applyPluginPreset(loaded, preset, asDefault = true)
                            }
                        }
                        var result = current.copy(pluginBrowse = loaded)
                        if (!current.filtersInitialized) {
                            result = filterInitializationUpdates.fold(result) { value, transition -> transition(value) }
                            filterInitializationUpdates.clear()
                        }
                        val filterError = !pending && schema == null
                        failedFilterStamp = stamp.takeIf { filterError }
                        if (!pending && !filterError) {
                            loadedContextStamp = stamp
                        }
                        state.value = result.copy(
                            filtersInitialized = !pending,
                            pluginLoading = false,
                            pluginLoadError = false,
                            pluginFilterError = filterError,
                        )
                    }
                }
                // A slow dynamic schema is optional for unfiltered requests. A default preset,
                // however, needs real inputs before the first page to avoid a duplicate search.
                if (state.value.pluginBrowse == null && preset == null) publish(null, pending = true)
                val schema = try {
                    withIOContext { plugin.readInputs(PluginInputSchemaKind.FILTER, sessionId) }
                } catch (_: Exception) {
                    // Plugin replacement may cancel only the RPC, not the screen waiting for it.
                    currentCoroutineContext().ensureActive()
                    null
                }
                publish(schema)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                withUIContext { state.update { it.copy(pluginLoading = false, pluginLoadError = true) } }
            }
        }
    }

    private fun updatePluginState(transition: (PluginBrowseState) -> PluginBrowseState) = updateFilterState { current ->
        current.pluginBrowse?.let { plugin ->
            try {
                current.copy(pluginBrowse = transition(plugin), pluginFormError = false)
            } catch (_: Exception) {
                current.copy(pluginFormError = true)
            }
        } ?: current
    }

    // A live form cannot display or deselect options that disappeared since the last submission.
    private fun CanonicalPluginInputs.missingChoice(selected: PluginInputValues): Boolean =
        definitions.inputFields().any { field ->
            val choices = field.options?.mapTo(hashSetOf()) { it.value } ?: return@any false
            when (val value = selected[field.key]) {
                is PluginInputValue.StringValue -> value.value !in choices
                is PluginInputValue.StringList -> !choices.containsAll(value.value)
                is PluginInputValue.Exclusions ->
                    !choices.containsAll(value.include) || !choices.containsAll(value.exclude)
                else -> false
            }
        }

    private fun pluginPresetValues(plugin: PluginBrowseState, saved: String?): PluginInputValues =
        if (saved == null) {
            plugin.inputs.values
        } else {
            CanonicalPluginPresets.restore(plugin.inputs, saved).let {
                require(it.incompatibleKeys.isEmpty() && !plugin.inputs.missingChoice(it.values)) {
                    "Preset no longer matches the source input schema"
                }
                it.values
            }
        }

    private fun applyPluginPreset(
        plugin: PluginBrowseState,
        preset: FilterPreset,
        asDefault: Boolean,
    ): PluginBrowseState = try {
        val values = pluginPresetValues(plugin, preset.filterState)
        if (asDefault) {
            // Default presets supply filters only, never the saved search query.
            plugin.copy(draftValues = values).apply().copy(presetId = preset.id)
        } else {
            plugin.stage(preset.id, preset.searchQuery, values).apply()
        }
    } catch (_: Exception) {
        plugin.copy(filtersNeedReview = true)
    }

    private fun hideCustomHomepageChips(): Boolean =
        sourceId.toString() in sourcePreferences.hideCustomHomepageChipsSources().get()

    private fun visiblePluginHomepage(raw: PluginHomepage, hideCustom: Boolean): PluginHomepage =
        if (hideCustom) {
            PluginHomepage(raw.entries.filterNot { it is PluginHomepageEntry.Custom }.toPersistentList())
        } else {
            raw
        }

    private fun applyHideCustomHomepageChips(hideCustom: Boolean) {
        val shouldResetPager = synchronized(filterInitializationLock) {
            val raw = rawPluginHomepage ?: return
            val current = state.value
            val previous = current.pluginBrowse ?: return
            val visibleHomepage = visiblePluginHomepage(raw, hideCustom)
            val oldRequest = previous.request
            val (nextRequest, nextRememberedAction) = when {
                hideCustom && oldRequest is SubmittedPluginListing.Homepage &&
                    oldRequest.action is PluginHomepageAction.Custom -> {
                    val fallback = visibleHomepage.initialAction(null)
                    fallback?.let { SubmittedPluginListing.Homepage(it, oldRequest.filters) } to fallback
                }
                !hideCustom && oldRequest == null -> {
                    val recovered = visibleHomepage.initialAction(previous.rememberedAction)
                    recovered?.let { SubmittedPluginListing.Homepage(it) } to recovered
                }
                else -> {
                    val remembered = if (hideCustom && previous.rememberedAction is PluginHomepageAction.Custom) {
                        visibleHomepage.initialAction(null)
                    } else {
                        previous.rememberedAction
                    }
                    oldRequest to remembered
                }
            }
            val next = previous.copy(
                homepage = visibleHomepage,
                request = nextRequest,
                rememberedAction = nextRememberedAction,
            )
            if (next == previous) return
            state.value = current.copy(pluginBrowse = next)
            nextRequest != oldRequest
        }
        if (shouldResetPager) {
            resetPluginPager()
        }
    }

    private fun resetPluginPager() {
        _initialPage.value = 1L
        _targetEndPage.value = null
        refreshGeneration.update { it + 1 }
        pluginSuggestions?.clear()
    }

    internal fun selectPluginHomepage(action: PluginHomepageAction) {
        resetPluginPager()
        updatePluginState { it.select(action) }
    }

    internal fun updatePluginDraft(key: String, value: PluginInputValue) {
        pluginSuggestions?.cancelPending()
        updatePluginState { it.copy(draftValues = it.draftValues.put(key, value)) }
    }

    /** Only editor text, never sent to a source or stored in a preset. Includes off-screen fields. */
    internal fun setPluginUncommittedText(key: String, text: PluginPendingText?) {
        state.update { state ->
            state.copy(
                pluginUncommittedText = if (text == null) {
                    state.pluginUncommittedText - key
                } else {
                    state.pluginUncommittedText + (key to text)
                },
            )
        }
    }

    internal fun queryPluginSuggestions(key: String, query: String) {
        val plugin = state.value.pluginBrowse ?: return
        pluginSuggestions?.query(plugin.inputs, plugin.draftValues, key, query)
    }

    override fun onCleared() {
        pluginSuggestions?.clear()
        pluginLease?.close()
        super.onCleared()
    }

    init {
        viewModelScope.launch {
            manageFilterPresets.getPresetsFlow(sourceId).collect { _filterPresets.value = it }
        }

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

        if (source is JsSource) {
            viewModelScope.launch {
                sourcePreferences.hideCustomHomepageChipsSources().changes()
                    .map { sourceId.toString() in it }
                    .distinctUntilChanged()
                    .collect { hideCustom ->
                        applyHideCustomHomepageChips(hideCustom)
                    }
            }
            reloadPluginInputs()
        } else if (source is CatalogueSource) {
            val initialState = state.value
            viewModelScope.launchIO {
                val initialFilters = source.getFilterList()

                withUIContext {
                    synchronized(filterInitializationLock) {
                        val defaultPreset = manageFilterPresets.getPresets(sourceId).presets.firstOrNull {
                            it.isDefault
                        }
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
                        state.update {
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

    private data class PagerInputs(
        val query: String?,
        val filters: FilterList,
        val hash: Int,
        val pluginRequest: SubmittedPluginListing?,
        val pluginReady: Boolean,
    )

    val mangaPagerFlowFlow = kotlinx.coroutines.flow.combine(
        state.map {
            PagerInputs(
                it.listing.query,
                it.filters,
                it.filters.hashCode(),
                it.pluginBrowse?.request,
                it.pluginBrowse != null && !it.pluginLoading && !it.pluginLoadError && !it.blockedByPluginFilters,
            )
        }.distinctUntilChanged { old, new ->
            if (source is JsSource) {
                old.pluginRequest == new.pluginRequest && old.pluginReady == new.pluginReady
            } else {
                old.query == new.query && old.hash == new.hash
            }
        },
        _initialPage,
        refreshGeneration,
    ) { inputs, startPage, _ ->
        if (source is JsSource && (!inputs.pluginReady || inputs.pluginRequest == null)) {
            return@combine emptyFlow<PagingData<StateFlow<Manga>>>()
        }
        // Set both generation and displayed current page to this pager's start page.
        tachiyomi.data.source.BaseSourcePagingSource.setInitialPage(startPage.toInt())
        val localPager = beginLocalNovelPager()
        Pager(
            PagingConfig(pageSize = 25),
            initialKey = startPage,
        ) {
            if (source is JsSource) {
                PluginSourcePagingSource(source, requireNotNull(inputs.pluginRequest), sessionId, networkToLocalManga)
            } else {
                prepareLocalNovelPagingSource(getRemoteManga(sourceId, inputs.query ?: "", inputs.filters), localPager)
            }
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
        val mapped = getManga.subscribe(manga.url, manga.source)
            .map { current ->
                val row = current ?: manga
                // Keep local row identity generation-owned even when the repository reuses a model instance.
                if (source is LocalNovelSource) row.copy() else row
            }
        val flow = if (source is LocalNovelSource) {
            mapped.stateIn(viewModelScope)
        } else {
            mapped.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds.inWholeMilliseconds), manga)
        }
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
        state.update {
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

        if (source is JsSource) {
            updatePluginState { plugin -> plugin.reset(plugin.inputs.values) }
            if (!state.value.pluginFormError) state.update { it.copy(pluginUncommittedText = emptyMap()) }
            return
        }

        // Reset pendingFilters to the source's own defaults. A query introduced by
        // an applied preset is staged for the same Apply/Cancel decision as the filter reset.
        updateFilterState { BrowseSourcePresetState.reset(it, source.getFilterList()) }
    }

    fun setListing(listing: Listing) {
        if (source is JsSource) {
            when (listing) {
                Listing.Homepage -> reloadPluginInputs()
                Listing.Popular -> selectPluginHomepage(PluginHomepageAction.Popular)
                Listing.Latest -> selectPluginHomepage(PluginHomepageAction.Latest)
                is Listing.Search -> search(listing.query)
            }
            return
        }
        invalidateLocalBrowseSelection()
        // Reset initial page to 1 when listing changes (e.g., switching between Popular, Latest, Search)
        _initialPage.value = 1L
        _targetEndPage.value = null
        updateFilterState { BrowseSourcePresetState.listingChanged(it, listing) }
        refreshLocalBrowsePager()
    }

    fun setFilters(filters: FilterList) {
        if (source is JsSource) return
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

        if (source is JsSource) {
            if (!state.value.pluginInputsReady) return
            updatePluginState(PluginBrowseState::openFilters)
            state.update { it.copy(dialog = Dialog.Filter, pluginUncommittedText = emptyMap()) }
            return
        }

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
        if (source is JsSource) {
            resetPluginPager()
            // If the current preset cannot be validated, an explicit new keyword is a plain search.
            val plain = state.value.blockedByPluginFilters && query != null
            updatePluginState { plugin ->
                val start = if (plain) plugin.copy(request = null, presetId = null) else plugin
                start.search(query)
            }
            return
        }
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
        if (source is JsSource) {
            val current = state.value
            if (current.dialog != Dialog.Filter || !current.pluginInputsReady ||
                current.pluginUncommittedText.isNotEmpty()
            ) {
                return
            }
            resetPluginPager()
            updatePluginState(PluginBrowseState::apply)
            state.update { it.copy(dialog = null, pluginFormError = false) }
            return
        }
        invalidateLocalBrowseSelection()
        _initialPage.value = 1L
        _targetEndPage.value = null
        updateFilterState { BrowseSourcePresetState.apply(it) }
        refreshLocalBrowsePager()
    }

    /** Discards a staged preset and restores the query/filter draft from before the first load. */
    fun dismissFilterDialog() {
        if (source is JsSource) {
            updatePluginState(PluginBrowseState::dismiss)
            state.update { it.copy(dialog = null, pluginUncommittedText = emptyMap()) }
            return
        }
        updateFilterState { BrowseSourcePresetState.dismiss(it) }
    }

    fun searchGenre(genreName: String) {
        if (source is JsSource) {
            resetPluginPager()
            updatePluginState { plugin ->
                val match = plugin.inputs.definitions.inputFields().firstNotNullOfOrNull { field ->
                    field.options?.firstOrNull { it.label.equals(genreName, ignoreCase = true) }?.let { field to it }
                }
                if (match == null) {
                    plugin.search(genreName)
                } else {
                    val (field, option) = match
                    val value = when (field.type) {
                        PluginInputKind.PICKER, PluginInputKind.RADIO -> PluginInputValue.StringValue(option.value)
                        PluginInputKind.CHECKBOX -> PluginInputValue.StringList(persistentListOf(option.value))
                        PluginInputKind.XCHECKBOX -> PluginInputValue.Exclusions(
                            persistentListOf(option.value),
                            persistentListOf(),
                        )
                        else -> null
                    }
                    if (value == null) {
                        plugin.search(genreName)
                    } else {
                        plugin.search("").copy(draftValues = plugin.inputs.values.put(field.key, value)).apply()
                    }
                }
            }
            return
        }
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
                favoriteAt = when (manga.favorite) {
                    true -> null
                    false -> Clock.System.now()
                },
            )

            if (!new.favorite) {
                new.removeCovers(coverCache)
            } else {
                setMangaDefaultChapterFlags.await(manga)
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
        setDialog(Dialog.FilterPresets)
    }

    /** The preset list is opened from the filter sheet; dismissing it returns to that draft. */
    fun closePresetSheet() {
        setDialog(Dialog.Filter)
    }

    private fun refreshFilterPresets() {
        _filterPresets.value = manageFilterPresets.getPresets(sourceId).presets
    }

    private fun presetQuery(setAsDefault: Boolean, includeSearchText: Boolean): String? =
        state.value.pendingQuery?.takeIf { includeSearchText && !setAsDefault && it.isNotBlank() }

    fun saveFilterPreset(
        name: String,
        setAsDefault: Boolean,
        includeSearchText: Boolean,
        favorite: Boolean = true,
    ) {
        if (source !is CatalogueSource) return

        val query = presetQuery(setAsDefault, includeSearchText)
        if (source is JsSource) {
            val plugin = state.value.pluginBrowse ?: return
            if (state.value.pluginUncommittedText.isNotEmpty()) return
            val result = runCatching { CanonicalPluginPresets.encode(plugin.inputs, plugin.draftValues) }
                .mapCatching { snapshot ->
                    manageFilterPresets.savePresetState(
                        sourceId,
                        name,
                        snapshot,
                        setAsDefault,
                        query,
                        favorite,
                    ).getOrThrow()
                }
            state.update { it.copy(pluginFormError = result.isFailure) }
            refreshFilterPresets()
            return
        }

        logcat(LogPriority.DEBUG) {
            "BrowseSource: saveFilterPreset name=$name, setAsDefault=$setAsDefault, sourceId=$sourceId"
        }
        manageFilterPresets.savePreset(
            sourceId = sourceId,
            name = name,
            filters = state.value.pendingFilters, // Save pendingFilters (what user is editing)
            setAsDefault = setAsDefault,
            searchQuery = query,
            favorite = favorite,
        )
        refreshFilterPresets()
        logcat(LogPriority.INFO) { "BrowseSource: Preset '$name' saved" }
    }

    fun findDuplicateFilterPreset(name: String, setAsDefault: Boolean, includeSearchText: Boolean): FilterPreset? {
        if (source !is CatalogueSource) return null
        val query = presetQuery(setAsDefault, includeSearchText)
        if (source is JsSource) {
            val plugin = state.value.pluginBrowse ?: return null
            val snapshot = runCatching { CanonicalPluginPresets.encode(plugin.inputs, plugin.draftValues) }.getOrNull()
                ?: return null
            return manageFilterPresets.findDuplicateState(sourceId, name, snapshot, query)
        }
        return manageFilterPresets.findDuplicate(
            sourceId = sourceId,
            name = name,
            filters = state.value.pendingFilters,
            searchQuery = query,
        )
    }

    fun loadFilterPreset(presetId: Long) {
        if (source !is CatalogueSource) return
        val preset = manageFilterPresets.getPreset(sourceId, presetId) ?: return
        if (source is JsSource) {
            updatePluginState { it.stage(preset.id, preset.searchQuery, pluginPresetValues(it, preset.filterState)) }
            state.update {
                it.copy(
                    dialog = Dialog.Filter,
                    pluginUncommittedText = if (it.pluginFormError) it.pluginUncommittedText else emptyMap(),
                )
            }
            return
        }
        updateFilterState { BrowseSourcePresetState.stage(it, preset, filtersWithState(preset.filterState)) }
    }

    fun applyFilterPreset(presetId: Long) {
        if (source !is CatalogueSource) return
        val preset = manageFilterPresets.getPreset(sourceId, presetId) ?: return
        if (source is JsSource) {
            val current = state.value
            if (!current.pluginInputsReady) return
            val applied = applyPluginPreset(current.pluginBrowse ?: return, preset, asDefault = false)
            if (!applied.filtersNeedReview) resetPluginPager()
            updatePluginState { applied }
            return
        }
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
        if (source is CatalogueSource && !state.value.filtersInitialized && state.value.pluginBrowse == null) {
            filterInitializationUpdates += replay ?: transition
        }
        state.update(transition)
    }

    fun deleteFilterPreset(presetId: Long) {
        logcat(LogPriority.DEBUG) { "BrowseSource: deleteFilterPreset presetId=$presetId" }
        manageFilterPresets.deletePreset(sourceId, presetId)
        refreshFilterPresets()
        updateFilterState { state ->
            if (source is JsSource) {
                return@updateFilterState state.copy(
                    pluginBrowse = state.pluginBrowse?.let {
                        it.copy(
                            presetId = it.presetId.takeUnless { id ->
                                id ==
                                    presetId
                            },
                        )
                    },
                )
            }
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
        refreshFilterPresets()
        logcat(LogPriority.INFO) { "BrowseSource: Default preset set" }
    }

    fun setFavoriteFilterPreset(presetId: Long, favorite: Boolean) {
        manageFilterPresets.setFavorite(sourceId, presetId, favorite)
        refreshFilterPresets()
    }

    fun moveFilterPreset(presetId: Long, toIndex: Int) {
        manageFilterPresets.movePreset(sourceId, presetId, toIndex)
        refreshFilterPresets()
    }

    fun setDialog(dialog: Dialog?) {
        logcat(LogPriority.DEBUG) { "setDialog: ${dialog?.javaClass?.simpleName}" }
        state.update { it.copy(dialog = dialog) }
    }

    fun setToolbarQuery(query: String?) {
        // This is only the unsubmitted toolbar draft; it does not transfer query ownership.
        if (source is JsSource) {
            if (state.value.pluginBrowse == null) state.update { it.copy(toolbarQuery = query) }
            updatePluginState { it.copy(toolbarQuery = query) }
            return
        }
        updateFilterState { it.copy(toolbarQuery = query) }
    }

    sealed class Listing(open val query: String?, open val filters: FilterList) {
        data object Homepage : Listing(query = null, filters = FilterList())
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
                    null -> Homepage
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
        state.update { it.copy(translateTitles = newState) }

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
                state.update { it.copy(translatedTitles = emptyMap(), translationError = null) }
                runTitleTranslationWorker()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                logcat(LogPriority.ERROR) { "Failed to initialize translation: ${e.message}" }
                pendingTranslationIds.clear()
                state.update {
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

            state.update { it.copy(translatingTitles = true) }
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
                    state.update { it.copy(translatedTitles = it.translatedTitles + translated) }
                }
                is TranslationResult.Error -> error(result.message)
            }
            pendingTranslationIds.complete(toTranslate.map { it.id })
            state.update { it.copy(translatingTitles = false) }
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
        state.update { it.copy(translateTitles = false, translatingTitles = false) }
    }

    fun clearTranslationError() {
        state.update { it.copy(translationError = null) }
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
        state.update { it.copy(selectionMode = !it.selectionMode, selection = emptySet()) }
    }

    fun toggleSelection(manga: Manga) {
        state.update { state ->
            val newSelection = if (state.selection.any { it.id == manga.id }) {
                state.selection.filterNot { it.id == manga.id }.toSet()
            } else {
                state.selection + manga
            }
            state.copy(selection = newSelection)
        }
    }

    fun selectAll(mangaList: List<Manga>) {
        updateSelection(mangaList) { selection, candidates ->
            val byId = LinkedHashMap<Long, Manga>(selection.size + candidates.size)
            selection.forEach { byId[it.id] = it }
            candidates.forEach { byId[it.id] = it }
            byId.values.toSet()
        }
    }

    fun invertSelection(mangaList: List<Manga>) {
        updateSelection(mangaList) { selection, candidates ->
            val currentIds = selection.mapTo(HashSet()) { it.id }
            val candidatesToSelect = candidates.filter { it.id !in currentIds }
            val unselectedItems = selection.filter { item -> candidates.none { it.id == item.id } }
            (unselectedItems + candidatesToSelect).toSet()
        }
    }

    private fun updateSelection(
        mangaList: List<Manga>,
        transform: (selection: Set<Manga>, candidates: List<Manga>) -> Set<Manga>,
    ) {
        viewModelScope.launchIO {
            // For local novel source include all items (favorites too, for delete/refresh operations).
            val candidates = if (source is LocalNovelSource) {
                mangaList
            } else {
                // Off-screen rows stop updating, so their favorite state can be out of date
                val dbMangasById = mangaRepository.getMangasByIds(mangaList.map { it.id })
                    .associateBy { it.id }
                mangaList.mapNotNull { item ->
                    val current = dbMangasById[item.id] ?: item
                    current.takeUnless { it.favorite }
                }
            }
            state.update {
                if (it.selectionMode) it.copy(selection = transform(it.selection, candidates)) else it
            }
        }
    }

    fun clearSelection() {
        state.update { it.copy(selection = emptySet()) }
    }

    fun openMassImportDialog() {
        state.update { it.copy(selection = emptySet(), selectionMode = false) }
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
                        MangaUpdate(manga.id) {
                            thumbnailUrl = coverUri
                            coverLastModified = Clock.System.now()
                        },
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
                    favoriteAt = Clock.System.now(),
                )
                updateManga.await(newManga.toMangaUpdate())
                setMangaDefaultChapterFlags.await(manga)

                // Set category if specified
                if (categoryId != null && categoryId != 0L) {
                    setMangaCategories.await(manga.id, listOf(categoryId))
                }
            }
            // Clear selection and exit selection mode
            state.update { it.copy(selection = emptySet(), selectionMode = false) }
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
        val pluginBrowse: PluginBrowseState? = null,
        val pluginLoading: Boolean = false,
        val pluginLoadError: Boolean = false,
        val pluginFilterError: Boolean = false,
        val pluginFormError: Boolean = false,
        internal val pluginUncommittedText: Map<String, PluginPendingText> = emptyMap(),
    ) {
        val pluginFiltersLoading get() = pluginLoading ||
            (pluginBrowse != null && !filtersInitialized && !pluginLoadError)
        val pluginInputsReady get() = filtersInitialized && !pluginLoading && !pluginLoadError && !pluginFilterError
        val blockedByPluginFilters get() = pluginBrowse?.filtersNeedReview == true ||
            (pluginFilterError && pluginBrowse?.request?.filters != null)
        val isUserQuery get() = pluginBrowse?.let { !it.committedQuery.isNullOrEmpty() }
            ?: (listing is Listing.Search && !listing.query.isNullOrEmpty())
        val displayedToolbarQuery get() = if (pluginBrowse != null) pluginBrowse.toolbarQuery else toolbarQuery
        val activeFilterPresetId get() = if (pluginBrowse !=
            null
        ) {
            pluginBrowse.presetId
        } else {
            (listing as? Listing.Search)?.filterPresetId
        }

        /** Query the filter sheet would apply; unsubmitted toolbar text is deliberately excluded. */
        val pendingQuery get() = if (pluginBrowse !=
            null
        ) {
            pluginBrowse.pendingQuery
        } else {
            BrowseSourcePresetState.pendingQuery(this)
        }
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
