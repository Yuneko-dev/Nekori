package eu.kanade.tachiyomi.data.backup.create.creators

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category

class CategoriesBackupCreatorTest {

    @Test
    fun `novel backup excludes system and manga categories even when their names match retained rows`() = runTest {
        val categories = mockk<GetCategories>()
        val novel = Category(3, "Favorites", 2, 0, Category.CONTENT_TYPE_NOVEL)
        coEvery { categories.await() } returns listOf(
            novel.copy(id = Category.UNCATEGORIZED_ID),
            novel.copy(id = 1, contentType = Category.CONTENT_TYPE_MANGA),
            novel,
        )

        assertEquals(listOf(novel.id), CategoriesBackupCreator(categories)().map { it.id })
    }

    @Test
    fun `legacy all and novel categories retain distinct identities and metadata under novel type`() = runTest {
        val categories = mockk<GetCategories>()
        val legacy = Category(5, "  Favorites  ", 7, 32, Category.CONTENT_TYPE_ALL)
        val novel = legacy.copy(id = 9, order = 12, flags = 64, contentType = Category.CONTENT_TYPE_NOVEL)
        coEvery { categories.await() } returns listOf(legacy, novel)

        val records = CategoriesBackupCreator(categories)()
        assertEquals(
            listOf(legacy.copy(contentType = Category.CONTENT_TYPE_NOVEL), novel),
            records.map { Category(it.id, it.name, it.order, it.flags, it.contentType) },
        )
    }
}
