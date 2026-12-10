package eu.kanade.tachiyomi.data.download

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DownloadHtmlNameTest {
    @Test
    fun `download listing identifies only HTML chapter filenames`() {
        for (name in listOf("CHAPTER.HTML", "chapter.htm", "Chapter.Xhtml", "chapter.html.bak", "", null)) {
            assertEquals(
                name in listOf("CHAPTER.HTML", "chapter.htm", "Chapter.Xhtml"),
                name.isHtmlContentFileName(),
                name,
            )
        }
    }
}
