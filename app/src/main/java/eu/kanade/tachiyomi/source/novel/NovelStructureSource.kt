package eu.kanade.tachiyomi.source.novel

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import tachiyomi.domain.novel.model.NovelStructure

/** Chapters and their membership must be the same source response, not two cache lookups. */
data class NovelMangaUpdate(
    val update: SMangaUpdate,
    val structure: NovelStructure?,
    val workContentType: String? = null,
)

interface NovelStructureSource {

    fun getNovelStructure(mangaUrl: String): NovelStructure?

    suspend fun getStructuredMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): NovelMangaUpdate
}

suspend fun Source.getNovelMangaUpdate(
    manga: SManga,
    chapters: List<SChapter>,
    fetchDetails: Boolean,
    fetchChapters: Boolean,
): NovelMangaUpdate = if (this is NovelStructureSource) {
    getStructuredMangaUpdate(manga, chapters, fetchDetails, fetchChapters)
} else {
    NovelMangaUpdate(getMangaUpdate(manga, chapters, fetchDetails, fetchChapters), null)
}

interface PagedNovelSource : NovelStructureSource {

    suspend fun getPage(
        mangaUrl: String,
        page: String,
        forceRefresh: Boolean = false,
    ): List<SChapter>
}
