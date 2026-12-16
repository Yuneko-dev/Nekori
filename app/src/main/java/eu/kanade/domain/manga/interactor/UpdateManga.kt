package eu.kanade.domain.manga.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.manga.model.hasCustomCover
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.CustomMangaInfo.Companion.writeSourceInto
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.isLocal
import tachiyomi.source.model.SourceMetadata
import kotlin.time.Clock
import kotlin.time.Instant

class UpdateManga private constructor(
    private val mangaRepository: MangaRepository,
    private val fetchInterval: FetchInterval,
    private val getLibraryManga: GetLibraryManga,
    private val defaultCoverCache: CoverCache?,
    private val defaultLibraryPreferences: LibraryPreferences?,
    private val defaultDownloadManager: DownloadManager?,
    @Suppress("UNUSED_PARAMETER") unused: Boolean,
) {
    @Inject
    constructor(
        mangaRepository: MangaRepository,
        fetchInterval: FetchInterval,
        getLibraryManga: GetLibraryManga,
        coverCache: CoverCache,
        libraryPreferences: LibraryPreferences,
        downloadManager: DownloadManager,
    ) : this(
        mangaRepository = mangaRepository,
        fetchInterval = fetchInterval,
        getLibraryManga = getLibraryManga,
        defaultCoverCache = coverCache,
        defaultLibraryPreferences = libraryPreferences,
        defaultDownloadManager = downloadManager,
        unused = true,
    )

    constructor(
        mangaRepository: MangaRepository,
        fetchInterval: FetchInterval,
        getLibraryManga: GetLibraryManga,
    ) : this(
        mangaRepository = mangaRepository,
        fetchInterval = fetchInterval,
        getLibraryManga = getLibraryManga,
        defaultCoverCache = null,
        defaultLibraryPreferences = null,
        defaultDownloadManager = null,
        unused = false,
    )

    suspend fun await(mangaUpdate: MangaUpdate): Boolean {
        return mangaRepository.update(mangaUpdate)
    }

    suspend fun awaitAll(mangaUpdates: List<MangaUpdate>): Boolean {
        val result = mangaRepository.updateAll(mangaUpdates)
        if (result && mangaUpdates.any { it.isSet(MangaUpdate::favoriteAt) }) {
            val favoriteChanges = mangaUpdates.filter { it.isSet(MangaUpdate::favoriteAt) }
            val toAdd = favoriteChanges.filter { it.favoriteAt != null }.map { it.id }
            val toRemove = favoriteChanges.filter { it.favoriteAt == null }.map { it.id }
            if (toAdd.isNotEmpty()) {
                getLibraryManga.addToLibraryBulk(toAdd)
            }
            if (toRemove.isNotEmpty()) {
                getLibraryManga.removeFromLibrary(toRemove)
            }
        }
        return result
    }

    suspend fun awaitUpdateFromSource(
        localManga: Manga,
        remoteManga: SManga,
        manualFetch: Boolean,
        coverCache: CoverCache = checkNotNull(defaultCoverCache),
        libraryPreferences: LibraryPreferences = checkNotNull(defaultLibraryPreferences),
        downloadManager: DownloadManager = checkNotNull(defaultDownloadManager),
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
                localManga.isLocal() -> Clock.System.now()
                localManga.hasCustomCover(coverCache) -> {
                    coverCache.deleteFromCache(localManga, false)
                    null
                }
                else -> {
                    coverCache.deleteFromCache(localManga, false)
                    Clock.System.now()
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
            MangaUpdate(localManga.id) {
                this.title = title
                this.coverLastModified = coverLastModified
                author = if (updateMetadata) custom?.author ?: remoteManga.author else localManga.author
                artist = if (updateMetadata) custom?.artist ?: remoteManga.artist else localManga.artist
                description = if (updateMetadata) {
                    custom?.description ?: remoteManga.description
                } else {
                    localManga.description
                }
                genre = if (updateMetadata) custom?.genre ?: remoteManga.getGenres() else localManga.genre
                alternativeTitles = mergedAltTitles
                this.thumbnailUrl = thumbnailUrl
                status = if (updateMetadata) custom?.status ?: remoteManga.status.toLong() else localManga.status
                memo = newMemo
                updateStrategy = remoteManga.update_strategy
                initialized = true
            }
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
        window: ClosedRange<Instant>? = fetchInterval.getWindow(dateTime.date, timeZone),
        foundRelease: Boolean = false,
    ): Boolean {
        return mangaRepository.update(
            fetchInterval.withFetchInterval(manga, dateTime, timeZone, window, foundRelease),
        )
    }

    suspend fun awaitUpdateLastUpdate(mangaId: Long): Boolean {
        return mangaRepository.update(MangaUpdate(mangaId) { lastUpdate = Clock.System.now() })
    }

    suspend fun awaitUpdateCoverLastModified(mangaId: Long): Boolean {
        return mangaRepository.update(
            MangaUpdate(mangaId) {
                coverLastModified = Clock.System.now()
            },
        )
    }

    suspend fun awaitUpdateFavorite(mangaId: Long, favorite: Boolean): Boolean {
        val favoriteAt = when (favorite) {
            true -> Clock.System.now()
            false -> null
        }
        val result = mangaRepository.update(
            MangaUpdate(mangaId) {
                this.favoriteAt = favoriteAt
            },
        )
        if (result) {
            if (favorite) {
                getLibraryManga.addToLibrary(mangaId)
            } else {
                getLibraryManga.removeFromLibrary(mangaId)
            }
        }
        return result
    }

    suspend fun awaitUpdateAlternativeTitles(mangaId: Long, alternativeTitles: List<String>): Boolean {
        return mangaRepository.update(
            MangaUpdate(mangaId) { this.alternativeTitles = alternativeTitles },
        )
    }

    suspend fun awaitUpdateNotes(mangaId: Long, notes: String): Boolean {
        return mangaRepository.update(
            MangaUpdate(mangaId) { this.notes = notes },
        )
    }

    suspend fun awaitUpdateGenre(mangaId: Long, genre: List<String>): Boolean {
        return mangaRepository.update(
            MangaUpdate(mangaId) { this.genre = genre },
        )
    }

    suspend fun awaitUpdateTitle(mangaId: Long, title: String): Boolean {
        val result = mangaRepository.update(
            MangaUpdate(mangaId) { this.title = title },
        )
        if (result) {
            getLibraryManga.applyMangaDetailUpdate(mangaId) { it.copy(title = title) }
        }
        return result
    }

    suspend fun awaitUpdateDescription(mangaId: Long, description: String): Boolean {
        return mangaRepository.update(
            MangaUpdate(mangaId) { this.description = description },
        )
    }

    suspend fun awaitUpdateUrl(mangaId: Long, url: String): Boolean {
        return mangaRepository.update(
            MangaUpdate(mangaId) { this.url = url },
        )
    }
}
