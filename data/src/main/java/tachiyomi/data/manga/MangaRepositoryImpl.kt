@file:Suppress("ktlint:standard:max-line-length", "ktlint:standard:property-naming")

package tachiyomi.data.manga

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import logcat.LogPriority
import mihon.core.common.extensions.EMPTY
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.AlternativeTitlesColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.data.subscribeToOne
import tachiyomi.data.subscribeToOneOrNull
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.library.model.LibraryMangaForUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaSelectionMetric
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.repository.DuplicateGroup
import tachiyomi.domain.manga.repository.DuplicatePair
import tachiyomi.domain.manga.repository.FavoriteMetadataMatches
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.model.SourceMetadata
import kotlin.time.Clock
import kotlin.time.Instant

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class MangaRepositoryImpl private constructor(
    private val database: Database,
    private val libraryPreferences: LibraryPreferences?,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) : MangaRepository {

    @Inject
    constructor(
        database: Database,
        libraryPreferences: LibraryPreferences,
    ) : this(
        database = database,
        libraryPreferences = libraryPreferences,
        marker = Unit,
    )

    constructor(database: Database) : this(
        database = database,
        libraryPreferences = null,
        marker = Unit,
    )

    override suspend fun getMangaById(id: Long): Manga {
        return database.mangaQueries.getMangaById(id, MangaMapper::mapManga).awaitAsOne()
    }

    override suspend fun getMangaByIdOrNull(id: Long): Manga? = getMangasByIds(listOf(id)).firstOrNull()

    override suspend fun isFavorite(id: Long): Boolean {
        return database.mangaQueries.getFavoriteById(id).awaitAsOneOrNull() == true
    }

    override suspend fun getMangasByIds(ids: List<Long>): List<Manga> {
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(SQLITE_VARIABLE_LIMIT).flatMap { chunk ->
            database.mangaQueries.getMangasByIds(chunk, MangaMapper::mapManga).awaitAsList()
        }
    }

    override suspend fun clearDescriptionsForMangaIds(ids: List<Long>) {
        clearFieldsForMangaIds(ids) { database.mangaQueries.clearDescriptionsForIds(it) }
    }

    override suspend fun clearGenresForMangaIds(ids: List<Long>) {
        clearFieldsForMangaIds(ids) { database.mangaQueries.clearGenresForIds(it) }
    }

    override suspend fun clearDescriptionsAndGenresForMangaIds(ids: List<Long>) {
        clearFieldsForMangaIds(ids) { database.mangaQueries.clearDescriptionsAndGenresForIds(it) }
    }

    override suspend fun clearCoversForMangaIds(ids: List<Long>, coverLastModified: Instant) {
        clearFieldsForMangaIds(ids) { database.mangaQueries.clearThumbnailsForIds(coverLastModified, it) }
    }

    private suspend fun clearFieldsForMangaIds(ids: List<Long>, statement: suspend (List<Long>) -> Unit) {
        if (ids.isEmpty()) return
        // The clear worker uses completion as authorization for subsequent library removal.
        // A failed transaction must reach that worker, not look like a completed clear.
        database.transaction {
            ids.chunked(SQLITE_VARIABLE_LIMIT).forEach { statement(it) }
        }
    }

    override suspend fun getMangaByIdAsFlow(id: Long): Flow<Manga> {
        return database.mangaQueries.getMangaById(id, MangaMapper::mapManga).subscribeToOne()
    }

    override suspend fun getMemo(mangaId: Long): JsonObject {
        return database.mangaQueries.getMemoById(mangaId).awaitAsOneOrNull() ?: JsonObject.EMPTY
    }

    override suspend fun updateWithMemo(
        mangaId: Long,
        buildUpdate: (JsonObject) -> MangaUpdate?,
    ): MangaUpdate? {
        val committed = try {
            database.transactionWithResult<MangaUpdate?> {
                val memo = database.mangaQueries.getMemoById(mangaId).awaitAsOneOrNull()
                    ?: return@transactionWithResult null
                val update = buildUpdate(memo) ?: return@transactionWithResult null
                require(update.id == mangaId) { "Memo update changed row identity" }
                writeUpdates(update)
                update
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "Memo update failed (${e.javaClass.simpleName})" }
            null
        }
        if (committed != null) updatesCommitted(arrayOf(committed))
        return committed
    }

    override suspend fun getMangaByUrlAndSourceId(url: String, sourceId: Long): Manga? {
        return database.mangaQueries.getMangaByUrlAndSource(
            sourceId = sourceId,
            remoteUrl = url,
            mapper = MangaMapper::mapManga,
        ).awaitAsOneOrNull()
    }

    override suspend fun getLiteMangaByUrlAndSourceId(url: String, sourceId: Long): Manga? {
        return database.mangaQueries.getLiteMangaByUrlAndSource(
            sourceId = sourceId,
            remoteUrl = url,
        ) {
                id,
                source,
                remoteUrl,
                remoteTitle,
                remoteCover,
                userFavoriteAt,
                stateChapterLastUpdate,
                stateChapterNextUpdate,
                stateCoverLastModified,
            ->
            Manga(
                id = id,
                source = source,
                lastUpdate = stateChapterLastUpdate,
                nextUpdate = stateChapterNextUpdate,
                fetchInterval = 0,
                favoriteAt = userFavoriteAt,
                viewerFlags = 0,
                chapterFlags = 0,
                coverLastModified = stateCoverLastModified,
                url = remoteUrl,
                title = remoteTitle,
                alternativeTitles = emptyList(),
                artist = null,
                author = null,
                description = null,
                genre = null,
                status = 0,
                thumbnailUrl = remoteCover,
                updateStrategy = eu.kanade.tachiyomi.source.model.UpdateStrategy.ALWAYS_UPDATE,
                initialized = false,
                lastModifiedAt = 0,
                favoriteModifiedAt = null,
                version = 0,
                notes = "",
                isNovel = false,
                memo = JsonObject.EMPTY,
            )
        }.awaitAsOneOrNull()
    }

    override fun getMangaByUrlAndSourceIdAsFlow(url: String, sourceId: Long): Flow<Manga?> {
        return database.mangaQueries.getMangaByUrlAndSource(
            sourceId = sourceId,
            remoteUrl = url,
            mapper = MangaMapper::mapManga,
        ).subscribeToOneOrNull()
    }

    override suspend fun getFavorites(): List<Manga> {
        return database.mangaQueries.getFavorites(MangaMapper::mapManga).awaitAsList()
    }

    override suspend fun getFavoritesPaged(limit: Long, offset: Long): List<Manga> {
        return database.mangaQueries.getFavoritesPaged(limit, offset, MangaMapper::mapManga).awaitAsList()
    }

    override suspend fun getFavoritesCount(): Long {
        return database.mangaQueries.getFavoritesCount().awaitAsOne()
    }

    override suspend fun getNovelFavoritesCount(): Long {
        return database.mangaQueries.getNovelFavoritesCount().awaitAsOne()
    }

    override suspend fun getFavoritesEntry(): List<Manga> {
        return database.mangaQueries.getFavoritesEntry(MangaMapper::mapMangaEntry).awaitAsList()
    }

    override suspend fun getFavoritesEntryPaged(afterId: Long, limit: Long): List<Manga> {
        return database.mangaQueries.getFavoritesEntryPaged(afterId, limit, MangaMapper::mapMangaEntry).awaitAsList()
    }

    override fun getFavoritesEntryBySourceId(sourceId: Long): Flow<List<Manga>> {
        return database.mangaQueries.getFavoritesEntryBySourceId(sourceId, MangaMapper::mapMangaEntry).subscribeToList()
    }

    override suspend fun getFavoriteSourceAndUrl(): List<Pair<Long, String>> {
        val now = System.currentTimeMillis()
        if (cachedFavoriteSourceUrl != null && now - favoriteSourceUrlCacheTimestamp < FAVORITE_URL_CACHE_VALIDITY_MS) {
            return cachedFavoriteSourceUrl!!
        }

        val result = database.mangaQueries.getFavoriteSourceAndUrl { source, url -> source to url }.awaitAsList()

        cachedFavoriteSourceUrl = result
        favoriteSourceUrlCacheTimestamp = now
        return result
    }

    override suspend fun getFavoriteIdAndGenre(): List<Pair<Long, List<String>?>> {
        return database.mangaQueries.getFavoriteIdAndGenre { id, genre ->
            id to genre
        }.awaitAsList()
    }

    override suspend fun getFavoriteIdAndTotalCount(): List<Pair<Long, Long>> {
        return database.mangaQueries.getFavoriteIdAndTotalCount { id, totalCount ->
            id to totalCount
        }.awaitAsList()
    }

    override suspend fun getReadMangaNotInLibrary(): List<Manga> {
        return database.mangaQueries.getReadMangaNotInLibrary(MangaMapper::mapManga).awaitAsList()
    }

    @Volatile
    private var cachedLibraryManga: List<LibraryManga>? = null

    @Volatile
    private var cacheTimestamp: Long = 0
    private val CACHE_VALIDITY_MS = Long.MAX_VALUE

    @Volatile
    private var cachedFavoriteSourceUrl: List<Pair<Long, String>>? = null

    @Volatile
    private var favoriteSourceUrlCacheTimestamp: Long = 0
    private val FAVORITE_URL_CACHE_VALIDITY_MS = 10000L // 10 seconds

    private fun invalidateLibraryCacheInternal() {
        cachedLibraryManga = null
        cacheTimestamp = 0
    }

    override fun invalidateLibraryCache() {
        invalidateLibraryCacheInternal()
    }

    private fun invalidateFavoriteUrlCache() {
        cachedFavoriteSourceUrl = null
        favoriteSourceUrlCacheTimestamp = 0
    }

    override suspend fun getLibraryManga(): List<LibraryManga> {
        val caller = Thread.currentThread().stackTrace.take(15).joinToString("\\n  ") {
            "${it.className}.${it.methodName}:${it.lineNumber}"
        }
        val now = System.currentTimeMillis()
        if (cachedLibraryManga != null && now - cacheTimestamp < CACHE_VALIDITY_MS) {
            logcat(LogPriority.DEBUG) {
                "MangaRepositoryImpl.getLibraryManga: Using CACHE (age=${now - cacheTimestamp}ms, size=${cachedLibraryManga?.size})"
            }
            return cachedLibraryManga!!
        }

        logcat(LogPriority.WARN) {
            "MangaRepositoryImpl.getLibraryManga: Executing DB query (cache invalid/expired)\\nFull call stack:\\n  $caller"
        }
        val queryStart = System.currentTimeMillis()
        val result = database.mangaQueries.libraryGrid(MangaMapper::mapLibraryManga).awaitAsList()

        val queryDuration = System.currentTimeMillis() - queryStart
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getLibraryManga: Query completed in ${queryDuration}ms, returned ${result.size} items"
        }

        // Update cache
        cachedLibraryManga = result
        cacheTimestamp = now
        return result
    }

    override suspend fun getLibraryMangaPage(
        categoryId: Long,
        isNovel: Boolean,
        limit: Long,
        offset: Long,
        spec: tachiyomi.domain.library.model.LibraryPageSpec,
    ): List<LibraryManga> {
        // NOT IN () is invalid, so pad an empty exclusion list with a non-existent source id.
        val excluded = spec.excludedSourceIds.ifEmpty { listOf(-1L) }
        return database.mangaQueries.libraryPageFiltered(
            isNovel = isNovel,
            categoryId = categoryId,
            filterUnread = spec.filterUnread.toLong(),
            filterStarted = spec.filterStarted.toLong(),
            filterBookmarked = spec.filterBookmarked.toLong(),
            filterCompleted = spec.filterCompleted.toLong(),
            filterIntervalCustom = spec.filterIntervalCustom.toLong(),
            filterChapterCount = spec.filterChapterCount.toLong(),
            chapterCountThreshold = spec.filterChapterCountThreshold.toLong(),
            excludedSourceIds = excluded,
            searchTerm = spec.searchTerm,
            searchAltTitles = if (spec.searchAlternativeTitles) 1L else 0L,
            includedTagsCsv = spec.includedTagsCsv,
            sortType = spec.sortType.toLong(),
            sortAscending = if (spec.sortAscending) 1L else 0L,
            limit = limit,
            offset = offset,
            mapper = MangaMapper::mapLibraryManga,
        ).awaitAsList()
    }

    override suspend fun getLibraryMangaById(mangaId: Long): LibraryManga? {
        return database.mangaQueries.libraryGridById(mangaId, MangaMapper::mapLibraryManga).awaitAsOneOrNull()
    }

    override suspend fun getLibraryMangaByIds(mangaIds: List<Long>): List<LibraryManga> {
        if (mangaIds.isEmpty()) return emptyList()
        return database.mangaQueries.libraryGridByIds(mangaIds, MangaMapper::mapLibraryManga).awaitAsList()
    }

    override suspend fun getLibraryMangaForUpdate(): List<LibraryMangaForUpdate> {
        logcat(LogPriority.INFO) { "MangaRepositoryImpl.getLibraryMangaForUpdate: Executing lightweight query" }
        val queryStart = System.currentTimeMillis()
        val result = database.mangaQueries.libraryForUpdate(MangaMapper::mapLibraryMangaForUpdate).awaitAsList()
        val queryDuration = System.currentTimeMillis() - queryStart
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getLibraryMangaForUpdate: Query completed in ${queryDuration}ms, returned ${result.size} items"
        }
        return result
    }

    @OptIn(FlowPreview::class)
    override fun getLibraryMangaAsFlow(): Flow<List<LibraryManga>> {
        logcat(LogPriority.INFO) { "MangaRepositoryImpl.getLibraryMangaAsFlow: Creating new Flow subscription" }
        logcat(LogPriority.INFO) { "MangaRepositoryImpl.getLibraryMangaAsFlow: Executing libraryGrid query" }
        return database.mangaQueries.libraryGrid(MangaMapper::mapLibraryManga).subscribeToList()
            // Log when debounce passes through
            .onEach { list ->
                logcat(LogPriority.INFO) {
                    "MangaRepositoryImpl.getLibraryMangaAsFlow: Flow emitting ${list.size} items (after debounce)"
                }
            }
            // Debounce to prevent rapid re-queries when multiple table changes occur
            // (e.g., adding manga triggers changes to mangas, chapters, mangas_categories)
            // 500ms allows batched operations to complete before triggering query
            .debounce(500)
            // Skip emissions if the resulting list hasn't changed
            .distinctUntilChanged()
    }

    override fun getFavoritesBySourceId(sourceId: Long): Flow<List<Manga>> {
        return database.mangaQueries.getFavoriteBySourceId(sourceId, MangaMapper::mapManga).subscribeToList()
    }

    override suspend fun getDuplicateLibraryManga(
        id: Long,
        title: String,
        altTitles: List<String>,
        limit: Long,
    ): List<MangaWithChapterCount> {
        val altTitlesEncoded = altTitles.takeIf {
            it.isNotEmpty()
        }?.let(AlternativeTitlesColumnAdapter::encode).orEmpty()
        return database.mangaQueries.getDuplicateLibraryManga(
            id = id,
            title = title,
            altTitles = altTitlesEncoded,
            limit = limit,
            mapper = MangaMapper::mapMangaWithChapterCount,
        ).awaitAsList()
    }

    override suspend fun findDuplicatesExact(includeBlank: Boolean): List<DuplicateGroup> {
        return database.mangaQueries.findDuplicatesExact(includeBlank) { normalizedTitle, ids, count ->
            DuplicateGroup(
                normalizedTitle = normalizedTitle,
                ids = ids.split(",").mapNotNull { id -> id.toLongOrNull() },
                count = count.toInt(),
            )
        }.awaitAsList()
    }

    override suspend fun findDuplicatesContains(): List<DuplicatePair> {
        return database.mangaQueries.findDuplicatesContains { idA, titleA, idB, titleB ->
            DuplicatePair(
                idA = idA,
                titleA = titleA,
                idB = idB,
                titleB = titleB,
            )
        }.awaitAsList()
    }

    override suspend fun findFavoriteIdsMatchingMetadata(
        matchAuthor: ((String) -> Boolean)?,
        matchArtist: ((String) -> Boolean)?,
        matchDescription: ((String) -> Boolean)?,
        matchAltTitle: ((List<String>) -> Boolean)?,
    ): FavoriteMetadataMatches {
        val authorIds = HashSet<Long>()
        val artistIds = HashSet<Long>()
        val descriptionIds = HashSet<Long>()
        val altTitleIds = HashSet<Long>()
        // Side-effecting mapper: each row's strings are matched and discarded as the cursor
        // streams, so the full favorite metadata is never held in memory at once.
        if (matchAltTitle != null) {
            database.mangaQueries.getFavoriteMetadataForSearch { id, author, artist, description, altTitles ->
                if (matchAuthor != null && author != null && matchAuthor(author)) authorIds.add(id)
                if (matchArtist != null && artist != null && matchArtist(artist)) artistIds.add(id)
                if (matchDescription != null && description != null && matchDescription(description)) {
                    descriptionIds.add(id)
                }
                if (!altTitles.isNullOrEmpty() && matchAltTitle(altTitles)) altTitleIds.add(id)
            }.awaitAsList()
        } else {
            // Skips the alternative_titles column entirely so its adapter never decodes when
            // alt-title matching wasn't requested (pref disabled or a field-scoped search).
            database.mangaQueries.getFavoriteMetadataForSearchBasic { id, author, artist, description ->
                if (matchAuthor != null && author != null && matchAuthor(author)) authorIds.add(id)
                if (matchArtist != null && artist != null && matchArtist(artist)) artistIds.add(id)
                if (matchDescription != null && description != null && matchDescription(description)) {
                    descriptionIds.add(id)
                }
            }.awaitAsList()
        }
        return FavoriteMetadataMatches(authorIds, artistIds, descriptionIds, altTitleIds)
    }

    override suspend fun getFavoriteIdAndTitle(): List<Pair<Long, String>> {
        return database.mangaQueries.getFavoriteIdAndTitle { id, title ->
            id to title
        }.awaitAsList()
    }

    override suspend fun getFavoriteIdsForCategory(categoryId: Long): List<Long> {
        return database.mangaQueries.getFavoriteIdsForCategory(categoryId).awaitAsList()
    }

    override suspend fun getFavoriteIdsMatchingLibraryFilter(
        excludedSourceIds: List<Long>,
        filterUnread: Long,
        filterStarted: Long,
        filterCompleted: Long,
        filterNovel: Long,
        filterChapterCount: Long,
        chapterCountThreshold: Long,
        includedTagsCsv: String,
    ): List<Long> {
        val excluded = excludedSourceIds.ifEmpty { listOf(-1L) }
        return database.mangaQueries.getFavoriteIdsMatchingLibraryFilter(
            excludedSourceIds = excluded,
            filterUnread = filterUnread,
            filterStarted = filterStarted,
            filterCompleted = filterCompleted,
            filterNovel = filterNovel,
            filterChapterCount = filterChapterCount,
            chapterCountThreshold = chapterCountThreshold,
            includedTagsCsv = includedTagsCsv,
        ).awaitAsList()
    }

    override suspend fun getFavoriteSelectionMetrics(categoryIds: List<Long>): List<MangaSelectionMetric> {
        val mapper = { id: Long, source: Long, title: String, totalCount: Long, readCount: Long ->
            MangaSelectionMetric(
                id = id,
                groupKey = title.trim().lowercase().ifBlank { id.toString() },
                source = source,
                title = title,
                chapterCount = totalCount.toInt(),
                readCount = readCount.toInt(),
            )
        }
        return if (categoryIds.isEmpty()) {
            database.mangaQueries.getFavoriteSelectionMetrics(mapper).awaitAsList()
        } else {
            database.mangaQueries.getFavoriteSelectionMetricsInCategories(categoryIds, mapper).awaitAsList()
        }
    }

    override suspend fun getSelectionMetricsForIds(ids: List<Long>): List<MangaSelectionMetric> {
        if (ids.isEmpty()) return emptyList()
        val mapper = { id: Long, source: Long, title: String, totalCount: Long, readCount: Long ->
            MangaSelectionMetric(
                id = id,
                groupKey = title.trim().lowercase().ifBlank { id.toString() },
                source = source,
                title = title,
                chapterCount = totalCount.toInt(),
                readCount = readCount.toInt(),
            )
        }
        return ids.chunked(500).flatMap { chunk ->
            database.mangaQueries.getSelectionMetricsForIds(chunk, mapper).awaitAsList()
        }
    }

    override suspend fun getTotalCountsForIds(ids: List<Long>): List<Pair<Long, Long>> {
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(500).flatMap { chunk ->
            database.mangaQueries.getTotalCountsForIds(chunk) { id, totalCount ->
                id to totalCount
            }.awaitAsList()
        }
    }

    override suspend fun getFavoriteGenres(): List<Pair<Long, List<String>?>> {
        logcat(LogPriority.INFO) { "MangaRepositoryImpl.getFavoriteGenres: Executing lightweight genres query" }
        val queryStart = System.currentTimeMillis()
        val result = database.mangaQueries.getFavoriteGenres { id, genre ->
            // genre is already List<String>? via StringListColumnAdapter
            id to genre
        }.awaitAsList()
        val queryDuration = System.currentTimeMillis() - queryStart
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getFavoriteGenres: Query completed in ${queryDuration}ms, returned ${result.size} items"
        }
        return result
    }

    override suspend fun getFavoriteGenresWithSource(): List<Triple<Long, Long, List<String>?>> {
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getFavoriteGenresWithSource: Executing lightweight genres with source query"
        }
        val queryStart = System.currentTimeMillis()
        val result = database.mangaQueries.getFavoriteGenresWithSource { id, source, genre ->
            Triple(id, source, genre)
        }.awaitAsList()
        val queryDuration = System.currentTimeMillis() - queryStart
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getFavoriteGenresWithSource: Query completed in ${queryDuration}ms, returned ${result.size} items"
        }
        return result
    }

    override suspend fun getFavoriteGenreTagCounts(
        novelSourceIds: Set<Long>,
        wantNovel: Boolean?,
    ): Pair<Map<String, Int>, Int> {
        val counts = HashMap<String, Int>()
        var noTagsCount = 0
        // Side-effecting mapper: fold each row as the cursor streams it. awaitAsList still
        // builds a List<Unit> (one cheap singleton ref per row), but the genre sublists are
        // decoded and discarded per row instead of all being held simultaneously.
        database.mangaQueries.getFavoriteGenresWithSource { _, source, genre ->
            val isNovel = source in novelSourceIds
            if (wantNovel == null || wantNovel == isNovel) {
                if (genre.isNullOrEmpty()) {
                    noTagsCount++
                } else {
                    for (raw in genre) {
                        val tag = raw.trim()
                        if (tag.isNotEmpty()) counts[tag] = (counts[tag] ?: 0) + 1
                    }
                }
            }
        }.awaitAsList()
        return counts to noTagsCount
    }

    override suspend fun getFavoriteSourceUrlPairs(): List<Pair<Long, String>> {
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getFavoriteSourceUrlPairs: Executing ultra-lightweight source+url query"
        }
        val queryStart = System.currentTimeMillis()
        val result = database.mangaQueries.getFavoriteSourceAndUrlPairs { source, url ->
            source to url
        }.awaitAsList()
        val queryDuration = System.currentTimeMillis() - queryStart
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getFavoriteSourceUrlPairs: Query completed in ${queryDuration}ms, returned ${result.size} items"
        }
        return result
    }

    override suspend fun getFavoriteSourceIds(): List<Long> {
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getFavoriteSourceIds: Executing ultra-lightweight source IDs query"
        }
        val queryStart = System.currentTimeMillis()
        val result = database.mangaQueries.getFavoriteSourceIds().awaitAsList()
        val queryDuration = System.currentTimeMillis() - queryStart
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.getFavoriteSourceIds: Query completed in ${queryDuration}ms, returned ${result.size} sources"
        }
        return result
    }

    override suspend fun getMangaWithCounts(ids: List<Long>): List<MangaWithChapterCount> {
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(500).flatMap { chunk ->
            database.mangaQueries.getMangaWithCounts(chunk, MangaMapper::mapMangaWithChapterCount).awaitAsList()
        }
    }

    override suspend fun getMangaWithCountsLight(ids: List<Long>): List<MangaWithChapterCount> {
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(500).flatMap { chunk ->
            database.mangaQueries.getMangaWithCountsLight(chunk, MangaMapper::mapMangaWithChapterCount).awaitAsList()
        }
    }

    override suspend fun getMangaWithCountsLightWithGenre(ids: List<Long>): List<MangaWithChapterCount> {
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(500).flatMap { chunk ->
            database.mangaQueries.getMangaWithCountsLightWithGenre(
                ids = chunk,
                mapper = MangaMapper::mapMangaWithChapterCount,
            ).awaitAsList()
        }
    }

    override suspend fun getGenresForIds(ids: List<Long>): Map<Long, List<String>?> {
        if (ids.isEmpty()) return emptyMap()
        val result = HashMap<Long, List<String>?>(ids.size)
        ids.chunked(500).forEach { chunk ->
            database.mangaQueries.getGenresForIds(chunk) { id, genre ->
                result[id] = genre
            }.awaitAsList()
        }
        return result
    }

    override suspend fun getUpcomingManga(
        statuses: Set<Long>,
        excludedCategories: List<Long>,
        includedCategories: List<Long>,
    ): Flow<List<Manga>> {
        val timeZone = TimeZone.currentSystemDefault()
        val startOfDay = Clock.System.now().toLocalDateTime(timeZone).date.atStartOfDayIn(timeZone)
        return database.mangaQueries
            .getUpcomingManga(
                startOfDay = startOfDay,
                statuses = statuses,
                includedEmpty = includedCategories.isEmpty(),
                includedCategories = includedCategories,
                excludedEmpty = excludedCategories.isEmpty(),
                excludedCategories = excludedCategories,
                mapper = MangaMapper::mapManga,
            )
            .subscribeToList()
    }

    override suspend fun resetViewerFlags(): Boolean {
        return try {
            database.mangaQueries.resetViewerFlags()
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            false
        }
    }

    override suspend fun setMangaCategories(mangaId: Long, categoryIds: List<Long>) {
        database.transaction {
            database.manga_categoryQueries.deleteMangaCategoryByMangaId(mangaId)
            categoryIds.map { categoryId ->
                database.manga_categoryQueries.insert(mangaId, categoryId)
            }
        }
        // Categories are now JOINed from manga_category at query time, no cache update needed
        invalidateLibraryCacheInternal()
    }

    override suspend fun setMangasCategories(mangaIds: List<Long>, categoryIds: List<Long>) {
        database.transaction {
            // Delete all existing categories for the mangas first
            mangaIds.forEach { mangaId ->
                database.manga_categoryQueries.deleteMangaCategoryByMangaId(mangaId)
            }
            mangaIds.forEach { mangaId ->
                categoryIds.forEach { categoryId ->
                    database.manga_categoryQueries.insertBulkMangaCategory(mangaId, categoryId)
                }
            }
        }
        invalidateLibraryCacheInternal()
    }

    override suspend fun addMangasCategories(mangaIds: List<Long>, categoryIds: List<Long>) {
        database.transaction {
            mangaIds.forEach { mangaId ->
                categoryIds.forEach { categoryId ->
                    database.manga_categoryQueries.insertBulkMangaCategory(mangaId, categoryId)
                }
            }
        }
        invalidateLibraryCacheInternal()
    }

    override suspend fun removeMangasCategories(mangaIds: List<Long>, categoryIds: List<Long>) {
        if (mangaIds.isEmpty() || categoryIds.isEmpty()) return
        database.transaction {
            database.manga_categoryQueries.deleteBulkMangaCategories(mangaIds, categoryIds)
        }
        invalidateLibraryCacheInternal()
    }

    override suspend fun updateMangasCategories(
        mangaIds: List<Long>,
        addCategoryIds: List<Long>,
        removeCategoryIds: List<Long>,
    ) {
        if (mangaIds.isEmpty()) return
        database.transaction {
            if (removeCategoryIds.isNotEmpty()) {
                database.manga_categoryQueries.deleteBulkMangaCategories(mangaIds, removeCategoryIds)
            }
            mangaIds.forEach { mangaId ->
                addCategoryIds.forEach { categoryId ->
                    database.manga_categoryQueries.insertBulkMangaCategory(mangaId, categoryId)
                }
            }
        }
        invalidateLibraryCacheInternal()
    }

    override suspend fun update(update: MangaUpdate): Boolean {
        return try {
            partialUpdate(update)
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            false
        }
    }

    override suspend fun updateAll(mangaUpdates: List<MangaUpdate>): Boolean {
        return try {
            partialUpdate(*mangaUpdates.toTypedArray())
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            false
        }
    }

    override suspend fun insertNetworkManga(manga: List<Manga>): List<Manga> {
        val normalizeTags = normalizeTagsOnUpdate
        return database.transactionWithResult {
            manga.map {
                val existing = getMangaByUrlAndSourceId(it.url, it.source)
                val sourcePatch = SourceMetadata.work(it.memo)
                val memo = if (existing == null) {
                    it.memo
                } else if (sourcePatch != null) {
                    SourceMetadata.mergeWork(existing.memo, sourcePatch)
                } else {
                    existing.memo
                }
                if (existing?.favorite == true && memo != existing.memo) {
                    // Browse may refresh only its source snapshot, never a favorite's visible custom fields.
                    writeUpdates(MangaUpdate(existing.id) { this.memo = memo })
                }
                database.mangaQueries.insertNetworkManga(
                    sourceId = it.source,
                    remoteUrl = it.url,
                    remoteTitle = it.title,
                    remoteAuthor = it.author,
                    remoteArtist = it.artist,
                    remoteDescription = it.description,
                    remoteGenre = if (normalizeTags) it.genre?.let { g -> normalizeTagList(g) } else it.genre,
                    remoteStatus = it.status,
                    remoteCover = it.thumbnailUrl,
                    remoteUpdateStrategy = it.updateStrategy,
                    remoteMemo = memo,
                    userFavoriteAt = it.favoriteAt,
                    userReaderFlags = it.viewerFlags,
                    userChapterFlags = it.chapterFlags,
                    stateChapterLastUpdate = it.lastUpdate,
                    stateChapterNextUpdate = it.nextUpdate,
                    stateChapterFetchInterval = it.fetchInterval.toLong(),
                    stateCoverLastModified = it.coverLastModified,
                    stateInitialized = it.initialized,
                    remoteAlternativeTitles = it.alternativeTitles,
                    stateIsNovel = it.isNovel,
                    version = it.version,
                    updateTitle = it.title.isNotBlank(),
                    updateCover = !it.thumbnailUrl.isNullOrBlank() && it.thumbnailUrl!!.contains("://"),
                    updateDetails = it.initialized,
                    mapper = MangaMapper::mapManga,
                ).awaitAsOne()
            }
        }
    }

    private suspend fun partialUpdate(vararg mangaUpdates: MangaUpdate) {
        database.transaction {
            writeUpdates(*mangaUpdates)
        }
        updatesCommitted(mangaUpdates)
    }

    private suspend fun writeUpdates(vararg mangaUpdates: MangaUpdate) {
        // Read the pref once per batch, not per row.
        val normalizeTags = normalizeTagsOnUpdate
        mangaUpdates.forEach { value ->
            val genre = if (normalizeTags) value.genre?.let { normalizeTagList(it) } else value.genre
            database.mangaQueries.update(
                sourceId = value.source,
                remoteUrl = value.url,
                remoteTitle = value.title,
                remoteAlternativeTitles = value.alternativeTitles,
                remoteAuthor = value.author,
                remoteArtist = value.artist,
                remoteDescription = value.description,
                remoteGenre = genre,
                remoteStatus = value.status,
                remoteCover = value.thumbnailUrl,
                remoteUpdateStrategy = value.updateStrategy,
                remoteMemo = value.memo,
                userFavoriteAtSet = value.isSet(MangaUpdate::favoriteAt),
                userFavoriteAt = value.favoriteAt,
                favoriteModifiedAt = null,
                userNotes = value.notes,
                userReaderFlags = value.viewerFlags,
                userChapterFlags = value.chapterFlags,
                stateChapterLastUpdate = value.lastUpdate,
                stateChapterNextUpdate = value.nextUpdate,
                stateChapterFetchInterval = value.fetchInterval?.toLong(),
                stateCoverLastModified = value.coverLastModified,
                stateInitialized = value.initialized,
                version = value.version,
                isSyncing = 0,
                stateIsNovel = value.isNovel,
                id = value.id,
            )
        }
        val favoriteChangedIds = mangaUpdates.filter { it.isSet(MangaUpdate::favoriteAt) }.map { it.id }
        if (favoriteChangedIds.isNotEmpty()) {
            favoriteChangedIds.forEach { id ->
                database.mangaQueries.recomputeAggregatesForManga(id)
            }
        }
    }

    private fun updatesCommitted(mangaUpdates: Array<out MangaUpdate>) {
        // Always invalidate library cache since libraryGrid reads title, genre, cover,
        // status, etc. directly from manga table - any field change may affect library display
        invalidateLibraryCacheInternal()
        if (mangaUpdates.any { it.isSet(MangaUpdate::favoriteAt) }) {
            invalidateFavoriteUrlCache()
        }
    }

    override suspend fun refreshLibraryCache() {
        logcat(LogPriority.INFO) { "MangaRepositoryImpl.refreshLibraryCache: Recomputing all aggregates" }
        val queryStart = System.currentTimeMillis()
        database.transaction {
            database.mangaQueries.recomputeAllAggregates()
        }
        val queryDuration = System.currentTimeMillis() - queryStart
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.refreshLibraryCache: Aggregates recomputed in ${queryDuration}ms"
        }
        invalidateLibraryCacheInternal()
    }

    override suspend fun refreshLibraryCacheIncremental() {
        logcat(LogPriority.INFO) { "MangaRepositoryImpl.refreshLibraryCacheIncremental: Recomputing all aggregates" }
        val queryStart = System.currentTimeMillis()
        database.transaction {
            database.mangaQueries.recomputeAllAggregates()
        }
        val queryDuration = System.currentTimeMillis() - queryStart
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.refreshLibraryCacheIncremental: Completed in ${queryDuration}ms"
        }
        invalidateLibraryCacheInternal()
    }

    override suspend fun refreshLibraryCacheForManga(mangaId: Long) {
        logcat(LogPriority.DEBUG) {
            "MangaRepositoryImpl.refreshLibraryCacheForManga: Recomputing aggregates for manga $mangaId"
        }
        database.transaction {
            database.mangaQueries.recomputeAggregatesForManga(mangaId)
        }
    }

    override suspend fun refreshLibraryCacheForMangas(mangaIds: List<Long>) {
        if (mangaIds.isEmpty()) return
        logcat(LogPriority.INFO) {
            "MangaRepositoryImpl.refreshLibraryCacheForMangas: Recomputing aggregates for ${mangaIds.size} manga"
        }
        database.transaction {
            database.mangaQueries.recomputeAggregatesForMangas(mangaIds)
        }
    }

    /**
     * Canonical tag normalization: split each entry on `,` / `;` (sources may merge tags), trim,
     * title-case each word, drop blanks, dedupe case-insensitively keeping first occurrence. Shared
     * by [normalizeAllTags] and the on-write normalization gated by
     * [LibraryPreferences.normalizeTagsOnUpdate].
     */
    private fun normalizeTagList(genres: List<String>): List<String> {
        val seen = HashSet<String>()
        return genres
            .flatMap { tag -> tag.split(",", ";").map { it.trim() } }
            .map { tag ->
                tag.trim()
                    .split(" ")
                    .joinToString(" ") { word ->
                        word.lowercase().replaceFirstChar {
                            if (it.isLowerCase()) it.titlecase() else it.toString()
                        }
                    }
            }
            .filter { it.isNotBlank() }
            .filter { tag ->
                val lowercased = tag.lowercase()
                seen.add(lowercased)
            }
    }

    private val normalizeTagsOnUpdate: Boolean
        get() = libraryPreferences?.normalizeTagsOnUpdate?.get() ?: false

    override suspend fun normalizeAllTags(): Int {
        logcat(LogPriority.INFO) { "MangaRepositoryImpl.normalizeAllTags: Starting tag normalization" }
        return try {
            val favoriteGenres = getFavoriteIdAndGenre()
            var count = 0
            database.transaction {
                favoriteGenres.forEach { (mangaId, genres) ->
                    if (!genres.isNullOrEmpty()) {
                        val normalized = normalizeTagList(genres)

                        // Only update if there's a difference
                        if (normalized != genres) {
                            database.mangaQueries.updateGenre(
                                genre = normalized.ifEmpty { null },
                                mangaId = mangaId,
                            )
                            count++
                        }
                    }
                }
            }
            logcat(LogPriority.INFO) { "MangaRepositoryImpl.normalizeAllTags: Normalized tags for $count manga" }
            count
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to normalize tags" }
            0
        }
    }

    override suspend fun checkLibraryCacheIntegrity(): Pair<Long, Long> {
        // Aggregates live directly on the mangas table, no separate cache exists.
        // Always report valid to avoid unnecessary recomputation on startup.
        return 0L to 0L
    }

    companion object {
        private const val SQLITE_VARIABLE_LIMIT = 900
    }
}
