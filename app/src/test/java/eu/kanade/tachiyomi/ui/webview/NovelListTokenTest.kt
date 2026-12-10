package eu.kanade.tachiyomi.ui.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NovelListTokenTest {
    private val parser = Class.forName("eu.kanade.tachiyomi.ui.webview.TrackerWebViewLoginActivityKt")
        .getDeclaredMethod("normalizeNovelListToken", String::class.java)
        .apply { isAccessible = true }

    @Test
    fun `session field takes priority over a different bearer token`() {
        val input = """Bearer eyJdemo.payload.signature {"access_token": "fixture"}"""
        assertEquals("fixture", parser.invoke(null, input))
    }

    @Test
    fun `raw bearer fallback requires three nonempty segments`() {
        assertEquals("eyJdemo.payload.signature", parser.invoke(null, "  Bearer eyJdemo.payload.signature "))
        assertNull(parser.invoke(null, "Bearer eyJdemo.payload."))
        assertNull(parser.invoke(null, " "))
    }
}
