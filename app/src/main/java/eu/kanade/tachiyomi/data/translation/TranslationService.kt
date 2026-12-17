package eu.kanade.tachiyomi.data.translation

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.ChapterContentReader
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.engine.LibreTranslateEngine
import eu.kanade.tachiyomi.source.awaitSource
import eu.kanade.tachiyomi.source.isNovelSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.model.NovelTarget
import tachiyomi.domain.translation.model.TranslatedChapter
import tachiyomi.domain.translation.model.TranslationContext
import tachiyomi.domain.translation.model.TranslationEngineId
import tachiyomi.domain.translation.model.TranslationLocator
import tachiyomi.domain.translation.model.TranslationProgress
import tachiyomi.domain.translation.model.TranslationPurpose
import tachiyomi.domain.translation.model.TranslationRequest
import tachiyomi.domain.translation.model.TranslationResult
import tachiyomi.domain.translation.model.TranslationStatus
import tachiyomi.domain.translation.model.TranslationTask
import tachiyomi.domain.translation.model.contextualAnchoringParagraphs
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.isLocalNovel
import tachiyomi.source.model.SourceMetadata
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.exp

/**
 * Smooth progress estimate for a chunk whose request is still in flight.
 * The estimate intentionally stops below 1.0; completion reports the exact value.
 */
internal fun estimateChunkProgress(elapsedMs: Double): Float =
    (0.99 * (1 - exp(-elapsedMs / 60_000.0))).toFloat()

/**
 * Service for managing translation queue and executing translations.
 *
 * Thread-safe: uses [ConcurrentHashMap] keyed by chapterId to avoid
 * the check-then-act race that existed with the old ConcurrentLinkedQueue.
 *
 * HTML utilities are delegated to [TranslationHtmlUtils].
 * Chapter content reading is delegated to [ChapterContentReader].
 */
