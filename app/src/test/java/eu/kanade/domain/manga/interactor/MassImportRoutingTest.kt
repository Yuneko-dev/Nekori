package eu.kanade.domain.manga.interactor

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.DomainForwarding
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class MassImportRoutingTest {

    private lateinit var previousInjekt: InjektScope
    private lateinit var forwarding: DomainForwarding
    private lateinit var sourceManager: SourceManager
    private lateinit var repository: MangaRepository
    private lateinit var importer: MassImport

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        val preferences = InMemoryPreferenceStore()
        forwarding = DomainForwarding(preferences.getString("forwarding", "[]"))
        val network = mockk<NetworkHelper> {
            every { domainForwarding } returns forwarding
        }
        Injekt = InjektScope(DefaultRegistrar()).also { it.addSingleton(network) }
        sourceManager = mockk()
        repository = mockk()
        val sourcePreferences = mockk<SourcePreferences> {
            every { enabledLanguages } returns preferences.getStringSet("languages", setOf("en"))
            every { disabledSources } returns preferences.getStringSet("disabled", emptySet())
        }
        importer = MassImport(sourceManager, NetworkToLocalManga(repository), repository, sourcePreferences)
    }

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

    @Test
    fun `forwarded host and preferred source still match without renaming source identity`() {
        forwarding.put("https://origin.example.com", "https://mirror.example.com", global = false)
        val first = source(1)
        val preferred = source(2)
        val sources = listOf(first, preferred)
        assertSame(first, importer.findMatchingSource("https://mirror.example.com/books/A,B)", sources))
        assertSame(
            preferred,
            importer.findMatchingSource("https://mirror.example.com/books/A,B)", sources, preferredSourceId = 2),
        )
        assertSame(first, importer.findMatchingSource("https://origin.example.com/books/A,B)", sources))
        assertEquals("https://origin.example.com/books", importer.getSourceBaseUrl(preferred))
    }

    @Test
    fun `analysis uses comparison-only slash key on forwarded URLs and keeps extracted path bytes`() = runBlocking {
        forwarding.put("https://origin.example.com", "https://mirror.example.com", global = true)
        val source = source(1)
        every { sourceManager.getAll() } returns listOf(source)
        coEvery { repository.getFavoriteSourceAndUrl() } returns listOf(1L to "/books/Novel//A,B)")
        val url = "https://mirror.example.com/books/Novel//A,B)/"

        val analysis = importer.analyzeUrls("\"$url\",Title")

        assertEquals(listOf(url), analysis.alreadyInLibrary)
        assertEquals(emptyList<String>(), analysis.validUrls)
        assertEquals("/books/Novel//A,B)/", importer.extractPathFromUrl(url, importer.getSourceBaseUrl(source)))
    }

    @Test
    fun `plugin-returned opaque path reaches persistence without paste or comparison normalization`() = runBlocking {
        val source = source(1)
        val pluginPath = " Novel//A,B)#raw/ "
        val parsed = SManga.create().apply {
            url = pluginPath
            title = "Novel"
        }
        coEvery { source.getMangaUpdate(any(), any(), true, false) } returns SMangaUpdate(parsed, emptyList())
        coEvery { repository.insertNetworkManga(any()) } answers { firstArg() }

        val resolved = importer.resolveMangaUrl("https://origin.example.com/books/pasted/", "/books/pasted/", source)

        assertEquals(pluginPath, resolved.url)
        coVerify(exactly = 1) {
            repository.insertNetworkManga(match<List<Manga>> { it.single().url == pluginPath })
        }
    }

    private fun source(sourceId: Long): JsSource = mockk {
        every { id } returns sourceId
        every { baseUrl } returns "https://origin.example.com/books"
        every { lang } returns "en"
        every { isNovelSource } returns true
    }
}
