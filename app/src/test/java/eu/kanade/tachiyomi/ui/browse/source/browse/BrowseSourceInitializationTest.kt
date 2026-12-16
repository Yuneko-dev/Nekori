package eu.kanade.tachiyomi.ui.browse.source.browse

import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.interactor.ManageFilterPresets
import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.domain.source.model.FilterPresetList
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Dialog
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Listing
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.State
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.service.TranslationPreferences
import java.util.concurrent.atomic.AtomicBoolean

class BrowseSourceInitializationTest {
    private val entered = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private val definitionsAvailable = AtomicBoolean()
    private val store = InMemoryPreferenceStore()
    private val preferences = SourcePreferences(store)
    private var model: BrowseSourceViewModel? = null

    private val queryValues = Values("fantasy", "Open", listOf("magic", "school"))
    private val filterOnlyValues = Values("mystery", "Complete", listOf("detective"))
    private val latestValues = Values("adventure", "Any", listOf("journey"))
    private val defaultValues = Values("default genre", "Open", listOf("default tag"))
    private val sourceValues = Values("", "Any", emptyList())

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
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

    private fun filters(values: Values = sourceValues): FilterList = FilterList(
        object : Filter.Text("Genre", values.genre) {},
        object : Filter.Select<String>(
            "Status",
            arrayOf("Any", "Open", "Complete"),
            listOf("Any", "Open", "Complete").indexOf(values.status),
        ) {},
        object : Filter.MultiText("Tags", values.tags) {},
    )

    private fun preset(id: Long, values: Values, isDefault: Boolean = false) = FilterPreset(
        id = id,
        sourceId = 42,
        name = "preset-$id",
        filterState = ManageFilterPresets.serializeFilters(filters(values)),
        isDefault = isDefault,
    )

    private suspend fun createModel(
        autoDefault: Boolean = false,
        emptyDefinitions: Boolean = false,
        cachedDefinitions: Boolean = false,
        query: String = "",
    ): BrowseSourceViewModel {
        preferences.filterPresets(42).set(
            FilterPresetList(
                listOf(
                    preset(10, queryValues),
                    preset(20, filterOnlyValues),
                    preset(30, latestValues),
                    preset(40, defaultValues, isDefault = autoDefault),
                ),
            ),
        )
        preferences.filterPresetQueries(42).set(mapOf(10L to "dragon", 30L to "phoenix"))
        definitionsAvailable.set(cachedDefinitions)
        fun definitions() = if (emptyDefinitions) FilterList() else filters()
        // Preserve the historical FilterList hydration/replay contract for the non-JS path.
        // Canonical JS initialization has its own value-map/session tests, never a live widget mirror.
        val source = mockk<CatalogueSource>(relaxed = true)
        val firstLookup = AtomicBoolean(true)
        every { source.id } returns 42L
        every { source.getFilterList() } answers {
            if (firstLookup.compareAndSet(true, false)) {
                entered.complete(Unit)
                runBlocking { release.await() }
                definitionsAvailable.set(true)
                return@answers definitions()
            }
            if (definitionsAvailable.get()) definitions() else FilterList()
        }
        val sources = mockk<SourceManager> { every { getOrStub(42) } returns source }
        val categories = mockk<GetCategories> { every { subscribe() } returns flowOf(emptyList()) }
        val incognito = mockk<GetIncognitoState> { every { await(42) } returns true }
        val vm = BrowseSourceViewModel(
            sourceId = 42,
            listingQuery = query,
            sourceManager = sources,
            sourcePreferences = preferences,
            libraryPreferences = LibraryPreferences(store),
            coverCache = mockk(),
            getRemoteManga = mockk(),
            getDuplicateLibraryManga = mockk(),
            getCategories = categories,
            setMangaCategories = mockk(),
            setMangaDefaultChapterFlags = mockk(),
            getManga = mockk(),
            getFavorites = mockk(),
            getLibraryManga = mockk(),
            updateManga = mockk(),
            getIncognitoState = incognito,
            manageFilterPresets = ManageFilterPresets(preferences),
            translationEngineManager = mockk(),
            translationPreferences = TranslationPreferences(store),
            inheritedSessionId = null,
            workflowSessions = mockk(relaxed = true),
            mangaRepository = mockk(),
            networkToLocalManga = mockk(),
        ).also { model = it }
        withTimeout(5_000) { entered.await() }
        assertFalse(vm.state.value.filtersInitialized)
        return vm
    }