@SingleIn(AppScope::class)
class TranslationService private constructor(
    private val context: Context,
    private val sourceManager: SourceManager,
    private val translationPreferences: TranslationPreferences,
    private val translationEngineManager: TranslationEngineManager,
    private val downloadProvider: DownloadProvider,
    private val downloadCache: DownloadCache,
    private val translatedChapterRepository: TranslatedChapterRepository,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val updateChapter: tachiyomi.domain.chapter.interactor.UpdateChapter,
    private val downloadManagerLazy: Lazy<DownloadManager>?,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) {
    @Inject
    constructor(
        context: Context,
        sourceManager: SourceManager,
        translationPreferences: TranslationPreferences,
        translationEngineManager: TranslationEngineManager,
        downloadProvider: DownloadProvider,
        downloadCache: DownloadCache,
        translatedChapterRepository: TranslatedChapterRepository,
        getManga: GetManga,
        getChapter: GetChapter,
        updateChapter: tachiyomi.domain.chapter.interactor.UpdateChapter,
        downloadManagerLazy: Lazy<DownloadManager>,
    ) : this(
        context = context,
        sourceManager = sourceManager,
        translationPreferences = translationPreferences,
        translationEngineManager = translationEngineManager,
        downloadProvider = downloadProvider,
        downloadCache = downloadCache,
        translatedChapterRepository = translatedChapterRepository,
        getManga = getManga,
        getChapter = getChapter,
        updateChapter = updateChapter,
        downloadManagerLazy = downloadManagerLazy,
        marker = Unit,
    )

    constructor(
        context: Context,
        sourceManager: SourceManager,
        translationPreferences: TranslationPreferences,
        translationEngineManager: TranslationEngineManager,
        downloadProvider: DownloadProvider,
        downloadCache: DownloadCache,
        translatedChapterRepository: TranslatedChapterRepository,
        getManga: GetManga,
        getChapter: GetChapter,
        updateChapter: tachiyomi.domain.chapter.interactor.UpdateChapter,
    ) : this(
        context = context,
        sourceManager = sourceManager,
        translationPreferences = translationPreferences,
        translationEngineManager = translationEngineManager,
        downloadProvider = downloadProvider,
        downloadCache = downloadCache,
        translatedChapterRepository = translatedChapterRepository,
        getManga = getManga,
        getChapter = getChapter,
        updateChapter = updateChapter,
        downloadManagerLazy = null,
        marker = Unit,
    )

    // Lazy-loaded to avoid circular dependency during initialization
    private val downloadManager: DownloadManager get() = checkNotNull(downloadManagerLazy).value
    private val chapterContentReader: ChapterContentReader by lazy { ChapterContentReader(context, downloadProvider) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Thread-safe queue keyed by chapterId — atomic putIfAbsent replaces check-then-act (fix 4.1)
    private val queueMap = ConcurrentHashMap<Long, TranslationTask>()

    // Stored in TranslationTask.id: FIFO tie-break for equal priorities
    private val enqueueSequence = AtomicLong(0)

    private val store = TranslationStore(context)
    private val saveMutex = Mutex()

    private val saveRequested = AtomicBoolean(false)

    // In-flight task (already polled off queueMap); persisted so process death mid-translation doesn't lose it
    @Volatile
    private var currentTask: TranslationTask? = null

    /**
     * The chapter ID currently being translated.
     * Exposed so the queue UI can highlight it (fix 6.2).
     */
    private val _currentTranslatingChapterId = MutableStateFlow<Long?>(null)
    val currentTranslatingChapterId = _currentTranslatingChapterId.asStateFlow()

    private val _queueState = MutableStateFlow<List<TranslationTask>>(emptyList())
    val queueState = combine(
        _queueState,
        translationPreferences.sourceLanguage().changes(),
        translationPreferences.targetLanguage().changes(),
    ) { queue, sourceLanguage, targetLanguage ->
        queue.map { it.copy(sourceLanguage = sourceLanguage, targetLanguage = targetLanguage) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _progressState = MutableStateFlow(
        TranslationProgress(
            totalChapters = 0,
            completedChapters = 0,
            currentChapterName = null,
            currentChapterProgress = 0f,
            isRunning = false,
            isPaused = false,
        ),
    )
    val progressState = _progressState.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused = _isPaused.asStateFlow()

    private val queueRunner = TranslationQueueRunner(
        scope = scope,
        hasWork = { queueMap.isNotEmpty() },
        onRunningChanged = { running ->
            _isPaused.value = false
            if (!running) _currentTranslatingChapterId.value = null
            _progressState.update {
                it.copy(
                    isRunning = running,
                    isPaused = false,
                    isCancelling = false,
                    currentChapterName = null,
                    currentChapterProgress = 0f,
                    currentChunkIndex = 0,
                    totalChunks = 0,
                )
            }
        },
        process = { processQueue() },
    )

    init {
        // Restore persisted queue; synchronous so an early enqueue can't clobber the file before restore
        if (translationPreferences.translationEnabled().get()) {
            val saved = store.load()
            if (saved.isNotEmpty()) {
                saved.forEach { task -> queueMap.putIfAbsent(task.chapterId, task) }
                enqueueSequence.set(saved.maxOf { it.id })
                publishQueueState()
                TranslationJob.start(context)
            }
        }
    }

    /**
     * Add a chapter to the translation queue.
     * @param forceRetranslate if true, skip the "already translated" check.
     */
    fun enqueue(
        manga: Manga,
        chapter: Chapter,
        priority: Int = 0,
        forceRetranslate: Boolean = false,
    ): Boolean {
        if (!translationPreferences.translationEnabled().get()) return false
        val workContentType = ContentTypeCapabilities.resolveWorkContentType(
            sourceManager.get(manga.source),
            manga.memo,
        )
        if (!ContentTypeCapabilities.allowsChapterTranslate(workContentType)) return false

        val task = TranslationTask(
            id = enqueueSequence.incrementAndGet(),
            chapterId = chapter.id,
            mangaId = manga.id,
            chapterName = chapter.name,
            mangaTitle = manga.title,
            sourceLanguage = translationPreferences.sourceLanguage().get(),
            targetLanguage = translationPreferences.targetLanguage().get(),
            priority = priority,
            status = TranslationStatus.QUEUED,
            retryCount = 0,
            forceRetranslate = forceRetranslate,
        )

        // Don't re-queue the chapter currently translating (auto-translate fires when
        // the download this service itself triggered completes)
        if (!forceRetranslate && chapter.id == currentTask?.chapterId) return false

        return queueRunner.enqueue {
            // Admit work and select its owner atomically with the previous owner's retirement.
            if (queueMap.putIfAbsent(chapter.id, task) != null) {
                false
            } else {
                publishQueueState()
                true
            }
        }
    }

    /**
     * Add multiple chapters to the translation queue.
     * @param forceRetranslate if true, retranslate even if already translated.
     */
    fun enqueueAll(
        manga: Manga,
        chapters: List<Chapter>,
        priority: Int = 0,
        forceRetranslate: Boolean = false,
    ): Int {
        if (!translationPreferences.translationEnabled().get()) return 0
        val workContentType = ContentTypeCapabilities.resolveWorkContentType(
            sourceManager.get(manga.source),
            manga.memo,
        )
        if (!ContentTypeCapabilities.allowsBatchTranslate(workContentType)) return 0

        // Oldest chapters first, same as Downloader.queueChapters
        return chapters.sortedByDescending { it.sourceOrder }.count { chapter ->
            enqueue(manga, chapter, priority, forceRetranslate)
        }
    }

    /** Whether [enqueue] would skip [chapterId] because it is already queued or being translated. */
    fun isQueued(chapterId: Long, forceRetranslate: Boolean = false): Boolean =
        queueMap.containsKey(chapterId) || (!forceRetranslate && chapterId == currentTask?.chapterId)

    /**
     * Remove a chapter from the queue.
     */
    fun dequeue(chapterId: Long) {
        queueMap.remove(chapterId)
        publishQueueState()
    }

    /**
     * Remove all queued chapters of a novel.
     */
    fun dequeueAllForManga(mangaId: Long) {
        val chapterIds = queueMap.values.filter { it.mangaId == mangaId }.map { it.chapterId }
        if (chapterIds.isEmpty()) return
        chapterIds.forEach { queueMap.remove(it) }
        publishQueueState()
    }

    /**
     * Move all queued chapters of a novel to the front of the queue
     * (within their priority band), preserving their relative order.
     */
    fun moveMangaToFront(mangaId: Long) {
        val tasks = queueMap.values.filter { it.mangaId == mangaId }.sortedBy { it.id }
        if (tasks.isEmpty()) return
        var nextId = queueMap.values.minOf { it.id } - tasks.size
        tasks.forEach { task -> queueMap[task.chapterId] = task.copy(id = nextId++) }
        publishQueueState()
    }

    /**
     * Clear all items from the queue.
     */
    fun clearQueue() {
        queueMap.clear()
        publishQueueState()
    }

    /**
     * Start processing the translation queue.
     */
    fun start() {
        queueRunner.start()
    }

    private suspend fun processQueue() = coroutineScope {
        while (isActive && queueMap.isNotEmpty()) {
            if (_isPaused.value) {
                delay(PAUSE_POLL_DELAY_MS)
                continue
            }

            // Pick highest-priority task (fix 4.3)
            val polled = pollHighestPriority() ?: break
            // Languages follow current prefs, matching engine selection which resolves at translate time
            val task = polled.copy(
                sourceLanguage = translationPreferences.sourceLanguage().get(),
                targetLanguage = translationPreferences.targetLanguage().get(),
            )

            currentTask = task
            _currentTranslatingChapterId.value = task.chapterId
            var completed = false

            try {
                // Resolve chapter name for progress display
                val chapterNameForProgress = try {
                    getChapter.await(task.chapterId)?.name ?: "Chapter ${task.chapterId}"
                } catch (_: Exception) {
                    "Chapter ${task.chapterId}"
                }

                _progressState.update { current ->
                    current.copy(
                        currentChapterName = chapterNameForProgress,
                        currentChapterProgress = 0f,
                    )
                }

                translateChapter(task)
                completed = true

                _progressState.update { current ->
                    current.copy(
                        completedChapters = current.completedChapters + 1,
                        currentChapterProgress = 1f,
                    )
                }

                // Rate limiting delay
                val delayMs = translationPreferences.rateLimitDelayMs().get()
                if (delayMs > 0) {
                    delay(delayMs.toLong())
                }
            } catch (e: CancellationException) {
                // stop() must retain the task identity for its saved checkpoint, but an explicit
                // chapter cancel drops only this task. A newer queued force supersedes it.
                when (
                    preserveTaskForQueueCancellation(
                        queueMap = queueMap,
                        task = task,
                        queueJobActive = currentCoroutineContext().isActive,
                        userRequestedCancel = _progressState.value.isCancelling,
                        completed = completed,
                    )
                ) {
                    QueueCancellationDisposition.PROPAGATE -> throw e
                    QueueCancellationDisposition.CONSUME_USER_CANCEL -> Unit
                }
                logcat(LogPriority.DEBUG) { "Translation cancelled by user for chapter ${task.chapterId}" }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Translation failed for chapter ${task.chapterId}" }
                // Preserve a newer forced task for this chapter. It owns a different checkpoint;
                // retrying this task must never overwrite it in the queue.
                val retryCount = task.retryCount + 1
                if (retryCount < MAX_TASK_RETRIES) {
                    queueMap.putIfAbsent(
                        task.chapterId,
                        task.copy(
                            status = TranslationStatus.FAILED,
                            errorMessage = e.message,
                            retryCount = retryCount,
                        ),
                    )
                } else {
                    logcat(LogPriority.ERROR) { "Max retries reached for chapter ${task.chapterId}, skipping" }
                }
            } finally {
                currentTask = null
                _currentTranslatingChapterId.value = null
                // The cancel request is scoped to one chapter and must not poison the next task.
                _progressState.update { it.copy(isCancelling = false) }
                publishQueueState()
            }
        }
    }

    /** Atomically remove and return the highest-priority task from the queue (FIFO within equal priority). */
    private fun pollHighestPriority(): TranslationTask? {
        if (queueMap.isEmpty()) return null
        val best = queueMap.entries.minWithOrNull(
            compareByDescending<Map.Entry<Long, TranslationTask>> { it.value.priority }
                .thenBy { it.value.id },
        ) ?: return null
        return queueMap.remove(best.key)
    }

    /**
     * Pause translation processing.
     */
    fun pause() {
        _isPaused.value = true
        _progressState.update { it.copy(isPaused = true) }
    }

    /**
     * Resume translation processing.
     */
    fun resume() {
        _isPaused.value = false
        _progressState.update { it.copy(isPaused = false) }
        if (!queueRunner.isRunning() && queueMap.isNotEmpty()) {
            start()
        }
    }

    /**
     * Stop translation processing.
     */
    fun stop() {
        queueRunner.stop()
    }

    /**
     * Request cancellation of the current translation.
     * The current chunk will finish, then partial progress will be saved.
     */
    fun cancel() {
        if (currentTask != null && queueRunner.isRunning()) {
            _progressState.update { it.copy(isCancelling = true) }
        }
    }

    /**
     * Check if translation service is running.
     */
    fun isRunning(): Boolean = queueRunner.isRunning()

    /**
     * Get the current queue size.
     */
    fun queueSize(): Int = queueMap.size

    /**
     * Translate a single chapter.
     * Supports partial translation: if some chunks fail, the partial result is saved
     * with a .tmp extension and can be resumed on the next attempt.
     */
    private suspend fun translateChapter(task: TranslationTask) = withContext(Dispatchers.IO) {
        // Get chapter and manga from database
        val chapter = getChapter.await(task.chapterId)
            ?: throw IllegalStateException("Chapter ${task.chapterId} not found")
        val manga = getManga.await(task.mangaId)
            ?: throw IllegalStateException("Manga ${task.mangaId} not found")
        val resolved = translationEngineManager.resolve(
            TranslationPurpose.CHAPTER,
            NovelTarget(manga.source, manga.url),
        )
        val engine = resolved.engine.takeIf { it.isConfigured(resolved.config) }
            ?: throw IllegalStateException("No translation engine available")
        val source = sourceManager.awaitSource(manga.source)
            ?: throw IllegalStateException("Source ${manga.source} not found")
        val workContentType = ContentTypeCapabilities.resolveWorkContentType(source, manga.memo)
        if (!ContentTypeCapabilities.allowsChapterTranslate(workContentType)) {
            logcat(LogPriority.DEBUG) { "Skipping translation for non-translatable work type: $workContentType" }
            return@withContext
        }

        val locator = TranslationLocator(
            sourceName = sourceManager.getOrStub(manga.source).toString(),
            novelTitle = manga.title,
            chapterName = chapter.name,
            chapterUrl = chapter.url,
        )

        logcat(LogPriority.DEBUG) { "Starting translation for chapter: ${chapter.name}" }

        // Check if already translated (skip unless forceRetranslate)
        if (!task.forceRetranslate) {
            val existingTranslation = translatedChapterRepository.getTranslatedChapter(
                locator,
                task.targetLanguage,
            )
            if (existingTranslation != null) {
                logcat(LogPriority.DEBUG) { "Chapter ${chapter.name} already translated, skipping" }
                return@withContext
            }
        }

        if (translationPreferences.smartAutoTranslate().get()) {
            val sourceLang = source.lang
            if (sourceLang.isNotBlank() && sourceLang != "all" && sourceLang != "other") {
                if (TranslationHtmlUtils.languageCodesMatch(sourceLang, task.targetLanguage)) {
                    logcat(LogPriority.DEBUG) { "Source language ($sourceLang) matches target language, skipping" }
                    return@withContext
                }
            }
        }

        // Try to get content from downloaded chapter first, fall back to fetching from source
        val allContent = getChapterContent(chapter, manga, source)

        if (allContent.isBlank()) {
            logcat(LogPriority.WARN) { "No text content found in chapter" }
            return@withContext
        }

        if (task.sourceLanguage == "auto" && translationPreferences.smartAutoTranslate().get()) {
            val detected = detectLanguage(allContent, task.mangaId)
            if (detected != null && TranslationHtmlUtils.languageCodesMatch(detected, task.targetLanguage)) {
                logcat(LogPriority.DEBUG) { "Detected language ($detected) matches target language, skipping" }
                return@withContext
            }
        }

        translateDocument(allContent, chapter.name, locator, task, resolved)
    }

    /** Background-only path. Inline reader translation deliberately has no partial-resume contract. */
    internal suspend fun translateDocument(
        content: String,
        title: String,
        locator: TranslationLocator,
        task: TranslationTask,
        resolved: TranslationEngineManager.Resolved,
    ) {
        val engine = resolved.engine
        val requestRetries = resolved.requestRetries
        val structuredOutput = resolved.structuredOutput
        val translationPlan = TranslationHtmlUtils.prepareTranslation(content)
        val paragraphs = translationPlan.texts

        if (paragraphs.isEmpty()) {
            logcat(LogPriority.WARN) { "No translatable text in chapter, skipping" }
            return
        }

        val chunks = chunkForTranslation(paragraphs, engine.id)
        val dispatch = chunkDispatchFor(engine.id)
        // Compare recipes across queue retries/restores without persisting keys, headers or Guidelines.
        // Title/chunks/request retries still all receive the same resolved AI snapshot.
        val recipeHash = translationFingerprint(
            listOf(
                "nekori-html-slots-v1",
                engine.id.key,
                task.sourceLanguage,
                task.targetLanguage,
                resolved.config?.provider?.let { Json.encodeToString(it) },
                resolved.config?.apiKey,
                resolved.config?.guidelines,
                dispatch.anchoringParagraphs.toString(),
                structuredOutput.toString(),
                requestRetries.toString(),
                translationPreferences.splitLargeChapters().get().toString(),
                translationPreferences.translationChunkMode().get(),
                translationPreferences.translationChunkSize().get().toString(),
                translationPreferences.translationChunkWordLimit().get().toString(),
            ) + when (engine.id) {
                TranslationEngineId.LIBRE -> listOf(
                    translationPreferences.libreTranslateUrl().get(),
                    translationPreferences.libreTranslateApiKey().get(),
                )
                TranslationEngineId.DEEPL -> listOf(translationPreferences.deepLApiKey().get())
                TranslationEngineId.GOOGLE_CLOUD -> listOf(translationPreferences.googleApiKey().get())
                else -> emptyList()
            } + listOf(translationPreferences.translationTimeoutMs().get().toString()),
        )

        // Update progress with chunk info
        _progressState.update { current ->
            current.copy(totalChunks = chunks.size, currentChunkIndex = 0)
        }

        val chunkOffsets = chunks.runningFold(0) { covered, chunk -> covered + chunk.size }
        val saved = translatedChapterRepository.getTmpTranslation(locator, task.targetLanguage)
            ?.let { TranslationCheckpoint.decode(it.translatedContent) }
        val resume = saved?.resumeChunkCount(task, title, paragraphs, chunks.map { it.size }, recipeHash)
        val checkpoint = saved.takeIf { resume != null }
        val resumeFromChunk = resume ?: 0
        val translatedChunks = MutableList<List<String>?>(chunks.size) { null }
        repeat(resumeFromChunk) { chunkIndex ->
            translatedChunks[chunkIndex] = checkpoint!!.paragraphs.subList(
                chunkOffsets[chunkIndex],
                chunkOffsets[chunkIndex + 1],
            )
        }
        if (resumeFromChunk > 0) {
            logcat(LogPriority.INFO) { "Resuming from chunk $resumeFromChunk/${chunks.size}" }
        }

        var translatedTitle = checkpoint?.title
        val completedChunks = AtomicInteger(resumeFromChunk)
        if (resumeFromChunk > 0) {
            _progressState.update { current ->
                current.copy(
                    currentChapterProgress =
                    PROGRESS_TRANSLATE_START + PROGRESS_TRANSLATE_RANGE * resumeFromChunk / chunks.size,
                    currentChunkIndex = resumeFromChunk,
                )
            }
        }

        try {
            if (translatedTitle == null) {
                try {
                    val titleResult = translationEngineManager.translate(
                        resolved,
                        TranslationRequest(listOf(title), task.sourceLanguage, task.targetLanguage),
                    )
                    if (titleResult is TranslationResult.Success) {
                        translatedTitle = titleResult.translatedTexts.firstOrNull()?.trim()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Failed to translate chapter title" }
                }
            }

            val failure = parallelCatchingFirstFailure(
                values = chunks.drop(resumeFromChunk),
                maxParallel = dispatch.maxParallel,
            ) { pendingIndex, chunk ->
                val chunkIndex = resumeFromChunk + pendingIndex
                if (_progressState.value.isCancelling) {
                    throw CancellationException("Translation cancelled by user")
                }
                logcat(LogPriority.DEBUG) {
                    "Sending chunk ${chunkIndex + 1}/${chunks.size} for translation " +
                        "(${chunk.sumOf(String::length)} chars)"
                }
                translatedChunks[chunkIndex] = translateChunk(
                    resolved = resolved,
                    texts = chunk,
                    sourceLanguage = task.sourceLanguage,
                    targetLanguage = task.targetLanguage,
                    context = dispatch.contextFrom(chunkIndex, chunks, translatedChunks),
                )
                val completed = completedChunks.incrementAndGet()
                _progressState.update { current ->
                    current.copy(
                        currentChapterProgress =
                        PROGRESS_TRANSLATE_START + PROGRESS_TRANSLATE_RANGE * completed / chunks.size,
                        currentChunkIndex = completed,
                    )
                }
            }
            // A user cancel takes precedence over a request failure from an in-flight chunk:
            // checkpoint the contiguous prefix and consume this task instead of queue-retrying it.
            if (_progressState.value.isCancelling) throw CancellationException("Translation cancelled by user")
            if (failure != null) {
                throw IllegalStateException(
                    "Translation incomplete: failed at chunk ${resumeFromChunk + failure.index + 1}/${chunks.size}",
                    failure.cause,
                )
            }
            val translatedBody = translationPlan.apply(contiguousTranslationPrefix(translatedChunks))
            val translatedHtml = if (translatedTitle.isNullOrBlank()) {
                translatedBody
            } else {
                "<h1>${TranslationHtmlUtils.escapeHtml(translatedTitle.trim())}</h1>$translatedBody"
            }
            translatedChapterRepository.upsertTranslation(
                locator,
                TranslatedChapter(
                    chapterId = task.chapterId,
                    mangaId = task.mangaId,
                    targetLanguage = task.targetLanguage,
                    engineId = engine.id.key,
                    translatedContent = translatedHtml,
                    dateTranslated = System.currentTimeMillis(),
                ),
            )
        } catch (e: Exception) {
            // The parallel helper has joined every child before returning/throwing. Only the
            // prefix before the first gap is durable, including a full prefix on final-save failure.
            savePartialTranslation(
                locator = locator,
                task = task,
                engineId = engine.id.key,
                sourceTitle = title,
                sourceParagraphs = paragraphs,
                recipeHash = recipeHash,
                translatedParagraphs = contiguousTranslationPrefix(translatedChunks),
                translatedTitle = translatedTitle,
            )
            throw e
        }

        _progressState.update { current ->
            current.copy(currentChapterProgress = 1f)
        }
    }

    /**
     * How a chapter's chunks are dispatched. Anchoring feeds each chunk the previous one's
     * translation, so it rules out parallelism rather than silently dropping the context.
     */
    private data class ChunkDispatch(val maxParallel: Int, val anchoringParagraphs: Int) {
        fun contextFrom(
            chunkIndex: Int,
            chunks: List<List<String>>,
            translated: List<List<String>?>,
        ): TranslationContext? {
            if (anchoringParagraphs == 0 || chunkIndex == 0) return null
            return TranslationContext(
                previousSourceParagraphs = chunks[chunkIndex - 1].takeLast(anchoringParagraphs),
                previousTranslatedParagraphs = translated[chunkIndex - 1].orEmpty().takeLast(anchoringParagraphs),
            )
        }
    }

    private fun chunkDispatchFor(engineId: TranslationEngineId): ChunkDispatch {
        val anchoringParagraphs = contextualAnchoringParagraphs(
            engineId = engineId,
            enabled = translationPreferences.contextualAnchoringEnabled().get(),
            paragraphs = translationPreferences.contextualAnchoringParagraphs().get(),
        )
        return if (anchoringParagraphs > 0) {
            ChunkDispatch(maxParallel = 1, anchoringParagraphs = anchoringParagraphs)
        } else {
            ChunkDispatch(
                maxParallel = translationPreferences.maxParallelTranslations().get()
                    .coerceIn(1, MAX_PARALLEL_TRANSLATIONS),
                anchoringParagraphs = 0,
            )
        }
    }

    /**
     * One chunk, one result. Retrying belongs to [AiRetryPolicy], which knows which provider errors
     * are worth another request; a second loop here only multiplied the requests a failure costs.
     */
    private suspend fun translateChunk(
        resolved: TranslationEngineManager.Resolved,
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
        context: TranslationContext? = null,
    ): List<String> {
        val result = translationEngineManager.translate(
            resolved,
            TranslationRequest(texts, sourceLanguage, targetLanguage, context = context),
        )
        // Which chunk this was belongs to the caller's error, which already names it.
        return when (result) {
            is TranslationResult.Error -> throw IllegalStateException(result.message)
            is TranslationResult.Success -> {
                check(result.translatedTexts.size == texts.size) {
                    "Expected ${texts.size} translations, received ${result.translatedTexts.size}"
                }
                check(result.translatedTexts.any { it.isNotBlank() }) { "Translation returned no usable text" }
                result.translatedTexts
            }
        }
    }

    /** Checkpoint only; no provider/network work is allowed in the NonCancellable section. */
    private suspend fun savePartialTranslation(
        locator: TranslationLocator,
        task: TranslationTask,
        engineId: String,
        sourceTitle: String,
        sourceParagraphs: List<String>,
        recipeHash: String,
        translatedParagraphs: List<String>,
        translatedTitle: String?,
    ) {
        if (translatedParagraphs.isEmpty() && translatedTitle == null) return

        val html = TranslationCheckpoint(
            runId = task.runId,
            sourceParagraphs = translatedParagraphs.size,
            sourceHash = translationFingerprint(listOf(sourceTitle) + sourceParagraphs.take(translatedParagraphs.size)),
            recipeHash = recipeHash,
            title = translatedTitle,
            paragraphs = translatedParagraphs,
        ).encode()

        val partial = TranslatedChapter(
            chapterId = task.chapterId,
            mangaId = task.mangaId,
            targetLanguage = task.targetLanguage,
            engineId = engineId,
            translatedContent = html,
            dateTranslated = System.currentTimeMillis(),
        )
        withContext(NonCancellable) {
            try {
                translatedChapterRepository.upsertTmpTranslation(locator, partial)
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to save partial translation" }
            }
        }
    }

    /**
     * Get chapter content from downloaded files or source.
     * Delegates filesystem reading to the shared [ChapterContentReader] (fix 1.2 DRY).
     */
    private suspend fun getChapterContent(
        chapter: Chapter,
        manga: Manga,
        source: eu.kanade.tachiyomi.source.Source,
    ): String {
        // Try downloaded content first via shared typed reader
        val downloadedContent = chapterContentReader.readDownloadedChapterContent(manga, chapter, source)
        if (downloadedContent != null) {
            check(ContentTypeCapabilities.allowsChapterTranslate(downloadedContent.type)) {
                "Chapter content type ${downloadedContent.type} does not allow translation"
            }
            check(TranslationCachePolicy.canPersist(downloadedContent)) {
                "Chapter does not allow persistent translation"
            }
            if (downloadedContent.html.isNotBlank()) {
                return downloadedContent.html
            }
        }

        // Check download cache for inconsistency logging
        val isDownloaded = downloadCache.isChapterDownloaded(
            chapter.name,
            chapter.scanlator,
            chapter.url,
            manga.title,
            manga.source,
            skipCache = false,
        )
        if (isDownloaded) {
            logcat(LogPriority.WARN) {
                "Download cache says chapter is downloaded but no content found: ${chapter.name}"
            }
        }

        // Download first (or wait for an in-flight download) so the user keeps an offline copy
        if (translationPreferences.autoDownloadBeforeTranslate().get() &&
            source.isNovelSource() &&
            !manga.isLocalNovel()
        ) {
            if (downloadManager.getQueuedDownloadOrNull(chapter.id) == null) {
                downloadManager.downloadChapters(manga, listOf(chapter))
            }
            _progressState.update { it.copy(currentChapterProgress = PROGRESS_FETCH_START) }
            awaitDownloadedContent(chapter, manga, source)?.let { return it }
            logcat(LogPriority.WARN) {
                "Auto-download before translate did not produce content for ${chapter.name}, fetching directly"
            }
        }

        // Fall back to fetching from source
        logcat(LogPriority.DEBUG) { "Fetching content from source for chapter: ${chapter.name}" }

        if (!source.isNovelSource()) {
            throw IllegalStateException("Source ${source.name} is not a novel source")
        }

        val page = Page(0, chapter.url, chapter.url).apply {
            workPath = manga.url
            contentHints = SourceMetadata.contentHints(manga.memo, chapter.memo)
        }

        _progressState.update { it.copy(currentChapterProgress = PROGRESS_FETCH_START) }

        val content = try {
            source.fetchChapterContent(page).also {
                it.requireDownloadable()
                check(ContentTypeCapabilities.allowsChapterTranslate(it.type)) {
                    "Chapter content type ${it.type} does not allow translation"
                }
                check(TranslationCachePolicy.canPersist(it)) { "Chapter does not allow persistent translation" }
            }.html
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to fetch novel page text for chapter: ${chapter.name}" }
            throw e
        }

        _progressState.update { it.copy(currentChapterProgress = PROGRESS_TRANSLATE_START) }

        return content
    }

    /**
     * Poll until the chapter's downloaded content becomes readable, the download leaves the
     * queue without producing content (failed/cancelled), or the timeout elapses.
     * The initial grace period covers queueChapters landing the download asynchronously.
     */
    private suspend fun awaitDownloadedContent(
        chapter: Chapter,
        manga: Manga,
        source: eu.kanade.tachiyomi.source.Source,
    ): String? = withTimeoutOrNull(AUTO_DOWNLOAD_WAIT_MS) {
        var elapsed = 0L
        while (true) {
            val content = chapterContentReader.readDownloadedChapterContent(manga, chapter, source)
            if (content != null) {
                check(ContentTypeCapabilities.allowsChapterTranslate(content.type)) {
                    "Chapter content type ${content.type} does not allow translation"
                }
                check(TranslationCachePolicy.canPersist(content)) {
                    "Chapter does not allow persistent translation"
                }
                if (content.html.isNotBlank()) return@withTimeoutOrNull content.html
            }
            if (elapsed >= AUTO_DOWNLOAD_GRACE_MS &&
                downloadManager.getQueuedDownloadOrNull(chapter.id) == null
            ) {
                return@withTimeoutOrNull null
            }
            delay(AUTO_DOWNLOAD_POLL_MS)
            elapsed += AUTO_DOWNLOAD_POLL_MS
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    /**
     * Stable ordered snapshot of the queue. Iterating CHM.values is weakly consistent and never
     * throws; copying into a growable list first avoids the toArray sizing race that
     * `sortedWith` (via toTypedArray) hits under concurrent put/remove (NoSuchElementException).
     */
    private fun sortedQueueSnapshot(): List<TranslationTask> {
        val tasks = ArrayList<TranslationTask>(queueMap.size + 1)
        for (task in queueMap.values) tasks.add(task)
        tasks.sortWith(compareByDescending<TranslationTask> { it.priority }.thenBy { it.id })
        return tasks
    }

    private fun publishQueueState() {
        val snapshot = sortedQueueSnapshot()
        _progressState.update { current ->
            current.copy(totalChapters = snapshot.size + current.completedChapters)
        }
        _queueState.value = snapshot
        persistQueue()
    }

    /** Persist the queue off the caller thread; concurrent calls collapse to one pending save. */
    private fun persistQueue() {
        if (!saveRequested.compareAndSet(false, true)) return
        scope.launch {
            saveMutex.withLock {
                // Clear before reading so a mutation that races the read schedules a fresh save
                saveRequested.set(false)
                val snapshot = sortedQueueSnapshot()
                val inFlight = currentTask
                // One pending task per chapter: an explicit newer queued force supersedes the
                // in-flight run on restore, just as it takes precedence over that run's retry.
                val toSave = if (inFlight != null && snapshot.none { it.chapterId == inFlight.chapterId }) {
                    listOf(inFlight) + snapshot
                } else {
                    snapshot
                }
                store.save(toSave)
            }
        }
    }

    /**
     * Translate chapter content in real-time (for reader).
     * Translates the same HTML fragments as LNReader and writes them back into the original DOM.
     * Reuses and saves translations only when the chapter's policy permits caching.
     */
    suspend fun translateChapterContent(
        content: String,
        locator: TranslationLocator? = null,
        sourceLanguage: String? = null,
        targetLanguage: String? = null,
        forceRetranslate: Boolean = false,
        onProgress: (Float) -> Unit = {},
        target: NovelTarget? = null,
        cacheAllowed: Boolean = true,
    ): String {
        if (!translationPreferences.translationEnabled().get()) {
            return content
        }

        val srcLang = sourceLanguage ?: translationPreferences.sourceLanguage().get()
        val tgtLang = targetLanguage ?: translationPreferences.targetLanguage().get()

        // Don't translate if source and target are the same
        if (TranslationHtmlUtils.languageCodesMatch(srcLang, tgtLang)) {
            return content
        }

        val cacheLocator = locator?.takeIf { cacheAllowed }
        if (cacheLocator != null && !forceRetranslate) {
            val existingTranslation = translatedChapterRepository.getTranslatedChapter(cacheLocator, tgtLang)
            if (TranslationCachePolicy.shouldServeCached(existingTranslation, forceRetranslate)) {
                logcat(LogPriority.DEBUG) {
                    "Using cached translation for ${cacheLocator.chapterName} (lang: $tgtLang)"
                }
                return existingTranslation!!.translatedContent
            }
        }

        val translationPlan = TranslationHtmlUtils.prepareTranslation(content)

        logcat(LogPriority.DEBUG) {
            "translateChapterContent: chapter=${locator?.chapterName} srcLang=$srcLang tgtLang=$tgtLang " +
                "segments=${translationPlan.texts.size}"
        }
        if (translationPlan.texts.isEmpty()) return content

        val resolved = translationEngineManager.resolve(TranslationPurpose.CHAPTER, target)
        val engine = resolved.engine.takeIf { it.isConfigured(resolved.config) }
            ?: throw IllegalStateException("No translation engine available")
        val chunks = chunkForTranslation(translationPlan.texts, engine.id)
        val translatedChunks = MutableList<List<String>?>(chunks.size) { null }
        val dispatch = chunkDispatchFor(engine.id)
        val chunkProgress = FloatArray(chunks.size)
        val progressLock = Any()
        var lastProgress = 0f
        fun reportChunkProgress(index: Int, progress: Float) {
            synchronized(progressLock) {
                chunkProgress[index] = maxOf(chunkProgress[index], progress)
                val combined = chunkProgress.sum() / chunks.size
                if (combined > lastProgress) {
                    lastProgress = combined
                    onProgress(combined)
                }
            }
        }

        onProgress(0f)
        val failure = parallelCatchingFirstFailure(
            values = chunks,
            maxParallel = dispatch.maxParallel,
        ) { index, texts ->
            coroutineScope {
                val startedAt = System.nanoTime()
                val progressJob = launch {
                    while (isActive) {
                        delay(100)
                        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000.0
                        reportChunkProgress(index, estimateChunkProgress(elapsedMs))
                    }
                }
                try {
                    translatedChunks[index] = translateChunk(
                        resolved = resolved,
                        texts = texts,
                        sourceLanguage = srcLang,
                        targetLanguage = tgtLang,
                        context = dispatch.contextFrom(index, chunks, translatedChunks),
                    )
                } finally {
                    progressJob.cancelAndJoin()
                }
                reportChunkProgress(index, 1f)
            }
        }
        if (failure != null) {
            throw IllegalStateException(
                "Translation failed at chunk ${failure.index + 1}/${chunks.size}",
                failure.cause,
            )
        }

        val translatedHtml = translationPlan.apply(contiguousTranslationPrefix(translatedChunks))
        return translatedHtml.also {
            if (cacheLocator != null) {
                val translatedChapter = TranslatedChapter(
                    chapterId = 0,
                    mangaId = 0,
                    targetLanguage = tgtLang,
                    engineId = engine.id.key,
                    translatedContent = translatedHtml,
                    dateTranslated = System.currentTimeMillis(),
                )
                try {
                    translatedChapterRepository.upsertTranslation(cacheLocator, translatedChapter)
                    logcat(LogPriority.DEBUG) { "Saved translation for ${cacheLocator.chapterName} (lang: $tgtLang)" }
                } catch (e: CancellationException) {
                    logcat(LogPriority.DEBUG) { "Translation save was cancelled for ${cacheLocator.chapterName}" }
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to save translation" }
                }
            }
        }
    }

    /**
     * Check if a translation exists for a chapter locator in the given (or default) language.
     */
    suspend fun hasTranslation(
        locator: TranslationLocator,
        targetLanguage: String? = null,
    ): Boolean {
        val tgtLang = targetLanguage ?: translationPreferences.targetLanguage().get()
        return translatedChapterRepository.hasTranslation(locator, tgtLang)
    }

    /**
     * Get last used target language (for quick translate).
     */
    fun getLastTargetLanguage(): String {
        return translationPreferences.targetLanguage().get()
    }

    private fun chunkForTranslation(
        texts: List<String>,
        engineId: TranslationEngineId,
    ): List<List<String>> = TranslationChunker.chunk(
        texts = texts,
        engineId = engineId,
        splitLargeChapters = translationPreferences.splitLargeChapters().get(),
        mode = TranslationChunkMode.fromKey(translationPreferences.translationChunkMode().get()),
        paragraphLimit = translationPreferences.translationChunkSize().get(),
        wordLimit = translationPreferences.translationChunkWordLimit().get(),
    )

    /**
     * Set target language (for language picker).
     */
    fun setTargetLanguage(language: String) {
        translationPreferences.targetLanguage().set(language)
    }

    /**
     * Detect language of text content. Uses LibreTranslate's detection endpoint if available,
     * otherwise falls back to using the manga source's language setting.
     */
    suspend fun detectLanguage(text: String, mangaId: Long? = null): String? {
        val engine = translationEngineManager.selectedEngine(TranslationPurpose.CHAPTER)

        if (engine is LibreTranslateEngine) {
            val sample = text.take(DETECT_SAMPLE_SIZE)
            return engine.detectLanguage(sample)
        }

        // For non-Libre engines, use the source's language as a heuristic
        if (mangaId != null) {
            val manga = getManga.await(mangaId)
            if (manga != null) {
                val source = sourceManager.get(manga.source)
                if (source != null) {
                    // Source lang is typically a 2-letter ISO code like "en", "ja", "ko"
                    val sourceLang = source.lang
                    if (sourceLang.isNotBlank() && sourceLang != "all" && sourceLang != "other") {
                        return sourceLang
                    }
                }
            }
        }

        // If source language preference is set (not "auto"), use that
        val configuredLang = translationPreferences.sourceLanguage().get()
        if (configuredLang.isNotBlank() && configuredLang != "auto") {
            return configuredLang
        }

        return null
    }

    companion object {
        /** Priority values for translation queue. */
        const val PRIORITY_LOW = 0
        const val PRIORITY_AHEAD = 25
        const val PRIORITY_NORMAL = 50
        const val PRIORITY_HIGH = 100
        const val PRIORITY_MANUAL_READ = 200

        /** Upper bound for [TranslationPreferences.maxParallelTranslations], and the slider's range. */
        const val MAX_PARALLEL_TRANSLATIONS = 10

        /** Max retries per task at the queue level before dropping. */
        private const val MAX_TASK_RETRIES = 2

        /** Delay between pause polling iterations. */
        private const val PAUSE_POLL_DELAY_MS = 500L

        /** Max wait for an auto-triggered download to produce readable content. */
        private const val AUTO_DOWNLOAD_WAIT_MS = 120_000L

        /** Poll interval while waiting for the auto-triggered download. */
        private const val AUTO_DOWNLOAD_POLL_MS = 1000L

        /** Grace before treating "not in download queue" as failed; queueChapters lands async. */
        private const val AUTO_DOWNLOAD_GRACE_MS = 5000L

        /** Progress fraction at which source fetch completes. */
        private const val PROGRESS_FETCH_START = 0.3f

        /** Progress fraction at which translation begins. */
        private const val PROGRESS_TRANSLATE_START = 0.5f

        /** Range of progress bar dedicated to translation chunks. */
        private const val PROGRESS_TRANSLATE_RANGE = 0.5f

        /** Number of characters to sample for language detection. */
        private const val DETECT_SAMPLE_SIZE = 500
    }
}

internal enum class QueueCancellationDisposition {
    PROPAGATE,
    CONSUME_USER_CANCEL,
}

/** Retain an interrupted task before propagation, without replacing a newer queued task for its chapter. */
internal fun preserveTaskForQueueCancellation(
    queueMap: ConcurrentHashMap<Long, TranslationTask>,
    task: TranslationTask,
    queueJobActive: Boolean,
    userRequestedCancel: Boolean,
    completed: Boolean,
): QueueCancellationDisposition = when {
    !queueJobActive -> {
        if (!completed) queueMap.putIfAbsent(task.chapterId, task)
        QueueCancellationDisposition.PROPAGATE
    }
    !userRequestedCancel -> {
        queueMap.putIfAbsent(task.chapterId, task)
        QueueCancellationDisposition.PROPAGATE
    }
    else -> QueueCancellationDisposition.CONSUME_USER_CANCEL
}
