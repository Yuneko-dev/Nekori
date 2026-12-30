package eu.kanade.tachiyomi.data.library.ai

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.isNovelSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.DeleteCategory
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.library.repository.LibraryAiRepository
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.model.AiErrorCode
import tachiyomi.domain.translation.model.AiExecutionConfig
import tachiyomi.domain.translation.model.LanguageCodes
import tachiyomi.domain.translation.model.LlmResult
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.novel.TDMR

/**
 * The one AI sorting run there can be, and what came out of it.
 *
 * It belongs to the app and not to a screen: a large library takes minutes, and answers that were paid for must not
 * get lost by leaving the screen.
 */
@Inject
@SingleIn(AppScope::class)
class LibrarySortManager(
    private val context: Context,
    private val sorter: LibrarySorter,
    private val repository: LibraryAiRepository,
    private val mangaRepository: MangaRepository,
    private val categoryRepository: CategoryRepository,
    private val getCategories: GetCategories,
    private val setMangaCategories: SetMangaCategories,
    private val createCategoryWithName: CreateCategoryWithName,
    private val deleteCategory: DeleteCategory,
    private val sourceManager: SourceManager,
    private val translationPreferences: TranslationPreferences,
    @AppCoroutineScope private val scope: CoroutineScope,
) {
    enum class Task { CATEGORIES, RANKING, MOODS }

    /** @property categoryIds the user's categories the novel is in, without the default one */
    data class Novel(val id: Long, val title: String, val categoryIds: Set<Long>)

    data class Library(val novels: List<Novel>, val categories: List<Category>)

    data class CategoryOptions(
        val rules: CategoryRules,
        /** Whether novels leave the categories they are in now. */
        val replace: Boolean,
        val withExamples: Boolean,
    )

    sealed interface State {
        data object Idle : State
        data class Running(val task: Task, val done: Int, val total: Int) : State

        /** Suggestions waiting for the user. Nothing in the library has changed yet. */
        data class Review(val plan: CategoryPlan, val error: String?, val unanswered: Int = 0) : State
        data class Applying(val plan: CategoryPlan) : State
        data class Applied(val change: AppliedPlan) : State

        /** A ranking or moods, which are saved already. */
        data class Saved(val task: Task, val novelCount: Int, val unanswered: Int, val error: String?) : State
        data class Failed(val message: String) : State
    }

    /** What it takes to undo a plan. */
    data class AppliedPlan(
        val novelCount: Int,
        val before: Map<Long, Set<Long>>,
        val after: Map<Long, Set<Long>>,
        val createdCategoryIds: List<Long>,
    )

    val state: StateFlow<State>
        field = MutableStateFlow<State>(State.Idle)

    private var job: Job? = null

    /** What a run for categories has found so far, for when it is stopped. */
    @Volatile
    private var partialPlan: CategoryPlan? = null

    suspend fun loadLibrary(): Library {
        val categories = getCategories.await()
            .filter { !it.isSystemCategory && it.contentType != Category.CONTENT_TYPE_MANGA }
        val categoryIds = categories.mapTo(HashSet()) { it.id }
        val pairs = categoryRepository.getAllMangaCategoryPairs().groupBy({ it.first }, { it.second })
        val novels = buildList {
            var afterId = 0L
            while (true) {
                val page = mangaRepository.getFavoritesEntryPaged(afterId, PAGE_SIZE)
                if (page.isEmpty()) break
                afterId = page.last().id
                page.filter { it.isNovel || sourceManager.getOrStub(it.source).isNovelSource() }.mapTo(this) { novel ->
                    Novel(novel.id, novel.title, pairs[novel.id].orEmpty().filterTo(HashSet(), categoryIds::contains))
                }
            }
        }
        return Library(novels, categories)
    }

    fun suggestCategories(library: Library, novels: List<Novel>, options: CategoryOptions) =
        start(Task.CATEGORIES, novels) { config ->
            val sorted = novels.mapTo(HashSet()) { it.id }
            val task = CategorySortTask(
                categories = library.categories.map { category ->
                    val examples = if (options.withExamples) {
                        library.novels.filter { category.id in it.categoryIds && it.id !in sorted }
                            .shuffled()
                            .take(EXAMPLES_PER_CATEGORY)
                            .map { it.title }
                    } else {
                        emptyList()
                    }
                    SortCategory(category.name, examples)
                },
                rules = options.rules,
            )
            val suggestions = mutableMapOf<Long, List<String>>()
            fun plan() = CategoryPlan.create(
                novels = novels.filter { it.id in suggestions },
                categories = library.categories,
                suggestions = suggestions,
                newCategories = task.newCategories,
                replace = options.replace,
            )
            val outcome = sorter.run(
                config,
                task,
                novels.map {
                    it.id
                },
                mangaRepository::getMangasByIds,
            ) { found, done ->
                suggestions += found
                partialPlan = plan()
                state.value = State.Running(Task.CATEGORIES, done, novels.size)
            }
            if (suggestions.isEmpty()) {
                State.Failed(outcome.failure?.let(::describe) ?: context.stringResource(TDMR.strings.ai_sort_no_answer))
            } else {
                State.Review(plan(), outcome.failure?.let(::describe), outcome.unanswered.size)
            }
        }

    /** Scores only the novels that have no score for [wish] yet, unless [again]. */
    fun rank(novels: List<Novel>, wish: String, again: Boolean) = start(Task.RANKING, novels) { config ->
        if (again) repository.deleteRanks(wish)
        val ranked = repository.getRanks(wish).keys
        val language = LanguageCodes.getDisplayName(translationPreferences.targetLanguage().get())
        saveEach(Task.RANKING, novels.filterNot { it.id in ranked }) { ids, onBatch ->
            sorter.run(config, RankSortTask(wish, language), ids, mangaRepository::getMangasByIds) { ranks, done ->
                repository.saveRanks(wish, ranks)
                onBatch(ranks.size, done)
            }
        }
    }

    /** Finds moods only for the novels that have none yet, unless [again]. */
    fun findMoods(novels: List<Novel>, moods: List<String>, again: Boolean) = start(Task.MOODS, novels) { config ->
        val known = repository.getMoods()
        val open = if (again) novels else novels.filterNot { it.id in known }
        saveEach(Task.MOODS, open) { ids, onBatch ->
            val task = MoodSortTask(moods, inUse = known.values.flatten().distinct())
            sorter.run(config, task, ids, mangaRepository::getMangasByIds) { found, done ->
                repository.saveMoods(found)
                onBatch(found.size, done)
            }
        }
    }

    private suspend fun saveEach(
        task: Task,
        novels: List<Novel>,
        run: suspend (ids: List<Long>, onBatch: (saved: Int, done: Int) -> Unit) -> LibrarySorter.Outcome,
    ): State {
        var savedCount = 0
        state.value = State.Running(task, 0, novels.size)
        val outcome = run(novels.map { it.id }) { saved, done ->
            savedCount += saved
            state.value = State.Running(task, done, novels.size)
        }
        return if (savedCount == 0 && outcome.failure != null) {
            State.Failed(describe(outcome.failure))
        } else {
            State.Saved(task, savedCount, outcome.unanswered.size, outcome.failure?.let(::describe))
        }
    }

    private fun describe(failure: LlmResult.Failure): String = when (failure.code) {
        AiErrorCode.TIMEOUT -> context.stringResource(TDMR.strings.ai_sort_timeout)
        else -> failure.message
    }

    private fun start(
        task: Task,
        novels: List<Novel>,
        run: suspend (AiExecutionConfig) -> State,
    ) {
        if (job?.isActive == true) return
        state.value = State.Running(task, 0, novels.size)
        partialPlan = null
        job = scope.launch {
            state.value = try {
                run(sorter.resolveConfig())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "AI library sorting failed" }
                State.Failed(e.message ?: context.stringResource(TDMR.strings.ai_sort_no_answer))
            }
        }
    }

    /** Stops a run. What it found so far was paid for, so it is kept. */
    fun stop() {
        val running = job ?: return
        if (state.value !is State.Running) return
        scope.launch {
            running.cancelAndJoin()
            state.update { current ->
                if (current is State.Running) partialPlan?.let { State.Review(it, null) } ?: State.Idle else current
            }
        }
    }

    fun reset() {
        state.value = State.Idle
    }

    fun editPlan(edit: (CategoryPlan) -> CategoryPlan) {
        state.update { if (it is State.Review) it.copy(plan = edit(it.plan)) else it }
    }

    fun applyPlan() {
        val plan = (state.value as? State.Review)?.plan ?: return
        state.value = State.Applying(plan)
        // Not cancelled halfway through: the undo needs to know all that was changed.
        job = scope.launch {
            state.value = try {
                State.Applied(apply(plan))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to apply the suggested categories" }
                State.Review(plan, context.stringResource(TDMR.strings.ai_sort_apply_failed))
            }
        }
    }

    private suspend fun apply(plan: CategoryPlan): AppliedPlan {
        val existing = loadLibrary()
        val currentById = existing.novels.associate { it.id to it.categoryIds }
        val created = createCategories(plan.usedNewCategories, existing.categories)
        val idByName = existing.categories.associate { it.name to it.id } + created

        val before = mutableMapOf<Long, Set<Long>>()
        val after = mutableMapOf<Long, Set<Long>>()
        plan.changes.forEach { (novelId, names) ->
            // Removed from the library in the meantime.
            val current = currentById[novelId] ?: return@forEach
            val target = names.mapNotNullTo(HashSet(), idByName::get)
            val wanted = if (plan.replace) target else current + target
            if (wanted.isNotEmpty() && wanted != current) {
                before[novelId] = current
                after[novelId] = wanted
            }
        }
        move(from = before, to = after)
        return AppliedPlan(after.size, before, after, created.values.toList())
    }

    private suspend fun createCategories(names: List<String>, existing: List<Category>): Map<String, Long> {
        val missing = names.filterNot { name -> existing.any { it.name == name } }
        if (missing.isEmpty()) return emptyMap()
        val knownIds = getCategories.await().mapTo(HashSet()) { it.id }
        missing.forEach { name ->
            val result = createCategoryWithName.await(name, Category.CONTENT_TYPE_NOVEL)
            if (result is CreateCategoryWithName.Result.InternalError) throw result.error
        }
        return getCategories.await().filter { it.id !in knownIds && it.name in missing }.associate { it.name to it.id }
    }

    fun undo() {
        val change = (state.value as? State.Applied)?.change ?: return
        state.value = State.Idle
        job = scope.launch {
            try {
                move(from = change.after, to = change.before)
                // A category the user has filled since then stays.
                val used = categoryRepository.getAllMangaCategoryPairs().mapTo(HashSet()) { it.second }
                change.createdCategoryIds.filterNot(used::contains).forEach { deleteCategory.await(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to undo the suggested categories" }
                state.value = State.Failed(context.stringResource(TDMR.strings.ai_sort_apply_failed))
            }
        }
    }

    private suspend fun move(from: Map<Long, Set<Long>>, to: Map<Long, Set<Long>>) {
        to.entries
            .groupBy({ (id, target) -> (target - from.getValue(id)) to (from.getValue(id) - target) }, { it.key })
            .forEach { (change, novelIds) ->
                val (add, remove) = change
                val result = setMangaCategories.update(novelIds, add.toList(), remove.toList())
                check(result == SetMangaCategories.UpdateResult.Saved) { "Categories could not be saved" }
            }
    }

    private companion object {
        const val PAGE_SIZE = 500L
        const val EXAMPLES_PER_CATEGORY = 5
    }
}
