package tachiyomi.domain.chapter.repository

import kotlinx.coroutines.flow.Flow
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterListSnapshot
import tachiyomi.domain.chapter.model.ChapterSummary
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.novel.model.NovelStructure

interface ChapterRepository {

    suspend fun addAll(chapters: List<Chapter>): List<Chapter>

    suspend fun update(chapterUpdate: ChapterUpdate)

    suspend fun updateAll(chapterUpdates: List<ChapterUpdate>)

    /** Commit a source chapter list and its section membership as one SQLite transaction. */
    suspend fun updateFromRemote(
        mangaId: Long,
        novelStructure: NovelStructure?,
        removedIds: List<Long>,
        added: List<Chapter>,
        updated: List<ChapterUpdate>,
    ): List<Chapter>

    suspend fun removeChaptersWithIds(chapterIds: List<Long>)

    suspend fun removeChaptersByMangaIds(mangaIds: List<Long>)

    suspend fun getChapterByMangaId(mangaId: Long, applyScanlatorFilter: Boolean = false): List<Chapter>

    suspend fun getChapterListSnapshot(mangaId: Long, applyScanlatorFilter: Boolean = false): ChapterListSnapshot

    fun getChapterListSnapshotAsFlow(
        mangaId: Long,
        applyScanlatorFilter: Boolean = false,
    ): Flow<ChapterListSnapshot>

    suspend fun getChapterSummaryByMangaId(mangaId: Long): ChapterSummary

    suspend fun getScanlatorsByMangaId(mangaId: Long): List<String>

    fun getScanlatorsByMangaIdAsFlow(mangaId: Long): Flow<List<String>>

    suspend fun getBookmarkedChaptersByMangaId(mangaId: Long): List<Chapter>

    suspend fun getChapterById(id: Long): Chapter?

    suspend fun getChaptersByIds(ids: List<Long>): List<Chapter>

    suspend fun getChapterByMangaIdAsFlow(mangaId: Long, applyScanlatorFilter: Boolean = false): Flow<List<Chapter>>

    suspend fun getChapterByUrlAndMangaId(url: String, mangaId: Long): Chapter?

    /**
     * Find manga IDs where any chapter name contains the query.
     * Used for extended library search.
     */
    suspend fun findMangaIdsWithChapterNameMatching(query: String): List<Long>
}
