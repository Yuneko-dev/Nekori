@file:Suppress("ktlint:standard:max-line-length")

package eu.kanade.tachiyomi.ui.reader

import android.content.Context
import androidx.annotation.IntRange
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.manga.model.readerOrientation
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.presentation.reader.appbars.BottomBarItemState
import eu.kanade.presentation.reader.appbars.deserializeBottomBarItems
import eu.kanade.presentation.reader.appbars.serialize
import eu.kanade.tachiyomi.data.download.ChapterPolicySidecar
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.sync.SyncDataJob
import eu.kanade.tachiyomi.data.translation.TranslationRequestTracker
import eu.kanade.tachiyomi.data.translation.TranslationService
import eu.kanade.tachiyomi.discord.SensitiveContentPolicy
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsplugin.ScreenPluginWorkflow
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.awaitSource
import eu.kanade.tachiyomi.source.isNovelSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.novel.PagedNovelSource
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.quote.Quote
import eu.kanade.tachiyomi.ui.reader.quote.QuoteManager
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReplacementTarget
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ContentConfig
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ContentPipeline
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.NovelPageLoader
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.NovelProgress
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ReaderChapterPolicy
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.RenderTarget
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewImageCache
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewViewer
import eu.kanade.tachiyomi.util.chapter.ChapterImageEmbedder
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import eu.kanade.tachiyomi.util.chapter.filterDownloaded
import eu.kanade.tachiyomi.util.chapter.removeDuplicates
import eu.kanade.tachiyomi.util.source.getMangaUrlOrNull
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.core.archive.archiveReader
import mihon.core.common.extensions.toEpochMillisOrZero
import mihon.core.metro.AppCoroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.history.repository.ReadingSessionRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelStructureSnapshot
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.model.TranslationLocator
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.isLocalNovel
import tachiyomi.source.model.SourceMetadata
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.getValue
import kotlin.time.Clock
import kotlin.time.Instant
import tachiyomi.domain.chapter.model.Chapter as DomainChapter

/**
 * Presenter used by the activity to perform background operations.
 */
enum class TranslationUiStatus {
    ORIGINAL,
    LOADING,
    TRANSLATED,
    ERROR,
    CANCELLED,
}

