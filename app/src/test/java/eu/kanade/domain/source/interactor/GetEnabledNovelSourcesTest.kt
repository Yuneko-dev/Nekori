package eu.kanade.domain.source.interactor

import eu.kanade.domain.source.ReactivePreferenceStore
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.source.CatalogueSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.model.Source
import tachiyomi.domain.source.repository.SourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalNovelSource

class GetEnabledNovelSourcesTest {

    private val store = ReactivePreferenceStore()
    private val preferences = SourcePreferences(store)
    private val sourcesFlow = MutableStateFlow<List<Source>>(emptyList())
    private val installedFlow = MutableStateFlow<List<InstalledJsPlugin>>(emptyList())
    private val contentWarnings = mutableMapOf<Long, Int?>()

    private lateinit var repository: SourceRepository
    private lateinit var sourceManager: SourceManager
    private lateinit var jsPluginManager: JsPluginManager
    private lateinit var interactor: GetEnabledNovelSources

    @BeforeEach
    fun setUp() {
        preferences.enabledLanguages.set(setOf("en"))
        repository = mockk {
            every { getSources() } returns sourcesFlow
        }
        val catalogueSource = mockk<CatalogueSource>()
        sourceManager = mockk()
        every { sourceManager.get(any()) } returns catalogueSource
        jsPluginManager = mockk {
            every { installedPlugins } returns installedFlow
            every { contentWarningForSource(any()) } answers { contentWarnings[firstArg<Long?>()] }
        }
        interactor = GetEnabledNovelSources(repository, preferences, sourceManager, jsPluginManager)
    }

    private fun domainSource(id: Long, name: String, lang: String = "en", isJsSource: Boolean = true) = Source(
        id = id,
        lang = lang,
        name = name,
        supportsLatest = false,
        isStub = false,
        isNovelSource = true,
        isJsSource = isJsSource,
    )

    private fun installedPlugin(id: String, cw: Int): InstalledJsPlugin {
        val plugin = JsPlugin(
            id = id,
            name = "Plugin $id",
            baseUrl = "https://$id.example.com",
            lang = "English",
            version = "1.0.0",
            contentWarning = cw,
        )
        return InstalledJsPlugin(plugin, code = "//", installedVersion = "1.0.0", repositoryUrl = "")
    }

    @Test
    fun `showNsfwSource reactively filters contentWarning 2 and 3 while keeping local non-js and 0-1`() =
        runBlocking {
            val localSource = Source(
                id = LocalNovelSource.ID,
                lang = "other",
                name = "Local novel",
                supportsLatest = false,
                isStub = false,
                isNovelSource = false,
                isJsSource = false,
            )
            val nonJsSource = domainSource(id = 50L, name = "Non-JS Novel", isJsSource = false)
            val js0 = domainSource(id = 100L, name = "JS Safe 0")
            val js1 = domainSource(id = 101L, name = "JS Mild 1")
            val js2 = domainSource(id = 102L, name = "JS Mixed 2")
            val js3 = domainSource(id = 103L, name = "JS NSFW 3")

            contentWarnings[100L] = 0
            contentWarnings[101L] = 1
            contentWarnings[102L] = 2
            contentWarnings[103L] = 3

            sourcesFlow.value = listOf(localSource, nonJsSource, js0, js1, js2, js3)
            installedFlow.value = (0..3).map { installedPlugin("p$it", it) }

            preferences.showNsfwSource.set(true)
            val allVisible = interactor.subscribe().first()
            assertEquals(
                setOf(LocalNovelSource.ID, 50L, 100L, 101L, 102L, 103L),
                allVisible.mapTo(mutableSetOf()) { it.id },
            )

            preferences.showNsfwSource.set(false)
            val filtered = interactor.subscribe().first()
            assertEquals(
                setOf(LocalNovelSource.ID, 50L, 100L, 101L),
                filtered.mapTo(mutableSetOf()) { it.id },
            )

            // Updating installedPlugins reactively re-evaluates contentWarning when hidden.
            contentWarnings[101L] = 3
            installedFlow.value = listOf(installedPlugin("p0", 0), installedPlugin("p1", 3))
            val updated = interactor.subscribe().first()
            assertEquals(
                setOf(LocalNovelSource.ID, 50L, 100L),
                updated.mapTo(mutableSetOf()) { it.id },
            )

            preferences.showNsfwSource.set(true)
            val restored = interactor.subscribe().first()
            assertEquals(
                setOf(LocalNovelSource.ID, 50L, 100L, 101L, 102L, 103L),
                restored.mapTo(mutableSetOf()) { it.id },
            )
        }
}
