package eu.kanade.tachiyomi.ui.webview

import eu.kanade.presentation.webview.browserUserAgent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WebViewHeadersTest {

    @Test
    fun `app user agent replaces any source override`() {
        assertEquals(
            mapOf("Referer" to "https://example.com", "User-Agent" to "NetworkHelper UA"),
            mapOf(
                "Referer" to "https://example.com",
                "user-agent" to "Source UA",
            ).withDefaultUserAgent("NetworkHelper UA"),
        )
    }

    @Test
    fun `desktop identity and initial header share the configured browser version`() {
        val mobile = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/138.0.7204.181 Mobile Safari/537.36"
        val desktop = browserUserAgent(mobile, desktopMode = true)

        assertEquals(
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/138.0.7204.181 Safari/537.36",
            desktop,
        )
        assertEquals(
            mapOf("Referer" to "https://example.com", "User-Agent" to desktop),
            mapOf("Referer" to "https://example.com", "USER-AGENT" to mobile).withDefaultUserAgent(desktop),
        )
        assertEquals(mobile, browserUserAgent(mobile, desktopMode = false))
    }

    @Test
    fun `desktop removes WebView identity without changing other custom tokens`() {
        val mobile = "Mozilla/5.0 (Linux; Android 16; Device; wv) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Version/4.0 Chrome/138.0.0.0 Mobile Safari/537.36 Custom/1.0"

        assertEquals(
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36 Custom/1.0",
            browserUserAgent(mobile, desktopMode = true),
        )
        assertEquals(mobile, browserUserAgent(mobile, desktopMode = false))
    }

    @Test
    fun `mobile mode preserves arbitrary configured user agent bytes`() {
        val configured = "Custom agent (private configuration) / 7.1"
        assertEquals(configured, browserUserAgent(configured, desktopMode = false))
    }
}
