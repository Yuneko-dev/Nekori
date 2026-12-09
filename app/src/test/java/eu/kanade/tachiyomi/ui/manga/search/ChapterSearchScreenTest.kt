package eu.kanade.tachiyomi.ui.manga.search

import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.data.download.ChapterContentReader
import eu.kanade.tachiyomi.data.download.ChapterContentReader.ChapterTextReader
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.Source
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

class ChapterSearchScreenTest {
    private val getManga = mockk<GetManga>()
    private val getChapters = mockk<GetChaptersByMangaId>()
    private val sources = mockk<SourceManager>()
    private val source = mockk<Source>()
    private val downloads = mockk<DownloadManager>()
    private val contentReader = mockk<ChapterContentReader>()
    private val reader = mockk<ChapterTextReader>()
    private val mainDispatcher = UnconfinedTestDispatcher()
    private var model: ChapterSearchScreen.Model? = null

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        every { source.id } returns 1L
        every { sources.get(1L) } returns source
        every { contentReader.openChapterTextReader(any(), any(), source) } returns reader
        every { reader.close() } just Runs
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

    private fun createModel(chapterIds: List<Long> = listOf(20L)) = ChapterSearchScreen.Model(
        mangaId = 10L,
        chapterIds = chapterIds,
        getManga = getManga,
        getChaptersByMangaId = getChapters,
        sourceManager = sources,
        downloadManager = downloads,
        contentReader = contentReader,
    ).also { model = it }

    @Test
    fun `clearing the toolbar cancels the active read and resets results`() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        every { reader.close() } answers {
            closed.complete(Unit)
            Unit
        }
        coEvery { reader.read(any()) } coAnswers {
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
        withTimeout(5_000) { closed.await() }
        assertFalse(model.state.value.isSearching)
        assertNull(model.state.value.submittedQuery)
        assertTrue(model.state.value.results.isEmpty())
        verify(exactly = 1) { reader.close() }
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
        coVerify(exactly = 0) { reader.read(any()) }
        verify(exactly = 0) { contentReader.openChapterTextReader(any(), any(), any()) }
    }

