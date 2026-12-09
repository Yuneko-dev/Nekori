package eu.kanade.tachiyomi.jsruntime

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewFetchPolicyTest {

    @Test
    fun `timeout defaults when not given and is clamped otherwise`() {
        assertEquals(WebViewFetchPolicy.DEFAULT_TIMEOUT_MS, WebViewFetchPolicy.timeoutMs(0.0))
        assertEquals(WebViewFetchPolicy.DEFAULT_TIMEOUT_MS, WebViewFetchPolicy.timeoutMs(-5.0))
        assertEquals(WebViewFetchPolicy.DEFAULT_TIMEOUT_MS, WebViewFetchPolicy.timeoutMs(Double.NaN))
        assertEquals(WebViewFetchPolicy.MIN_TIMEOUT_MS, WebViewFetchPolicy.timeoutMs(10.0))
        assertEquals(60_000L, WebViewFetchPolicy.timeoutMs(60_000.0))
        assertEquals(WebViewFetchPolicy.MAX_TIMEOUT_MS, WebViewFetchPolicy.timeoutMs(10_000_000.0))
    }

    @Test
    fun `settle allows zero, defaults when negative, and is capped`() {
        assertEquals(0L, WebViewFetchPolicy.settleMs(0.0))
        assertEquals(WebViewFetchPolicy.DEFAULT_SETTLE_MS, WebViewFetchPolicy.settleMs(-1.0))
        assertEquals(WebViewFetchPolicy.DEFAULT_SETTLE_MS, WebViewFetchPolicy.settleMs(Double.NaN))
        assertEquals(WebViewFetchPolicy.MAX_SETTLE_MS, WebViewFetchPolicy.settleMs(60_000.0))
    }

    @Test
    fun `origin is scheme, host and non-default port`() {
        assertEquals("https://example.com", WebViewFetchPolicy.originOf("HTTPS://Example.com:443/a?b"))
        assertEquals("http://example.com:8080", WebViewFetchPolicy.originOf("http://example.com:8080/"))
        assertNull(WebViewFetchPolicy.originOf("file:///sdcard/x.html"))
        assertNull(WebViewFetchPolicy.originOf("javascript:alert(1)"))
        assertNull(WebViewFetchPolicy.originOf("not a url"))
    }

    @Test
    fun `same origin rejects look-alikes and other schemes`() {
        val origin = "https://fenrirealm.com"
        assertTrue(WebViewFetchPolicy.isSameOrigin("https://fenrirealm.com/series/x", origin))
        assertFalse(WebViewFetchPolicy.isSameOrigin("https://fenrirealm.com.evil.example/", origin))
        assertFalse(WebViewFetchPolicy.isSameOrigin("https://sub.fenrirealm.com/", origin))
        assertFalse(WebViewFetchPolicy.isSameOrigin("http://fenrirealm.com/", origin))
        assertFalse(WebViewFetchPolicy.isSameOrigin("about:blank", origin))
    }

    @Test
    fun `trackers and media are blocked, scripts and pages are not`() {
        assertTrue(WebViewFetchPolicy.isBlockedResource("https://www.google-analytics.com/analytics.js"))
        assertTrue(WebViewFetchPolicy.isBlockedResource("https://pagead2.googlesyndication.com/x.js"))
        assertTrue(WebViewFetchPolicy.isBlockedResource("https://site.example/cover.WEBP?v=2"))
        assertTrue(WebViewFetchPolicy.isBlockedResource("https://site.example/font.woff2"))
        assertTrue(WebViewFetchPolicy.isBlockedResource("https://site.example/style.css"))

        assertFalse(WebViewFetchPolicy.isBlockedResource("https://site.example/app.js"))
        assertFalse(WebViewFetchPolicy.isBlockedResource("https://site.example/chapter/12"))
        assertFalse(WebViewFetchPolicy.isBlockedResource("https://challenges.cloudflare.com/turnstile/v0/api.js"))
        // A host that only ends with a blocked name is not that host.
        assertFalse(WebViewFetchPolicy.isBlockedResource("https://notdoubleclick.net/app.js"))
        // An extension in the query is not the path's.
        assertFalse(WebViewFetchPolicy.isBlockedResource("https://site.example/read?file=a.png"))
    }

    @Test
    fun `selector reaches the probe as a safe string literal`() {
        val script = WebViewFetchPolicy.probeScript("div[id^='reader-area-'] > p\"</script>")
        assertTrue(script.contains("var selector = \"div[id^='reader-area-'] > p\\\"\\u003c/script>\";"))
        assertTrue(WebViewFetchPolicy.probeScript(null).contains("var selector = null;"))
        assertTrue(WebViewFetchPolicy.probeScript("   ").contains("var selector = null;"))
    }

    @Test
    fun `a match holding only an image counts as content`() {
        // An illustration-only chapter has paragraphs with no text.
        val script = WebViewFetchPolicy.probeScript("article p")
        assertTrue(script.contains("match.querySelector('img, [role=\"img\"]')"))
        assertTrue(script.contains("match.tagName === 'IMG'"))
    }

    private fun facts(
        state: String = "complete",
        url: String = "https://site.example/c/1/",
        content: Boolean = true,
        left: Boolean = false,
        challenge: Boolean = false,
    ) = buildJsonObject {
        put("left", left)
        put("state", state)
        put("url", url)
        put("challenge", challenge)
        put("content", content)
    }

    @Test
    fun `with a selector, text in a parsed page is enough`() {
        assertTrue(WebViewFetchPolicy.isReady(facts(state = "interactive"), waitsForSelector = true))
        assertTrue(WebViewFetchPolicy.isReady(facts(state = "complete"), waitsForSelector = true))
        assertFalse(WebViewFetchPolicy.isReady(facts(state = "loading"), waitsForSelector = true))
        assertFalse(WebViewFetchPolicy.isReady(facts(content = false), waitsForSelector = true))
    }

    @Test
    fun `without a selector the page must have loaded completely`() {
        assertTrue(WebViewFetchPolicy.isReady(facts(content = false), waitsForSelector = false))
        assertFalse(WebViewFetchPolicy.isReady(facts(state = "interactive"), waitsForSelector = false))
    }

    @Test
    fun `the page being left, a blank page and a Cloudflare check are never ready`() {
        // The last chapter still showing when the check runs has text and has loaded.
        assertFalse(WebViewFetchPolicy.isReady(facts(left = true), waitsForSelector = true))
        assertFalse(WebViewFetchPolicy.isReady(facts(left = true), waitsForSelector = false))
        // The blank page between fetches has loaded and, without a selector, needs nothing else.
        assertFalse(WebViewFetchPolicy.isReady(facts(url = "about:blank"), waitsForSelector = false))
        assertFalse(WebViewFetchPolicy.isReady(facts(url = ""), waitsForSelector = false))
        assertFalse(WebViewFetchPolicy.isReady(facts(challenge = true), waitsForSelector = true))
    }

    @Test
    fun `an answer that is missing or an error is not ready`() {
        assertFalse(WebViewFetchPolicy.isReady(null, waitsForSelector = false))
        assertFalse(WebViewFetchPolicy.isReady(buildJsonObject { put("error", "boom") }, waitsForSelector = false))
    }

    @Test
    fun `the page being left is marked under the name the probe reads`() {
        val marker = Regex("""window\.(\w+) = true""").find(WebViewFetchPolicy.MARK_LEFT_SCRIPT)!!.groupValues[1]
        assertTrue(WebViewFetchPolicy.probeScript("p").contains("left: window.$marker === true"))
        assertTrue(WebViewFetchPolicy.probeScript(null).contains("left: window.$marker === true"))
    }

    @Test
    fun `evaluated results are decoded twice and anything else is null`() {
        val decoded = WebViewFetchPolicy.decodeObject("\"{\\\"ready\\\":true,\\\"url\\\":\\\"https://a.example/\\\"}\"")
        assertEquals("true", decoded?.get("ready")?.jsonPrimitive?.content)
        assertEquals("https://a.example/", decoded?.get("url")?.jsonPrimitive?.content)

        assertNull(WebViewFetchPolicy.decodeObject("null"))
        assertNull(WebViewFetchPolicy.decodeObject("true"))
        assertNull(WebViewFetchPolicy.decodeObject("\"not json\""))
        assertNull(WebViewFetchPolicy.decodeObject("\"[1,2]\""))
        assertNull(WebViewFetchPolicy.decodeObject(""))
    }
}
