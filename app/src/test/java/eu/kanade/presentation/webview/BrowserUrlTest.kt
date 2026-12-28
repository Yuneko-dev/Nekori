package eu.kanade.presentation.webview

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BrowserUrlTest {
    @Test
    fun `only absolute credential-free HTTP destinations are accepted`() {
        listOf(
            "javascript:alert(1)", "file:///etc/passwd", "intent://test", "about:blank", "//example.com",
            "https://user:pass@example.com", "https://@example.com", "https://example.com\\@other.com",
            "https:///example.com", "https://", "https://example.com/has space", "https://example.com/\n",
        ).forEach { assertNull(BrowserUrl.parse(it), it) }
        assertEquals("https://example.com/path?q=1#x", BrowserUrl.parse("https://example.com/path?q=1#x"))
        assertEquals("http://localhost:8080/", BrowserUrl.parse("http://localhost:8080"))
    }

    @Test
    fun `address input defaults to HTTPS and accepts LAN addresses and IPv6`() {
        assertEquals("https://example.com/", BrowserUrl.fromAddress(" example.com "))
        assertEquals("https://localhost/", BrowserUrl.fromAddress("localhost"))
        assertEquals("https://localhost:8080/", BrowserUrl.fromAddress("localhost:8080"))
        assertEquals("https://nas:8080/books", BrowserUrl.fromAddress("nas:8080/books"))
        assertEquals("https://reader.local/books", BrowserUrl.fromAddress("reader.local/books"))
        assertEquals("https://192.168.1.10:8080/", BrowserUrl.fromAddress("192.168.1.10:8080"))
        assertEquals("https://[::1]:8080/test", BrowserUrl.fromAddress("[::1]:8080/test"))
        assertEquals("http://example.com/path?q=1#x", BrowserUrl.fromAddress("http://example.com/path?q=1#x"))
        assertEquals("https://example.com/@user", BrowserUrl.fromAddress("https://example.com/@user"))
        assertEquals("https://nas.test/My%20Book", BrowserUrl.fromAddress("HTTPS://nas.test/My Book"))
        assertEquals("http://[::1]:8080/test", BrowserUrl.fromAddress("http://[::1]:8080/test"))
    }

    @Test
    fun `ordinary address bar text searches Google including Vietnamese and query punctuation`() {
        assertEquals("https://www.google.com/search?q=nekori", BrowserUrl.fromAddress(" nekori "))
        listOf(
            "light novels",
            "truyện tiếng Việt",
            "kotlin + java & C# = 100%?",
            "site:novelupdates.com nekori",
            "example.com review",
            "example.com là gì?",
            "U.S. novels",
            "what is C# / .NET",
            "how do ? and / work",
            "site:docln.sbs",
            "truyện/tiểu thuyết hay",
            "Kotlin @Composable",
            "@Composable",
            "example.com/has space",
            "example.com:invalid",
            "[::1",
        ).forEach { query ->
            val url = BrowserUrl.fromAddress(query)!!.toHttpUrl()
            assertEquals("https://www.google.com/search", url.newBuilder().query(null).build().toString())
            assertEquals(listOf("q"), url.queryParameterNames.toList())
            assertEquals(query, url.queryParameter("q"))
            assertNull(url.fragment)
        }
    }

    @Test
    fun `empty input credentials private link parameters and unsupported schemes never become searches`() {
        listOf(
            "", "   ", "javascript:alert(1)", "file:///etc/passwd", "intent://test", "about:blank",
            "https://user@example.com", "user:pass@example.com", "user@example.com", "hello user:pass@example.com",
            "https://", "https:///example.com", "https://bad host", "http://bad host/private/path",
            "https://intranet.test:invalid/private/path", "@example.com/private", "Kotlin @Composable name@example.com",
            "https://bad host/?token=private", "example.com/has space#private", "ftp://example.com",
            "example.com:invalid?token=private", "example.com:invalid#private",
            "tel:+15551234567", "SMS:+15551234567", "mailto:private", "ftp:example.com/private", "ssh:private-host",
            "https ://example.com", "javascript: alert(1)", "example.com\\path", "novels\nprivate",
        ).forEach { assertNull(BrowserUrl.fromAddress(it), it) }
    }

    @Test
    fun `origin comparisons canonicalize scheme host and default ports`() {
        assertEquals("https://example.com", BrowserUrl.origin("HTTPS://EXAMPLE.COM:443/a?b#c"))
        assertEquals("http://[::1]:8080", BrowserUrl.origin("http://[::1]:8080/a"))
        assertNull(BrowserUrl.origin("about:blank"))
    }
}
