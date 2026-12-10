package eu.kanade.tachiyomi.ui.reader.loader

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class HtmlContentPathTest {
    @Test
    fun `archive entry names select HTML chapters by final extension`() {
        checkHtmlExtensions("volume/") { it.isHtmlContentFileName() }
    }

    @Test
    fun `download document paths select HTML chapters by final extension`() {
        checkHtmlExtensions("content://provider/document/novel%2F") { it.isHtmlContentPath() }
    }

    private fun checkHtmlExtensions(prefix: String, accepts: (String) -> Boolean) {
        for (name in listOf("chapter.html", "chapter.HtM", "chapter.XHTML", "chapter.1.hTmL")) {
            assertEquals(true, accepts(prefix + name), name)
        }
        for (name in listOf("", "html", "chapter.xhtml.bak", "chapter.html/cover.jpg", "chapter.txt")) {
            assertEquals(false, accepts(prefix + name), name)
        }
    }
}
