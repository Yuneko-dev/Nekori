package eu.kanade.tachiyomi.ui.browse.source.browse

import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.util.removeCovers
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.source.local.LocalNovelEntryRef
import tachiyomi.source.local.LocalNovelSource
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant

class LocalNovelDeletionTest {
    private val source = mockk<LocalNovelSource>()
    private val update = mockk<UpdateManga>()
    private val library = mockk<GetLibraryManga>()
    private val covers = mockk<CoverCache>()
    private val deletion = LocalNovelDeletion(source, update, library, covers)
    private val first = target(1)
    private val second = target(2)

    @BeforeEach
    fun setUp() {
        mockkStatic("eu.kanade.tachiyomi.util.MangaExtensionsKt")
        every { any<Manga>().removeCovers(covers) } just Runs
        every { source.deleteNovelEntry(any()) } returns true
        coEvery { update.await(any()) } returns true
        coEvery { library.removeFromLibrary(any<Long>()) } just Runs
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("eu.kanade.tachiyomi.util.MangaExtensionsKt")
    }

    @Test
    fun `each successful disk deletion is cleaned in DB and shared caches before the next item`() = runBlocking {
        assertEquals(LocalNovelDeleteResult(deleted = 2), deletion.delete(listOf(first, second)) { true })

        coVerifyOrder {
            source.deleteNovelEntry(first.entry)
            update.await(
                match {
                    it.id == first.manga.id && it.isSet(MangaUpdate::favoriteAt) && it.favoriteAt == null
                },
            )
            library.removeFromLibrary(first.manga.id)
            first.manga.removeCovers(covers)
            source.deleteNovelEntry(second.entry)
            update.await(
                match {
                    it.id == second.manga.id && it.isSet(MangaUpdate::favoriteAt) && it.favoriteAt == null
                },
            )
            library.removeFromLibrary(second.manga.id)
            second.manga.removeCovers(covers)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `disk false or exception skips unfavorite and all success caches`(throws: Boolean) = runBlocking {
        every { source.deleteNovelEntry(first.entry) } answers {
            if (throws) throw IOException("private path") else false
        }

        assertEquals(LocalNovelDeleteResult(failed = 1), deletion.delete(listOf(first)) { true })

        coVerify(exactly = 0) { update.await(any()) }
        coVerify(exactly = 0) { library.removeFromLibrary(any<Long>()) }
        verify(exactly = 0) { any<Manga>().removeCovers(covers) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `DB false or exception after disk success is partial and never patches success caches`(throws: Boolean) =
        runBlocking {
            coEvery { update.await(any()) } coAnswers {
                if (throws) throw IOException("private database value") else false
            }

            assertEquals(LocalNovelDeleteResult(cleanupFailed = 1), deletion.delete(listOf(first)) { true })

            verify(exactly = 1) { source.deleteNovelEntry(first.entry) }
            coVerify(exactly = 0) { library.removeFromLibrary(any<Long>()) }
            verify(exactly = 0) { any<Manga>().removeCovers(covers) }
        }

    @Test
    fun `cache exception after DB success remains partial and ordinary failures permit next item`() = runBlocking {
        coEvery { library.removeFromLibrary(first.manga.id) } throws IOException("cache")

        assertEquals(
            LocalNovelDeleteResult(deleted = 1, cleanupFailed = 1),
            deletion.delete(listOf(first, second)) {
                true
            },
        )

        verify(exactly = 0) { first.manga.removeCovers(covers) }
        verify(exactly = 1) { second.manga.removeCovers(covers) }
    }

    @Test
    fun `cover cleanup exception is not reported as a completed deletion`() = runBlocking {
        every { first.manga.removeCovers(covers) } throws IOException("cover")

        assertEquals(LocalNovelDeleteResult(cleanupFailed = 1), deletion.delete(listOf(first)) { true })
        coVerify(exactly = 1) { library.removeFromLibrary(first.manga.id) }
    }

    @Test
    fun `stale generation at execution never touches disk or DB`() = runBlocking {
        assertEquals(LocalNovelDeleteResult(failed = 1), deletion.delete(listOf(first)) { false })
        verify(exactly = 0) { source.deleteNovelEntry(any()) }
        coVerify(exactly = 0) { update.await(any()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `caller cancellation during suspended DB cleanup finishes only current attempt and propagates`(
        updated: Boolean,
    ) = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = AtomicReference<LocalNovelDeleteResult?>()
        coEvery { update.await(any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            updated
        }
        val job = async(Dispatchers.Default) {
            deletion.delete(listOf(first, second)) { true }.also { returned.set(it) }
        }
        try {
            withTimeout(5_000) { entered.await() }
            job.cancel()
            assertFalse(job.isCompleted)
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { job.join() }

        assertTrue(job.isCancelled)
        assertNull(returned.get()) // Cancellation is not converted into a normal failed-item result.
        verify(exactly = 1) { source.deleteNovelEntry(first.entry) }
        verify(exactly = 0) { source.deleteNovelEntry(second.entry) }
        coVerify(exactly = if (updated) 1 else 0) { library.removeFromLibrary(first.manga.id) }
        verify(exactly = if (updated) 1 else 0) { first.manga.removeCovers(covers) }
    }

    @Test
    fun `operation cancellation is propagated rather than counted or followed by another delete`() = runBlocking {
        coEvery { update.await(any()) } throws CancellationException("cancel")
        val job = async { deletion.delete(listOf(first, second)) { true } }
        job.join()

        assertTrue(job.isCancelled)
        verify(exactly = 0) { source.deleteNovelEntry(second.entry) }
        coVerify(exactly = 0) { library.removeFromLibrary(any<Long>()) }
    }

    @Test
    fun `already cancelled caller cannot begin its first item`() = runBlocking {
        val job = async(start = CoroutineStart.LAZY) { deletion.delete(listOf(first)) { true } }
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        verify(exactly = 0) { source.deleteNovelEntry(any()) }
        coVerify(exactly = 0) { update.await(any()) }
    }

    private fun target(id: Long) = LocalNovelDeleteTarget(
        Manga.create().copy(
            id = id,
            source = LocalNovelSource.ID,
            url = "Book$id.epub",
            favoriteAt = Instant.fromEpochMilliseconds(1L),
        ),
        LocalNovelEntryRef("Book$id.epub", false),
    )
}
