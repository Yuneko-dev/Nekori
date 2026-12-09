package eu.kanade.tachiyomi.ui.manga

import android.content.Context
import android.widget.Toast
import eu.kanade.domain.manga.model.WordDensity
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.data.download.ChapterContentReader
import eu.kanade.tachiyomi.data.download.ChapterContentReader.ChapterTextReader
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.util.system.toast
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.TriState
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class MangaWordCountScanTest {
    private val source = mockk<Source>()
    private val contentReader = mockk<ChapterContentReader>()
    private val reader = mockk<ChapterTextReader>()
    private val context = mockk<Context>()
    private val errorToasts = AtomicInteger()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic("eu.kanade.domain.manga.model.MangaKt")
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        every { context.toast(MR.strings.internal_error, any(), any()) } answers {
            errorToasts.incrementAndGet()
            mockk<Toast>()
        }
        every { any<Manga>().downloadedFilter } returns TriState.DISABLED
        every { source.id } returns 30L
        every { contentReader.openChapterTextReader(any(), any(), source) } returns reader
        every { reader.close() } just Runs
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        unmockkStatic("eu.kanade.domain.manga.model.MangaKt")
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @ValueSource(longs = [1L, 30L])
    fun `filtered local and downloaded scopes keep the processed denominator`(sourceId: Long) = runBlocking {
        every { source.id } returns sourceId
        val state = state(
            sourceId = sourceId,
            flags = Manga.CHAPTER_SHOW_UNREAD or Manga.CHAPTER_SHOW_BOOKMARKED,
            chapters = listOf(
                item(1, read = true),
                item(2),
                item(3, downloaded = false),
                item(4, bookmark = false),
            ),
        ).copy(selectedSection = "another page")
        val expectedChapters = if (sourceId == 1L) {
            state.chapters.filter { it.id == 2L || it.id == 3L }.map { it.chapter }
        } else {
            state.chapters.filter { it.id == 2L }.map { it.chapter }
        }
        val readIds = mutableListOf<Long>()
        val progress = mutableListOf<Int>()
        coEvery { reader.read(any()) } coAnswers {
            val chapter = firstArg<Chapter>()
            readIds += chapter.id
            if (chapter.id == 2L) "<p>Hello 世界</p><script>ignored words</script>" else null
        }

        val result = MangaViewModel.WordCountScan.count(state, source, contentReader) { progress += it }

        assertEquals(expectedChapters.map { it.id }, readIds)
        assertEquals((1..expectedChapters.size).toList(), progress)
        assertEquals(3L, result.totalWords)
        assertEquals(1, result.countedChapters)
        assertEquals(2, result.totalChapters)
        assertEquals(if (sourceId == 1L) 1 else 0, result.unreadableChapters)
        assertEquals(if (sourceId == 1L) 0 else 1, result.notDownloadedChapters)
        verify(exactly = 1) { contentReader.openChapterTextReader(state.manga, expectedChapters, source) }
        verify(exactly = 1) { reader.close() }
        verify(exactly = 0) { contentReader.findChapterFiles(any(), any(), any()) }
        coVerify(exactly = 0) { source.fetchPageText(any()) }
    }

    @Test
    fun `sequential counting keeps null and failed reads unreadable but counts blank text`() = runBlocking {
        val state = state(chapters = (1L..4L).map { item(it) })
        val readIds = mutableListOf<Long>()
        val progress = mutableListOf<Int>()
        var reading = false
        var closed = false
        val firstReading = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        coEvery { reader.read(any()) } coAnswers {
            assertFalse(reading, "Word count started another read before the previous one returned")
            reading = true
            try {
                val chapter = firstArg<Chapter>()
                readIds += chapter.id
                if (chapter.id == 1L) {
                    firstReading.complete(Unit)
                    releaseFirst.await()
                }
                when (chapter.id) {
                    1L -> "one two"
                    2L -> null
                    3L -> throw IOException("Unreadable chapter")
                    else -> "   "
                }
            } finally {
                reading = false
            }
        }
        every { reader.close() } answers {
            assertFalse(reading)
            closed = true
        }

        val scan = async {
            MangaViewModel.WordCountScan.count(state, source, contentReader) { checked ->
                assertFalse(closed, "Reader closed before the sequential scan completed")
                assertEquals(checked, readIds.size)
                progress += checked
            }
        }
        try {
            withTimeout(5_000) { firstReading.await() }
            yield()
            assertEquals(listOf(1L), readIds)
            assertTrue(progress.isEmpty())
            assertFalse(closed)
            releaseFirst.complete(Unit)
            val result = withTimeout(5_000) { scan.await() }

            assertEquals(listOf(1L, 2L, 3L, 4L), readIds)
            assertEquals(listOf(1, 2, 3, 4), progress)
            assertEquals(
                WordDensity(totalWords = 2L, countedChapters = 2, totalChapters = 4, unreadableChapters = 2),
                result,
            )
            assertTrue(closed)
            verify(exactly = 1) { reader.close() }
        } finally {
            releaseFirst.complete(Unit)
            withTimeout(5_000) { scan.cancelAndJoin() }
        }
    }

    @Test
    fun `cancellation waits for read cleanup closes once and reopening uses a fresh reader`() = runBlocking {
        val state = state(chapters = listOf(item(1), item(2)))
        val replacement = mockk<ChapterTextReader>()
        every { replacement.close() } just Runs
        coEvery { replacement.read(any()) } returns "one two"
        every { contentReader.openChapterTextReader(any(), any(), source) } returnsMany listOf(reader, replacement)
        val reading = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val readFinished = CompletableDeferred<Unit>()
        val progress = mutableListOf<Int>()
        coEvery { reader.read(any()) } coAnswers {
            reading.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleaning.complete(Unit)
                    releaseCleanup.await()
                    readFinished.complete(Unit)
                }
            }
        }
        every { reader.close() } answers {
            assertTrue(readFinished.isCompleted, "Reader closed before active read cleanup")
        }
        val scan = async { MangaViewModel.WordCountScan.count(state, source, contentReader) { progress += it } }
        try {
            withTimeout(5_000) { reading.await() }
            scan.cancel()
            withTimeout(5_000) { cleaning.await() }
            verify(exactly = 0) { reader.close() }
            assertTrue(progress.isEmpty())
            releaseCleanup.complete(Unit)
            withTimeout(5_000) { scan.join() }

            assertTrue(scan.isCancelled)
            assertThrows<CancellationException> { scan.await() }
            coVerify(exactly = 1) { reader.read(any()) }
            verify(exactly = 1) { reader.close() }

            val result = MangaViewModel.WordCountScan.count(state, source, contentReader) { progress += it }

            assertEquals(WordDensity(totalWords = 4L, countedChapters = 2, totalChapters = 2), result)
            assertEquals(listOf(1, 2), progress)
            verify(exactly = 2) { contentReader.openChapterTextReader(state.manga, any(), source) }
            verify(exactly = 1) { replacement.close() }
            coVerify(exactly = 2) { replacement.read(any()) }
        } finally {
            releaseCleanup.complete(Unit)
            withTimeout(5_000) { scan.cancelAndJoin() }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["setup", "close"])
    fun `caller job contains setup and close failure dismisses word count and shows an error`(phase: String) =
        runBlocking {
            every { source.id } returns 1L
            val first = item(1)
            val second = item(2)
            val snapshot = state(
                sourceId = 1L,
                chapters = listOf(
                    first.copy(chapter = first.chapter.copy(url = "Book.epub#one")),
                    second.copy(chapter = second.chapter.copy(url = "Book.epub#two")),
                ),
            )
            var visibleState = snapshot.copy(dialog = MangaViewModel.Dialog.WordCount(0, 2))
            val publications = mutableListOf<MangaViewModel.Dialog.WordCount?>()
            coEvery { reader.read(any()) } returns "one two"
            val failure = IOException("$phase failed")
            if (phase == "setup") {
                every { contentReader.openChapterTextReader(any(), any(), source) } throws failure
            } else {
                every { reader.close() } throws failure
            }

            val job = async {
                MangaViewModel.WordCountScan.run(snapshot, context, { source }, { contentReader }) { change ->
                    val dialog = visibleState.dialog as? MangaViewModel.Dialog.WordCount
                    if (dialog != null) {
                        val updated = change(dialog)
                        publications += updated
                        visibleState = visibleState.copy(dialog = updated)
                    }
                }
            }
            withTimeout(5_000) { job.await() }

            assertFalse(job.isCancelled, "Ordinary session failure escaped the production caller boundary")
            assertNull(visibleState.dialog, "Failed word count remained visibly counting")
            assertEquals(1, errorToasts.get())
            assertTrue(publications.all { it?.result == null }, "Failed cleanup published a successful result")
            assertEquals(
                if (phase == "close") listOf(1, 2) else emptyList<Int>(),
                publications.mapNotNull { it?.checkedChapters },
            )
            coVerify(exactly = if (phase == "close") 2 else 0) { reader.read(any()) }
            verify(exactly = if (phase == "close") 1 else 0) { reader.close() }
            verify(exactly = 1) { context.toast(MR.strings.internal_error, any(), any()) }
        }

    @Test
    fun `caller job preserves cancellation with suppressed close failure and no false error toast`() = runBlocking {
        val snapshot = state(chapters = listOf(item(1), item(2)))
        var dialog: MangaViewModel.Dialog.WordCount? = MangaViewModel.Dialog.WordCount(0, 2)
        val cancellation = CancellationException("Read cancelled")
        val cleanupFailure = IOException("Close failed")
        coEvery { reader.read(any()) } throws cancellation
        every { reader.close() } throws cleanupFailure

        val job = async {
            MangaViewModel.WordCountScan.run(snapshot, context, { source }, { contentReader }) { change ->
                dialog = dialog?.let(change)
            }
        }
        val completed = CompletableDeferred<Throwable?>()
        job.invokeOnCompletion { completed.complete(it) }
        val cause = withTimeout(5_000) { completed.await() }

        assertTrue(job.isCancelled)
        assertTrue(cause is CancellationException)
        assertEquals(cancellation.message, cause?.message)
        assertTrue(cause!!.suppressed.contains(cleanupFailure))
        assertEquals(MangaViewModel.Dialog.WordCount(0, 2), dialog)
        assertEquals(0, errorToasts.get())
        verify(exactly = 1) { reader.close() }
        coVerify(exactly = 1) { reader.read(any()) }
    }

    @Test
    fun `caller job publishes a result only after successful reader cleanup`() = runBlocking {
        val snapshot = state(chapters = listOf(item(1), item(2)))
        var dialog: MangaViewModel.Dialog.WordCount? = MangaViewModel.Dialog.WordCount(0, 2)
        var closed = false
        coEvery { reader.read(any()) } returns "one two"
        every { reader.close() } answers { closed = true }
        val job = async {
            MangaViewModel.WordCountScan.run(snapshot, context, { source }, { contentReader }) { change ->
                dialog = dialog?.let(change)
                if (dialog?.result != null) assertTrue(closed)
            }
        }
        withTimeout(5_000) { job.await() }

        assertEquals(MangaViewModel.Dialog.WordCount(2, 2, WordDensity(4L, 2, 2)), dialog)
        assertEquals(0, errorToasts.get())
        verify(exactly = 1) { reader.close() }
    }

    private fun state(
        sourceId: Long = 30L,
        flags: Long = 0L,
        chapters: List<ChapterList.Item>,
    ) = MangaViewModel.State.Success(
        manga = Manga.create().copy(id = 10L, source = sourceId, chapterFlags = flags, isNovel = true),
        source = source,
        isFromSource = false,
        chapters = chapters,
        availableScanlators = emptySet(),
        excludedScanlators = emptySet(),
        isNovel = true,
    )

    private fun item(
        id: Long,
        downloaded: Boolean = true,
        read: Boolean = false,
        bookmark: Boolean = true,
    ) = ChapterList.Item(
        chapter = Chapter.create().copy(
            id = id,
            mangaId = 10L,
            name = "Chapter $id",
            url = "/chapter/$id#raw",
            read = read,
            bookmark = bookmark,
            sourceOrder = id,
        ),
        downloadState = if (downloaded) Download.State.DOWNLOADED else Download.State.NOT_DOWNLOADED,
        downloadProgress = 0,
    )
}
