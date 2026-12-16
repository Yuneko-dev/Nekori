package eu.kanade.tachiyomi.ui.library

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga

class LibraryGroupingTest {

    @Test
    fun `duplicate memberships add a novel once per category without changing stored memberships`() {
        val memberships = listOf(11L, 11L, 12L, 11L, 0L, 0L, 99L)
        val first = item(1L, memberships)
        val second = item(2L, listOf(11L, 12L, 12L))
        val categories = listOf(category(12L), category(11L), category(0L), category(13L))

        val grouped = listOf(first, second).groupByLibraryCategories(categories, showSystemCategory = true)

        assertEquals(categories, grouped.keys.toList(), "Visible category order must remain unchanged")
        assertEquals(listOf(1L, 2L), grouped[categories[0]])
        assertEquals(listOf(1L, 2L), grouped[categories[1]])
        assertEquals(listOf(1L), grouped[categories[2]])
        assertEquals(emptyList<Long>(), grouped[categories[3]])
        assertSame(memberships, first.libraryManga.categories)
        assertEquals(listOf(11L, 11L, 12L, 11L, 0L, 0L, 99L), memberships)
    }

    @Test
    fun `hidden and unknown categories are skipped and empty memberships are not synthesized`() {
        val system = category(0L)
        val visible = category(11L)
        val items = listOf(
            item(1L, listOf(0L, 0L, 99L)),
            item(2L, listOf(11L, 11L)),
            item(3L, emptyList()),
        )

        val grouped = items.groupByLibraryCategories(listOf(system, visible), showSystemCategory = false)

        assertEquals(listOf(visible), grouped.keys.toList())
        assertEquals(listOf(2L), grouped[visible])
    }

    @Test
    fun `no visible categories returns an empty map`() {
        val items = listOf(item(1L, listOf(0L, 0L)))
        assertTrue(items.groupByLibraryCategories(emptyList(), showSystemCategory = true).isEmpty())
        assertTrue(items.groupByLibraryCategories(listOf(category(0L)), showSystemCategory = false).isEmpty())
    }

    private fun category(id: Long) = Category(id = id, name = "Category $id", order = id, flags = 0L)

    private fun item(id: Long, categories: List<Long>) = LibraryItem(
        libraryManga = LibraryManga(
            manga = Manga.create().copy(id = id, isNovel = true),
            categories = categories,
            totalChapters = 0,
            readCount = 0,
            bookmarkCount = 0,
            latestUpload = null,
            chapterFetchedAt = null,
            lastRead = null,
        ),
    )
}
