package eu.kanade.tachiyomi.ui.manga.search

import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.source.Source
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager

class ChapterSearchScreenTest {
    private val getManga = mockk<GetManga>()
    private val getChapters = mockk<GetChaptersByMangaId>()
    private val sources = mockk<SourceManager>()
    private val source = mockk<Source>()
    private val mainDispatcher = UnconfinedTestDispatcher()
    private var model: ChapterSearchScreen.Model? = null

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        every { source.id } returns 1L
        every { sources.get(1L) } returns source
        coEvery { getManga.await(10L) } returns Manga.create().copy(id = 10L, source = 1L)
        coEvery { getChapters.await(10L, applyScanlatorFilter = true) } returns listOf(
            Chapter.create().copy(id = 20L, mangaId = 10L),
        )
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

    private fun createModel() = ChapterSearchScreen.Model(
        mangaId = 10L,
        chapterIds = listOf(20L),
        getManga = getManga,
        getChaptersByMangaId = getChapters,
        sourceManager = sources,
        downloadManager = mockk(),
        contentReader = mockk(),
    ).also { model = it }

    @Test
    fun `clearing the toolbar cancels the active read and resets results`() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        coEvery { source.fetchPageText(any()) } coAnswers {
            reading.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val model = createModel()
        withTimeout(5_000) { model.state.first { it.chapters != null } }
        model.updateQuery("needle")
        model.search()
        withTimeout(5_000) { reading.await() }
        model.updateQuery("")
        withTimeout(5_000) { cancelled.await() }
        assertFalse(model.state.value.isSearching)
        assertNull(model.state.value.submittedQuery)
        assertTrue(model.state.value.results.isEmpty())
    }

    @Test
    fun `clearing a pending search does not start it after initialization`() = runBlocking {
        val manga = CompletableDeferred<Manga>()
        coEvery { getManga.await(10L) } coAnswers { manga.await() }
        val model = createModel()
        model.updateQuery("needle")
        model.search()
        assertTrue(model.state.value.pendingSearch)
        model.updateQuery("   ")
        manga.complete(Manga.create().copy(id = 10L, source = 1L))
        withTimeout(5_000) { model.state.first { it.chapters != null } }
        assertFalse(model.state.value.pendingSearch)
        assertFalse(model.state.value.isSearching)
        coVerify(exactly = 0) { source.fetchPageText(any()) }
    }

    @Test
    fun `initialization replays the submitted query rather than later field edits`() = runBlocking {
        val manga = CompletableDeferred<Manga>()
        coEvery { getManga.await(10L) } coAnswers { manga.await() }
        coEvery { source.fetchPageText(any()) } returns "submitted needle"

        val model = createModel()
        model.updateQuery("needle")
        model.search()
        assertTrue(model.state.value.pendingSearch)

        // The user edits the field but does not submit this newer text while initialization is pending.
        model.updateQuery("not submitted")
        manga.complete(Manga.create().copy(id = 10L, source = 1L))

        withTimeout(5_000) {
            model.state.first { !it.pendingSearch && !it.isSearching && it.submittedQuery == "needle" }
        }
        assertTrue(model.state.value.results.isNotEmpty())
        coVerify(exactly = 1) { source.fetchPageText(any()) }
    }

    private fun toggle(options: ChapterSearchOptions, option: String): ChapterSearchOptions = when (option) {
        "case" -> options.copy(caseSensitive = !options.caseSensitive)
        "regex" -> options.copy(isRegex = !options.isRegex)
        "word" -> options.copy(wholeWord = !options.wholeWord)
        else -> error("Unknown search option")
    }

    @ParameterizedTest
    @ValueSource(strings = ["case", "regex", "word"])
    fun `option click submits displayed text while initialization is pending`(option: String) = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val manga = CompletableDeferred<Manga>()
        coEvery { getManga.await(10L) } coAnswers {
            entered.complete(Unit)
            manga.await()
        }
        coEvery { source.fetchPageText(any()) } returns "second second"
        val model = createModel()
        withTimeout(5_000) { entered.await() }
        model.updateQuery("first")
        model.search()
        model.updateQuery("second")
        model.updateOptions(toggle(model.state.value.options, option))

        assertEquals("second", model.state.value.query)
        assertEquals("second", model.state.value.submittedQuery)
        assertTrue(model.state.value.pendingSearch)
        manga.complete(Manga.create().copy(id = 10L, source = 1L))
        withTimeout(5_000) {
            model.state.first { !it.pendingSearch && !it.isSearching && it.searchedCount == 1 }
        }
        assertEquals("second", model.state.value.submittedQuery)
        assertEquals(2, model.state.value.totalMatches)
        coVerify(exactly = 1) { source.fetchPageText(any()) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["case", "regex", "word"])
    fun `option click searches toolbar edits after an earlier search completed`(option: String) = runBlocking {
        coEvery { source.fetchPageText(any()) } returns "second second"
        val model = createModel()
        withTimeout(5_000) { model.state.first { it.chapters != null } }
        model.updateQuery("first")
        model.search()
        withTimeout(5_000) { model.state.first { !it.isSearching && it.searchedCount == 1 } }
        assertEquals(0, model.state.value.totalMatches)

        model.updateQuery("second")
        model.updateOptions(toggle(model.state.value.options, option))
        withTimeout(5_000) {
            model.state.first { it.submittedQuery == "second" && !it.isSearching && it.searchedCount == 1 }
        }
        assertEquals(2, model.state.value.totalMatches)
        coVerify(exactly = 2) { source.fetchPageText(any()) }
    }

