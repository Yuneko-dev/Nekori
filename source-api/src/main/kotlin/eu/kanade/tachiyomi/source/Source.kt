package eu.kanade.tachiyomi.source

import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate

/** Shared contract for installed sources and placeholders for unavailable sources. */
interface Source {
    val id: Long
    val name: String
    val lang: String
    val isNovelSource: Boolean
    val supportsLatest: Boolean

    fun getFilterList(): FilterList = FilterList()

    suspend fun getPopularManga(page: Int): MangasPage

    suspend fun getLatestUpdates(page: Int): MangasPage

    suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage

    /** Refresh the requested parts, retaining the supplied data for any part not requested. */
    suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate

    suspend fun getPageList(chapter: SChapter): List<Page>

    suspend fun fetchChapterContent(page: Page): ChapterContent

    /** Text-only consumers must not treat checkpoints or live documents as completed chapters. */
    suspend fun fetchPageText(page: Page): String = fetchChapterContent(page).also {
        it.requireDownloadable()
    }.html
}

fun Source.isNovelSource(): Boolean = isNovelSource
