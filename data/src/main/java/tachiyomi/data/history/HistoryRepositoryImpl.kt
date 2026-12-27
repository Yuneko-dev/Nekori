package tachiyomi.data.history

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import logcat.LogPriority
import mihon.core.common.extensions.toInstantOrNull
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.history.model.History
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.history.model.MangaReadStats
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.manga.model.MangaCover
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class HistoryRepositoryImpl(
    private val database: Database,
) : HistoryRepository {

    /**
     * Maps direct JOIN query columns to HistoryWithRelations.
     */
    private fun mapHistoryWithRelations(
        id: Long,
        mangaId: Long,
        chapterId: Long,
        title: String,
        thumbnailUrl: String?,
        source: Long,
        favorite: Boolean,
        coverLastModified: Instant?,
        chapterNumber: Double,
        readAt: Long,
        readDuration: Long,
        chapterRead: Boolean,
        lastPageRead: Int,
        isNovel: Boolean,
    ): HistoryWithRelations = HistoryWithRelations(
        id = id,
        chapterId = chapterId,
        mangaId = mangaId,
        title = title,
        chapterNumber = chapterNumber,
        readAt = readAt.toInstantOrNull(),
        readDuration = readDuration,
        chapterRead = chapterRead,
        lastPageRead = lastPageRead,
        isNovel = isNovel,
        coverData = MangaCover(
            mangaId = mangaId,
            sourceId = source,
            isMangaFavorite = favorite,
            url = thumbnailUrl,
            lastModified = coverLastModified,
        ),
    )

    override fun getHistory(query: String, limit: Long): Flow<List<HistoryWithRelations>> {
        return database.historyQueries.getHistoryWithRelations(
            query,
            limit,
            ::mapHistoryWithRelations,
        ).subscribeToList()
    }

    override fun getHistoryGrouped(query: String, limit: Long): Flow<List<HistoryWithRelations>> {
        return database.historyQueries.getHistoryWithRelationsGrouped(
            query,
            limit,
            ::mapHistoryWithRelations,
        ).subscribeToList()
    }

    override suspend fun getLastHistory(): HistoryWithRelations? {
        return database.historyQueries.getLatestHistory(::mapHistoryWithRelations).awaitAsOneOrNull()
    }

    override suspend fun getTotalReadDuration(): Long {
        return database.historyQueries.getReadDuration().awaitAsOne()
    }

    override suspend fun getMostReadManga(limit: Long): List<MangaReadStats> {
        return database.historyQueries.getMostReadManga(limit) {
                mangaId,
                title,
                thumbnailUrl,
                source,
                favorite,
                coverLastModified,
                readDuration,
                chapterCount,
                lastRead,
                readChapterCount,
                totalChapterCount,
                sessionCount,
                sessionDuration,
            ->
            MangaReadStats(
                mangaId = mangaId,
                title = title,
                coverData = MangaCover(mangaId, source, favorite, thumbnailUrl, coverLastModified),
                readDuration = readDuration,
                chapterCount = chapterCount,
                lastRead = lastRead,
                readChapterCount = readChapterCount,
                totalChapterCount = totalChapterCount,
                sessionCount = sessionCount,
                sessionDuration = sessionDuration,
            )
        }.awaitAsList()
    }

    override suspend fun getHistoryByMangaId(mangaId: Long): List<History> {
        return database.historyQueries.getHistoryByMangaId(mangaId, HistoryMapper::mapHistory).awaitAsList()
    }

    override suspend fun resetHistory(historyId: Long): Boolean = removeHistory {
        database.historyQueries.resetHistoryById(historyId)
    }

    override suspend fun resetHistoryByMangaId(mangaId: Long): Boolean = removeHistory {
        database.historyQueries.resetHistoryByMangaId(mangaId).await()
    }

    override suspend fun deleteAllHistory(): Boolean = removeHistory {
        database.historyQueries.removeAllHistory().await()
    }

    private suspend inline fun removeHistory(action: () -> Unit): Boolean {
        return try {
            action()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
            false
        }
    }

    override suspend fun upsertHistory(historyUpdate: HistoryUpdate) {
        try {
            database.historyQueries.upsert(
                readAt = historyUpdate.readAt,
                readDuration = historyUpdate.sessionReadDuration,
                chapterId = historyUpdate.chapterId,
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun upsertHistoryTimeRead(historyUpdate: HistoryUpdate) {
        try {
            database.historyQueries.upsertTimeRead(
                readAt = historyUpdate.readAt,
                readDuration = historyUpdate.sessionReadDuration,
                chapterId = historyUpdate.chapterId,
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }
}
