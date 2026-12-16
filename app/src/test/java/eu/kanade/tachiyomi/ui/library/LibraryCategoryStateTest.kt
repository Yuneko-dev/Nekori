package eu.kanade.tachiyomi.ui.library

import eu.kanade.presentation.library.components.LibraryToolbarTitle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga

class LibraryCategoryStateTest {

    private val system = Category(id = 0L, name = "", order = 0L, flags = 0L)
    private val shelf = Category(id = 42L, name = "Shelf", order = 1L, flags = 0L)
    private val groups = linkedMapOf<Category, List<Long>>(system to emptyList(), shelf to listOf(7L, 9L))

    @Test
    fun `active page stays valid when displayed categories shrink or disappear`() {
        val state = LibraryViewModel.State(activeCategoryIndex = 5, groupedFavorites = groups)
        assertEquals(shelf, state.activeCategory)
        assertEquals(system, state.copy(groupedFavorites = mapOf(system to emptyList())).activeCategory)
        assertNull(state.copy(groupedFavorites = emptyMap()).activeCategory)
        assertEquals(system, state.copy(activeCategoryIndex = -1).activeCategory)
    }

    @Test
    fun `submitted search reveals category counts without enabling toolbar counts`() {
        val draft = LibraryViewModel.State(toolbarQuery = "moon", groupedFavorites = groups)
        assertNull(draft.getItemCountForCategory(shelf))

        val submitted = draft.copy(searchQuery = "moon")
        assertEquals(2, submitted.getItemCountForCategory(shelf))
        assertEquals(0, submitted.getItemCountForCategory(system))
        assertEquals(LibraryToolbarTitle("Shelf"), submitted.getToolbarTitle("Library", "Default", 1))

        val counted = submitted.copy(showMangaCount = true)
        assertEquals(LibraryToolbarTitle("Shelf", 2), counted.getToolbarTitle("Library", "Default", 1))
        assertEquals(LibraryToolbarTitle("Default", 0), counted.getToolbarTitle("Library", "Default", 0))
        assertEquals(LibraryToolbarTitle("Library"), counted.getToolbarTitle("Library", "Default", 5))
    }

    @Test
    fun `fetching a page rearms only that category while a reset rearms all categories`() {
        val initial = LibraryViewModel.State()
        val fetched = initial.copy(paginationGeneration = mapOf(shelf.id to 1))
        assertNotEquals(initial.categoryLoadKey(shelf), fetched.categoryLoadKey(shelf))
        assertEquals(initial.categoryLoadKey(system), fetched.categoryLoadKey(system))

        val reset = fetched.copy(paginationResetToken = 1, paginationGeneration = emptyMap())
        assertNotEquals(fetched.categoryLoadKey(shelf), reset.categoryLoadKey(shelf))
        assertNotEquals(fetched.categoryLoadKey(system), reset.categoryLoadKey(system))
    }

    @Test
    fun `category rows and selection resolve against the current resident snapshot`() {
        fun row(id: Long): LibraryItem {
            val manga = Manga.create().copy(id = id)
            return LibraryItem(LibraryManga(manga, emptyList(), 0, 0, 0, null, null, null))
        }
        val first = row(7)
        val second = row(9)
        val state = LibraryViewModel.State(
            libraryData = LibraryViewModel.LibraryData(favorites = listOf(first, second)),
            groupedFavorites = mapOf(shelf to listOf(9L, 13L, 7L)),
            selection = setOf(7L, 13L),
            showCategoryTabs = true,
            showMangaCount = true,
        )

        assertEquals(listOf(second, first), state.getItemsForCategoryId(shelf.id))
        assertEquals(emptyList<LibraryItem>(), state.getItemsForCategoryId(null))
        assertEquals(emptyList<LibraryItem>(), state.getItemsForCategoryId(404L))
        assertEquals(listOf(first.libraryManga.manga), state.selectedManga)
        assertEquals(LibraryToolbarTitle("Library", 2), state.getToolbarTitle("Library", "Default", 0))

        val refreshed = state.copy(libraryData = LibraryViewModel.LibraryData(favorites = listOf(second)))
        assertEquals(listOf(second), refreshed.getItemsForCategory(shelf))
        assertEquals(emptyList<Manga>(), refreshed.selectedManga)
        assertEquals(LibraryToolbarTitle("Library", 1), refreshed.getToolbarTitle("Library", "Default", 0))
    }
}
