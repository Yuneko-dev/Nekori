package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import androidx.lifecycle.viewModelScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.ReactivePreferenceStore
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.isNovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.browse.migration.search.MigrateSearchViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalNovelSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {

    private val store = ReactivePreferenceStore()
    private val preferences = SourcePreferences(store)
    private val contentWarnings = mutableMapOf<Long, Int?>()
    private val searchCalls = ConcurrentHashMap<Long, AtomicInteger>()

    private lateinit var sourceManager: SourceManager
    private lateinit var networkToLocalManga: NetworkToLocalManga
    private lateinit var getManga: GetManga
    private lateinit var jsPluginManager: JsPluginManager
    private var model: SearchViewModel? = null

    private fun fakeCatalogueSource(
        id: Long,
        name: String,
        lang: String = "en",
        novel: Boolean = true,
    ): CatalogueSource = mockk(relaxed = true) {
        every { this@mockk.id } returns id
        every { this@mockk.name } returns name
        every { this@mockk.lang } returns lang
        every { isNovelSource() } returns novel
        every { getFilterList() } returns FilterList()
        coEvery { getSearchManga(any(), any(), any()) } answers {
            searchCalls.computeIfAbsent(id) { AtomicInteger(0) }.incrementAndGet()
            MangasPage(
                mangas = listOf(
                    SManga.create().apply {
                        url = "/novel-$id"
                        title = "Match from $name"
                    },
                ),
                hasNextPage = false,
            )
        }
    }

    private lateinit var localSource: CatalogueSource
    private lateinit var nonJsSource: CatalogueSource
    private lateinit var js0: CatalogueSource
    private lateinit var js1: CatalogueSource
    private lateinit var js2: CatalogueSource
    private lateinit var js3: CatalogueSource

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())

        preferences.enabledLanguages.set(setOf("en"))
        localSource = fakeCatalogueSource(LocalNovelSource.ID, "Local Novel", lang = "other")
        nonJsSource = fakeCatalogueSource(50L, "Non-JS Source")
        js0 = fakeCatalogueSource(100L, "JS Safe 0")
        js1 = fakeCatalogueSource(101L, "JS Mild 1")
        js2 = fakeCatalogueSource(102L, "JS Mixed 2")
        js3 = fakeCatalogueSource(103L, "JS NSFW 3")

        contentWarnings[100L] = 0
        contentWarnings[101L] = 1
        contentWarnings[102L] = 2
        contentWarnings[103L] = 3

        val allSources = listOf(localSource, nonJsSource, js0, js1, js2, js3)
        sourceManager = mockk {
            every { getAll() } returns allSources
            every { this@mockk.get(any()) } answers { allSources.find { it.id == firstArg<Long>() } }
        }
        val mangaRepository = mockk<MangaRepository> {
            coEvery { insertNetworkManga(any()) } coAnswers { firstArg<List<Manga>>() }
        }
        networkToLocalManga = NetworkToLocalManga(mangaRepository)
        getManga = mockk(relaxed = true)
        jsPluginManager = mockk {
            every { contentWarningForSource(any()) } answers { contentWarnings[firstArg<Long?>()] }
            every { installedPlugins } returns MutableStateFlow(emptyList())
        }
    }

    @AfterEach
    fun tearDown() {
        runBlocking {
            try {
                model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private suspend fun <T> awaitIo(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        withTimeout(5_000) { block() }
    }

    private class TestSearchViewModel(
        preferences: SourcePreferences,
        sourceManager: SourceManager,
        networkToLocalManga: NetworkToLocalManga,
        getManga: GetManga,
        jsPluginManager: JsPluginManager,
    ) : SearchViewModel(
        initialState = State(),
        preferences = preferences,
        sourceManager = sourceManager,
        networkToLocalManga = networkToLocalManga,
        getManga = getManga,
        jsPluginManager = jsPluginManager,
    )

    @Test
    fun `getEnabledSources filters contentWarning 2 and 3 when showNsfwSource is false`() {
        preferences.showNsfwSource.set(true)
        val viewModel = TestSearchViewModel(
            preferences,
            sourceManager,
            networkToLocalManga,
            getManga,
            jsPluginManager,
        ).also { model = it }

        assertEquals(
            setOf(LocalNovelSource.ID, 50L, 100L, 101L, 102L, 103L),
            viewModel.getEnabledSources().mapTo(mutableSetOf()) { it.id },
        )

        preferences.showNsfwSource.set(false)
        assertEquals(
            setOf(LocalNovelSource.ID, 50L, 100L, 101L),
            viewModel.getEnabledSources().mapTo(mutableSetOf()) { it.id },
        )

        preferences.showNsfwSource.set(true)
        assertEquals(
            setOf(LocalNovelSource.ID, 50L, 100L, 101L, 102L, 103L),
            viewModel.getEnabledSources().mapTo(mutableSetOf()) { it.id },
        )
    }

    private fun globalSearch(initial: String = "") = NovelGlobalSearchViewModel(
        initialQuery = initial,
        preferences = preferences,
        getIncognitoState = GetIncognitoState(BasePreferences(store), preferences, jsPluginManager),
        sourceManager = sourceManager,
        networkToLocalManga = networkToLocalManga,
        getManga = getManga,
        jsPluginManager = jsPluginManager,
    ).also { model = it }

    private fun installPrivateSource(): CatalogueSource {
        val plugin = JsPlugin("private", "Private", "https://example.com", "English", "1")
        val source = fakeCatalogueSource(plugin.sourceId(), "Private")
        every { sourceManager.getAll() } returns listOf(js0, source)
        every { jsPluginManager.installedPlugins } returns MutableStateFlow(
            listOf(InstalledJsPlugin(plugin, "", "1", "")),
        )
        preferences.incognitoExtensions.set(setOf(plugin.pkgName()))
        return source
    }

    @Test
    fun `clearing a pending global search cancels the source without clearing history`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        preferences.pinnedSources.set(setOf(js0.id.toString()))
        coEvery { js0.getSearchManga(any(), "slow", any()) } coAnswers {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val viewModel = globalSearch()
        viewModel.searchRecent("slow")
        awaitIo { started.await() }
        viewModel.updateSearchQuery("")
        awaitIo { cancelled.await() }
        assertEquals(0, viewModel.state.value.total)
        assertEquals(listOf("slow"), viewModel.recentSearches.value)
    }

    @Test
    fun `clearing global search reveals history and allows replaying the same query`() = runBlocking {
        preferences.pinnedSources.set(setOf(js0.id.toString()))
        val viewModel = globalSearch()
        repeat(2) {
            viewModel.searchRecent("hero")
            awaitIo { viewModel.state.first { it.items[js0] is SearchItemResult.Success } }
            viewModel.updateSearchQuery("")
            assertEquals(0, viewModel.state.value.total)
            assertEquals(listOf("hero"), viewModel.recentSearches.value)
        }
        assertEquals(2, searchCalls[js0.id]?.get())
        viewModel.clearRecentSearches()
        assertEquals(emptyList<String>(), viewModel.recentSearches.value)
    }

    @Test
    fun `prefilled searches run without saving and global incognito skips explicit queries`() {
        preferences.pinnedSources.set(setOf(js0.id.toString()))
        val viewModel = globalSearch("prefilled")
        assertEquals(setOf(js0), viewModel.state.value.items.keys)
        assertEquals(emptyList<String>(), preferences.novelRecentSearches.get())
        BasePreferences(store).incognitoMode.set(true)
        viewModel.searchRecent("private")
        assertEquals(emptyList<String>(), preferences.novelRecentSearches.get())
    }

    @Test
    fun `submitted queries stay private when any selected plugin is incognito`() = runBlocking {
        val privateSource = installPrivateSource()
        val selections = listOf(
            emptySet<Long>() to false,
            setOf(privateSource.id) to false,
            setOf(js0.id, privateSource.id) to false,
            setOf(js0.id) to true,
        )
        for ((selected, remember) in selections) {
            preferences.novelRecentSearches.delete()
            preferences.pinnedSources.set(selected.mapTo(mutableSetOf()) { it.toString() })
            val viewModel = globalSearch()
            try {
                viewModel.searchRecent("test query")
                assertEquals(
                    if (remember) listOf("test query") else emptyList<String>(),
                    preferences.novelRecentSearches.get(),
                    "Selected=$selected",
                )
                assertEquals(selected, viewModel.state.value.items.keys.mapTo(mutableSetOf()) { it.id })
            } finally {
                viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    @Test
    fun `history privacy follows the selected group and all source filters`() {
        val privateSource = installPrivateSource()
        preferences.groupPinnedSources.set(setOf("public|${js0.id}", "private|${privateSource.id}"))
        val viewModel = globalSearch()

        viewModel.setSourceFilter(SourceFilter.Group("public"))
        viewModel.searchRecent("public query")
        viewModel.setSourceFilter(SourceFilter.Group("private"))
        viewModel.searchRecent("private group query")
        viewModel.setSourceFilter(SourceFilter.All)
        viewModel.searchRecent("mixed query")

        assertEquals(listOf("public query"), preferences.novelRecentSearches.get())
    }

    @Test
    fun `toggling showNsfwSource prunes hidden results and resets lastQuery for NovelGlobalSearchViewModel`() =
        runBlocking {
            preferences.showNsfwSource.set(true)
            preferences.pinnedSources.set(setOf("1", "50", "100", "101", "102", "103"))

            val viewModel = globalSearch("hero")

            val initialItems = awaitIo {
                viewModel.state.first { state ->
                    state.items.size == 6 && state.items.values.all { it is SearchItemResult.Success }
                }
            }
            assertEquals(
                setOf(LocalNovelSource.ID, 50L, 100L, 101L, 102L, 103L),
                initialItems.items.keys.mapTo(mutableSetOf()) { it.id },
            )

            // Same query without toggling should be a no-op (lastQuery preserved).
            val beforeDuplicateCalls = searchCalls.mapValues { it.value.get() }
            viewModel.search()
            assertEquals(beforeDuplicateCalls, searchCalls.mapValues { it.value.get() })

            // Disabling showNsfwSource prunes 2 (MIXED) and 3 (NSFW) from state.items immediately.
            preferences.showNsfwSource.set(false)
            val prunedState = awaitIo {
                viewModel.state.first { it.items.size == 4 }
            }
            assertEquals(
                setOf(LocalNovelSource.ID, 50L, 100L, 101L),
                prunedState.items.keys.mapTo(mutableSetOf()) { it.id },
            )

            // Re-enabling showNsfwSource resets lastQuery so re-searching with the same query fetches NSFW sources again.
            preferences.showNsfwSource.set(true)
            viewModel.search()
            val restoredState = awaitIo {
                viewModel.state.first { state ->
                    state.items.size == 6 && state.items.values.all { it is SearchItemResult.Success }
                }
            }
            assertEquals(
                setOf(LocalNovelSource.ID, 50L, 100L, 101L, 102L, 103L),
                restoredState.items.keys.mapTo(mutableSetOf()) { it.id },
            )
        }

    @Test
    fun `MigrateSearchViewModel resolves NSFW sources when showNsfwSource is false`() =
        runBlocking {
            preferences.showNsfwSource.set(false)
            preferences.pinnedSources.set(setOf("1", "50", "100", "101", "102", "103"))
            preferences.migrationSources.set(listOf(100L, 102L, 103L))
            coEvery { getManga.await(1L) } returns Manga.create().copy(id = 1L, source = 100L, title = "hero")

            val migrateModel = MigrateSearchViewModel(
                mangaId = 1L,
                sourcePreferences = preferences,
                sourceManager = sourceManager,
                networkToLocalManga = networkToLocalManga,
                getManga = getManga,
                jsPluginManager = jsPluginManager,
            )
            try {
                val migrateState = awaitIo {
                    migrateModel.state.first { state ->
                        state.items.size == 3 && state.items.values.all { it is SearchItemResult.Success }
                    }
                }
                assertEquals(
                    setOf(100L, 102L, 103L),
                    migrateState.items.keys.mapTo(mutableSetOf()) { it.id },
                )

                // Toggling showNsfwSource while MigrateSearchViewModel is active must not prune configured targets.
                migrateModel.updateSearchQuery("")
                preferences.showNsfwSource.set(true)
                yield()
                preferences.showNsfwSource.set(false)
                yield()
                assertEquals(
                    setOf(100L, 102L, 103L),
                    migrateModel.state.value.items.keys.mapTo(mutableSetOf()) { it.id },
                )
            } finally {
                migrateModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }

            val globalModel = globalSearch("hero")
            val globalState = awaitIo {
                globalModel.state.first { state ->
                    state.items.size == 4 && state.items.values.all { it is SearchItemResult.Success }
                }
            }
            assertEquals(
                setOf(LocalNovelSource.ID, 50L, 100L, 101L),
                globalState.items.keys.mapTo(mutableSetOf()) { it.id },
            )
        }
}
