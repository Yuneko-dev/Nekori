package eu.kanade.tachiyomi.data.backup.restore.restorers

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.Inject
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovelStructure
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import tachiyomi.data.Database
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelSection
import tachiyomi.domain.novel.model.NovelStructureSnapshot
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.source.model.SourceMetadata
import kotlin.math.max
import kotlin.time.Clock
import kotlin.time.Instant

@Inject
class MangaRestorer(
    private val database: Database,
    private val getCategories: GetCategories,
    private val getMangaByUrlAndSourceId: GetMangaByUrlAndSourceId,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val updateManga: UpdateManga,
    private val getTracks: GetTracks,
    private val insertTrack: InsertTrack,
    private val novelStructureRepository: NovelStructureRepository,
    private val fetchInterval: FetchInterval,
) {

    private val timeZone = TimeZone.currentSystemDefault()
    private val now = Clock.System.now().toLocalDateTime(timeZone)
    private val currentFetchWindow = fetchInterval.getWindow(now.date, timeZone)

    suspend fun restore(
        backupManga: BackupManga,
        backupCategories: List<BackupCategory>,
    ): Long {
        return database.transactionWithResult {
            restoreEntry(backupManga, backupCategories)
        }
    }

    suspend fun restore(
        backupMangas: List<BackupManga>,
        backupCategories: List<BackupCategory>,
    ): List<Long> {
        return database.transactionWithResult {
            backupMangas.map { backupManga ->
                currentCoroutineContext().ensureActive()
                restoreEntry(backupManga, backupCategories)
            }
        }
    }

    private suspend fun restoreEntry(
        backupManga: BackupManga,
        backupCategories: List<BackupCategory>,
    ): Long {
        val dbManga = findExistingManga(backupManga)
        val manga = backupManga.getMangaImpl()
        val restoredManga = if (dbManga == null) {
            restoreNewManga(manga)
        } else {
            restoreExistingManga(manga, dbManga)
        }

        restoreMangaDetails(
            manga = restoredManga,
            chapters = backupManga.chapters,
            categories = backupManga.categories,
            backupCategories = backupCategories,
            history = backupManga.history,
            tracks = backupManga.tracking,
            excludedScanlators = backupManga.excludedScanlators,
        )
        restoreNovelStructure(
            manga = restoredManga,
            structure = backupManga.novelStructure,
            createDefault = dbManga == null,
        )
        restoreReadingSessions(restoredManga, backupManga.chapters)
        return restoredManga.id
    }

    private suspend fun findExistingManga(backupManga: BackupManga): Manga? {
        return getMangaByUrlAndSourceId.await(backupManga.url, backupManga.source)
    }

    private suspend fun restoreExistingManga(manga: Manga, dbManga: Manga): Manga {
        val preferBackup = manga.version > dbManga.version
        val restored = if (preferBackup) {
            dbManga.copyFrom(manga)
        } else {
            manga.copyFrom(dbManga)
        }
        return updateManga(
            restored.copy(
                id = dbManga.id,
                memo = restoredSourceMemo(dbManga.memo, manga.memo, preferBackup),
                nextUpdate = dbManga.nextUpdate ?: manga.nextUpdate,
            ),
        )
    }

    private fun Manga.copyFrom(newer: Manga): Manga {
        return this.copy(
            favoriteAt = this.favoriteAt ?: newer.favoriteAt,
            favoriteModifiedAt = newer.favoriteModifiedAt ?: this.favoriteModifiedAt,
            author = newer.author,
            artist = newer.artist,
            description = newer.description,
            genre = newer.genre,
            thumbnailUrl = newer.thumbnailUrl,
            status = newer.status,
            initialized = this.initialized || newer.initialized,
            version = newer.version,
        )
    }

    suspend fun updateManga(manga: Manga): Manga {
        database.mangaQueries.update(
            sourceId = manga.source,
            remoteUrl = manga.url,
            remoteTitle = manga.title,
            remoteAlternativeTitles = manga.alternativeTitles.takeIf { it.isNotEmpty() },
            remoteAuthor = manga.author,
            remoteArtist = manga.artist,
            remoteDescription = manga.description,
            remoteGenre = manga.genre,
            remoteStatus = manga.status,
            remoteCover = manga.thumbnailUrl,
            remoteUpdateStrategy = manga.updateStrategy,
            remoteMemo = manga.memo,
            userFavoriteAtSet = true,
            userFavoriteAt = manga.favoriteAt,
            favoriteModifiedAt = manga.favoriteModifiedAt,
            userNotes = manga.notes,
            userReaderFlags = manga.viewerFlags,
            userChapterFlags = manga.chapterFlags,
            stateChapterLastUpdate = manga.lastUpdate,
            stateChapterNextUpdate = manga.nextUpdate,
            stateChapterFetchInterval = null,
            stateCoverLastModified = manga.coverLastModified,
            stateInitialized = manga.initialized,
            version = manga.version,
            isSyncing = 1,
            stateIsNovel = manga.isNovel,
            id = manga.id,
        )
        return manga
    }

    private suspend fun restoreNewManga(
        manga: Manga,
    ): Manga {
        return manga.copy(
            id = insertManga(manga),
        )
    }

    private suspend fun restoreChapters(manga: Manga, backupChapters: List<BackupChapter>) {
        val dbChaptersByUrl = getChaptersByMangaId.await(manga.id)
            .associateBy { it.url }

        val (existingChapters, newChapters) = backupChapters
            .map { it.toChapterImpl().copy(mangaId = manga.id) }
            .groupBy { it.url }
            .map { (_, copies) ->
                copies.reduce { kept, other ->
                    kept.copy(
                        read = kept.read || other.read,
                        bookmark = kept.bookmark || other.bookmark,
                        lastPageRead = max(kept.lastPageRead, other.lastPageRead),
                    )
                }
            }
            .mapNotNull { chapterValue ->
                var chapter = chapterValue

                val dbChapter = dbChaptersByUrl[chapter.url]
                    ?: // New chapter
                    return@mapNotNull chapter

                chapter = chapter.copy(
                    memo = restoredSourceMemo(
                        dbChapter.memo,
                        chapter.memo,
                        chapter.version > dbChapter.version,
                        isChapter = true,
                    ),
                )

                if (chapter.forComparison() == dbChapter.forComparison()) {
                    // Same state; skip
                    return@mapNotNull null
                }

                // Update to an existing chapter
                var updatedChapter = chapter
                    .copyFrom(dbChapter)
                    .copy(
                        id = dbChapter.id,
                        bookmark = chapter.bookmark || dbChapter.bookmark,
                        version = max(chapter.version, dbChapter.version),
                        thumbnail = dbChapter.thumbnail ?: chapter.thumbnail,
                    )
                if (dbChapter.read && !updatedChapter.read) {
                    updatedChapter = updatedChapter.copy(
                        read = true,
                        lastPageRead = dbChapter.lastPageRead,
                    )
                } else if (updatedChapter.lastPageRead == 0 && dbChapter.lastPageRead != 0) {
                    updatedChapter = updatedChapter.copy(
                        lastPageRead = dbChapter.lastPageRead,
                    )
                }
                updatedChapter
            }
            .partition { it.id > 0 }

        insertNewChapters(newChapters)
        updateExistingChapters(existingChapters)
    }

    private fun Chapter.forComparison() =
        this.copy(
            id = 0L,
            mangaId = 0L,
            dateFetch = Instant.DISTANT_PAST,
            dateUpload = null,
            lastModifiedAt = 0L,
            version = 0L,
        )

    private suspend fun insertNewChapters(chapters: List<Chapter>) {
        database.transaction {
            chapters.forEach { chapter ->
                database.chapterQueries.insert(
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
                )
            }
        }
    }

    private suspend fun updateExistingChapters(chapters: List<Chapter>) {
        database.transaction {
            chapters.forEach { chapter ->
                database.chapterQueries.update(
                    mangaId = null,
                    remoteUrl = null,
                    remoteName = null,
                    remoteScanlator = null,
                    userRead = chapter.read,
                    userBookmark = chapter.bookmark,
                    userLastPageRead = chapter.lastPageRead,
                    remoteChapterNumber = null,
                    remoteOrder = null,
                    stateDateFetch = null,
                    remoteDateUpload = null,
                    version = chapter.version,
                    isSyncing = 0,
                    remoteMemo = chapter.memo,
                    updateThumbnail = chapter.thumbnail != null,
                    remoteThumbnail = chapter.thumbnail,
                    id = chapter.id,
                )
            }
        }
    }

    /**
     * Inserts manga and returns id
     *
     * @return id of [Manga], null if not found
     */
    private suspend fun insertManga(manga: Manga): Long {
        return database.mangaQueries.insertReturningId(
            sourceId = manga.source,
            remoteUrl = manga.url,
            remoteTitle = manga.title,
            remoteAuthor = manga.author,
            remoteArtist = manga.artist,
            remoteDescription = manga.description,
            remoteGenre = manga.genre,
            remoteStatus = manga.status,
            remoteCover = manga.thumbnailUrl,
            remoteUpdateStrategy = manga.updateStrategy,
            remoteMemo = manga.memo,
            userFavoriteAt = manga.favoriteAt,
            userNotes = manga.notes,
            userReaderFlags = manga.viewerFlags,
            userChapterFlags = manga.chapterFlags,
            stateChapterLastUpdate = manga.lastUpdate,
            stateChapterNextUpdate = manga.nextUpdate,
            stateChapterFetchInterval = 0L,
            stateCoverLastModified = manga.coverLastModified,
            stateInitialized = manga.initialized,
            remoteAlternativeTitles = manga.alternativeTitles,
            stateIsNovel = manga.isNovel,
            favoriteModifiedAt = manga.favoriteModifiedAt,
            version = manga.version,
        )
            .awaitAsOne()
    }

    private suspend fun restoreMangaDetails(
        manga: Manga,
        chapters: List<BackupChapter>,
        categories: List<Long>,
        backupCategories: List<BackupCategory>,
        history: List<BackupHistory>,
        tracks: List<BackupTracking>,
        excludedScanlators: List<String>,
    ): Manga {
        restoreCategories(manga, categories, backupCategories)
        restoreChapters(manga, chapters)
        restoreTracking(manga, tracks)
        restoreHistory(manga, history)
        restoreExcludedScanlators(manga, excludedScanlators)
        val mangaUpdate = fetchInterval.withFetchInterval(manga, now, timeZone, currentFetchWindow).apply {
            // A next update still ahead was worked out with the chapters the backup came from
            manga.nextUpdate
                ?.takeIf { it >= currentFetchWindow.start }
                ?.let { nextUpdate = it }
        }
        updateManga.await(mangaUpdate)
        return manga
    }

    /**
     * Restores the categories a manga is in.
     *
     * @param manga the manga whose categories have to be restored.
     * @param categories the categories to restore.
     */
    private suspend fun restoreCategories(
        manga: Manga,
        categories: List<Long>,
        backupCategories: List<BackupCategory>,
    ) {
        val dbCategories = getCategories.await()
        val dbCategoriesByName = dbCategories.groupBy { it.name }

        val backupCategoriesByOrder = backupCategories.associateBy { it.order }

        val categoryIdsToRestore = categories.mapNotNull { backupCategoryOrder ->
            backupCategoriesByOrder[backupCategoryOrder]?.let { backupCategory ->
                dbCategoriesByName[backupCategory.name].orEmpty()
                    .restoreMatchForManga(backupCategory.contentType, manga.isNovel)?.id
            }
        }.distinct()

        if (categoryIdsToRestore.isNotEmpty()) {
            database.transaction {
                database.manga_categoryQueries.deleteMangaCategoryByMangaId(manga.id)
                categoryIdsToRestore.forEach { categoryId ->
                    database.manga_categoryQueries.insert(manga.id, categoryId)
                }
            }
        }
    }

    private suspend fun restoreHistory(manga: Manga, backupHistory: List<BackupHistory>) {
        if (backupHistory.isEmpty()) return

        val chaptersByUrl = getChaptersByMangaId.await(manga.id).associateBy { it.url }
        val existingHistory = database.historyQueries.getHistoryByMangaId(manga.id)
            .awaitAsList()
            .associateBy { it.chapter_id }

        val toUpdate = backupHistory
            .filter { it.url in chaptersByUrl }
            .groupBy { chaptersByUrl.getValue(it.url).id }
            .map { (chapterId, copies) ->
                val readAt = copies.maxOf { it.lastRead }.takeIf { it > 0L }?.let { Instant.fromEpochMilliseconds(it) }
                val readDuration = copies.sumOf { it.readDuration }
                val dbHistory = existingHistory[chapterId]

                if (dbHistory == null) {
                    Triple(chapterId, readAt, readDuration)
                } else {
                    Triple(
                        dbHistory.chapter_id,
                        max(readAt?.toEpochMilliseconds() ?: 0L, dbHistory.read_at?.toEpochMilliseconds() ?: 0L)
                            .takeIf { it > 0L }
                            ?.let { Instant.fromEpochMilliseconds(it) },
                        max(readDuration, dbHistory.read_duration) - dbHistory.read_duration,
                    )
                }
            }

        if (toUpdate.isEmpty()) return
        database.transaction {
            toUpdate.forEach { (chapterId, readAt, readDuration) ->
                database.historyQueries.upsert(
                    readAt = readAt,
                    readDuration = readDuration,
                    chapterId = chapterId,
                )
            }
        }
    }

    private suspend fun restoreTracking(manga: Manga, backupTracks: List<BackupTracking>) {
        val dbTrackByTrackerId = getTracks.await(manga.id).associateBy { it.trackerId }

        val (existingTracks, newTracks) = backupTracks
            .mapNotNull {
                val track = it.getTrackImpl()
                val dbTrack = dbTrackByTrackerId[track.trackerId]
                    ?: // New track
                    return@mapNotNull track.copy(
                        id = 0, // Let DB assign new ID
                        mangaId = manga.id,
                    )

                if (track.lastChapterRead <= dbTrack.lastChapterRead) {
                    return@mapNotNull null
                }

                // Update to an existing track
                dbTrack.copy(
                    lastChapterRead = track.lastChapterRead,
                )
            }
            .partition { it.id > 0 }

        if (newTracks.isNotEmpty()) {
            insertTrack.awaitAll(newTracks)
        }

        if (existingTracks.isEmpty()) return
        database.transaction {
            existingTracks.forEach { track ->
                database.manga_trackQueries.update(
                    mangaId = track.mangaId,
                    trackerId = track.trackerId,
                    remoteId = track.remoteId,
                    remoteUrl = track.remoteUrl,
                    libraryId = track.libraryId,
                    title = track.title,
                    lastChapterRead = track.lastChapterRead,
                    totalChapters = track.totalChapters,
                    status = track.status,
                    score = track.score,
                    startDate = track.startDate,
                    finishDate = track.finishDate,
                    private = track.private,
                    id = track.id,
                )
            }
        }
    }

    /**
     * Restores the excluded scanlators for the manga.
     *
     * @param manga the manga whose excluded scanlators have to be restored.
     * @param excludedScanlators the excluded scanlators to restore.
     */
    private suspend fun restoreExcludedScanlators(manga: Manga, excludedScanlators: List<String>) {
        if (excludedScanlators.isEmpty()) return
        val existingExcludedScanlators = database.excluded_scanlatorQueries
            .getExcludedScanlatorsByMangaId(manga.id)
            .awaitAsList()
        val toInsert = excludedScanlators.filter { it !in existingExcludedScanlators }
        if (toInsert.isEmpty()) return
        toInsert.forEach { database.excluded_scanlatorQueries.insert(manga.id, it) }
    }

    private suspend fun restoreNovelStructure(
        manga: Manga,
        structure: BackupNovelStructure?,
        createDefault: Boolean,
    ) {
        if (structure == null && !createDefault) return
        val chapters = getChaptersByMangaId.await(manga.id)
        val chaptersByUrl = chapters.associateBy { it.url }
        val snapshot = if (structure == null) {
            NovelStructureSnapshot(
                layout = NovelLayout.FLAT,
                totalPages = 0,
                sections = listOf(
                    NovelSection(
                        name = DEFAULT_SECTION,
                        pageNumber = null,
                        path = null,
                        cover = null,
                        chapterIds = chapters.sortedBy { it.sourceOrder }.map { it.id },
                    ),
                ),
            )
        } else {
            val layout = structure.novelLayout()
            require(
                if (layout == NovelLayout.PAGED) {
                    structure.totalPages >= 1
                } else {
                    structure.totalPages == 0L
                },
            ) {
                "Invalid novel structure totalPages"
            }
            NovelStructureSnapshot(
                layout = layout,
                totalPages = structure.totalPages,
                sections = structure.sections.map { section ->
                    if (layout == NovelLayout.PAGED) {
                        require(section.pageNumber != null && section.name == section.pageNumber.toString()) {
                            "Invalid paged novel section: ${section.name}"
                        }
                    }
                    NovelSection(
                        name = section.name,
                        pageNumber = section.pageNumber,
                        path = section.path,
                        cover = section.cover,
                        chapterIds = section.chapterUrls.mapNotNull { chaptersByUrl[it]?.id },
                    )
                },
            )
        }
        novelStructureRepository.replaceSnapshot(manga.id, snapshot)
    }

    private suspend fun restoreReadingSessions(manga: Manga, chapters: List<BackupChapter>) {
        val chapterIdsByUrl = getChaptersByMangaId.await(manga.id).associate { it.url to it.id }
        chapters.forEach chapterLoop@{ chapter ->
            val chapterId = chapterIdsByUrl[chapter.url] ?: return@chapterLoop
            val existing = database.reading_sessionsQueries.getByChapterId(chapterId)
                .awaitAsList()
                .mapTo(mutableSetOf()) { Triple(it.started_at, it.ended_at, it.read_duration) }
            chapter.readingSessions.forEach sessionLoop@{ session ->
                val identity = Triple(session.startedAt, session.endedAt, session.readDuration)
                if (session.endedAt < session.startedAt || session.readDuration < 0 || !existing.add(identity)) {
                    return@sessionLoop
                }
                database.reading_sessionsQueries.insert(
                    chapterId = chapterId,
                    startedAt = session.startedAt,
                    endedAt = session.endedAt,
                    readDuration = session.readDuration,
                )
            }
        }
    }

    /** Local unrelated keys win; only source fields follow row version (ties remain local). */
    private fun restoredSourceMemo(
        local: JsonObject,
        backup: JsonObject,
        preferBackup: Boolean,
        isChapter: Boolean = false,
    ): JsonObject {
        val key = if (isChapter) SourceMetadata.CHAPTER_KEY else SourceMetadata.WORK_KEY
        var merged = buildJsonObject {
            backup.forEach { (key, value) -> put(key, value) }
            local.forEach { (key, value) -> put(key, value) }
            val old = backup[key] as? JsonObject
            val current = local[key] as? JsonObject
            if (old != null && current != null) {
                put(
                    key,
                    buildJsonObject {
                        old.forEach { (name, value) -> put(name, value) }
                        current.forEach { (name, value) -> put(name, value) }
                    },
                )
            }
        }
        val priority = if (preferBackup) listOf(local, backup) else listOf(backup, local)
        priority.forEach { memo ->
            if (isChapter) {
                SourceMetadata.chapter(memo)?.let { merged = SourceMetadata.mergeChapter(merged, it) }
            } else {
                SourceMetadata.work(memo)?.let { merged = SourceMetadata.mergeWork(merged, it) }
            }
        }
        return merged
    }

    private companion object {
        const val DEFAULT_SECTION = "Default"
    }
}
