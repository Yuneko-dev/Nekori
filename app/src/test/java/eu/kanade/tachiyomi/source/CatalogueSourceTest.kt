package eu.kanade.tachiyomi.source

import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class CatalogueSourceTest {
    private class TestSource(
        private val details: SManga? = null,
        private val chapters: List<SChapter>? = null,
    ) : CatalogueSource {
        override val id = 1L
        override val name = "Test"
        override val lang = "en"
        override val isNovelSource = true
        override val supportsLatest = false

        override suspend fun getMangaDetails(manga: SManga) = checkNotNull(details) { "Unexpected details request" }
        override suspend fun getChapterList(manga: SManga) = checkNotNull(chapters) { "Unexpected chapter request" }
        override suspend fun getPopularManga(page: Int): MangasPage = error("Unexpected browse request")
        override suspend fun getLatestUpdates(page: Int): MangasPage = error("Unexpected latest request")
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
            error("Unexpected search request")
        override suspend fun getPageList(chapter: SChapter): List<Page> = error("Unexpected page request")
        override suspend fun fetchChapterContent(page: Page): ChapterContent = error("Unexpected content request")
    }

    @Test
    fun `partial updates fetch only requested data and preserve the rest`() = runBlocking {
        val manga = SManga.create()
        val chapters = listOf(SChapter.create())
        val newDetails = SManga.create()
        val newChapters = listOf(SChapter.create())

        val detailsOnly = TestSource(details = newDetails)
            .getMangaUpdate(manga, chapters, fetchDetails = true, fetchChapters = false)
        assertSame(newDetails, detailsOnly.manga)
        assertSame(chapters, detailsOnly.chapters)

        val chaptersOnly = TestSource(chapters = newChapters)
            .getMangaUpdate(manga, chapters, fetchDetails = false, fetchChapters = true)
        assertSame(manga, chaptersOnly.manga)
        assertSame(newChapters, chaptersOnly.chapters)
    }
}
