package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NovelMarkdownFrontmatterTest {

    @Test
    fun `quoted title becomes plain heading text before the rendered chapter`() {
        val chapter = "---\r\nauthor: Hidden\r\nTITLE: '<em>North</em> & South'\r\n---\r\nRead **on**."
        val body = Jsoup.parseBodyFragment(NovelMarkdownUtils.toHtml(chapter)).body()

        assertEquals("h1", body.children().first()?.tagName())
        assertEquals("<em>North</em> & South", body.select("h1").text())
        assertTrue(body.select("em").isEmpty())
        assertEquals("on", body.select("strong").text())
        assertFalse(body.text().contains("Hidden"))
    }

    @Test
    fun `frontmatter without a title leaves just the rendered chapter`() {
        val body = Jsoup.parseBodyFragment(NovelMarkdownUtils.toHtml("---\nauthor: Hidden\n---\nFirst line.")).body()

        assertTrue(body.select("h1").isEmpty())
        assertEquals("First line.", body.text())
    }

    @Test
    fun `unclosed frontmatter keeps the apparent metadata as chapter text`() {
        val body = Jsoup.parseBodyFragment(NovelMarkdownUtils.toHtml("---\ntitle: Still visible\n\nLast line.")).body()

        assertTrue(body.select("h1").isEmpty())
        assertTrue(body.text().contains("title: Still visible"))
        assertTrue(body.text().contains("Last line."))
    }
}
