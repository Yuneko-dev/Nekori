package eu.kanade.domain.track.interactor

import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.track.interactor.InsertTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AddTracks(
    private val insertTrack: InsertTrack,
    private val getChaptersByMangaId: GetChaptersByMangaId,
) {

    // TODO: update all trackers based on common data
    suspend fun bind(tracker: Tracker, item: Track, mangaId: Long) = withNonCancellableContext<Unit> {
        withIOContext {
            val allChapters = getChaptersByMangaId.await(mangaId)
            val hasReadChapters = allChapters.any { it.read }
            tracker.bind(item, hasReadChapters)

            var track = item.toDomainTrack(idRequired = false) ?: return@withIOContext

            insertTrack.await(track)

            // Merge the tracker's synonyms into the manga's alternative titles for the picker.
            val synonyms = (item as? TrackSearch)?.synonyms.orEmpty()
            if (synonyms.isNotEmpty()) {
                runCatching {
                    val updateManga = Injekt.get<UpdateManga>()
                    val getManga = Injekt.get<GetManga>()
                    val manga = getManga.await(mangaId)
                    if (manga != null) {
                        val merged = (manga.alternativeTitles + synonyms)
                            .map { it.trim() }
                            .filter { it.isNotBlank() && !it.equals(manga.title, ignoreCase = true) }
                            .distinctBy { it.lowercase(java.util.Locale.ROOT) }
                        if (merged != manga.alternativeTitles) {
                            updateManga.awaitUpdateAlternativeTitles(mangaId, merged)
                        }
                    }
                }.onFailure { logcat(LogPriority.WARN, it) { "Failed to merge tracker synonyms for manga $mangaId" } }
            }

            // Update chapter progress if newer chapters marked read locally
            if (hasReadChapters) {
                val latestLocalReadChapterNumber = allChapters
                    .sortedBy { it.chapterNumber }
                    .takeWhile { it.read }
                    .lastOrNull()
                    ?.chapterNumber ?: -1.0

                if (latestLocalReadChapterNumber > track.lastChapterRead) {
                    track = track.copy(
                        lastChapterRead = latestLocalReadChapterNumber,
                    )
                    tracker.setRemoteLastChapterRead(track.toDbTrack(), latestLocalReadChapterNumber.toInt())
                }

                if ((track.startDate?.toEpochMilliseconds() ?: 0L) <= 0L) {
                    val firstReadChapterDate = Injekt.get<GetHistory>().await(mangaId)
                        .mapNotNull { it.readAt?.takeIf { d -> d.toEpochMilliseconds() > 0L } }
                        .minOrNull()

                    firstReadChapterDate?.let {
                        val startDate = it.toEpochMilliseconds()
                        track = track.copy(
                            startDate = it,
                        )
                        tracker.setRemoteStartDate(track.toDbTrack(), startDate)
                    }
                }
            }
        }
    }
}
