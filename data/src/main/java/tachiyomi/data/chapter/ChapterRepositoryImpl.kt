package tachiyomi.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.subscribeToList
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterSummary
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.source.model.SourceMetadata

class ChapterRepositoryImpl(
    private val database: Database,
) : ChapterRepository {

    override suspend fun addAll(chapters: List<Chapter>): List<Chapter> {
        return try {
            database.transactionWithResult {
                chapters.map { chapter ->
                    val lastInsertId = database.chaptersQueries.insertReturningId(
                        chapter.mangaId,
                        chapter.url,
                        chapter.name,
                        chapter.scanlator,
                        chapter.read,
                        chapter.bookmark,
                        chapter.lastPageRead,
                        chapter.chapterNumber,
                        chapter.sourceOrder,
                        chapter.dateFetch,
                        chapter.dateUpload,
                        chapter.version,
                        chapter.memo,
                        chapter.thumbnail,
                    ).awaitAsOne()
                    chapter.copy(id = lastInsertId)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            emptyList()
        }
    }

    override suspend fun update(chapterUpdate: ChapterUpdate) {
        partialUpdate(chapterUpdate)
    }

    override suspend fun updateAll(chapterUpdates: List<ChapterUpdate>) {
        partialUpdate(*chapterUpdates.toTypedArray())
    }

    override suspend fun updateFromRemote(
        removedIds: List<Long>,
        added: List<Chapter>,
        updated: List<ChapterUpdate>,
    ): List<Chapter> {
        return database.transactionWithResult {
            removedIds.chunked(SQLITE_VARIABLE_LIMIT).forEach { chunk ->
                database.chaptersQueries.removeChaptersWithIds(chunk)
            }
            val existing = added.map { it.mangaId }
                .distinct()
                .flatMap { mangaId ->
                    database.chaptersQueries
                        .getChapterUrlsByMangaId(mangaId)
                        .awaitAsList()
                        .map { mangaId to it }
                }
                .toMutableSet()
            val stored = added.filter { existing.add(it.mangaId to it.url) }.map { chapter ->
                val lastInsertId = database.chaptersQueries.insertReturningId(
                    chapter.mangaId,
                    chapter.url,
                    chapter.name,
                    chapter.scanlator,
                    chapter.read,
                    chapter.bookmark,
                    chapter.lastPageRead,
                    chapter.chapterNumber,
                    chapter.sourceOrder,
                    chapter.dateFetch,
                    chapter.dateUpload,
                    chapter.version,
                    chapter.memo,
                    chapter.thumbnail,
                ).awaitAsOne()
                chapter.copy(id = lastInsertId)
            }
            applyUpdates(updated)
            stored
        }
    }

    private suspend fun partialUpdate(vararg chapterUpdates: ChapterUpdate) {
        if (chapterUpdates.isEmpty()) return
        database.transaction {
            applyUpdates(chapterUpdates.toList())
        }
    }

    private suspend fun applyUpdates(chapterUpdates: List<ChapterUpdate>) {
        chapterUpdates.forEach { chapterUpdate ->
            require(chapterUpdate.memo == null || chapterUpdate.sourceMetadata == null) {
                "Whole memo and source metadata patch cannot be written together"
            }
            val memo = chapterUpdate.sourceMetadata?.let { patch ->
                val existing = getChapterById(chapterUpdate.id) ?: return@forEach
                SourceMetadata.mergeChapter(existing.memo, patch)
            } ?: chapterUpdate.memo
            database.chaptersQueries.update(
                mangaId = chapterUpdate.mangaId,
                url = chapterUpdate.url,
                name = chapterUpdate.name,
                scanlator = chapterUpdate.scanlator,
                read = chapterUpdate.read,
                bookmark = chapterUpdate.bookmark,
                lastPageRead = chapterUpdate.lastPageRead,
                chapterNumber = chapterUpdate.chapterNumber,
                sourceOrder = chapterUpdate.sourceOrder,
                dateFetch = chapterUpdate.dateFetch,
                dateUpload = chapterUpdate.dateUpload,
                chapterId = chapterUpdate.id,
                version = chapterUpdate.version,
                isSyncing = 0,
                memo = memo?.let(MemoColumnAdapter::encode),
                thumbnail = chapterUpdate.thumbnail,
                updateThumbnail = chapterUpdate.updateThumbnail,
            )
        }
    }

    override suspend fun removeChaptersWithIds(chapterIds: List<Long>) {
        try {
            database.transaction {
                chapterIds.chunked(SQLITE_VARIABLE_LIMIT).forEach { chunk ->
                    database.chaptersQueries.removeChaptersWithIds(chunk)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
        }
    }

    override suspend fun removeChaptersByMangaIds(mangaIds: List<Long>) {
        database.transaction {
            mangaIds.chunked(SQLITE_VARIABLE_LIMIT).forEach { chunk ->
                database.mangasQueries.setIsSyncingForIds(1, chunk)
                database.chaptersQueries.removeChaptersByMangaIds(chunk)
                database.mangasQueries.resetChapterAggregatesForIds(chunk)
                database.mangasQueries.setIsSyncingForIds(0, chunk)
            }
        }
    }

    override suspend fun getChapterByMangaId(mangaId: Long, applyScanlatorFilter: Boolean): List<Chapter> {
        return if (applyScanlatorFilter) {
            database.chaptersQueries.getChaptersByMangaIdFiltered(mangaId, ::mapChapter)
        } else {
            database.chaptersQueries.getChaptersByMangaIdUnfiltered(mangaId, ::mapChapter)
        }.awaitAsList()
    }

    override suspend fun getScanlatorsByMangaId(mangaId: Long): List<String> {
        return database.chaptersQueries.getScanlatorsByMangaId(mangaId) { it.orEmpty() }.awaitAsList()
    }

    override fun getScanlatorsByMangaIdAsFlow(mangaId: Long): Flow<List<String>> {
        return database.chaptersQueries.getScanlatorsByMangaId(mangaId) { it.orEmpty() }.subscribeToList()
    }

    override suspend fun getBookmarkedChaptersByMangaId(mangaId: Long): List<Chapter> {
        return database.chaptersQueries.getBookmarkedChaptersByMangaId(
            mangaId,
            ::mapChapter,
        ).awaitAsList()
    }

    override suspend fun getChapterById(id: Long): Chapter? {
        return database.chaptersQueries.getChapterById(id, ::mapChapter).awaitAsOneOrNull()
    }

    override suspend fun getChaptersByIds(ids: List<Long>): List<Chapter> {
        if (ids.isEmpty()) return emptyList()
        return database.chaptersQueries.getChaptersByIds(ids, ::mapChapter).awaitAsList()
    }

    override suspend fun getChapterByMangaIdAsFlow(mangaId: Long, applyScanlatorFilter: Boolean): Flow<List<Chapter>> {
        return if (applyScanlatorFilter) {
            database.chaptersQueries.getChaptersByMangaIdFiltered(mangaId, ::mapChapter)
        } else {
            database.chaptersQueries.getChaptersByMangaIdUnfiltered(mangaId, ::mapChapter)
        }.subscribeToList()
    }

    override suspend fun getChapterByUrlAndMangaId(url: String, mangaId: Long): Chapter? {
        return database.chaptersQueries.getChapterByUrlAndMangaId(
            url,
            mangaId,
            ::mapChapter,
        ).awaitAsOneOrNull()
    }

    override suspend fun findMangaIdsWithChapterNameMatching(query: String): List<Long> {
        return database.chaptersQueries.findMangaIdsWithChapterNameMatching(query).awaitAsList()
    }

    override suspend fun getChapterSummaryByMangaId(mangaId: Long): ChapterSummary {
        return database.chaptersQueries.getChapterSummaryByMangaId(mangaId) { total, latestChapterNumber ->
            ChapterSummary(
                chapterCount = total,
                latestChapterNumber = latestChapterNumber,
            )
        }.awaitAsOne()
    }

    private fun mapChapter(
        id: Long,
        mangaId: Long,
        url: String,
        name: String,
        scanlator: String?,
        read: Boolean,
        bookmark: Boolean,
        lastPageRead: Long,
        chapterNumber: Double,
        sourceOrder: Long,
        dateFetch: Long,
        dateUpload: Long,
        lastModifiedAt: Long,
        version: Long,
        @Suppress("UNUSED_PARAMETER")
        isSyncing: Long,
        memo: JsonObject,
        thumbnail: ChapterThumbnail?,
    ): Chapter = Chapter(
        id = id,
        mangaId = mangaId,
        read = read,
        bookmark = bookmark,
        lastPageRead = lastPageRead,
        dateFetch = dateFetch,
        sourceOrder = sourceOrder,
        url = url,
        name = name,
        dateUpload = dateUpload,
        chapterNumber = chapterNumber,
        scanlator = scanlator,
        lastModifiedAt = lastModifiedAt,
        version = version,
        memo = memo,
        thumbnail = thumbnail,
    )

    companion object {
        private const val SQLITE_VARIABLE_LIMIT = 900
    }
}