    @Test
    fun `changing options before the first submission does not start a search`() = runBlocking {
        val model = createModel()
        withTimeout(5_000) { model.state.first { it.chapters != null } }
        model.updateQuery("second")
        model.updateOptions(model.state.value.options.copy(caseSensitive = true))

        assertNull(model.state.value.submittedQuery)
        assertFalse(model.state.value.pendingSearch)
        assertFalse(model.state.value.isSearching)
        coVerify(exactly = 0) { source.fetchPageText(any()) }
    }

    @Test
    fun `option click submits corrected text after an invalid first regex`() = runBlocking {
        coEvery { source.fetchPageText(any()) } returns "second"
        val model = createModel()
        withTimeout(5_000) { model.state.first { it.chapters != null } }
        model.updateOptions(model.state.value.options.copy(isRegex = true))
        model.updateQuery("[")
        model.search()
        assertEquals("[", model.state.value.submittedQuery)
        assertTrue(model.state.value.regexError != null)

        model.updateQuery("second")
        model.updateOptions(model.state.value.options.copy(caseSensitive = true))
        withTimeout(5_000) {
            model.state.first { it.submittedQuery == "second" && !it.isSearching && it.searchedCount == 1 }
        }
        assertNull(model.state.value.regexError)
        assertEquals(1, model.state.value.totalMatches)
        coVerify(exactly = 1) { source.fetchPageText(any()) }
    }

    @Test
    fun `range replays the submitted query but a later option click submits current text`() = runBlocking {
        coEvery { source.fetchPageText(any()) } returns "first second second"
        val model = createModel()
        withTimeout(5_000) { model.state.first { it.chapters != null } }
        model.updateQuery("first")
        model.search()
        withTimeout(5_000) { model.state.first { !it.isSearching && it.searchedCount == 1 } }

        model.updateQuery("second")
        model.updateRange("", "")
        mainDispatcher.scheduler.advanceTimeBy(600)
        mainDispatcher.scheduler.runCurrent()
        withTimeout(5_000) { model.state.first { !it.isSearching && it.searchedCount == 1 } }
        assertEquals("first", model.state.value.submittedQuery)
        assertEquals("second", model.state.value.query)
        assertEquals(1, model.state.value.totalMatches)
        coVerify(exactly = 2) { source.fetchPageText(any()) }

        // The option action also cancels a queued range replay, so it cannot restore "first" later.
        model.updateRange("", "")
        model.updateOptions(model.state.value.options.copy(caseSensitive = true))
        mainDispatcher.scheduler.advanceTimeBy(600)
        mainDispatcher.scheduler.runCurrent()
        withTimeout(5_000) {
            model.state.first { it.submittedQuery == "second" && !it.isSearching && it.searchedCount == 1 }
        }
        assertEquals(2, model.state.value.totalMatches)
        coVerify(exactly = 3) { source.fetchPageText(any()) }
    }

    @Test
    fun `range bounds accept comma decimals, filter chapters in order, and reject invalid bounds`() = runBlocking {
        coEvery { getChapters.await(10L, applyScanlatorFilter = true) } returns listOf(
            Chapter.create().copy(id = 21L, mangaId = 10L, chapterNumber = 1.0, sourceOrder = 3, url = "/c1"),
            Chapter.create().copy(id = 22L, mangaId = 10L, chapterNumber = 2.5, sourceOrder = 2, url = "/c2"),
            Chapter.create().copy(id = 23L, mangaId = 10L, chapterNumber = 4.0, sourceOrder = 1, url = "/c3"),
        )
        coEvery { source.fetchPageText(any()) } answers {
            "match in ${firstArg<eu.kanade.tachiyomi.source.model.Page>().url}"
        }
        val rangedModel = ChapterSearchScreen.Model(
            mangaId = 10L,
            chapterIds = listOf(21L, 22L, 23L),
            getManga = getManga,
            getChaptersByMangaId = getChapters,
            sourceManager = sources,
            downloadManager = mockk(),
            contentReader = mockk(),
        ).also { model = it }

        withTimeout(5_000) { rangedModel.state.first { it.chapters != null } }
        rangedModel.updateRange("1,5", "3")
        rangedModel.updateQuery("match")
        rangedModel.search()
        withTimeout(5_000) { rangedModel.state.first { !it.isSearching && it.submittedQuery == "match" } }
        org.junit.jupiter.api.Assertions.assertEquals(
            listOf(22L),
            rangedModel.state.value.results.map {
                it.chapter.id
            },
        )
        org.junit.jupiter.api.Assertions.assertEquals(1, rangedModel.state.value.searchTotal)

        rangedModel.updateRange("abc", "3")
        rangedModel.search()
        assertFalse(rangedModel.state.value.isSearching)
        assertTrue(rangedModel.state.value.results.isEmpty())
    }
}
