package eu.kanade.tachiyomi.ui.manga.search

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import com.google.re2j.PatternSyntaxException
import eu.kanade.presentation.manga.ChapterSearchScreenContent
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.download.ChapterContentReader
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.awaitSource
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import mihon.core.viewmodel.StateViewModel
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.isLocal
import tachiyomi.source.local.isLocalNovel
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * Searches the text of every downloaded chapter (or every chapter of an imported entry) of one entry.
 */
class ChapterSearchScreen(
    private val mangaId: Long,
    private val chapterIds: List<Long>,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current

        val viewModel = viewModel<Model>(
            factory = Model.Factory,
            extras = CreationExtras {
                set(Model.MANGA_ID_KEY, mangaId)
                set(Model.CHAPTER_IDS_KEY, chapterIds)
            },
        )
        val state by viewModel.state.collectAsStateWithLifecycle()

        ChapterSearchScreenContent(
            state = state,
            navigateUp = navigator::pop,
            onQueryChange = viewModel::updateQuery,
            onSearch = { viewModel.search() },
            onOptionsChange = viewModel::updateOptions,
            onRangeChange = viewModel::updateRange,
            onResultClick = { chapter, snippet ->
                context.startActivity(
                    ReaderActivity.newIntent(context, chapter.mangaId, chapter.id, snippet?.position ?: 0f),
                )
            },
        )

        LaunchedEffect(viewModel) {
            viewModel.events.collectLatest { context.toast(it) }
        }
    }

    class Model(
        private val mangaId: Long,
        chapterIds: List<Long>,
        private val getManga: GetManga = Injekt.get(),
        private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get(),
        private val sourceManager: SourceManager = Injekt.get(),
        private val downloadManager: DownloadManager = Injekt.get(),
        private val contentReader: ChapterContentReader = ChapterContentReader(
            Injekt.get<Application>(),
            Injekt.get<DownloadProvider>(),
        ),
    ) : StateViewModel<State>(State()) {

        private val searchGeneration = AtomicLong()
        private val _events = Channel<Long>(Channel.CONFLATED)

        // Do not deliver a queued failure after a newer query has replaced its search.
        val events = _events.receiveAsFlow().mapNotNull { generation ->
            MR.strings.internal_error.takeIf { searchGeneration.get() == generation }
        }

        private var searchJob: Job? = null
        private var rangeJob: Job? = null
        private var source: Source? = null
        private val chapterIds = chapterIds.toSet()

        init {
            viewModelScope.launchIO {
                val manga = getManga.await(mangaId) ?: run {
                    mutableState.update { it.copy(chapters = emptyList()) }
                    return@launchIO
                }
                val source = (sourceManager.awaitSource(manga.source) ?: sourceManager.getOrStub(manga.source))
                    .also { this@Model.source = it }
                val readsLocally = source.isLocal() || manga.isLocalNovel()
                if (!readsLocally) downloadManager.awaitDownloadCacheReady()
                val chapters = getChaptersByMangaId.await(mangaId, applyScanlatorFilter = true)
                    .filter { it.id in this@Model.chapterIds }
                    .sortedWith(getChapterSort(manga, sortDescending = false))
                    .filter { chapter ->
                        readsLocally || downloadManager.isChapterDownloaded(
                            chapter.name,
                            chapter.scanlator,
                            chapter.url,
                            manga.title,
                            manga.source,
                        )
                    }
                mutableState.update { it.copy(manga = manga, chapters = chapters, searchTotal = chapters.size) }
                withUIContext {
                    val submitted = state.value.submittedQuery
                    if (state.value.pendingSearch && submitted != null) searchQuery(submitted)
                }
            }
        }

        fun updateQuery(query: String) {
            mutableState.update { it.copy(query = query, regexError = null) }
            if (query.isBlank()) search()
        }

        fun updateOptions(options: ChapterSearchOptions) {
            mutableState.update { it.copy(options = options, regexError = null) }
            // An option click deliberately submits the displayed text; only init/range replay a snapshot.
            if (state.value.submittedQuery != null) search()
        }

        fun updateRange(from: String, to: String) {
            mutableState.update { it.copy(rangeFrom = from, rangeTo = to) }
            rangeJob?.cancel()
            val submitted = state.value.submittedQuery ?: return
            rangeJob = viewModelScope.launch {
                delay(RANGE_SEARCH_DELAY)
                searchQuery(submitted)
            }
        }

        fun search() = searchQuery(state.value.query)

        private fun searchQuery(query: String) {
            rangeJob?.cancel()
            searchJob?.cancel()
            val generation = searchGeneration.incrementAndGet()
            val current = state.value
            if (query.isBlank()) {
                mutableState.update {
                    it.copy(
                        isSearching = false,
                        pendingSearch = false,
                        submittedQuery = null,
                        searchTotal = it.chapters?.size ?: 0,
                        searchedCount = 0,
                        failedCount = 0,
                        totalMatches = 0,
                        results = persistentListOf(),
                    )
                }
                return
            }

            // Record the query being submitted before validation or any asynchronous initialization.
            mutableState.update { it.copy(submittedQuery = query) }

            val regex = try {
                ChapterTextSearch.buildRegex(query, current.options)
            } catch (e: PatternSyntaxException) {
                mutableState.update { it.copy(regexError = e.description, isSearching = false, pendingSearch = false) }
                return
            }
            mutableState.update { it.copy(regexError = null) }

            val manga = current.manga
            val allChapters = current.chapters
            val source = source
            if (manga == null || allChapters == null || source == null) {
                // Entry still loading; run once it is ready
                mutableState.update { it.copy(pendingSearch = true) }
                return
            }

            val from = parseRangeBound(current.rangeFrom)
            val to = parseRangeBound(current.rangeTo)
            if (from == null || to == null) {
                mutableState.update {
                    it.copy(
                        isSearching = false,
                        pendingSearch = false,
                        searchTotal = 0,
                        searchedCount = 0,
                        failedCount = 0,
                        totalMatches = 0,
                        results = persistentListOf(),
                    )
                }
                return
            }
            val chapters = if (from.isNaN() && to.isNaN()) {
                allChapters
            } else {
                allChapters.filter { chapter ->
                    (from.isNaN() || chapter.chapterNumber >= from) && (to.isNaN() || chapter.chapterNumber <= to)
                }
            }

            mutableState.update {
                it.copy(
                    pendingSearch = false,
                    isSearching = true,
                    searchTotal = chapters.size,
                    searchedCount = 0,
                    failedCount = 0,
                    totalMatches = 0,
                    results = persistentListOf(),
                )
            }

            val isLiteral = !current.options.isRegex && !current.options.wholeWord
            val ignoreCase = !current.options.caseSensitive
            searchJob = viewModelScope.launchIO {
                val context = currentCoroutineContext()
                val found = ConcurrentSkipListMap<Int, ChapterSearchResult>()
                val searched = AtomicInteger()
                val failed = AtomicInteger()
                val matchedTotal = AtomicInteger()
                val lastPublish = AtomicLong()

                fun publish(finished: Boolean) {
                    lastPublish.set(System.currentTimeMillis())
                    mutableState.update { state ->
                        if (searchGeneration.get() != generation) return@update state
                        state.copy(
                            searchedCount = searched.get(),
                            failedCount = failed.get(),
                            totalMatches = matchedTotal.get(),
                            results = found.values.toPersistentList(),
                            isSearching = !finished,
                        )
                    }
                }

                val permits = Semaphore(SEARCH_PARALLELISM)
                // Close only after every worker has returned, including cancellation cleanup.
                try {
                    contentReader.openChapterTextReader(manga, chapters, source).use { reader ->
                        coroutineScope {
                            chapters.mapIndexed { index, chapter ->
                                async {
                                    permits.withPermit {
                                        context.ensureActive()
                                        val matches = try {
                                            reader.read(chapter)?.let { content ->
                                                val text = ChapterTextSearch.toPlainText(content)
                                                if (isLiteral) {
                                                    ChapterTextSearch.findLiteralMatches(
                                                        text = text,
                                                        query = query,
                                                        ignoreCase = ignoreCase,
                                                        isActive = { context.isActive },
                                                    )
                                                } else {
                                                    ChapterTextSearch.findMatches(
                                                        text = text,
                                                        regex = regex,
                                                        isActive = { context.isActive },
                                                    )
                                                }
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            logcat(LogPriority.ERROR, e) {
                                                "Chapter search failed to read ${chapter.name}"
                                            }
                                            null
                                        }
                                        if (matches == null) {
                                            failed.incrementAndGet()
                                        } else if (matches.count > 0) {
                                            matchedTotal.addAndGet(matches.count)
                                            found[index] = ChapterSearchResult(chapter, matches.snippets)
                                        }
                                        val done = searched.incrementAndGet()
                                        val changed = matches == null || matches.count > 0
                                        val due = System.currentTimeMillis() - lastPublish.get() >= PUBLISH_INTERVAL_MS
                                        if ((changed && due) || done % PROGRESS_STEP == 0) publish(finished = false)
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Chapter search scan failed" }
                    withUIContext {
                        if (searchGeneration.get() == generation) {
                            publish(finished = true)
                            _events.send(generation)
                        }
                    }
                    return@launchIO
                }
                publish(finished = true)
            }
        }

        companion object {
            private val SEARCH_PARALLELISM = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            private const val PROGRESS_STEP = 16
            private const val PUBLISH_INTERVAL_MS = 150L
            private const val RANGE_SEARCH_DELAY = 600L

            /** NaN for a blank bound, null for one that isn't a number. */
            fun parseRangeBound(text: String): Double? {
                val trimmed = text.trim()
                if (trimmed.isEmpty()) return Double.NaN
                return trimmed.replace(',', '.').toDoubleOrNull()
            }

            val MANGA_ID_KEY = CreationExtras.Key<Long>()
            val CHAPTER_IDS_KEY = CreationExtras.Key<List<Long>>()

            val Factory = viewModelFactory {
                initializer {
                    Model(mangaId = get(MANGA_ID_KEY)!!, chapterIds = get(CHAPTER_IDS_KEY)!!)
                }
            }
        }
    }

    @Immutable
    data class State(
        val manga: Manga? = null,
        /** Chapters whose text can be searched, in reading order; null while loading. */
        val chapters: List<Chapter>? = null,
        val query: String = "",
        val rangeFrom: String = "",
        val rangeTo: String = "",
        val options: ChapterSearchOptions = ChapterSearchOptions(),
        val submittedQuery: String? = null,
        val pendingSearch: Boolean = false,
        val regexError: String? = null,
        val isSearching: Boolean = false,
        val searchTotal: Int = 0,
        val searchedCount: Int = 0,
        val failedCount: Int = 0,
        val totalMatches: Int = 0,
        val results: PersistentList<ChapterSearchResult> = persistentListOf(),
    )
}

@Immutable
data class ChapterSearchResult(
    val chapter: Chapter,
    val snippets: List<ChapterSearchSnippet>,
) {
    val matchCount: Int get() = snippets.size
}