@AssistedInject
class ReaderViewModel(
    @Assisted private val savedState: SavedStateHandle,
    private val context: Context,
    private val sourceManager: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    val readerPreferences: ReaderPreferences,
    private val basePreferences: BasePreferences,
    private val novelDownloadPreferences: NovelDownloadPreferences,
    private val trackPreferences: TrackPreferences,
    private val trackChapter: TrackChapter,
    private val getManga: GetManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getNextChapters: GetNextChapters,
    private val upsertHistory: UpsertHistory,
    private val readingSessionRepository: ReadingSessionRepository,
    private val updateChapter: UpdateChapter,
    private val setMangaViewerFlags: SetMangaViewerFlags,
    private val libraryPreferences: LibraryPreferences,
    private val translationPreferences: TranslationPreferences,
    private val translationService: TranslationService,
    private val getLibraryManga: GetLibraryManga,
    private val novelStructureRepository: NovelStructureRepository,
    private val syncChaptersWithSource: SyncChaptersWithSource,
    private val sensitiveContentPolicy: SensitiveContentPolicy,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val jsPluginManager: JsPluginManager,
    private val pluginWorkflowSessions: PluginWorkflowSessions,
    private val syncPreferences: SyncPreferences,
    private val networkHelper: NetworkHelper,
    private val downloadCache: DownloadCache,
    private val chapterImageEmbedder: ChapterImageEmbedder,
    private val quoteManager: QuoteManager,
) : ViewModel() {

    @AssistedFactory
    @ViewModelAssistedFactoryKey(ReaderViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): ReaderViewModel {
            return create(extras.createSavedStateHandle())
        }

        fun create(@Assisted savedState: SavedStateHandle): ReaderViewModel
    }

    val isPreview = savedState.get<Boolean>(NovelReaderPreview.EXTRA) == true
    private val preview by lazy {
        if (isPreview) {
            NovelReaderPreview {
                context.assets.open(NovelReaderPreview.ASSET).bufferedReader().use { it.readText() }
            }
        } else {
            null
        }
    }

    /** Background translation of the chapter after the current one. Dies with [viewModelScope]. */
    private val nextChapterPrefetch = ChapterPrefetch(viewModelScope)
    private val pluginWorkflow = ScreenPluginWorkflow { plugin ->
        pluginWorkflowSessions.acquire(plugin, savedState.get<String>(ReaderActivity.PLUGIN_SESSION_ID))
    }
    val pluginSessionId: String? get() = pluginWorkflow.sessionId
    private var capturedSource: Source? = null
    private val chapterLoadsAhead = InFlightChapterLoads()

    private val contentPipeline = ContentPipeline(readerPreferences)

    private val mutableState = MutableStateFlow(
        State(
            translationMasterEnabled = translationPreferences.translationEnabled().get(),
            isTranslating = false,
        ),
    )
    val state = mutableState.asStateFlow()

    /**
     * Ids of the manga and chapter the reader was launched with, taken from the activity intent.
     */
    val mangaId = savedState.get<Long>("manga") ?: -1L
    private val initialChapterId = savedState.get<Long>("chapter") ?: -1L

    @Volatile
    private var searchJumpChapterId: Long? = if (savedState.contains("search_jump_guard_chapter")) {
        savedState["search_jump_guard_chapter"]
    } else {
        initialChapterId.takeIf {
            it > 0 && savedState.get<Float>(ReaderActivity.INITIAL_POSITION)
                ?.let { position -> position.isFinite() && position > 0f && position <= 1f } == true
        }.also { savedState["search_jump_guard_chapter"] = it }
    }

    fun isSearchJumpGuarded(chapterId: Long?): Boolean = chapterId != null && searchJumpChapterId == chapterId

    fun takeInitialPosition(chapterId: Long): Float? =
        if (chapterId == initialChapterId) {
            savedState.get<Float>(ReaderActivity.INITIAL_POSITION)?.also {
                // Keep the null in saved state so process restoration cannot replay the launch default.
                savedState[ReaderActivity.INITIAL_POSITION] = null
            }?.takeIf { it.isFinite() && it in 0f..1f }
        } else {
            null
        }

    val hasValidArgs = isPreview || (mangaId != -1L && initialChapterId != -1L)

    private val eventChannel = Channel<Event>()
    val eventFlow = eventChannel.receiveAsFlow()

    /**
     * The manga loaded in the reader. It can be null when instantiated for a short time.
     */
    val manga: Manga?
        get() = state.value.manga

    /**
     * The chapter id of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterId = savedState.get<Long>("chapter_id") ?: -1L
        set(value) {
            savedState["chapter_id"] = value
            field = value
        }

    /**
     * The visible page index of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterPageIndex = savedState.get<Int>("page_index") ?: -1
        set(value) {
            savedState["page_index"] = value
            field = value
        }

    /**
     * The chapter loader for the loaded manga. It'll be null until [manga] is set.
     */
    private var loader: ChapterLoader? = null

    /**
     * Novel scroll progress (0-100%) via SavedState. Persists synchronously before process death,
     */
    private var novelScrollProgress = savedState.get<Int>("novel_scroll_progress") ?: -1
        set(value) {
            savedState["novel_scroll_progress"] = value
            field = value
        }

    /**
     * The time the chapter was started reading
     */
    private var chapterReadStartTime: Long? = null

    private var chapterToDownload: Download? = null

    private var unfilteredChapterList: List<DomainChapter>? = null

    private suspend fun getUnfilteredChapterList(): List<DomainChapter> {
        return unfilteredChapterList
            ?: getChaptersByMangaId.await(manga!!.id, applyScanlatorFilter = false)
                .also { unfilteredChapterList = it }
    }

    /**
     * Chapter list for the active manga. Loaded in [init] to avoid blocking the UI.
     */
    private val chapterListRef = AtomicReference<List<ReaderChapter>>(emptyList())
    private val chapterList: List<ReaderChapter>
        get() = preview?.let { listOf(it.chapter) } ?: chapterListRef.get()

    private suspend fun buildReaderChapterList(selectedChapterId: Long): List<ReaderChapter> {
        val manga = manga!!
        val chapters = getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true)
            .let { filtered ->
                if (filtered.any { it.id == selectedChapterId }) {
                    filtered
                } else {
                    filtered + getUnfilteredChapterList().filter { it.id == selectedChapterId }
                }
            }

        val selectedChapter = chapters.find { it.id == selectedChapterId }
            ?: error("Requested chapter of id $selectedChapterId not found in chapter list")

        val chaptersForReader = when {
            (readerPreferences.skipRead.get() || readerPreferences.skipFiltered.get()) -> {
                val filteredChapters = chapters.filterNot {
                    when {
                        readerPreferences.skipRead.get() && it.read -> true
                        readerPreferences.skipFiltered.get() -> {
                            (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_READ && !it.read) ||
                                (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_UNREAD && it.read) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_DOWNLOADED &&
                                        !downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_NOT_DOWNLOADED &&
                                        downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_BOOKMARKED && !it.bookmark) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_NOT_BOOKMARKED && it.bookmark)
                        }
                        else -> false
                    }
                }

                if (filteredChapters.any { it.id == selectedChapterId }) {
                    filteredChapters
                } else {
                    filteredChapters + listOf(selectedChapter)
                }
            }
            else -> chapters
        }

        val sortedChapters = chaptersForReader.sortedWith(getChapterSort(manga, sortDescending = false))

        return sortedChapters
            .run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(selectedChapter)
                } else {
                    this
                }
            }
            .run {
                if (basePreferences.downloadedOnly.get()) {
                    filterDownloaded(manga, downloadCache)
                } else {
                    this
                }
            }
            .map(::ReaderChapter)
    }

    private suspend fun refreshChapterList(selectedChapterId: Long) {
        val existing = chapterList.associateBy { it.chapter.id }
        val refreshed = buildReaderChapterList(selectedChapterId)
            .map { existing[it.chapter.id] ?: it }
        chapterListRef.set(refreshed)
    }

    suspend fun getChapterDrawerSnapshot(currentChapterId: Long): ReaderChapterDrawerSnapshot? = withIOContext {
        val currentManga = manga ?: return@withIOContext null
        val items = chapterList.map { readerChapter ->
            val chapter = readerChapter.chapter
            ReaderChapterDrawerItem(
                id = chapter.id,
                name = chapter.name,
                dateUpload = chapter.dateUpload.toEpochMillisOrZero(),
                releaseLabel = SourceMetadata.chapter(chapter.memo)?.releaseLabel,
                read = chapter.read,
                chapterNumber = chapter.chapterNumber,
            )
        }
        buildReaderChapterDrawerSnapshot(
            items = items,
            structure = if (isPreview) null else novelStructureRepository.get(currentManga.id),
            currentChapterId = currentChapterId,
        )
    }

    fun beginChapterNavigation(source: ReaderNavigationSource): ReaderNavigationRequest? =
        navigationGuard.begin(source)

    suspend fun beginAutomaticChapterNavigation(): ReaderNavigationRequest =
        navigationGuard.beginAutomaticWhenIdle()

    fun finishChapterNavigation(request: ReaderNavigationRequest) {
        navigationGuard.finish(request)
    }

    private val pendingTranslationAheadChapterIds = mutableSetOf<Long>()

    private val downloadAheadAmount = novelDownloadPreferences.autoDownloadWhileReading.get()

    /** Serializes novel progress saves to prevent concurrent saves racing each other. */
    private val novelProgressMutex = Mutex()
    private val pagedChapterLoadMutex = Mutex()
    private val navigationCommitMutex = Mutex()
    private val navigationGuard = ReaderNavigationGuard()
    private val translationRequests = TranslationRequestTracker()
    private val forceRetranslateChapterId = AtomicLong(NO_NAVIGATION_REQUEST)

    /**
     * Serializes history writes so the read+clear of [chapterReadStartTime] is atomic. A pause flush
     * and a chapter-change flush can fire concurrently; without this both read the same start time
     * before either clears it, double-counting the session's read duration.
     */
    private val historyMutex = Mutex()

    init {
        translationPreferences.translationEnabled().changes()
            .onEach { enabled ->
                mutableState.update {
                    it.copy(
                        translationMasterEnabled = enabled,
                        isTranslating = if (enabled) it.isTranslating else false,
                        translationStatus = if (enabled) it.translationStatus else TranslationUiStatus.ORIGINAL,
                        translationProgress = if (enabled) it.translationProgress else 0f,
                    )
                }
                if (!enabled) {
                    translationRequests.invalidate()
                    eventChannel.send(Event.ReloadWithTranslation)
                }
            }
            .launchIn(viewModelScope)

        // To save state
        state.map { it.viewerChapters?.currChapter }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach { currentChapter ->
                if (chapterPageIndex >= 0) {
                    // Restore from SavedState
                    currentChapter.requestedPage = chapterPageIndex
                } else if (!currentChapter.chapter.read) {
                    currentChapter.requestedPage = currentChapter.chapter.lastPageRead
                } else {
                    // Chapter already read: restore last position if preference is enabled
                    val isNovel = manga?.isNovel == true
                    val restorePosition = if (isNovel) {
                        libraryPreferences.novelReadProgress100.get()
                    } else {
                        libraryPreferences.mangaReadProgress100.get()
                    }
                    if (restorePosition) {
                        currentChapter.requestedPage = currentChapter.chapter.lastPageRead
                    }
                }

                chapterId = currentChapter.chapter.id

                // For novels: override with SavedState progress if available (survives process death
                // even when the mutex-serialized DB write hasn't completed yet)
                if (novelScrollProgress > 0) {
                    currentChapter.requestedPage = novelScrollProgress
                    novelScrollProgress = -1
                }
            }
            .launchIn(viewModelScope)

        downloadManager.statusFlow()
            .filter { it.status == Download.State.DOWNLOADED }
            .onEach { download ->
                if (pendingTranslationAheadChapterIds.remove(download.chapterId)) {
                    enqueueDownloadedChapterForTranslation(download.chapterId)
                }
            }
            .launchIn(viewModelScope)

        if (hasValidArgs) {
            viewModelScope.launch { init() }
        }
    }

    override fun onCleared() {
        pluginWorkflow.close()
        val currentChapters = state.value.viewerChapters
        if (currentChapters != null) {
            currentChapters.unref()
            chapterToDownload?.let {
                appScope.launch {
                    downloadManager.addDownloadsToStartOfQueue(listOf(it))
                }
            }
        }
    }

    /**
     * Called when the user pressed the back button and is going to leave the reader. Used to
     * trigger deletion of the downloaded chapters.
     */
    fun onActivityFinish() {
        deletePendingChapters()
    }

    /**
     * Initializes this presenter with the [mangaId] and [initialChapterId] the reader was launched
     * with. This method will fetch the manga from the database and initialize the initial chapter.
     * Failures are reported through [State.initError].
     */
    private suspend fun init() {
        withIOContext {
            try {
                preview?.let {
                    it.load()
                    chapterId = it.chapter.chapter.id!!
                    mutableState.update { state ->
                        state.copy(
                            manga = it.manga,
                            workContentType = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
                            currentChapterContentType = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
                            isCurrentChapterCheckpoint = false,
                            isTranslating = false,
                        )
                    }
                    commitViewerChapters(ViewerChapters(it.chapter, null, null), null, false)
                    return@withIOContext
                }
                val manga = getManga.await(mangaId) ?: error("Requested manga of id $mangaId not found")
                if (chapterId == -1L) chapterId = initialChapterId

                val source = sourceManager.getOrStub(manga.source)
                capturedSource = source
                val workContentType = ContentTypeCapabilities.resolveWorkContentType(source, manga.memo)
                val shouldArmAutoTranslate = ContentTypeCapabilities.allowsChapterTranslate(workContentType) &&
                    translationPreferences.translationEnabled().get() &&
                    translationPreferences.smartAutoTranslate().get()
                mutableState.update {
                    it.copy(
                        manga = manga,
                        workContentType = workContentType,
                        currentChapterContentType = workContentType,
                        isCurrentChapterCheckpoint = false,
                        isTranslating = shouldArmAutoTranslate,
                    )
                }
                loader =
                    ChapterLoader(
                        context = context,
                        downloadManager = downloadManager,
                        downloadProvider = downloadProvider,
                        manga = manga,
                        source = source,
                        jsPluginManager = jsPluginManager,
                        sourceManager = sourceManager,
                        bindPlugin = { plugin ->
                            pluginWorkflow.bind(plugin).also { bound ->
                                val resolved = ContentTypeCapabilities.resolveWorkContentType(bound, manga.memo)
                                if (resolved != state.value.workContentType) {
                                    mutableState.update { current ->
                                        current.copy(
                                            workContentType = resolved,
                                            isTranslating = current.isTranslating &&
                                                ContentTypeCapabilities.allowsChapterTranslate(resolved),
                                        )
                                    }
                                }
                            }
                        },
                    )

                chapterListRef.set(buildReaderChapterList(chapterId))
                loadChapter(loader!!, chapterList.first { chapterId == it.chapter.id })
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                // A published chapter error is retryable inside the reader; only initialization
                // failures without a chapter should close the activity.
                if (state.value.viewerChapters?.currChapter?.state !is ReaderChapter.State.Error) {
                    mutableState.update { it.copy(initError = e) }
                }
            }
        }
    }

    /**
     * Loads the given [chapter] with this [loader] and updates the currently active chapters.
     * Callers must handle errors.
     */
    private suspend fun loadChapter(
        loader: ChapterLoader,
        chapter: ReaderChapter,
        forceFromSource: Boolean = false,
        navigationRequest: ReaderNavigationRequest? = null,
        flushHistoryBeforeCommit: Boolean = false,
    ): Boolean {
        // Keep the errored chapter in ViewerChapters so the viewer can render its actionable
        // error state. The caller still receives the failure after the navigation commit.
        val loadError = try {
            loader.loadChapter(chapter, forceFromSource)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }

        val pagedChapterPages = if (loadError == null) loadAdjacentPagedPages(chapter) else emptyMap()
        val newChapters = buildViewerChapters(chapter, pagedChapterPages)

        val committed = commitViewerChapters(
            newChapters = newChapters,
            navigationRequest = navigationRequest,
            flushHistoryBeforeCommit = flushHistoryBeforeCommit,
        )

        if (loadError != null) throw loadError

        if (committed) {
            // Prioritize this chapter for translation if it's a novel and translation is enabled
            enqueueTranslationIfNeeded(chapter)
        }

        return committed
    }

    private fun buildViewerChapters(
        chapter: ReaderChapter,
        pagedChapterPages: Map<Long, Long>,
    ): ViewerChapters {
        val chapterPos = chapterList.indexOfFirst { it.chapter.id == chapter.chapter.id }
        return ViewerChapters(
            chapter,
            pagedAdjacentChapter(
                chapter,
                chapterList.getOrNull(chapterPos - 1),
                pagedChapterPages,
                pageDelta = -1,
            ),
            pagedAdjacentChapter(
                chapter,
                chapterList.getOrNull(chapterPos + 1),
                pagedChapterPages,
                pageDelta = 1,
            ),
        )
    }

    private suspend fun commitViewerChapters(
        newChapters: ViewerChapters,
        navigationRequest: ReaderNavigationRequest?,
        flushHistoryBeforeCommit: Boolean,
    ): Boolean = navigationCommitMutex.withLock {
        if (navigationRequest != null && !navigationGuard.isCurrent(navigationRequest)) {
            return@withLock false
        }

        if (flushHistoryBeforeCommit) {
            getCurrentChapter()?.let { leavingChapter ->
                withContext(NonCancellable) { updateHistory(leavingChapter) }
            }
            if (navigationRequest != null && !navigationGuard.isCurrent(navigationRequest)) {
                return@withLock false
            }
        }

        var published = false
        withUIContext {
            if (navigationRequest != null && !navigationGuard.isCurrent(navigationRequest)) {
                return@withUIContext
            }
            val cancelledDownload = cancelQueuedDownloads(newChapters.currChapter)
            mutableState.update {
                // Add new references first to avoid unnecessary recycling
                newChapters.ref()
                it.viewerChapters?.unref()

                chapterToDownload = cancelledDownload
                it.copy(
                    viewerChapters = newChapters,
                    bookmarked = newChapters.currChapter.chapter.bookmark,
                )
            }
            if (flushHistoryBeforeCommit) {
                restartReadTimer()
            }
            published = true
        }
        if (published && newChapters.currChapter.state !is ReaderChapter.State.Error) {
            prefetchNextChapter()
        }
        published
    }

    private suspend fun loadAdjacentPagedPages(current: ReaderChapter): Map<Long, Long> =
        pagedChapterLoadMutex.withLock {
            if (isPreview) return@withLock emptyMap()
            val currentManga = manga ?: return@withLock emptyMap()
            var structure = novelStructureRepository.get(currentManga.id)
                ?.takeIf { it.layout == NovelLayout.PAGED }
                ?: return@withLock emptyMap()
            val currentChapterId = current.chapter.id ?: return@withLock emptyMap()
            var chapterPages = structure.chapterPagesById()
            val currentPage = chapterPages[currentChapterId] ?: return@withLock chapterPages
            val currentIndex = chapterList.indexOfFirst { it.chapter.id == currentChapterId }
            if (currentIndex < 0) return@withLock chapterPages

            val pagesToLoad = adjacentPagedPagesToLoad(
                currentPage = currentPage,
                totalPages = structure.totalPages,
                previousCandidatePage = chapterList.getOrNull(currentIndex - 1)?.chapter?.id?.let(chapterPages::get),
                nextCandidatePage = chapterList.getOrNull(currentIndex + 1)?.chapter?.id?.let(chapterPages::get),
                loadedPages = structure.sections
                    .filter { it.chapterIds.isNotEmpty() }
                    .mapNotNullTo(mutableSetOf()) { it.pageNumber },
            )
            if (pagesToLoad.isEmpty()) return@withLock chapterPages

            val source = getSource() ?: return@withLock chapterPages
            if (source is JsSource && pluginWorkflow.source == null) return@withLock chapterPages
            val pagedSource = source as? PagedNovelSource ?: return@withLock chapterPages
            var changed = false
            pagesToLoad.forEach { page ->
                try {
                    val chapters = pagedSource.getPage(currentManga.url, page.toString(), forceRefresh = false)
                    syncChaptersWithSource.awaitPage(chapters, currentManga, source, page.toString())
                    changed = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Failed to load adjacent novel page $page" }
                }
            }
            if (changed) {
                refreshChapterList(currentChapterId)
                structure = novelStructureRepository.get(currentManga.id)
                    ?.takeIf { it.layout == NovelLayout.PAGED }
                    ?: structure
                chapterPages = structure.chapterPagesById()
            }
            chapterPages
        }

    private fun NovelStructureSnapshot.chapterPagesById(): Map<Long, Long> =
        buildMap {
            sections.forEach { section ->
                val page = section.pageNumber ?: return@forEach
                section.chapterIds.forEach { chapterId -> put(chapterId, page) }
            }
        }

    private fun pagedAdjacentChapter(
        current: ReaderChapter,
        candidate: ReaderChapter?,
        chapterPages: Map<Long, Long>,
        pageDelta: Long,
    ): ReaderChapter? {
        candidate ?: return null
        if (chapterPages.isEmpty()) return candidate
        val currentPage = chapterPages[current.chapter.id] ?: return candidate
        val candidatePage = chapterPages[candidate.chapter.id] ?: return null
        return candidate.takeIf { isPagedAdjacentPage(currentPage, candidatePage, pageDelta) }
    }

    /**
     * Called when the user changed to the given [chapter] when changing pages from the viewer.
     * It's used only to set this chapter as active.
     */
    private fun loadNewChapter(chapter: ReaderChapter) {
        val loader = loader ?: return
        val staleReload = if (chapter !== state.value.viewerChapters?.currChapter) cancelPendingReload() else null
        val navigationRequest = navigationGuard.begin(ReaderNavigationSource.AUTOMATIC) ?: return

        viewModelScope.launchIO {
            // Its cleanup must not land on top of this load.
            staleReload?.join()
            logcat { "Loading ${chapter.chapter.url}" }

            try {
                loadChapter(
                    loader = loader,
                    chapter = chapter,
                    navigationRequest = navigationRequest,
                    flushHistoryBeforeCommit = true,
                )
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                logcat(LogPriority.ERROR, e)
            } finally {
                navigationGuard.finish(navigationRequest)
            }
        }
    }

    /**
     * Called when the user is going to load the prev/next chapter through the toolbar buttons.
     */
    private suspend fun loadAdjacent(
        chapter: ReaderChapter,
        navigationRequest: ReaderNavigationRequest,
        flushHistoryBeforeCommit: Boolean = false,
    ): Boolean {
        val loader = loader ?: return false
        val staleReload = cancelPendingReload()

        logcat { "Loading adjacent ${chapter.chapter.url}" }

        return try {
            staleReload?.join()
            // Its pages may already be loading ahead; a second load would only queue behind it.
            chapter.chapter.id?.let { chapterLoadsAhead.awaitIfLoading(it) }
            withIOContext {
                loadChapter(
                    loader = loader,
                    chapter = chapter,
                    navigationRequest = navigationRequest,
                    flushHistoryBeforeCommit = flushHistoryBeforeCommit,
                )
            }
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            logcat(LogPriority.ERROR, e)
            false
        }
    }

    /**
     * Prepares the next chapter for novel infinite-scroll without changing the active chapter.
     * This loads the chapter's page list (via [ChapterLoader]) but does not update [State.viewerChapters].
     */
    suspend fun prepareNextChapterForInfiniteScroll(): ReaderChapter? {
        val currentChapter = state.value.viewerChapters?.currChapter ?: return null
        return prepareNextChapterForInfiniteScroll(currentChapter)
    }

    /**
     * Prepares the next chapter after [anchor] for novel infinite-scroll without changing the active chapter.
     * This allows multi-chapter append without requiring the active chapter to change.
     */
    suspend fun prepareNextChapterForInfiniteScroll(anchor: ReaderChapter): ReaderChapter? {
        val chapterPages = loadAdjacentPagedPages(anchor)
        val anchorPos = chapterList.indexOfFirst { it.chapter.id == anchor.chapter.id }
        if (anchorPos < 0) return null
        val nextChapter = pagedAdjacentChapter(
            anchor,
            chapterList.getOrNull(anchorPos + 1),
            chapterPages,
            pageDelta = 1,
        ) ?: return null
        preloadChapterPages(nextChapter)
        return nextChapter
    }

    suspend fun hasNextPagedPage(anchor: ReaderChapter): Boolean {
        if (isPreview) return false
        val currentManga = manga ?: return false
        val structure = novelStructureRepository.get(currentManga.id)
            ?.takeIf { it.layout == NovelLayout.PAGED }
            ?: return false
        val currentPage = structure.chapterPagesById()[anchor.chapter.id] ?: return false
        return currentPage < structure.totalPages
    }

    /**
     * Fill [chapter]'s page list without publishing it. This emits no
     * [Event.ReloadViewerChapters], so it can run for a chapter the reader is not showing.
     */
    private suspend fun preloadChapterPages(chapter: ReaderChapter) {
        val loader = loader ?: return
        if (chapter.state is ReaderChapter.State.Loaded || chapter.state == ReaderChapter.State.Loading) {
            logcat(LogPriority.DEBUG) {
                "ReaderViewModel: prepare skipped for chapter ${chapter.chapter.id}/${chapter.chapter.name}, already state=${chapter.state}"
            }
            return
        }
        logcat(LogPriority.DEBUG) {
            "ReaderViewModel: prepare starting for chapter ${chapter.chapter.id}/${chapter.chapter.name}, state=${chapter.state}"
        }
        try {
            withIOContext {
                val id = chapter.chapter.id
                if (id == null) {
                    loader.loadChapter(chapter)
                } else {
                    chapterLoadsAhead.run(id) { loader.loadChapter(chapter) }
                }
            }
            logcat(LogPriority.INFO) {
                "ReaderViewModel: prepare finished for chapter ${chapter.chapter.id}/${chapter.chapter.name}, state=${chapter.state}, pages=${chapter.pages?.size ?: 0}"
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) {
                "ReaderViewModel: prepare failed for chapter ${chapter.chapter.id}/${chapter.chapter.name}"
            }
        }
    }

    private fun shouldSetActiveWithoutReload(chapter: ReaderChapter): Boolean {
        if (!isInfiniteScrollActive()) return false

        val pages = chapter.pages ?: return false
        return pages.isNotEmpty() && chapter.state !is ReaderChapter.State.Error
    }

    /**
     * Updates the active chapter pointers without calling [ChapterLoader.loadChapter].
     * Used when switching between already-appended chapters during novel infinite-scroll.
     */
    private fun setActiveChapterWithoutReload(chapter: ReaderChapter) {
        if (chapter !== state.value.viewerChapters?.currChapter) {
            cancelPendingReload()
        }
        val navigationRequest = navigationGuard.begin(ReaderNavigationSource.AUTOMATIC) ?: return
        viewModelScope.launchIO {
            try {
                val chapterPages = loadAdjacentPagedPages(chapter)
                val chapterPos = chapterList.indexOfFirst { it.chapter.id == chapter.chapter.id }
                if (chapterPos < 0) return@launchIO

                val newChapters = buildViewerChapters(chapter, chapterPages)
                val committed = commitViewerChapters(
                    newChapters = newChapters,
                    navigationRequest = navigationRequest,
                    flushHistoryBeforeCommit = true,
                )
                if (committed) {
                    enqueueTranslationIfNeeded(chapter)
                }
            } finally {
                navigationGuard.finish(navigationRequest)
            }
        }
    }

    /**
     * Enqueue a chapter for translation if the manga is a novel source and translation is enabled.
     * Manually read chapters get [TranslationService.PRIORITY_MANUAL_READ].
     */
    private fun enqueueTranslationIfNeeded(chapter: ReaderChapter) {
        if (isPreview) return
        val currentManga = manga ?: return
        val policy = chapter.pages?.firstOrNull()?.chapterPolicy
        val chapterContentType = policy?.type ?: state.value.workContentType
        val isCheckpoint = chapter.isCheckpoint || policy?.isCheckpoint == true
        if (isCheckpoint || !ContentTypeCapabilities.allowsChapterTranslate(chapterContentType)) return
        if (
            sourceManager.get(currentManga.source)?.isNovelSource() == true &&
            translationPreferences.translationEnabled().get() &&
            translationPreferences.smartAutoTranslate().get()
        ) {
            val locator = TranslationLocator(
                sourceName = sourceManager.getOrStub(currentManga.source).toString(),
                novelTitle = currentManga.title,
                chapterName = chapter.chapter.name,
                chapterUrl = chapter.chapter.url,
            )
            viewModelScope.launchIO {
                // Already cached for this chapter+lang: the viewer serves it, no API call.
                if (translationService.hasTranslation(locator)) return@launchIO
                translationService.enqueue(
                    manga = currentManga,
                    chapter = chapter.chapter,
                    priority = TranslationService.PRIORITY_MANUAL_READ,
                )
            }
        }
    }

    private val reloadStateLock = Any()
    private var reloadJob: Job? = null
    private var activeReloadRequest: ReaderNavigationRequest? = null

    private fun cancelPendingReload(): Job? = synchronized(reloadStateLock) {
        val job = reloadJob
        activeReloadRequest?.let {
            navigationGuard.finish(it)
            activeReloadRequest = null
        }
        job?.cancel()
        job
    }

    /**
     * Reloads the current chapter. If fromSource is true, it will fetch from the source,
     * otherwise it will reload the local/downloaded version. Returns whether a reload was accepted.
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun reloadChapter(fromSource: Boolean = false): Boolean {
        val currChapter = state.value.viewerChapters?.currChapter ?: return false
        val loader = loader
        val sample = preview
        if (loader == null && sample == null) return false

        synchronized(reloadStateLock) {
            // A reload landing after a Next/Previous/Drawer switch would put back the chapter being left.
            if (navigationGuard.isManualInFlightExcluding(activeReloadRequest)) return false
            val navigationRequest = navigationGuard.begin(ReaderNavigationSource.USER) ?: return false
            val previousJob = reloadJob
            activeReloadRequest = navigationRequest

            // The viewer no-ops setChapters for an already-loaded chapter id, so the reload would fetch
            // fresh pages and then render nothing. Callers are on the main thread, same as the viewer.
            (state.value.viewer as? NovelWebViewViewer)?.invalidateLoadedChapters()

            // Started atomically so even a reload cancelled before it runs still cancels and waits for earlier ones.
            reloadJob = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
                try {
                    previousJob?.cancel()
                    withContext(NonCancellable) { previousJob?.join() }
                    ensureActive()
                    if (!navigationGuard.isCurrent(navigationRequest) ||
                        currChapter !== state.value.viewerChapters?.currChapter
                    ) {
                        return@launch
                    }
                    // Reset chapter state to force reload
                    currChapter.state = ReaderChapter.State.Wait

                    val committed = if (sample != null) {
                        sample.load()
                        navigationGuard.isCurrent(navigationRequest)
                    } else {
                        loadChapter(
                            loader = loader!!,
                            chapter = currChapter,
                            forceFromSource = fromSource,
                            navigationRequest = navigationRequest,
                        )
                    }

                    // Notify the viewer to refresh
                    if (committed) {
                        deliverReloadToViewer(navigationRequest)
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        val chapterState = currChapter.state
                        if (chapterState == ReaderChapter.State.Loading ||
                            (chapterState is ReaderChapter.State.Error && chapterState.error is CancellationException)
                        ) {
                            currChapter.state = ReaderChapter.State.Wait
                        }
                        throw e
                    }
                    logcat(LogPriority.ERROR, e) { "Failed to reload chapter" }
                    // Mutating the same ReaderChapter does not change ViewerChapters equality.
                    deliverReloadToViewer(navigationRequest)
                } finally {
                    synchronized(reloadStateLock) {
                        if (activeReloadRequest === navigationRequest) activeReloadRequest = null
                    }
                    navigationGuard.finish(navigationRequest)
                }
            }
        }
        return true
    }

    private suspend fun deliverReloadToViewer(navigationRequest: ReaderNavigationRequest) {
        withUIContext {
            if (!navigationGuard.isCurrent(navigationRequest)) return@withUIContext
            try {
                state.value.viewerChapters?.let { state.value.viewer?.setChapters(it) }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "Failed to show reloaded chapter" }
            }
        }
    }

    /**
     * Prepare the chapter after this one while the current one is still being read: translate it
     * when translation runs ahead, otherwise load its pages when the reader loads ahead.
     *
     * A translation goes to the translation cache the reader already consults before translating,
     * and loaded pages stay on the chapter, so opening the next chapter simply finds them there.
     *
     * This is for the reader *without* infinite scroll, which had no read-ahead of any kind: every
     * chapter opened on a cold request. With infinite scroll the append path already does this, so
     * it stands down rather than duplicate it.
     */
    private fun prefetchNextChapter() {
        val currentState = state.value
        val next = currentState.viewerChapters?.nextChapter
        val nextId = next?.chapter?.id
        val mode = nextChapterAhead(
            isPreview = isPreview,
            hasNextChapter = next != null && nextId != null,
            // Infinite scroll already loads and translates the next chapter on the way to
            // appending it, without moving viewerChapters, so this would fetch it twice.
            isInfiniteScroll = isInfiniteScrollActive(),
            translateAhead = ContentTypeCapabilities.allowsChapterTranslate(currentState.workContentType) &&
                translationPreferences.translationEnabled().get() &&
                translationPreferences.autoTranslateNextChapter().get(),
            loadAhead = readerPreferences.novelLoadNextChapterAhead.get(),
            isNovelSource = manga?.let { sourceManager.get(it.source)?.isNovelSource() } == true,
        )
        if (next == null || nextId == null || currentState.isCurrentChapterCheckpoint) {
            nextChapterPrefetch.cancel()
            return
        }
        when (mode) {
            NextChapterAhead.NONE -> nextChapterPrefetch.cancel()
            NextChapterAhead.TRANSLATE -> nextChapterPrefetch.start(nextId) { translateChapterAhead(next, nextId) }
            NextChapterAhead.LOAD -> nextChapterPrefetch.start(nextId) { loadChapterAhead(next) }
        }
    }

    /**
     * Loads [chapter]'s pages while the one before it is read, so opening it does not wait for the
     * source. Without this the normal reader fetched each chapter only when it was opened, and a
     * source read through a WebView often had to start that WebView again by then.
     */
    internal suspend fun loadChapterAhead(chapter: ReaderChapter) {
        // Let the chapter on screen finish first; its directives are only known once it has.
        getCurrentChapter()?.pages?.firstOrNull()?.let { current ->
            withTimeoutOrNull(PREFETCH_TEXT_TIMEOUT_MS) {
                current.statusFlow.first { isPageSettled(it, !current.text.isNullOrBlank()) }
            }
        }
        if (currentChapterAsksNoPrefetch() ||
            state.value.isCurrentChapterCheckpoint ||
            getCurrentChapter()?.pages?.firstOrNull()?.chapterPolicy?.isCheckpoint == true
        ) {
            return
        }
        preloadChapterPages(chapter)
        val page = chapter.pages?.firstOrNull() ?: return
        val loader = page.chapter.pageLoader ?: return
        if (page.text.isNullOrBlank()) {
            NovelPageLoader.awaitPageText("ReaderViewModel", page, loader, PREFETCH_TEXT_TIMEOUT_MS, viewModelScope)
        }
    }

    private fun currentChapterAsksNoPrefetch(): Boolean =
        // The viewer retains policy after noCache clears the page payload.
        (state.value.viewer as? NovelWebViewViewer)?.currentDocumentNoPrefetch == true ||
            getCurrentChapter()?.pages?.firstOrNull()?.chapterPolicy?.noPrefetch == true

    private fun isInfiniteScrollActive(): Boolean =
        (state.value.viewer as? NovelWebViewViewer)?.isInfiniteScrollEnabled() == true

    internal suspend fun translateChapterAhead(chapter: ReaderChapter, chapterId: Long) {
        val currentState = state.value
        if (!ContentTypeCapabilities.allowsChapterTranslate(currentState.workContentType) ||
            currentState.isCurrentChapterCheckpoint ||
            chapter.isCheckpoint
        ) {
            return
        }
        if (currentChapterAsksNoPrefetch()) return
        preloadChapterPages(chapter)
        val page = chapter.pages?.firstOrNull() ?: return
        val loader = page.chapter.pageLoader ?: return
        if (page.text.isNullOrBlank()) {
            NovelPageLoader.awaitPageText("ReaderViewModel", page, loader, PREFETCH_TEXT_TIMEOUT_MS, viewModelScope)
        }
        if (!ReaderChapterPolicy.translationAheadAllowed(page.chapterPolicy)) return
        if (hasCachedTranslation(chapterId)) return
        val raw = page.text?.takeUnless { it.isBlank() } ?: return

        // Translate what the reader would have sent, not the raw file: the cache is keyed by chapter,
        // so a translation of un-preprocessed text would be served in place of one that had the
        // chapter title stripped and the user's regex replacements applied.
        val pagePolicy = page.chapterPolicy
        val config = ContentConfig.from(
            readerPreferences,
            RenderTarget.WEB_VIEW,
            chapter.chapter.url,
            chapter.chapter.name,
            replacementTarget = manga?.let { ReplacementTarget(it.source, it.url) },
            contentType = pagePolicy?.type ?: currentState.workContentType,
            isCheckpoint = pagePolicy?.isCheckpoint == true,
        )
        val prepared = contentPipeline.preTranslateCancellable(raw, config)
        if (prepared.ruleSkips.hasContainmentSkips) {
            // Optional preparation must not pay/cache a degraded result or fail the TTS handoff.
            // No retry loop: a later normal request may try again, subject to the same containment.
            logcat(LogPriority.WARN) { "Ahead translation deferred after replacement skips: ${prepared.ruleSkips}" }
            return
        }
        // Invalid rules retain the legacy fail-open behavior; only containment skips defer this work.
        translateContent(prepared.text, chapterId)
    }

    fun onViewerLoaded(viewer: Viewer?) {
        mutableState.update {
            it.copy(viewer = viewer)
        }
    }

    /**
     * Called every time a page changes on the reader. Used to mark the flag of chapters being
     * read, update tracking services, enqueue downloaded chapter deletion, and updating the active chapter if this
     * [page]'s chapter is different from the currently active.
     */
    fun onPageSelected(page: ReaderPage) {
        // InsertPage doesn't change page progress
        if (page is InsertPage) {
            return
        }

        val selectedChapter = page.chapter
        val pages = selectedChapter.pages ?: return

        // Save last page read and mark as read if needed
        viewModelScope.launchNonCancellable {
            updateChapterProgress(selectedChapter, page)
        }

        if (selectedChapter != getCurrentChapter()) {
            if (shouldSetActiveWithoutReload(selectedChapter)) {
                logcat { "Setting ${selectedChapter.chapter.url} as active (no reload)" }
                setActiveChapterWithoutReload(selectedChapter)
            } else {
                logcat { "Setting ${selectedChapter.chapter.url} as active" }
                loadNewChapter(selectedChapter)
            }
        }

        val inDownloadRange = page.number.toDouble() / pages.size > 0.25
        if (inDownloadRange) {
            downloadNextChapters()
        }

        eventChannel.trySend(Event.PageChanged)
    }

    /**
     * Updates the chapter shown in the novel top app bar based on scroll position.
     * This does NOT change the active chapter or reload the viewer.
     * Also triggers auto-download of ahead chapters on chapter change.
     */
    fun setNovelVisibleChapter(chapter: Chapter?) {
        mutableState.update { it.copy(novelVisibleChapter = chapter) }
        downloadNextChapters()

        // Stamp history on visibility so it lands even if the app is killed before onPause flushes
        // the read timer. Duration is added by the timer flush, so 0 here only sets last_read.
        // Dedup by chapter id so repeated same-chapter calls don't each fire a history write.
        val chapterId = chapter?.id
        if (
            !sensitiveContentPolicy.isBlocked(SensitiveContentPolicy.Action.READING_HISTORY, manga?.source) &&
            chapterId != null &&
            chapterId != lastStampedHistoryChapterId
        ) {
            lastStampedHistoryChapterId = chapterId
            viewModelScope.launchNonCancellable {
                stampHistory(chapterId, Clock.System.now(), 0)
            }
        }
    }

    private var lastStampedHistoryChapterId: Long? = null

    /**
     * Stamps reading history and mirrors the new recency into the library cache.
     *
     * `mangas.last_read` is maintained by a SQL trigger on `history`, so the database is already
     * correct once the upsert lands. The library, however, is served from [GetLibraryManga]'s
     * manually invalidated cache: without this patch a "Last read" sort keeps its pre-read order
     * until the user reloads the library by hand.
     *
     * Only for the history writes that actually move `last_read`. The novel duration-only flush
     * uses `awaitTimeReadOnly`, which deliberately leaves recency alone, and must not patch it.
     */
    private suspend fun stampHistory(chapterId: Long, readAt: Instant, sessionReadDuration: Long) {
        if (isPreview) return
        upsertHistory.await(HistoryUpdate(chapterId, readAt, sessionReadDuration))
        manga?.id?.let { getLibraryManga.applyChapterUpdates(mangaId = it, lastRead = readAt) }
    }

    /**
     * Saves reading progress for novel chapters using percentage (0-100).
     * Used by NovelWebViewViewer to save scroll position.
     */
    fun saveNovelProgress(
        page: ReaderPage,
        progressPercentage: Int,
        backwardJumpAllowancePercent: Int = 10,
        reachedEnd: Boolean = false,
    ) = saveNovelProgress(page.chapter, progressPercentage, backwardJumpAllowancePercent, reachedEnd)

    /** Saves progress when infinite scroll retained the chapter identity but recycled its page. */
    fun saveNovelProgress(
        selectedChapter: ReaderChapter,
        progressPercentage: Int,
        backwardJumpAllowancePercent: Int = 10,
        reachedEnd: Boolean = false,
    ) {
        if (selectedChapter.isCheckpoint) return
        if (isPreview) {
            selectedChapter.chapter = selectedChapter.chapter.copy(
                lastPageRead = progressPercentage.coerceIn(0, 100),
            )
            return
        }
        if (sensitiveContentPolicy.isBlocked(SensitiveContentPolicy.Action.READING_PROGRESS, manga?.source)) return

        viewModelScope.launchNonCancellable {
            // Serialize saves so concurrent calls don't race each other and save
            // old progress values over newer ones (e.g. multiple chapters in flight).
            novelProgressMutex.withLock {
                if (selectedChapter.isCheckpoint) return@withLock
                val clampedProgress = progressPercentage.coerceIn(0, 100)
                val currentProgress = selectedChapter.chapter.lastPageRead

                // Skip save if progress hasn't changed at all
                val guarded = isSearchJumpGuarded(selectedChapter.chapter.id)
                if (clampedProgress == currentProgress &&
                    !(guarded && reachedEnd && !selectedChapter.chapter.read)
                ) {
                    return@withLock
                }

                // Reject large backward jumps, including spurious 0% reports that fire during
                // relayout/recreation (e.g. orientation lock). A 0 used to be exempted here,
                // which let a transient 0 wipe real progress on reopen. Paged callers pass the
                // allowance for one deliberate page turn.
                val allowance = backwardJumpAllowancePercent.coerceIn(0, 100)
                if (clampedProgress < currentProgress - allowance) {
                    logcat(LogPriority.DEBUG) {
                        "NovelProgress: Skipping save - new progress $clampedProgress% is much less than current $currentProgress%"
                    }
                    return@withLock
                }

                selectedChapter.chapter = selectedChapter.chapter.copy(lastPageRead = clampedProgress)

                // Mark as read if at the configured threshold or more
                val markAsReadThreshold = readerPreferences.novelMarkAsReadThreshold.get()
                val wasRead = selectedChapter.chapter.read
                if (NovelProgress.shouldMarkRead(
                        clampedProgress,
                        markAsReadThreshold,
                        guarded,
                        reachedEnd,
                    ) && !wasRead
                ) {
                    selectedChapter.chapter = selectedChapter.chapter.copy(read = true)
                    if (guarded) {
                        withUIContext {
                            if (searchJumpChapterId == selectedChapter.chapter.id) {
                                searchJumpChapterId = null
                                // Keep a null tombstone: a restored launch extra must not re-arm the guard.
                                savedState["search_jump_guard_chapter"] = null
                            }
                        }
                    }
                    updateTrackChapterRead(selectedChapter)
                    deleteChapterIfNeeded(selectedChapter)
                    maybeTriggerSyncOnChapterRead()
                }

                if (currentProgress == 0) {
                    maybeTriggerSyncOnChapterOpen()
                }

                updateChapter.await(
                    ChapterUpdate(selectedChapter.chapter.id) {
                        read = selectedChapter.chapter.read
                        lastPageRead = selectedChapter.chapter.lastPageRead
                    },
                )

                // Notify library of badge changes (important for unread count accuracy)
                if (selectedChapter.chapter.read != wasRead) {
                    manga?.let { m ->
                        val chapters = getChaptersByMangaId.await(m.id)
                        val readCount = chapters.count { it.read }.toLong()
                        val totalCount = chapters.size.toLong()
                        getLibraryManga.applyChapterUpdates(
                            mangaId = m.id,
                            totalChapters = totalCount,
                            readCount = readCount,
                        )
                    }
                }

                logcat(LogPriority.DEBUG) {
                    "NovelProgress: Saved $clampedProgress% for ${selectedChapter.chapter.name}"
                }
            } // end mutex
        }
    }

    /**
     * Update the novel progress percentage in the state for UI display (e.g., slider).
     */
    fun updateNovelProgressPercent(progress: Int) {
        val clamped = progress.coerceIn(0, 100)
        mutableState.update { it.copy(novelProgressPercent = clamped) }
        novelScrollProgress = clamped
    }

    fun updateCurrentChapterDocumentState(contentType: String, isCheckpoint: Boolean) {
        mutableState.update { current ->
            val dismissDialog = when (current.dialog) {
                is Dialog.TranslationLanguageSelect ->
                    isCheckpoint || !ContentTypeCapabilities.allowsChapterTranslate(contentType)
                is Dialog.ChapterSummaryMenu ->
                    isCheckpoint || !ContentTypeCapabilities.allowsSummary(contentType)
                else -> false
            }
            current.copy(
                currentChapterContentType = contentType,
                isCurrentChapterCheckpoint = isCheckpoint,
                dialog = if (dismissDialog) null else current.dialog,
            )
        }
    }

    private fun downloadNextChapters() {
        if (downloadAheadAmount == 0) return
        val currentState = state.value
        if (
            !ContentTypeCapabilities.allowsAutoDownloadWhileReading(
                currentState.workContentType,
                currentState.currentChapterContentType,
            )
        ) {
            return
        }
        val manga = manga ?: return
        if (manga.isLocalNovel()) return

        // Only download ahead if current + next chapter is already downloaded too to avoid jank
        if (getCurrentChapter()?.pageLoader !is DownloadPageLoader) return
        val nextChapter = currentState.viewerChapters?.nextChapter?.chapter ?: return
        val allowTranslateAhead = ContentTypeCapabilities.allowsChapterTranslate(currentState.workContentType)

        viewModelScope.launchIO {
            val isNextChapterDownloaded = downloadManager.isChapterDownloaded(
                nextChapter.name,
                nextChapter.scanlator,
                nextChapter.url,
                manga.title,
                manga.source,
            )
            if (!isNextChapterDownloaded) return@launchIO

            val chaptersToDownload = getNextChapters.await(manga.id, nextChapter.id).run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(nextChapter)
                } else {
                    this
                }
            }.take(downloadAheadAmount)

            // The immediate-next chapter is as "wanted now" as the one being read, so it skips
            // rate limiting like any other interactive fetch. Chapters further into the
            // speculative read-ahead buffer aren't urgent yet, so they stay throttled normally.
            downloadManager.downloadChapters(
                manga,
                chaptersToDownload,
                bypassRateLimitChapterIds = setOfNotNull(chaptersToDownload.firstOrNull()?.id),
            )

            if (allowTranslateAhead) {
                chaptersToDownload.forEach { chapter ->
                    val chapterId = chapter.id
                    val isAlreadyDownloaded = downloadManager.isChapterDownloaded(
                        chapter.name,
                        chapter.scanlator,
                        chapter.url,
                        manga.title,
                        manga.source,
                    )
                    if (isAlreadyDownloaded) {
                        enqueueDownloadedChapterForTranslation(chapterId)
                    } else {
                        pendingTranslationAheadChapterIds.add(chapterId)
                    }
                }
            }
        }
    }

    /**
     * Removes [currentChapter] from download queue
     * if setting is enabled and [currentChapter] is queued for download
     */
    private suspend fun cancelQueuedDownloads(currentChapter: ReaderChapter): Download? {
        if (isPreview) return null
        return downloadManager.getQueuedDownloadOrNull(currentChapter.chapter.id)?.also {
            downloadManager.cancelQueuedDownloads(listOf(it))
        }
    }

    /**
     * Determines if deleting option is enabled and nth to last chapter actually exists.
     * If both conditions are satisfied enqueues chapter for delete
     * @param currentChapter current chapter, which is going to be marked as read.
     */
    private suspend fun deleteChapterIfNeeded(currentChapter: ReaderChapter) {
        val removeAfterReadSlots = novelDownloadPreferences.removeAfterReadSlots.get()
        if (removeAfterReadSlots == -1) return

        // Determine which chapter should be deleted and enqueue
        val currentChapterPosition = chapterList.indexOf(currentChapter)
        val chapterToDelete = chapterList.getOrNull(currentChapterPosition - removeAfterReadSlots)

        // If chapter is completely read, no need to download it
        chapterToDownload = null

        if (chapterToDelete == null || !chapterToDelete.chapter.read) return
        val domainChapter = chapterToDelete.chapter

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        val duplicateChapters = if (markDuplicateAsRead) {
            getUnfilteredChapterList()
                .filter {
                    it.id != domainChapter.id &&
                        it.isRecognizedNumber &&
                        it.chapterNumber == domainChapter.chapterNumber
                }
                // The list is loaded once, before these were marked read along with chapterToDelete
                .map { it.copy(read = true) }
        } else {
            emptyList()
        }
        enqueueDeleteReadChapters(listOf(domainChapter) + duplicateChapters)
    }

    /**
     * Saves the chapter progress (last read page and whether it's read)
     * if incognito mode isn't on.
     */
    private suspend fun updateChapterProgress(readerChapter: ReaderChapter, page: Page) {
        val pageIndex = page.index

        mutableState.update {
            it.copy(currentPage = pageIndex + 1)
        }
        readerChapter.requestedPage = pageIndex
        chapterPageIndex = pageIndex

        if (isPreview) return

        if (
            !sensitiveContentPolicy.isBlocked(SensitiveContentPolicy.Action.READING_PROGRESS, manga?.source) &&
            !readerChapter.isCheckpoint &&
            page.status !is Page.State.Error
        ) {
            // Novel progress is a scroll percentage kept in last_page_read, not the one text Page's
            // index (always zero). Persisting this selection used to erase the saved scroll position.
            val isNovelChapter = manga?.isNovel == true && (readerChapter.pages?.size ?: 0) <= 1
            if (isNovelChapter) {
                if (pageIndex == 0) maybeTriggerSyncOnChapterOpen()
                return
            }

            readerChapter.chapter = readerChapter.chapter.copy(lastPageRead = pageIndex)

            val isComplete = readerChapter.pages?.lastIndex == pageIndex &&
                !isSearchJumpGuarded(readerChapter.chapter.id)
            if (isComplete) {
                readerChapter.chapter = readerChapter.chapter.copy(read = true)
            }

            updateChapter.await(
                ChapterUpdate(readerChapter.chapter.id) {
                    read = readerChapter.chapter.read
                    lastPageRead = readerChapter.chapter.lastPageRead
                },
            )

            if (isComplete) {
                updateChapterProgressOnComplete(readerChapter)
                maybeTriggerSyncOnChapterRead()
            }

            if (pageIndex == 0) {
                maybeTriggerSyncOnChapterOpen()
            }
        }
    }

    private fun maybeTriggerSyncOnChapterRead() {
        val syncTriggerOpt = syncPreferences.getSyncTriggerOptions()
        if (syncPreferences.isSyncEnabled() && syncTriggerOpt.syncOnChapterRead) {
            SyncDataJob.startNow(context)
        }
    }

    private fun maybeTriggerSyncOnChapterOpen() {
        val syncTriggerOpt = syncPreferences.getSyncTriggerOptions()
        if (syncPreferences.isSyncEnabled() && syncTriggerOpt.syncOnChapterOpen) {
            SyncDataJob.startNow(context)
        }
    }

    private suspend fun updateChapterProgressOnComplete(readerChapter: ReaderChapter) {
        readerChapter.chapter = readerChapter.chapter.copy(read = true)
        updateTrackChapterRead(readerChapter)
        deleteChapterIfNeeded(readerChapter)

        // Notify library of badge changes so unread counts update immediately
        manga?.let { m ->
            val chapters = getChaptersByMangaId.await(m.id)
            val readCount = chapters.count { it.read }.toLong()
            val totalCount = chapters.size.toLong()
            getLibraryManga.applyChapterUpdates(
                mangaId = m.id,
                totalChapters = totalCount,
                readCount = readCount,
            )
        }

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        if (!markDuplicateAsRead) return

        val duplicateUnreadChapters = getUnfilteredChapterList()
            .mapNotNull { chapter ->
                if (
                    !chapter.read &&
                    chapter.isRecognizedNumber &&
                    chapter.chapterNumber == readerChapter.chapter.chapterNumber
                ) {
                    ChapterUpdate(chapter.id) { read = true }
                } else {
                    null
                }
            }
        updateChapter.awaitAll(duplicateUnreadChapters)
    }

    fun restartReadTimer() {
        chapterReadStartTime = Clock.System.now().toEpochMilliseconds()
    }

    /**
     * [restartReadTimer], but serialized against [historyMutex] so a resume-triggered restart can't
     * race an in-flight pause flush from [ReaderActivity.onPause] -- without this, a fast
     * pause/resume can let the restart overwrite [chapterReadStartTime] before the flush reads it.
     */
    suspend fun restartReadTimerSynced() = historyMutex.withLock {
        restartReadTimer()
    }

    suspend fun updateHistory() {
        getCurrentChapter()?.let { updateHistory(it) }
    }

    /**
     * Saves the chapter last read history if incognito mode isn't on.
     */
    private suspend fun updateHistory(readerChapter: ReaderChapter) = historyMutex.withLock {
        if (isPreview ||
            sensitiveContentPolicy.isBlocked(SensitiveContentPolicy.Action.READING_HISTORY, manga?.source)
        ) {
            chapterReadStartTime = null
            return@withLock
        }

        val chapterId = readerChapter.chapter.id
        val endTime = Clock.System.now()
        val startedAt = chapterReadStartTime
        val sessionReadDuration = startedAt?.let { endTime.toEpochMilliseconds() - it } ?: 0
        chapterReadStartTime = null

        // Novels stamp last_read on chapter entry via setNovelVisibleChapter, which owns recency.
        // Re-stamping it here (on a chapter switch or pause flush) can push the just-left chapter's
        // last_read past the one being read, so on a hard kill the wrong chapter tops history. Only
        // accumulate duration for novels; manga keeps the entry-less last_read = now behavior.
        if (manga?.isNovel == true) {
            upsertHistory.awaitTimeReadOnly(HistoryUpdate(chapterId, endTime, sessionReadDuration))
            if (readerPreferences.novelReadTracking.get() && startedAt != null && sessionReadDuration > 0 &&
                sessionReadDuration >= readerPreferences.novelReadTrackingMinDuration.get() * 1000L
            ) {
                readingSessionRepository.insert(
                    chapterId = chapterId,
                    startedAt = startedAt,
                    endedAt = endTime.toEpochMilliseconds(),
                    readDuration = sessionReadDuration,
                )
            }
        } else {
            stampHistory(chapterId, endTime, sessionReadDuration)
        }
    }

    /**
     * Called from the activity to load and set the next chapter as active.
     */
    suspend fun loadNextChapter(navigationRequest: ReaderNavigationRequest): Boolean {
        val nextChapter = state.value.viewerChapters?.nextChapter ?: return false
        return loadAdjacent(
            chapter = nextChapter,
            navigationRequest = navigationRequest,
            flushHistoryBeforeCommit = true,
        )
    }

    /**
     * Called from the activity to load and set the previous chapter as active.
     */
    suspend fun loadPreviousChapter(navigationRequest: ReaderNavigationRequest): Boolean {
        val prevChapter = state.value.viewerChapters?.prevChapter ?: return false
        return loadAdjacent(
            chapter = prevChapter,
            navigationRequest = navigationRequest,
            flushHistoryBeforeCommit = true,
        )
    }

    suspend fun loadChapterById(
        chapterId: Long,
        navigationRequest: ReaderNavigationRequest,
    ): Boolean {
        val chapter = chapterList.firstOrNull { it.chapter.id == chapterId } ?: return false
        chapter.ref()
        return try {
            loadAdjacent(
                chapter = chapter,
                navigationRequest = navigationRequest,
                flushHistoryBeforeCommit = true,
            )
        } finally {
            // A successful commit already owns the active ViewerChapters. On failure, cancellation,
            // or a stale navigation request this releases any partially-created loader/pages.
            chapter.unref()
        }
    }

    fun findChapterIdByUrl(url: String): Long? {
        chapterList.firstOrNull { it.chapter.url == url }?.chapter?.id?.let { return it }

        val bookUrl = url.substringBefore('#')
        val entryPath = url.substringAfter('#', "").substringBefore('#')
        if (entryPath.isBlank()) return null
        return chapterList.firstOrNull { chapter ->
            chapter.chapter.url.substringBefore('#') == bookUrl &&
                chapter.chapter.url.substringAfter('#', "").substringBefore('#') == entryPath
        }?.chapter?.id
    }

    /**
     * Returns the currently active chapter.
     */
    private fun getCurrentChapter(): ReaderChapter? {
        return state.value.currentChapter
    }

    fun getSource() = pluginWorkflow.source ?: capturedSource ?: manga?.source?.let { sourceManager.getOrStub(it) }

    /** Ordinary downloaded HTML needs no runtime. Explicit origins and early scripts still do. */
    internal suspend fun requirePluginSource(): JsSource = withIOContext {
        val current = checkNotNull(getSource()) { "Missing reader source" }
        val plugin = current as? JsSource ?: sourceManager.awaitSource(current.id) as? JsSource
        pluginWorkflow.bind(checkNotNull(plugin) { "Plugin source unavailable" })
    }

    fun getMangaUrl(): String? {
        val manga = manga ?: return null
        val source = getSource() ?: return null

        return try {
            when (source) {
                is JsSource -> source.getMangaUrlOrNull(manga.toSManga())
                else -> manga.url.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
    }

    // Source registration can finish after the downloaded chapter opens.
    internal fun observeChapterLinkSupport(sourceId: Long?) = sourceManager.sources
        .map { sources -> sources.any { it is JsSource && it.id == sourceId } }
        .distinctUntilChanged()

    // Unlike passive Assist/Discord lookups, a tap may start the existing plugin workflow.
    internal suspend fun resolveChapterLink(chapter: Chapter): String? = withIOContext {
        try {
            requirePluginSource().resolveUrl(chapter.url).takeIf { it.toHttpUrlOrNull() != null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
    }

    suspend fun getChapterUrl(chapter: Chapter? = getCurrentChapter()?.chapter): String? {
        val sChapter = chapter ?: return null
        val source = getSource() ?: return null

        return try {
            when (source) {
                // Assist/Discord updates must not start a plugin just to read a download.
                is JsSource -> pluginWorkflow.source?.resolveUrl(sChapter.url)
                else -> sChapter.url.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
    }

    /**
     * Bookmarks the currently active chapter.
     */
    fun toggleChapterBookmark() {
        val currentChapter = getCurrentChapter() ?: return
        val chapter = currentChapter.chapter
        val bookmarked = !chapter.bookmark
        currentChapter.chapter = chapter.copy(bookmark = bookmarked)

        viewModelScope.launchNonCancellable {
            if (isPreview) return@launchNonCancellable
            updateChapter.await(
                ChapterUpdate(chapter.id) {
                    bookmark = bookmarked
                },
            )
        }

        mutableState.update {
            it.copy(
                bookmarked = bookmarked,
            )
        }
    }

    /**
     * Toggles translation mode for the current chapter.
     * When toggled on, triggers reload to translate content.
     * When toggled off, triggers reload to show original content.
     */
    fun toggleTranslation() {
        val currentState = state.value
        if (
            !currentState.translationMasterEnabled ||
            currentState.isCurrentChapterCheckpoint ||
            !ContentTypeCapabilities.allowsChapterTranslate(currentState.currentChapterContentType)
        ) {
            return
        }
        val newState = !currentState.isTranslating
        translationRequests.invalidate()
        mutableState.update {
            it.copy(
                isTranslating = newState,
                translationStatus = if (newState) TranslationUiStatus.LOADING else TranslationUiStatus.ORIGINAL,
                translationProgress = 0f,
            )
        }

        // Send event to reload content with new translation state
        viewModelScope.launchIO {
            try {
                eventChannel.send(Event.ReloadWithTranslation)
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Error reloading chapter for translation" }
            }
        }
    }

    /**
     * Turns translation mode off without triggering a reload.
     */
    fun disableTranslation() {
        if (state.value.isTranslating) {
            translationRequests.invalidate()
            mutableState.update {
                it.copy(
                    isTranslating = false,
                    translationStatus = TranslationUiStatus.ORIGINAL,
                    translationProgress = 0f,
                )
            }
        }
    }

    /**
     * Force retranslate the current chapter.
     * Deletes existing translation and re-enqueues for translation.
     */
    fun retranslateCurrentChapter() {
        val currentState = state.value
        if (
            !currentState.translationMasterEnabled ||
            currentState.isCurrentChapterCheckpoint ||
            !ContentTypeCapabilities.allowsChapterTranslate(currentState.currentChapterContentType)
        ) {
            return
        }
        val chapterId = getCurrentChapter()?.chapter?.id ?: return
        forceRetranslateChapterId.set(chapterId)
        translationRequests.invalidate()
        mutableState.update {
            it.copy(
                isTranslating = true,
                translationStatus = TranslationUiStatus.LOADING,
                translationProgress = 0f,
            )
        }
        viewModelScope.launchIO {
            try {
                eventChannel.send(Event.ReloadWithTranslation)
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Error reloading chapter for retranslation" }
            }
        }
    }

    private fun enqueueDownloadedChapterForTranslation(chapterId: Long) {
        if (isPreview) return
        val currentState = state.value
        if (!ContentTypeCapabilities.allowsChapterTranslate(currentState.workContentType)) return
        val currentManga = manga ?: return
        val chapter = chapterList.firstOrNull { it.chapter.id == chapterId } ?: return
        val policy = chapter.pages?.firstOrNull()?.chapterPolicy
        val chapterContentType = policy?.type ?: currentState.workContentType
        if (
            chapter.isCheckpoint ||
            policy?.isCheckpoint == true ||
            !ContentTypeCapabilities.allowsChapterTranslate(chapterContentType)
        ) {
            return
        }

        if (
            sourceManager.get(currentManga.source)?.isNovelSource() == true &&
            translationPreferences.translationEnabled().get() &&
            translationPreferences.smartAutoTranslate().get()
        ) {
            translationService.enqueue(
                manga = currentManga,
                chapter = chapter.chapter,
                priority = TranslationService.PRIORITY_AHEAD,
            )
        }
    }

    /**
     * Get the current target translation language.
     */
    fun getTargetTranslationLanguage(): String {
        return translationService.getLastTargetLanguage()
    }

    /**
     * Set the target translation language.
     */
    fun setTargetTranslationLanguage(language: String) {
        translationService.setTargetLanguage(language)
    }

    /** Whether a cached translation exists for [chapterId] in the current target language. */
    suspend fun hasCachedTranslation(chapterId: Long, cacheAllowed: Boolean = true): Boolean {
        if (!cacheAllowed || !chapterTranslationCacheAllowed(chapterId)) return false
        val locator = buildTranslationLocator(chapterId) ?: return false
        return translationService.hasTranslation(locator)
    }

    /**
     * Build a portable [TranslationLocator] for [chapterId] (or the current chapter when null),
     * resolving the chapter from the loaded list plus the current manga and source.
     */
    private fun buildTranslationLocator(chapterId: Long?): TranslationLocator? {
        if (isPreview) return null
        val currentManga = manga ?: return null
        val chapter = chapterId?.let { id -> chapterList.firstOrNull { it.chapter.id == id }?.chapter }
            ?: getCurrentChapter()?.chapter
            ?: return null
        return TranslationLocator(
            sourceName = sourceManager.getOrStub(currentManga.source).toString(),
            novelTitle = currentManga.title,
            chapterName = chapter.name,
            chapterUrl = chapter.url,
        )
    }

    private fun chapterTranslationCacheAllowed(chapterId: Long?): Boolean {
        val chapter = chapterId?.let { id -> chapterList.firstOrNull { it.chapter.id == id } }
            ?: getCurrentChapter()
        return ReaderChapterPolicy.translationCacheAllowed(chapter?.pages?.firstOrNull()?.chapterPolicy)
    }

    /**
     * Translate text content using the translation service.
     */
    suspend fun translateContent(
        content: String,
        overrideChapterId: Long? = null,
        cacheAllowed: Boolean = true,
    ): String {
        val currentState = state.value
        val chapter = getCurrentChapter()
        val chapterId = overrideChapterId ?: chapter?.chapter?.id
        val targetChapter = overrideChapterId?.let { id -> chapterList.firstOrNull { it.chapter.id == id } } ?: chapter
        val targetPolicy = targetChapter?.pages?.firstOrNull()?.chapterPolicy
        val targetContentType = targetPolicy?.type ?: currentState.currentChapterContentType
        val targetIsCheckpoint = targetPolicy?.isCheckpoint
            ?: targetChapter?.isCheckpoint
            ?: currentState.isCurrentChapterCheckpoint
        if (targetIsCheckpoint || !ContentTypeCapabilities.allowsChapterTranslate(targetContentType)) {
            return content
        }
        val mangaId = manga?.id

        if (!isPreview && translationPreferences.smartAutoTranslate().get()) {
            val detected = translationService.detectLanguage(content, mangaId)
            val target = translationPreferences.targetLanguage().get()

            logcat(LogPriority.DEBUG) {
                "translateContent: smartAutoTranslate detected=$detected target=$target chapterId=$chapterId"
            }

            if (detected != null && detected.equals(target, ignoreCase = true)) {
                logcat(LogPriority.DEBUG) { "translateContent: skipping - source lang matches target ($detected)" }
                mutableState.update {
                    it.copy(
                        isTranslating = false,
                        translationStatus = TranslationUiStatus.ORIGINAL,
                        translationProgress = 0f,
                    )
                }
                return content
            }
        }
        val allowCache = cacheAllowed && chapterTranslationCacheAllowed(chapterId)
        val locator = buildTranslationLocator(chapterId).takeIf { allowCache }
        val isCurrentChapter = chapterId == getCurrentChapter()?.chapter?.id
        val requestGeneration = if (isCurrentChapter) {
            translationRequests.begin()
        } else {
            -1L
        }
        val force = chapterId != null && forceRetranslateChapterId.compareAndSet(chapterId, NO_NAVIGATION_REQUEST)
        if (isCurrentChapter) {
            val cached = !force && locator != null && translationService.hasTranslation(locator)
            mutableState.update {
                it.copy(
                    translationStatus = if (cached) TranslationUiStatus.TRANSLATED else TranslationUiStatus.LOADING,
                    translationProgress = if (cached) 1f else 0f,
                )
            }
        }
        return try {
            val translated = translationService.translateChapterContent(
                content = content,
                target = manga?.let {
                    eu.kanade.tachiyomi.ui.reader.setting.ReplacementTarget(it.source, it.url)
                },
                locator = locator,
                forceRetranslate = force,
                onProgress = { progress ->
                    if (
                        isCurrentChapter &&
                        translationRequests.canCommit(requestGeneration) &&
                        state.value.isTranslating
                    ) {
                        mutableState.update { it.copy(translationProgress = progress.coerceIn(0f, 1f)) }
                    }
                },
                cacheAllowed = allowCache,
            )
            if (
                isCurrentChapter &&
                translationRequests.canCommit(requestGeneration) &&
                state.value.isTranslating
            ) {
                mutableState.update {
                    it.copy(translationStatus = TranslationUiStatus.TRANSLATED, translationProgress = 1f)
                }
            }
            translated
        } catch (e: CancellationException) {
            if (isCurrentChapter && translationRequests.canCommit(requestGeneration)) {
                mutableState.update {
                    it.copy(translationStatus = TranslationUiStatus.CANCELLED, translationProgress = 0f)
                }
            }
            throw e
        } catch (e: Exception) {
            if (isCurrentChapter && translationRequests.canCommit(requestGeneration)) {
                mutableState.update {
                    it.copy(
                        isTranslating = false,
                        translationStatus = TranslationUiStatus.ERROR,
                        translationProgress = 0f,
                    )
                }
            }
            throw e
        }
    }

    /**
     * Returns the orientation type used by this manga or the default one.
     */
    fun getMangaOrientation(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultOrientationType.get()
        val orientation = ReaderOrientation.fromPreference(manga?.readerOrientation?.toInt())
        return when {
            resolveDefault && orientation == ReaderOrientation.DEFAULT -> default
            else -> manga?.readerOrientation?.toInt() ?: default
        }
    }

    private var orientationJob: Job? = null

    /**
     * Updates the orientation type for the open manga.
     */
    fun setMangaOrientationType(orientation: ReaderOrientation) {
        val manga = manga ?: return
        // Only the latest pick matters, and letting an older one finish last would restore its choice
        orientationJob?.cancel()
        orientationJob = viewModelScope.launchIO {
            if (isPreview) {
                mutableState.update {
                    it.copy(manga = manga.copy(viewerFlags = orientation.flagValue.toLong()))
                }
                eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                return@launchIO
            }
            setMangaViewerFlags.awaitSetOrientation(manga.id, orientation.flagValue.toLong())
            val updatedManga = getManga.await(manga.id)
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.lastPageRead

                mutableState.update {
                    it.copy(
                        manga = updatedManga,
                        viewerChapters = currChapters,
                    )
                }
                eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    fun showMenus(visible: Boolean) {
        mutableState.update { it.copy(menuVisible = visible) }
    }

    fun openOrientationModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.OrientationModeSelect) }
    }

    fun openSettingsDialog() {
        mutableState.update { it.copy(dialog = Dialog.Settings) }
    }

    fun openTranslationLanguageDialog() {
        val currentState = state.value
        if (
            currentState.isCurrentChapterCheckpoint ||
            !ContentTypeCapabilities.allowsChapterTranslate(currentState.currentChapterContentType)
        ) {
            return
        }
        mutableState.update { it.copy(dialog = Dialog.TranslationLanguageSelect) }
    }

    fun openSummaryMenu() {
        val currentState = state.value
        if (
            currentState.isCurrentChapterCheckpoint ||
            !ContentTypeCapabilities.allowsSummary(currentState.currentChapterContentType)
        ) {
            return
        }
        mutableState.update { it.copy(dialog = Dialog.ChapterSummaryMenu) }
    }

    fun closeDialog() {
        mutableState.update { it.copy(dialog = null) }
    }

    fun setBrightnessOverlayValue(value: Int) {
        mutableState.update { it.copy(brightnessOverlayValue = value) }
    }

    /**
     * Starts the service that updates the last chapter read in sync services. This operation
     * will run in a background thread and errors are ignored.
     */
    private fun updateTrackChapterRead(readerChapter: ReaderChapter) {
        if (sensitiveContentPolicy.isBlocked(SensitiveContentPolicy.Action.READING_PROGRESS, manga?.source)) return

        val manga = manga ?: return

        viewModelScope.launchNonCancellable {
            if (trackPreferences.autoUpdateTrack.get()) {
                trackChapter.await(context, manga.id, readerChapter.chapter.chapterNumber)
            }
        }
    }

    /**
     * Enqueues these [chapters] to be deleted when [deletePendingChapters] is called. The download
     * manager handles persisting them across process deaths.
     */
    private fun enqueueDeleteReadChapters(chapters: List<DomainChapter>) {
        val readChapters = chapters.filter { it.read }
        if (readChapters.isEmpty()) return
        val manga = manga ?: return

        viewModelScope.launchNonCancellable {
            downloadManager.enqueueChaptersToDelete(readChapters, manga)
        }
    }

    /**
     * Deletes all the pending chapters. This operation will run in a background thread and errors
     * are ignored.
     */
    private fun deletePendingChapters() {
        if (isPreview) return
        viewModelScope.launchNonCancellable {
            downloadManager.deletePendingChapters()
        }
    }

    @Immutable
    data class State(
        val manga: Manga? = null,
        val initError: Throwable? = null,
        val viewerChapters: ViewerChapters? = null,
        val bookmarked: Boolean = false,
        val currentPage: Int = -1,
        val workContentType: String = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
        val currentChapterContentType: String = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
        val isCurrentChapterCheckpoint: Boolean = false,
        /**
         * Chapter currently visible in the novel viewer (for app bar display only).
         */
        val novelVisibleChapter: Chapter? = null,
        /**
         * Current reading progress for novel viewer (0-100 percentage).
         */
        val novelProgressPercent: Int = 0,

        /**
         * Whether translation is enabled for the current chapter.
         */
        val isTranslating: Boolean = false,
        val translationMasterEnabled: Boolean = false,
        val translationStatus: TranslationUiStatus = TranslationUiStatus.ORIGINAL,
        val translationProgress: Float = 0f,

        /**
         * WebView viewer used to display novel content.
         */
        val viewer: Viewer? = null,
        val dialog: Dialog? = null,
        val menuVisible: Boolean = false,
        val hasUnsavedChanges: Boolean = false,
        @IntRange(from = -100, to = 100) val brightnessOverlayValue: Int = 0,
    ) {
        val currentChapter: ReaderChapter?
            get() = viewerChapters?.currChapter

        internal val visibleChapter: Chapter?
            get() = novelVisibleChapter ?: currentChapter?.chapter

        val totalPages: Int
            get() = currentChapter?.pages?.size ?: -1
    }

    val bottomBarItems: StateFlow<List<BottomBarItemState>> = readerPreferences
        .novelBottomBarItems
        .changes()
        .map { it.deserializeBottomBarItems() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = readerPreferences.novelBottomBarItems.get().deserializeBottomBarItems(),
        )

    fun setHasUnsavedChanges(hasUnsaved: Boolean) {
        mutableState.update { it.copy(hasUnsavedChanges = hasUnsaved) }
    }

    fun saveBottomBarItems(items: List<BottomBarItemState>) {
        readerPreferences.novelBottomBarItems.set(items.serialize())
    }

    internal fun saveEditedChapterContent(
        json: String,
        targets: Map<Long, ChapterEditTarget> = emptyMap(),
        sourceContext: JsSource.DocumentContext? = null,
        onComplete: (Boolean) -> Unit = {},
    ) {
        viewModelScope.launch {
            val saved = try {
                persistEditedChapterContent(json, targets, sourceContext)
                true
            } catch (e: Exception) {
                ensureActive()
                logcat(LogPriority.ERROR, e) { "Failed to save edited chapter" }
                false
            }
            onComplete(saved)
        }
    }

    internal fun decodeEditedChapterContents(json: String): Map<Long, String> {
        val array = kotlinx.serialization.json.Json.decodeFromString<kotlinx.serialization.json.JsonArray>(json)
        val contents = array.associate { item ->
            val jsonObj = item as kotlinx.serialization.json.JsonObject
            val id = (jsonObj["id"] as kotlinx.serialization.json.JsonPrimitive).content.toLong()
            id to NovelWebViewImageCache.fromWebUrls(
                (jsonObj["content"] as kotlinx.serialization.json.JsonPrimitive).content,
            )
        }
        check(contents.size == array.size)
        return contents
    }

    private suspend fun persistEditedChapterContent(
        json: String,
        targets: Map<Long, ChapterEditTarget>,
        sourceContext: JsSource.DocumentContext?,
    ) = withIOContext {
        val currentState = state.value
        check(
            ContentTypeCapabilities.allowsEditChapter(currentState.workContentType) &&
                !currentState.isCurrentChapterCheckpoint,
        ) {
            "Chapter cannot be edited"
        }
        val contents = decodeEditedChapterContents(json)
        preview?.let { sample ->
            sample.editedText = contents.getValue(checkNotNull(sample.chapter.chapter.id))
            return@withIOContext
        }
        val edits = preflightChapterEdits(targets, contents, currentState.workContentType)
        val m = checkNotNull(manga)
        val source = checkNotNull(getSource())
        val s = if (source is JsSource || (source is StubSource && !m.isLocalNovel())) {
            requirePluginSource()
        } else {
            source
        }
        val documentContext = sourceContext ?: (s as? JsSource)?.captureDocumentContext()
        check(
            documentContext == null ||
                (s is JsSource && s.id == documentContext.source.id && s.isCurrent(documentContext)),
        ) {
            "Plugin document context expired"
        }
        // The editor submits the whole document but renders only the first page of each chapter.
        val originals = edits.map { (chapter, _) ->
            downloadProvider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, m.title, s)?.also {
                it.requireEditableChapterLayout(context)
            }
        }
        edits.forEachIndexed { index, (chapter, html) ->
            saveSingleChapterEdits(m, chapter, s, html, documentContext, originals[index])
        }
    }

    /**
     * Replaces the local downloaded file for a given chapter with the specified edited [htmlContent].
     * Existing directory, CBZ, and ZIP downloads are accepted; edited novel chapters are saved as ZIP.
     */
    private suspend fun saveSingleChapterEdits(
        m: Manga,
        chapter: ChapterEditTarget,
        s: Source,
        htmlContent: String,
        documentContext: JsSource.DocumentContext?,
        existingDir: com.hippo.unifile.UniFile?,
    ) {
        val policy = chapter.policy
        val mangaDir = downloadProvider.getMangaDir(m.title, s).getOrThrow()
        val validName = downloadProvider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url).first()
        val stage = "edit-${java.util.UUID.randomUUID()}"
        val tmpDir = checkNotNull(mangaDir.createDirectory("${stage}_tmp"))
        try {
            if (existingDir != null) {
                if (existingDir.isFile) {
                    existingDir.archiveReader(context).use { archiveReader ->
                        archiveReader.useEntries { entries ->
                            entries.filter { it.isFile && it.name.isEditedChapterAsset() }.forEach { entry ->
                                checkNotNull(tmpDir.createFile(entry.name)).openOutputStream().use { os ->
                                    checkNotNull(archiveReader.getInputStream(entry.name)).use { it.copyTo(os) }
                                }
                            }
                        }
                    }
                } else {
                    check(existingDir.isDirectory)
                    checkNotNull(existingDir.listFiles()).filter {
                        it.isFile && checkNotNull(it.name).isEditedChapterAsset()
                    }.forEach { file ->
                        checkNotNull(tmpDir.createFile(file.name!!)).openOutputStream().use { os ->
                            file.openInputStream().use { it.copyTo(os) }
                        }
                    }
                }
            }

            // Process HTML to include images
            val requestPolicy = documentContext?.let {
                eu.kanade.tachiyomi.util.chapter.PluginChapterRequestPolicy(it, networkHelper)
            }
            val resolvedBase = documentContext?.let {
                eu.kanade.tachiyomi.util.chapter.resolvePluginChapterDocumentBase(it, chapter.url, m.url)
            } ?: eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewChapterMeta.resolveWebViewBaseUrl(
                chapter.url,
                m.url,
            ) ?: eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewChapterMeta.READER_DOCUMENT_BASE_URL
            val baseUrl = eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelReaderDocumentPolicy.prepare(
                resolvedBase,
                policy,
                { requestPolicy?.allowsOrigin(it) ?: false },
            ).baseUrl
            val requestScope = requestPolicy?.newRequestScope()
            val processedHtml = try {
                chapterImageEmbedder.processHtml(
                    htmlContent,
                    baseUrl,
                    tmpDir,
                    documentContext?.imageRequestInit,
                    requestScope,
                )
            } finally {
                requestScope?.close()
            }

            val targetFile = checkNotNull(tmpDir.createFile("001.html"))
            check(targetFile.name == "001.html")
            targetFile.openOutputStream().bufferedWriter().use { it.write(processedHtml) }
            ChapterPolicySidecar.write(
                tmpDir,
                listOf(ChapterPolicySidecar.Entry("001.html", policy)),
            )

            val files = checkNotNull(tmpDir.listFiles())
            check(files.any { it.name == "001.html" } && files.any { it.name == ChapterPolicySidecar.FILE_NAME })
            val zip = checkNotNull(mangaDir.createFile("$stage.zip.tmp"))
            val compressionLevel = novelDownloadPreferences.zipCompressionLevel().get()
            mihon.core.archive.ZipWriter(context, zip, compressionLevel).use { writer ->
                files.forEach(writer::write)
            }

            publishEditedChapter(mangaDir, existingDir, zip, "$validName.zip", "$stage.bak")
            if (existingDir == null) {
                downloadCache.addChapter(validName, mangaDir, m)
            }
        } finally {
            tmpDir.delete()
            mangaDir.findFile("$stage.zip.tmp")?.delete()
        }
    }

    // Quotes functionality
    private fun quoteSourceName(): String? = getSource()?.toString()

    fun getQuotes(): List<Quote> {
        preview?.let { return it.quotes.toList() }
        val manga = manga ?: return emptyList()
        val sourceName = quoteSourceName() ?: return emptyList()
        return quoteManager.getQuotes(sourceName, manga.title)
    }

    fun saveQuote(text: String, chapterName: String, paragraphIndex: Int? = null) {
        val manga = manga ?: return
        val sourceName = quoteSourceName() ?: return
        // A manually added quote arrives with no chapter label; anchor it to the open chapter so the
        // list doesn't render a blank line.
        val resolvedChapterName = chapterName.ifBlank { getCurrentChapter()?.chapter?.name.orEmpty() }
        val quote = Quote(
            chapterName = resolvedChapterName,
            content = text,
            timestamp = System.currentTimeMillis(),
            paragraphIndex = paragraphIndex,
        )
        preview?.let {
            it.quotes.add(quote)
            return
        }
        quoteManager.addQuote(sourceName, manga.title, quote)
    }

    fun deleteQuote(quote: Quote) {
        preview?.let {
            it.quotes.removeAll { saved -> saved.id == quote.id }
            return
        }
        val manga = manga ?: return
        val sourceName = quoteSourceName() ?: return
        quoteManager.removeQuote(sourceName, manga.title, quote.id)
    }

    fun updateQuote(quote: Quote) {
        preview?.let {
            val index = it.quotes.indexOfFirst { saved -> saved.id == quote.id }
            if (index >= 0) it.quotes[index] = quote
            return
        }
        val manga = manga ?: return
        val sourceName = quoteSourceName() ?: return
        quoteManager.updateQuote(sourceName, manga.title, quote)
    }

    fun reorderQuotes(quotes: List<Quote>) {
        preview?.let {
            it.quotes.clear()
            it.quotes.addAll(quotes)
            return
        }
        val manga = manga ?: return
        val sourceName = quoteSourceName() ?: return
        quoteManager.reorderQuotes(sourceName, manga.title, quotes)
    }

    sealed interface Dialog {
        data object Settings : Dialog
        data object OrientationModeSelect : Dialog
        data object TranslationLanguageSelect : Dialog
        data object ChapterSummaryMenu : Dialog
    }

    sealed interface Event {
        data object ReloadViewerChapters : Event
        data object PageChanged : Event
        data object ReloadWithTranslation : Event
        data class SetOrientation(val orientation: Int) : Event
    }

    private companion object {
        const val NO_NAVIGATION_REQUEST = -1L

        /** Same budget the viewer gives a chapter it is about to show; nobody is waiting on this one. */
        const val PREFETCH_TEXT_TIMEOUT_MS = 30_000L
    }
}

internal fun isPagedAdjacentPage(currentPage: Long, candidatePage: Long, pageDelta: Long): Boolean {
    return candidatePage == currentPage || candidatePage == currentPage + pageDelta
}

internal fun adjacentPagedPagesToLoad(
    currentPage: Long,
    totalPages: Long,
    previousCandidatePage: Long?,
    nextCandidatePage: Long?,
    loadedPages: Set<Long>,
): List<Long> = buildList {
    val previousPage = currentPage - 1
    if (
        previousPage >= 1 &&
        previousPage !in loadedPages &&
        previousCandidatePage != currentPage &&
        previousCandidatePage != previousPage
    ) {
        add(previousPage)
    }

    val nextPage = currentPage + 1
    if (
        nextPage <= totalPages &&
        nextPage !in loadedPages &&
        nextCandidatePage != currentPage &&
        nextCandidatePage != nextPage
    ) {
        add(nextPage)
    }
}
