package tachiyomi.data.history

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.domain.history.model.ReadingSessionWithRelations
import tachiyomi.domain.history.repository.ReadingSessionRepository
import tachiyomi.domain.manga.model.MangaCover

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ReadingSessionRepositoryImpl(
    private val database: Database,
) : ReadingSessionRepository {

    override suspend fun insert(
        chapterId: Long,
        startedAt: Long,
        endedAt: Long,
        readDuration: Long,
    ) {
        try {
            database.reading_sessionsQueries.insert(
                chapterId = chapterId,
                startedAt = startedAt,
                endedAt = endedAt,
                readDuration = readDuration,
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
        }
    }

    override suspend fun getBetween(
        fromInclusive: Long,
        untilExclusive: Long,
    ): List<ReadingSessionWithRelations> {
        return database.reading_sessionsQueries.getBetweenWithRelations(
            fromInclusive = fromInclusive,
            untilExclusive = untilExclusive,
        ) {
                id,
                chapterId,
                mangaId,
                title,
                thumbnailUrl,
                source,
                favorite,
                coverLastModified,
                chapterName,
                startedAt,
                endedAt,
                readDuration,
            ->
            ReadingSessionWithRelations(
                id = id,
                chapterId = chapterId,
                mangaId = mangaId,
                mangaTitle = title,
                coverData = MangaCover(mangaId, source, favorite, thumbnailUrl, coverLastModified),
                chapterName = chapterName,
                startedAt = startedAt,
                endedAt = endedAt,
                readDuration = readDuration,
            )
        }.awaitAsList()
    }

    override suspend fun getOldestStartedAt(): Long? {
        return database.reading_sessionsQueries.getOldestStartedAt().awaitAsOne().min
    }

    override suspend fun deleteAll(): Boolean {
        return try {
            database.reading_sessionsQueries.deleteAll()
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            false
        }
    }
}