    private suspend fun initialize(vm: BrowseSourceViewModel): State {
        release.complete(Unit)
        return withTimeout(5_000) { vm.state.first { it.filtersInitialized } }
    }

    private fun assertFilters(expected: Values, actual: FilterList) {
        assertEquals(3, actual.size)
        assertEquals(expected.genre, (actual.single { it.name == "Genre" } as Filter.Text).state)
        val status = actual.single { it.name == "Status" } as Filter.Select<*>
        assertEquals(expected.status, status.values[status.state])
        assertEquals(expected.tags, (actual.single { it.name == "Tags" } as Filter.MultiText).state)
    }

    private fun assertActive(
        state: State,
        query: String,
        presetId: Long?,
        owner: String?,
        values: Values,
    ) {
        val listing = state.listing as Listing.Search
        assertEquals(query, listing.query)
        assertEquals(presetId, listing.filterPresetId)
        assertEquals(owner, state.appliedPresetQuery)
        assertSame(state.filters, listing.filters)
        assertFilters(values, state.filters)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `late init preserves query ownership for Reset and filter-only actions`(filterOnly: Boolean) = runBlocking {
        val vm = createModel()
        vm.applyFilterPreset(10)
        assertEquals("dragon", vm.state.value.listing.query)
        assertEquals("dragon", vm.state.value.appliedPresetQuery)
        assertEquals(10L, (vm.state.value.listing as Listing.Search).filterPresetId)
        assertTrue(vm.state.value.filters.isEmpty()) // Accepted before definitions are available.

        assertActive(initialize(vm), "dragon", 10, "dragon", queryValues)
        assertFilters(queryValues, vm.state.value.pendingFilters)
        if (filterOnly) {
            vm.applyFilterPreset(20)
        } else {
            vm.openFilterDialog()
            vm.resetFilters()
            vm.applyFilters()
        }
        assertActive(
            vm.state.value,
            "",
            if (filterOnly) 20 else null,
            null,
            if (filterOnly) filterOnlyValues else sourceValues,
        )
        assertNull(vm.state.value.pendingPreset)
    }

    @Test
    fun `initial default applies normally without submitting a saved query`() = runBlocking {
        val vm = createModel(autoDefault = true)
        preferences.filterPresetQueries(42).set(preferences.filterPresetQueries(42).get() + (40L to "not a search"))
        // Refresh the UI preset list as a real settings change would, before initialization completes.
        vm.openPresetSheet()
        val state = initialize(vm)
        assertActive(state, "", 40, null, defaultValues)
        assertEquals("", state.toolbarQuery)
        assertFilters(defaultValues, state.pendingFilters)
        assertEquals(Dialog.FilterPresets, state.dialog)
    }

    @Test
    fun `default selection changed during initialization supplies the initial filters`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.setDefaultFilterPreset(20)

        val state = initialize(vm)
        assertActive(state, "", 20, null, filterOnlyValues)
        assertFilters(filterOnlyValues, state.pendingFilters)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `accepted early chip overrides the default with its real filter values`(filterOnly: Boolean) = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.applyFilterPreset(if (filterOnly) 20 else 10)
        val state = initialize(vm)
        assertActive(
            state,
            if (filterOnly) "" else "dragon",
            if (filterOnly) 20 else 10,
            if (filterOnly) null else "dragon",
            if (filterOnly) filterOnlyValues else queryValues,
        )
        assertFilters(if (filterOnly) filterOnlyValues else queryValues, state.pendingFilters)
        assertNull(state.pendingPreset)
    }

