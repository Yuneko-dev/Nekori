package tachiyomi.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.json.JsonObject
import logcat.LogPriority
import tachiyomi.core.common.util.lang.toLong
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.novel.NovelStructureRepositoryImpl
import tachiyomi.data.subscribeToList
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterListSnapshot
import tachiyomi.domain.chapter.model.ChapterSummary
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.novel.model.NovelStructure
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.source.model.SourceMetadata
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ChapterRepositoryImpl(
    private val database: Database,
    private val novelStructureRepository: NovelStructureRepository = NovelStructureRepositoryImpl(database),
) : ChapterRepository {

    override suspend fun addAll(chapters: List<Chapter>): List<Chapter> {
        return try {
            database.transactionWithResult {
                chapters.mapNotNull { chapter ->
                    database.chapterQueries.insertReturningId(
                        mangaId = chapter.mangaId,
                        remoteUrl = chapter.url,
                        remoteName = chapter.name,
                        remoteScanlator = chapter.scanlator,
                        remoteChapterNumber = chapter.chapterNumber,
                        remoteDateUpload = chapter.dateUpload,
                        remoteOrder = chapter.sourceOrder,
                        remoteMemo = chapter.memo,
                        userRead = chapter.read,
                        userBookmark = chapter.bookmark,
                        userLastPageRead = chapter.lastPageRead,
                        stateDateFetch = chapter.dateFetch,
                        remoteThumbnail = chapter.thumbnail,
                        version = chapter.version,
                    ).awaitAsOneOrNull()?.let { id -> chapter.copy(id = id) }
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
        mangaId: Long,
        novelStructure: NovelStructure?,
        removedIds: List<Long>,
        added: List<Chapter>,
        updated: List<ChapterUpdate>,
    ): List<Chapter> {
        return database.transactionWithResult {
            removedIds.chunked(SQLITE_VARIABLE_LIMIT).forEach { chunk ->
                database.chapterQueries.removeChaptersWithIds(chunk)
            }
            val existing = added.map { it.mangaId }
                .distinct()
                .flatMap { mangaId ->
                    database.chapterQueries
                        .getChapterUrlsByMangaId(mangaId)
                        .awaitAsList()
                        .map { mangaId to it }
                }
                .toMutableSet()
            val stored = added.filter { existing.add(it.mangaId to it.url) }.map { chapter ->
                val lastInsertId = database.chapterQueries.insertReturningId(
                    mangaId = chapter.mangaId,
                    remoteUrl = chapter.url,
                    remoteName = chapter.name,
                    remoteScanlator = chapter.scanlator,
                    remoteChapterNumber = chapter.chapterNumber,
                    remoteDateUpload = chapter.dateUpload,
                    remoteOrder = chapter.sourceOrder,
                    remoteMemo = chapter.memo,
                    userRead = chapter.read,
                    userBookmark = chapter.bookmark,
                    userLastPageRead = chapter.lastPageRead,
                    stateDateFetch = chapter.dateFetch,
                    remoteThumbnail = chapter.thumbnail,
                    version = chapter.version,
                ).awaitAsOne()
                chapter.copy(id = lastInsertId)
            }
            applyUpdates(updated)
            if (novelStructure != null) {
                novelStructureRepository.replace(mangaId, novelStructure, getChapterByMangaId(mangaId))
            }
            currentCoroutineContext().ensureActive()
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
            database.chapterQueries.update(
                mangaId = chapterUpdate.mangaId,
                remoteUrl = chapterUpdate.url,
                remoteName = chapterUpdate.name,
                remoteScanlator = chapterUpdate.scanlator,
                userRead = chapterUpdate.read,
                userBookmark = chapterUpdate.bookmark,
                userLastPageRead = chapterUpdate.lastPageRead,
                remoteChapterNumber = chapterUpdate.chapterNumber,
                remoteOrder = chapterUpdate.sourceOrder,
                stateDateFetch = chapterUpdate.dateFetch,
                remoteDateUpload = chapterUpdate.dateUpload,
                id = chapterUpdate.id,
                version = chapterUpdate.version,
                isSyncing = 0,
                remoteMemo = memo,
                remoteThumbnail = chapterUpdate.thumbnail,
                updateThumbnail = chapterUpdate.isSet(ChapterUpdate::thumbnail),
            )
        }
    }

    override suspend fun removeChaptersWithIds(chapterIds: List<Long>) {
        try {
            database.transaction {
                chapterIds.chunked(SQLITE_VARIABLE_LIMIT).forEach { chunk ->
                    database.chapterQueries.removeChaptersWithIds(chunk)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
        }
    }

    override suspend fun removeChaptersByMangaIds(mangaIds: List<Long>) {
        database.transaction {
            mangaIds.chunked(SQLITE_VARIABLE_LIMIT).forEach { chunk ->
                database.mangaQueries.setIsSyncingForIds(1, chunk)
                database.tsundoku_libraryQueries.suspendAggregates(chunk)
                database.chapterQueries.removeChaptersByMangaIds(chunk)
                database.mangaQueries.resetChapterAggregatesForIds(chunk)
                database.tsundoku_libraryQueries.resumeAggregates(chunk)
                database.mangaQueries.setIsSyncingForIds(0, chunk)
            }
        }
    }

    override suspend fun getChapterByMangaId(mangaId: Long, applyScanlatorFilter: Boolean): List<Chapter> {
        return database.chapterQueries.getChaptersByMangaId(
            mangaId = mangaId,
            applyScanlatorFilter = applyScanlatorFilter.toLong(),
            mapper = ::mapChapter,
        ).awaitAsList()
    }

    override suspend fun getChapterListSnapshot(
        mangaId: Long,
        applyScanlatorFilter: Boolean,
    ): ChapterListSnapshot = database.transactionWithResult {
        ChapterListSnapshot(
            chapters = getChapterByMangaId(mangaId, applyScanlatorFilter),
            structure = novelStructureRepository.get(mangaId),
        )
    }

    override fun getChapterListSnapshotAsFlow(
        mangaId: Long,
        applyScanlatorFilter: Boolean,
    ): Flow<ChapterListSnapshot> {
        // Merge invalidations, not independently read values: a committed row list must never
        // be rendered with membership from another generation. asFlow also signals on subscribe.
        return merge(
            database.chapterQueries.getChaptersByMangaId(
                mangaId,
                applyScanlatorFilter.toLong(),
                ::mapChapter,
            ).asFlow().map { Unit },
            database.novel_structureQueries.getLayoutByMangaId(mangaId).asFlow().map { Unit },
            database.novel_structureQueries.getSectionsByMangaId(mangaId).asFlow().map { Unit },
            database.novel_structureQueries.getChapterSectionsByMangaId(mangaId).asFlow().map { Unit },
        )
            .conflate()
            .map { getChapterListSnapshot(mangaId, applyScanlatorFilter) }
            .distinctUntilChanged()
    }

    override suspend fun getScanlatorsByMangaId(mangaId: Long): List<String> {
        return database.chapterQueries.getScanlatorsByMangaId(mangaId) { it.orEmpty() }.awaitAsList()
    }

    override fun getScanlatorsByMangaIdAsFlow(mangaId: Long): Flow<List<String>> {
        return database.chapterQueries.getScanlatorsByMangaId(mangaId) { it.orEmpty() }.subscribeToList()
    }

    override suspend fun getBookmarkedChaptersByMangaId(mangaId: Long): List<Chapter> {
        return database.chapterQueries.getBookmarkedChaptersByMangaId(
            mangaId,
            ::mapChapter,
        ).awaitAsList()
    }

    override suspend fun getChapterById(id: Long): Chapter? {
        return database.chapterQueries.getChapterById(id, ::mapChapter).awaitAsOneOrNull()
    }

    override suspend fun getChaptersByIds(ids: List<Long>): List<Chapter> {
        if (ids.isEmpty()) return emptyList()
        return database.chapterQueries.getChaptersByIds(ids, ::mapChapter).awaitAsList()
    }

    override suspend fun getChapterByMangaIdAsFlow(mangaId: Long, applyScanlatorFilter: Boolean): Flow<List<Chapter>> {
        return database.chapterQueries.getChaptersByMangaId(
            mangaId = mangaId,
            applyScanlatorFilter = applyScanlatorFilter.toLong(),
            mapper = ::mapChapter,
        ).subscribeToList()
    }

    override suspend fun getChapterByUrlAndMangaId(url: String, mangaId: Long): Chapter? {
        return database.chapterQueries.getChapterByUrlAndMangaId(
            mangaId = mangaId,
            remoteUrl = url,
            mapper = ::mapChapter,
        ).awaitAsOneOrNull()
    }

    override suspend fun findMangaIdsWithChapterNameMatching(query: String): List<Long> {
        return database.chapterQueries.findMangaIdsWithChapterNameMatching(query).awaitAsList()
    }

    override suspend fun getChapterSummaryByMangaId(mangaId: Long): ChapterSummary {
        return database.chapterQueries.getChapterSummaryByMangaId(mangaId) { total, latestChapterNumber ->
            ChapterSummary(
                chapterCount = total,
                latestChapterNumber = latestChapterNumber,
            )
        }.awaitAsOne()
    }

    private fun mapChapter(
        id: Long,
        mangaId: Long,
        remoteUrl: String,
        remoteName: String,
        remoteScanlator: String?,
        remoteChapterNumber: Double,
        remoteDateUpload: Instant?,
        remoteOrder: Long,
        remoteMemo: JsonObject,
        userRead: Boolean,
        userBookmark: Boolean,
        userLastPageRead: Int,
        stateDateFetch: Instant,
        remoteThumbnail: ChapterThumbnail?,
        lastModifiedAt: Long,
        version: Long,
    ): Chapter = Chapter(
        id = id,
        mangaId = mangaId,
        read = userRead,
        bookmark = userBookmark,
        lastPageRead = userLastPageRead,
        dateFetch = stateDateFetch,
        sourceOrder = remoteOrder,
        url = remoteUrl,
        name = remoteName,
        dateUpload = remoteDateUpload,
        chapterNumber = remoteChapterNumber,
        scanlator = remoteScanlator,
        lastModifiedAt = lastModifiedAt,
        version = version,
        memo = remoteMemo,
        thumbnail = remoteThumbnail,
    )

    companion object {
        private const val SQLITE_VARIABLE_LIMIT = 900
    }
}
