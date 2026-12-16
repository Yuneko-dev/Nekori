package eu.kanade.tachiyomi.ui.library.duplicate

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.Source
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.DuplicateScanResult
import tachiyomi.domain.manga.interactor.FindDuplicateNovels
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import java.io.IOException

class DuplicateTranslationDeletionTest {
    private val translations = mockk<TranslatedChapterRepository>()
    private lateinit var model: DuplicateDetectionViewModel
    private val store = ViewModelStore()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val preferences = InMemoryPreferenceStore()
        val mangaRepository = mockk<MangaRepository>()
        coEvery { mangaRepository.getMangaWithCountsLight(any()) } returns listOf(
            MangaWithChapterCount(Manga.create().copy(id = 1, source = 3, title = "First"), 1),
            MangaWithChapterCount(Manga.create().copy(id = 2, source = 3, title = "Second"), 1),
        )
        val categories = mockk<GetCategories>()
        coEvery { categories.await() } returns emptyList()
        coEvery { categories.awaitForMangas(any()) } returns emptyMap()
        val findDuplicates = mockk<FindDuplicateNovels>()
        coEvery { findDuplicates.findDuplicatesGrouped(any(), any()) } returns DuplicateScanResult(
            displayGroups = emptyMap(),
            allGroupIds = emptyMap(),
        )
        val downloads = mockk<DownloadManager>()
        every { downloads.getDownloadCounts(any()) } returns emptyMap()
        val source = mockk<Source>()
        every { source.toString() } returns "Source"
        val sources = mockk<SourceManager> { every { getOrStub(3) } returns source }
        coEvery { translations.deleteAllForManga(any(), any()) } returns Unit
        model = DuplicateDetectionViewModel(
            findDuplicateNovels = findDuplicates,
            mangaRepository = mangaRepository,
            getCategories = categories,
            downloadManager = downloads,
            sourcePreferences = SourcePreferences(preferences),
            sourceManager = sources,
            libraryPreferences = LibraryPreferences(preferences),
            coverCache = mockk(),
            translatedChapterRepository = translations,
            setMangaCategories = mockk(),
            context = mockk(relaxed = true),
        )
        store.put("duplicates", model)
        model.toggleSelection(1)
        model.toggleSelection(2)
    }

    @AfterEach
    fun tearDown() = runBlocking {
        try {
            if (::model.isInitialized) {
                val parent = checkNotNull(model.viewModelScope.coroutineContext[Job])
                store.clear()
                withTimeout(10_000) { parent.cancelAndJoin() }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `partial translation deletion returns failure to the screen and continues with other novels`() = runBlocking {
        coEvery { translations.deleteAllForManga("Source", "First") } throws IOException("storage unavailable")

        assertFalse(deleteTranslations())

        coVerify(exactly = 1) { translations.deleteAllForManga("Source", "First") }
        coVerify(exactly = 1) { translations.deleteAllForManga("Source", "Second") }
        assertTrue(model.state.value.selection == setOf(1L), "the failed entry remains selected for retry")
    }

    @Test
    fun `complete translation deletion allows the screen success message`() = runBlocking {
        assertTrue(deleteTranslations())

        coVerify(exactly = 1) { translations.deleteAllForManga("Source", "First") }
        coVerify(exactly = 1) { translations.deleteAllForManga("Source", "Second") }
    }

    @Test
    fun `cancellation propagates rather than returning an ordinary partial failure`() = runBlocking {
        coEvery { translations.deleteAllForManga("Source", "First") } throws CancellationException("cancel deletion")

        assertThrows<CancellationException> { deleteTranslations() }

        coVerify(exactly = 0) { translations.deleteAllForManga("Source", "Second") }
        assertTrue(model.state.value.selection.isNotEmpty())
    }

    @Test
    fun `selection changed while action runs is not overwritten by completion`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { translations.deleteAllForManga("Source", "First") } coAnswers {
            started.complete(Unit)
            release.await()
        }

        val action = async { deleteTranslations() }
        withTimeout(5_000) { started.await() }
        model.toggleSelection(1L) // deselect
        model.toggleSelection(1L) // reselect; the final set matches, but selection ownership changed
        release.complete(Unit)

        assertTrue(withTimeout(5_000) { action.await() })
        assertTrue(model.state.value.selection == setOf(1L))
    }

    private suspend fun deleteTranslations(): Boolean = model.deleteSelected(
        removeFromLibrary = false,
        deleteDownloads = false,
        clearChaptersFromDb = false,
        deleteTranslations = true,
        clearCovers = false,
        clearDescriptions = false,
        clearTags = false,
    )
}
