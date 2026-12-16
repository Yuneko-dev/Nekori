package eu.kanade.tachiyomi.ui.browse.source.browse

import android.content.Context
import android.util.Log
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.interactor.ManageFilterPresets
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.source.BaseSourcePagingSource
import tachiyomi.data.source.SourceRepositoryImpl
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.LocalNovelEntryRef
import tachiyomi.source.local.LocalNovelListedManga
import tachiyomi.source.local.LocalNovelSource
import tachiyomi.source.local.image.LocalNovelCoverManager
import tachiyomi.source.local.io.LocalNovelSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant

/** Real local listing, exact filesystem delete, paging conversion/callback and Browse confirmation flow. */
class BrowseSourceLocalDeletionTest {
    private lateinit var previousInjekt: InjektScope
    private lateinit var source: LocalNovelSource
    private lateinit var model: BrowseSourceViewModel
    private val entries = linkedMapOf<String, UniFile>()
    private val update = mockk<UpdateManga>()
    private val library = mockk<GetLibraryManga>()
    private val covers = mockk<CoverCache>()
    private val getManga = mockk<GetManga>()
    private val repository = mockk<MangaRepository>()
    private val networkToLocal = NetworkToLocalManga(repository)

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        previousInjekt = Injekt
        val context = mockk<Context>()
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        mockkStatic(Log::class)
        every { Log.isLoggable(any(), any()) } returns false
        every { context.stringResource(any<StringResource>()) } returns "Local"
        val base = mockk<UniFile> {
            every { listFiles() } answers { entries.values.toTypedArray() }
        }
        val fileSystem = LocalNovelSourceFileSystem(
            mockk<StorageManager> { every { getLocalNovelSourceDirectory() } returns base },
        )
        Injekt = InjektScope(DefaultRegistrar()).also {
            it.addSingleton(context)
            it.addSingleton(fileSystem)
            it.addSingleton<LocalNovelCoverManager>(mockk { every { find(any()) } returns null })
            it.addSingleton(networkToLocal)
        }
        source = LocalNovelSource()
        coEvery { repository.insertNetworkManga(any()) } coAnswers {
            firstArg<List<Manga>>().map { manga ->
                manga.copy(id = manga.url.hashCode().toLong(), favoriteAt = Instant.fromEpochMilliseconds(1L))
            }
        }
        every { getManga.subscribe(any(), any()) } returns flowOf(null)
        coEvery { update.await(any()) } returns true
        coEvery { library.removeFromLibrary(any<Long>()) } just Runs
    }

    @AfterEach
    fun tearDown() {
        try {
            if (::model.isInitialized) runBlocking { model.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        } finally {
            Injekt = previousInjekt
            unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
            unmockkStatic(Log::class)
            Dispatchers.resetMain()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `listing reference survives actual paging conversion and confirms exact file or folder`(directory: Boolean) =
        runBlocking {
            val name = " Story #1 + 100%.epub"
            val disk = entry(name, directory)
            createModel()
            val pager = model.beginLocalNovelPager()
            val row = load(pagingSource(pager)).single()

            model.toggleSelection(row)
            assertTrue(model.showDeleteLocalNovelsDialog())
            val selection = confirmation()
            assertEquals(LocalNovelEntryRef(name, directory), selection.targets.single().entry)
            assertEquals(name, selection.targets.single().manga.url)
            assertEquals(LocalNovelDeleteResult(deleted = 1), delete(selection))

            verify(exactly = 1) { disk.delete() }
            coVerify(exactly = 1) { library.removeFromLibrary(row.id) }
            verify(exactly = 0) { covers.deleteFromCache(any<Manga>(), any()) } // Local cover cleanup is a no-op.
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `kind replacement before or after dialog never rewrites the listed expected kind`(beforeDialog: Boolean) =
        runBlocking {
            entry("Story.epub", directory = true)
            createModel()
            val row = load(pagingSource(model.beginLocalNovelPager())).single()
            model.toggleSelection(row)
            var replacement: UniFile? = null
            if (beforeDialog) replacement = entry("Story.epub", directory = false)

            assertTrue(model.showDeleteLocalNovelsDialog())
            val selection = confirmation()
            assertTrue(selection.targets.single().entry.isDirectory)
            if (!beforeDialog) replacement = entry("Story.epub", directory = false)

            assertEquals(LocalNovelDeleteResult(failed = 1), delete(selection))
            val replacedFile = requireNotNull(replacement)
            verify(exactly = 0) { replacedFile.delete() }
            coVerify(exactly = 0) { update.await(any()) }
            coVerify(exactly = 0) { library.removeFromLibrary(any<Long>()) }
        }

    @Test
    fun `disappearing folder does not delete remaining same-stem file`() = runBlocking {
        entry("Story", directory = true)
        val sameStem = entry("Story.epub", directory = false)
        createModel()
        val row = load(pagingSource(model.beginLocalNovelPager())).single { it.url == "Story" }
        model.toggleSelection(row)
        assertTrue(model.showDeleteLocalNovelsDialog())
        val selection = confirmation()
        entries.remove("Story")

        assertEquals(LocalNovelDeleteResult(failed = 1), delete(selection))
        verify(exactly = 0) { sameStem.delete() }
        coVerify(exactly = 0) { update.await(any()) }
    }

    @Test
    fun `missing source listing metadata fails closed instead of re-listing at dialog time`() = runBlocking {
        val disk = entry("Story.epub", directory = false)
        createModel()
        val pager = model.beginLocalNovelPager()
        val page = MangasPage(
            listOf(
                SManga.create().apply {
                    url = "Story.epub"
                    title = "Story"
                },
            ),
            false,
        )
        val row = load(pagingSource(pager) { page }).single()
        model.toggleSelection(row)

        assertFalse(model.showDeleteLocalNovelsDialog())
        assertTrue(model.state.value.selection.isEmpty())
        assertNull(model.state.value.dialog)
        verify(exactly = 0) { disk.delete() }
    }

    @Test
    fun `paging invalidation and refresh of same pager clear selection and captured dialog`() = runBlocking {
        entry("Story.epub", directory = true)
        createModel()
        val pager = model.beginLocalNovelPager()
        val first = pagingSource(pager)
        val oldRow = load(first).single()
        model.toggleSelection(oldRow)
        assertTrue(model.showDeleteLocalNovelsDialog())
        val oldSelection = confirmation()

        first.invalidate()
        assertTrue(model.state.value.selection.isEmpty())
        assertNull(model.state.value.dialog)
        entry("Story.epub", directory = false)
        val newRow = load(pagingSource(pager)).single()

        assertEquals(LocalNovelDeleteResult(failed = 1), delete(oldSelection))
        model.toggleSelection(oldRow)
        assertFalse(model.showDeleteLocalNovelsDialog())
        verify(exactly = 0) { entries.getValue("Story.epub").delete() }
        assertEquals(newRow.url, oldRow.url)
    }

    @Test
    fun `new source instance without prior invalidation also clears a captured confirmation`() = runBlocking {
        entry("Story.epub", directory = false)
        createModel()
        val pager = model.beginLocalNovelPager()
        val row = load(pagingSource(pager)).single()
        model.toggleSelection(row)
        assertTrue(model.showDeleteLocalNovelsDialog())

        pagingSource(pager)
        assertTrue(model.state.value.selection.isEmpty())
        assertNull(model.state.value.dialog)
    }

    @Test
    fun `metadata handoff owns row identity even when repository reuses a database model`() = runBlocking {
        entry("Story.epub", directory = true)
        val shared = Manga.create().copy(
            id = 1,
            source = LocalNovelSource.ID,
            url = "Story.epub",
            favoriteAt = Instant.fromEpochMilliseconds(1L),
        )
        coEvery { repository.insertNetworkManga(any()) } returns listOf(shared)
        createModel()
        val pager = model.beginLocalNovelPager()
        val old = pagingSource(pager)
        val oldPage = old.load(
            PagingSource.LoadParams.Refresh(1L, 25, false),
        ) as PagingSource.LoadResult.Page<Long, Manga>
        entry("Story.epub", directory = false)
        val current = load(pagingSource(pager)).single()

        // A delayed transformation of the old page must not bind to the replacement's current metadata.
        val oldRow = model.observeManga(oldPage.data.single()).value
        model.toggleSelection(oldRow)
        assertFalse(model.showDeleteLocalNovelsDialog())
        assertEquals(current.url, oldRow.url)
        coVerify(exactly = 0) { update.await(any()) }
    }

    @Test
    fun `late callback from replaced source instance cannot overwrite current listing kind`() = runBlocking {
        entry("Story.epub", directory = true)
        createModel()
        val pager = model.beginLocalNovelPager()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = pagingSource(pager) {
            val page = source.getSearchManga(1, "", FilterList())
            entered.complete(Unit)
            release.await()
            page
        }
        val late = async(Dispatchers.Default) { load(old) }
        try {
            withTimeout(5_000) { entered.await() }
            entry("Story.epub", directory = false)
            val current = load(pagingSource(pager)).single()
            model.toggleSelection(current)
            assertTrue(model.showDeleteLocalNovelsDialog())
            val selection = confirmation()
            assertFalse(selection.targets.single().entry.isDirectory)

            release.complete(Unit)
            withTimeout(5_000) { late.await() }
            assertTrue(model.state.value.dialog is BrowseSourceViewModel.Dialog.ConfirmDeleteLocalNovels)
            assertEquals(LocalNovelDeleteResult(deleted = 1), delete(selection))
        } finally {
            release.complete(Unit)
            late.cancelAndJoin()
        }
    }

    @Test
    fun `old Pager factory cannot replace a newer Pager instance`() = runBlocking {
        val disk = entry("Story.epub", directory = false)
        createModel()
        val oldPager = model.beginLocalNovelPager()
        val currentPager = model.beginLocalNovelPager()
        val current = load(pagingSource(currentPager)).single()
        model.toggleSelection(current)
        assertTrue(model.showDeleteLocalNovelsDialog())
        val selection = confirmation()

        load(pagingSource(oldPager))

        assertEquals(LocalNovelDeleteResult(deleted = 1), delete(selection))
        verify(exactly = 1) { disk.delete() }
    }

    @Test
    fun `explicit row refresh invalidates selected generation before pager recreation`() = runBlocking {
        entry("Story.epub", directory = false)
        createModel()
        val row = load(pagingSource(model.beginLocalNovelPager())).single()
        model.toggleSelection(row)
        assertTrue(model.showDeleteLocalNovelsDialog())
        val selection = confirmation()

        model.refreshBrowseResults()

        assertTrue(model.state.value.selection.isEmpty())
        assertNull(model.state.value.dialog)
        assertEquals(LocalNovelDeleteResult(failed = 1), delete(selection))
        coVerify(exactly = 0) { update.await(any()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `null or ambiguous listing references cannot authorize deletion`(ambiguous: Boolean) = runBlocking {
        entry("Story.epub", directory = false)
        createModel()
        fun listed(entry: LocalNovelEntryRef?) = LocalNovelListedManga(
            entry,
            SManga.create().apply {
                url = "Story.epub"
                title = "Story"
            },
        )
        val rows = if (ambiguous) {
            listOf(listed(LocalNovelEntryRef("Story.epub", false)), listed(LocalNovelEntryRef("Story.epub", true)))
        } else {
            listOf(listed(null))
        }
        val page = MangasPage(rows, false)
        val row = load(pagingSource(model.beginLocalNovelPager()) { page }).single()
        model.toggleSelection(row)
        assertFalse(model.showDeleteLocalNovelsDialog())
        coVerify(exactly = 0) { update.await(any()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `unknown or inconsistent listed kind cannot gain authority from a later known entry`(bothKinds: Boolean) =
        runBlocking {
            val original = entry("Story.epub", directory = bothKinds, regularFile = bothKinds)
            val listed = source.getSearchManga(1, "", FilterList()).mangas.single() as LocalNovelListedManga
            createModel()
            val presenter = presenter()
            val collection = collectBrowse(presenter)
            try {
                val row = awaitRow(presenter)
                val replacement = entry("Story.epub", directory = bothKinds)
                model.toggleSelection(row)

                assertFalse(model.showDeleteLocalNovelsDialog())
                assertNull(listed.entry)
                assertTrue(model.state.value.selection.isEmpty())
                assertNull(model.state.value.dialog)
                verify(exactly = 0) { original.delete() }
                verify(exactly = 0) { replacement.delete() }
                coVerify(exactly = 0) { update.await(any()) }
                coVerify(exactly = 0) { library.removeFromLibrary(any<Long>()) }
            } finally {
                collection.cancelAndJoin()
            }
        }

    @ParameterizedTest
    @ValueSource(strings = ["query", "popular", "latest", "page", "range", "apply", "preset", "genre"])
    fun `identical browse actions replace revoked authority through the production Pager`(
        action: String,
    ) = runBlocking {
        val disk = entry("Story.epub", directory = false)
        every { disk.lastModified() } returns System.currentTimeMillis()
        createModel()
        model.saveFilterPreset("Current", setAsDefault = false, includeSearchText = false)
        val presetId = model.filterPresets.value.single().id
        val submit = {
            when (action) {
                "query" -> model.search("Story")
                "popular" -> model.setListing(BrowseSourceViewModel.Listing.Popular)
                "latest" -> model.setListing(BrowseSourceViewModel.Listing.Latest)
                "page" -> model.jumpToPage(1)
                "range" -> model.loadPageRange(1, 1)
                "apply" -> model.applyFilters()
                "preset" -> model.applyFilterPreset(presetId)
                "genre" -> model.searchGenre("Story")
                else -> error("Unknown test action")
            }
        }
        submit()
        val presenter = presenter()
        val pagerEmissions = AtomicInteger()
        val pagerLimit = AtomicInteger(2) // The initial empty flow and the first actual Pager.
        val collection = collectBrowse(presenter) {
            assertTrue(pagerEmissions.incrementAndGet() <= pagerLimit.get(), "Pager replacement must stay bounded")
        }
        try {
            val oldRow = awaitRow(presenter)
            val beforeRepeat = pagerEmissions.get()
            pagerLimit.set(beforeRepeat + 1)
            model.toggleSelection(oldRow)
            assertTrue(model.showDeleteLocalNovelsDialog())
            val oldSelection = confirmation()

            submit()

            assertTrue(model.state.value.selection.isEmpty())
            assertNull(model.state.value.dialog)
            val row = awaitRow(presenter, previous = oldRow)
            yield()
            assertEquals(beforeRepeat + 1, pagerEmissions.get())
            assertEquals(oldRow.url, row.url)
            assertEquals(LocalNovelDeleteResult(failed = 1), delete(oldSelection))
            model.toggleSelection(row)
            assertTrue(model.showDeleteLocalNovelsDialog())
            assertEquals(LocalNovelEntryRef("Story.epub", false), confirmation().targets.single().entry)
            pagerLimit.incrementAndGet() // Completed deletion deliberately requests one further refresh.
            assertEquals(LocalNovelDeleteResult(deleted = 1), delete(confirmation()))
            verify(exactly = 1) { disk.delete() }
            coVerify(exactly = 1) { update.await(any()) }
            coVerify(exactly = 1) { library.removeFromLibrary(row.id) }
        } finally {
            collection.cancelAndJoin()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `Browse reports disk-deleted partial outcome without cache success after DB false or throw`(throws: Boolean) =
        runBlocking {
            val disk = entry("Story.epub", directory = false)
            createModel()
            val row = load(pagingSource(model.beginLocalNovelPager())).single()
            model.toggleSelection(row)
            assertTrue(model.showDeleteLocalNovelsDialog())
            val selection = confirmation()
            coEvery { update.await(any()) } coAnswers {
                if (throws) throw IOException("private provider path") else false
            }

            assertEquals(LocalNovelDeleteResult(cleanupFailed = 1), delete(selection))

            verify(exactly = 1) { disk.delete() }
            coVerify(exactly = 0) { library.removeFromLibrary(any<Long>()) }
            verify(exactly = 0) { covers.deleteFromCache(any<Manga>(), any()) }
        }

    @Test
    fun `invertSelection toggles visible local rows and keeps delete authority`() = runBlocking {
        val first = entry("First.epub", directory = false)
        val second = entry("Second.epub", directory = false)
        createModel()
        val rows = load(pagingSource(model.beginLocalNovelPager()))
        model.toggleSelectionMode()
        model.toggleSelection(rows.first())

        model.invertSelection(rows)
        withTimeout(5_000) {
            model.state.first { it.selection.size == 1 && it.selection.single().url == "Second.epub" }
        }

        assertTrue(model.showDeleteLocalNovelsDialog())
        assertEquals(LocalNovelDeleteResult(deleted = 1), delete(confirmation()))
        verify(exactly = 0) { first.delete() }
        verify(exactly = 1) { second.delete() }
    }

    private suspend fun createModel() {
        val preferences = InMemoryPreferenceStore()
        val sourcePreferences = SourcePreferences(preferences)
        val sourceManager = mockk<SourceManager> {
            every { getOrStub(LocalNovelSource.ID) } returns source
            every { get(LocalNovelSource.ID) } returns source
        }
        model = BrowseSourceViewModel(
            sourceId = LocalNovelSource.ID,
            listingQuery = "",
            sourceManager = sourceManager,
            sourcePreferences = sourcePreferences,
            libraryPreferences = LibraryPreferences(preferences),
            coverCache = covers,
            getRemoteManga = GetRemoteManga(SourceRepositoryImpl(sourceManager, mockk())),
            getDuplicateLibraryManga = mockk(),
            getCategories = mockk<GetCategories> { every { subscribe() } returns flowOf(emptyList()) },
            setMangaCategories = mockk(),
            setMangaDefaultChapterFlags = mockk(),
            getManga = getManga,
            getFavorites = mockk(),
            getLibraryManga = library,
            updateManga = update,
            getIncognitoState = mockk<GetIncognitoState> { every { await(LocalNovelSource.ID) } returns true },
            manageFilterPresets = ManageFilterPresets(sourcePreferences),
            translationEngineManager = mockk(),
            translationPreferences = TranslationPreferences(preferences),
        )
        withTimeout(5_000) { model.state.first { it.filtersInitialized } }
    }

    private fun presenter() = object : PagingDataPresenter<StateFlow<Manga>>(Dispatchers.Main) {
        override suspend fun presentPagingDataEvent(event: PagingDataEvent<StateFlow<Manga>>) = Unit
    }

    private fun CoroutineScope.collectBrowse(
        presenter: PagingDataPresenter<StateFlow<Manga>>,
        onPager: () -> Unit = {},
    ): Job =
        launch(Dispatchers.Main) {
            model.mangaPagerFlowFlow.collectLatest { flow ->
                onPager()
                flow.collectLatest { presenter.collectFrom(it) }
            }
        }

    private suspend fun awaitRow(presenter: PagingDataPresenter<StateFlow<Manga>>, previous: Manga? = null): Manga =
        requireNotNull(
            withTimeout(5_000) {
                callbackFlow<Manga?> {
                    val listener: () -> Unit = { trySend(presenter.snapshot().items.singleOrNull()?.value) }
                    presenter.addOnPagesUpdatedListener(listener)
                    listener()
                    awaitClose { presenter.removeOnPagesUpdatedListener(listener) }
                }.first { it != null && it !== previous }
            },
        )

    private fun pagingSource(
        pager: Any?,
        request: suspend () -> MangasPage = { source.getSearchManga(1, "", FilterList()) },
    ): BaseSourcePagingSource {
        val paging = object : BaseSourcePagingSource(source, networkToLocal) {
            override suspend fun requestNextPage(currentPage: Int): MangasPage = request()
        }
        assertTrue(model.prepareLocalNovelPagingSource(paging, pager) === paging)
        return paging
    }

    private suspend fun load(paging: BaseSourcePagingSource): List<Manga> {
        val result = paging.load(PagingSource.LoadParams.Refresh(1L, 25, false))
        assertTrue(result is PagingSource.LoadResult.Page<Long, Manga>)
        return (result as PagingSource.LoadResult.Page<Long, Manga>).data.map { model.observeManga(it).value }
    }

    private fun confirmation(): LocalNovelDeleteSelection {
        val dialog = model.state.value.dialog as? BrowseSourceViewModel.Dialog.ConfirmDeleteLocalNovels
        assertNotNull(dialog)
        return requireNotNull(dialog).selection
    }

    private suspend fun delete(selection: LocalNovelDeleteSelection): LocalNovelDeleteResult {
        val result = CompletableDeferred<LocalNovelDeleteResult>()
        model.deleteLocalNovels(selection) { result.complete(it) }?.join()
        return withTimeout(5_000) { result.await() }
    }

    private fun entry(rawName: String, directory: Boolean, regularFile: Boolean = !directory): UniFile {
        val file = mockk<UniFile> {
            every { name } returns rawName
            every { isDirectory } returns directory
            every { isFile } returns regularFile
            every { lastModified() } returns 1L
            every { delete() } answers {
                entries.remove(rawName)
                true
            }
        }
        entries[rawName] = file
        return file
    }
}
