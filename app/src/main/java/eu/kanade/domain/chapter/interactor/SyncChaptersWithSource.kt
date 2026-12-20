package eu.kanade.domain.chapter.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.chapter.model.copyFromSChapter
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.novel.NovelStructureSource
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import mihon.core.common.extensions.toInstantOrNull
import tachiyomi.data.chapter.ChapterSanitizer
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.chapter.model.toChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.chapter.service.ChapterRecognition
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelStructure
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.source.local.isLocal
import tachiyomi.source.model.SourceMetadata
import java.util.TreeSet
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@Inject
class SyncChaptersWithSource(
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val chapterRepository: ChapterRepository,
    private val shouldUpdateDbChapter: ShouldUpdateDbChapter,
    private val updateManga: UpdateManga,
    private val updateChapter: UpdateChapter,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getExcludedScanlators: GetExcludedScanlators,
    private val libraryPreferences: LibraryPreferences,
    private val translatedChapterRepository: TranslatedChapterRepository,
    private val novelStructureRepository: NovelStructureRepository,
) {

    /**
     * Method to synchronize db chapters with source ones
     *
     * @param rawSourceChapters the chapters from the source.
     * @param manga the manga the chapters belong to.
     * @param source the source the manga belongs to.
     * @return Newly added chapters
     */
    suspend fun await(
        rawSourceChapters: List<SChapter>,
        manga: Manga,
        source: Source,
        manualFetch: Boolean = false,
        fetchWindow: ClosedRange<Instant>? = null,
        novelStructureOverride: NovelStructure? = null,
    ): List<Chapter> {
        val novelStructure = novelStructureOverride ?: (source as? NovelStructureSource)?.getNovelStructure(manga.url)
        check(source !is NovelStructureSource || novelStructure != null) {
            "Chapter structure is missing; refusing an incomplete source update"
        }
        if (novelStructure != null) {
            require(rawSourceChapters.map { it.url }.toSet() == novelStructure.chapterPages.keys) {
                "Chapter list and structure do not describe the same source response"
            }
        }
        if (
            rawSourceChapters.isEmpty() &&
            !source.isLocal() &&
            novelStructure?.layout != NovelLayout.PAGED
        ) {
            throw NoChaptersException()
        }

        val timeZone = TimeZone.currentSystemDefault()
        val now = Clock.System.now().toLocalDateTime(timeZone)
        val nowInstant = now.toInstant(timeZone)

        // Check if this source should have reversed chapter list
        val reversedSources = libraryPreferences.reversedChapterSources.get()
        val shouldReverse = source.id.toString() in reversedSources

        // Apply reversal if configured for this source
        val orderedChapters = if (shouldReverse) rawSourceChapters.reversed() else rawSourceChapters

        val pageChapterIndexes = mutableMapOf<Long, Int>()
        val sourceChapters = orderedChapters
            .distinctBy { it.url }
            .mapIndexed { i, sChapter ->
                val sourceOrder = if (novelStructure?.layout == NovelLayout.PAGED) {
                    val pageNumber = novelStructure.chapterPages[sChapter.url]
                        ?.toLongOrNull()
                        ?: throw IllegalArgumentException("Invalid novel page for ${sChapter.url}")
                    val indexInPage = pageChapterIndexes.getOrDefault(pageNumber, 0)
                    pageChapterIndexes[pageNumber] = indexInPage + 1
                    pagedSourceOrder(novelStructure.totalPages, pageNumber, indexInPage)
                } else {
                    i.toLong()
                }
                Chapter.create()
                    .copyFromSChapter(sChapter)
                    .copy(name = with(ChapterSanitizer) { sChapter.name.sanitize(manga.title) })
                    .copy(mangaId = manga.id, sourceOrder = sourceOrder)
            }

        val dbChapters = getChaptersByMangaId.await(manga.id)
        val dbChaptersByUrl = dbChapters.associateBy { it.url }
        val replaceableChapterIds = if (novelStructure?.layout == NovelLayout.PAGED) {
            val returnedPages = novelStructure.chapterPages.values.toSet()
            // A volume named "1" is not page 1: a partial refresh cannot remove its missing chapters.
            novelStructureRepository.get(manga.id)
                ?.takeIf { it.layout == NovelLayout.PAGED }
                ?.let { previous ->
                    previous.sections.asSequence()
                        .filter { (it.pageNumber ?: 0L) in 1L..previous.totalPages && it.name in returnedPages }
                        .flatMap { it.chapterIds.asSequence() }
                        .toSet()
                }
                .orEmpty()
        } else {
            null
        }

        val newChapters = mutableListOf<Chapter>()
        val updatedChapters = mutableListOf<ChapterUpdate>()
        val sourceUrls = HashSet<String>(sourceChapters.size)

        // Used to not set upload date of older chapters
        // to a higher value than newer chapters
        var maxSeenUploadDate: Instant? = null

        // Recognize chapter numbers, from the whole list since names alone don't always tell.
        val recognizedChapters = sourceChapters
            .zip(ChapterRecognition.parseChapterNumbers(manga.title, sourceChapters)) { chapter, numbering ->
                chapter.copy(chapterNumber = numbering.chapter?.let(ChapterRecognition::toDouble) ?: -1.0)
            }

        for (sourceChapter in recognizedChapters) {
            if (!sourceUrls.add(sourceChapter.url)) continue
            var chapter = sourceChapter

            val dbChapter = dbChaptersByUrl[chapter.url]
            val sourcePatch = SourceMetadata.chapter(chapter.memo)

            if (dbChapter == null) {
                val toAddChapter = if (chapter.dateUpload == null && sourcePatch?.releaseLabel == null) {
                    chapter.copy(dateUpload = maxSeenUploadDate ?: nowInstant)
                } else {
                    maxSeenUploadDate = listOfNotNull(maxSeenUploadDate, sourceChapter.dateUpload).maxOrNull()
                    chapter
                }
                newChapters.add(toAddChapter)
            } else {
                val sourceMetadataRow = sourcePatch != null || SourceMetadata.CHAPTER_KEY in dbChapter.memo
                if (sourceMetadataRow) {
                    chapter = chapter.copy(
                        memo = sourcePatch?.let { SourceMetadata.mergeChapter(dbChapter.memo, it) } ?: dbChapter.memo,
                    )
                }
                if (shouldUpdateDbChapter.await(dbChapter, chapter)) {
                    val shouldRenameChapter = downloadProvider.isChapterDirNameChanged(dbChapter, chapter) &&
                        downloadManager.isChapterDownloaded(
                            dbChapter.name,
                            dbChapter.scanlator,
                            dbChapter.url,
                            manga.title,
                            manga.source,
                        )

                    if (shouldRenameChapter) {
                        downloadManager.renameChapter(source, manga, dbChapter, chapter)
                    }
                    if (dbChapter.name != chapter.name) {
                        translatedChapterRepository.renameChapter(
                            source.toString(),
                            manga.title,
                            dbChapter.name,
                            chapter.name,
                            chapter.url,
                        )
                    }

                    var toChangeChapter = dbChapter.copy(
                        name = chapter.name,
                        chapterNumber = chapter.chapterNumber,
                        scanlator = chapter.scanlator,
                        sourceOrder = chapter.sourceOrder,
                        memo = chapter.memo,
                        thumbnail = chapter.thumbnail,
                    )

                    if (chapter.dateUpload != null) {
                        toChangeChapter = toChangeChapter.copy(dateUpload = chapter.dateUpload)
                    }
                    val update = toChangeChapter.toChapterUpdate().apply {
                        if (sourceMetadataRow) {
                            memo = null
                            sourceMetadata = sourcePatch
                        }
                    }
                    updatedChapters.add(update)
                }
            }
        }

        val removedChapters = dbChapters.filterNot { dbChapter ->
            val returned = dbChapter.url in sourceUrls
            returned || (replaceableChapterIds != null && dbChapter.id !in replaceableChapterIds)
        }

        // The source no longer lists these, so their queued downloads could only fail
        removedChapters.mapNotNull { downloadManager.getQueuedDownloadOrNull(it.id) }
            .takeIf { it.isNotEmpty() }
            ?.let { downloadManager.cancelQueuedDownloads(it) }

        // Return if there's nothing to add, delete, or update to avoid unnecessary db transactions.
        if (newChapters.isEmpty() && removedChapters.isEmpty() && updatedChapters.isEmpty()) {
            if (novelStructure != null) {
                chapterRepository.updateFromRemote(
                    mangaId = manga.id,
                    novelStructure = novelStructure,
                    removedIds = emptyList(),
                    added = emptyList(),
                    updated = emptyList(),
                )
            }
            val isNextUpdateBeforeWindow = fetchWindow != null &&
                manga.nextUpdate.let { it == null || it < fetchWindow.start }
            if (manualFetch || manga.fetchInterval == 0 || isNextUpdateBeforeWindow) {
                updateManga.awaitUpdateFetchInterval(
                    manga,
                    timeZone,
                    now,
                    fetchWindow,
                )
            }
            return emptyList()
        }

        val changedOrDuplicateReadUrls = mutableSetOf<String>()

        val deletedChapterNumbers = TreeSet<Double>()
        val deletedReadChapterNumbers = TreeSet<Double>()
        val deletedBookmarkedChapterNumbers = TreeSet<Double>()

        val readChapterNumbers = dbChapters
            .asSequence()
            .filter { it.read && it.isRecognizedNumber }
            .map { it.chapterNumber }
            .toSet()

        removedChapters.forEach { chapter ->
            if (chapter.read) deletedReadChapterNumbers.add(chapter.chapterNumber)
            if (chapter.bookmark) deletedBookmarkedChapterNumbers.add(chapter.chapterNumber)
            deletedChapterNumbers.add(chapter.chapterNumber)
        }

        val deletedChapterNumberDateFetchMap = removedChapters.sortedByDescending { it.dateFetch }
            .associate { it.chapterNumber to it.dateFetch }

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)

        // Date fetch is set in such a way that the upper ones will have bigger value than the lower ones
        // Sources MUST return the chapters from most to less recent, which is common.
        var itemCount = newChapters.size
        val toAdd = newChapters.map { toAddItem ->
            var chapter = toAddItem.copy(dateFetch = nowInstant + (itemCount--).milliseconds)

            if (chapter.chapterNumber in readChapterNumbers && markDuplicateAsRead) {
                changedOrDuplicateReadUrls.add(chapter.url)
                chapter = chapter.copy(read = true)
            }

            if (!chapter.isRecognizedNumber || chapter.chapterNumber !in deletedChapterNumbers) return@map chapter

            chapter = chapter.copy(
                read = chapter.chapterNumber in deletedReadChapterNumbers,
                bookmark = chapter.chapterNumber in deletedBookmarkedChapterNumbers,
            )

            // Try to to use the fetch date of the original entry to not pollute 'Updates' tab
            deletedChapterNumberDateFetchMap[chapter.chapterNumber]?.let {
                chapter = chapter.copy(dateFetch = it)
            }

            changedOrDuplicateReadUrls.add(chapter.url)

            chapter
        }

        val updatedToAdd = chapterRepository.updateFromRemote(
            mangaId = manga.id,
            novelStructure = novelStructure,
            removedIds = removedChapters.map { it.id },
            added = toAdd,
            updated = updatedChapters,
        )
        val excludedScanlators = getExcludedScanlators.await(manga.id).toHashSet()
        // A first fetch lists the back catalogue, and chapters coming back under a deleted number were out already
        val foundRelease = dbChapters.isNotEmpty() &&
            toAdd.any { chapter ->
                chapter.scanlator !in excludedScanlators &&
                    !(chapter.isRecognizedNumber && chapter.chapterNumber in deletedChapterNumbers)
            }
        updateManga.awaitUpdateFetchInterval(manga, timeZone, now, fetchWindow, foundRelease)

        // Set this manga as updated since chapters were changed
        // Note that last_update actually represents last time the chapter list changed at all
        updateManga.awaitUpdateLastUpdate(manga.id)

        return updatedToAdd.filterNot { it.url in changedOrDuplicateReadUrls || it.scanlator in excludedScanlators }
    }

    suspend fun awaitPage(
        rawSourceChapters: List<SChapter>,
        manga: Manga,
        source: Source,
        page: String,
    ) {
        val pageNumber = page.toLongOrNull()
            ?.takeIf { page == it.toString() && it >= 1 }
            ?: throw IllegalArgumentException("Invalid novel page: $page")
        val novelStructure = novelStructureRepository.get(manga.id)
            ?.takeIf { it.layout == NovelLayout.PAGED }
            ?: throw IllegalArgumentException("Novel ${manga.id} is not paged")
        require(pageNumber in 1..novelStructure.totalPages) { "Invalid novel page: $page" }
        val nowInstant = Clock.System.now()
        val orderedChapters = if (source.id.toString() in libraryPreferences.reversedChapterSources.get()) {
            rawSourceChapters.reversed()
        } else {
            rawSourceChapters
        }
        val chapters = orderedChapters
            .distinctBy { it.url }
            .mapIndexed { index, sourceChapter ->
                Chapter.create()
                    .copyFromSChapter(sourceChapter)
                    .copy(
                        mangaId = manga.id,
                        name = with(ChapterSanitizer) { sourceChapter.name.sanitize(manga.title) },
                        chapterNumber = ChapterRecognition.parseChapterNumber(
                            manga.title,
                            sourceChapter.name,
                            sourceChapter.chapter_number.toDouble(),
                        ),
                        sourceOrder = pagedSourceOrder(novelStructure.totalPages, pageNumber, index),
                        dateFetch = Instant.fromEpochMilliseconds(0L),
                        dateUpload = sourceChapter.date_upload.toInstantOrNull()
                            ?: if (SourceMetadata.chapter(sourceChapter.memo)?.releaseLabel != null) {
                                null
                            } else {
                                nowInstant
                            },
                    )
            }
        novelStructureRepository.reconcilePage(manga.id, page, chapters)
    }
}

private const val PAGE_ORDER_SIZE = 1_000_000L

internal fun pagedSourceOrder(totalPages: Long, pageNumber: Long, indexInPage: Int): Long {
    require(totalPages >= 1)
    require(pageNumber in 1..totalPages)
    require(indexInPage >= 0 && indexInPage.toLong() < PAGE_ORDER_SIZE)
    return Math.subtractExact(
        indexInPage.toLong(),
        Math.multiplyExact(pageNumber - 1, PAGE_ORDER_SIZE),
    )
}
