package eu.kanade.tachiyomi.ui.library

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LibraryTagFilterTest {
    private val raw = listOf("sci-fi" to 1, "SCI-FI" to 1, " ÉPÉE " to 1, "épée" to 2)

    @Test
    fun `sensitive chips preserve exact keys and stale selections stay visible`() {
        val chips = libraryTagCounts(raw, setOf("Sci-fi"), emptySet(), true).toMap()
        assertEquals(mapOf("sci-fi" to 1, "SCI-FI" to 1, "ÉPÉE" to 1, "épée" to 2, "Sci-fi" to 0), chips)
    }

    @Test
    fun `insensitive chips group by comparison key not the display label`() {
        val chips = libraryTagCounts(raw, setOf("Sci-fi", "SCI-FI"), setOf(" Mystery "), false).toMap()
        assertEquals(mapOf("sci-fi" to 2, "épée" to 3, "mystery" to 0), chips)
        assertEquals("Sci-fi", libraryTagLabel("sci-fi"))
        assertEquals("Épée", libraryTagLabel("épée"))
    }
}
