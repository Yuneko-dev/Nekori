package eu.kanade.tachiyomi.jsplugin.model

import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.ui.browse.extension.toExtension
import eu.kanade.tachiyomi.ui.browse.extension.toExtensions
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JsPluginModelTest {
    @Test
    fun `runtime metadata does not invent a repository language`() {
        val plugin = Json.decodeFromString<JsPlugin>(
            """{"id":"example","name":"Example","baseUrl":"https://example.com","version":"1.0.0"}""",
        )

        assertEquals("", plugin.lang)
    }

    @Test
    fun `repository name uses GitHub owner and repository`() {
        assertEquals(
            "LNReader/lnreader-plugins",
            JsPluginRepository.nameFromUrl(
                "https://raw.githubusercontent.com/LNReader/lnreader-plugins/plugins/v3.0.0/.dist/plugins.min.json",
            ),
        )
    }

    @Test
    fun `media type never decorates the name or determines the content warning`() {
        for (type in listOf("novel", "image", "video", "mixed")) {
            for (warning in 0..3) {
                val listing = plugin(contentWarning = warning, defaultContentType = type)
                val extension = listing.toExtension(null, "")
                assertEquals("Example", extension.name)
                assertEquals(plugin().sourceId(), extension.sources.single().id)
                assertEquals(type, extension.defaultContentType)
                assertEquals(warning == 2, extension.isMixedRating)
                assertEquals(warning >= 2, extension.isNsfw)
            }
        }
    }

    @Test
    fun `only an enabled successfully refreshed original repository can establish absence`() {
        val url = "https://example.com/owner/catalog/plugins.json"
        val repo = JsPluginRepository("Catalog name", url)
        val local = InstalledJsPlugin(plugin(), "code", "1.0.0", url)
        val refreshed = JsPluginManager.AvailableCatalog(refreshedRepositories = setOf(url))
        fun row(
            catalog: JsPluginManager.AvailableCatalog = refreshed,
            installed: InstalledJsPlugin = local,
            repositories: List<JsPluginRepository> = listOf(repo),
        ) = catalog.toExtensions(listOf(installed), repositories) { "" }.single()

        assertEquals("Catalog name", row().repoName)
        assertTrue(row().isObsolete)
        assertFalse(row(catalog = refreshed.copy(plugins = listOf(plugin()))).isObsolete)
        assertFalse(row(catalog = JsPluginManager.AvailableCatalog()).isObsolete)
        assertFalse(row(catalog = refreshed.copy(refreshedRepositories = setOf("https://other.example"))).isObsolete)
        assertFalse(row(repositories = listOf(repo.copy(enabled = false))).isObsolete)
        assertFalse(row(repositories = emptyList()).isObsolete)
        val standalone = row(installed = local.copy(repositoryUrl = ""))
        assertFalse(standalone.isObsolete)
        assertEquals(null, standalone.repoName)
    }

    @Test
    fun `stale row cannot select the same plugin id from a different repository`() {
        val old = JsPluginRepository("Old", "https://example.com/Old")
        val current = JsPluginRepository("New", "https://example.com/new")
        val listing = plugin().copy(repositoryUrl = current.url, version = "2.0")
        val catalog = JsPluginManager.AvailableCatalog(listOf(listing))
        val both = listOf(old, current)
        val disabled = listOf(old, current.copy(enabled = false))
        assertEquals(listing, catalog.installCandidate(listing.id, current.url + "/", both))
        assertEquals(null, catalog.installCandidate(listing.id, old.url, both))
        assertEquals(null, catalog.installCandidate(listing.id, current.url, disabled))
        assertEquals(null, catalog.installCandidate(listing.id, current.url, emptyList()))
        assertTrue(catalog.toExtensions(emptyList(), disabled) { "" }.isEmpty())
        val local = InstalledJsPlugin(plugin(), "code", "1.0.0", old.url)
        val fallback = catalog.toExtensions(listOf(local), disabled) { "" }.single()
        assertEquals(old.url, fallback.repoUrl)
        assertTrue(fallback.isInstalled)
        assertFalse(fallback.hasUpdate)
    }

    @Test
    fun `only novel plugins allow infinite scroll`() {
        assertFalse(plugin(defaultContentType = "mixed").allowsInfiniteScroll())
        assertFalse(plugin(defaultContentType = "video").allowsInfiniteScroll())
        assertFalse(plugin(defaultContentType = "image").allowsInfiniteScroll())
        assertTrue(plugin(defaultContentType = "novel").allowsInfiniteScroll())
        assertTrue(plugin().allowsInfiniteScroll())
    }

    @Test
    fun `non-video plugins allow paged reading`() {
        assertTrue(plugin(defaultContentType = "novel").allowsPagedReading())
        assertTrue(plugin(defaultContentType = "mixed").allowsPagedReading())
        assertTrue(plugin(defaultContentType = "image").allowsPagedReading())
        assertTrue(plugin().allowsPagedReading())
        assertFalse(plugin(defaultContentType = "video").allowsPagedReading())
    }

    private fun plugin(
        contentWarning: Int = 0,
        defaultContentType: String = "novel",
    ) = JsPlugin(
        id = "example",
        name = "Example",
        baseUrl = "https://example.com",
        lang = "English",
        version = "1.0.0",
        url = "https://example.com/plugin.js",
        assets = JsPluginAssets(iconUrl = "https://example.com/icon.png"),
        contentWarning = contentWarning,
        defaultContentType = defaultContentType,
    )
}
