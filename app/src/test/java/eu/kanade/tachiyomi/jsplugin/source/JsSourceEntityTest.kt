package eu.kanade.tachiyomi.jsplugin.source

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JsSourceEntityTest {

    @Test
    fun `normalizePluginDescription preserves markdown autolinks`() {
        val input = "Read more at <https://example.com/novel>"

        assertEquals(input, JsSource.normalizePluginDescription(input))
    }

    @Test
    fun `normalizePluginDescription converts actual HTML to plain text`() {
        val input = "<p>Hello &amp; welcome</p><div>to <b>Tsundoku</b></div>"

        assertEquals("Hello & welcome\n\nto Tsundoku", JsSource.normalizePluginDescription(input))
    }

    @Test
    fun `looksLikeHtml returns false for plain text`() {
        assertFalse(JsSource.looksLikeHtml("Amanda defeats &lt;D&gt; rank villain"))
    }

    @Test
    fun `looksLikeHtml returns false for angle-bracket rank markers without known tags`() {
        // <D> is not in the known-tag list, so should be treated as plain text
        assertFalse(JsSource.looksLikeHtml("Amanda defeats <D> rank villain"))
    }

    @Test
    fun `looksLikeHtml returns true for content with p tags`() {
        assertTrue(JsSource.looksLikeHtml("<p>Amanda defeats &lt;D&gt; rank villain</p>"))
    }

    @Test
    fun `looksLikeHtml returns true for content with div tags`() {
        assertTrue(JsSource.looksLikeHtml("<div class=\"txt\"><p>Chapter text</p></div>"))
    }

    @Test
    fun `looksLikeHtml returns true for heading tags`() {
        assertTrue(JsSource.looksLikeHtml("<h4>Chapter 1</h4><p>Content</p>"))
    }

    @Test
    fun `looksLikeHtml returns true for strong tag`() {
        assertTrue(JsSource.looksLikeHtml("he was <strong>S-rank</strong> all along"))
    }

    @Test
    fun `looksLikeHtml returns true for em tag`() {
        assertTrue(JsSource.looksLikeHtml("she said <em>no</em>"))
    }

    @Test
    fun `looksLikeHtml returns true for b tag`() {
        assertTrue(JsSource.looksLikeHtml("<b>Warning:</b> spoilers ahead"))
    }

    @Test
    fun `looksLikeHtml returns true for i tag`() {
        assertTrue(JsSource.looksLikeHtml("the spell <i>Ignis</i> ignited"))
    }

    @Test
    fun `looksLikeHtml returns true for code tag`() {
        assertTrue(JsSource.looksLikeHtml("call <code>init()</code> first"))
    }

    @Test
    fun `looksLikeHtml inline tags mixed with rank notation still true`() {
        // <D> alone is plain text, but <strong> nearby makes it HTML
        assertTrue(JsSource.looksLikeHtml("<strong>Amanda</strong> defeats <D> rank villain"))
    }

    @Test
    fun `stripInvalidChars removes control characters`() {
        val input = "Chapter One: The Beginning"
        assertEquals("Chapter One: The Beginning", JsSource.stripInvalidChars(input))
    }

    @Test
    fun `stripInvalidChars removes BMP noncharacters`() {
        val input = "Volume￾ 1￿"
        assertEquals("Volume 1", JsSource.stripInvalidChars(input))
    }

    @Test
    fun `stripInvalidChars leaves normal text unchanged`() {
        val input = "Amanda defeats <D> rank villain — well done!"
        assertEquals(input, JsSource.stripInvalidChars(input))
    }

    @Test
    fun `stripInvalidChars leaves tab, newline and carriage return untouched`() {
        val input = "Line one\tindented\nLine two\r\n"
        assertEquals(input, JsSource.stripInvalidChars(input))
    }

    @Test
    fun `stripInvalidChars returns empty string unchanged`() {
        assertEquals("", JsSource.stripInvalidChars(""))
    }
}
