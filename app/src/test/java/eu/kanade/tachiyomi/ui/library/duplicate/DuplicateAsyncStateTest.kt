package eu.kanade.tachiyomi.ui.library.duplicate

import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.Source
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.DuplicateScanResult
import tachiyomi.domain.manga.interactor.FindDuplicateNovels
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaSelectionMetric
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.source.local.LocalNovelSource
import java.io.IOException
import kotlin.time.Instant

/** Real IO jobs, explicit barriers and child joins: no sleeps, polling or virtual-time IO assumptions. */
class DuplicateAsyncStateTest {
    private val preferences = InMemoryPreferenceStore()
    private val findDuplicates = mockk<FindDuplicateNovels>()
    private val repository = mockk<MangaRepository>()
    private val categories = mockk<GetCategories>()
    private val categoryWriter = mockk<SetMangaCategories>()
    private val downloads = mockk<DownloadManager>()
    private val sources = mockk<SourceManager>()
    private val translations = mockk<TranslatedChapterRepository>()
    private val covers = mockk<CoverCache>(relaxed = true)
    private val remote = object : Source by mockk<Source>(relaxed = true) {
        override val id = 7L
        override val name = "Remote"
        override fun toString() = name
    }
    private lateinit var model: DuplicateDetectionViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        coEvery { categories.await() } returns emptyList()
        coEvery { categories.awaitForMangas(any()) } returns emptyMap()
        coEvery { findDuplicates.findDuplicatesGrouped(any(), any()) } returns scan()
        coEvery { findDuplicates.findGroupedByIds(any()) } coAnswers {
            firstArg<List<Long>>().map { entry(it) }.groupBy { it.manga.title }
        }
        coEvery { repository.getSelectionMetricsForIds(any()) } coAnswers { firstArg<List<Long>>().map(::metric) }
        coEvery { repository.getMangaWithCountsLight(any()) } coAnswers { firstArg<List<Long>>().map { entry(it) } }
        coEvery { repository.updateAll(any()) } returns true
        coEvery { categoryWriter.update(any(), any(), any()) } returns SetMangaCategories.UpdateResult.Saved
        every { downloads.getDownloadCounts(any()) } returns emptyMap()
        coEvery { downloads.deleteMangas(any(), any()) } returns true
        every { sources.get(any()) } returns remote
        every { sources.getOrStub(any()) } returns remote
        coEvery { translations.deleteAllForManga(any(), any()) } returns Unit
        model = DuplicateDetectionViewModel(
            findDuplicateNovels = findDuplicates,
            mangaRepository = repository,
            getCategories = categories,
            downloadManager = downloads,
            sourcePreferences = SourcePreferences(preferences),
            sourceManager = sources,
            libraryPreferences = LibraryPreferences(preferences),
            coverCache = covers,
            translatedChapterRepository = translations,
            setMangaCategories = categoryWriter,
            context = mockk(relaxed = true),
        )
    }

    @AfterEach
    fun tearDown() = runBlocking {
        try {
            if (::model.isInitialized) {
                withTimeout(5_000) { model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin() }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `hidden metrics failure keeps scan rows full IDs and id based eligibility`() = runBlocking {
        coEvery { repository.getSelectionMetricsForIds(any()) } throws IOException("metrics unavailable")

        model.loadDuplicates()
        awaitWork()

        assertEquals(setOf("dup"), model.state.value.duplicateGroups.keys)
        assertTrue(model.state.value.hiddenTailLoadFailed)
        assertEquals(listOf(1L, 2L, 3L), model.state.value.allGroupIds["dup"])
        model.selectAllDuplicates()
        assertEquals(setOf(1L, 2L, 3L), model.state.value.selection)
        model.selectHighestChapterCount()
        assertEquals(setOf(2L), model.state.value.selection, "rankings use only successfully loaded metrics")
    }

    @Test
    fun `per group metrics cap never becomes an ID selection cap`() = runBlocking {
        val ids = (1L..20_005L).toList()
        coEvery { findDuplicates.findDuplicatesGrouped(any(), any()) } returns scan(ids)

        model.loadDuplicates()
        awaitWork()

        assertTrue(model.state.value.hiddenTailCapped)
        assertEquals(20_000, model.state.value.truncatedGroupExtraItems["dup"]?.size)
        model.selectAllDuplicates()
        assertEquals(ids.toSet(), model.state.value.selection)
        model.selectAllExceptFirst()
        assertEquals((ids - 1L).toSet(), model.state.value.selection)
    }

    @Test
    fun `clearing filters hydrates once and retains dismissal on success`() = runBlocking {
        startFilteredScan()
        model.dismissGroup("dup")

        model.clearCategoryFilters()
        awaitWork()
        model.setSearchQuery("x")
        model.setSearchQuery("")
        model.setSortMode(DuplicateDetectionViewModel.SortMode.CHAPTER_COUNT_DESC)
        awaitWork()

        assertEquals(setOf("dup"), model.state.value.dismissedGroups)
        assertTrue(model.state.value.filteredDuplicateGroups.isEmpty())
        assertFalse(model.state.value.hiddenTailSkipped)
        coVerify(exactly = 2) { findDuplicates.findDuplicatesGrouped(any(), any()) }
        coVerify(exactly = 1) { repository.getSelectionMetricsForIds(listOf(3L)) }
    }

    @Test
    fun `automatic refresh failure keeps results dismissal and does not loop on search or sort`() = runBlocking {
        startFilteredScan()
        model.dismissGroup("dup")
        val before = model.state.value
        coEvery { findDuplicates.findDuplicatesGrouped(any(), any()) } throws IOException("scan unavailable")

        model.clearCategoryFilters()
        awaitWork()
        model.setSearchQuery("x")
        model.setSearchQuery("")
        model.setSortMode(DuplicateDetectionViewModel.SortMode.LATEST_ADDED)
        awaitWork()

        assertEquals(before.duplicateGroups, model.state.value.duplicateGroups)
        assertEquals(before.allGroupIds, model.state.value.allGroupIds)
        assertEquals(before.dismissedGroups, model.state.value.dismissedGroups)
        assertTrue(model.state.value.hiddenTailLoadFailed)
        assertFalse(model.state.value.isLoading)
        coVerify(exactly = 2) { findDuplicates.findDuplicatesGrouped(any(), any()) }
    }

    @Test
    fun `listing search select all keeps complete matched loaded groups but excludes hidden candidates`() =
        runBlocking {
            val metrics = (1L..2_002L).map(::metric)
            coEvery { repository.getFavoriteSelectionMetrics(any()) } returns metrics
            coEvery { findDuplicates.findGroupedByIds(any()) } returns mapOf(
                "matched" to listOf(entry(1), entry(2, "Needle")),
                "other" to listOf(entry(3)),
            )
            model.setListingMode(true)
            model.loadDuplicates()
            awaitWork()

            model.setSearchQuery("Needle")
            model.selectAllDuplicates()
            assertEquals(setOf(1L, 2L), model.state.value.selection, "search matches a group, not just one title row")
            model.setSearchQuery("no match")
            model.selectAllDuplicates()
            assertTrue(model.state.value.selection.isEmpty())
            model.setSearchQuery("")
            model.selectAllDuplicates()
            assertEquals(metrics.mapTo(HashSet()) { it.id }, model.state.value.selection)
            assertTrue(model.state.value.listingTruncated)
            assertEquals(2_002, model.state.value.listingTotalMatches)
        }

    @Test
    fun `failed singleton remains selected and download eligible after completed refresh`() = runBlocking {
        model.toggleSelection(1)
        model.toggleSelection(2)
        coEvery { translations.deleteAllForManga("Remote", "Novel 1") } throws IOException("refused")
        coEvery { findDuplicates.findDuplicatesGrouped(any(), any()) } returns DuplicateScanResult(
            emptyMap(),
            emptyMap(),
        )

        assertFalse(delete(translation = true, remove = true))
        awaitWork()
        assertEquals(setOf(1L), model.state.value.selection)
        assertTrue(model.state.value.duplicateGroups.isEmpty())
        model.openDeleteDialog()
        awaitWork()

        assertTrue(model.state.value.showDeleteDialog)
        assertFalse(model.selectionContainsLocalManga(), "eligibility is queried by ID, not missing duplicate metrics")
        coVerify(exactly = 1) { repository.getSelectionMetricsForIds(listOf(1L)) }
        coVerify(exactly = 1) { repository.updateAll(match { it.map { update -> update.id } == listOf(2L) }) }
        verify(exactly = 0) { covers.deleteFromCache(match { it.id == 1L }, any()) }
    }

    @Test
    fun `failed IDs explicitly deselected during cleanup are not reselected by refresh`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { translations.deleteAllForManga(any(), any()) } coAnswers {
            started.complete(Unit)
            release.await()
            throw IOException("refused")
        }
        model.toggleSelection(1)
        val action = async { delete(translation = true) }
        try {
            withTimeout(5_000) { started.await() }
            model.clearSelection()
        } finally {
            release.complete(Unit)
        }

        assertFalse(withTimeout(5_000) { action.await() })
        awaitWork()
        assertTrue(model.state.value.selection.isEmpty())
    }

    @Test
    fun `queued actions capture before mutex and reconcile against latest selection ownership`() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        coEvery { translations.deleteAllForManga("Remote", "Novel 1") } coAnswers {
            firstStarted.complete(Unit)
            releaseFirst.await()
        }
        model.toggleSelection(1)
        val first = async { delete(translation = true) }
        withTimeout(5_000) { firstStarted.await() }
        try {
            model.clearSelection()
            model.toggleSelection(2)
            // UNDISPATCHED enters deleteSelected and captures 2 before suspending on the mutex.
            val second = async(start = CoroutineStart.UNDISPATCHED) { delete(translation = true) }
            model.clearSelection()
            model.toggleSelection(3)
            releaseFirst.complete(Unit)

            assertTrue(withTimeout(5_000) { first.await() })
            assertTrue(withTimeout(5_000) { second.await() })
            awaitWork()
            assertEquals(setOf(3L), model.state.value.selection)
            coVerify(exactly = 1) { translations.deleteAllForManga("Remote", "Novel 1") }
            coVerify(exactly = 1) { translations.deleteAllForManga("Remote", "Novel 2") }
            coVerify(exactly = 0) { translations.deleteAllForManga("Remote", "Novel 3") }
        } finally {
            releaseFirst.complete(Unit)
        }
    }

    @Test
    fun `download eligibility is bounded and local unknown or missing rows remain conservative`() = runBlocking {
        (1L..205L).forEach(model::toggleSelection)
        model.openDeleteDialog()
        awaitWork()
        assertFalse(model.selectionContainsLocalManga())
        coVerify(exactly = 3) { repository.getSelectionMetricsForIds(match { it.size <= 100 }) }

        val local = mockk<Source> { every { id } returns LocalNovelSource.ID }
        every { sources.get(any()) } returns local
        model.openDeleteDialog()
        awaitWork()
        assertTrue(model.selectionContainsLocalManga())

        every { sources.get(any()) } returns null
        model.openDeleteDialog()
        awaitWork()
        assertTrue(model.selectionContainsLocalManga())

        every { sources.get(any()) } returns remote
        coEvery { repository.getSelectionMetricsForIds(any()) } returns emptyList()
        model.openDeleteDialog()
        awaitWork()
        assertTrue(model.selectionContainsLocalManga())
    }

    @Test
    fun `stale eligibility cannot reopen dialog after deselect and reselect`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { repository.getSelectionMetricsForIds(any()) } coAnswers {
            started.complete(Unit)
            release.await()
            firstArg<List<Long>>().map(::metric)
        }
        model.toggleSelection(1)
        model.openDeleteDialog()
        try {
            withTimeout(5_000) { started.await() }
            model.toggleSelection(1)
            model.toggleSelection(1)
        } finally {
            release.complete(Unit)
        }
        awaitWork()

        assertFalse(model.state.value.showDeleteDialog)
        assertFalse(model.state.value.deleteEligibilityLoading)
    }

    @Test
    fun `delete revalidates locality even when eligibility previously allowed downloads`() = runBlocking {
        model.toggleSelection(1)
        model.openDeleteDialog()
        awaitWork()
        assertFalse(model.selectionContainsLocalManga())
        val local = mockk<Source> { every { id } returns LocalNovelSource.ID }
        every { sources.get(any()) } returns local

        assertFalse(delete(download = true, remove = true))
        awaitWork()
        assertEquals(setOf(1L), model.state.value.selection)
        coVerify(exactly = 0) { downloads.deleteMangas(any(), any()) }
        coVerify(exactly = 0) { repository.updateAll(any()) }
    }

    @Test
    fun `unknown source at execution cannot authorize unfavorite from an old eligibility result`() = runBlocking {
        model.toggleSelection(1)
        model.openDeleteDialog()
        awaitWork()
        assertFalse(model.selectionContainsLocalManga())
        every { sources.get(any()) } returns null

        assertFalse(delete(download = true, remove = true))
        awaitWork()
        assertEquals(setOf(1L), model.state.value.selection)
        coVerify(exactly = 0) { downloads.deleteMangas(any(), any()) }
        coVerify(exactly = 0) { repository.updateAll(any()) }
    }

    @Test
    fun `deletion materializes in hundred ID chunks and update failure keeps retry selection`() = runBlocking {
        (1L..205L).forEach(model::toggleSelection)
        coEvery { repository.updateAll(any()) } returns false

        assertFalse(delete(remove = true))
        awaitWork()

        coVerify(exactly = 3) { repository.getMangaWithCountsLight(match { it.size <= 100 }) }
        coVerify(exactly = 3) { repository.updateAll(match { it.size <= 100 }) }
        assertEquals((1L..205L).toSet(), model.state.value.selection)
        verify(exactly = 0) { covers.deleteFromCache(any<Manga>(), any()) }
    }

    @Test
    fun `checked download failure is source batched within each bounded chunk and blocks unfavorite`() = runBlocking {
        (1L..205L).forEach(model::toggleSelection)
        coEvery { downloads.deleteMangas(any(), remote) } returns false

        assertFalse(delete(download = true, remove = true))
        awaitWork()

        coVerify(exactly = 3) { downloads.deleteMangas(match { it.size <= 100 }, remote) }
        coVerify(exactly = 0) { repository.updateAll(any()) }
        assertEquals((1L..205L).toSet(), model.state.value.selection)
    }

    @Test
    fun `empty selection never needs worker dependencies even when clear operations requested`() = runBlocking {
        assertTrue(model.deleteSelected(true, true, true, true, true, true, true))
        coVerify(exactly = 0) { repository.getMangaWithCountsLight(any()) }
        coVerify(exactly = 0) { repository.updateAll(any()) }
        assertFalse(model.state.value.hasStartedAnalysis)
    }

    @Test
    fun `cancelled favorite update does not clean covers reconcile selection or rescan`() = runBlocking {
        model.toggleSelection(1)
        coEvery { repository.updateAll(any()) } throws CancellationException("cancelled")

        assertThrows<CancellationException> { delete(remove = true) }

        assertEquals(setOf(1L), model.state.value.selection)
        verify(exactly = 0) { covers.deleteFromCache(any<Manga>(), any()) }
        coVerify(exactly = 0) { findDuplicates.findDuplicatesGrouped(any(), any()) }
    }

    @Test
    fun `category lookup hydrates missing IDs including uncategorized and reports failure without stale dialog`() =
        runBlocking {
            model.toggleSelection(1)
            model.toggleSelection(2)
            val category = Category(9, "Reading", 0, 0, Category.CONTENT_TYPE_NOVEL)
            coEvery { categories.awaitForMangas(any()) } returns mapOf(1L to listOf(category))
            model.openMoveToCategoryDialog()
            awaitWork()
            assertTrue(model.state.value.showMoveToCategoryDialog)
            assertEquals(mapOf(1L to setOf(9L), 2L to setOf(0L)), model.state.value.mangaCategoryIdSets)

            model.closeMoveToCategoryDialog()
            model.toggleSelection(3)
            coEvery { categories.awaitForMangas(listOf(3L)) } throws IOException("unavailable")
            model.openMoveToCategoryDialog()
            awaitWork()
            assertTrue(model.state.value.categoryLookupFailed)
            assertFalse(model.state.value.showMoveToCategoryDialog)
        }

    @Test
    fun `closed category lookup does not reopen and category cancellation never starts refresh`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        model.toggleSelection(1)
        coEvery { categories.awaitForMangas(any()) } coAnswers {
            started.complete(Unit)
            release.await()
            emptyMap()
        }
        model.openMoveToCategoryDialog()
        try {
            withTimeout(5_000) { started.await() }
            model.closeMoveToCategoryDialog()
        } finally {
            release.complete(Unit)
        }
        awaitWork()
        assertFalse(model.state.value.showMoveToCategoryDialog)

        coEvery { categoryWriter.update(any(), any(), any()) } throws CancellationException("cancelled")
        assertThrows<CancellationException> { model.moveSelectedToCategories(listOf(9L), emptyList()) }
        assertEquals(setOf(1L), model.state.value.selection)
        coVerify(exactly = 0) { findDuplicates.findDuplicatesGrouped(any(), any()) }
    }

    private suspend fun startFilteredScan() {
        model.toggleCategoryFilter(9)
        model.loadDuplicates()
        awaitWork()
        assertTrue(model.state.value.hiddenTailSkipped)
        coVerify(exactly = 0) { repository.getSelectionMetricsForIds(any()) }
    }

    private suspend fun awaitWork() = withTimeout(5_000) {
        // A completed scan can admit its one automatic hydration; join that child too.
        do {
            val children = model.viewModelScope.coroutineContext[Job]!!.children.toList()
            children.joinAll()
        } while (model.viewModelScope.coroutineContext[Job]!!.children.any())
    }

    private suspend fun delete(
        translation: Boolean = false,
        download: Boolean = false,
        remove: Boolean = false,
    ) = model.deleteSelected(
        removeFromLibrary = remove,
        deleteDownloads = download,
        clearChaptersFromDb = false,
        deleteTranslations = translation,
        clearCovers = false,
        clearDescriptions = false,
        clearTags = false,
    )

    private fun scan(ids: List<Long> = listOf(1, 2, 3)) = DuplicateScanResult(
        displayGroups = mapOf("dup" to listOf(entry(1), entry(2))),
        allGroupIds = mapOf("dup" to ids),
    )

    private fun entry(id: Long, title: String = "Novel $id") = MangaWithChapterCount(
        Manga.create().copy(id = id, source = 7, title = title, favoriteAt = Instant.fromEpochMilliseconds(1L)),
        chapterCount = id,
    )

    private fun metric(id: Long) = MangaSelectionMetric(id, "dup", 7, "Novel $id", id.toInt(), 0)
}
