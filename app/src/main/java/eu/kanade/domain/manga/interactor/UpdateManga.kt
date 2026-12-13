package eu.kanade.domain.manga.interactor

import eu.kanade.domain.manga.model.hasCustomCover
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.track.source.SourceTrackerDispatcher
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.CustomMangaInfo.Companion.writeSourceInto
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.isLocal
import tachiyomi.source.model.SourceMetadata
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.time.ZonedDateTime
import kotlin.time.Clock

class UpdateManga(
    private val mangaRepository: MangaRepository,
    private val fetchInterval: FetchInterval,
    private val getLibraryManga: GetLibraryManga = Injekt.get(),
) {

    private val sourceTrackerDispatcher: SourceTrackerDispatcher by lazy { Injekt.get() }
    private val getManga: GetManga by lazy { Injekt.get() }

    private suspend fun notifySourceTrackerFavorite(mangaId: Long, favorite: Boolean) {
        try {
            val manga = getManga.await(mangaId) ?: return
            if (favorite) {
                sourceTrackerDispatcher.notifyFavorited(manga)
            } else {
                sourceTrackerDispatcher.notifyUnfavorited(manga)
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "SourceTrackerDispatcher favorite fan-out failed" }
        }
    }

    suspend fun await(mangaUpdate: MangaUpdate): Boolean {
        return mangaRepository.update(mangaUpdate)
    }

    suspend fun awaitAll(mangaUpdates: List<MangaUpdate>): Boolean {
        val result = mangaRepository.updateAll(mangaUpdates)
        if (result && mangaUpdates.any { it.favorite != null }) {
            val favoriteChanges = mangaUpdates.filter { it.favorite != null }
            val toAdd = favoriteChanges.filter { it.favorite == true }.map { it.id }
            val toRemove = favoriteChanges.filter { it.favorite == false }.map { it.id }
            if (toAdd.isNotEmpty()) {
                getLibraryManga.addToLibraryBulk(toAdd)
            }
            if (toRemove.isNotEmpty()) {
                getLibraryManga.removeFromLibrary(toRemove)
            }
            toAdd.forEach { notifySourceTrackerFavorite(it, true) }
            toRemove.forEach { notifySourceTrackerFavorite(it, false) }
        }
        return result
    }

    suspend fun awaitUpdateFromSource(
        localManga: Manga,
        remoteManga: SManga,
        manualFetch: Boolean,
        coverCache: CoverCache = Injekt.get(),
        libraryPreferences: LibraryPreferences = Injekt.get(),
        downloadManager: DownloadManager = Injekt.get(),
        onLibraryCacheUpdate: ((Long, (Manga) -> Manga) -> Unit)? = null,
    ): Boolean {
        val remoteTitle = try {
            remoteManga.title
        } catch (_: UninitializedPropertyAccessException) {
            ""
        }

        // if the manga isn't a favorite (or 'update titles' preference is enabled), set its title from source and update in db
        val title =
            if (remoteTitle.isNotEmpty() && (!localManga.favorite || libraryPreferences.updateMangaTitles.get())) {
                remoteTitle
            } else {
                null
            }

        val coverLastModified =
            when {
                // Never refresh covers if the url is empty to avoid "losing" existing covers
                remoteManga.thumbnail_url.isNullOrEmpty() -> null
                !manualFetch && localManga.thumbnailUrl == remoteManga.thumbnail_url -> null
                localManga.isLocal() -> Instant.now().toEpochMilli()
                localManga.hasCustomCover(coverCache) -> {
                    coverCache.deleteFromCache(localManga, false)
                    null
                }
                else -> {
                    coverCache.deleteFromCache(localManga, false)
                    Instant.now().toEpochMilli()
                }
            }

        val thumbnailUrl = remoteManga.thumbnail_url?.takeIf { it.isNotEmpty() }

        // Alternative titles are always merged additively (never removed), so they don't clash with
        // manual edits and aren't gated by the visible-metadata preference.
        val remoteAltTitles = try {
            remoteManga.altTitles
        } catch (_: Exception) {
            emptyList()
        }
        val effectiveTitle = title ?: localManga.title
        val mergedAltTitles = if (remoteAltTitles.isNotEmpty()) {
            (localManga.alternativeTitles + remoteAltTitles)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(effectiveTitle, ignoreCase = true) }
                .distinctBy { it.lowercase(java.util.Locale.ROOT) }
                .takeIf { it != localManga.alternativeTitles }
        } else {
            null
        }

        val sourcePatch = SourceMetadata.work(remoteManga.memo)
        // The live memo and custom-field choice share the write transaction. Lean Library rows
        // omit memo, and a custom edit may have committed while the source request was running.
        val committed = mangaRepository.updateWithMemo(localManga.id) { baseMemo ->
            val custom = CustomMangaInfo.from(baseMemo)
            val updateMetadata = custom != null || libraryPreferences.updateMangaMetadata.get()
            val sourceMemo = sourcePatch?.let { SourceMetadata.mergeWork(baseMemo, it) } ?: baseMemo
            val newMemo = if (custom != null) {
                CustomMangaInfo(
                    author = remoteManga.author,
                    artist = remoteManga.artist,
                    description = remoteManga.description,
                    genre = remoteManga.getGenres(),
                    status = remoteManga.status.toLong(),
                ).writeSourceInto(sourceMemo)
            } else {
                sourceMemo
            }
            MangaUpdate(
                id = localManga.id,
                title = title,
                coverLastModified = coverLastModified,
                author = if (updateMetadata) custom?.author ?: remoteManga.author else localManga.author,
                artist = if (updateMetadata) custom?.artist ?: remoteManga.artist else localManga.artist,
                description = if (updateMetadata) {
                    custom?.description ?: remoteManga.description
                } else {
                    localManga.description
                },
                genre = if (updateMetadata) custom?.genre ?: remoteManga.getGenres() else localManga.genre,
                alternativeTitles = mergedAltTitles,
                thumbnailUrl = thumbnailUrl,
                status = if (updateMetadata) custom?.status ?: remoteManga.status.toLong() else localManga.status,
                memo = newMemo,
                updateStrategy = remoteManga.update_strategy,
                initialized = true,
            )
        } ?: return false
        if (title != null) {
            downloadManager.renameManga(localManga, title)
        }
        if (localManga.favorite) {
            val cacheUpdater: (Manga) -> Manga = { manga ->
                manga.copy(
                    title = title ?: manga.title,
                    thumbnailUrl = thumbnailUrl ?: manga.thumbnailUrl,
                    coverLastModified = coverLastModified ?: manga.coverLastModified,
                    author = committed.author ?: manga.author,
                    artist = committed.artist ?: manga.artist,
                    description = committed.description ?: manga.description,
                    genre = committed.genre ?: manga.genre,
                    status = committed.status ?: manga.status,
                    alternativeTitles = mergedAltTitles ?: manga.alternativeTitles,
                    // Library projections deliberately omit memo. Do not hydrate every lean row
                    // just because a background refresh committed a source snapshot.
                    memo = if (manga.memo.isEmpty()) {
                        manga.memo
                    } else {
                        sourcePatch?.let { SourceMetadata.mergeWork(manga.memo, it) } ?: manga.memo
                    },
                )
            }
            if (onLibraryCacheUpdate != null) {
                onLibraryCacheUpdate(localManga.id, cacheUpdater)
            } else {
                getLibraryManga.applyMangaDetailUpdate(localManga.id, cacheUpdater)
            }
        }
        return true
    }

    suspend fun awaitUpdateFetchInterval(
        manga: Manga,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
        dateTime: LocalDateTime = Clock.System.now().toLocalDateTime(timeZone),
        window: Pair<Long, Long> = fetchInterval.getWindow(dateTime.date, timeZone),
    ): Boolean {
        return mangaRepository.update(
            fetchInterval.toMangaUpdate(manga, dateTime, timeZone, window),
        )
    }

    suspend fun awaitUpdateLastUpdate(mangaId: Long): Boolean {
        return mangaRepository.update(MangaUpdate(id = mangaId, lastUpdate = Clock.System.now().toEpochMilliseconds()))
    }

    suspend fun awaitUpdateCoverLastModified(mangaId: Long): Boolean {
        return mangaRepository.update(
            MangaUpdate(
                id = mangaId,
                coverLastModified = Clock.System.now().toEpochMilliseconds(),
            ),
        )
    }

    suspend fun awaitUpdateFavorite(mangaId: Long, favorite: Boolean): Boolean {
        val dateAdded = when (favorite) {
            true -> Clock.System.now().toEpochMilliseconds()
            false -> 0
        }
        val result = mangaRepository.update(
            MangaUpdate(id = mangaId, favorite = favorite, dateAdded = dateAdded),
        )
        if (result) {
            if (favorite) {
                getLibraryManga.addToLibrary(mangaId)
            } else {
                getLibraryManga.removeFromLibrary(mangaId)
            }
            notifySourceTrackerFavorite(mangaId, favorite)
        }
        return result
    }

    suspend fun awaitUpdateAlternativeTitles(mangaId: Long, alternativeTitles: List<String>): Boolean {
        return mangaRepository.update(
            MangaUpdate(id = mangaId, alternativeTitles = alternativeTitles),
        )
    }

    suspend fun awaitUpdateNotes(mangaId: Long, notes: String): Boolean {
        return mangaRepository.update(
            MangaUpdate(id = mangaId, notes = notes),
        )
    }

    suspend fun awaitUpdateGenre(mangaId: Long, genre: List<String>): Boolean {
        return mangaRepository.update(
            MangaUpdate(id = mangaId, genre = genre),
        )
    }

    suspend fun awaitUpdateTitle(mangaId: Long, title: String): Boolean {
        val result = mangaRepository.update(
            MangaUpdate(id = mangaId, title = title),
        )
        if (result) {
            getLibraryManga.applyMangaDetailUpdate(mangaId) { it.copy(title = title) }
        }
        return result
    }

    suspend fun awaitUpdateDescription(mangaId: Long, description: String): Boolean {
        return mangaRepository.update(
            MangaUpdate(id = mangaId, description = description),
        )
    }

    suspend fun awaitUpdateUrl(mangaId: Long, url: String): Boolean {
        return mangaRepository.update(
            MangaUpdate(id = mangaId, url = url),
        )
    }
}
