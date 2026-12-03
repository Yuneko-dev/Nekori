package eu.kanade.tachiyomi.ui.library

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LibraryViewModelSelectionTest {

    @Test
    fun `range is inclusive and ordered in either direction`() {
        assertEquals(1..4, librarySelectionRange(anchorIndex = 4, targetIndex = 1, itemCount = 5))
        assertEquals(1..4, librarySelectionRange(anchorIndex = 1, targetIndex = 4, itemCount = 5))
    }

    @Test
    fun `range refuses an anchor or target outside the current filtered list`() {
        assertNull(librarySelectionRange(anchorIndex = -1, targetIndex = 2, itemCount = 5))
        assertNull(librarySelectionRange(anchorIndex = 1, targetIndex = 5, itemCount = 5))
        assertNull(librarySelectionRange(anchorIndex = 2, targetIndex = 2, itemCount = 5))
    }
}
