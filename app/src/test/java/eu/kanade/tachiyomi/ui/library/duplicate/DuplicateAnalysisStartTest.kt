package eu.kanade.tachiyomi.ui.library.duplicate

import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.TriState
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.BlankTitleFilter
import tachiyomi.domain.manga.interactor.DuplicateMatchMode
import tachiyomi.domain.manga.interactor.DuplicateScanResult
import tachiyomi.domain.manga.interactor.FindDuplicateNovels
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaSelectionMetric
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DuplicateAnalysisStartTest {
    private val preferences = InMemoryPreferenceStore()
    private val libraryPreferences = LibraryPreferences(preferences)
    private val findDuplicateNovels = mockk<FindDuplicateNovels>()
    private val repository = mockk<MangaRepository>()
    private val getCategories = mockk<GetCategories>()
    private val downloadManager = mockk<DownloadManager>()
    private lateinit var model: DuplicateDetectionViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        coEvery { getCategories.await() } returns listOf(
            Category(1, "Reading", 0, 0, Category.CONTENT_TYPE_NOVEL),
            Category(2, "Finished", 1, 0, Category.CONTENT_TYPE_NOVEL),
        )
        coEvery { getCategories.awaitForMangas(any()) } returns emptyMap()
        coEvery { findDuplicateNovels.findDuplicatesGrouped(any(), any()) } returns DuplicateScanResult(
            displayGroups = emptyMap(),
            allGroupIds = emptyMap(),
        )
        coEvery { findDuplicateNovels.findGroupedByIds(any()) } returns emptyMap()
        coEvery { repository.getFavoriteSelectionMetrics(any()) } returns emptyList()
        coEvery { repository.getFavoriteIdsForCategory(any()) } returns emptyList()
        coEvery {
            repository.getFavoriteIdsMatchingLibraryFilter(any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList()
        every { downloadManager.getDownloadCounts(any()) } returns emptyMap()

        model = DuplicateDetectionViewModel(
            findDuplicateNovels = findDuplicateNovels,
            mangaRepository = repository,
            getCategories = getCategories,
            downloadManager = downloadManager,
            sourcePreferences = SourcePreferences(preferences),
            sourceManager = mockk<SourceManager>(relaxed = true),
            libraryPreferences = libraryPreferences,
            coverCache = mockk(),
            translatedChapterRepository = mockk(),
            setMangaCategories = mockk(),
            context = mockk(relaxed = true),
        )
    }

    @AfterEach
    fun tearDown() = runBlocking {
        try {
            if (::model.isInitialized) model.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `match mode choices do not start analysis`() = runBlocking {
        awaitNoAnalysis()
        assertEquals(listOf(1L, 2L), model.state.value.categories.map { it.id })

        for (mode in listOf(DuplicateMatchMode.CONTAINS, DuplicateMatchMode.EXACT)) {
            model.setMatchMode(mode)
            awaitNoAnalysis()
            assertEquals(mode, model.state.value.matchMode)
        }
    }

    @Test
    fun `listing mode choices do not start a repository scan`() = runBlocking {
        for (enabled in listOf(true, false)) {
            model.setListingMode(enabled)
            awaitNoAnalysis()
            assertEquals(enabled, model.state.value.listingMode)
        }
    }

    @Test
    fun `blank title choices do not start analysis`() = runBlocking {
        for (filter in listOf(BlankTitleFilter.INCLUDE, BlankTitleFilter.EXCLUDE)) {
            model.setBlankTitleFilter(filter)
            awaitNoAnalysis()
            assertEquals(filter, model.state.value.blankTitleFilter)
        }
    }

    @Test
    fun `category choices in listing mode do not scan before Start Analysis`() = runBlocking {
        // Listing mode is intentional: after Start these category changes reload from the repository.
        model.setListingMode(true)
        awaitNoAnalysis()

        model.toggleCategoryFilter(1)
        awaitNoAnalysis()
        assertEquals(setOf(1L), model.state.value.selectedCategoryFilters)

        model.toggleCategoryFilter(1)
        awaitNoAnalysis()
        assertTrue(model.state.value.selectedCategoryFilters.isEmpty())
        assertEquals(setOf(1L), model.state.value.excludedCategoryFilters)

        model.toggleCategoryFilter(2)
        model.setCategoryIncludeMode(DuplicateDetectionViewModel.CategoryIncludeMode.ALL)
        model.setFilterByGroupCategory(true)
        awaitNoAnalysis()
        assertEquals(setOf(2L), model.state.value.selectedCategoryFilters)
        assertEquals(DuplicateDetectionViewModel.CategoryIncludeMode.ALL, model.state.value.categoryIncludeMode)
        assertTrue(model.state.value.filterByGroupCategory)

        model.clearCategoryFilters()
        awaitNoAnalysis()
        assertTrue(model.state.value.selectedCategoryFilters.isEmpty())
        assertTrue(model.state.value.excludedCategoryFilters.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `library filter choices capture preferences without starting analysis`(listingMode: Boolean) = runBlocking {
        model.setListingMode(listingMode)
        awaitNoAnalysis()
        libraryPreferences.filterUnread.set(TriState.ENABLED_IS)
        libraryPreferences.tagFilterEnabled.set(true)
        libraryPreferences.includedTags.set(setOf("Fantasy"))

        model.setApplyLibraryFilters(true)
        awaitNoAnalysis()
        assertTrue(model.state.value.applyLibraryFilters)
        assertEquals(TriState.ENABLED_IS, model.state.value.libraryFilterSnapshot.filterUnread)
        assertEquals(setOf("Fantasy"), model.state.value.libraryFilterSnapshot.includedTags)

        model.setApplyLibraryFilters(false)
        awaitNoAnalysis()
        assertFalse(model.state.value.applyLibraryFilters)
    }

    @Test
    fun `explicit Start uses chosen matching options and later changes can rescan`() = runBlocking {
        model.setMatchMode(DuplicateMatchMode.CONTAINS)
        model.setBlankTitleFilter(BlankTitleFilter.INCLUDE)
        awaitNoAnalysis()

        model.loadDuplicates()
        awaitWork()
        assertTrue(model.state.value.hasStartedAnalysis)
        assertFalse(model.state.value.isLoading)
        coVerify(exactly = 1) {
            findDuplicateNovels.findDuplicatesGrouped(DuplicateMatchMode.CONTAINS, BlankTitleFilter.INCLUDE)
        }

        model.setMatchMode(DuplicateMatchMode.EXACT)
        awaitWork()
        coVerify(exactly = 1) {
            findDuplicateNovels.findDuplicatesGrouped(DuplicateMatchMode.EXACT, BlankTitleFilter.INCLUDE)
        }

        model.setBlankTitleFilter(BlankTitleFilter.EXCLUDE)
        awaitWork()
        coVerify(exactly = 1) {
            findDuplicateNovels.findDuplicatesGrouped(DuplicateMatchMode.EXACT, BlankTitleFilter.EXCLUDE)
        }
    }

    @Test
    fun `listing category and library filters reload only after explicit Start`() = runBlocking {
        model.setListingMode(true)
        model.toggleCategoryFilter(1)
        awaitNoAnalysis()

        model.loadDuplicates()
        awaitWork()
        assertTrue(model.state.value.hasStartedAnalysis)
        coVerify(exactly = 1) {
            repository.getFavoriteSelectionMetrics(match { it == listOf(1L) })
        }

        model.toggleCategoryFilter(2)
        awaitWork()
        coVerify(exactly = 1) {
            repository.getFavoriteSelectionMetrics(match { it == listOf(1L, 2L) })
        }

        libraryPreferences.filterUnread.set(TriState.ENABLED_IS)
        model.setApplyLibraryFilters(true)
        awaitWork()
        coVerify(exactly = 2) {
            repository.getFavoriteSelectionMetrics(match { it == listOf(1L, 2L) })
        }
        coVerify(exactly = 1) {
            repository.getFavoriteIdsMatchingLibraryFilter(
                excludedSourceIds = emptyList(),
                filterUnread = 1L,
                filterStarted = 0L,
                filterCompleted = 0L,
                filterNovel = 0L,
                filterChapterCount = 0L,
                chapterCountThreshold = libraryPreferences.filterChapterCountThreshold.get().toLong(),
                includedTagsCsv = "",
            )
        }
        coVerify(exactly = 3) { findDuplicateNovels.findGroupedByIds(emptyList()) }
        coVerify(exactly = 0) { findDuplicateNovels.findDuplicatesGrouped(any(), any()) }
        assertFalse(model.state.value.isLoading)
    }

    @Test
    fun `superseded scan options cannot publish stale groups`() = runBlocking {
        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val oldEntry = MangaWithChapterCount(Manga.create().copy(id = 101, title = "Old"), 1)
        val newEntry = MangaWithChapterCount(Manga.create().copy(id = 202, title = "New"), 1)
        coEvery { findDuplicateNovels.findDuplicatesGrouped(any(), any()) } coAnswers {
            when (firstArg<DuplicateMatchMode>()) {
                DuplicateMatchMode.EXACT -> {
                    oldStarted.countDown()
                    releaseOld.await()
                    DuplicateScanResult(mapOf("old" to listOf(oldEntry)), mapOf("old" to listOf(101L)))
                }
                DuplicateMatchMode.CONTAINS ->
                    DuplicateScanResult(mapOf("new" to listOf(newEntry)), mapOf("new" to listOf(202L)))
            }
        }
        every { downloadManager.getDownloadCounts(any()) } returns emptyMap()

        model.loadDuplicates()
        assertTrue(oldStarted.await(5, TimeUnit.SECONDS))
        model.setMatchMode(DuplicateMatchMode.CONTAINS)
        releaseOld.countDown()
        awaitWork()

        assertEquals(setOf("new"), model.state.value.duplicateGroups.keys)
        assertEquals(listOf(202L), model.state.value.duplicateGroups["new"]?.map { it.manga.id })
        coVerify(exactly = 1) {
            findDuplicateNovels.findDuplicatesGrouped(DuplicateMatchMode.CONTAINS, BlankTitleFilter.EXCLUDE)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `superseded tag precheck cannot publish progress or errors into replacement scan`(
        failOld: Boolean,
    ) = runBlocking {
        val oldPrecheckStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val replacementStarted = CountDownLatch(1)
        val releaseReplacement = CountDownLatch(1)
        val calls = AtomicInteger()
        val metric = MangaSelectionMetric(1, "dup", 7, "Dup", 1, 0)
        coEvery { repository.getFavoriteSelectionMetrics(any()) } coAnswers {
            if (calls.incrementAndGet() == 2) {
                replacementStarted.countDown()
                check(releaseReplacement.await(5, TimeUnit.SECONDS))
            }
            listOf(metric)
        }
        coEvery {
            repository.getFavoriteIdsMatchingLibraryFilter(any(), any(), any(), any(), any(), any(), any(), any())
        } returns listOf(1L)
        coEvery { repository.getGenresForIds(any()) } coAnswers {
            oldPrecheckStarted.countDown()
            check(releaseOld.await(5, TimeUnit.SECONDS))
            if (failOld) throw IOException("obsolete precheck failed")
            mapOf(1L to listOf("Fantasy"))
        }
        libraryPreferences.tagFilterEnabled.set(true)
        libraryPreferences.includedTags.set(setOf("Fantasy"))
        model.setListingMode(true)
        model.setApplyLibraryFilters(true)
        model.loadDuplicates()
        try {
            assertTrue(oldPrecheckStarted.await(5, TimeUnit.SECONDS))
            model.setApplyLibraryFilters(false)
            assertEquals(1, calls.get(), "replacement cannot overlap a non-cooperative old scan")
            releaseOld.countDown()
            assertTrue(replacementStarted.await(5, TimeUnit.SECONDS))
            assertTrue(model.state.value.isLoading, "old failure must not stop the replacement's loading state")
            assertEquals(null, model.state.value.precheckProgress, "old progress must not enter the replacement")
            assertFalse(model.state.value.hiddenTailLoadFailed)
        } finally {
            releaseOld.countDown()
            releaseReplacement.countDown()
        }
        awaitWork()
        assertFalse(model.state.value.isLoading)
        assertEquals(1, model.state.value.listingTotalMatches)
        coVerify(exactly = 1) {
            repository.getFavoriteIdsMatchingLibraryFilter(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    private suspend fun awaitNoAnalysis() {
        awaitWork()
        assertFalse(model.state.value.hasStartedAnalysis)
        assertFalse(model.state.value.isLoading)
        verify { findDuplicateNovels wasNot Called }
        verify { repository wasNot Called }
    }

    private suspend fun awaitWork() {
        // The VM launches on real IO, not the Main test scheduler. Join actual child jobs so a
        // broken guard cannot pass a zero-call assertion merely because its scan has not run yet.
        withTimeout(5_000) {
            model.viewModelScope.coroutineContext[Job]!!.children.toList().joinAll()
        }
    }
}
