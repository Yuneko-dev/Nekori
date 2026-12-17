package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.model.getComicInfo
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.download.video.VideoChapterDownloader
import eu.kanade.tachiyomi.data.library.LibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.data.translation.TranslationJob
import eu.kanade.tachiyomi.data.translation.TranslationService
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.BackgroundRateLimitGuard
import eu.kanade.tachiyomi.network.interceptor.InteractiveRateLimitBypass
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.rateLimitHost
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelReaderDocumentPolicy
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewChapterDirectives
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewChapterMeta
import eu.kanade.tachiyomi.util.chapter.ChapterImageEmbedder
import eu.kanade.tachiyomi.util.chapter.ChapterRequestScope
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import eu.kanade.tachiyomi.util.chapter.PluginChapterRequestPolicy
import eu.kanade.tachiyomi.util.chapter.resolvePluginChapterDocumentBase
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.archive.ZipWriter
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * This class is the one in charge of downloading chapters.
 *
 * Its queue contains the list of chapters to download.
 */
@SingleIn(AppScope::class)
class Downloader @Inject internal constructor(
    private val context: Context,
    private val provider: DownloadProvider,
    private val cache: DownloadCache,
    private val sourceManager: SourceManager,
    private val novelDownloadPreferences: NovelDownloadPreferences,
    private val translationPreferences: TranslationPreferences,
    private val translationService: TranslationService,
    private val xml: XML,
    private val getCategories: GetCategories,
    private val getTracks: GetTracks,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val networkHelper: NetworkHelper,
    private val videoChapterDownloader: VideoChapterDownloader,
    private val store: DownloadStore,
    private val notifier: DownloadNotifier,
    private val chapterImageEmbedder: ChapterImageEmbedder,
) {

    /**
     * Queue where active downloads are kept.
     */
    private val _queueState = MutableStateFlow<List<Download>>(emptyList())
    val queueState = _queueState.asStateFlow()

    /**
     * Novel manga ids whose downloads are individually paused, independent of the global queue
     * state. Downloads of these groups are excluded from the active set while the queue runs.
     */
    private val _pausedNovelMangaIds = MutableStateFlow<Set<Long>>(emptySet())
    val pausedNovelMangaIds = _pausedNovelMangaIds.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Held by every start, stop and queue edit, which come from the main thread, the download worker and the
    // deletion jobs, so a check of isRunning can't interleave with another caller's start or stop
    private val lock = Mutex()

    // Kept when canceled, so the next job can wait for it to finish
    @Volatile
    private var downloaderJob: Job? = null

    @Volatile
    private var running = false

    private val nextRunId = AtomicLong(0L)
    private var activeRunId: Long = 0L

    // Used to avoid spamming warning notifications during bulk queueing.
    private val hasShownQueueSizeWarning = AtomicBoolean(false)

    private val novelChapterTotals = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    private val isJobActive: Boolean
        get() = downloaderJob?.isActive == true

    /**
     * Whether the downloader is running.
     */
    val isRunning: Boolean
        get() = running

    /**
     * Whether the downloader is paused
     */
    @Volatile
    var isPaused: Boolean = false

    init {
        // restore() does blocking DB lookups per queued download; keep it off the main thread or a
        // large restored queue stalls app startup (splash freeze / ANR).
        scope.launch {
            val chapters = withContext(Dispatchers.IO) { store.restore() }
            addAllToQueue(chapters)
        }
    }

    /**
     * Starts the downloader. It doesn't do anything if it's already running or there isn't anything
     * to download.
     *
     * @return a run ID if the downloader is started, null otherwise.
     */
    suspend fun start(): Long? = lock.withLock {
        if (isJobActive || startLocked()) {
            nextRunId.incrementAndGet().also { activeRunId = it }
        } else {
            null
        }
    }

    /**
     * Stops the downloader. When [runId] is provided, only stops if that run is still active.
     */
    suspend fun stop(reason: String? = null, runId: Long? = null) = lock.withLock {
        if (runId != null && runId != activeRunId) return@withLock
        stopLocked(reason)
    }

    // Download jobs check this under the lock: by the time they get it, chapters may have been queued or the
    // downloader stopped and started again, and that newer run must not be stopped
    private suspend fun stopIfFinished(owner: Job) = withContext(NonCancellable) {
        lock.withLock {
            if (downloaderJob === owner && owner.isActive && areAllDownloadsFinished()) stopLocked()
        }
    }

    /**
     * Pauses and stops the downloader, keeping the queue for a later start
     */
    suspend fun pause() = lock.withLock {
        pauseLocked()
        stopLocked()
        // stopLocked clears the flag, but resumeNovelGroup must not restart a queue the user paused
        isPaused = true
    }

    /**
     * Removes everything from the queue.
     */
    suspend fun clearQueue() = lock.withLock {
        cancelDownloaderJob()
        activeRunId = 0L
        running = false

        internalClearQueue()
        isPaused = false
        notifier.dismissProgress()
    }

    /**
     * Pauses downloads for a single novel group without affecting the rest of the queue.
     */
    fun pauseNovelGroup(mangaId: Long) {
        _pausedNovelMangaIds.update { it + mangaId }
        // activeDownloadsFlow will re-evaluate and cancel the in-flight job; status reset
        // happens in launchDownloadJob's CancellationException handler to avoid a race.
    }

    /**
     * Resumes a previously paused novel group, starting the downloader if it isn't running.
     */
    fun resumeNovelGroup(mangaId: Long) {
        _pausedNovelMangaIds.update { it - mangaId }
        if (!isRunning && !isPaused) {
            DownloadJob.start(context)
        }
    }

    private fun startLocked(): Boolean {
        if (isJobActive || queueState.value.isEmpty()) {
            return false
        }

        val pending = queueState.value.filter { it.status != Download.State.DOWNLOADED }
        if (pending.isEmpty()) {
            return false
        }
        pending.forEach {
            if (it.status != Download.State.QUEUE) it.status = Download.State.QUEUE
            // Clear previous errors when retrying.
            it.clearError()
        }

        isPaused = false

        launchDownloaderJob()
        running = true

        return true
    }

    private fun stopLocked(reason: String? = null) {
        cancelDownloaderJob()
        activeRunId = 0L
        running = false
        queueState.value
            .filter { it.status == Download.State.DOWNLOADING }
            .forEach { it.status = Download.State.ERROR }

        if (reason != null) {
            notifier.onWarning(reason)
            return
        }

        if (isPaused && queueState.value.isNotEmpty()) {
            notifier.onPaused()
        } else {
            notifier.onComplete()
        }

        isPaused = false
    }

    private fun pauseLocked() {
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == Download.State.DOWNLOADING }
            .forEach { it.status = Download.State.QUEUE }
        isPaused = true
    }

    /**
     * Runs one chapter per novel, up to the configured number of parallel novels.
     */
    private fun launchDownloaderJob() {
        if (isJobActive) return

        val previousJob = downloaderJob
        downloaderJob = scope.launch {
            // Page writes block, so a canceled job can still be writing the pages this one would start on. Not
            // cancelable, so a job canceled while waiting still finishes after the one before it.
            withContext(NonCancellable) { previousJob?.join() }
            val owner = coroutineContext.job

            val activeDownloadsFlow = combine(
                queueState,
                novelDownloadPreferences.parallelNovelDownloads().changes(),
                // Re-evaluate the active set whenever a group is paused/resumed.
                _pausedNovelMangaIds,
            ) { queue, parallelNovelCount, _ -> queue to parallelNovelCount }
                .transformLatest { (queue, parallelNovelCount) ->
                    while (true) {
                        val pausedIds = _pausedNovelMangaIds.value
                        val activeDownloads = queue.asSequence()
                            .filter { it.status.value <= Download.State.DOWNLOADING.value && it.mangaId !in pausedIds }
                            .distinctBy { it.mangaId }
                            .take(parallelNovelCount.coerceAtLeast(1))
                            .toList()
                        emit(activeDownloads)

                        if (activeDownloads.isEmpty()) break
                        // Suspend until a download enters the ERROR state
                        val activeDownloadsErroredFlow =
                            combine(activeDownloads.map(Download::statusFlow)) { states ->
                                states.contains(Download.State.ERROR)
                            }.filter { it }
                        activeDownloadsErroredFlow.first()
                    }
                }
                .distinctUntilChanged()

            // Use supervisorScope to cancel child jobs when the downloader job is cancelled
            supervisorScope {
                val downloadJobs = mutableMapOf<Download, Job>()

                activeDownloadsFlow.collectLatest { activeDownloads ->
                    val downloadJobsToStop = downloadJobs.filter { it.key !in activeDownloads }
                    downloadJobsToStop.forEach { (download, job) ->
                        job.cancel()
                        downloadJobs.remove(download)
                    }

                    val downloadsToStart = activeDownloads.filter { it !in downloadJobs }
                    downloadsToStart.forEach { download ->
                        downloadJobs[download] = launchDownloadJob(download, owner)
                    }
                }
            }
        }
    }

    private fun CoroutineScope.launchDownloadJob(download: Download, owner: Job) = launchIO {
        try {
            // Removed from the queue between being picked and starting
            if (download !in queueState.value) return@launchIO

            // Per-request pacing now happens in the shared OkHttp client
            // (see PerHostDynamicRateLimitInterceptor), not here.
            val host = download.source.rateLimitHost()
            if (download.bypassRateLimit) {
                InteractiveRateLimitBypass.bypassing(host) { downloadChapter(download) }
            } else {
                // Marks this host as having active background work so an unrelated interactive
                // bypass (e.g. the user browsing the same source) can't let this download's own
                // requests skip pacing too.
                BackgroundRateLimitGuard.active(host) { downloadChapter(download) }
            }

            // Remove successful download from queue
            if (download.status == Download.State.DOWNLOADED) {
                removeFromQueue(download)
            }
            stopIfFinished(owner)
        } catch (e: Throwable) {
            if (e is CancellationException) {
                // Job cancelled (e.g. novel group paused) — reset to QUEUE so it isn't stranded
                // in DOWNLOADING with no active job. Done here to avoid racing with the coroutine.
                if (download.status == Download.State.DOWNLOADING) {
                    download.status = Download.State.QUEUE
                }
                throw e
            }
            logcat(LogPriority.ERROR, e)

            // Mark only this download as failed and continue the queue.
            download.setError(e)
            download.status = Download.State.ERROR

            // If nothing else is pending, stop so the queue doesn't sit "running" with only errors.
            stopIfFinished(owner)
        } finally {
            // Clean up unconditionally (success, error, or early throw before any progress
            // event) so a chapter that fails before novelChapterProgress ever runs doesn't
            // leave a stale total behind for this manga.
            clearNovelChapterTotalIfDone(download.mangaId)
        }
    }

    /**
     * Cancels the queue collector and its active downloads.
     */
    private fun cancelDownloaderJob() {
        downloaderJob?.cancel()
    }

    /**
     * Creates a download object for every chapter and adds them to the downloads queue.
     *
     * @param manga the manga of the chapters to download.
     * @param chapters the list of chapters to download.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     * @return true if the downloader should be started.
     */
    suspend fun queueChapters(
        manga: Manga,
        chapters: List<Chapter>,
        autoStart: Boolean,
        bypassRateLimitChapterIds: Set<Long> = emptySet(),
    ): Boolean {
        logcat { "queueChapters called: manga=${manga.title}, chapters=${chapters.size}, autoStart=$autoStart" }
        if (chapters.isEmpty()) {
            logcat { "queueChapters: No chapters to queue" }
            return false
        }

        val source = sourceManager.get(manga.source) as? CatalogueSource
        if (source == null) {
            logcat { "queueChapters: Source is null or not CatalogueSource. sourceId=${manga.source}" }
            return false
        }
        logcat { "queueChapters: Source is ${source.name}" }

        // Use a background thread for the heavy lifting of checking file existence
        val chaptersToQueue = withContext(Dispatchers.IO) {
            val downloadedChapterIds = provider.findChapterDirs(chapters, manga, source).second.keys

            val queuedChapterIds = HashSet<Long>(queueState.value.size)
            for (queued in queueState.value) {
                queuedChapterIds.add(queued.chapterId)
                // bypassRateLimit is set on new Download objects below, but a chapter already
                // sitting in the queue never reaches that Download.from() call - set it here
                // instead, or the common case (e.g. the reader re-requesting bypass for the same
                // next chapter on every page turn, while it's still downloading from the
                // previous request) silently never applies. Only ever sets it, never clears it:
                // an unrelated queueChapters() call with no bypass intent of its own (the default
                // empty bypassRateLimitChapterIds) must not wipe out a bypass a different caller
                // is still relying on for this same chapter.
                if (queued.chapterId in bypassRateLimitChapterIds) {
                    queued.bypassRateLimit = true
                }
            }

            chapters.asSequence()
                // Filter out those already downloaded (using batch result)
                .filter { it.id !in downloadedChapterIds }
                // Add chapters to queue from the start.
                .sortedByDescending { it.sourceOrder }
                // Filter out those already enqueued.
                .filter { chapter -> chapter.id !in queuedChapterIds }
                // Create a download for each one.
                .map { chapter ->
                    Download.from(
                        manga = manga,
                        chapter = chapter,
                        source = source,
                        bypassRateLimit = chapter.id in bypassRateLimitChapterIds,
                    )
                }
                .toList()
        }

        logcat { "queueChapters: ${chaptersToQueue.size} chapters to queue after filtering" }

        if (chaptersToQueue.isEmpty()) return false

        val wasEmpty = queueState.value.isEmpty()
        addAllToQueue(chaptersToQueue)

        // Start downloader if needed
        if (autoStart && wasEmpty) {
            val queuedDownloads = queueState.value.count { it.source !is UnmeteredSource }
            val maxDownloadsFromSource = queueState.value
                .filter { it.source !is UnmeteredSource }
                .groupBy { it.source.id }
                .maxOfOrNull { it.value.size }
                ?: 0
            if (
                queuedDownloads > DOWNLOADS_QUEUED_WARNING_THRESHOLD ||
                maxDownloadsFromSource > CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD
            ) {
                if (hasShownQueueSizeWarning.compareAndSet(false, true)) {
                    notifier.onWarning(
                        context.stringResource(
                            MR.strings.download_queue_size_warning,
                            context.stringResource(MR.strings.app_name),
                        ),
                        WARNING_NOTIF_TIMEOUT_MS,
                        NotificationHandler.openUrl(context, LibraryUpdateNotifier.HELP_WARNING_URL),
                    )
                }
            }
            return true
        }
        return !isRunning && novelDownloadPreferences.resumeQueueOnNewChapters().get()
    }

    /**
     * Downloads a chapter.
     *
     * @param download the chapter to be downloaded.
     */
    private suspend fun downloadChapter(download: Download) {
        val mangaDir = provider.getMangaDir(download.mangaTitle, download.source).getOrElse { e ->
            download.setError(e)
            download.status = Download.State.ERROR
            notifier.onError(e.message, download.chapterName, download.mangaTitle, download.mangaId)
            return
        }

        val availSpace = DiskUtil.getAvailableStorageSpace(mangaDir)
        if (availSpace != -1L && availSpace < MIN_DISK_SPACE) {
            download.error = context.stringResource(MR.strings.download_insufficient_space)
            download.status = Download.State.ERROR
            notifier.onError(
                download.error,
                download.chapterName,
                download.mangaTitle,
                download.mangaId,
            )
            return
        }

        val chapterDirname = provider.getChapterDirName(
            download.chapterName,
            download.chapterScanlator,
            download.chapterUrl,
        )

        // Being stopped after the download is moved into place but before it's indexed leaves a finished download
        // on disk that is still queued, and downloading it again would save a second copy next to it
        if (mangaDir.findFile("$chapterDirname.zip") != null ||
            mangaDir.findFile("$chapterDirname.cbz") != null ||
            mangaDir.findFile(chapterDirname) != null
        ) {
            mangaDir.findFile(chapterDirname + TMP_DIR_SUFFIX)?.delete()
            val mangaForCache = getManga.await(download.mangaId) ?: Manga.create().copy(
                id = download.mangaId,
                source = download.source.id,
                title = download.mangaTitle,
            )
            cache.addChapter(chapterDirname, mangaDir, mangaForCache)
            download.status = Download.State.DOWNLOADED
            return
        }

        val tmpDir = mangaDir.createDirectory(chapterDirname + TMP_DIR_SUFFIX)!!
        var isVideoDownload = false
        val chapterPolicies = mutableListOf<ChapterPolicySidecar.Entry>()
        var chapterRequestScope: ChapterRequestScope? = null

        try {
            val sourceContext = (download.source as? JsSource)?.forSession(null)?.captureDocumentContext()
            chapterRequestScope = sourceContext?.let { PluginChapterRequestPolicy(it, networkHelper).newRequestScope() }
            if (!download.bypassRateLimit) {
                networkHelper.rateLimitInterceptor.awaitDownload(download.source.rateLimitHost())
            }
            // If the page list already exists, start from the file
            val pageList = download.pages ?: run {
                // Otherwise, pull page list from network and add them to download object
                val pages = download.source.getPageList(download.toDomainChapter().toSChapter())

                if (pages.isEmpty()) {
                    throw Exception(context.stringResource(MR.strings.page_list_empty_error))
                }
                // Don't trust index from source
                val reIndexedPages = pages.mapIndexed { index, page ->
                    Page(
                        index = index,
                        url = page.url,
                        uri = page.uri,
                    ).also { it.copyChapterContentFrom(page) }
                }
                download.pages = reIndexedPages
                reIndexedPages
            }

            download.status = Download.State.DOWNLOADING

            // Queue restoration and reindexing can recreate pages without transient source context.
            val owningWork = getManga.await(download.mangaId)
            val owningChapter = getChapter.await(download.chapterId)
            pageList.forEach {
                it.workPath = owningWork?.url
                if (owningWork != null && owningChapter != null) {
                    it.contentHints =
                        tachiyomi.source.model.SourceMetadata.contentHints(owningWork.memo, owningChapter.memo)
                }
            }

            // The chapter is only known to be a video chapter after its HTML is in hand, so the first
            // page's text is fetched up front and reused by whichever branch runs below.
            val firstPage = pageList.first()
            if (!fetchNovelPageText(firstPage, download)) {
                throw (firstPage.status as? Page.State.Error)?.error
                    ?: Exception("Chapter is empty - the source returned no text")
            }
            val firstContent = requireNotNull(firstPage.chapterContent)
            val videoDirectives = NovelWebViewChapterDirectives.fromContent(firstContent).takeIf { it.video != null }

            check(sourceContext == null || sourceContext.source.isCurrent(sourceContext)) {
                "Plugin context changed while fetching chapter download"
            }

            if (videoDirectives != null) {
                isVideoDownload = true
                videoChapterDownloader.download(
                    html = firstContent.html,
                    directives = videoDirectives,
                    pluginJavaScript = (download.source as? JsSource)?.customJS.orEmpty(),
                    directory = tmpDir,
                    baseUrl = videoChapterBaseUrl(download, sourceContext),
                    novelTitle = download.mangaTitle,
                    chapterTitle = download.chapterName,
                    chapterPolicy = firstContent.policy,
                    requestScope = chapterRequestScope,
                    managedClient = if (sourceContext != null) networkHelper.pluginMediaClient else null,
                ) { done, total ->
                    if (total > 0) firstPage.progress = (done * 100 / total).coerceIn(0, 100)
                    notifier.onProgressChange(download, done to total.coerceAtLeast(1))
                }
                pageList.forEach { page ->
                    page.progress = 100
                    page.status = Page.State.Ready
                }
            } else {
                for (page in pageList) {
                    currentCoroutineContext().ensureActive()
                    if (page === firstPage || fetchNovelPageText(page, download)) {
                        saveNovelPage(page, download, tmpDir, chapterPolicies, sourceContext, chapterRequestScope)
                    }
                    notifier.onProgressChange(download, novelChapterProgress(download))
                }
            }

            currentCoroutineContext().ensureActive()
            val failed = pageList.count { it.status != Page.State.Ready }
            if (failed > 0) {
                val pageError = pageList.firstNotNullOfOrNull { (it.status as? Page.State.Error)?.error }
                if (pageError != null) {
                    download.setError(pageError)
                } else {
                    download.error = context.stringResource(
                        TDMR.strings.download_incomplete_error,
                        failed,
                        pageList.size,
                    )
                }
                download.status = Download.State.ERROR
                notifier.onError(download.error, download.chapterName, download.mangaTitle, download.mangaId)
                return
            }

            if (!isVideoDownload) ChapterPolicySidecar.write(tmpDir, chapterPolicies)

            val manga = getManga.await(download.mangaId)
            val chapter = getChapter.await(download.chapterId)
            if (!isVideoDownload && manga != null && chapter != null) {
                createComicInfoFile(
                    tmpDir,
                    manga,
                    chapter,
                    download.source,
                )
            }

            if (isVideoDownload) {
                check(tmpDir.renameTo(chapterDirname)) { "Failed to finalize video chapter directory" }
            } else {
                archiveChapter(mangaDir, chapterDirname, tmpDir)
            }

            val mangaForCache = manga ?: Manga.create().copy(
                id = download.mangaId,
                source = download.source.id,
                title = download.mangaTitle,
            )
            cache.addChapter(chapterDirname, mangaDir, mangaForCache)

            if (!isVideoDownload) DiskUtil.createNoMediaFile(tmpDir, context)

            download.status = Download.State.DOWNLOADED

            // Queue text chapters for translation if enabled.
            if (!isVideoDownload &&
                chapterPolicies.all { ContentTypeCapabilities.allowsChapterTranslate(it.policy.type) } &&
                translationPreferences.translationEnabled().get() &&
                translationPreferences.autoTranslateDownloads().get()
            ) {
                if (manga != null && chapter != null) {
                    translationService.enqueue(
                        manga = manga,
                        chapter = chapter,
                        priority = TranslationService.PRIORITY_LOW,
                    )
                    TranslationJob.start(context)
                }
            }
        } catch (error: Throwable) {
            if (isVideoDownload) tmpDir.delete()
            if (error is CancellationException) throw error
            // If the page list threw, it will resume here
            logcat(LogPriority.ERROR, error)
            download.setError(error)
            download.status = Download.State.ERROR
            notifier.onError(error.message, download.chapterName, download.mangaTitle, download.mangaId)
        } finally {
            chapterRequestScope?.close()
        }
    }

    private suspend fun saveNovelPage(
        page: Page,
        download: Download,
        tmpDir: UniFile,
        chapterPolicies: MutableList<ChapterPolicySidecar.Entry>,
        sourceContext: JsSource.DocumentContext?,
        requestScope: ChapterRequestScope?,
    ) {
        val content = requireNotNull(page.chapterContent) { "Missing typed chapter content" }
        check(sourceContext == null || sourceContext.source.isCurrent(sourceContext)) {
            "Plugin context changed during chapter download"
        }
        val digitCount = (download.pages?.size ?: 0).toString().length.coerceAtLeast(3)
        val filename = "%0${digitCount}d.html".format(Locale.ENGLISH, page.number)
        val htmlContent = if (novelDownloadPreferences.downloadChapterImages().get()) {
            val resolvedBase = sourceContext?.let {
                resolvePluginChapterDocumentBase(it, page.url, page.workPath)
            } ?: page.url.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: NovelWebViewChapterMeta.READER_DOCUMENT_BASE_URL
            val baseUrl = NovelReaderDocumentPolicy.prepare(
                resolvedBase,
                content.policy,
                { origin -> requestScope?.allowsOrigin(origin) == true },
            ).baseUrl
            chapterImageEmbedder.processHtml(
                content.html,
                baseUrl,
                tmpDir,
                sourceContext?.imageRequestInit,
                requestScope,
            ) { completed, total ->
                page.progress = completed * 100 / total
                notifier.onProgressChange(download, completed to total)
            }
        } else {
            content.html
        }

        val file = try {
            tmpDir.createFile(filename)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to create file $filename" }
            null
        }
        if (file == null) {
            page.status = Page.State.Error(Exception("Failed to create file $filename"))
            return
        }

        file.openOutputStream().use { it.write(htmlContent.toByteArray()) }
        chapterPolicies += ChapterPolicySidecar.Entry(
            file = requireNotNull(file.name) { "Missing downloaded chapter filename" },
            policy = content.policy,
        )
        page.uri = file.uri
        page.progress = 100
        page.status = Page.State.Ready
    }

    /**
     * Base url for the headless download WebView. It must match what the reader uses for the same
     * chapter: media hosts routinely gate manifests and segments on Referer, and a synthetic origin
     * makes them answer 400/403 even though the very same url plays fine online.
     */
    private suspend fun videoChapterBaseUrl(download: Download, context: JsSource.DocumentContext?): String {
        if (context != null) {
            return resolvePluginChapterDocumentBase(
                context,
                download.chapterUrl,
                getManga.await(download.mangaId)?.url,
            )
        }
        return NovelWebViewChapterMeta.resolveWebViewBaseUrl(
            chapterUrl = download.chapterUrl,
            novelUrl = getManga.await(download.mangaId)?.url,
            sourceBaseUrl = null,
        )?.let {
            networkHelper.domainForwarding.rewrite(it, fromJsPlugin = false)
        } ?: NovelWebViewChapterMeta.READER_DOCUMENT_BASE_URL
    }

    private suspend fun fetchNovelPageText(page: Page, download: Download): Boolean {
        if (page.text == null) {
            logcat { "  -> Fetching novel page text for page ${page.number}" }
            var attemptedRateLimitRetry = false
            while (true) {
                try {
                    page.chapterContent = ((download.source as? JsSource)?.forSession(null) ?: download.source)
                        .fetchChapterContent(page)
                    logcat { "  -> Fetched text, length=${page.text?.length ?: 0}" }
                    break
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    if (!attemptedRateLimitRetry && isRateLimitedNovelDownloadError(error)) {
                        attemptedRateLimitRetry = true
                        val cooldownMs = networkHelper.rateLimitInterceptor.downloadCooldownMillis(
                            download.source.rateLimitHost(),
                        )
                        val backoffMs = maxOf(cooldownMs * 2L, MIN_RATE_LIMIT_RETRY_DELAY_MS)
                        logcat(LogPriority.WARN, error) {
                            "  -> Rate limited while fetching novel page ${page.number}; retrying once after ${backoffMs}ms"
                        }
                        delay(backoffMs)
                        if (!isRunning) {
                            throw CancellationException("Downloader stopped during rate-limit retry")
                        }
                        continue
                    }
                    logcat(LogPriority.ERROR, error) { "  -> Error fetching novel page text" }
                    page.status = Page.State.Error(error)
                    return false
                }
            }
        }
        val content = page.chapterContent
        try {
            content?.requireDownloadable()
        } catch (error: IllegalStateException) {
            page.text = null
            page.status = Page.State.Error(error)
            return false
        }
        if (page.text.isNullOrBlank()) {
            logcat(LogPriority.ERROR) { "  -> Novel page ${page.number} returned no text; failing download" }
            page.status = Page.State.Error(Exception("Chapter is empty - the source returned no text"))
            return false
        }
        return true
    }

    private fun archiveChapter(mangaDir: UniFile, dirname: String, tmpDir: UniFile) {
        val zip = mangaDir.createFile("$dirname.zip$TMP_DIR_SUFFIX")!!
        val compressionLevel = novelDownloadPreferences.zipCompressionLevel().get()
        ZipWriter(context, zip, compressionLevel).use { writer ->
            tmpDir.listFiles()?.forEach { file ->
                writer.write(file)
            }
        }
        zip.renameTo("$dirname.zip")
        tmpDir.delete()
    }

    /**
     * Creates a ComicInfo.xml file inside the given directory.
     */
    private suspend fun createComicInfoFile(
        dir: UniFile,
        manga: Manga,
        chapter: Chapter,
        source: CatalogueSource,
    ) {
        val categories = getCategories.await(manga.id).map { it.name.trim() }.takeUnless { it.isEmpty() }
        val urls = getTracks.await(manga.id)
            .mapNotNull { track ->
                track.remoteUrl.takeUnless { url -> url.isBlank() }?.trim()
            }
            .plus(chapter.url.trim())
            .distinct()

        val comicInfo = getComicInfo(
            manga,
            chapter,
            urls,
            categories,
            source.name,
        )

        // Remove the old file
        dir.findFile(COMIC_INFO_FILE)?.delete()
        dir.createFile(COMIC_INFO_FILE)!!.openOutputStream().use {
            val comicInfoString = xml.encodeToString(ComicInfo.serializer(), comicInfo)
            it.write(comicInfoString.toByteArray())
        }
    }

    /**
     * Returns true if all the queued downloads are in DOWNLOADED or ERROR state.
     */
    private fun areAllDownloadsFinished(): Boolean {
        return queueState.value.none { it.status.value <= Download.State.DOWNLOADING.value }
    }

    private fun novelChapterProgress(download: Download): Pair<Int, Int> {
        val outstanding = queueState.value.count { it.mangaId == download.mangaId }
        val total = novelChapterTotals.merge(download.mangaId, outstanding, ::maxOf)!!
        return (total - outstanding + 1).coerceIn(1, total) to total
    }

    // Called when a novel download job ends, on every path (success, error, or cancellation).
    // Removes the manga's tracked total once no queued/downloading novel chapters remain for
    // it, so a stale total can't leak into a later, unrelated download batch.
    private fun clearNovelChapterTotalIfDone(mangaId: Long) {
        val hasOutstanding = queueState.value.any {
            it.mangaId == mangaId && it.status.value <= Download.State.DOWNLOADING.value
        }
        if (!hasOutstanding) novelChapterTotals.remove(mangaId)
    }

    private fun addAllToQueue(downloads: List<Download>) {
        _queueState.update { current ->
            val alreadyQueued = current.mapTo(HashSet(current.size)) { it.chapterId }
            val toAdd = downloads.filter { it.chapterId !in alreadyQueued }
            toAdd.forEach { download -> download.status = Download.State.QUEUE }
            store.addAll(toAdd)
            current + toAdd
        }
    }

    private fun removeFromQueue(download: Download) {
        _queueState.update {
            store.remove(download)
            if (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE) {
                download.status = Download.State.NOT_DOWNLOADED
            }
            it - download
        }
    }

    private inline fun removeFromQueueIf(predicate: (Download) -> Boolean) {
        _queueState.update { queue ->
            val downloads = queue.filter { predicate(it) }
            store.removeAll(downloads)
            downloads.forEach { download ->
                if (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE) {
                    download.status = Download.State.NOT_DOWNLOADED
                }
            }
            queue - downloads
        }
    }

    private fun removeFromQueue(chapters: List<Chapter>) {
        val chapterIds = chapters.mapTo(HashSet()) { it.id }
        removeFromQueueIf { it.chapterId in chapterIds }
    }

    suspend fun removeFromQueue(manga: Manga) = lock.withLock {
        removeFromQueueIf { it.mangaId == manga.id }
    }

    suspend fun removeMangasFromQueue(mangas: List<Manga>) = lock.withLock {
        val mangaIds = mangas.mapTo(HashSet()) { it.id }
        removeFromQueueIf { it.mangaId in mangaIds }
    }

    private fun internalClearQueue() {
        _queueState.update {
            it.forEach { download ->
                if (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE) {
                    download.status = Download.State.NOT_DOWNLOADED
                }
            }
            store.clear()
            emptyList()
        }

        hasShownQueueSizeWarning.set(false)
    }

    /**
     * Replaces the queue with [transform] applied to the current queue. It runs under the lock, so downloads
     * queued or removed meanwhile aren't lost to a stale copy of the queue.
     */
    suspend fun updateQueue(transform: (List<Download>) -> List<Download>) = editQueue {
        // One update, since chapters are queued without the lock
        _queueState.update { queue ->
            val downloads = transform(queue).distinctBy { it.chapterId }
            val kept = downloads.mapTo(HashSet()) { it.chapterId }
            queue.forEach { download ->
                if (download.chapterId !in kept &&
                    (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE)
                ) {
                    download.status = Download.State.NOT_DOWNLOADED
                }
            }
            downloads.forEach { it.status = Download.State.QUEUE }
            store.clear()
            store.addAll(downloads)
            downloads
        }
    }

    /**
     * Removes [chapters] from the queue, keeping the state of the downloads that stay.
     */
    suspend fun dequeue(chapters: List<Chapter>) = editQueue {
        removeFromQueue(chapters)
    }

    private suspend inline fun editQueue(edit: () -> Unit) = lock.withLock {
        val wasRunning = isJobActive
        try {
            if (wasRunning) pauseLocked()

            edit()

            if (wasRunning) {
                if (queueState.value.isEmpty() || !startLocked()) stopLocked()
            }
        } finally {
            if (wasRunning && !isJobActive) running = false
        }
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
        const val CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 15
        private const val DOWNLOADS_QUEUED_WARNING_THRESHOLD = 30
        private const val MIN_RATE_LIMIT_RETRY_DELAY_MS = 3_500L
        private const val RATE_LIMITED_PLUGIN_ERROR_CODE = "Too many requests (429). Please try again later."
        private val HTTP_429_REGEX = Regex("""\b429\b""")

        internal fun isRateLimitedNovelDownloadError(error: Throwable): Boolean {
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 8) {
                when (current) {
                    is HttpException -> if (current.code == 429) return true
                    is JsRuntimeException -> {
                        if (
                            current.pluginErrorCode == RATE_LIMITED_PLUGIN_ERROR_CODE ||
                            current.httpStatus == 429 ||
                            HTTP_429_REGEX.containsMatchIn(current.message.orEmpty())
                        ) {
                            return true
                        }
                    }
                }
                current = current.cause
                depth++
            }
            return false
        }
    }
}

// Arbitrary minimum required space to start a download: 200 MB
private const val MIN_DISK_SPACE = 200L * 1024 * 1024
