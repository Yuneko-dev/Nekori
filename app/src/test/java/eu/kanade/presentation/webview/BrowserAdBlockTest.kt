package eu.kanade.presentation.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BrowserAdBlockTest {
    @Test
    fun `only HTTP subresources with a known HTTP window document are eligible`() {
        assertTrue(BrowserAdBlock.eligible(false, "https://cdn.example/ad.js", "https://novels.example/1"))
        assertFalse(BrowserAdBlock.eligible(true, "https://ads.example/", "https://novels.example/"))
        assertFalse(BrowserAdBlock.eligible(false, "data:image/png,abc", "https://novels.example/"))
        assertFalse(BrowserAdBlock.eligible(false, "https://cdn.example/ad.js", null))
        assertFalse(BrowserAdBlock.eligible(false, "https://cdn.example/ad.js", "about:blank"))
        assertFalse(BrowserAdBlock.eligible(false, "https:///missing-host", "https://novels.example/"))
    }

    @Test
    fun `request destination overrides suffix and headers are case insensitive`() {
        assertEquals(
            "image",
            BrowserAdBlock.resourceType("https://cdn.example/pixel.js", mapOf("sec-fetch-dest" to "image")),
        )
        assertEquals(
            "subdocument",
            BrowserAdBlock.resourceType("https://frame.example/", mapOf("Sec-Fetch-Dest" to "iframe")),
        )
        assertEquals(
            "xmlhttprequest",
            BrowserAdBlock.resourceType("https://novels.example/api", mapOf("x-requested-with" to "XMLHttpRequest")),
        )
    }

    @Test
    fun `unknown fetch stays other while suffix fallback ignores query and fragment`() {
        assertEquals(
            "other",
            BrowserAdBlock.resourceType("https://novels.example/api", mapOf("Sec-Fetch-Dest" to "empty")),
        )
        assertEquals("image", BrowserAdBlock.resourceType("https://cdn.example/chapter.AVIF?sig=js#js", emptyMap()))
        assertEquals("script", BrowserAdBlock.resourceType("https://cdn.example/ads.js?v=1", emptyMap()))
        assertEquals("other", BrowserAdBlock.resourceType("https://novels.example/", mapOf("Accept" to "text/html")))
    }
}