    @Test
    fun `latest early preset wins without losing a later toolbar draft`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.applyFilterPreset(10)
        vm.applyFilterPreset(20)
        vm.applyFilterPreset(30)
        vm.applyFilterPreset(999) // An unknown preset must not replace the accepted intent.
        vm.setToolbarQuery("unsent text")
        vm.toggleSelectionMode()

        val state = initialize(vm)
        assertActive(state, "phoenix", 30, "phoenix", latestValues)
        assertEquals("unsent text", state.toolbarQuery)
        assertEquals("phoenix", state.pendingQuery)
        assertTrue(state.selectionMode)
    }

    @Test
    fun `manual identical submission stays user owned across init and Reset`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.applyFilterPreset(10)
        vm.search("dragon")
        vm.setToolbarQuery("unsubmitted")

        val state = initialize(vm)
        assertActive(state, "dragon", 10, null, queryValues)
        assertEquals("unsubmitted", state.toolbarQuery)
        vm.openFilterDialog()
        vm.resetFilters()
        vm.applyFilters()
        assertActive(vm.state.value, "dragon", null, null, sourceValues)
    }

    @Test
    fun `early filter-only selection clears the earlier preset query after hydration`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.applyFilterPreset(10)
        vm.applyFilterPreset(20)

        assertActive(initialize(vm), "", 20, null, filterOnlyValues)
        assertEquals("", vm.state.value.toolbarQuery)
        assertNull(vm.state.value.pendingPreset)
    }

    @Test
    fun `typing during init preserves the draft while default filters hydrate`() = runBlocking {
        val vm = createModel(autoDefault = true, query = "committed")
        vm.setToolbarQuery("draft only")

        val state = initialize(vm)
        assertActive(state, "committed", 40, null, defaultValues)
        assertEquals("draft only", state.toolbarQuery)
        assertEquals("committed", state.pendingQuery)
    }

    @Test
    fun `staged early presets hydrate their original Cancel snapshot without applying them`() = runBlocking {
        val vm = createModel(autoDefault = true, query = "committed")
        vm.setToolbarQuery("original draft")
        vm.openFilterDialog()
        vm.loadFilterPreset(10)
        vm.loadFilterPreset(30)

        val state = initialize(vm)
        assertActive(state, "committed", 40, null, defaultValues)
        assertEquals(Dialog.Filter, state.dialog)
        assertEquals("phoenix", state.toolbarQuery)
        assertEquals("phoenix", state.pendingQuery)
        assertEquals(30L, state.pendingPreset?.presetId)
        assertEquals("original draft", state.pendingPreset?.previousToolbarQuery)
        assertFilters(latestValues, state.pendingFilters)
        assertFilters(defaultValues, state.pendingPreset!!.previousFilters)

        vm.dismissFilterDialog()
        assertActive(vm.state.value, "committed", 40, null, defaultValues)
        assertEquals("original draft", vm.state.value.toolbarQuery)
        assertFilters(defaultValues, vm.state.value.pendingFilters)
        assertNull(vm.state.value.pendingPreset)
        assertNull(vm.state.value.dialog)
    }

    @Test
    fun `Apply before init commits the staged preset with hydrated values`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.openFilterDialog()
        vm.loadFilterPreset(10)
        vm.applyFilters()

        val state = initialize(vm)
        assertActive(state, "dragon", 10, "dragon", queryValues)
        assertFilters(queryValues, state.pendingFilters)
        assertNull(state.pendingPreset)
        assertNull(state.dialog)
    }

    @Test
    fun `Cancel before init does not replay a discarded preset into active state`() = runBlocking {
        val vm = createModel(autoDefault = true, query = "committed")
        vm.setToolbarQuery("original draft")
        vm.openFilterDialog()
        vm.loadFilterPreset(10)
        vm.dismissFilterDialog()

        val state = initialize(vm)
        assertActive(state, "committed", 40, null, defaultValues)
        assertEquals("original draft", state.toolbarQuery)
        assertFilters(defaultValues, state.pendingFilters)
        assertNull(state.pendingPreset)
        assertNull(state.dialog)
    }

    @Test
    fun `early Reset preserves the active owner and Cancel restores its filters`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.applyFilterPreset(10)
        vm.openFilterDialog()
        vm.loadFilterPreset(30)
        vm.resetFilters()

        val state = initialize(vm)
        assertActive(state, "dragon", 10, "dragon", queryValues)
        assertTrue(state.pendingPreset?.dropsQuery == true)
        assertNull(state.pendingQuery)
        assertFilters(sourceValues, state.pendingFilters)
        assertFilters(queryValues, state.pendingPreset!!.previousFilters)

        vm.dismissFilterDialog()
        assertActive(vm.state.value, "dragon", 10, "dragon", queryValues)
        assertEquals("dragon", vm.state.value.toolbarQuery)
        assertFilters(queryValues, vm.state.value.pendingFilters)
        vm.resetFilters()
        vm.applyFilters()
        assertActive(vm.state.value, "", null, null, sourceValues)
    }

    @Test
    fun `edited pending filters survive init and staged preset Cancel`() = runBlocking {
        val vm = createModel(autoDefault = true, cachedDefinitions = true)
        val edited = Values("edited genre", "Complete", listOf("typed", "tags"))
        vm.openFilterDialog()
        vm.setFilters(filters(edited))
        vm.loadFilterPreset(10)

        val state = initialize(vm)
        assertActive(state, "", 40, null, defaultValues)
        assertFilters(queryValues, state.pendingFilters)
        assertFilters(edited, state.pendingPreset!!.previousFilters)
        vm.dismissFilterDialog()
        assertFilters(edited, vm.state.value.pendingFilters)
        vm.applyFilters()
        assertActive(vm.state.value, "", null, null, edited)
    }

    @Test
    fun `new explicit search supersedes an early preset with its own filter snapshot`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.applyFilterPreset(10)
        vm.search("user query", filters(filterOnlyValues), filterPresetId = 20)

        assertActive(initialize(vm), "user query", 20, null, filterOnlyValues)
    }

    @Test
    fun `early genre intent resolves against hydrated definitions instead of becoming a text query`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.applyFilterPreset(10)
        vm.searchGenre("Complete")
        assertEquals("Complete", vm.state.value.listing.query)

        val state = initialize(vm)
        assertNull(state.listing.query)
        assertNull((state.listing as Listing.Search).filterPresetId)
        assertNull(state.appliedPresetQuery)
        assertNull(state.toolbarQuery)
        assertFilters(sourceValues.copy(status = "Complete"), state.filters)
    }

    @Test
    fun `early Popular selection is not replaced by the initial default`() = runBlocking {
        val vm = createModel(autoDefault = true)
        vm.applyFilterPreset(10)
        vm.resetFilters()
        vm.setListing(Listing.Popular)

        val state = initialize(vm)
        assertSame(Listing.Popular, state.listing)
        assertNull(state.appliedPresetQuery)
        assertNull(state.pendingPreset)
        assertNull(state.toolbarQuery)
        assertFilters(sourceValues, state.pendingFilters)
    }

    @Test
    fun `empty filter definitions complete initialization and keep early query ownership`() = runBlocking {
        val vm = createModel(emptyDefinitions = true)
        vm.applyFilterPreset(10)

        val state = initialize(vm)
        assertTrue(state.filtersInitialized)
        assertTrue(state.filters.isEmpty())
        assertTrue(state.pendingFilters.isEmpty())
        assertEquals("dragon", state.listing.query)
        assertEquals("dragon", state.appliedPresetQuery)
        assertNotNull((state.listing as Listing.Search).filterPresetId)
        vm.resetFilters()
        vm.applyFilters()
        assertEquals("", vm.state.value.listing.query)
        assertNull(vm.state.value.appliedPresetQuery)
        vm.applyFilterPreset(30)
        assertTrue(vm.state.value.filtersInitialized)
        assertEquals("phoenix", vm.state.value.listing.query)
        assertEquals(30L, (vm.state.value.listing as Listing.Search).filterPresetId)
    }

    private data class Values(val genre: String, val status: String, val tags: List<String>)
}
