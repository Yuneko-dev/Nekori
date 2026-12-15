package eu.kanade.tachiyomi.ui.browse.extension

import android.app.Application
import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.ReactivePreferenceStore
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPluginRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.i18n.MR

@OptIn(ExperimentalCoroutinesApi::class)
class NovelExtensionsViewModelTest {

    private val store = ReactivePreferenceStore()
    private val preferences = SourcePreferences(store)
    private val catalogFlow = MutableStateFlow(JsPluginManager.AvailableCatalog())
    private val installedFlow = MutableStateFlow<List<InstalledJsPlugin>>(emptyList())
    private val repositoriesFlow = MutableStateFlow(
        listOf(JsPluginRepository(name = "Repo", url = "https://example.com/repo.json", enabled = true)),
    )
    private val isLoadingFlow = MutableStateFlow(false)

    private lateinit var jsPluginManager: JsPluginManager
    private lateinit var application: Application
    private var model: NovelExtensionsViewModel? = null

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        preferences.enabledLanguages.set(setOf("en"))
        jsPluginManager = mockk(relaxed = true) {
            every { availableCatalog } returns catalogFlow
            every { installedPlugins } returns installedFlow
            every { repositories } returns repositoriesFlow
            every { isLoading } returns isLoadingFlow
            every { getIconUrl(any()) } answers { firstArg<JsPlugin>().assets.iconUrl }
            coEvery { refreshAvailablePlugins(any()) } returns Unit
        }
        application = mockk(relaxed = true)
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

    private fun plugin(id: String, version: String, contentWarning: Int) = JsPlugin(
        id = id,
        name = "Plugin $id",
        baseUrl = "https://$id.example.com",
        lang = "English",
        version = version,
        contentWarning = contentWarning,
        repositoryUrl = "https://example.com/repo.json",
    )

    private suspend fun <T> awaitIo(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        withTimeout(5_000) { block() }
    }

    private fun ExtensionScreenState.namesUnder(header: ExtensionUiModel.Header): Set<String> =
        items[header].orEmpty().mapTo(mutableSetOf()) { it.extension.name }

    private fun ExtensionScreenState.availableNames(): Set<String> =
        items.entries
            .filter { (header, _) -> header is ExtensionUiModel.Header.Text }
            .flatMap { (_, list) -> list }
            .mapTo(mutableSetOf()) { it.extension.name }

    @Test
    fun `showNsfwSource filters contentWarning 2 and 3 across updates installed and available reactively`() =
        runBlocking {
            val available = (0..3).map { cw -> plugin("avail-$cw", "1.0.0", cw) }
            val installedUpToDate = (0..3).map { cw ->
                val p = plugin("inst-$cw", "1.0.0", cw)
                p to
                    InstalledJsPlugin(
                        p,
                        code = "//",
                        installedVersion = "1.0.0",
                        repositoryUrl = p.repositoryUrl.orEmpty(),
                    )
            }
            val installedWithUpdates = (0..3).map { cw ->
                val catalogP = plugin("upd-$cw", "2.0.0", cw)
                val localP = plugin("upd-$cw", "1.0.0", cw)
                catalogP to InstalledJsPlugin(
                    localP,
                    code = "//",
                    installedVersion = "1.0.0",
                    repositoryUrl = catalogP.repositoryUrl.orEmpty(),
                )
            }

            catalogFlow.value = JsPluginManager.AvailableCatalog(
                plugins = available + installedUpToDate.map { it.first } + installedWithUpdates.map { it.first },
            )
            installedFlow.value = installedUpToDate.map { it.second } + installedWithUpdates.map { it.second }
            preferences.showNsfwSource.set(true)

            val viewModel = NovelExtensionsViewModel(preferences, jsPluginManager, application).also { model = it }

            val updatesHeader = ExtensionUiModel.Header.Resource(MR.strings.ext_updates_pending)
            val installedHeader = ExtensionUiModel.Header.Resource(MR.strings.ext_installed)

            val initialState = awaitIo {
                viewModel.state.first { !it.isLoading && it.items.isNotEmpty() }
            }
            assertEquals(4, initialState.updates)
            assertEquals(
                setOf("Plugin upd-0", "Plugin upd-1", "Plugin upd-2", "Plugin upd-3"),
                initialState.namesUnder(updatesHeader),
            )
            assertEquals(
                setOf("Plugin inst-0", "Plugin inst-1", "Plugin inst-2", "Plugin inst-3"),
                initialState.namesUnder(installedHeader),
            )
            assertEquals(
                setOf("Plugin avail-0", "Plugin avail-1", "Plugin avail-2", "Plugin avail-3"),
                initialState.availableNames(),
            )

            preferences.showNsfwSource.set(false)
            val hiddenState = awaitIo {
                viewModel.state.first { it.updates == 2 }
            }
            assertEquals(
                setOf("Plugin upd-0", "Plugin upd-1"),
                hiddenState.namesUnder(updatesHeader),
            )
            assertEquals(
                setOf("Plugin inst-0", "Plugin inst-1"),
                hiddenState.namesUnder(installedHeader),
            )
            assertEquals(
                setOf("Plugin avail-0", "Plugin avail-1"),
                hiddenState.availableNames(),
            )

            preferences.showNsfwSource.set(true)
            val restoredState = awaitIo {
                viewModel.state.first { it.updates == 4 }
            }
            assertEquals(
                setOf("Plugin upd-0", "Plugin upd-1", "Plugin upd-2", "Plugin upd-3"),
                restoredState.namesUnder(updatesHeader),
            )
            assertEquals(
                setOf("Plugin inst-0", "Plugin inst-1", "Plugin inst-2", "Plugin inst-3"),
                restoredState.namesUnder(installedHeader),
            )
            assertEquals(
                setOf("Plugin avail-0", "Plugin avail-1", "Plugin avail-2", "Plugin avail-3"),
                restoredState.availableNames(),
            )
        }
}
