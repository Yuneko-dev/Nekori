package eu.kanade.tachiyomi.ui.library.duplicate

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.library.LibraryClearJob
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.manga.interactor.BlankTitleFilter
import tachiyomi.domain.manga.interactor.DuplicateMatchMode
import tachiyomi.domain.manga.interactor.DuplicateScanResult
import tachiyomi.domain.manga.interactor.FindDuplicateNovels
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaSelectionMetric
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.model.applyFilter
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.source.local.isLocal
import tachiyomi.source.local.isLocalNovel

@Inject
@ViewModelKey(DuplicateDetectionViewModel::class)
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class DuplicateDetectionViewModel(
    private val findDuplicateNovels: FindDuplicateNovels,
    private val mangaRepository: MangaRepository,
    private val getCategories: GetCategories,
    private val downloadManager: DownloadManager,
    private val sourcePreferences: SourcePreferences,
    private val sourceManager: SourceManager,
    private val libraryPreferences: tachiyomi.domain.library.service.LibraryPreferences,
    private val coverCache: CoverCache,
    private val translatedChapterRepository: TranslatedChapterRepository,
    private val setMangaCategories: SetMangaCategories,
    private val context: Context,
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow(State())

    private val pinnedSourceIds: Set<Long> by lazy {
        sourcePreferences.pinnedSources.get().mapNotNull { it.toLongOrNull() }.toSet()
    }

    // Scan admission, dialog requests and selection ownership share one short-lived state lock.
    private val stateLock = Any()
    private val selectionVersions = mutableMapOf<Long, Long>()
    private var selectionRevision = 0L
    private var pendingBulkActions = 0
    private val activeBulkIdRefs = mutableMapOf<Long, Int>()
    private val bulkActionMutex = Mutex()
    private var deleteEligibilityRequest = 0L
    private var categoryDialogRequest = 0L

    private data class SelectionSnapshot(
        val ids: List<Long>,
        val versions: Map<Long, Long>,
    )

    private fun updateSelectionState(transform: (State) -> State) {
        synchronized(stateLock) {
            val oldSelection = state.value.selection
            state.update(transform)
            val newSelection = state.value.selection
            if (oldSelection != newSelection) {
                selectionRevision++
                ((oldSelection - newSelection) + (newSelection - oldSelection)).forEach { id ->
                    if (id in activeBulkIdRefs) selectionVersions[id] = selectionRevision
                }
                invalidateDialogRequests()
            }
        }
    }

    /** Called under [stateLock]; a late lookup must not reopen a dismissed or obsolete dialog. */
    private fun invalidateDialogRequests() {
        deleteEligibilityRequest++
        categoryDialogRequest++
        state.update {
            it.copy(
                showDeleteDialog = false,
                showMoveToCategoryDialog = false,
                deleteEligibilityLoading = false,
                deleteDownloadsAllowed = false,
                categoryLookupFailed = false,
            )
        }
    }

    private fun captureSelection(): SelectionSnapshot = synchronized(stateLock) {
        val ids = state.value.selection
        if (ids.isEmpty()) return@synchronized SelectionSnapshot(emptyList(), emptyMap())
        pendingBulkActions++
        ids.forEach { id -> activeBulkIdRefs[id] = (activeBulkIdRefs[id] ?: 0) + 1 }
        SelectionSnapshot(ids.toList(), ids.associateWith { selectionVersions[it] ?: 0L })
    }

    private fun releaseSelectionSnapshot(snapshot: SelectionSnapshot) {
        synchronized(stateLock) {
            pendingBulkActions--
            snapshot.ids.forEach { id ->
                val refs = (activeBulkIdRefs[id] ?: 1) - 1
                if (refs <= 0) activeBulkIdRefs.remove(id) else activeBulkIdRefs[id] = refs
            }
            if (pendingBulkActions == 0) {
                activeBulkIdRefs.clear()
                selectionVersions.clear()
            }
        }
    }

    private fun reconcileCompletedSelection(snapshot: SelectionSnapshot, completedIds: Set<Long>) {
        synchronized(stateLock) {
            val remove = completedIds.filterTo(HashSet()) { id ->
                (selectionVersions[id] ?: 0L) == snapshot.versions[id]
            }
            if (remove.isNotEmpty()) {
                state.update { it.copy(selection = it.selection - remove) }
                selectionRevision++
                invalidateDialogRequests()
            }
        }
    }

    enum class SourceType {
        JS,
        LOCAL,
        STUB,
    }

    enum class CategoryIncludeMode {
        ANY,
        ALL,
    }

    /** Snapshot of the Library screen's active filter preferences, captured when the checkbox is enabled. */
    data class LibraryFilterSnapshot(
        val filterDownloaded: TriState = TriState.DISABLED,
        val filterUnread: TriState = TriState.DISABLED,
        val filterStarted: TriState = TriState.DISABLED,
        val filterCompleted: TriState = TriState.DISABLED,
        val filterNovel: TriState = TriState.DISABLED,
        val filterChapterCount: TriState = TriState.DISABLED,
        val filterChapterCountThreshold: Int = 0,
        val includedTags: Set<String> = emptySet(),
        val excludedTags: Set<String> = emptySet(),
        val filterNoTags: TriState = TriState.DISABLED,
        val tagIncludeModeAnd: Boolean = false,
        val tagExcludeModeAnd: Boolean = false,
        val tagCaseSensitive: Boolean = false,
        val excludedExtensions: Set<Long> = emptySet(),
    )

    /** Primitive per-entry data for bulk selection over the full matching set (no materialized Manga). */
    data class SelItem(
        val id: Long,
        val source: Long,
        val chapterCount: Int,
        val readCount: Int,
        val downloadCount: Int = 0,
    )

    data class State(
        val isLoading: Boolean = false,
        val hasStartedAnalysis: Boolean = false,
        val matchMode: DuplicateMatchMode = DuplicateMatchMode.EXACT,
        val duplicateGroups: Map<String, List<MangaWithChapterCount>> = emptyMap(),
        val selection: Set<Long> = emptySet(),
        val showDeleteDialog: Boolean = false,
        val showMoveToCategoryDialog: Boolean = false,
        val categories: List<Category> = emptyList(),
        val selectedCategoryFilters: Set<Long> = emptySet(),
        val categoryIncludeMode: CategoryIncludeMode = CategoryIncludeMode.ANY,
        val searchQuery: String = "",
        val excludedCategoryFilters: Set<Long> = emptySet(),
        val filterByGroupCategory: Boolean = false,
        val applyLibraryFilters: Boolean = false,
        val libraryFilterSnapshot: LibraryFilterSnapshot = LibraryFilterSnapshot(),
        val sortMode: SortMode = SortMode.NAME,
        val mangaCategories: Map<Long, List<Category>> = emptyMap(),
        val mangaCategoryIdSets: Map<Long, Set<Long>> = emptyMap(),
        val showFullUrls: Boolean = false,
        val mangaDownloadCounts: Map<Long, Int> = emptyMap(),
        val mangaReadCounts: Map<Long, Int> = emptyMap(),
        val pinnedSourceIds: Set<Long> = emptySet(),
        val sourcePriorities: Map<SourceType, Int> = SourceType.entries.associateWith { 0 },
        val specificSourcePriorities: Map<Long, Int> = emptyMap(),
        val sourceTypeMap: Map<Long, SourceType> = emptyMap(),
        val dismissedGroups: Set<String> = emptySet(),
        val filteredDuplicateGroups: Map<String, List<MangaWithChapterCount>> = emptyMap(),
        val listingMode: Boolean = false,
        val listingTruncated: Boolean = false,
        val listingTotalMatches: Int = 0,
        /** Non-listing mode only: set when there were more duplicate groups than could be materialized. */
        val scanGroupsTruncated: Boolean = false,
        val scanTotalGroups: Int = 0,
        val blankTitleFilter: BlankTitleFilter = BlankTitleFilter.EXCLUDE,
        val selectionGroups: List<List<SelItem>> = emptyList(),
        /** Non-listing mode only: every id in every duplicate group, uncapped (see [DuplicateScanResult]). */
        val allGroupIds: Map<String, List<Long>> = emptyMap(),
        /**
         * Members not covered by [duplicateGroups], keyed by group: either the tail of a group
         * truncated past the per-group materialization cap, or (for a group dropped entirely by
         * the total-group cap) every one of its members. Empty when nothing was capped.
         */
        val truncatedGroupExtraItems: Map<String, List<SelItem>> = emptyMap(),
        /** (scanned, total) while the precise tag recheck is running over a large candidate set. */
        val precheckProgress: Pair<Int, Int>? = null,
        val hiddenTailSkipped: Boolean = false,
        val hiddenTailCapped: Boolean = false,
        val hiddenTailLoadFailed: Boolean = false,
        val deleteEligibilityLoading: Boolean = false,
        val deleteDownloadsAllowed: Boolean = false,
        val categoryLookupFailed: Boolean = false,
    ) {

        /**
         * Safe to include a truncated group's hidden tail (in selection/select-all) only when no
         * filter needs per-manga data (genre/category/download/etc.) to decide whether it matches,
         * since full rows were never fetched for it. Single source of truth shared by the
         * selection logic and the "Showing X of Y" UI hint so they can't silently desync.
         *
         * These mirror the top-level gates [computeFilteredGroups] applies before any per-manga
         * check (search, content type, category filters, and the `applyLibraryFilters` flag that
         * gates every sub-filter in [matchesLibraryFilters]): if that function grows a new
         * top-level gate, add it here too, or a filtered selection could silently include ids that
         * were never checked against it.
         */
        val canIncludeHiddenTail: Boolean
            get() = searchQuery.isBlank() &&
                selectedCategoryFilters.isEmpty() &&
                excludedCategoryFilters.isEmpty() &&
                !applyLibraryFilters

        val hasHiddenTail: Boolean
            get() = allGroupIds.any { (key, ids) -> ids.size > (duplicateGroups[key]?.size ?: 0) }

        fun selectableGroupIds(key: String, group: List<MangaWithChapterCount>): Set<Long> {
            val materializedIds = group.mapTo(LinkedHashSet()) { it.manga.id }
            return if (canIncludeHiddenTail) allGroupIds[key]?.toSet() ?: materializedIds else materializedIds
        }

        /** Listing mode searches only the groups materialized under the current candidate cap. */
        fun selectableListingIds(): Set<Long> {
            if (!listingMode || isLoading) return emptySet()
            if (searchQuery.isBlank()) return selectionGroups.flatten().mapTo(LinkedHashSet()) { it.id }
            val matchedIds = filteredDuplicateGroups.values.flatten().mapTo(HashSet()) { it.manga.id }
            return selectionGroups.flatten().asSequence()
                .map { it.id }
                .filter { it in matchedIds }
                .toCollection(LinkedHashSet())
        }

        /**
         * Id lists of the groups the total-group cap dropped entirely: they materialize no row, so they
         * never appear in [filteredDuplicateGroups] and only the uncapped scan set knows their members.
         * Empty unless the hidden tail is safe to select at all.
         */
        fun whollyHiddenGroupIdLists(): Collection<List<Long>> {
            if (!canIncludeHiddenTail) return emptyList()
            return allGroupIds
                .filterKeys { it !in filteredDuplicateGroups && it !in dismissedGroups }
                .values
        }

        fun computeFilteredGroups(): Map<String, List<MangaWithChapterCount>> {
            val visibleGroups = duplicateGroups.filterKeys { it !in dismissedGroups }
            val searchFiltered = if (searchQuery.isBlank()) {
                visibleGroups
            } else {
                val query = searchQuery.lowercase()
                visibleGroups.filter { (key, items) ->
                    key.lowercase().contains(query) ||
                        items.any { it.manga.title.lowercase().contains(query) }
                }
            }

            val minGroupSize = if (listingMode) 1 else 2
            val contentFiltered = searchFiltered.filter { it.value.size >= minGroupSize }

            val filtered = if (selectedCategoryFilters.isEmpty() && excludedCategoryFilters.isEmpty()) {
                contentFiltered
            } else {
                if (filterByGroupCategory) {
                    contentFiltered.filter { (_, novels) ->
                        val groupMatches = novels.any { novel ->
                            val categoryIds = mangaCategoryIdSets[novel.manga.id] ?: setOf(0L)
                            val passesInclude =
                                selectedCategoryFilters.isEmpty() || when (categoryIncludeMode) {
                                    CategoryIncludeMode.ANY -> categoryIds.any { it in selectedCategoryFilters }
                                    CategoryIncludeMode.ALL -> selectedCategoryFilters.all { it in categoryIds }
                                }
                            val passesExclude = excludedCategoryFilters.isEmpty() ||
                                categoryIds.none { it in excludedCategoryFilters }
                            passesInclude && passesExclude
                        }
                        groupMatches
                    }
                } else {
                    contentFiltered.filter { (_, novels) ->
                        novels.all { novel ->
                            val categoryIds = mangaCategoryIdSets[novel.manga.id] ?: setOf(0L)
                            val passesInclude = selectedCategoryFilters.isEmpty() || when (categoryIncludeMode) {
                                CategoryIncludeMode.ANY -> categoryIds.any { it in selectedCategoryFilters }
                                CategoryIncludeMode.ALL -> selectedCategoryFilters.all { it in categoryIds }
                            }
                            val passesExclude = excludedCategoryFilters.isEmpty() ||
                                categoryIds.none { it in excludedCategoryFilters }
                            passesInclude && passesExclude
                        }
                    }
                }
            }

            val libraryFiltered = if (!applyLibraryFilters) {
                filtered
            } else {
                filtered.mapValues { (_, novels) ->
                    novels.filter { matchesLibraryFilters(it, libraryFilterSnapshot, mangaDownloadCounts) }
                }.filter { it.value.size >= minGroupSize }
            }

            return when (sortMode) {
                SortMode.NAME -> libraryFiltered.toSortedMap()
                SortMode.LATEST_ADDED ->
                    libraryFiltered.entries
                        .sortedByDescending { (_, novels) ->
                            novels.maxOfOrNull { it.manga.favoriteAt?.toEpochMilliseconds() ?: 0L } ?: 0L
                        }
                        .associate { it.key to it.value }
                SortMode.CHAPTER_COUNT_DESC ->
                    libraryFiltered.entries
                        .sortedByDescending { (_, novels) ->
                            novels.sumOf { it.chapterCount }
                        }
                        .associate { it.key to it.value }
                SortMode.CHAPTER_COUNT_ASC ->
                    libraryFiltered.entries
                        .sortedBy { (_, novels) ->
                            novels.sumOf { it.chapterCount }
                        }
                        .associate { it.key to it.value }
                SortMode.DOWNLOAD_COUNT_DESC ->
                    libraryFiltered.entries
                        .sortedByDescending { (_, novels) ->
                            novels.sumOf { mangaDownloadCounts[it.manga.id] ?: 0 }
                        }
                        .associate { it.key to it.value }
                SortMode.DOWNLOAD_COUNT_ASC ->
                    libraryFiltered.entries
                        .sortedBy { (_, novels) ->
                            novels.sumOf { mangaDownloadCounts[it.manga.id] ?: 0 }
                        }
                        .associate { it.key to it.value }
                SortMode.READ_COUNT_DESC ->
                    libraryFiltered.entries
                        .sortedByDescending { (_, novels) ->
                            novels.sumOf { mangaReadCounts[it.manga.id] ?: 0 }
                        }
                        .associate { it.key to it.value }
                SortMode.READ_COUNT_ASC ->
                    libraryFiltered.entries
                        .sortedBy { (_, novels) ->
                            novels.sumOf { mangaReadCounts[it.manga.id] ?: 0 }
                        }
                        .associate { it.key to it.value }
                SortMode.PINNED_SOURCE ->
                    libraryFiltered.entries
                        .sortedByDescending { (_, novels) ->
                            novels.count { it.manga.source in pinnedSourceIds }
                        }
                        .associate { it.key to it.value }
                SortMode.SOURCE_PRIORITY ->
                    libraryFiltered.entries
                        .sortedByDescending { (_, novels) ->
                            novels.maxOfOrNull { getSourcePriority(it.manga.source) } ?: 0
                        }
                        .associate { it.key to it.value }
            }
        }

        fun getSourcePriority(sourceId: Long): Int {
            val specificPriority = specificSourcePriorities[sourceId]
            if (specificPriority != null && specificPriority != 0) return specificPriority
            val type = sourceTypeMap[sourceId] ?: SourceType.STUB
            return sourcePriorities[type] ?: 0
        }

        /** Mirrors LibraryScreenModel.applyFilters, using the fields available on a duplicate entry. */
        private fun matchesLibraryFilters(
            item: MangaWithChapterCount,
            snapshot: LibraryFilterSnapshot,
            downloadCounts: Map<Long, Int>,
        ): Boolean {
            val manga = item.manga

            val downloadPasses = applyFilter(snapshot.filterDownloaded) {
                manga.isLocal() || manga.isLocalNovel() || (downloadCounts[manga.id] ?: 0) > 0
            }
            if (!downloadPasses) return false

            val unreadPasses = applyFilter(snapshot.filterUnread) { item.chapterCount - item.readCount > 0 }
            if (!unreadPasses) return false

            val startedPasses = applyFilter(snapshot.filterStarted) { item.readCount > 0 }
            if (!startedPasses) return false

            val completedPasses = applyFilter(snapshot.filterCompleted) {
                manga.status.toInt() == SManga.COMPLETED
            }
            if (!completedPasses) return false

            val novelPasses = applyFilter(snapshot.filterNovel) { manga.isNovel }
            if (!novelPasses) return false

            val extensionPasses = snapshot.excludedExtensions.isEmpty() || manga.source !in snapshot.excludedExtensions
            if (!extensionPasses) return false

            val chapterCountPasses = applyFilter(snapshot.filterChapterCount) {
                item.chapterCount >= snapshot.filterChapterCountThreshold
            }
            if (!chapterCountPasses) return false

            return matchesTagFilter(manga.genre, snapshot)
        }

        // Helper to check if a manga is from a pinned source
        // Maybe prioritize pinned sources in the future
        // fun isMangaPinned(manga: Manga): Boolean = manga.source in pinnedSourceIds
    }

    enum class SortMode {
        NAME,
        LATEST_ADDED,
        CHAPTER_COUNT_DESC,
        CHAPTER_COUNT_ASC,
        DOWNLOAD_COUNT_DESC,
        DOWNLOAD_COUNT_ASC,
        READ_COUNT_DESC,
        READ_COUNT_ASC,
        PINNED_SOURCE,
        SOURCE_PRIORITY,
    }

    init {
        loadCategories()
        loadPrioritiesFromPreferences()
    }

    private fun loadPrioritiesFromPreferences() {
        // Load source type priorities
        val typeRaw = libraryPreferences.sourceTypePriorities.get()
        if (typeRaw.isNotBlank()) {
            val typeMap = typeRaw.split(";").filter { it.isNotBlank() }.mapNotNull { entry ->
                val parts = entry.split(":")
                if (parts.size == 2) {
                    try {
                        SourceType.valueOf(parts[0]) to parts[1].toInt()
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
            }.toMap()
            state.update { state ->
                state.copy(
                    sourcePriorities = SourceType.entries.associateWith { typeMap[it] ?: 0 },
                )
            }
        }

        // Load specific source priorities
        val specificRaw = libraryPreferences.specificSourcePriorities.get()
        if (specificRaw.isNotBlank()) {
            val specificMap = specificRaw.split(";").filter { it.isNotBlank() }.mapNotNull { entry ->
                val parts = entry.split(":")
                if (parts.size == 2) {
                    try {
                        parts[0].toLong() to parts[1].toInt()
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
            }.toMap()
            state.update { state ->
                state.copy(specificSourcePriorities = specificMap)
            }
        }
    }

    private fun loadCategories() {
        viewModelScope.launch(Dispatchers.IO) {
            val categories = getCategories.await().filter {
                it.contentType == Category.CONTENT_TYPE_ALL || it.contentType == Category.CONTENT_TYPE_NOVEL
            }
            state.update { it.copy(categories = categories) }
        }
    }

    // Category filters bound the listing materialization, so a change must reload; duplicate mode has
    // everything in memory already and only needs to recompute.
    private fun refreshAfterCategoryChange() {
        if (!state.value.hasStartedAnalysis) return
        if (state.value.listingMode) loadDuplicates() else recomputeFiltered()
    }

    private fun recomputeFiltered() {
        state.update { it.copy(filteredDuplicateGroups = it.computeFilteredGroups()) }
        loadDuplicates(preserveDismissed = true)
    }

    fun setSearchQuery(query: String) {
        state.update { it.copy(searchQuery = query) }
        recomputeFiltered()
    }

    private var scanJob: Job? = null
    private var scanGeneration = 0L

    /** Only inputs: keeping a whole result State here defeats releasing the previous scan's rows. */
    private fun State.scanOptions() = State(
        listingMode = listingMode,
        matchMode = matchMode,
        blankTitleFilter = blankTitleFilter,
        selectedCategoryFilters = selectedCategoryFilters,
        excludedCategoryFilters = excludedCategoryFilters,
        categoryIncludeMode = categoryIncludeMode,
        applyLibraryFilters = applyLibraryFilters,
        libraryFilterSnapshot = libraryFilterSnapshot,
        searchQuery = searchQuery,
    )

    fun loadDuplicates(preserveDismissed: Boolean = false) {
        val options: State
        val generation: Long
        val previous: Job?
        val job: Job
        synchronized(stateLock) {
            val current = state.value
            if (preserveDismissed &&
                (
                    !current.hiddenTailSkipped || !current.canIncludeHiddenTail ||
                        current.hiddenTailLoadFailed || current.isLoading
                    )
            ) {
                return
            }
            options = current.scanOptions()
            generation = ++scanGeneration
            previous = scanJob
            previous?.cancel()
            invalidateDialogRequests()
            // Release the previous result before loading a new one so a near-full heap can be reclaimed
            // first, instead of holding both the old and new data sets at once.
            state.update {
                it.copy(
                    isLoading = true,
                    hasStartedAnalysis = true,
                    duplicateGroups = if (preserveDismissed) it.duplicateGroups else emptyMap(),
                    filteredDuplicateGroups = if (preserveDismissed) it.filteredDuplicateGroups else emptyMap(),
                    mangaCategories = if (preserveDismissed) it.mangaCategories else emptyMap(),
                    mangaCategoryIdSets = if (preserveDismissed) it.mangaCategoryIdSets else emptyMap(),
                    mangaDownloadCounts = if (preserveDismissed) it.mangaDownloadCounts else emptyMap(),
                    mangaReadCounts = if (preserveDismissed) it.mangaReadCounts else emptyMap(),
                    selectionGroups = if (preserveDismissed) it.selectionGroups else emptyList(),
                    allGroupIds = if (preserveDismissed) it.allGroupIds else emptyMap(),
                    truncatedGroupExtraItems = if (preserveDismissed) it.truncatedGroupExtraItems else emptyMap(),
                    precheckProgress = null,
                    scanGroupsTruncated = if (preserveDismissed) it.scanGroupsTruncated else false,
                    scanTotalGroups = if (preserveDismissed) it.scanTotalGroups else 0,
                    hiddenTailSkipped = if (preserveDismissed) it.hiddenTailSkipped else false,
                    hiddenTailCapped = if (preserveDismissed) it.hiddenTailCapped else false,
                    hiddenTailLoadFailed = if (preserveDismissed) it.hiddenTailLoadFailed else false,
                )
            }
            job = viewModelScope.launch(Dispatchers.IO) {
                withContext(NonCancellable) { previous?.join() }
                currentCoroutineContext().ensureActive()
                val scanContext = currentCoroutineContext()
                fun current() = synchronized(stateLock) { generation == scanGeneration }
                fun publish(transform: (State) -> State): Boolean = synchronized(stateLock) {
                    scanContext.ensureActive()
                    if (generation != scanGeneration) return false
                    state.update(transform)
                    true
                }
                if (!current()) return@launch
                try {
                    var truncated = false
                    var listingTotalMatches = 0
                    var scanGroupsTruncated = false
                    var scanTotalGroups = 0
                    var selectionGroups = emptyList<List<SelItem>>()
                    var allGroupIds: Map<String, List<Long>> = emptyMap()
                    var listingHiddenMetrics: List<MangaSelectionMetric> = emptyList()
                    var hiddenTailCapped = false
                    var hiddenTailLoadFailed = false
                    val groups = if (options.listingMode) {
                        val restriction = resolveListingCategoryRestriction(options)
                        val rawMetrics = mangaRepository.getFavoriteSelectionMetrics(restriction.dbCategoryIds)

                        // Resolve the DB-expressible half of the filter before truncating.
                        val libraryFilterIds = if (options.applyLibraryFilters) {
                            val snapshot = options.libraryFilterSnapshot
                            mangaRepository.getFavoriteIdsMatchingLibraryFilter(
                                excludedSourceIds = snapshot.excludedExtensions.toList(),
                                filterUnread = snapshot.filterUnread.toDbInt(),
                                filterStarted = snapshot.filterStarted.toDbInt(),
                                filterCompleted = snapshot.filterCompleted.toDbInt(),
                                filterNovel = snapshot.filterNovel.toDbInt(),
                                filterChapterCount = snapshot.filterChapterCount.toDbInt(),
                                chapterCountThreshold = snapshot.filterChapterCountThreshold.toLong(),
                                includedTagsCsv = buildIncludedTagsCsv(snapshot),
                            ).toHashSet()
                        } else {
                            null
                        }

                        // Restrict before truncating to LISTING_MAX, not after.
                        val restrictedMetrics = rawMetrics.filter { metric ->
                            (restriction.includedIds == null || metric.id in restriction.includedIds) &&
                                metric.id !in restriction.excludedIds &&
                                (libraryFilterIds == null || metric.id in libraryFilterIds)
                        }

                        // SQL tag check is a superset only; recheck precisely before truncation.
                        val needsTagRecheck = options.applyLibraryFilters &&
                            (
                                options.libraryFilterSnapshot.includedTags.isNotEmpty() ||
                                    options.libraryFilterSnapshot.excludedTags.isNotEmpty() ||
                                    options.libraryFilterSnapshot.filterNoTags != TriState.DISABLED
                                )
                        val metrics = if (needsTagRecheck && restrictedMetrics.size <= TAG_PRECISE_RECHECK_MAX) {
                            val snapshot = options.libraryFilterSnapshot
                            val total = restrictedMetrics.size
                            val precise = ArrayList<MangaSelectionMetric>(total)
                            var scanned = 0
                            restrictedMetrics.chunked(TAG_PRECHECK_CHUNK).forEach { chunk ->
                                val genreMap = mangaRepository.getGenresForIds(chunk.map { it.id })
                                chunk.forEach { metric ->
                                    if (matchesTagFilter(genreMap[metric.id], snapshot)) precise.add(metric)
                                }
                                scanned += chunk.size
                                if (!publish { it.copy(precheckProgress = scanned to total) }) return@launch
                            }
                            precise
                        } else {
                            if (needsTagRecheck) {
                                logcat(LogPriority.WARN) {
                                    "loadDuplicates: skipping precise tag recheck, " +
                                        "${restrictedMetrics.size} candidates exceeds $TAG_PRECISE_RECHECK_MAX"
                                }
                            }
                            restrictedMetrics
                        }
                        // filterDownloaded has no DB column to prefilter on; it isn't covered by
                        // getFavoriteIdsMatchingLibraryFilter, so it must be rechecked here against the
                        // rest of the filters, same as the tag recheck above.
                        val filterDownloaded = options.libraryFilterSnapshot.filterDownloaded
                        val downloadFilteredMetrics = if (options.applyLibraryFilters &&
                            filterDownloaded != TriState.DISABLED
                        ) {
                            val metricMangas = metrics.map {
                                Manga.create().copy(id = it.id, source = it.source, title = it.title)
                            }
                            val downloadCounts = downloadManager.getDownloadCounts(metricMangas)
                            metrics.filterIndexed { index, metric ->
                                val manga = metricMangas[index]
                                applyFilter(filterDownloaded) {
                                    manga.isLocal() || manga.isLocalNovel() || (downloadCounts[metric.id] ?: 0) > 0
                                }
                            }
                        } else {
                            metrics
                        }
                        truncated = downloadFilteredMetrics.size > LISTING_MAX
                        listingTotalMatches = downloadFilteredMetrics.size
                        // groupKey is plain-title only (getFavoriteSelectionMetrics deliberately skips the
                        // alternative_titles column to stay primitive-only across a whole library); a manga
                        // matched only via an alt title, per findGroupedByIds's union-find, groups differently
                        // here than in the displayed groups. Accepted tradeoff: rare edge case vs. decoding a
                        // heavy text column for every favorite in listing mode.
                        selectionGroups = downloadFilteredMetrics.groupBy { it.groupKey }
                            .map { (_, items) ->
                                items.map { SelItem(it.id, it.source, it.chapterCount, it.readCount) }
                            }
                        val hiddenMetrics = downloadFilteredMetrics.drop(LISTING_MAX)
                        if (hiddenMetrics.size > LISTING_HIDDEN_METRICS_MAX) {
                            hiddenTailCapped = true
                            logcat(LogPriority.WARN) {
                                "loadDuplicates: listing hidden tail (${hiddenMetrics.size}) exceeds " +
                                    "$LISTING_HIDDEN_METRICS_MAX, some entries won't have real download counts"
                            }
                        }
                        listingHiddenMetrics = hiddenMetrics.take(LISTING_HIDDEN_METRICS_MAX)
                        findDuplicateNovels.findGroupedByIds(downloadFilteredMetrics.take(LISTING_MAX).map { it.id })
                    } else {
                        val scanResult: DuplicateScanResult = findDuplicateNovels.findDuplicatesGrouped(
                            options.matchMode,
                            options.blankTitleFilter,
                        )
                        allGroupIds = scanResult.allGroupIds
                        scanGroupsTruncated = scanResult.truncated
                        scanTotalGroups = scanResult.totalGroups
                        scanResult.displayGroups
                    }

                    val allMangaItems = groups.values.flatten()
                    val allMangaIds = allMangaItems.map { it.manga.id }.distinct()

                    val mangaCategoriesMap = getCategories.awaitForMangas(allMangaIds)
                    val mangaCategoryIdSets = mangaCategoriesMap.mapValues { (_, categories) ->
                        categories.map { it.id }.toSet().ifEmpty { setOf(0L) }
                    }

                    // Listing metrics also supply sources beyond the displayed page. Duplicate-mode
                    // hidden-only sources still fall back to STUB in source-priority strategies.
                    val allSourceIds = (
                        allMangaItems.map { it.manga.source } + selectionGroups.flatten().map { it.source }
                        )
                        .distinct()

                    val sourceTypeMap = allSourceIds.associateWith { sourceId ->
                        classifySourceType(sourceId)
                    }

                    // Listing mode's selection set reaches past the materialized LISTING_MAX rows (see
                    // selectionItemGroups), so highest/lowest-download selection needs real counts for the
                    // hidden tail too, not just the materialized page.
                    val downloadCounts = downloadManager.getDownloadCounts(allMangaItems.map { it.manga })
                        .toMutableMap()
                    if (listingHiddenMetrics.isNotEmpty()) {
                        try {
                            val hiddenStubs = listingHiddenMetrics.map {
                                Manga.create().copy(id = it.id, source = it.source, title = it.title)
                            }
                            downloadCounts.putAll(downloadManager.getDownloadCounts(hiddenStubs))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            hiddenTailLoadFailed = true
                        }
                    }

                    val readCounts = allMangaItems.associate { it.manga.id to it.readCount.toInt() }

                    // Filtered views cannot use hidden metrics. Once filters clear, admit one guarded
                    // refresh; sort/search edits alone must not repeatedly hydrate or lose dismissals.
                    val materializedIds = allMangaIds.toHashSet()
                    val hiddenTailSkipped = !options.canIncludeHiddenTail && allGroupIds.values.any { ids ->
                        ids.any { it !in materializedIds }
                    }
                    val truncatedGroupExtraItems = if (!options.canIncludeHiddenTail) {
                        emptyMap()
                    } else {
                        // A group either has a materialized tail beyond the per-group display cap, or
                        // (if the total-group cap dropped it entirely) every one of its members is "hidden".
                        val hiddenIdsByGroup = allGroupIds.mapValues { (_, ids) ->
                            ids.filterNot { it in materializedIds }.distinct()
                        }.filterValues { it.isNotEmpty() }
                        val perGroupCapped = hiddenIdsByGroup.mapValues { (_, ids) ->
                            if (ids.size > HIDDEN_TAIL_METRICS_MAX) ids.take(HIDDEN_TAIL_METRICS_MAX) else ids
                        }
                        // Many small dropped groups can sum to as many ids as one big one; cap the total
                        // hydrated too, biggest tails first (same "worst offenders first" as the scan cap).
                        var hiddenRunningTotal = 0
                        val cappedHiddenIdsByGroup = LinkedHashMap<String, List<Long>>()
                        for (entry in perGroupCapped.entries.sortedByDescending { it.value.size }) {
                            val size = entry.value.size
                            if (cappedHiddenIdsByGroup.isNotEmpty() &&
                                hiddenRunningTotal + size > HIDDEN_TAIL_TOTAL_MAX
                            ) {
                                break
                            }
                            cappedHiddenIdsByGroup[entry.key] = entry.value
                            hiddenRunningTotal += size
                        }
                        if (cappedHiddenIdsByGroup.size < hiddenIdsByGroup.size ||
                            perGroupCapped.any { (k, v) -> v.size < hiddenIdsByGroup[k]?.size ?: 0 }
                        ) {
                            hiddenTailCapped = true
                            logcat(LogPriority.WARN) {
                                "loadDuplicates: hidden tail exceeds caps ($HIDDEN_TAIL_METRICS_MAX/group, " +
                                    "$HIDDEN_TAIL_TOTAL_MAX total), some entries lack ranking metrics"
                            }
                        }
                        if (cappedHiddenIdsByGroup.isEmpty()) {
                            emptyMap()
                        } else {
                            try {
                                val allHiddenIds = cappedHiddenIdsByGroup.values.flatten().distinct()
                                val metrics = mangaRepository.getSelectionMetricsForIds(allHiddenIds)
                                if (metrics.mapTo(HashSet()) { it.id }.size < allHiddenIds.size) {
                                    hiddenTailLoadFailed = true
                                }
                                val hiddenDownloadCounts = downloadManager.getDownloadCounts(
                                    metrics.map {
                                        Manga.create().copy(id = it.id, source = it.source, title = it.title)
                                    },
                                )
                                val metricsById = metrics.associateBy { it.id }
                                cappedHiddenIdsByGroup.mapValues { (_, ids) ->
                                    ids.mapNotNull { id ->
                                        metricsById[id]?.let {
                                            SelItem(
                                                it.id,
                                                it.source,
                                                it.chapterCount,
                                                it.readCount,
                                                hiddenDownloadCounts[it.id] ?: 0,
                                            )
                                        }
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                hiddenTailLoadFailed = true
                                emptyMap()
                            }
                        }
                    }

                    val committed = publish {
                        it.copy(
                            duplicateGroups = groups,
                            mangaCategories = mangaCategoriesMap,
                            mangaCategoryIdSets = mangaCategoryIdSets,
                            sourceTypeMap = sourceTypeMap,
                            mangaDownloadCounts = downloadCounts,
                            mangaReadCounts = readCounts,
                            pinnedSourceIds = pinnedSourceIds,
                            dismissedGroups = if (preserveDismissed) it.dismissedGroups else emptySet(),
                            isLoading = false,
                            listingTruncated = truncated,
                            listingTotalMatches = listingTotalMatches,
                            scanGroupsTruncated = scanGroupsTruncated,
                            scanTotalGroups = scanTotalGroups,
                            selectionGroups = selectionGroups,
                            allGroupIds = allGroupIds,
                            truncatedGroupExtraItems = truncatedGroupExtraItems,
                            hiddenTailSkipped = hiddenTailSkipped,
                            hiddenTailCapped = hiddenTailCapped,
                            hiddenTailLoadFailed = hiddenTailLoadFailed,
                            precheckProgress = null,
                        )
                    }
                    if (committed) recomputeFiltered()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (current()) {
                        if (preserveDismissed) {
                            publish {
                                it.copy(isLoading = false, hiddenTailLoadFailed = true, precheckProgress = null)
                            }
                        } else {
                            publish {
                                it.copy(
                                    duplicateGroups = emptyMap(),
                                    filteredDuplicateGroups = emptyMap(),
                                    isLoading = false,
                                    precheckProgress = null,
                                    listingTruncated = false,
                                    listingTotalMatches = 0,
                                    scanGroupsTruncated = false,
                                    scanTotalGroups = 0,
                                    selectionGroups = emptyList(),
                                    allGroupIds = emptyMap(),
                                    truncatedGroupExtraItems = emptyMap(),
                                    hiddenTailSkipped = false,
                                    hiddenTailCapped = false,
                                )
                            }
                        }
                    }
                }
            }
            scanJob = job
        }
    }

    /** Listing-mode category restriction, resolved before truncation. */
    private data class ListingCategoryRestriction(
        val dbCategoryIds: List<Long> = emptyList(),
        val includedIds: Set<Long>? = null,
        val excludedIds: Set<Long> = emptySet(),
    )

    private suspend fun resolveListingCategoryRestriction(state: State): ListingCategoryRestriction {
        val hasInclude = state.selectedCategoryFilters.isNotEmpty()
        val hasExclude = state.excludedCategoryFilters.isNotEmpty()
        if (!hasInclude && !hasExclude) return ListingCategoryRestriction()

        val hasUncategorized = UNCATEGORIZED_ID in state.selectedCategoryFilters
        val simpleInclude = state.selectedCategoryFilters.filter { it != UNCATEGORIZED_ID }

        // Fast path: the existing DB-side join already covers this exactly.
        if (!hasUncategorized && !hasExclude && state.categoryIncludeMode == CategoryIncludeMode.ANY) {
            return ListingCategoryRestriction(dbCategoryIds = simpleInclude)
        }

        var includedIds: Set<Long>? = null
        if (hasInclude) {
            val sets = state.selectedCategoryFilters.map { mangaRepository.getFavoriteIdsForCategory(it).toHashSet() }
            includedIds = when (state.categoryIncludeMode) {
                CategoryIncludeMode.ANY -> sets.fold(HashSet()) { acc, s -> acc.apply { addAll(s) } }
                CategoryIncludeMode.ALL -> sets.reduceOrNull { a, b -> (a intersect b).toHashSet() } ?: emptySet()
            }
        }
        val excludedIds = if (hasExclude) {
            state.excludedCategoryFilters.flatMapTo(HashSet()) { mangaRepository.getFavoriteIdsForCategory(it) }
        } else {
            emptySet()
        }
        return ListingCategoryRestriction(includedIds = includedIds, excludedIds = excludedIds)
    }

    /**
     * Groups used by the bulk-selection actions. In listing mode this is the full lightweight set
     * (well beyond the displayed page); otherwise the displayed duplicate groups plus whatever the
     * materialization caps hid. Selection therefore covers every matching novel, not just the
     * materialized rows.
     */
    private fun selectionItemGroups(state: State): List<List<SelItem>> {
        if (state.isLoading) return emptyList()
        return if (state.listingMode) {
            val downloadCounts = state.mangaDownloadCounts
            val searchMatchedIds = if (state.searchQuery.isBlank()) null else state.selectableListingIds()
            state.selectionGroups.mapNotNull { group ->
                group.filter { searchMatchedIds == null || it.id in searchMatchedIds }
                    .map { item -> item.copy(downloadCount = downloadCounts[item.id] ?: item.downloadCount) }
                    .takeIf { it.isNotEmpty() }
            }
        } else {
            val readCounts = state.mangaReadCounts
            val downloadCounts = state.mangaDownloadCounts
            val canIncludeHiddenTail = state.canIncludeHiddenTail
            val visible = state.filteredDuplicateGroups.map { (key, group) ->
                val materialized = group.map { entry ->
                    SelItem(
                        id = entry.manga.id,
                        source = entry.manga.source,
                        chapterCount = entry.chapterCount.toInt(),
                        readCount = readCounts[entry.manga.id] ?: entry.readCount.toInt(),
                        downloadCount = downloadCounts[entry.manga.id] ?: 0,
                    )
                }
                if (canIncludeHiddenTail) {
                    materialized + (state.truncatedGroupExtraItems[key] ?: emptyList())
                } else {
                    materialized
                }
            }
            if (!canIncludeHiddenTail) {
                visible
            } else {
                // Groups dropped entirely by the total-group cap have no materialized rows at all,
                // so they never show up in filteredDuplicateGroups above; their hidden tail IS the
                // whole group.
                val whollyHidden = state.truncatedGroupExtraItems
                    .filterKeys { it !in state.filteredDuplicateGroups && it !in state.dismissedGroups }
                    .values
                visible + whollyHidden
            }
        }
    }

    private fun selectableIds(state: State): Set<Long> {
        if (state.isLoading) return emptySet()
        if (state.listingMode) {
            return selectionItemGroups(state).flatMapTo(HashSet()) { group -> group.map { it.id } }
        }
        val ids = state.filteredDuplicateGroups.flatMapTo(HashSet()) { (key, group) ->
            state.selectableGroupIds(key, group)
        }
        return state.whollyHiddenGroupIdLists().flatMapTo(ids) { it }
    }

    fun setMatchMode(mode: DuplicateMatchMode) {
        if (mode != state.value.matchMode) {
            updateSelectionState { it.copy(matchMode = mode, selection = emptySet()) }
            if (state.value.hasStartedAnalysis) loadDuplicates()
        }
    }

    fun setListingMode(enabled: Boolean) {
        if (enabled == state.value.listingMode) return
        updateSelectionState { it.copy(listingMode = enabled, selection = emptySet()) }
        if (state.value.hasStartedAnalysis) loadDuplicates()
    }

    fun setBlankTitleFilter(filter: BlankTitleFilter) {
        if (filter == state.value.blankTitleFilter) return
        updateSelectionState { it.copy(blankTitleFilter = filter, selection = emptySet()) }
        if (state.value.hasStartedAnalysis) loadDuplicates()
    }

    fun toggleCategoryFilter(categoryId: Long) {
        updateSelectionState { state ->
            when {
                // Currently included → move to excluded
                categoryId in state.selectedCategoryFilters -> state.copy(
                    selectedCategoryFilters = state.selectedCategoryFilters - categoryId,
                    excludedCategoryFilters = state.excludedCategoryFilters + categoryId,
                )
                // Currently excluded → remove filter
                categoryId in state.excludedCategoryFilters -> state.copy(
                    excludedCategoryFilters = state.excludedCategoryFilters - categoryId,
                )
                // Not filtered → include
                else -> state.copy(
                    selectedCategoryFilters = state.selectedCategoryFilters + categoryId,
                )
            }
        }
        refreshAfterCategoryChange()
    }

    fun clearCategoryFilters() {
        updateSelectionState { it.copy(selectedCategoryFilters = emptySet(), excludedCategoryFilters = emptySet()) }
        refreshAfterCategoryChange()
    }

    fun setCategoryIncludeMode(mode: CategoryIncludeMode) {
        updateSelectionState { it.copy(categoryIncludeMode = mode) }
        refreshAfterCategoryChange()
    }

    fun setFilterByGroupCategory(filter: Boolean) {
        updateSelectionState { it.copy(filterByGroupCategory = filter) }
        refreshAfterCategoryChange()
    }

    fun setApplyLibraryFilters(enabled: Boolean) {
        updateSelectionState { state ->
            state.copy(
                applyLibraryFilters = enabled,
                libraryFilterSnapshot = if (enabled) captureLibraryFilterSnapshot() else state.libraryFilterSnapshot,
                selection = emptySet(),
            )
        }
        if (!state.value.hasStartedAnalysis) return
        // Library filters bound the listing materialization and selectionGroups the same way
        // category filters do, so a change must reload rather than just recompute in-memory.
        if (state.value.listingMode) loadDuplicates() else recomputeFiltered()
    }

    private fun TriState.toDbInt(): Long = when (this) {
        TriState.DISABLED -> 0L
        TriState.ENABLED_IS -> 1L
        TriState.ENABLED_NOT -> 2L
    }

    /** U+001F-joined lowercased included tags, ASCII-only, for the DB superset prefilter. */
    private fun buildIncludedTagsCsv(snapshot: LibraryFilterSnapshot): String {
        val incTags = snapshot.includedTags.map { it.trim() }.filter { it.isNotEmpty() }
        val allAscii = incTags.all { tag -> tag.all { it.code < 128 } }
        return if (incTags.isNotEmpty() && allAscii) incTags.joinToString("\u001F") { it.lowercase() } else ""
    }

    private fun captureLibraryFilterSnapshot(): LibraryFilterSnapshot {
        val tagFilterEnabled = libraryPreferences.tagFilterEnabled.get()
        val snapshot = LibraryFilterSnapshot(
            filterDownloaded = libraryPreferences.filterDownloaded.get(),
            filterUnread = libraryPreferences.filterUnread.get(),
            filterStarted = libraryPreferences.filterStarted.get(),
            filterCompleted = libraryPreferences.filterCompleted.get(),
            filterChapterCount = libraryPreferences.filterChapterCount().get(),
            filterChapterCountThreshold = libraryPreferences.filterChapterCountThreshold.get(),
            includedTags = if (tagFilterEnabled) libraryPreferences.includedTags.get() else emptySet(),
            excludedTags = if (tagFilterEnabled) libraryPreferences.excludedTags.get() else emptySet(),
            filterNoTags = if (tagFilterEnabled) libraryPreferences.filterNoTags().get() else TriState.DISABLED,
            tagIncludeModeAnd = libraryPreferences.tagIncludeMode.get(),
            tagExcludeModeAnd = libraryPreferences.tagExcludeMode.get(),
            tagCaseSensitive = libraryPreferences.tagCaseSensitive.get(),
            excludedExtensions = if (libraryPreferences.extensionFilterEnabled.get()) {
                libraryPreferences.excludedExtensions.get().mapNotNullTo(HashSet()) { it.toLongOrNull() }
            } else {
                emptySet()
            },
        )
        return snapshot
    }

    fun setSortMode(mode: SortMode) {
        state.update { it.copy(sortMode = mode) }
        recomputeFiltered()
    }

    fun toggleShowFullUrls() {
        state.update { it.copy(showFullUrls = !it.showFullUrls) }
    }

    fun toggleSelection(mangaId: Long) {
        updateSelectionState { state ->
            val newSelection = if (mangaId in state.selection) {
                state.selection - mangaId
            } else {
                state.selection + mangaId
            }
            state.copy(selection = newSelection)
        }
    }

    fun clearSelection() {
        updateSelectionState { it.copy(selection = emptySet()) }
    }

    fun invertSelection() {
        updateSelectionState { state ->
            state.copy(selection = selectableIds(state) - state.selection)
        }
    }

    fun selectAllDuplicates() {
        updateSelectionState { state ->
            state.copy(selection = selectableIds(state))
        }
    }

    fun selectAllExceptFirst() {
        updateSelectionState { state ->
            val ids = if (state.listingMode) {
                selectionItemGroups(state).flatMapTo(HashSet()) { group -> group.drop(1).map { it.id } }
            } else {
                val visible = state.filteredDuplicateGroups.flatMapTo(HashSet()) { (key, group) ->
                    state.selectableGroupIds(key, group) - setOfNotNull(group.firstOrNull()?.manga?.id)
                }
                state.whollyHiddenGroupIdLists().flatMapTo(visible) { it.drop(1) }
            }
            state.copy(selection = ids)
        }
    }

    /**
     * Select the pinned source novel in each group (the one from a pinned source).
     * If no pinned source in a group, selects the first novel.
     */
    fun selectPinnedInGroups() {
        val pinned = pinnedSourceIds
        updateSelectionState { state ->
            val ids = selectionItemGroups(state).mapNotNullTo(HashSet()) { group ->
                (group.firstOrNull { it.source in pinned } ?: group.firstOrNull())?.id
            }
            state.copy(selection = ids)
        }
    }

    /**
     * Select all novels except those from pinned sources in each group.
     * Useful to keep pinned sources and delete the rest.
     */
    fun selectNonPinnedInGroups() {
        val pinned = pinnedSourceIds
        updateSelectionState { state ->
            val ids = selectionItemGroups(state)
                .flatMapTo(HashSet()) { group -> group.filter { it.source !in pinned }.map { it.id } }
            state.copy(selection = ids)
        }
    }

    fun selectLowestChapterCount() {
        updateSelectionState { state ->
            val ids = selectionItemGroups(state)
                .mapNotNullTo(HashSet()) { group -> group.minByOrNull { it.chapterCount }?.id }
            state.copy(selection = ids)
        }
    }

    fun selectHighestChapterCount() {
        updateSelectionState { state ->
            val ids = selectionItemGroups(state)
                .mapNotNullTo(HashSet()) { group -> group.maxByOrNull { it.chapterCount }?.id }
            state.copy(selection = ids)
        }
    }

    fun selectLowestDownloadCount() {
        updateSelectionState { state ->
            val ids = selectionItemGroups(state).mapNotNullTo(HashSet()) { group ->
                group.filter { it.downloadCount > 0 }.minByOrNull { it.downloadCount }?.id
            }
            state.copy(selection = ids)
        }
    }

    fun selectHighestDownloadCount() {
        updateSelectionState { state ->
            val ids = selectionItemGroups(state).mapNotNullTo(HashSet()) { group ->
                group.filter { it.downloadCount > 0 }.maxByOrNull { it.downloadCount }?.id
            }
            state.copy(selection = ids)
        }
    }

    fun selectLowestReadCount() {
        updateSelectionState { state ->
            val ids = selectionItemGroups(state).mapNotNullTo(HashSet()) { group ->
                group.filter { it.readCount > 0 }.minByOrNull { it.readCount }?.id
            }
            state.copy(selection = ids)
        }
    }

    fun selectHighestReadCount() {
        updateSelectionState { state ->
            val ids = selectionItemGroups(state).mapNotNullTo(HashSet()) { group ->
                group.filter { it.readCount > 0 }.maxByOrNull { it.readCount }?.id
            }
            state.copy(selection = ids)
        }
    }

    fun selectGroup(groupTitle: String) {
        if (state.value.isLoading) return
        val snapshot = state.value
        val group = snapshot.filteredDuplicateGroups[groupTitle] ?: return
        val groupIds = snapshot.selectableGroupIds(groupTitle, group)
        updateSelectionState { state ->
            val allSelected = groupIds.isNotEmpty() && state.selection.containsAll(groupIds)
            val newSelection = if (allSelected) state.selection - groupIds else state.selection + groupIds
            state.copy(selection = newSelection)
        }
    }

    fun dismissGroup(groupTitle: String) {
        val snapshot = state.value
        // Deselect the whole group, including members the materialization caps hid.
        val groupIds = snapshot.allGroupIds[groupTitle]?.toSet()
            ?: snapshot.duplicateGroups[groupTitle]?.map { it.manga.id }?.toSet()
            ?: emptySet()
        updateSelectionState { state ->
            state.copy(
                dismissedGroups = state.dismissedGroups + groupTitle,
                selection = state.selection - groupIds,
            )
        }
        recomputeFiltered()
    }

    /** Classify a source by type: JS, local, or unavailable. */
    private fun classifySourceType(sourceId: Long): SourceType {
        val source = sourceManager.get(sourceId) ?: return SourceType.STUB
        return when {
            source.isLocal() -> SourceType.LOCAL
            source is JsSource -> SourceType.JS
            else -> SourceType.STUB
        }
    }

    fun setSourcePriority(type: SourceType, priority: Int) {
        val newMap = state.value.sourcePriorities + (type to priority)
        state.update { state ->
            state.copy(sourcePriorities = newMap)
        }
        // Persist to preferences
        val serialized = newMap.entries
            .filter { it.value != 0 }
            .joinToString(";") { "${it.key.name}:${it.value}" }
        libraryPreferences.sourceTypePriorities.set(serialized)
        recomputeFiltered()
    }

    /**
     * Select the lowest-priority source entry in each duplicate group.
     * This keeps the highest-priority entry and marks the rest for deletion.
     */
    fun selectLowestSourcePriority() {
        updateSelectionState { state ->
            val ids = selectionItemGroups(state).flatMapTo(HashSet()) { group ->
                if (group.size < 2) {
                    emptyList()
                } else {
                    group.sortedByDescending { state.getSourcePriority(it.source) }.drop(1).map { it.id }
                }
            }
            state.copy(selection = ids)
        }
    }

    /**
     * Select the highest-priority source entry in each duplicate group.
     */
    fun selectHighestSourcePriority() {
        updateSelectionState { state ->
            val ids = selectionItemGroups(state).mapNotNullTo(HashSet()) { group ->
                group.maxByOrNull { state.getSourcePriority(it.source) }?.id
            }
            state.copy(selection = ids)
        }
    }

    suspend fun getSelectedUrls(): List<String> {
        val selectedIds = state.value.selection.toList()
        if (selectedIds.isEmpty()) return emptyList()
        return mangaRepository.getMangaWithCountsLight(selectedIds)
            .map { mangaWithCount ->
                val manga = mangaWithCount.manga
                val url = manga.url
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    url
                } else {
                    when (val source = sourceManager.getOrStub(manga.source)) {
                        is JsSource -> try {
                            source.resolveUrl(url, isNovel = true)
                        } catch (_: Exception) {
                            source.baseUrl + url
                        }
                        else -> url
                    }
                }
            }
    }

    fun openDeleteDialog() {
        val ids: List<Long>
        val request: Long
        val generation: Long
        val revision: Long
        synchronized(stateLock) {
            val current = state.value
            if (current.selection.isEmpty() || current.isLoading) return
            ids = current.selection.toList()
            request = ++deleteEligibilityRequest
            generation = scanGeneration
            revision = selectionRevision
            state.update {
                it.copy(
                    showDeleteDialog = false,
                    deleteEligibilityLoading = true,
                    deleteDownloadsAllowed = false,
                )
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            var eligible = true
            try {
                ids.chunked(DELETE_CHUNK).forEach { chunk ->
                    currentCoroutineContext().ensureActive()
                    synchronized(stateLock) {
                        if (request != deleteEligibilityRequest || generation != scanGeneration ||
                            revision != selectionRevision
                        ) {
                            return@launch
                        }
                    }
                    val metrics = mangaRepository.getSelectionMetricsForIds(chunk)
                    if (metrics.mapTo(HashSet()) { it.id } != chunk.toSet()) {
                        eligible = false
                    } else if (metrics.any { metric ->
                            sourceManager.get(metric.source)?.isLocal() != false
                        }
                    ) {
                        eligible = false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                eligible = false
            }
            currentCoroutineContext().ensureActive()
            synchronized(stateLock) {
                if (request == deleteEligibilityRequest && generation == scanGeneration &&
                    revision == selectionRevision
                ) {
                    state.update {
                        it.copy(
                            showDeleteDialog = true,
                            deleteEligibilityLoading = false,
                            deleteDownloadsAllowed = eligible,
                        )
                    }
                }
            }
        }
    }

    fun closeDeleteDialog() {
        synchronized(stateLock) {
            deleteEligibilityRequest++
            state.update { it.copy(showDeleteDialog = false, deleteEligibilityLoading = false) }
        }
    }

    fun openMoveToCategoryDialog() {
        val missingIds: Set<Long>
        val request: Long
        val generation: Long
        val revision: Long
        synchronized(stateLock) {
            val current = state.value
            if (current.selection.isEmpty() || current.isLoading) return
            missingIds = current.selection - current.mangaCategoryIdSets.keys
            request = ++categoryDialogRequest
            generation = scanGeneration
            revision = selectionRevision
            state.update { it.copy(showMoveToCategoryDialog = false, categoryLookupFailed = false) }
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val missingCategories = if (missingIds.isEmpty()) {
                    emptyMap()
                } else {
                    getCategories.awaitForMangas(missingIds.toList())
                }
                val missingCategoryIds = missingIds.associateWith { id ->
                    missingCategories[id]?.mapTo(HashSet<Long>()) { it.id }.orEmpty()
                        .ifEmpty { setOf(UNCATEGORIZED_ID) }
                }
                currentCoroutineContext().ensureActive()
                synchronized(stateLock) {
                    if (request == categoryDialogRequest && generation == scanGeneration &&
                        revision == selectionRevision
                    ) {
                        state.update {
                            it.copy(
                                mangaCategoryIdSets = it.mangaCategoryIdSets + missingCategoryIds,
                                showMoveToCategoryDialog = true,
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                synchronized(stateLock) {
                    if (request == categoryDialogRequest && generation == scanGeneration &&
                        revision == selectionRevision
                    ) {
                        state.update { it.copy(categoryLookupFailed = true) }
                    }
                }
            }
        }
    }

    fun closeMoveToCategoryDialog() {
        synchronized(stateLock) {
            categoryDialogRequest++
            state.update { it.copy(showMoveToCategoryDialog = false) }
        }
    }

    fun clearCategoryLookupError() {
        state.update { it.copy(categoryLookupFailed = false) }
    }

    fun selectionContainsLocalManga(): Boolean {
        return !state.value.deleteDownloadsAllowed || state.value.deleteEligibilityLoading
    }

    suspend fun deleteSelected(
        removeFromLibrary: Boolean,
        deleteDownloads: Boolean,
        clearChaptersFromDb: Boolean,
        deleteTranslations: Boolean,
        clearCovers: Boolean,
        clearDescriptions: Boolean,
        clearTags: Boolean,
    ): Boolean {
        val confirmed = captureSelection()
        if (confirmed.ids.isEmpty()) return true
        return try {
            bulkActionMutex.withLock {
                withContext(Dispatchers.IO) {
                    val failed = HashSet<Long>()
                    confirmed.ids.chunked(DELETE_CHUNK).forEach { idChunk ->
                        currentCoroutineContext().ensureActive()
                        val rows = try {
                            mangaRepository.getMangaWithCountsLight(idChunk).map { it.manga }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            failed += idChunk
                            return@forEach
                        }
                        failed += idChunk.filterNot { id -> rows.any { it.id == id } }

                        if (deleteDownloads) {
                            rows.groupBy { it.source }.forEach { (sourceId, mangas) ->
                                currentCoroutineContext().ensureActive()
                                try {
                                    val source = sourceManager.get(sourceId)
                                    when {
                                        source == null -> failed += mangas.map { it.id }
                                        source.isLocal() -> failed += mangas.map { it.id }
                                        !downloadManager.deleteMangas(mangas, source) -> failed += mangas.map { it.id }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    failed += mangas.map { it.id }
                                    logcat(LogPriority.ERROR, e) { "Failed to delete downloads for source $sourceId" }
                                }
                            }
                        }

                        if (deleteTranslations) {
                            rows.forEach { manga ->
                                try {
                                    translatedChapterRepository.deleteAllForManga(
                                        sourceManager.getOrStub(manga.source).toString(),
                                        manga.title,
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    failed += manga.id
                                    logcat(LogPriority.ERROR, e) {
                                        "Failed to delete translations for novel ${manga.id}"
                                    }
                                }
                            }
                        }
                    }

                    val clearOperations = buildList {
                        if (clearChaptersFromDb) add(LibraryClearJob.OP_CLEAR_CHAPTERS)
                        if (clearCovers) add(LibraryClearJob.OP_CLEAR_COVERS)
                        if (clearDescriptions) add(LibraryClearJob.OP_CLEAR_DESCRIPTIONS)
                        if (clearTags) add(LibraryClearJob.OP_CLEAR_TAGS)
                    }
                    if (clearOperations.isNotEmpty() && confirmed.ids.isNotEmpty()) {
                        try {
                            // Resolve worker infrastructure only for a real, requested clear operation.
                            val cleared = LibraryClearJob.startAndAwait(context, confirmed.ids, clearOperations)
                            if (!cleared) failed += confirmed.ids
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logcat(LogPriority.ERROR, e) { "Requested duplicate cleanup failed" }
                            failed += confirmed.ids
                        }
                    }

                    val completed = if (removeFromLibrary) {
                        val candidates = confirmed.ids.filterNot { it in failed }
                        val unfavorited = HashSet<Long>()
                        candidates.chunked(DELETE_CHUNK).forEach { chunk ->
                            currentCoroutineContext().ensureActive()
                            try {
                                if (mangaRepository.updateAll(
                                        chunk.map {
                                            tachiyomi.domain.manga.model.MangaUpdate(it) { favoriteAt = null }
                                        },
                                    )
                                ) {
                                    unfavorited += chunk
                                } else {
                                    failed += chunk
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failed += chunk
                                logcat(LogPriority.ERROR, e) { "Error batch updating manga favorites" }
                            }
                        }
                        unfavorited.chunked(DELETE_CHUNK).forEach { chunk ->
                            currentCoroutineContext().ensureActive()
                            // Automatic cleanup is best effort, after the database write succeeded.
                            // It is distinct from checked, user-requested Clear covers in the worker.
                            try {
                                mangaRepository.getMangaWithCountsLight(chunk).forEach { row ->
                                    currentCoroutineContext().ensureActive()
                                    try {
                                        row.manga.removeCovers(coverCache)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        logcat(LogPriority.WARN) {
                                            "Automatic cover cleanup failed for novel ${row.manga.id}"
                                        }
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                logcat(LogPriority.WARN) { "Could not resolve novels for automatic cover cleanup" }
                            }
                        }
                        unfavorited
                    } else {
                        confirmed.ids.filterNot { it in failed }.toSet()
                    }

                    currentCoroutineContext().ensureActive()
                    reconcileCompletedSelection(confirmed, completed)
                    state.update { it.copy(showDeleteDialog = false, deleteEligibilityLoading = false) }
                    currentCoroutineContext().ensureActive()
                    loadDuplicates()
                    failed.isEmpty()
                }
            }
        } finally {
            releaseSelectionSnapshot(confirmed)
        }
    }

    /** @return true if every requested category change persisted. */
    suspend fun moveSelectedToCategories(addCategories: List<Long>, removeCategories: List<Long>): Boolean {
        val confirmed = captureSelection()
        if (confirmed.ids.isEmpty()) return true
        return try {
            bulkActionMutex.withLock {
                withContext(Dispatchers.IO) {
                    val saved = setMangaCategories.update(confirmed.ids, addCategories, removeCategories) ==
                        SetMangaCategories.UpdateResult.Saved
                    currentCoroutineContext().ensureActive()
                    if (saved) reconcileCompletedSelection(confirmed, confirmed.ids.toSet())
                    state.update { it.copy(showMoveToCategoryDialog = false) }
                    currentCoroutineContext().ensureActive()
                    loadDuplicates()
                    saved
                }
            }
        } finally {
            releaseSelectionSnapshot(confirmed)
        }
    }

    companion object {
        const val LISTING_MAX = 2000
        private const val LISTING_HIDDEN_METRICS_MAX = 20_000
        private const val UNCATEGORIZED_ID = 0L
        private const val TAG_PRECISE_RECHECK_MAX = 200_000
        private const val TAG_PRECHECK_CHUNK = 2000
        private const val DELETE_CHUNK = 100
        private const val HIDDEN_TAIL_METRICS_MAX = 20_000
        private const val HIDDEN_TAIL_TOTAL_MAX = 200_000

        fun matchesTagFilter(genre: List<String>?, snapshot: LibraryFilterSnapshot): Boolean {
            if (snapshot.includedTags.isEmpty() &&
                snapshot.excludedTags.isEmpty() &&
                snapshot.filterNoTags == TriState.DISABLED
            ) {
                return true
            }

            val mangaTags = genre.orEmpty()

            if (snapshot.filterNoTags != TriState.DISABLED) {
                val hasNoTags = mangaTags.none { it.isNotBlank() }
                when (snapshot.filterNoTags) {
                    TriState.ENABLED_IS -> if (!hasNoTags) return false
                    TriState.ENABLED_NOT -> if (hasNoTags) return false
                    TriState.DISABLED -> {}
                }
            }

            fun normalize(tag: String) = tag.trim().let { if (snapshot.tagCaseSensitive) it else it.lowercase() }
            val normalizedIncluded = snapshot.includedTags.mapTo(HashSet()) { normalize(it) }
            val normalizedExcluded = snapshot.excludedTags.mapTo(HashSet()) { normalize(it) }

            if (normalizedExcluded.isNotEmpty()) {
                val hasExcludedTag = if (snapshot.tagExcludeModeAnd) {
                    normalizedExcluded.all { excludedTag -> mangaTags.any { normalize(it) == excludedTag } }
                } else {
                    mangaTags.any { normalize(it) in normalizedExcluded }
                }
                if (hasExcludedTag) return false
            }

            if (normalizedIncluded.isNotEmpty()) {
                val hasIncludedTag = if (snapshot.tagIncludeModeAnd) {
                    normalizedIncluded.all { includedTag -> mangaTags.any { normalize(it) == includedTag } }
                } else {
                    mangaTags.any { normalize(it) in normalizedIncluded }
                }
                if (!hasIncludedTag) return false
            }

            return true
        }
    }
}
