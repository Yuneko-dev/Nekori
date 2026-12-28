package eu.kanade.tachiyomi.ui.browse.source.browse

import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.interactor.ManageFilterPresets
import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.domain.source.model.FilterPresetList
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.domain.source.CanonicalPluginPresets
import mihon.source.model.CanonicalPluginMapper
import mihon.source.model.PluginHomepage
import mihon.source.model.PluginHomepageAction
import mihon.source.model.PluginHomepageEntry
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.PluginPendingText
import mihon.source.model.SubmittedPluginListing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.service.TranslationPreferences
import java.util.concurrent.TimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class PluginBrowseInitializationTest {
    // The view model calls real Dispatchers.IO. Virtual test time can elapse
    // before that dispatcher returns, even when the request completed normally.
    private suspend fun <T> awaitIo(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        withTimeout(5_000) { block() }
    }

    private val inputs = CanonicalPluginMapper.decodeInputs(
        """{"definitions":[{"type":"text","key":"raw/#","label":"Query","defaultValue":""}],"values":{"raw/#":""}}""",
        PluginInputSchemaKind.FILTER,
    )

    // InMemoryPreferenceStore.changes() only emits once; mirror AndroidPreferenceStore reactivity for string sets.
    private class ReactivePreferenceStore(
        private val delegate: InMemoryPreferenceStore = InMemoryPreferenceStore(),
    ) : PreferenceStore by delegate {
        private val stringSetFlows = mutableMapOf<String, MutableStateFlow<Set<String>>>()

        override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> {
            val backing = delegate.getStringSet(key, defaultValue)
            val flow = stringSetFlows.getOrPut(key) { MutableStateFlow(backing.get()) }
            return object : Preference<Set<String>> by backing {
                override fun set(value: Set<String>) {
                    backing.set(value)
                    flow.value = value
                }

                override fun delete() {
                    backing.delete()
                    flow.value = defaultValue
                }

                override fun changes(): Flow<Set<String>> = flow
            }
        }
    }

    private val store = ReactivePreferenceStore()
    private val preferences = SourcePreferences(store)
    private val source = mockk<JsSource>(relaxed = true)

    private fun model(listingQuery: String? = null): BrowseSourceViewModel {
        val sessions = mockk<PluginWorkflowSessions>()
        val lease = mockk<PluginWorkflowSessions.Lease>(relaxed = true)
        every { source.id } returns 42L
        every { source.contextStamp("workflow") } returns 1L
        every { lease.source } returns source
        every { lease.sessionId } returns "workflow"
        coEvery { sessions.acquire(source, null) } returns lease
        return BrowseSourceViewModel(
            sourceId = 42, listingQuery = listingQuery,
            sourceManager = mockk<SourceManager> { every { getOrStub(42) } returns source },
            sourcePreferences = preferences, libraryPreferences = LibraryPreferences(store),
            coverCache = mockk(), getRemoteManga = mockk(), getDuplicateLibraryManga = mockk(),
            getCategories = mockk<GetCategories> { every { subscribe() } returns flowOf(emptyList()) },
            setMangaCategories = mockk(), setMangaDefaultChapterFlags = mockk(), getManga = mockk(),
            getFavorites = mockk(), getLibraryManga = mockk(), updateManga = mockk(),
            getIncognitoState = mockk<GetIncognitoState> { every { await(42) } returns true },
            manageFilterPresets = ManageFilterPresets(preferences), translationEngineManager = mockk(),
            translationPreferences = TranslationPreferences(store),
            inheritedSessionId = null,
            workflowSessions = sessions,
            mangaRepository = mockk(),
            networkToLocalManga = mockk(),
        )
    }

    @Test
    fun `incoming keyword uses canonical toolbar state and typing waits for explicit search`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        coEvery { source.readHomepage("workflow") } returns
            PluginHomepage(persistentListOf(PluginHomepageEntry.Popular))
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
        val model = model(listingQuery = "migration title")
        try {
            val loaded = awaitIo { model.state.first { it.pluginInputsReady } }
            val initialRequest = SubmittedPluginListing.Search("migration title")
            assertEquals(initialRequest, loaded.pluginBrowse!!.request)
            assertEquals("migration title", loaded.displayedToolbarQuery)
            assertNull(loaded.toolbarQuery, "JS toolbar text belongs to canonical plugin state")
            model.setToolbarQuery("edited title")
            val edited = model.state.value
            assertEquals("edited title", edited.displayedToolbarQuery)
            assertEquals("migration title", edited.pluginBrowse!!.committedQuery)
            assertEquals(initialRequest, edited.pluginBrowse!!.request)
            model.search(edited.displayedToolbarQuery)
            assertEquals(SubmittedPluginListing.Search("edited title"), model.state.value.pluginBrowse!!.request)
            assertEquals("edited title", model.state.value.displayedToolbarQuery)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `incoming keyword remains committed while filter drafts exclude unsubmitted toolbar text`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        coEvery { source.readHomepage("workflow") } returns PluginHomepage(persistentListOf())
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
        val model = model(listingQuery = "migration title")
        try {
            awaitIo { model.state.first { it.pluginInputsReady } }
            model.setToolbarQuery("unsent title")
            model.openFilterDialog()
            model.updatePluginDraft("raw/#", PluginInputValue.StringValue("selected"))
            val draft = model.state.value
            assertEquals("unsent title", draft.displayedToolbarQuery)
            assertEquals("migration title", draft.pendingQuery)
            assertEquals(SubmittedPluginListing.Search("migration title"), draft.pluginBrowse!!.request)
            assertEquals(PluginInputValue.StringValue("selected"), draft.pluginBrowse!!.draftValues["raw/#"])

            model.applyFilters()
            val applied = model.state.value
            assertNull(applied.dialog)
            assertEquals(
                SubmittedPluginListing.Search(
                    "migration title",
                    inputs.values.put("raw/#", PluginInputValue.StringValue("selected")),
                ),
                applied.pluginBrowse!!.request,
            )
            assertEquals("migration title", applied.displayedToolbarQuery)
            assertTrue(applied.filters.isEmpty() && applied.pendingFilters.isEmpty())
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `retry after initial homepage failure restores incoming keyword and canonical toolbar`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val homepage = PluginHomepage(persistentListOf(PluginHomepageEntry.Popular))
        var attempts = 0
        coEvery { source.readHomepage("workflow") } coAnswers {
            if (++attempts == 1) throw TimeoutException("transient homepage failure")
            homepage
        }
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
        val model = model(listingQuery = "migration title")
        try {
            val failed = awaitIo { model.state.first { it.pluginLoadError } }
            assertFalse(failed.pluginLoading)
            assertNull(failed.pluginBrowse)
            assertEquals("migration title", failed.listing.query)

            model.reloadPluginInputs(retryFilters = true)
            val recovered = awaitIo { model.state.first { it.pluginInputsReady } }
            assertFalse(recovered.pluginLoadError || recovered.pluginFilterError)
            assertEquals(SubmittedPluginListing.Search("migration title"), recovered.pluginBrowse!!.request)
            assertEquals("migration title", recovered.displayedToolbarQuery)
            coVerify(exactly = 2) { source.readHomepage("workflow") }
            coVerify(exactly = 1) { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") }
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `unfinished filter text survives the preset sheet and cannot be applied or saved`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val form = CanonicalPluginMapper.decodeInputs(
            """{"definitions":[{"type":"number","key":"n","label":"Number","defaultValue":3},
               {"type":"multitext","key":"tags","label":"Tags","defaultValue":[]}],
               "values":{"n":3,"tags":[]}}""",
            PluginInputSchemaKind.FILTER,
        )
        coEvery { source.readHomepage("workflow") } returns PluginHomepage(persistentListOf())
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns form
        val model = model()
        try {
            awaitIo { model.state.first { it.pluginInputsReady } }
            model.openFilterDialog()
            model.setPluginUncommittedText("n", PluginPendingText("-"))
            model.setPluginUncommittedText("tags", PluginPendingText("unfinished"))
            model.openPresetSheet()
            model.closePresetSheet()
            model.applyFilters()
            model.saveFilterPreset("not valid", false, false)
            assertEquals(BrowseSourceViewModel.Dialog.Filter, model.state.value.dialog)
            assertEquals(
                mapOf("n" to PluginPendingText("-"), "tags" to PluginPendingText("unfinished")),
                model.state.value.pluginUncommittedText,
            )
            assertTrue(ManageFilterPresets(preferences).getPresets(42).presets.isEmpty())
            model.resetFilters()
            assertTrue(model.state.value.pluginUncommittedText.isEmpty())
            model.updatePluginDraft("tags", PluginInputValue.StringList(persistentListOf("confirmed")))
            model.applyFilters()
            assertNull(model.state.value.dialog)
            val submitted = model.state.value.pluginBrowse!!.request as SubmittedPluginListing.Search
            assertEquals("", submitted.query)
            assertEquals(PluginInputValue.NumberValue(3.0), submitted.filters?.get("n"))
            assertEquals(PluginInputValue.StringList(persistentListOf("confirmed")), submitted.filters?.get("tags"))
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `slow or failed filters allow homepage and keyword search and retry preserves the request`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val release = CompletableDeferred<Unit>()
        val retry = CompletableDeferred<Unit>()
        val homepage = PluginHomepage(persistentListOf(PluginHomepageEntry.Popular))
        coEvery { source.readHomepage("workflow") } returns homepage
        var reads = 0
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } coAnswers {
            if (++reads == 1) {
                release.await()
                throw TimeoutException()
            }
            retry.await()
            inputs
        }
        val model = model()
        try {
            val early = awaitIo { model.state.first { it.pluginBrowse != null } }
            assertFalse(early.pluginLoading)
            assertTrue(early.pluginFiltersLoading)
            assertFalse(early.filtersInitialized)
            assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Popular), early.pluginBrowse!!.request)
            model.search("book")
            val request = SubmittedPluginListing.Search("book")
            assertEquals(request, model.state.value.pluginBrowse!!.request)
            release.complete(Unit)
            val failed = awaitIo { model.state.first { it.pluginFilterError } }
            assertFalse(failed.pluginLoadError || failed.blockedByPluginFilters || failed.pluginFiltersLoading)
            assertEquals(request, failed.pluginBrowse!!.request)
            assertEquals(homepage, failed.pluginBrowse!!.homepage)
            model.reloadPluginInputs(retryFilters = true)
            val pending = model.state.value
            assertTrue(pending.pluginFiltersLoading)
            assertFalse(pending.pluginLoading || pending.pluginFilterError)
            assertEquals(request, pending.pluginBrowse!!.request)
            model.search("other")
            retry.complete(Unit)
            val recovered = awaitIo { model.state.first { !it.pluginFiltersLoading } }
            assertFalse(recovered.pluginFilterError)
            assertEquals(inputs, recovered.pluginBrowse!!.inputs)
            assertEquals(SubmittedPluginListing.Search("other"), recovered.pluginBrowse!!.request)
            coVerify(exactly = 1) { source.readHomepage("workflow") }
            coVerify(exactly = 2) { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") }
        } finally {
            release.complete(Unit)
            retry.complete(Unit)
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `cancelled filter read allows retry and changed context reloads the homepage`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val changed = PluginHomepage(persistentListOf(PluginHomepageEntry.Latest))
        coEvery { source.readHomepage("workflow") } returns
            PluginHomepage(persistentListOf(PluginHomepageEntry.Popular))
        val empty = CanonicalPluginMapper.decodeInputs(
            """{"definitions":[],"values":{}}""",
            PluginInputSchemaKind.FILTER,
        )
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } throws
            CancellationException("Plugin activation")
        val model = model()
        try {
            val failed = awaitIo { model.state.first { it.pluginFilterError } }
            assertFalse(failed.pluginFiltersLoading)
            every { source.contextStamp("workflow") } returns 2L
            coEvery { source.readHomepage("workflow") } returns changed
            coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns empty
            model.reloadPluginInputs(retryFilters = true)
            val recovered = awaitIo { model.state.first { it.filtersInitialized } }
            assertFalse(recovered.pluginFiltersLoading || recovered.pluginLoadError || recovered.pluginFilterError)
            assertEquals(changed, recovered.pluginBrowse!!.homepage)
            assertEquals(empty, recovered.pluginBrowse!!.inputs)
            coVerify(exactly = 2) { source.readHomepage("workflow") }
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `filter refresh failure never widens an explicit search until the user submits a new keyword`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        coEvery { source.readHomepage("workflow") } returns PluginHomepage(persistentListOf())
        var reads = 0
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } coAnswers {
            if (++reads > 1) error("filter schema unavailable")
            inputs
        }
        val model = model()
        try {
            awaitIo { model.state.first { it.filtersInitialized } }
            model.openFilterDialog()
            model.updatePluginDraft("raw/#", PluginInputValue.StringValue("selected"))
            model.applyFilters()
            val filtered = SubmittedPluginListing.Search(
                "",
                inputs.values.put("raw/#", PluginInputValue.StringValue("selected")),
            )
            assertEquals(filtered, model.state.value.pluginBrowse!!.request)
            model.reloadPluginInputs()
            val failed = awaitIo { model.state.first { it.pluginFilterError } }
            assertTrue(failed.blockedByPluginFilters)
            assertEquals(filtered, failed.pluginBrowse!!.request)
            model.search("new")
            assertFalse(model.state.value.blockedByPluginFilters)
            assertEquals(SubmittedPluginListing.Search("new"), model.state.value.pluginBrowse!!.request)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `removed applied key stays blocked across retry until user reapplies the new form`() {
        assertChangedSelection(inputs, "raw/#")
    }

    @Test
    fun `removed selected option stays blocked while a draft alone does not block a keyword`() {
        assertChangedSelection(picker("selected"), "pick")
    }

    private fun picker(choice: String) = CanonicalPluginMapper.decodeInputs(
        """{"definitions":[{"type":"picker","key":"pick","label":"Genre","defaultValue":"$choice",
            "options":[{"label":"Genre","value":"$choice"}]}],"values":{"pick":"$choice"}}""",
        PluginInputSchemaKind.FILTER,
    )

    private fun assertChangedSelection(
        initial: mihon.source.model.CanonicalPluginInputs,
        key: String,
    ) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        coEvery { source.readHomepage("workflow") } returns PluginHomepage(persistentListOf())
        var reads = 0
        val changed = picker("new")
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } coAnswers {
            when (++reads) {
                1, 4 -> initial
                2 -> throw TimeoutException()
                else -> changed
            }
        }
        val model = model()
        try {
            awaitIo { model.state.first { it.filtersInitialized } }
            model.search("book")
            model.openFilterDialog()
            model.updatePluginDraft(key, PluginInputValue.StringValue("selected"))
            model.applyFilters()
            val old = model.state.value.pluginBrowse!!.request
            model.reloadPluginInputs()
            awaitIo { model.state.first { it.pluginFilterError } }
            model.reloadPluginInputs(retryFilters = true)
            val blocked = awaitIo { model.state.first { it.filtersInitialized } }
            assertTrue(blocked.blockedByPluginFilters)
            assertFalse(blocked.pluginFilterError)
            assertEquals(old, blocked.pluginBrowse!!.request)
            model.openFilterDialog()
            assertEquals(changed.values, model.state.value.pluginBrowse!!.draftValues)
            assertTrue(model.state.value.blockedByPluginFilters)
            model.applyFilters()
            assertFalse(model.state.value.blockedByPluginFilters)
            val reapplied = SubmittedPluginListing.Search("book", changed.values)
            assertEquals(reapplied, model.state.value.pluginBrowse!!.request)
            model.reloadPluginInputs()
            awaitIo { model.state.first { it.filtersInitialized } }
            model.search("plain")
            model.openFilterDialog()
            model.updatePluginDraft(key, PluginInputValue.StringValue("selected"))
            model.reloadPluginInputs()
            val plain = awaitIo { model.state.first { it.filtersInitialized } }
            assertNull(plain.dialog)
            assertEquals(changed.values, plain.pluginBrowse!!.draftValues)
            model.applyFilters() // A callback from the old sheet must not submit its obsolete values.
            assertEquals(plain.pluginBrowse!!.request, model.state.value.pluginBrowse!!.request)
            assertFalse(plain.blockedByPluginFilters)
            assertEquals(SubmittedPluginListing.Search("plain"), plain.pluginBrowse!!.request)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `stale preset chip requests review without resetting the current page or submitting its query`() =
        assertStalePreset(asDefault = false)

    @Test
    fun `stale default blocks unfiltered browsing and reset clears to source defaults`() =
        assertStalePreset(asDefault = true)

    private fun assertStalePreset(asDefault: Boolean) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val saved = CanonicalPluginPresets.encode(picker("removed"))
        preferences.filterPresets(
            42,
        ).set(FilterPresetList(listOf(FilterPreset(1, 42, "old", saved, isDefault = asDefault))))
        preferences.filterPresetQueries(42).set(mapOf(1L to "never run"))
        coEvery { source.readHomepage("workflow") } returns
            PluginHomepage(persistentListOf(PluginHomepageEntry.Popular))
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns picker("current")
        val model = model()
        try {
            val initial = awaitIo { model.state.first { it.filtersInitialized } }
            if (!asDefault) {
                assertFalse(initial.blockedByPluginFilters)
                model.loadPageRange(3, 5)
                model.applyFilterPreset(1)
                assertEquals(3L, model.initialPage.value)
                assertEquals(5, model.targetEndPage.value)
            }
            val blocked = model.state.value
            assertTrue(blocked.blockedByPluginFilters)
            assertTrue(blocked.pluginBrowse!!.filtersNeedReview)
            assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Popular), blocked.pluginBrowse!!.request)
            assertNull(blocked.dialog)
            if (asDefault) {
                model.openFilterDialog()
                model.resetFilters()
                assertFalse(model.state.value.pluginFormError)
                assertEquals(picker("current").values, model.state.value.pluginBrowse!!.draftValues)
                model.dismissFilterDialog()
                assertTrue(model.state.value.blockedByPluginFilters)
            }
            model.search("new")
            assertFalse(model.state.value.blockedByPluginFilters)
            assertEquals(SubmittedPluginListing.Search("new"), model.state.value.pluginBrowse!!.request)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `custom-only homepage waits for session schema and default preset never submits its saved query`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val defaultValues = inputs.values.put("raw/#", PluginInputValue.StringValue("default filter"))
        val encodedDefault = CanonicalPluginPresets.encode(inputs, defaultValues)
        preferences.filterPresets(42).set(
            FilterPresetList(
                listOf(
                    FilterPreset(1, 42, "default", encodedDefault, isDefault = true),
                ),
            ),
        )
        preferences.filterPresetQueries(42).set(mapOf(1L to "must not submit"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { source.readHomepage("workflow") } coAnswers {
            started.complete(Unit)
            release.await()
            PluginHomepage(persistentListOf(PluginHomepageEntry.Custom("Title", "dispatch token")))
        }
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
        val model = model()
        try {
            awaitIo { started.await() }
            assertFalse(model.state.value.filtersInitialized)
            assertNull(model.state.value.pluginBrowse)
            assertTrue(model.state.value.pluginLoading)
            assertTrue(model.state.value.pluginFiltersLoading)
            model.setToolbarQuery("unsent")
            release.complete(Unit)
            val state = awaitIo { model.state.first { it.filtersInitialized } }
            val plugin = state.pluginBrowse!!
            assertEquals(SubmittedPluginListing.Search("", defaultValues), plugin.request)
            assertEquals(PluginHomepageAction.Custom("dispatch token"), plugin.rememberedAction)
            assertEquals("unsent", plugin.toolbarQuery)
            assertNull(plugin.committedQuery)
            assertEquals(1L, plugin.presetId)
            assertTrue(
                state.filters.isEmpty() && state.pendingFilters.isEmpty(),
                "JS forms never mirror canonical values into FilterList",
            )
            model.openFilterDialog()
            model.updatePluginDraft("raw/#", PluginInputValue.StringValue("edited"))
            model.applyFilters()
            assertEquals(
                SubmittedPluginListing.Search("", defaultValues.put("raw/#", PluginInputValue.StringValue("edited"))),
                model.state.value.pluginBrowse!!.request,
            )
            coVerify(exactly = 0) { source.getPopularManga(any()) }
            coVerify(exactly = 0) { source.getLatestUpdates(any()) }
        } finally {
            release.complete(Unit)
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `reset clears to source defaults despite default preset and duplicate check matches canonical state`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val defaultValues = inputs.values.put("raw/#", PluginInputValue.StringValue("default filter"))
            val encodedDefault = CanonicalPluginPresets.encode(inputs, defaultValues)
            preferences.filterPresets(42).set(
                FilterPresetList(listOf(FilterPreset(1, 42, "Default", encodedDefault, isDefault = true))),
            )
            coEvery { source.readHomepage("workflow") } returns PluginHomepage(persistentListOf())
            coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
            val model = model()
            try {
                val state = awaitIo { model.state.first { it.filtersInitialized } }
                assertEquals(1L, state.activeFilterPresetId)
                model.openFilterDialog()
                assertEquals("Default", model.findDuplicateFilterPreset("other", false, false)?.name)
                model.applyFilters()
                assertEquals(1L, model.state.value.activeFilterPresetId)
                model.openFilterDialog()
                model.resetFilters()
                assertEquals(inputs.values, model.state.value.pluginBrowse!!.draftValues)
                model.applyFilters()
                assertNull(model.state.value.activeFilterPresetId)
            } finally {
                model.viewModelScope.cancel()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `returning to browse screen skips reload when context stamp is unchanged and reloads when stamp changes`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val initialHomepage = PluginHomepage(persistentListOf(PluginHomepageEntry.Popular))
            val updatedHomepage = PluginHomepage(persistentListOf(PluginHomepageEntry.Latest))
            coEvery { source.readHomepage("workflow") } returns initialHomepage
            coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
            val model = model()
            try {
                val loaded = awaitIo { model.state.first { it.filtersInitialized } }
                assertFalse(loaded.pluginLoading)
                assertEquals(
                    SubmittedPluginListing.Homepage(PluginHomepageAction.Popular),
                    loaded.pluginBrowse!!.request,
                )

                // Returning from a novel screen (unchanged contextStamp) must not reload or flip pluginLoading.
                model.reloadPluginInputsIfContextChanged()
                assertFalse(model.state.value.pluginLoading)
                assertTrue(model.state.value.filtersInitialized)
                coVerify(exactly = 1) { source.readHomepage("workflow") }
                coVerify(exactly = 1) { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") }

                // Returning from SourcePreferencesScreen after changing a setting (contextStamp changed) reloads.
                every { source.contextStamp("workflow") } returns 2L
                coEvery { source.readHomepage("workflow") } returns updatedHomepage
                model.reloadPluginInputsIfContextChanged()
                val refreshed = awaitIo {
                    model.state.first { it.filtersInitialized && it.pluginBrowse?.homepage == updatedHomepage }
                }
                assertFalse(refreshed.pluginLoading)
                assertEquals(updatedHomepage, refreshed.pluginBrowse!!.homepage)
                coVerify(exactly = 2) { source.readHomepage("workflow") }
                coVerify(exactly = 2) { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") }
            } finally {
                model.viewModelScope.cancel()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `returning to browse screen recovers after transient readHomepage error and skips reload once loaded`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val homepage = PluginHomepage(persistentListOf(PluginHomepageEntry.Popular))
            var attempts = 0
            coEvery { source.readHomepage("workflow") } coAnswers {
                if (++attempts == 1) throw TimeoutException("transient homepage failure")
                homepage
            }
            coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
            val model = model()
            try {
                val failed = awaitIo { model.state.first { it.pluginLoadError } }
                assertFalse(failed.pluginLoading)
                assertNull(failed.pluginBrowse)

                // Back-navigation with the same contextStamp must retry after a failed load.
                model.reloadPluginInputsIfContextChanged()
                val recovered = awaitIo { model.state.first { it.filtersInitialized } }
                assertFalse(recovered.pluginLoadError)
                assertFalse(recovered.pluginLoading)
                assertEquals(homepage, recovered.pluginBrowse!!.homepage)
                coVerify(exactly = 2) { source.readHomepage("workflow") }
                coVerify(exactly = 1) { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") }

                // Subsequent normal back-navigation with unchanged stamp skips reload.
                model.reloadPluginInputsIfContextChanged()
                assertFalse(model.state.value.pluginLoading)
                coVerify(exactly = 2) { source.readHomepage("workflow") }
                coVerify(exactly = 1) { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") }
            } finally {
                model.viewModelScope.cancel()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `hide custom homepage chips defaults off and shows popular latest and custom entries`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val homepage = PluginHomepage(
            persistentListOf(
                PluginHomepageEntry.Popular,
                PluginHomepageEntry.Latest,
                PluginHomepageEntry.Custom("Top", "top"),
            ),
        )
        coEvery { source.readHomepage("workflow") } returns homepage
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
        val model = model()
        try {
            val loaded = awaitIo { model.state.first { it.filtersInitialized } }
            val plugin = loaded.pluginBrowse!!
            assertEquals(homepage, plugin.homepage)
            assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Popular), plugin.request)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `cold open with hide custom homepage chips enabled filters custom chips and selects first standard tab`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            preferences.hideCustomHomepageChipsSources().set(setOf("42"))
            val rawHomepage = PluginHomepage(
                persistentListOf(
                    PluginHomepageEntry.Custom("Featured", "featured"),
                    PluginHomepageEntry.Popular,
                    PluginHomepageEntry.Latest,
                ),
            )
            coEvery { source.readHomepage("workflow") } returns rawHomepage
            coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
            val model = model()
            try {
                val loaded = awaitIo { model.state.first { it.filtersInitialized } }
                val plugin = loaded.pluginBrowse!!
                assertEquals(
                    PluginHomepage(persistentListOf(PluginHomepageEntry.Popular, PluginHomepageEntry.Latest)),
                    plugin.homepage,
                )
                assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Popular), plugin.request)
                assertEquals(PluginHomepageAction.Popular, plugin.rememberedAction)
            } finally {
                model.viewModelScope.cancel()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `toggling hide custom homepage chips on while on standard tab or search does not reset pager`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val rawHomepage = PluginHomepage(
            persistentListOf(
                PluginHomepageEntry.Custom("Top", "top"),
                PluginHomepageEntry.Popular,
                PluginHomepageEntry.Latest,
            ),
        )
        val filteredHomepage = PluginHomepage(
            persistentListOf(PluginHomepageEntry.Popular, PluginHomepageEntry.Latest),
        )
        coEvery { source.readHomepage("workflow") } returns rawHomepage
        coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
        val model = model()
        try {
            awaitIo { model.state.first { it.filtersInitialized } }
            model.selectPluginHomepage(PluginHomepageAction.Latest)
            model.loadPageRange(3, 5)
            val pagerBefore = model.mangaPagerFlowFlow.value

            preferences.hideCustomHomepageChipsSources().set(setOf("42"))
            val hidden = model.state.value.pluginBrowse!!
            assertEquals(filteredHomepage, hidden.homepage)
            assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Latest), hidden.request)
            assertEquals(PluginHomepageAction.Latest, hidden.rememberedAction)
            assertEquals(3L, model.initialPage.value)
            assertEquals(5, model.targetEndPage.value)
            assertEquals(pagerBefore, model.mangaPagerFlowFlow.value)

            // Toggling OFF restores custom chips immediately without re-fetching plugin.homepage.
            preferences.hideCustomHomepageChipsSources().set(emptySet())
            val restored = model.state.value.pluginBrowse!!
            assertEquals(rawHomepage, restored.homepage)
            assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Latest), restored.request)
            assertEquals(3L, model.initialPage.value)
            assertEquals(5, model.targetEndPage.value)

            // While searching after a custom tab, hiding updates rememberedAction without resetting search pager.
            model.selectPluginHomepage(PluginHomepageAction.Custom("top"))
            model.search("hero")
            model.loadPageRange(2, 4)
            preferences.hideCustomHomepageChipsSources().set(setOf("42"))
            val searchState = model.state.value.pluginBrowse!!
            assertEquals(filteredHomepage, searchState.homepage)
            assertEquals(SubmittedPluginListing.Search("hero"), searchState.request)
            assertEquals(PluginHomepageAction.Popular, searchState.rememberedAction)
            assertEquals(2L, model.initialPage.value)
            assertEquals(4, model.targetEndPage.value)
            coVerify(exactly = 1) { source.readHomepage("workflow") }
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `hiding custom chips falls back from custom and recovers when shown again`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val mixedHomepage = PluginHomepage(
                persistentListOf(
                    PluginHomepageEntry.Popular,
                    PluginHomepageEntry.Latest,
                    PluginHomepageEntry.Custom("Top", "top"),
                ),
            )
            coEvery { source.readHomepage("workflow") } returns mixedHomepage
            coEvery { source.readInputs(PluginInputSchemaKind.FILTER, "workflow") } returns inputs
            val mixedModel = model()
            try {
                awaitIo { mixedModel.state.first { it.filtersInitialized } }
                mixedModel.selectPluginHomepage(PluginHomepageAction.Custom("top"))
                mixedModel.loadPageRange(3, 5)
                assertEquals(
                    SubmittedPluginListing.Homepage(PluginHomepageAction.Custom("top")),
                    mixedModel.state.value.pluginBrowse!!.request,
                )

                preferences.hideCustomHomepageChipsSources().set(setOf("42"))
                val fallenBack = mixedModel.state.value.pluginBrowse!!
                assertEquals(
                    PluginHomepage(persistentListOf(PluginHomepageEntry.Popular, PluginHomepageEntry.Latest)),
                    fallenBack.homepage,
                )
                assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Popular), fallenBack.request)
                assertEquals(PluginHomepageAction.Popular, fallenBack.rememberedAction)
                assertEquals(1L, mixedModel.initialPage.value)
                assertNull(mixedModel.targetEndPage.value)
            } finally {
                mixedModel.viewModelScope.cancel()
            }

            // Custom-only plugin: hiding yields request == null; turning hide OFF recovers without re-fetching.
            preferences.hideCustomHomepageChipsSources().set(emptySet())
            val customOnlyHomepage = PluginHomepage(
                persistentListOf(PluginHomepageEntry.Custom("Only", "only")),
            )
            coEvery { source.readHomepage("workflow") } returns customOnlyHomepage
            val customOnlyModel = model()
            try {
                awaitIo { customOnlyModel.state.first { it.filtersInitialized } }
                assertEquals(
                    SubmittedPluginListing.Homepage(PluginHomepageAction.Custom("only")),
                    customOnlyModel.state.value.pluginBrowse!!.request,
                )
                customOnlyModel.loadPageRange(4, 6)

                preferences.hideCustomHomepageChipsSources().set(setOf("42"))
                val emptyState = customOnlyModel.state.value.pluginBrowse!!
                assertTrue(emptyState.homepage.entries.isEmpty())
                assertNull(emptyState.request)
                assertNull(emptyState.rememberedAction)
                assertEquals(1L, customOnlyModel.initialPage.value)
                assertNull(customOnlyModel.targetEndPage.value)

                customOnlyModel.loadPageRange(2, 3)
                preferences.hideCustomHomepageChipsSources().set(emptySet())
                val recovered = customOnlyModel.state.value.pluginBrowse!!
                assertEquals(customOnlyHomepage, recovered.homepage)
                assertEquals(SubmittedPluginListing.Homepage(PluginHomepageAction.Custom("only")), recovered.request)
                assertEquals(PluginHomepageAction.Custom("only"), recovered.rememberedAction)
                assertEquals(1L, customOnlyModel.initialPage.value)
                assertNull(customOnlyModel.targetEndPage.value)
                coVerify(exactly = 2) { source.readHomepage("workflow") }
            } finally {
                customOnlyModel.viewModelScope.cancel()
                Dispatchers.resetMain()
            }
        }
}
