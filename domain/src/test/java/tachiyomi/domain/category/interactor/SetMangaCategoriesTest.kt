package tachiyomi.domain.category.interactor

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.repository.MangaRepository

class SetMangaCategoriesTest {

    private val repository = mockk<MangaRepository>(relaxed = true)
    private val getLibraryManga = mockk<GetLibraryManga>(relaxed = true)
    private val setMangaCategories = SetMangaCategories(repository, getLibraryManga)

    @Test
    fun `update patches the library with both changes`() = runTest {
        assertEquals(
            SetMangaCategories.UpdateResult.Saved,
            setMangaCategories.update(listOf(1L), listOf(2L), listOf(3L)),
        )

        coVerify { repository.updateMangasCategories(listOf(1L), listOf(2L), listOf(3L)) }
        coVerify { getLibraryManga.applyCategoryUpdates(listOf(1L), listOf(2L), listOf(3L)) }
    }

    @Test
    fun `update skips the patch when nothing was saved`() = runTest {
        coEvery { repository.updateMangasCategories(any(), any(), any()) } throws IllegalStateException()

        assertEquals(
            SetMangaCategories.UpdateResult.Failed,
            setMangaCategories.update(listOf(1L), listOf(2L), listOf(3L)),
        )

        coVerify(exactly = 0) { getLibraryManga.applyCategoryUpdates(any(), any(), any()) }
    }

    @Test
    fun `update propagates repository cancellation without patching the library`() = runTest {
        val cancellation = CancellationException("cancel category transaction")
        coEvery { repository.updateMangasCategories(any(), any(), any()) } throws cancellation

        assertSame(
            cancellation,
            assertThrows<CancellationException> {
                setMangaCategories.update(listOf(1L), listOf(2L), listOf(3L))
            },
        )

        coVerify(exactly = 0) { getLibraryManga.applyCategoryUpdates(any(), any(), any()) }
    }

    @Test
    fun `cancellation of a library patch is not returned as Saved`() = runTest {
        val cancellation = CancellationException("cancel library patch")
        coEvery { getLibraryManga.applyCategoryUpdates(any(), any(), any()) } throws cancellation

        assertSame(
            cancellation,
            assertThrows<CancellationException> {
                setMangaCategories.update(listOf(1L), listOf(2L), listOf(3L))
            },
        )

        coVerify(exactly = 1) { repository.updateMangasCategories(listOf(1L), listOf(2L), listOf(3L)) }
    }

    @Test
    fun `an update cancelled while waiting for the shared writer cannot reach the repository`() = runTest {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        coEvery { repository.updateMangasCategories(listOf(1L), any(), any()) } coAnswers {
            firstEntered.complete(Unit)
            releaseFirst.await()
        }
        val first = async { setMangaCategories.update(listOf(1L), listOf(2L), emptyList()) }
        firstEntered.await()
        val cancelled = async { setMangaCategories.update(listOf(9L), listOf(3L), emptyList()) }
        runCurrent()

        cancelled.cancelAndJoin()
        releaseFirst.complete(Unit)

        assertEquals(SetMangaCategories.UpdateResult.Saved, first.await())
        coVerify(exactly = 0) { repository.updateMangasCategories(listOf(9L), any(), any()) }
        coVerify(exactly = 0) { getLibraryManga.applyCategoryUpdates(listOf(9L), any(), any()) }
        coVerify(exactly = 1) { getLibraryManga.applyCategoryUpdates(listOf(1L), listOf(2L), emptyList()) }
    }
}
