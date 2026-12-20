package mihon.domain.source.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.novel.PagedNovelSource
import eu.kanade.tachiyomi.source.novel.getNovelMangaUpdate
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import mihon.domain.source.models.RemoteMangaUpdate
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.model.SourceMetadata
import kotlin.time.Instant

@Inject
class UpdateMangaFromRemote(
    private val sourceManager: SourceManager,
    private val chapterRepository: ChapterRepository,
    private val mangaRepository: MangaRepository,
    private val syncChaptersWithSource: SyncChaptersWithSource,
    private val updateManga: UpdateManga,
    private val coverCache: CoverCache,
    private val libraryPreferences: LibraryPreferences,
    private val downloadManager: DownloadManager,
    private val novelStructureRepository: NovelStructureRepository,
) {
    suspend operator fun invoke(
        manga: Manga,
        fetchDetails: Boolean = false,
        fetchChapters: Boolean = false,
        manualFetch: Boolean = false,
        fetchWindow: ClosedRange<Instant>? = null,
        onLibraryCacheUpdate: ((Long, (Manga) -> Manga) -> Unit)? = null,
    ): Result<RemoteMangaUpdate> {
        val source = sourceManager.getOrStub(manga.source)
        return invoke(
            source = source,
            manga = manga,
            fetchDetails = fetchDetails,
            fetchChapters = fetchChapters,
            manualFetch = manualFetch,
            fetchWindow = fetchWindow,
            onLibraryCacheUpdate = onLibraryCacheUpdate,
        )
    }

    suspend operator fun invoke(
        source: Source,
        manga: Manga,
        fetchDetails: Boolean = false,
        fetchChapters: Boolean = false,
        manualFetch: Boolean = false,
        fetchWindow: ClosedRange<Instant>? = null,
        forceRefresh: Boolean = false,
        onLibraryCacheUpdate: ((Long, (Manga) -> Manga) -> Unit)? = null,
    ): Result<RemoteMangaUpdate> {
        return try {
            val chapters = if (forceRefresh) {
                emptyList()
            } else {
                chapterRepository.getChapterByMangaId(manga.id).sortedBy { it.sourceOrder }
            }
            val fetched = withIOContext {
                source.getNovelMangaUpdate(
                    manga = manga.toSManga(),
                    chapters = chapters.map(Chapter::toSChapter),
                    fetchDetails = fetchDetails,
                    fetchChapters = fetchChapters,
                )
            }
            val update = fetched.update
            val pagedSource = source as? PagedNovelSource
            val sourceStructure = fetched.structure
            val pagedUpdate = if (pagedSource != null && sourceStructure?.layout == NovelLayout.PAGED) {
                pagedSource.fetchPagedNovelUpdate(
                    mangaUrl = manga.url,
                    initialChapters = update.chapters,
                    initialStructure = sourceStructure,
                    previousStructure = novelStructureRepository.get(manga.id),
                )
            } else {
                null
            }
            if (fetchDetails) {
                updateManga.awaitUpdateFromSource(
                    manga,
                    update.manga,
                    manualFetch,
                    coverCache,
                    libraryPreferences,
                    downloadManager,
                    onLibraryCacheUpdate,
                )
            } else if (fetchChapters && source is JsSource) {
                // getChapterList already fetched plugin.details; backfill work.contentType at zero extra network cost.
                val remoteContentType = fetched.workContentType
                if (remoteContentType != null) {
                    mangaRepository.updateWithMemo(manga.id) { baseMemo ->
                        if (SourceMetadata.workContentType(baseMemo) == remoteContentType) {
                            null
                        } else {
                            MangaUpdate(manga.id) {
                                memo = SourceMetadata.mergeWork(
                                    baseMemo,
                                    SourceMetadata.Work(contentType = remoteContentType),
                                )
                            }
                        }
                    }
                }
            }
            val newChapters = if (fetchChapters) {
                syncChaptersWithSource.await(
                    rawSourceChapters = pagedUpdate?.chapters ?: update.chapters,
                    manga = manga,
                    source = source,
                    manualFetch = manualFetch,
                    fetchWindow = fetchWindow,
                    novelStructureOverride = pagedUpdate?.structure ?: sourceStructure,
                )
            } else {
                emptyList()
            }
            val updatedManga = mangaRepository.getMangaById(manga.id)

            Result.success(RemoteMangaUpdate(manga = updatedManga, newChapters = newChapters))
        } catch (e: CancellationException) {
            // Must propagate, not be swallowed as a per-manga failure - CancellationException is
            // a RuntimeException and would otherwise match catch(Exception) below, breaking the
            // enclosing coroutineScope's structured concurrency on cancellation.
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            Result.failure(e)
        } catch (e: LinkageError) {
            // Outdated/incompatible extensions throw LinkageError subtypes (NoClassDefFoundError,
            // NoSuchMethodError, AbstractMethodError, IncompatibleClassChangeError) rather than
            // Exception - e.g. an old extension still calling a JS-engine class the app no longer
            // bundles. Catching only Exception let one such extension crash the whole app
            // (library update, migration, etc.) instead of failing just this manga. LinkageError
            // specifically, not Throwable/Error: JVM-fatal errors like OutOfMemoryError must still
            // propagate instead of being swallowed mid-batch with the process limping along.
            logcat(LogPriority.ERROR, e)
            Result.failure(e)
        }
    }
}
