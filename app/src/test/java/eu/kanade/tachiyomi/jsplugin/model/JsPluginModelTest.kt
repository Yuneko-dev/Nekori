package eu.kanade.tachiyomi.jsplugin.model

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
    fun `content metadata matches LNReader display rules`() {
        val plugin = plugin(contentWarning = 2, defaultContentType = "image")

        assertEquals("🖼️ Example", plugin.displayName())
        assertTrue(plugin.hasAdultContentWarning())
        assertFalse(plugin(contentWarning = 1).hasAdultContentWarning())
    }

    @Test
    fun `mixed and video plugins disable infinite scroll`() {
        assertFalse(plugin(defaultContentType = "mixed").allowsInfiniteScroll())
        assertFalse(plugin(defaultContentType = "video").allowsInfiniteScroll())
        assertTrue(plugin(defaultContentType = "image").allowsInfiniteScroll())
        assertTrue(plugin().allowsInfiniteScroll())
    }

    @Test
    fun `only novel plugins allow paged reading`() {
        assertTrue(plugin(defaultContentType = "novel").allowsPagedReading())
        assertTrue(plugin().allowsPagedReading())
        listOf("mixed", "image", "video", "unknown").forEach { type ->
            assertFalse(plugin(defaultContentType = type).allowsPagedReading(), type)
        }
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
