package eu.kanade.tachiyomi.data.export

import eu.kanade.tachiyomi.data.export.LibraryExporter.ExportOptions
import eu.kanade.tachiyomi.data.export.LibraryExporter.ExportProgress
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.StringWriter

class LibraryExporterTest {

    @Test
    fun `empty library writes only selected header`() = runTest {
        val writer = StringWriter()
        LibraryExporter.writeCsvData(writer, 0, { _, _ -> emptyList() }, ExportOptions(false, false, true)) {
            error("No progress expected for empty library")
        }
        assertEquals("Artist\n", writer.toString())
    }

    @Test
    fun `optional metadata aligns with rows and unresolved URLs keep the source path`() = runTest {
        val categories = mockk<CategoryRepository>()
        coEvery { categories.getAll() } returns listOf(Category(5, "Shelf", 0, 0), Category(6, "Read", 1, 0))
        coEvery { categories.getAllMangaCategoryPairs() } returns listOf(1L to 5L, 1L to 99L, 1L to 6L)
        val counts = mockk<MangaRepository>()
        coEvery { counts.getFavoriteIdAndTotalCount() } returns listOf(1L to 0L)
        val source = mockk<HttpSource>()
        every { source.getMangaUrl(match { it.url == "/book" }) } returns "https://example.org/book"
        every { source.getMangaUrl(match { it.url == "raw//two" }) } throws IllegalStateException()
        val sources = mockk<SourceManager>()
        every { sources.get(7L) } returns source
        every { sources.get(8L) } returns null
        val previous = Injekt
        try {
            Injekt = InjektScope(DefaultRegistrar()).also {
                it.addSingleton(categories)
                it.addSingleton(GetCategories(categories))
                it.addSingleton(counts)
                it.addSingleton(sources)
            }
            val first = Manga.create().copy(
                id = 1,
                source = 7,
                url = "/book",
                artist = "Artist",
                isNovel = false,
                description = null,
                genre = null,
            )
            val rows =
                listOf(
                    first,
                    first.copy(id = 2, url = "raw//two"),
                    first.copy(id = 3, source = 8, url = "#3", artist = " "),
                )
            val writer = StringWriter()
            LibraryExporter.writeCsvData(
                writer,
                rows.size,
                { _, _ -> rows },
                ExportOptions(
                    false, false, true, includeUrl = true, includeChapterCount = true,
                    includeCategory = true, includeIsNovel = true, includeDescription = true, includeTags = true,
                ),
            )
            assertEquals(
                "Artist,Categories,Is Novel,Description,Tags,URL,Chapter Count\n" +
                    "Artist,Shelf|Read,No,,,https://example.org/book,0\n" +
                    "Artist,,No,,,raw//two,\n,,No,,,#3,\n",
                writer.toString(),
            )
            verify(exactly = 1) { sources.get(7L) }
        } finally {
            Injekt = previous
        }
    }

    @Test
    fun `selected columns preserve CSV quoting and description limit`() = runTest {
        val title = "Book, \"one\""
        val description = "line\r\n" + "x".repeat(5000)
        val novel = Manga.create().copy(
            title = title,
            author = null,
            isNovel = true,
            description = description,
            genre = listOf("Fantasy", "Travel"),
        )
        val writer = StringWriter()
        val progress = mutableListOf<ExportProgress>()
        LibraryExporter.writeCsvData(
            writer,
            1,
            { _, _ -> listOf(novel) },
            ExportOptions(true, true, false, includeIsNovel = true, includeDescription = true, includeTags = true),
            { progress.add(it) },
        )
        assertEquals(
            "Title,Author,Is Novel,Description,Tags\n" +
                "\"Book, \"\"one\"\"\",,Yes,\"line\r\n" + "x".repeat(4994) + "\",\"Fantasy, Travel\"\n",
            writer.toString(),
        )
        assertEquals(listOf(ExportProgress(1, 1, title)), progress)
    }

    @Test
    fun `full page continues at next offset and short last page stops`() = runTest {
        val books = (1..501).map { Manga.create().copy(title = "Book $it") }
        val requests = mutableListOf<Pair<Long, Long>>()
        val writer = StringWriter()
        LibraryExporter.writeCsvData(
            writer,
            books.size,
            { limit, offset ->
                requests.add(limit to offset)
                books.drop(offset.toInt()).take(limit.toInt())
            },
            ExportOptions(true, false, false),
        )
        assertEquals(listOf(500L to 0L, 500L to 500L), requests)
        assertEquals("Title\n" + books.joinToString("") { "${it.title}\n" }, writer.toString())
    }
}
