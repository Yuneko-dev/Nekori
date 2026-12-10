package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DocumentBaseSelectionTest {
    @Test
    fun `absolute chapter wins and relative chapter uses absolute novel`() {
        val novel = "https://novel.example/books/1"
        val chapter = "http://chapters.example/part/1"
        assertEquals(chapter, NovelWebViewChapterMeta.resolveWebViewBaseUrl(chapter, novel))
        assertEquals(novel, NovelWebViewChapterMeta.resolveWebViewBaseUrl("part/1", novel))
    }

    @Test
    fun `source directory resolves the first available relative path`() {
        val base = "https://source.example/catalog"
        assertEquals("$base/part/1", NovelWebViewChapterMeta.resolveWebViewBaseUrl("/part/1", "book", base))
        assertEquals("$base/book", NovelWebViewChapterMeta.resolveWebViewBaseUrl(null, "book", base))
        assertEquals(base, NovelWebViewChapterMeta.resolveWebViewBaseUrl(null, null, base))
        assertEquals(base, NovelWebViewChapterMeta.resolveWebViewBaseUrl("invalid path", null, base))
    }

    @Test
    fun `missing usable origin falls back to packaged reader`() {
        for (site in listOf(null, " ", "relative")) {
            assertEquals("https://nekori.reader/", NovelWebViewChapterMeta.resolveWebViewBaseUrl(null, null, site))
        }
    }
}
