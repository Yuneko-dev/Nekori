package tachiyomi.data.novel

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.json.JsonObject
import tachiyomi.data.Database
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelSection
import tachiyomi.domain.novel.model.NovelStructure
import tachiyomi.domain.novel.model.NovelStructureSnapshot
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.source.model.SourceMetadata
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class NovelStructureRepositoryImpl(
    private val database: Database,
) : NovelStructureRepository {

    override suspend fun get(mangaId: Long): NovelStructureSnapshot? {
        val layout = database.novel_structureQueries.getLayoutByMangaId(mangaId) { _, value, totalPages ->
            NovelLayout.entries.firstOrNull { it.value == value } to totalPages
        }.awaitAsOneOrNull() ?: return null
        val novelLayout = layout.first ?: return null
        val sections = database.novel_structureQueries.getSectionsByMangaId(mangaId, ::mapSection).awaitAsList()
        val chapterIdsBySection = database.novel_structureQueries.getChapterSectionsByMangaId(
            mangaId,
        ) { chapterId, sectionId, _ ->
            sectionId to chapterId
        }.awaitAsList().groupBy({ it.first }, { it.second })

        return NovelStructureSnapshot(
            layout = novelLayout,
            totalPages = layout.second,
            sections = sections.map { section ->
                NovelSection(
                    name = section.name,
                    pageNumber = section.pageNumber,
                    path = section.path,
                    cover = section.cover,
                    chapterIds = chapterIdsBySection[section.id].orEmpty(),
                )
            },
        )
    }

    override suspend fun replace(
        mangaId: Long,
        structure: NovelStructure,
        chapters: List<Chapter>,
    ) {
        database.transaction {
            val chapterUrls = chapters.map { it.url }.toSet()
            require(chapterUrls.containsAll(structure.chapterPages.keys)) {
                "Novel structure refers to chapters that were not stored"
            }
            require(structure.layout == NovelLayout.PAGED || chapterUrls == structure.chapterPages.keys) {
                "A complete novel list must assign every chapter to a section"
            }
            database.novel_structureQueries.upsertLayout(
                mangaId = mangaId,
                layout = structure.layout.value,
                totalPages = structure.totalPages,
            )
            database.novel_structureQueries.deleteSectionsExceptCurrentPages(mangaId, structure.totalPages)

            val orderedChapters = chapters
                .asSequence()
                .filter { it.url in structure.chapterPages }
                .sortedBy { it.sourceOrder }
                .toList()
            val sectionNames = when (structure.layout) {
                NovelLayout.FLAT -> listOf(DEFAULT_SECTION)
                NovelLayout.VOLUME -> structure.chapterPages.values.distinct()
                NovelLayout.PAGED -> structure.chapterPages.values.distinct().sortedBy(String::toLong)
            }

            val sectionIds = sectionNames.mapIndexed { index, name ->
                val pageNumber = if (structure.layout == NovelLayout.PAGED) name.toLong() else null
                val existingId = pageNumber?.let {
                    database.novel_structureQueries.getPageSectionId(mangaId, it).awaitAsOneOrNull()
                }
                val sectionId = existingId ?: database.novel_structureQueries.insertSection(
                    mangaId = mangaId,
                    kind = structure.layout.sectionKind,
                    name = name,
                    pageNumber = pageNumber,
                    path = null,
                    cover = null,
                    sortOrder = if (pageNumber != null) pageNumber - 1 else index.toLong(),
                ).awaitAsOne()
                if (existingId != null) {
                    database.novel_structureQueries.deleteChapterSectionsBySectionId(sectionId)
                }
                name to sectionId
            }.toMap()

            val positions = mutableMapOf<String, Long>()
            orderedChapters.forEach { chapter ->
                val sectionName = if (structure.layout == NovelLayout.FLAT) {
                    DEFAULT_SECTION
                } else {
                    structure.chapterPages.getValue(chapter.url)
                }
                val sectionId = sectionIds.getValue(sectionName)
                val position = positions.getOrDefault(sectionName, 0)
                database.novel_structureQueries.deleteChapterSectionByChapterId(chapter.id)
                database.novel_structureQueries.insertChapterSection(
                    chapterId = chapter.id,
                    sectionId = sectionId,
                    position = position,
                )
                positions[sectionName] = position + 1
            }
        }
    }

    override suspend fun replaceSnapshot(
        mangaId: Long,
        snapshot: NovelStructureSnapshot,
    ) {
        database.transaction {
            database.novel_structureQueries.upsertLayout(
                mangaId = mangaId,
                layout = snapshot.layout.value,
                totalPages = snapshot.totalPages,
            )
            database.novel_structureQueries.deleteSectionsByMangaId(mangaId)

            snapshot.sections.forEachIndexed { index, section ->
                val sectionId = database.novel_structureQueries.insertSection(
                    mangaId = mangaId,
                    kind = snapshot.layout.sectionKind,
                    name = section.name,
                    pageNumber = section.pageNumber,
                    path = section.path,
                    cover = section.cover,
                    sortOrder = index.toLong(),
                ).awaitAsOne()
                section.chapterIds.forEachIndexed { position, chapterId ->
                    database.novel_structureQueries.insertChapterSection(
                        chapterId = chapterId,
                        sectionId = sectionId,
                        position = position.toLong(),
                    )
                }
            }
        }
    }

    override suspend fun reconcilePage(
        mangaId: Long,
        page: String,
        chapters: List<Chapter>,
    ) {
        database.transaction {
            val layout = database.novel_structureQueries.getLayoutByMangaId(mangaId) { _, value, totalPages ->
                value to totalPages
            }.awaitAsOneOrNull() ?: error("Novel structure is missing")
            val pageNumber = page.toLongOrNull()
                ?.takeIf { page == it.toString() && it in 1..layout.second }
                ?: error("Invalid novel page: $page")
            check(layout.first == NovelLayout.PAGED.value) { "Novel is not paged" }

            database.novel_structureQueries.deleteSectionsExceptCurrentPages(mangaId, layout.second)
            val existingSectionId = database.novel_structureQueries.getPageSectionId(mangaId, pageNumber)
                .awaitAsOneOrNull()
            val sectionId = existingSectionId ?: database.novel_structureQueries.insertSection(
                mangaId = mangaId,
                kind = NovelLayout.PAGED.sectionKind,
                name = page,
                pageNumber = pageNumber,
                path = null,
                cover = null,
                sortOrder = pageNumber - 1,
            ).awaitAsOne()

            val oldPageChapterIds = database.novel_structureQueries.getChapterSectionsByMangaId(
                mangaId,
            ) { chapterId, placedSectionId, _ ->
                placedSectionId to chapterId
            }.awaitAsList()
                .asSequence()
                .filter { it.first == sectionId }
                .map { it.second }
                .toSet()
            val existingChapters = database.chapterQueries.getChaptersByMangaId(
                mangaId = mangaId,
                applyScanlatorFilter = 0L,
                mapper = ::mapChapter,
            ).awaitAsList()
            val existingByUrl = existingChapters.associateBy { it.url }

            val desiredChapterIds = chapters.distinctBy { it.url }.mapIndexed { index, chapter ->
                val existing = existingByUrl[chapter.url]
                val chapterId = if (existing == null) {
                    database.chapterQueries.insertReturningId(
                        mangaId = mangaId,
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
                } else {
                    database.chapterQueries.update(
                        mangaId = null,
                        remoteUrl = null,
                        remoteName = chapter.name,
                        remoteScanlator = chapter.scanlator,
                        userRead = null,
                        userBookmark = null,
                        userLastPageRead = null,
                        remoteChapterNumber = chapter.chapterNumber,
                        remoteOrder = chapter.sourceOrder,
                        stateDateFetch = null,
                        remoteDateUpload = chapter.dateUpload,
                        id = existing.id,
                        version = null,
                        isSyncing = 0,
                        remoteThumbnail = chapter.thumbnail,
                        updateThumbnail = true,
                        remoteMemo = SourceMetadata.chapter(chapter.memo)?.let {
                            SourceMetadata.mergeChapter(existing.memo, it)
                        },
                    )
                    existing.id
                }
                database.novel_structureQueries.deleteChapterSectionByChapterId(chapterId)
                database.novel_structureQueries.insertChapterSection(
                    chapterId = chapterId,
                    sectionId = sectionId,
                    position = index.toLong(),
                )
                chapterId
            }.toSet()

            val staleChapterIds = oldPageChapterIds - desiredChapterIds
            if (staleChapterIds.isNotEmpty()) {
                database.chapterQueries.removeChaptersWithIds(staleChapterIds.toList())
            }
        }
    }

    private fun mapSection(
        id: Long,
        @Suppress("UNUSED_PARAMETER") mangaId: Long,
        @Suppress("UNUSED_PARAMETER") kind: Long,
        name: String,
        pageNumber: Long?,
        path: String?,
        cover: String?,
        @Suppress("UNUSED_PARAMETER") sortOrder: Long,
    ) = DbSection(id, name, pageNumber, path, cover)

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
    ) = Chapter(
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

    private val NovelLayout.sectionKind: Long
        get() = when (this) {
            NovelLayout.FLAT -> 0
            NovelLayout.VOLUME -> 1
            NovelLayout.PAGED -> 2
        }

    private data class DbSection(
        val id: Long,
        val name: String,
        val pageNumber: Long?,
        val path: String?,
        val cover: String?,
    )

    private companion object {
        const val DEFAULT_SECTION = "Default"
    }
}
