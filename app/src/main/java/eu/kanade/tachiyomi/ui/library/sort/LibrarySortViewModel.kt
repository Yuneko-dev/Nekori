package eu.kanade.tachiyomi.ui.library.sort

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.tachiyomi.data.library.ai.CategoryPlan
import eu.kanade.tachiyomi.data.library.ai.CategoryRules
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager.Novel
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager.Task
import eu.kanade.tachiyomi.data.library.ai.LibrarySorter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetSortModeForCategory
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryAiRank
import tachiyomi.domain.library.model.LibrarySort
import tachiyomi.domain.library.repository.LibraryAiRepository
import tachiyomi.domain.library.service.LibraryPreferences

@AssistedInject
class LibrarySortViewModel(
    @Assisted private val selectedIds: Set<Long>,
    @Assisted private val categoryId: Long?,
    private val manager: LibrarySortManager,
    private val sorter: LibrarySorter,
    private val repository: LibraryAiRepository,
    private val getCategories: GetCategories,
    private val setSortModeForCategory: SetSortModeForCategory,
    private val libraryPreferences: LibraryPreferences,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey(Factory::class)
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(selectedIds: Set<Long>, categoryId: Long?): LibrarySortViewModel
    }

    enum class Scope { SELECTION, UNCATEGORIZED, CATEGORY, LIBRARY }

    val state: StateFlow<State>
        field = MutableStateFlow(
            State(
                wish = libraryPreferences.aiRankWish.get(),
                moods = libraryPreferences.aiMoods.get(),
            ),
        )

    val run: StateFlow<LibrarySortManager.State> = manager.state

    init {
        // Applied or undone changes move novels between the scopes, so they are counted again. The first load can't
        // wait for that: the screen may be opened while a run is still going.
        manager.state
            .map { it is LibrarySortManager.State.Idle || it is LibrarySortManager.State.Applied }
            .distinctUntilChanged()
            .onEach { if (it || state.value.library == null) loadLibrary() }
            .launchIn(viewModelScope)
        combine(
            repository.getRankWishesAsFlow(),
            state.map { it.wish.trim() }.distinctUntilChanged().flatMapLatest(repository::getRanksAsFlow),
            repository.getMoodsAsFlow(),
            ::Triple,
        )
            .onEach { (wishes, ranks, moods) ->
                state.update { it.copy(savedWishes = wishes, ranks = ranks, foundMoods = moods) }
            }
            .launchIn(viewModelScope)
        checkConfiguration()
    }

    /** Also called when the user returns from the AI settings. */
    fun checkConfiguration() {
        val config = runCatching(sorter::resolveConfig).getOrNull()
        state.update {
            it.copy(isConfigured = config?.isComplete == true, providerName = config?.provider?.alias.orEmpty())
        }
    }

    private suspend fun loadLibrary() {
        val library = manager.loadLibrary()
        val novelsByScope = buildMap {
            library.novels.filter { it.id in selectedIds }.takeIf { it.isNotEmpty() }?.let { put(Scope.SELECTION, it) }
            put(Scope.UNCATEGORIZED, library.novels.filter { it.categoryIds.isEmpty() })
            val category = library.categories.find { it.id == categoryId }
            if (category != null) {
                put(Scope.CATEGORY, library.novels.filter { category.id in it.categoryIds })
            }
            put(Scope.LIBRARY, library.novels)
        }
        state.update { current ->
            current.copy(
                library = library,
                categoryName = library.categories.find { it.id == categoryId }?.name.orEmpty(),
                novelsByScope = novelsByScope,
                scope = current.scope?.takeIf(novelsByScope::containsKey)
                    ?: Scope.entries.first { novelsByScope[it].orEmpty().isNotEmpty() || it == Scope.LIBRARY },
                allowNewCategories = current.allowNewCategories || library.categories.isEmpty(),
            )
        }
    }

    fun update(change: (State) -> State) = state.update(change)

    fun start() {
        val current = state.value
        val library = current.library ?: return
        when (current.task) {
            Task.CATEGORIES -> manager.suggestCategories(
                library = library,
                novels = current.novels,
                options = LibrarySortManager.CategoryOptions(
                    rules = CategoryRules(
                        maxNewCategories = if (current.allowNewCategories) current.maxNewCategories else 0,
                        maxPerNovel = current.maxPerNovel,
                        instructions = current.instructions,
                    ),
                    replace = current.replace,
                    withExamples = current.withExamples,
                ),
            )
            Task.RANKING -> manager.rank(current.novels, current.wish.trim(), current.again)
            Task.MOODS -> {
                libraryPreferences.aiMoods.set(current.moods.trim())
                manager.findMoods(current.novels, current.moodList, current.again)
            }
        }
    }

    fun stop() = manager.stop()

    fun reset() = manager.reset()

    fun editPlan(edit: (CategoryPlan) -> CategoryPlan) =
        manager.editPlan(edit)

    fun applyPlan() = manager.applyPlan()

    fun undo() = manager.undo()

    /** Sorts the library, or the open category if categories have their own order, by the current wish. */
    fun sortByRanking() {
        libraryPreferences.aiRankWish.set(state.value.wish.trim())
        viewModelScope.launchIO {
            val category = getCategories.await().find { it.id == (categoryId ?: Category.UNCATEGORIZED_ID) }
            setSortModeForCategory.await(category, LibrarySort.Type.AiRank, LibrarySort.Direction.Descending)
        }
    }

    fun deleteRanking() {
        viewModelScope.launchIO { repository.deleteRanks(state.value.wish.trim()) }
    }

    fun deleteMoods() {
        viewModelScope.launchIO { repository.deleteAllMoods() }
    }

    @Immutable
    data class State(
        val library: LibrarySortManager.Library? = null,
        val isConfigured: Boolean = true,
        val providerName: String = "",
        val task: Task = Task.CATEGORIES,
        val scope: Scope? = null,
        val categoryName: String = "",
        val novelsByScope: Map<Scope, List<Novel>> = emptyMap(),
        val allowNewCategories: Boolean = false,
        val maxNewCategories: Int = 5,
        val maxPerNovel: Int = 1,
        val replace: Boolean = false,
        val withExamples: Boolean = true,
        val instructions: String = "",
        val wish: String = "",
        val moods: String = "",
        /** Asks again for novels that have a score or moods already. */
        val again: Boolean = false,
        val savedWishes: List<String> = emptyList(),
        val ranks: Map<Long, LibraryAiRank> = emptyMap(),
        val foundMoods: Map<Long, List<String>> = emptyMap(),
    ) {
        val novels: List<Novel> get() = novelsByScope[scope].orEmpty()

        val moodList: List<String> get() = moods.split(',').map(String::trim).filter(String::isNotEmpty)

        /** The novels the AI would be asked about. */
        val openCount: Int
            get() = when (task) {
                Task.CATEGORIES -> novels.size
                Task.RANKING -> if (again) novels.size else novels.count { it.id !in ranks }
                Task.MOODS -> if (again) novels.size else novels.count { it.id !in foundMoods }
            }

        val requestCount: Int get() = LibrarySorter.requestCount(openCount)

        val canStart: Boolean
            get() = isConfigured && openCount > 0 && when (task) {
                Task.CATEGORIES -> allowNewCategories || library?.categories.orEmpty().isNotEmpty()
                Task.RANKING -> wish.isNotBlank()
                Task.MOODS -> true
            }

        /** The novels in scope with a score for the wish, best first. */
        val rankedNovels: List<Pair<Novel, LibraryAiRank>>
            get() = novels.mapNotNull { novel -> ranks[novel.id]?.let { novel to it } }
                .sortedByDescending { (_, rank) -> rank.score }
    }
}
