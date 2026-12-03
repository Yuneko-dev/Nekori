package eu.kanade.tachiyomi.ui.category

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CategoryNameValidationTest {

    @Test
    fun `empty category names are invalid`() {
        assertFalse(isValidCategoryRename(""))
    }

    @Test
    fun `category names preserve authored whitespace`() {
        assertTrue(isValidCategoryRename("Reading"))
        assertTrue(isValidCategoryRename(" Reading "))
        assertTrue(isValidCategoryRename("   \t\n"))
    }
}
