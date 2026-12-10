package eu.kanade.tachiyomi.util.epub

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EpubExportChapterNumberTest {

    @Test
    fun `whole numbers omit the decimal suffix including signed zero`() {
        assertEquals("42", EpubExportNaming.formatChapterNumber(42.0))
        assertEquals("0", EpubExportNaming.formatChapterNumber(-0.0))
    }

    @Test
    fun `fractional chapter labels retain precision in export names`() {
        assertEquals("42.12345", EpubExportNaming.formatChapterNumber(42.12345))
    }
}