    @Test
    fun `initialization replays the submitted query rather than later field edits`() = runBlocking {
        val manga = CompletableDeferred<Manga>()
        coEvery { getManga.await(10L) } coAnswers { manga.await() }
        coEvery { reader.read(any()) } returns "submitted needle"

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
        coVerify(exactly = 1) { reader.read(any()) }
        verify(exactly = 1) { reader.close() }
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
        coEvery { reader.read(any()) } returns "second second"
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
        coVerify(exactly = 1) { reader.read(any()) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["case", "regex", "word"])
    fun `option click searches toolbar edits after an earlier search completed`(option: String) = runBlocking {
        coEvery { reader.read(any()) } returns "second second"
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
        coVerify(exactly = 2) { reader.read(any()) }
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
        coVerify(exactly = 0) { reader.read(any()) }
        verify(exactly = 0) { contentReader.openChapterTextReader(any(), any(), any()) }
    }

    @Test
    fun `option click submits corrected text after an invalid first regex`() = runBlocking {
        coEvery { reader.read(any()) } returns "second"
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
        coVerify(exactly = 1) { reader.read(any()) }
    }

    @Test
    fun `range replays the submitted query but a later option click submits current text`() = runBlocking {
        coEvery { reader.read(any()) } returns "first second second"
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
        coVerify(exactly = 2) { reader.read(any()) }

        // The option action also cancels a queued range replay, so it cannot restore "first" later.
        model.updateRange("", "")
        model.updateOptions(model.state.value.options.copy(caseSensitive = true))
        mainDispatcher.scheduler.advanceTimeBy(600)
        mainDispatcher.scheduler.runCurrent()
        withTimeout(5_000) {
            model.state.first { it.submittedQuery == "second" && !it.isSearching && it.searchedCount == 1 }
        }
        assertEquals(2, model.state.value.totalMatches)
        coVerify(exactly = 3) { reader.read(any()) }
    }

    @Test
    fun `range bounds accept comma decimals, filter chapters in order, and reject invalid bounds`() = runBlocking {
        coEvery { getChapters.await(10L, applyScanlatorFilter = true) } returns listOf(
            Chapter.create().copy(id = 21L, mangaId = 10L, chapterNumber = 1.0, sourceOrder = 3, url = "/c1"),
            Chapter.create().copy(id = 22L, mangaId = 10L, chapterNumber = 2.5, sourceOrder = 2, url = "/c2"),
            Chapter.create().copy(id = 23L, mangaId = 10L, chapterNumber = 4.0, sourceOrder = 1, url = "/c3"),
        )
        coEvery { reader.read(any()) } answers {
            "match in ${firstArg<Chapter>().url}"
        }
        val rangedModel = createModel(listOf(21L, 22L, 23L))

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
        coVerify(exactly = 1) { reader.read(match { it.id == 22L }) }
        coVerify(exactly = 0) { reader.read(match { it.id != 22L }) }
        verify(exactly = 1) { reader.close() }

        rangedModel.updateRange("abc", "3")
        rangedModel.search()
        assertFalse(rangedModel.state.value.isSearching)
        assertTrue(rangedModel.state.value.results.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `scan reader receives only caller IDs that are eligible and in range`(local: Boolean) = runBlocking {
        val sourceId = if (local) 1L else 30L
        val manga = Manga.create().copy(id = 10L, source = sourceId, title = "Novel")
        val chapters = listOf(
            chapter(21, number = 1.0),
            chapter(22, number = 2.0),
            chapter(23, number = 4.0),
            chapter(24, number = 2.0),
        )
        every { source.id } returns sourceId
        every { sources.get(sourceId) } returns source
        coEvery { getManga.await(10L) } returns manga
        coEvery { getChapters.await(10L, applyScanlatorFilter = true) } returns chapters
        if (!local) {
            coEvery { downloads.awaitDownloadCacheReady() } returns true
            every { downloads.isChapterDownloaded(any(), any(), any(), any(), sourceId) } answers {
                thirdArg<String>() != "/chapter/22#raw"
            }
        }
        val readIds = Collections.synchronizedList(mutableListOf<Long>())
        coEvery { reader.read(any()) } coAnswers {
            readIds += firstArg<Chapter>().id
            "<p>needle</p>"
        }
        val model = createModel(listOf(21L, 22L, 23L))
        withTimeout(5_000) { model.state.first { it.chapters != null } }

        model.updateRange("1", "3")
        model.updateQuery("needle")
        model.search()
        withTimeout(5_000) { model.state.first { !it.isSearching && it.searchedCount > 0 } }

        val expectedIds = if (local) listOf(21L, 22L) else listOf(21L)
        assertEquals(expectedIds.sorted(), readIds.sorted())
        assertEquals(expectedIds, model.state.value.results.map { it.chapter.id })
        assertEquals(expectedIds.size, model.state.value.searchTotal)
        verify(exactly = 1) {
            contentReader.openChapterTextReader(manga, match { it.map(Chapter::id) == expectedIds }, source)
        }
        verify(exactly = 1) { reader.close() }
        verify(exactly = 0) { contentReader.findChapterFiles(any(), any(), any()) }
        coVerify(exactly = 0) { source.fetchPageText(any()) }
    }

    @Test
    fun `null and failed reads remain unreadable and close the scan reader`() = runBlocking {
        val chapters = listOf(chapter(21), chapter(22), chapter(23))
        coEvery { getChapters.await(10L, applyScanlatorFilter = true) } returns chapters
        coEvery { reader.read(any()) } coAnswers {
            when (firstArg<Chapter>().id) {
                21L -> "needle"
                22L -> null
                else -> throw IOException("Unreadable chapter")
            }
        }
        val model = createModel(chapters.map { it.id })
        withTimeout(5_000) { model.state.first { it.chapters != null } }

        model.updateQuery("needle")
        model.search()
        withTimeout(5_000) { model.state.first { !it.isSearching && it.searchedCount == 3 } }

        assertEquals(2, model.state.value.failedCount)
        assertEquals(1, model.state.value.totalMatches)
        assertEquals(listOf(21L), model.state.value.results.map { it.chapter.id })
        verify(exactly = 1) { reader.close() }
    }

    @Test
    fun `cancellation closes only after all workers unwind and the next scan opens a fresh reader`() = runBlocking {
        val chapters = listOf(chapter(21), chapter(22))
        coEvery { getChapters.await(10L, applyScanlatorFilter = true) } returns chapters
        val replacement = mockk<ChapterTextReader>()
        every { replacement.close() } just Runs
        coEvery { replacement.read(any()) } returns "fresh fresh"
        every { contentReader.openChapterTextReader(any(), any(), source) } returnsMany listOf(reader, replacement)

        val active = AtomicInteger()
        val cleaning = AtomicInteger()
        val bothReading = CompletableDeferred<Unit>()
        val bothCleaning = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        coEvery { reader.read(any()) } coAnswers {
            if (active.incrementAndGet() == 2) bothReading.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    if (cleaning.incrementAndGet() == 2) bothCleaning.complete(Unit)
                    releaseCleanup.await()
                    active.decrementAndGet()
                }
            }
        }
        every { reader.close() } answers {
            assertEquals(0, active.get(), "Reader closed before child read cleanup")
            closed.complete(Unit)
            Unit
        }
        val model = createModel(chapters.map { it.id })
        withTimeout(5_000) { model.state.first { it.chapters != null } }
        try {
            model.updateQuery("old")
            model.search()
            withTimeout(5_000) { bothReading.await() }

            model.updateQuery("")
            withTimeout(5_000) { bothCleaning.await() }
            verify(exactly = 0) { reader.close() }
            releaseCleanup.complete(Unit)
            withTimeout(5_000) { closed.await() }

            model.updateQuery("fresh")
            model.search()
            withTimeout(5_000) {
                model.state.first { !it.isSearching && it.submittedQuery == "fresh" && it.searchedCount == 2 }
            }

            assertEquals(4, model.state.value.totalMatches)
            assertEquals(0, model.state.value.failedCount)
            verify(exactly = 2) { contentReader.openChapterTextReader(any(), chapters, source) }
            verify(exactly = 1) { reader.close() }
            verify(exactly = 1) { replacement.close() }
            coVerify(exactly = 2) { replacement.read(any()) }
        } finally {
            releaseCleanup.complete(Unit)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["setup", "close"])
    fun `session setup and close failures end the search job and report existing error feedback`(phase: String) =
        runBlocking {
            val chapters = listOf(
                chapter(21).copy(url = "Book.epub#one"),
                chapter(22).copy(url = "Book.epub#two"),
            )
            coEvery { getChapters.await(10L, applyScanlatorFilter = true) } returns chapters
            coEvery { reader.read(any()) } returns "needle"
            val failure = IOException("$phase failed")
            if (phase == "setup") {
                every { contentReader.openChapterTextReader(any(), any(), source) } throws failure
            } else {
                every { reader.close() } throws failure
            }
            val model = createModel(chapters.map { it.id })
            withTimeout(5_000) { model.state.first { it.chapters != null } }
            val feedback = async(start = CoroutineStart.UNDISPATCHED) { model.events.first() }
            try {
                model.updateQuery("needle")
                model.search()
                val job = searchJob(model)
                withTimeout(5_000) { job.join() }

                assertFalse(job.isCancelled, "Ordinary session failure escaped the search job")
                assertFalse(model.state.value.isSearching)
                assertFalse(model.state.value.pendingSearch)
                assertEquals(MR.strings.internal_error, withTimeout(5_000) { feedback.await() })
                assertEquals(if (phase == "close") 2 else 0, model.state.value.searchedCount)
                assertEquals(if (phase == "close") 2 else 0, model.state.value.totalMatches)
                assertEquals(0, model.state.value.failedCount, "Session failure is not a failed chapter count")
                coVerify(exactly = if (phase == "close") 2 else 0) { reader.read(any()) }
                verify(exactly = if (phase == "close") 1 else 0) { reader.close() }
            } finally {
                feedback.cancelAndJoin()
            }
        }

    @Test
    fun `search job preserves cancellation with suppressed cleanup failure and emits no error`() = runBlocking {
        val cancellation = CancellationException("Read cancelled")
        val cleanupFailure = IOException("Close failed")
        coEvery { reader.read(any()) } throws cancellation
        every { reader.close() } throws cleanupFailure
        val model = createModel()
        withTimeout(5_000) { model.state.first { it.chapters != null } }

        model.updateQuery("needle")
        model.search()
        val job = searchJob(model)
        val completed = CompletableDeferred<Throwable?>()
        job.invokeOnCompletion { completed.complete(it) }
        val cause = withTimeout(5_000) { completed.await() }

        assertTrue(job.isCancelled)
        assertTrue(cause is CancellationException)
        assertEquals(cancellation.message, cause?.message)
        assertTrue(cause!!.suppressed.contains(cleanupFailure))
        assertNull(withTimeoutOrNull(100) { model.events.first() })
        verify(exactly = 1) { reader.close() }
    }

    @Test
    fun `a queued error from a previous search generation is not shown for a new query`() = runBlocking {
        every { contentReader.openChapterTextReader(any(), any(), source) } throws IOException("Setup failed")
        val model = createModel()
        withTimeout(5_000) { model.state.first { it.chapters != null } }
        model.updateQuery("old")
        model.search()
        withTimeout(5_000) { searchJob(model).join() }

        every { contentReader.openChapterTextReader(any(), any(), source) } returns reader
        coEvery { reader.read(any()) } returns "fresh"
        model.updateQuery("fresh")
        model.search()
        withTimeout(5_000) { searchJob(model).join() }

        assertEquals("fresh", model.state.value.submittedQuery)
        assertFalse(model.state.value.isSearching)
        assertEquals(1, model.state.value.totalMatches)
        assertNull(withTimeoutOrNull(100) { model.events.first() })
    }

    private fun searchJob(model: ChapterSearchScreen.Model): Job = ChapterSearchScreen.Model::class.java
        .getDeclaredField("searchJob")
        .apply { isAccessible = true }
        .get(model) as Job

    private fun chapter(id: Long, number: Double = id.toDouble()) = Chapter.create().copy(
        id = id,
        mangaId = 10L,
        chapterNumber = number,
        sourceOrder = 100 - id,
        name = "Chapter $id",
        url = "/chapter/$id#raw",
    )
}
