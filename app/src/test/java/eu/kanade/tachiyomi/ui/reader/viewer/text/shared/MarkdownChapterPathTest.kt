package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MarkdownChapterPathTest {
    @Test
    fun `markdown selection checks the chapter extension before its fragment`() {
        assertTrue(NovelMarkdownUtils.isMarkdownUrl("book/part.MD#scene"))
        assertTrue(NovelMarkdownUtils.isMarkdownUrl("notes.MarkDown"))
        assertFalse(NovelMarkdownUtils.isMarkdownUrl("chapter.html#notes.md"))
        assertFalse(NovelMarkdownUtils.isMarkdownUrl(" "))
    }
}
