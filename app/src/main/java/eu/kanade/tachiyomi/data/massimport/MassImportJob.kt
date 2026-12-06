@file:Suppress("ktlint:standard:max-line-length")

package eu.kanade.tachiyomi.data.massimport

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.manga.interactor.MassImport
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.interceptor.BackgroundRateLimitGuard
import eu.kanade.tachiyomi.network.interceptor.withRateLimitWaitUpdates
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.isNovelSource
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.domain.manga.model.toDomainManga
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// Back off fetches once heap usage crosses this fraction of the actual VM heap limit.
private const val MEMORY_PRESSURE_THRESHOLD = 0.75
private const val GC_DELAY_MS = 500L
private const val MIN_FREE_MEMORY_BYTES = 50 * 1024 * 1024L

// Cap the throttle wait so a permanently-pressured heap can't deadlock the import.
private const val MAX_MEMORY_WAIT_ITERATIONS = 20

// Upper bound on parallel fetches; matches the settings slider max.
private const val MAX_CONCURRENCY = 30

// How many URLs to look ahead when spreading same-host URLs apart (see interleaveByHost).
// Caps the reorder buffer so a huge file stays small in memory.
private const val MAX_LOOKAHEAD = 512

// Bound the retained per-URL error detail so a mostly-failing huge import can't OOM.
private const val MAX_TRACKED_ERRORS = 2000

// Cap the run-scoped dedup seen-set. Past this many unique URLs, dedup disables and the DB
// insert-if-not-exists guard takes over, so a multi-million unique list can't OOM on the set.
private const val MAX_DEDUP_KEYS = 2_000_000

// Hard ceiling on a single source fetch so one hanging/oversized request can't freeze
// the batch (at low concurrency one stuck URL blocks all the rest).
private const val FETCH_TIMEOUT_MS = 60_000L
private const val NOTIFICATION_THROTTLE_MS = 1000L
private const val NOTIFICATION_MIN_DELTA = 5

// Caps notify() rate across ALL concurrent batches combined, not per batch.
private const val GLOBAL_NOTIFICATION_THROTTLE_MS = 1000L

// Cap the per-URL error detail dumped into the completion result file; the full set stays in the
// in-app error log. Stops a mostly-failing huge import from writing a gigantic results file.
private const val RESULT_FILE_ERROR_CAP = 5000

// Cap simultaneously-open per-host writers when splitting a mass-import file by domain so a file
// with many distinct hosts can't exhaust file descriptors; evicted writers reopen in append mode.
private const val MAX_OPEN_DOMAIN_WRITERS = 24

// Cap distinct per-host files; hosts past this spill into one shared overflow batch so a
// pathological file (a unique host per line) can't create unbounded files/batches.
private const val MAX_DOMAIN_FILES = 300

class MassImportJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val massImportInteractor: eu.kanade.domain.manga.interactor.MassImport by lazy { Injekt.get() }
    private val sourceManager: SourceManager by lazy { Injekt.get() }
    private val networkToLocalManga: NetworkToLocalManga by lazy { Injekt.get() }
    private val getMangaByUrlAndSourceId: GetMangaByUrlAndSourceId by lazy { Injekt.get() }
    private val novelDownloadPreferences: NovelDownloadPreferences by lazy { Injekt.get() }
    private val mangaRepository: MangaRepository by lazy { Injekt.get() }
    private val setMangaCategories: SetMangaCategories by lazy { Injekt.get() }
    private val syncChaptersWithSource: SyncChaptersWithSource by lazy { Injekt.get() }
    private val getLibraryManga: tachiyomi.domain.manga.interactor.GetLibraryManga by lazy { Injekt.get() }
    private var lastNotificationTime = 0L
    private var lastNotifiedProgress = -1
    private var lastNotificationStatus: String? = null
    private var currentBatchId = ""

    // Serializes the memory-pressure back-off so concurrent fetch coroutines don't all spin
    // (and previously all fire System.gc()) at once.
    private val memoryPressureMutex = Mutex()

    private val notificationBuilder = context.notificationBuilder(Notifications.CHANNEL_MASS_IMPORT) {
        setSmallIcon(android.R.drawable.stat_sys_download)
        setContentTitle(context.stringResource(TDMR.strings.channel_mass_import))
        setContentText(context.stringResource(TDMR.strings.notification_starting))
        setOngoing(true)
        setOnlyAlertOnce(true)
    }

    override suspend fun doWork(): Result {
        val urlsArray = inputData.getStringArray(KEY_URLS)
        val urlsFilePath = inputData.getString(KEY_URLS_FILE)
        val rawTextFilePath = inputData.getString(KEY_RAW_TEXT_FILE)
        val excludedHostsParam = inputData.getString(KEY_EXCLUDED_HOSTS) ?: ""
        val excludedHostsSet = excludedHostsParam.split(',')
            .map { it.trim().lowercase().removePrefix("www.") }
            .filter { it.isNotBlank() }
            .toSet()

        val urls = urlsArray?.toList()
        val preferredSourceId = inputData.getLong(KEY_PREFERRED_SOURCE_ID, -1L).takeIf { it != -1L }
        val hostSourceCache = ConcurrentHashMap<String, CatalogueSource>()
        val missingSourceHosts = ConcurrentHashMap.newKeySet<String>()

        val jobBatchId = inputData.getString(KEY_BATCH_ID) ?: ""
        currentBatchId = jobBatchId
        val resumeOffset = inputData.getInt(KEY_RESUME_OFFSET, 0).coerceAtLeast(0)
        // Exit instead of parking in the pause loop: a parked foreground worker burns the
        // Android 15 dataSync time budget. Resume flips the status before re-enqueueing.
        hydrateBatchFromStore(jobBatchId)
        when (batchStatus(jobBatchId)) {
            BatchStatus.Paused, BatchStatus.Cancelled -> return Result.success()
            else -> {}
        }

        // Resume from the persisted progress, not just the input offset. A WorkManager retry
        // (foreground-budget backoff below) re-runs with the ORIGINAL input data, so without this
        // every retry would restart the batch from zero.
        val persistedProgress = _sharedQueue.value.find { it.id == jobBatchId }?.progress ?: 0
        val effectiveResumeOffset = maxOf(
            resumeOffset,
            (persistedProgress - (MAX_LOOKAHEAD + MAX_CONCURRENCY)).coerceAtLeast(0),
        )
        val isResume = isResumeRequest(inputData.getBoolean(KEY_IS_RESUME, false), resumeOffset, persistedProgress)

        if (!trySetForeground()) {
            // Foreground start refused. Two causes: dataSync budget exhausted (6h/day on Android
            // 15+), or the OS won't let a background worker start a foreground service at all (e.g.
            // run from a cold start). Retrying helps the budget case, but NOT the second: WorkManager
            // re-runs the still-ENQUEUED job at the next process start, where it is again denied,
            // looping forever and jamming the splash window every launch. Bound the retries; once
            // exhausted, park the batch as interrupted (resumable) and finish so the WorkSpec goes
            // terminal instead of re-firing. It resumes when the mass-import dialog is next opened
            // (app in foreground, where the foreground start is allowed).
            notifyForegroundLimitReached(jobBatchId)
            return if (runAttemptCount < MAX_FOREGROUND_START_RETRIES) {
                Result.retry()
            } else {
                markBatchInterrupted(jobBatchId)
                Result.success()
            }
        }

        val streamFilePath = urlsFilePath ?: rawTextFilePath
        if (urls == null && streamFilePath != null) {
            val batchId = inputData.getString(KEY_BATCH_ID) ?: ""
            val file = File(streamFilePath)
            if (!file.exists()) {
                // Staged file gone (cache cleared); resume restages from MassImportStore.
                markBatchInterrupted(batchId)
                return Result.failure()
            }

            val categoryId = inputData.getLong(KEY_CATEGORY_ID, 0L)
            val addToLibrary = inputData.getBoolean(KEY_ADD_TO_LIBRARY, true)
            val fetchDetails = inputData.getBoolean(KEY_FETCH_DETAILS, true)
            val fetchChapters = inputData.getBoolean(KEY_FETCH_CHAPTERS, false)

            return withIOContext {
                var preparedTokenFile: File? = null
                try {
                    val workerContext = currentCoroutineContext()
                    val prepared = prepareWorkerFile(inputData) { workerContext.ensureActive() }
                    if (prepared.file != file) preparedTokenFile = prepared.file

                    performImport(
                        recordFileFlow(prepared.file), prepared.total,
                        categoryId, addToLibrary, fetchDetails, fetchChapters, batchId,
                        excludedHostsSet, hostSourceCache, missingSourceHosts, preferredSourceId,
                        resumeOffset = effectiveResumeOffset,
                        isResume = isResume,
                    )

                    Result.success()
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        // Still Running = system stop (time limit, process pressure), not a
                        // user pause/cancel - schedule a delayed background resume.
                        if (batchStatus(batchId) == BatchStatus.Running) scheduleBackgroundResume(batchId)
                        Result.success()
                    } else {
                        logcat(LogPriority.ERROR, e)
                        markBatchInterrupted(batchId)
                        Result.failure()
                    }
                } finally {
                    context.cancelNotification(progressNotificationId(currentBatchId))
                    runCatching { File(streamFilePath).delete() }
                    runCatching { preparedTokenFile?.delete() }
                    liveErroredUrls.remove(batchId)
                }
            }
        }
        if (urls == null) return Result.failure()
        val categoryId = inputData.getLong(KEY_CATEGORY_ID, 0L)
        val addToLibrary = inputData.getBoolean(KEY_ADD_TO_LIBRARY, true)
        val fetchDetails = inputData.getBoolean(KEY_FETCH_DETAILS, true)
        val fetchChapters = inputData.getBoolean(KEY_FETCH_CHAPTERS, false)
        val batchId = inputData.getString(KEY_BATCH_ID) ?: ""
        return withIOContext {
            try {
                performImport(
                    urls.asFlow(),
                    urls.size,
                    categoryId,
                    addToLibrary,
                    fetchDetails,
                    fetchChapters,
                    batchId,
                    excludedHostsSet,
                    hostSourceCache,
                    missingSourceHosts,
                    preferredSourceId,
                    resumeOffset = effectiveResumeOffset,
                    isResume = isResume,
                )
                Result.success()
            } catch (e: Exception) {
                if (e is CancellationException) {
                    // Still Running = system stop, not user pause/cancel - schedule a delayed
                    // background resume.
                    if (batchStatus(batchId) == BatchStatus.Running) scheduleBackgroundResume(batchId)
                    Result.success()
                } else {
                    logcat(LogPriority.ERROR, e)
                    markBatchInterrupted(batchId)
                    Result.failure()
                }
            } finally {
                context.cancelNotification(progressNotificationId(currentBatchId))
                inputData.getString(KEY_URLS_FILE)?.let { path -> runCatching { File(path).delete() } }
                inputData.getString(KEY_RAW_TEXT_FILE)?.let { path -> runCatching { File(path).delete() } }
                liveErroredUrls.remove(batchId)
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            progressNotificationId(currentBatchId),
            notificationBuilder.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    // Like setForegroundSafely, but reports an exhausted dataSync time budget (Android 15+):
    // without the foreground service the worker is killed by JobScheduler within minutes.
    private suspend fun trySetForeground(): Boolean {
        return try {
            setForeground(getForegroundInfo())
            delay(500)
            true
        } catch (e: IllegalStateException) {
            // Any failure to enter the foreground means a background worker would be killed by
            // JobScheduler within minutes with no progress notification. Report failure so doWork
            // backs off / parks the batch instead of silently proceeding without a service.
            logcat(LogPriority.ERROR, e) { "Not allowed to run mass import in the foreground" }
            false
        }
    }

    private fun notifyForegroundLimitReached(batchId: String) {
        val notification = context.notificationBuilder(Notifications.CHANNEL_MASS_IMPORT) {
            setSmallIcon(android.R.drawable.stat_sys_warning)
            setContentTitle(context.stringResource(TDMR.strings.notification_mass_import_paused_title))
            setContentText(context.stringResource(TDMR.strings.notification_mass_import_background_limit))
            setAutoCancel(true)
        }.build()
        context.notify(completionNotificationId(batchId), notification)
    }

    private suspend fun performImport(
        urlFlow: Flow<String>,
        totalCount: Int,
        categoryId: Long,
        addToLibrary: Boolean,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
        batchId: String,
        excludedHosts: Set<String> = emptySet(),
        hostSourceCache: ConcurrentHashMap<String, CatalogueSource> = ConcurrentHashMap(),
        missingSourceHosts: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        preferredSourceId: Long? = null,
        resumeOffset: Int = 0,
        isResume: Boolean = false,
    ): ImportResult {
        hydrateBatchFromStore(batchId)
        startRunningUnlessPaused(batchId)

        val importSources = getImportSources()
        if (importSources.isEmpty()) {
            showCompletionNotification(
                batchId,
                0,
                0,
                totalCount,
                context.stringResource(TDMR.strings.mass_import_no_sources_installed),
            )
            updateBatchStatus(batchId, BatchStatus.Completed)
            return ImportResult(added = 0, skipped = 0, errored = totalCount)
        }

        // Offset zero is a valid resume when the saved progress is still inside the overlap window.
        // Use the explicit/derived resume state rather than the cursor value to avoid wiping logs
        // and counters on that path.
        if (batchId.isNotEmpty() && !isResume) {
            MassImportStore.clearErrors(context, batchId)
            MassImportStore.clearSkipped(context, batchId)
            // Error publication is monotonic within a run; an actual fresh run resets the
            // corresponding preview/count alongside the logs, never on an offset-zero resume.
            _sharedQueue.update { list ->
                list.map {
                    if (it.id == batchId) {
                        it.copy(errored = 0, erroredUrls = emptyList(), errorMessages = emptyMap())
                    } else {
                        it
                    }
                }
            }
        }

        val sourceCache = hostSourceCache
        fun getCachedSource(url: String): CatalogueSource? {
            val host = try {
                URI(url).host?.lowercase()?.removePrefix("www.")
            } catch (e: Exception) {
                null
            } ?: return null

            // Subdomain-aware to match source matching (which accepts mirror subdomains): excluding
            // example.com also excludes mirror.example.com.
            if (excludedHosts.any { host == it || host.endsWith(".$it") }) return null

            sourceCache[host]?.let { return it }
            if (host in missingSourceHosts) return null

            val matched = runCatching {
                massImportInteractor.findMatchingSource(url, importSources, preferredSourceId)
            }.getOrNull()
            if (matched != null) {
                sourceCache[host] = matched
            } else {
                missingSourceHosts.add(host)
            }

            return matched
        }

        // Tokens stay streamed; a multi-million-URL list materialized would OOM the worker.
        // Invalid tokens are filtered inline and counted as skipped.
        _sharedQueue.update { list ->
            list.map { if (it.id == batchId) it.copy(total = totalCount) else it }
        }

        val concurrency = if (!fetchDetails && !fetchChapters) {
            16
        } else {
            novelDownloadPreferences.parallelMassImport().get().coerceIn(1, MAX_CONCURRENCY)
        }

        // Resume: seed counters from the persisted batch so progress/tallies continue
        // instead of restarting at 0. The dropped prefix counts as already-completed.
        val seed = if (isResume) _sharedQueue.value.find { it.id == batchId } else null
        // resumeOffset is intentionally below the persisted progress, so the overlap window is
        // reprocessed for coverage (URLs finish out of order). Do not recount overlap progress or
        // successful/skipped outcomes. Aggregate progress does NOT prove a completed prefix, so
        // actual replay failures still need error/retry evidence independently of shouldCount.
        val countBaseline = seed?.progress ?: 0
        val completedCount = AtomicInteger(countBaseline)
        val addedCount = AtomicInteger(seed?.added ?: 0)
        val skippedCount = AtomicInteger(seed?.skipped ?: 0)
        val seedErrorUrls = seed?.erroredUrls?.take(MAX_TRACKED_ERRORS)?.distinct().orEmpty()
        val seedErrors = maxOf(seed?.errored ?: 0, if (seedErrorUrls.isEmpty()) 0 else 1).coerceIn(0, totalCount)
        var countedErrors = 0
        var replayedErrors = 0
        val erroredCount = AtomicInteger(seedErrors)
        val pendingAddIds = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val flushBatchSize = 50
        val activeImports = ConcurrentHashMap<String, Boolean>()
        // Run-scoped seen-set: dedups the whole run, not just the concurrent window. Never removed
        // and capped; past the cap the DB insert-if-not-exists guard takes over to bound memory.
        val seenUrls = ConcurrentHashMap.newKeySet<String>()
        fun markNewUrl(url: String): Boolean {
            if (seenUrls.size >= MAX_DEDUP_KEYS) return true
            return seenUrls.add(url)
        }

        val erroredUrls = java.util.Collections.synchronizedList(
            seedErrorUrls.toMutableList(),
        )
        val errorMessages = ConcurrentHashMap(seed?.errorMessages.orEmpty().filterKeys { it in erroredUrls })
        // Live list exposed for mid-run copy/export; unregistered in doWork's finally.
        if (batchId.isNotEmpty()) liveErroredUrls[batchId] = erroredUrls
        // Every error also goes to the uncapped on-disk log so copy/export/retry survive
        // truncation, process death, and resume. Buffered to avoid one SAF write per URL.
        val errorLogBuffer = mutableListOf<Pair<String, String>>()
        fun recordError(url: String, message: String, shouldCount: Boolean) {
            val toFlush: List<Pair<String, String>>?
            synchronized(erroredUrls) {
                if (shouldCount) countedErrors++ else replayedErrors++
                // Historical errors and replay errors may describe the same records. Keep their
                // maximum, then add counted-tail failures; pure overlap cannot inflate the seed.
                erroredCount.set(importErrorCount(seedErrors, countedErrors, replayedErrors, totalCount))
                if (erroredUrls.size < MAX_TRACKED_ERRORS) {
                    if (url !in erroredUrls) erroredUrls.add(url)
                    errorMessages[url] = message
                }
                errorLogBuffer.add(url to message)
                toFlush = if (errorLogBuffer.size >= 25) {
                    val copy = errorLogBuffer.toList()
                    errorLogBuffer.clear()
                    copy
                } else {
                    null
                }
                if (batchId.isNotEmpty()) {
                    val preview = erroredUrls.take(META_ERROR_PREVIEW)
                    val messages = preview.mapNotNull { item -> errorMessages[item]?.let { item to it } }.toMap()
                    // Overlap failures do not enter the progress-counting finally block. Publish
                    // their error evidence without advancing/resetting progress or other tallies.
                    _sharedQueue.update { list ->
                        list.map {
                            if (it.id == batchId) {
                                it.copy(
                                    errored = maxOf(it.errored, erroredCount.get()).coerceAtMost(totalCount),
                                    erroredUrls = preview,
                                    errorMessages = messages,
                                )
                            } else {
                                it
                            }
                        }
                    }
                    persistMeta(context, batchId, force = false)
                }
            }
            if (toFlush != null && batchId.isNotEmpty()) {
                MassImportStore.appendErrors(context, batchId, toFlush)
            }
        }
        fun flushErrorLog() {
            val toFlush = synchronized(erroredUrls) {
                if (errorLogBuffer.isEmpty()) return
                val copy = errorLogBuffer.toList()
                errorLogBuffer.clear()
                copy
            }
            if (batchId.isNotEmpty()) MassImportStore.appendErrors(context, batchId, toFlush)
        }

        // Skipped URLs are streamed to a single-column `.txt` (`mi_<id>_skipped.txt`);
        // only the URL is persisted, the reason is dropped (there is a single skip reason).
        val skipLogBuffer = mutableListOf<Pair<String, String>>()
        fun recordSkip(url: String, reason: String) {
            val toFlush: List<Pair<String, String>>?
            synchronized(skipLogBuffer) {
                skipLogBuffer.add(url to reason)
                toFlush = if (skipLogBuffer.size >= 100) {
                    val copy = skipLogBuffer.toList()
                    skipLogBuffer.clear()
                    copy
                } else {
                    null
                }
            }
            if (toFlush != null && batchId.isNotEmpty()) {
                MassImportStore.appendSkipped(context, batchId, toFlush)
            }
        }
        fun flushSkipLog() {
            val toFlush = synchronized(skipLogBuffer) {
                if (skipLogBuffer.isEmpty()) return
                val copy = skipLogBuffer.toList()
                skipLogBuffer.clear()
                copy
            }
            if (batchId.isNotEmpty()) MassImportStore.appendSkipped(context, batchId, toFlush)
        }

        val noSourceBuffer = mutableListOf<String>()
        fun recordNoSource(url: String) {
            val toFlush = synchronized(noSourceBuffer) {
                noSourceBuffer.add(url)
                if (noSourceBuffer.size >= 100) {
                    val copy = noSourceBuffer.toList()
                    noSourceBuffer.clear()
                    copy
                } else {
                    null
                }
            }
            if (toFlush != null) MassImportStore.appendNoSource(toFlush)
        }
        fun flushNoSourceLog() {
            val toFlush = synchronized(noSourceBuffer) {
                if (noSourceBuffer.isEmpty()) return
                val copy = noSourceBuffer.toList()
                noSourceBuffer.clear()
                copy
            }
            MassImportStore.appendNoSource(toFlush)
        }

        updateNotification(0, totalCount, context.stringResource(TDMR.strings.mass_import_status_starting_import))

        val sourceConsecutiveFailures = ConcurrentHashMap<Long, AtomicInteger>()
        val maxSourceFailures = novelDownloadPreferences.skipSourceIfFailedXTimes().get()

        // Absolute index in the post-drop stream, assigned before interleaving so it survives the
        // reorder. Indices below countBaseline are the resume overlap: processed for coverage but
        // not counted (see countBaseline).
        val indexCounter = AtomicInteger(resumeOffset)
        try {
            urlFlow
                // Resume: skip the already-processed prefix.
                .let { if (resumeOffset > 0) it.drop(resumeOffset) else it }
                .map { indexCounter.getAndIncrement() to it }
                // Spread same-host URLs apart so one slow source doesn't fill every slot below.
                .interleaveByHost(MAX_LOOKAHEAD)
                .flatMapMerge(concurrency) { (urlIndex, url) ->
                    val shouldCount = urlIndex >= countBaseline
                    if (url.isBlank() || !MassImport.isHttpUrl(url)) {
                        return@flatMapMerge flow {
                            if (shouldCount) {
                                skippedCount.incrementAndGet()
                                recordSkip(url, "Not a valid URL")
                                val done = completedCount.incrementAndGet()
                                updateBatchProgress(
                                    batchId,
                                    done,
                                    addedCount.get(),
                                    skippedCount.get(),
                                    erroredCount.get(),
                                )
                            }
                        }
                    }
                    val source = getCachedSource(url) ?: return@flatMapMerge flow {
                        if (shouldCount) {
                            skippedCount.incrementAndGet()
                            recordSkip(url, "No matching source installed (or host excluded)")
                            recordNoSource(url)
                            val done = completedCount.incrementAndGet()
                            updateBatchProgress(batchId, done, addedCount.get(), skippedCount.get(), erroredCount.get())
                        }
                    }

                    flow {
                        // Duplicate anywhere in the run: skip to avoid a wasted fetch and
                        // double-counted "added" (the insert is insert-if-not-exists regardless).
                        if (!markNewUrl(url)) {
                            if (shouldCount) {
                                skippedCount.incrementAndGet()
                                recordSkip(url, "Duplicate")
                                val done = completedCount.incrementAndGet()
                                updateBatchProgress(
                                    batchId,
                                    done,
                                    addedCount.get(),
                                    skippedCount.get(),
                                    erroredCount.get(),
                                )
                            }
                            return@flow
                        }
                        if (!awaitResumed(batchId)) {
                            return@flow
                        }

                        val failures = sourceConsecutiveFailures.computeIfAbsent(source.id) { AtomicInteger(0) }.get()
                        if (maxSourceFailures > 0 && failures >= maxSourceFailures) {
                            recordError(url, "Source skipped: $failures consecutive failures", shouldCount)
                            if (shouldCount) {
                                val done = completedCount.incrementAndGet()
                                updateBatchProgress(
                                    batchId,
                                    done,
                                    addedCount.get(),
                                    skippedCount.get(),
                                    erroredCount.get(),
                                    erroredUrlsPreview = synchronized(erroredUrls) { erroredUrls.take(10) },
                                )
                            }
                            return@flow
                        }

                        // Cheap DB pre-check before the throttle queue: on re-runs most URLs are
                        // already in the library and would otherwise each pay the per-source delay
                        // plus a network resolve just to be skipped one by one. A miss (resolved DB
                        // url differs from the extracted path) falls through to the full path,
                        // which re-checks after resolving.
                        val preMatch = runCatching {
                            val raw = massImportInteractor.extractPathFromUrl(
                                url,
                                massImportInteractor.getSourceBaseUrl(source),
                            )
                            if (raw.isEmpty()) {
                                null
                            } else {
                                getMangaByUrlAndSourceId.await(raw, source.id)
                            }
                        }.getOrNull()
                        if (preMatch?.favorite == true) {
                            if (shouldCount) {
                                skippedCount.incrementAndGet()
                                recordSkip(url, "Already in library")
                                val done = completedCount.incrementAndGet()
                                updateBatchProgress(
                                    batchId,
                                    done,
                                    addedCount.get(),
                                    skippedCount.get(),
                                    erroredCount.get(),
                                )
                            }
                            return@flow
                        }

                        waitForMemoryPressure()

                        var erroredThisUrl = false
                        var cancelledWhileQueued = false
                        try {
                            // Per-request pacing now happens in the shared OkHttp client (see
                            // PerHostDynamicRateLimitInterceptor), so same-source URLs no longer
                            // need to be serialized through a per-source semaphore + manual delay
                            // here - they can be dispatched concurrently and the interceptor
                            // paces the actual HTTP calls underneath.
                            val success = if (!awaitResumed(batchId)) {
                                null
                            } else {
                                activeImports[url] = true
                                updateNotification(
                                    completedCount.get(),
                                    totalCount,
                                    context.stringResource(
                                        TDMR.strings.mass_import_status_processing_active,
                                        activeImports.size,
                                    ),
                                )
                                try {
                                    val host = url.toHttpUrlOrNull()?.host
                                    withRateLimitWaitUpdates(
                                        host = host,
                                        onWaitChanged = { remainingMillis ->
                                            val status = if (remainingMillis != null) {
                                                context.stringResource(
                                                    TDMR.strings.mass_import_status_rate_limit_wait,
                                                    remainingMillis / 1000.0,
                                                    host.orEmpty(),
                                                )
                                            } else {
                                                context.stringResource(
                                                    TDMR.strings.mass_import_status_processing_active,
                                                    activeImports.size,
                                                )
                                            }
                                            updateNotification(completedCount.get(), totalCount, status)
                                        },
                                    ) {
                                        BackgroundRateLimitGuard.active(host) {
                                            processUrlWithSource(
                                                url,
                                                source,
                                                addToLibrary,
                                                fetchDetails,
                                                categoryId,
                                                fetchChapters,
                                                pendingAddIds,
                                                flushBatchSize,
                                            )
                                        }
                                    }
                                } finally {
                                    activeImports.remove(url)
                                }
                            }
                            when (success) {
                                true -> {
                                    sourceConsecutiveFailures[source.id]?.set(0)
                                    if (shouldCount) addedCount.incrementAndGet()
                                }
                                false -> {
                                    if (shouldCount) {
                                        skippedCount.incrementAndGet()
                                        recordSkip(url, "Already in library")
                                    }
                                }
                                // null: batch was cancelled while queued - nothing processed.
                                null -> {
                                    cancelledWhileQueued = true
                                    return@flow
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            sourceConsecutiveFailures[source.id]?.incrementAndGet()
                            logcat(LogPriority.ERROR, e) { "Error importing $url" }
                            erroredThisUrl = true
                            recordError(url, e.message ?: "Unknown error", shouldCount)
                        } finally {
                            activeImports.remove(url)
                            // Cancelled-while-queued URLs were never processed, and resume-overlap URLs
                            // were already counted before the pause; don't count either.
                            if (!cancelledWhileQueued && shouldCount) {
                                val done = completedCount.incrementAndGet()
                                updateNotification(
                                    done,
                                    totalCount,
                                    context.stringResource(
                                        TDMR.strings.mass_import_status_processed_progress,
                                        done,
                                        totalCount,
                                    ),
                                )

                                @Suppress("ktlint:standard:max-line-length")
                                updateBatchProgress(
                                    batchId,
                                    done,
                                    addedCount.get(),
                                    skippedCount.get(),
                                    erroredCount.get(),
                                    erroredUrlsPreview = if (erroredThisUrl) {
                                        synchronized(erroredUrls) {
                                            erroredUrls.take(10)
                                        }
                                    } else {
                                        null
                                    },
                                )
                                delay(10)
                            }
                        }
                        emit(Unit)
                    }
                }
                .collect()
        } catch (e: CancellationException) {
            // Non-suspending IO, safe in a cancelled coroutine; keeps the buffered log tails.
            flushErrorLog()
            flushSkipLog()
            flushNoSourceLog()
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Unexpected error during import collection for batch $batchId" }
        }

        flushErrorLog()
        flushSkipLog()
        flushNoSourceLog()

        val finalResult = ImportResult(
            added = addedCount.get(),
            skipped = skippedCount.get(),
            errored = erroredCount.get(),
            erroredUrls = erroredUrls.toList(),
            errorMessages = errorMessages.toMap(),
        )

        updateBatchProgress(
            batchId,
            completedCount.get(),
            addedCount.get(),
            skippedCount.get(),
            erroredCount.get(),
            erroredUrls.toList(),
            errorMessages.toMap(),
        )

        try {
            if (pendingAddIds.isNotEmpty()) flushPendingToLibrary(pendingAddIds)
            updateBatchStatus(batchId, BatchStatus.Completed)
            showCompletionNotification(batchId, addedCount.get(), skippedCount.get(), erroredCount.get(), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Post-processing failed for batch $batchId" }
            updateBatchStatus(batchId, BatchStatus.Completed)
        }

        return finalResult
    }

    private fun updateBatchStatus(batchId: String, status: BatchStatus) {
        if (batchId.isEmpty()) return
        _sharedQueue.update { list ->
            list.map { if (it.id == batchId) it.copy(status = status) else it }
        }
        persistMeta(context, batchId, force = true)
    }

    // Flip a non-terminal batch to Paused so it stays resumable instead of stuck Running
    // with no worker behind it.
    private fun markBatchInterrupted(batchId: String) {
        if (batchId.isEmpty()) return
        hydrateBatchFromStore(batchId)
        val status = _sharedQueue.value.find { it.id == batchId }?.status ?: return
        if (status == BatchStatus.Completed || status == BatchStatus.Cancelled) return
        // interrupted = true marks this as a system stop (not a user pause), so the batch shows
        // up Paused-but-resumable on the next app start (restore never auto-resumes).
        _sharedQueue.update { list ->
            list.map { if (it.id == batchId) it.copy(status = BatchStatus.Paused, interrupted = true) else it }
        }
        persistMeta(context, batchId, force = true)
    }

    // System stopped the worker mid-run (6h foreground budget / process pressure). Keep the batch
    // Running and schedule a DELAYED worker that re-stages from the store and resumes from the
    // persisted offset, so the import auto-continues in the background without reopening the app.
    // The delay matters: an immediate worker can't get foreground either while the budget is still
    // exhausted, so it would just thrash. interrupted = true is the app-start fallback if the
    // scheduled work is lost to a hard process kill.
    private fun scheduleBackgroundResume(batchId: String) {
        if (batchId.isEmpty()) return
        _sharedQueue.update { list ->
            list.map { if (it.id == batchId) it.copy(interrupted = true) else it }
        }
        persistMeta(context, batchId, force = true)
        reenqueueIfNoWorker(
            context,
            batchId,
            initialDelayMinutes = BACKGROUND_RESUME_DELAY_MIN,
            requireNoActiveWorker = false,
        )
    }

    private fun hydrateBatchFromStore(batchId: String) {
        if (batchId.isEmpty()) return
        if (_sharedQueue.value.any { it.id == batchId }) return
        val meta = MassImportStore.loadMeta(context, batchId) ?: return
        // Preview only - the full list can be millions of lines and lives on disk.
        val urls = MassImportStore.loadUrlsPreview(context, batchId, URL_PREVIEW_LIMIT)
        val restored = meta.toBatch(urls)
        _sharedQueue.update { list -> if (list.any { it.id == batchId }) list else list + restored }
    }

    private fun startRunningUnlessPaused(batchId: String) {
        if (batchId.isEmpty()) return
        val current = _sharedQueue.value.find { it.id == batchId }?.status
        if (current == BatchStatus.Paused) return
        updateBatchStatus(batchId, BatchStatus.Running)
    }

    // null erroredUrlsPreview/errorMessages = keep what the batch already holds; defaulting to
    // empty would wipe the error detail on every per-URL progress tick.
    private fun updateBatchProgress(
        batchId: String,
        progress: Int,
        added: Int,
        skipped: Int,
        errored: Int,
        erroredUrlsPreview: List<String>? = null,
        errorMessages: Map<String, String>? = null,
    ) {
        if (batchId.isEmpty()) return
        _sharedQueue.update { list ->
            list.map {
                if (it.id == batchId) {
                    it.copy(
                        progress = progress,
                        added = added,
                        skipped = skipped,
                        errored = maxOf(it.errored, errored).coerceAtMost(it.total.coerceAtLeast(0)),
                        erroredUrls = erroredUrlsPreview ?: it.erroredUrls,
                        errorMessages = errorMessages ?: it.errorMessages,
                    )
                } else {
                    it
                }
            }
        }
        persistMeta(context, batchId, force = false)
    }

    private fun batchStatus(batchId: String): BatchStatus? =
        _sharedQueue.value.find { it.id == batchId }?.status

    private fun hostKey(url: String): String =
        try {
            URI(url).host?.lowercase()?.removePrefix("www.") ?: url
        } catch (e: Exception) {
            url
        }

    /**
     * Reorders the stream so URLs from the same host aren't bunched together. Holds up to
     * [maxBuffer] URLs grouped by host; when full, emits one from each host in turn, then
     * refills. Memory is capped at [maxBuffer] so big files stay safe.
     *
     * Without it, a long run of one host's URLs fills every parallel slot and they all wait
     * on that one source while the other slots do nothing.
     */
    private fun Flow<Pair<Int, String>>.interleaveByHost(maxBuffer: Int): Flow<Pair<Int, String>> {
        val upstream = this
        return flow {
            val buckets = LinkedHashMap<String, ArrayDeque<Pair<Int, String>>>()

            suspend fun emitRound() {
                val iter = buckets.entries.iterator()
                while (iter.hasNext()) {
                    val deque = iter.next().value
                    emit(deque.removeFirst())
                    if (deque.isEmpty()) iter.remove()
                }
            }

            var buffered = 0
            upstream.collect { indexed ->
                buckets.getOrPut(hostKey(indexed.second)) { ArrayDeque() }.addLast(indexed)
                buffered++
                if (buffered >= maxBuffer) {
                    emitRound()
                    buffered = buckets.values.sumOf { it.size }
                }
            }
            while (buckets.isNotEmpty()) emitRound()
        }
    }

    // Parks while the batch is Paused; returns false when it was cancelled instead of resumed.
    private suspend fun awaitResumed(batchId: String): Boolean {
        if (batchId.isEmpty()) return true
        while (true) {
            val status = batchStatus(batchId)
            if (status == BatchStatus.Cancelled) return false
            if (status != BatchStatus.Paused) return true
            delay(500L)
        }
    }

    private suspend fun processUrlWithSource(
        url: String,
        source: CatalogueSource,
        addToLibrary: Boolean,
        fetchDetails: Boolean,
        categoryId: Long,
        fetchChapters: Boolean,
        pendingAddIds: MutableList<Long>,
        flushBatchSize: Int,
    ): Boolean {
        // `false` = intentionally skipped (already in library); genuine failures must throw so
        // they're classified errored and captured for retry.
        @Suppress("ktlint:standard:max-line-length")
        val rawPath = massImportInteractor.extractPathFromUrl(
            url,
            massImportInteractor.getSourceBaseUrl(source),
        )
        if (rawPath.isEmpty()) throw IllegalStateException("Could not extract a path from URL")

        var finalUrl = rawPath
        if (url.startsWith("http", ignoreCase = true)) {
            // Only ResolvableSource gets a canonical-URL resolve; searching with the raw URL as a
            // query never matched anything reliably and just burned a request per import.
            val resolvedManga = runCatching {
                withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                    if (source is eu.kanade.tachiyomi.source.online.ResolvableSource &&
                        source.getUriType(url) == eu.kanade.tachiyomi.source.online.UriType.Manga
                    ) {
                        source.getManga(url)
                    } else {
                        null
                    }
                }
            }.getOrNull()
            if (resolvedManga != null) {
                try {
                    if (resolvedManga.url.isNotEmpty()) {
                        finalUrl = resolvedManga.url
                    }
                } catch (_: UninitializedPropertyAccessException) {
                }
            }
        }

        // finalUrl is the path spelled the way the user pasted it; JsSource is not a ResolvableSource,
        // so the canonical-resolve above never runs for JS plugins. Probe the other trailing-slash
        // spelling when the exact one misses, or both branches below add a second row for a page
        // already in the library. Only runs for a genuinely new URL.
        val existingManga = getMangaByUrlAndSourceId.await(finalUrl, source.id)
            ?: MassImport.trailingSlashVariant(finalUrl)?.let { getMangaByUrlAndSourceId.await(it, source.id) }
        if (existingManga != null && existingManga.favorite) {
            return false
        }
        // Adopt the stored spelling so the rest of this import updates that row rather than
        // inserting a sibling that differs only by a trailing slash.
        if (existingManga != null) finalUrl = existingManga.url

        if (!fetchDetails && !fetchChapters) {
            if (existingManga == null) {
                val placeholderManga = eu.kanade.tachiyomi.source.model.SManga.create().apply {
                    this.url = finalUrl
                    this.title = finalUrl.substringAfterLast('/').replace("-", " ")
                        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                    this.initialized = false
                }
                val manga = networkToLocalManga(placeholderManga.toDomainManga(source.id, source.isNovelSource()))
                if (addToLibrary) {
                    mangaRepository.update(
                        MangaUpdate(
                            id = manga.id,
                            favorite = true,
                            dateAdded = System.currentTimeMillis(),
                        ),
                    )
                    pendingAddIds.add(manga.id)
                    if (pendingAddIds.size >= flushBatchSize) {
                        flushPendingToLibrary(pendingAddIds)
                    }
                    if (categoryId > 0L) {
                        setMangaCategories.await(manga.id, listOf(categoryId))
                    }
                }
            } else if (addToLibrary && !existingManga.favorite) {
                mangaRepository.update(
                    MangaUpdate(
                        id = existingManga.id,
                        favorite = true,
                        dateAdded = System.currentTimeMillis(),
                    ),
                )
                pendingAddIds.add(existingManga.id)
                if (pendingAddIds.size >= flushBatchSize) {
                    flushPendingToLibrary(pendingAddIds)
                }
                if (categoryId > 0L) {
                    setMangaCategories.await(existingManga.id, listOf(categoryId))
                }
            }
            return true
        }

        // withTimeoutOrNull, not withTimeout: TimeoutCancellationException would be rethrown by
        // the caller as a full-job cancel; convert to a per-URL failure instead.
        val manga = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            massImportInteractor.resolveMangaUrl(url, finalUrl, source)
        } ?: throw java.io.IOException("Timed out resolving $url")

        if (addToLibrary) {
            mangaRepository.update(
                MangaUpdate(
                    id = manga.id,
                    favorite = true,
                    dateAdded = System.currentTimeMillis(),
                ),
            )
            pendingAddIds.add(manga.id)
            if (pendingAddIds.size >= flushBatchSize) {
                flushPendingToLibrary(pendingAddIds)
            }

            if (categoryId > 0L) {
                setMangaCategories.await(manga.id, listOf(categoryId))
            }

            if (fetchChapters) {
                try {
                    val sChapters = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                        source.getMangaUpdate(
                            manga.toSManga(),
                            emptyList(),
                            fetchDetails = false,
                            fetchChapters = true,
                        ).chapters
                    } ?: throw java.io.IOException("Timed out fetching chapters for $url")
                    syncChaptersWithSource.await(sChapters, manga.copy(favorite = true), source)
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Failed to sync chapters for $url" }
                }
            }
        }

        return true
    }

    private fun updateNotification(current: Int, total: Int, status: String) {
        val now = System.currentTimeMillis()
        val progressDelta = current - lastNotifiedProgress
        val statusChanged = status != lastNotificationStatus

        @Suppress("ktlint:standard:max-line-length")
        val shouldNotify =
            statusChanged || progressDelta >= NOTIFICATION_MIN_DELTA ||
                (now - lastNotificationTime) >= NOTIFICATION_THROTTLE_MS

        if (shouldNotify) {
            val prevGlobal = globalLastNotifyTime.get()
            if (now - prevGlobal < GLOBAL_NOTIFICATION_THROTTLE_MS ||
                !globalLastNotifyTime.compareAndSet(prevGlobal, now)
            ) {
                return
            }

            // Create a new notification builder each time to avoid ConcurrentModificationException
            // when addAction() is called repeatedly on the same builder
            val notification = context.notificationBuilder(Notifications.CHANNEL_MASS_IMPORT) {
                setSmallIcon(android.R.drawable.stat_sys_download)
                setContentTitle(context.stringResource(TDMR.strings.mass_import_progress_title))
                setContentText(status)
                setProgress(total, current, false)
                setOngoing(true)
                setOnlyAlertOnce(true)
                @Suppress("ktlint:standard:max-line-length")
                addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    context.stringResource(MR.strings.action_cancel),
                    eu.kanade.tachiyomi.data.notification.NotificationReceiver.cancelMassImportPendingBroadcast(
                        context,
                    ),
                )
            }.build()
            context.notify(progressNotificationId(currentBatchId), notification)

            lastNotificationTime = now
            lastNotifiedProgress = current
            lastNotificationStatus = status
        }
    }

    // Per-batch ids so concurrent batches don't clobber each other's notification. Two disjoint
    // positive bands 100M apart (progress vs completion); 24-bit spread makes collisions negligible.
    private fun progressNotificationId(batchId: String): Int =
        if (batchId.isEmpty()) {
            Notifications.ID_MASS_IMPORT_PROGRESS
        } else {
            600_000_000 +
                (batchId.hashCode() and 0xFFFFFF)
        }

    private fun completionNotificationId(batchId: String): Int =
        if (batchId.isEmpty()) {
            Notifications.ID_MASS_IMPORT_COMPLETE
        } else {
            700_000_000 +
                (batchId.hashCode() and 0xFFFFFF)
        }

    private fun showCompletionNotification(batchId: String, added: Int, skipped: Int, errored: Int, message: String?) {
        val text = message ?: context.stringResource(
            TDMR.strings.mass_import_completion_summary,
            added,
            skipped,
            errored,
        )

        val resultFile = writeResultFile(batchId, added, skipped, errored)

        val notificationBuilder = context.notificationBuilder(Notifications.CHANNEL_MASS_IMPORT) {
            setSmallIcon(android.R.drawable.stat_sys_download_done)
            setContentTitle(context.stringResource(TDMR.strings.mass_import_complete_title))
            setContentText(text)
            setAutoCancel(true)

            resultFile?.takeIf { it.exists() }?.let { file ->
                setContentIntent(
                    eu.kanade.tachiyomi.data.notification.NotificationReceiver.openErrorLogPendingActivity(
                        context,
                        file.getUriCompat(context),
                    ),
                )
            }
        }

        context.notify(completionNotificationId(batchId), notificationBuilder.build())
    }

    private fun writeResultFile(batchId: String, added: Int, skipped: Int, errored: Int): File? {
        try {
            // Per-batch filename so a batch finishing first can't overwrite another's linked results.
            val safeId = batchId.ifEmpty { "unknown" }
            val file = context.createFileInCacheDir("nekori_mass_import_results_$safeId.txt")
            file.bufferedWriter().use { out ->
                out.write("=== Mass Import Results ===\n")
                out.write(
                    "Time: ${java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss",
                        java.util.Locale.getDefault(),
                    ).format(java.util.Date())}\n\n",
                )
                out.write("Summary:\n")
                out.write("  Added: $added\n")
                out.write("  Skipped: $skipped\n")
                out.write("  Errors: $errored\n\n")

                // Streamed from the persisted error log (capped), not loaded into memory: the log
                // is uncapped on disk and a mostly-failing huge import would otherwise OOM here.
                // The shared queue holds only a preview and picks the wrong batch when several run.
                if (errored > 0 && batchId.isNotEmpty()) {
                    out.write("=== Failed URLs (showing up to $RESULT_FILE_ERROR_CAP of $errored) ===\n")
                    var written = 0
                    MassImportStore.forEachError(context, batchId) { url, msg ->
                        if (written < RESULT_FILE_ERROR_CAP) {
                            out.write("$url\n")
                            if (msg.isNotBlank()) out.write("  Error: $msg\n")
                            written++
                        }
                    }
                    if (written == 0) {
                        // Batch predates the on-disk error log; fall back to the meta preview.
                        MassImportStore.loadMeta(context, batchId)?.erroredUrls?.forEach { out.write("$it\n") }
                    }
                    out.write("\n")
                }
            }
            return file
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to write mass import result file" }
            return null
        }
    }

    private fun getImportSources(): List<CatalogueSource> {
        return sourceManager.getAll().filterIsInstance<JsSource>()
    }

    private suspend fun waitForMemoryPressure() {
        val runtime = Runtime.getRuntime()

        fun pressured(): Boolean {
            val maxMem = runtime.maxMemory()
            val usedMem = runtime.totalMemory() - runtime.freeMemory()
            val freeMem = maxMem - usedMem
            val exceedsThreshold = usedMem.toDouble() / maxMem > MEMORY_PRESSURE_THRESHOLD
            val lowFreeMemory = freeMem < MIN_FREE_MEMORY_BYTES
            return exceedsThreshold || lowFreeMemory
        }

        if (!pressured()) return

        memoryPressureMutex.withLock {
            if (!pressured()) return
            var iteration = 0
            while (iteration < MAX_MEMORY_WAIT_ITERATIONS) {
                if (!pressured()) return
                val maxMem = runtime.maxMemory()
                val usedMem = runtime.totalMemory() - runtime.freeMemory()
                val usagePercent = (usedMem.toDouble() / maxMem * 100).toInt()
                logcat(LogPriority.WARN) {
                    "MassImport: Memory pressure $usagePercent%: ${usedMem / 1024 / 1024}MB / " +
                        "${maxMem / 1024 / 1024}MB, waiting ${iteration + 1}/$MAX_MEMORY_WAIT_ITERATIONS..."
                }
                delay(GC_DELAY_MS)
                iteration++
            }
            logcat(LogPriority.WARN) {
                "MassImport: heap still pressured after $MAX_MEMORY_WAIT_ITERATIONS waits; proceeding to avoid deadlock"
            }
        }
    }

    private suspend fun flushPendingToLibrary(pendingIds: MutableList<Long>) {
        val toFlush = synchronized(pendingIds) {
            if (pendingIds.isEmpty()) return
            val copy = pendingIds.toList()
            pendingIds.clear()
            copy
        }
        try {
            getLibraryManga.addToLibraryBulk(toFlush)
            logcat(LogPriority.DEBUG) { "Flushed ${toFlush.size} manga IDs to library" }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to flush ${toFlush.size} IDs to library, falling back" }
            try {
                getLibraryManga.refresh()
            } catch (inner: Exception) {
                logcat(LogPriority.ERROR, inner) { "Even refresh failed" }
            }
        }
    }

    data class ImportResult(
        val added: Int = 0,
        val skipped: Int = 0,
        val errored: Int = 0,
        val erroredUrls: List<String> = emptyList(),
        val errorMessages: Map<String, String> = emptyMap(),
    )

    data class Batch(
        val id: String,
        val urls: List<String>,
        val sourceUrls: List<String> = urls,
        val categoryId: Long,
        val addToLibrary: Boolean,
        val fetchChapters: Boolean,
        val fetchDetails: Boolean = true,
        val status: BatchStatus = BatchStatus.Pending,
        val progress: Int = 0,
        val total: Int = 0,
        val added: Int = 0,
        val skipped: Int = 0,
        val errored: Int = 0,
        val erroredUrls: List<String> = emptyList(),
        val errorMessages: Map<String, String> = emptyMap(),
        val preferredSourceId: Long? = null,
        val excludedHosts: List<String> = emptyList(),
        // System stop (time-limit / process kill), not a user pause: shows up Paused-but-resumable
        // on app start (never auto-resumed).
        val interrupted: Boolean = false,
    )

    enum class BatchStatus {
        Pending,
        Running,
        Completed,
        Cancelled,
        Paused,
    }

    companion object {
        private const val TAG = "MassImportJob"
        const val KEY_URLS = "urls"
        const val KEY_URLS_FILE = "urlsFile"
        const val KEY_RAW_TEXT_FILE = "rawTextFile"

        // Both file keys predate record staging. Absent means the legacy split/count rules;
        // restaged persisted lists always set this to true, regardless of which file key is used.
        const val KEY_TOKEN_RECORDS = "tokenRecords"
        const val KEY_CATEGORY_ID = "categoryId"
        const val KEY_ADD_TO_LIBRARY = "addToLibrary"
        const val KEY_FETCH_DETAILS = "fetchDetails"
        const val KEY_FETCH_CHAPTERS = "fetchChapters"
        const val KEY_BATCH_ID = "batchId"
        const val KEY_EXCLUDED_HOSTS = "excludedHosts"
        const val KEY_PREFERRED_SOURCE_ID = "preferredSourceId"

        // Resume cursor: how many leading URLs to skip because they were already done
        // before the pause.
        const val KEY_RESUME_OFFSET = "resumeOffset"
        const val KEY_IS_RESUME = "isResume"

        // Number of URLs retained in the live queue for display; full list stays on disk.
        private const val URL_PREVIEW_LIMIT = 100

        // Delay before a system-stopped worker re-runs in the background. Long enough to let the
        // 6h foreground budget free up; short enough to resume promptly once it does.
        private const val BACKGROUND_RESUME_DELAY_MIN = 20L

        // Max times the worker re-tries when the foreground start is refused before it parks the
        // batch instead of looping. Stops a job that can never start a foreground service (denied
        // at cold start) from re-running every launch and jamming splash.
        private const val MAX_FOREGROUND_START_RETRIES = 3

        private val globalLastNotifyTime = AtomicLong(0L)

        private val _sharedQueue = MutableStateFlow<List<Batch>>(emptyList())
        val sharedQueue = _sharedQueue.asStateFlow()

        private val persistScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob(),
        )

        // Meta saves must land on disk in submission order, or a progress save (Running) racing
        // a pause save restores the wrong status after restart. Single lane = FIFO.
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val metaPersistScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1) + kotlinx.coroutines.SupervisorJob(),
        )

        private val lastMetaWrite = ConcurrentHashMap<String, Long>()
        private const val META_WRITE_THROTTLE_MS = 2000L

        // Live error lists of running workers, so mid-run copy/export sees more than the
        // 10-entry batch preview plus the not-yet-flushed disk log.
        private val liveErroredUrls = ConcurrentHashMap<String, MutableList<String>>()

        // Meta keeps only an error preview - the full error log lives in the store's per-batch
        // errors file, so the json stays small no matter how many URLs fail.
        private const val META_ERROR_PREVIEW = 100

        private fun Batch.toMeta() = MassImportStore.PersistedMeta(
            id = id,
            status = status.name,
            progress = progress,
            total = total,
            added = added,
            skipped = skipped,
            errored = errored,
            erroredUrls = erroredUrls.take(META_ERROR_PREVIEW),
            errorMessages = erroredUrls.take(META_ERROR_PREVIEW)
                .mapNotNull { url -> errorMessages[url]?.let { url to it } }
                .toMap(),
            categoryId = categoryId,
            addToLibrary = addToLibrary,
            fetchDetails = fetchDetails,
            fetchChapters = fetchChapters,
            preferredSourceId = preferredSourceId,
            excludedHosts = excludedHosts,
            interrupted = interrupted,
        )

        private fun MassImportStore.PersistedMeta.toBatch(urls: List<String>): Batch {
            val parsedStatus = runCatching { BatchStatus.valueOf(status) }.getOrDefault(BatchStatus.Pending)
            return Batch(
                id = id,
                urls = urls.take(100),
                // Preview only; full list stays on disk (see start()).
                sourceUrls = urls.take(100),
                categoryId = categoryId,
                addToLibrary = addToLibrary,
                fetchChapters = fetchChapters,
                fetchDetails = fetchDetails,
                status = parsedStatus,
                progress = progress,
                total = total,
                added = added,
                skipped = skipped,
                errored = errored,
                erroredUrls = erroredUrls,
                errorMessages = errorMessages,
                preferredSourceId = preferredSourceId,
                excludedHosts = excludedHosts,
                interrupted = interrupted,
            )
        }

        private fun persistMeta(context: Context, batchId: String, force: Boolean = true) {
            if (batchId.isEmpty()) return
            if (!force) {
                val now = System.currentTimeMillis()
                val last = lastMetaWrite[batchId] ?: 0L
                if (now - last < META_WRITE_THROTTLE_MS) return
                lastMetaWrite[batchId] = now
            } else {
                lastMetaWrite[batchId] = System.currentTimeMillis()
            }
            val meta = _sharedQueue.value.find { it.id == batchId }?.toMeta() ?: return
            val appContext = context.applicationContext
            metaPersistScope.launch { MassImportStore.saveMeta(appContext, meta) }
        }

        internal enum class InputFormat {
            RawText,
            LegacyWorkFile,
            Records,
        }

        internal fun workerFileFormat(tokenRecords: Boolean): InputFormat =
            if (tokenRecords) InputFormat.Records else InputFormat.LegacyWorkFile

        internal fun isResumeRequest(explicit: Boolean, resumeOffset: Int, persistedProgress: Int): Boolean =
            explicit || resumeOffset > 0 || persistedProgress > 0

        // No per-record historical identity is stored: this is a bounded estimate, not an exact
        // union. Preserve the old counted-tail behavior while preventing pure replay inflation.
        internal fun importErrorCount(saved: Int, counted: Int, replayed: Int, total: Int): Int =
            (maxOf(saved, replayed).coerceAtLeast(0).toLong() + counted.coerceAtLeast(0))
                .coerceAtMost(total.coerceAtLeast(0).toLong()).toInt()

        internal fun inputRecords(lines: Sequence<String>, format: InputFormat): Sequence<String> = when (format) {
            InputFormat.RawText -> lines.flatMap { MassImport.urlTokens(it).asSequence() }
            InputFormat.LegacyWorkFile -> lines.flatMap { MassImport.legacyTokenizeLine(it).asSequence() }
            InputFormat.Records -> MassImportStore.records(lines)
        }

        internal data class StagedRecords(val total: Int, val preview: List<String>)

        internal data class WorkerRecords(val file: File, val total: Int)

        // Only this new name denotes closed, complete Records. Historical .txt cache files may
        // contain raw/legacy input, and a .part left by process death never authorizes recovery.
        private fun batchRecordFile(context: Context, batchId: String) =
            File(context.cacheDir, "mass_import_$batchId.records")

        private fun partialRecordFile(file: File) = File(file.parentFile, "${file.name}.part")

        private fun checkStagingOwner(context: Context, batchId: String) {
            if (_sharedQueue.value.none { it.id == batchId && it.status != BatchStatus.Cancelled }) {
                deleteStagedFiles(context, batchId)
                throw CancellationException("Mass-import staging owner was cancelled or removed")
            }
        }

        private fun summarizeRecords(records: Sequence<String>): StagedRecords {
            val preview = ArrayList<String>(URL_PREVIEW_LIMIT)
            val total = records.onEach { if (preview.size < URL_PREVIEW_LIMIT) preview.add(it) }.count()
            return StagedRecords(total, preview)
        }

        /** Count exactly the work units the worker will emit, including old invalid/skipped fields. */
        internal fun prepareWorkerFile(input: Data, checkActive: () -> Unit = {}): WorkerRecords {
            val path = requireNotNull(input.getString(KEY_URLS_FILE) ?: input.getString(KEY_RAW_TEXT_FILE))
            val source = File(path)
            val format = workerFileFormat(input.getBoolean(KEY_TOKEN_RECORDS, false))
            checkActive()
            if (format == InputFormat.Records) {
                val total = source.bufferedReader().useLines { lines ->
                    MassImportStore.records(lines.onEach { checkActive() }).count()
                }
                return WorkerRecords(source, total)
            }
            val records = File(source.parentFile, "${source.name}.tokens")
            val staged = source.bufferedReader().useLines { lines ->
                stageRecordFile(records, lines, format, checkActive)
            }
            return WorkerRecords(records, staged.total)
        }

        // Cold, O(1)-memory record reader; never apply paste extraction to a stored token again.
        internal fun recordFileFlow(file: File): Flow<String> = flow {
            file.bufferedReader().useLines { lines ->
                for (record in MassImportStore.records(lines)) emit(record)
            }
        }

        /** One decoding pass; every downstream reader sees records, never the authored raw input. */
        internal fun stageRecordFile(
            file: File,
            lines: Sequence<String>,
            format: InputFormat,
            checkActive: () -> Unit = {},
        ): StagedRecords {
            // A concurrent attempt must never rename or delete a different writer's scratch.
            val partial = File.createTempFile("${file.name}.", ".part", requireNotNull(file.absoluteFile.parentFile))
            try {
                val staged = partial.bufferedWriter().use { writer ->
                    summarizeRecords(
                        inputRecords(lines.onEach { checkActive() }, format).onEach { record ->
                            checkActive()
                            writer.write(record)
                            writer.newLine()
                        },
                    )
                }
                checkActive()
                check(partial.renameTo(file)) { "Could not publish complete mass-import records" }
                return staged
            } catch (e: Exception) {
                runCatching { partial.delete() }
                throw e
            }
        }

        private fun persistRecordFile(
            context: Context,
            batchId: String,
            file: File,
            staged: StagedRecords,
            checkActive: () -> Unit,
        ) {
            checkStagingOwner(context, batchId)
            // A complete local stage already owns the whole input, even if SAF is unavailable.
            // Publish its count/preview before the checked copy so a paused raw/file batch is
            // discoverable from metadata and never needs its preview treated as the full list.
            _sharedQueue.update { list ->
                list.map {
                    if (it.id == batchId) {
                        it.copy(total = staged.total, urls = staged.preview, sourceUrls = staged.preview)
                    } else {
                        it
                    }
                }
            }
            persistMeta(context, batchId, force = true)
            checkActive()
            // Read only records here, including when the file came from host split or retry.
            val saved = file.bufferedReader().useLines { lines ->
                MassImportStore.saveUrlsStreaming(
                    context,
                    batchId,
                    MassImportStore.records(lines).onEach { checkActive() },
                )
            }
            checkActive()
            checkStagingOwner(context, batchId)
            check(saved == staged.total) { "Could not persist all mass-import records" }
        }

        private fun markStagingInterrupted(context: Context, batchId: String) {
            _sharedQueue.update { list ->
                list.map {
                    if (it.id == batchId && it.status != BatchStatus.Cancelled) {
                        it.copy(status = BatchStatus.Paused, interrupted = true)
                    } else {
                        it
                    }
                }
            }
            persistMeta(context, batchId, force = true)
        }

        fun restoreActiveJobsFromWorkManager(context: Context) {
            val workInfos = runCatching {
                context.workManager.getWorkInfosByTag(TAG).get()
            }.getOrDefault(emptyList())

            val wmStateById = HashMap<String, WorkInfo.State>()
            for (info in workInfos) {
                val id = info.tags.firstOrNull { it.startsWith("batch_") }?.removePrefix("batch_") ?: continue
                wmStateById[id] = info.state
            }

            val persisted = MassImportStore.loadAll(context)

            // IDs of restored, unfinished batches whose live WorkManager entry must be cancelled so
            // it cannot resume on its own during this cold start.
            val toCancel = mutableSetOf<String>()

            _sharedQueue.update { current ->
                val existingIds = current.map { it.id }.toMutableSet()
                val additions = mutableListOf<Batch>()

                for (meta in persisted) {
                    if (meta.id in existingIds) continue
                    // Preview only; the full list could be millions of lines per batch.
                    val urls = MassImportStore.loadUrlsPreview(context, meta.id, URL_PREVIEW_LIMIT)
                    var batch = meta.toBatch(urls)
                    val terminal = batch.status == BatchStatus.Completed || batch.status == BatchStatus.Cancelled
                    if (!terminal) {
                        // Never auto-resume on app start: an unfinished batch comes back Paused so
                        // the user resumes it explicitly. interrupted = true marks it resumable
                        // (system stop, not a user pause) without re-enqueueing a worker here.
                        val finishedAll = batch.total > 0 && batch.progress >= batch.total
                        if (!finishedAll) toCancel += meta.id
                        batch = batch.copy(
                            status = if (finishedAll) BatchStatus.Completed else BatchStatus.Paused,
                            interrupted = if (finishedAll) batch.interrupted else true,
                        )
                    }
                    additions += batch
                    existingIds += meta.id
                }

                for ((id, state) in wmStateById) {
                    if (id in existingIds) continue
                    if (state == WorkInfo.State.SUCCEEDED ||
                        state == WorkInfo.State.FAILED ||
                        state == WorkInfo.State.CANCELLED
                    ) {
                        continue
                    }
                    // Live worker with no persisted meta: park it Paused too and cancel it.
                    toCancel += id
                    additions += Batch(
                        id = id,
                        urls = emptyList(),
                        categoryId = 0L,
                        addToLibrary = true,
                        fetchChapters = false,
                        status = BatchStatus.Paused,
                        interrupted = true,
                    )
                    existingIds += id
                }

                current + additions
            }

            // Stop any worker WorkManager rescheduled after process death. doWork bails on a Paused
            // status, but cancelling removes the WorkSpec so it can't fire during splash at all.
            for (id in toCancel) {
                context.workManager.cancelUniqueWork("${TAG}_$id")
            }
            toCancel.forEach { persistMeta(context, it, force = true) }
        }

        fun isRunning(context: Context): Boolean {
            val workInfos = context.workManager.getWorkInfosByTag(TAG).get()
            return workInfos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        }

        private fun enqueueBatchWorker(
            context: Context,
            batchId: String,
            payload: List<Pair<String, Any?>>,
            policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
            initialDelayMinutes: Long = 0,
        ) {
            val workRequest = OneTimeWorkRequestBuilder<MassImportJob>()
                .addTag(TAG)
                .addTag("batch_$batchId")
                // Deliberately NOT expedited: an expedited job runs as an exempted foreground job
                // immediately, and WorkManager persists that flag. After a process kill the system
                // re-runs it during the next cold start, where the SystemJobService bind times out
                // under splash contention and JobScheduler flags the app buggy ("Exempted app
                // considered buggy"). Normal deferrable work still promotes to foreground via
                // setForeground() inside doWork (same as the downloader) without the boot-time
                // exempted scheduling.
                // Foreground-budget exhaustion returns Result.retry(); back off so the worker
                // periodically re-attempts and auto-resumes once the rolling 24h window frees.
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
                .apply { if (initialDelayMinutes > 0) setInitialDelay(initialDelayMinutes, TimeUnit.MINUTES) }
                .setInputData(workDataOf(*payload.toTypedArray()))
                .build()
            context.workManager.enqueueUniqueWork(
                "${TAG}_$batchId",
                policy,
                workRequest,
            )
        }

        fun start(
            context: Context,
            urls: List<String>,
            categoryId: Long = 0L,
            addToLibrary: Boolean = true,
            fetchDetails: Boolean = true,
            fetchChapters: Boolean = false,
            excludedHosts: List<String> = emptyList(),
            rawText: String? = null,
            preferredSourceId: Long? = null,
        ) {
            val batchId = java.util.UUID.randomUUID().toString()
            // WorkManager Data throws past ~10KB; the byte threshold must stay well under it.
            val offloadToFile = rawText != null || urls.size > 50 ||
                urls.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() + 4 } > 8_000
            val sourceUrls = if (rawText != null) emptyList() else urls
            val batchUrlsForQueue = when {
                rawText != null -> emptyList()
                offloadToFile -> sourceUrls.take(URL_PREVIEW_LIMIT)
                else -> urls
            }
            val batchTotal = if (rawText != null) 0 else sourceUrls.size
            val normalizedExcludedHosts = excludedHosts
                .map { it.trim().lowercase().removePrefix("www.") }
                .filter { it.isNotBlank() }
            val batch = Batch(
                id = batchId,
                urls = batchUrlsForQueue,
                // Preview only; the full list lives on disk (MassImportStore) and would
                // otherwise pin megabytes per batch forever.
                sourceUrls = batchUrlsForQueue,
                categoryId = categoryId,
                addToLibrary = addToLibrary,
                fetchChapters = fetchChapters,
                fetchDetails = fetchDetails,
                total = batchTotal,
                preferredSourceId = preferredSourceId,
                excludedHosts = normalizedExcludedHosts,
            )

            _sharedQueue.update { it + batch }

            val appContext = context.applicationContext
            persistMeta(context, batchId, force = true)

            val payload = mutableListOf<Pair<String, Any?>>(
                KEY_CATEGORY_ID to categoryId,
                KEY_ADD_TO_LIBRARY to addToLibrary,
                KEY_FETCH_DETAILS to fetchDetails,
                KEY_FETCH_CHAPTERS to fetchChapters,
                KEY_BATCH_ID to batchId,
            )
            if (excludedHosts.isNotEmpty()) {
                val normalized = excludedHosts.map { it.trim().lowercase().removePrefix("www.") }
                payload += KEY_EXCLUDED_HOSTS to normalized.joinToString(",")
            }
            if (preferredSourceId != null) {
                payload += KEY_PREFERRED_SOURCE_ID to preferredSourceId
            }

            if (offloadToFile) {
                val cacheFile = batchRecordFile(appContext, batchId)
                // New file inputs are converted to records once before enqueue. The worker receives
                // KEY_URLS_FILE for both raw paste and URL lists, so it never scans a token again.
                payload += KEY_URLS_FILE to cacheFile.absolutePath
                payload += KEY_TOKEN_RECORDS to true
                persistScope.launch {
                    try {
                        val stagingContext = currentCoroutineContext()
                        val checkActive = { stagingContext.ensureActive() }
                        val staged = if (rawText != null) {
                            stageRecordFile(
                                cacheFile,
                                rawText.lineSequence(),
                                InputFormat.RawText,
                                checkActive,
                            )
                        } else {
                            stageRecordFile(
                                cacheFile,
                                urls.asSequence(),
                                InputFormat.Records,
                                checkActive,
                            )
                        }
                        persistRecordFile(appContext, batchId, cacheFile, staged, checkActive)
                        enqueueBatchWorker(appContext, batchId, payload)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) { "MassImport: failed to stage urls file for $batchId" }
                        markStagingInterrupted(appContext, batchId)
                    }
                }
            } else {
                payload += KEY_URLS to urls.toTypedArray()
                persistScope.launch {
                    MassImportStore.saveUrls(appContext, batchId, sourceUrls)
                    enqueueBatchWorker(appContext, batchId, payload)
                }
            }
        }

        // Import raw picked-file text, or record files produced by splitting/retry. Never
        // materialized as one String; only raw input goes through the paste extractor.
        fun startFromFile(
            context: Context,
            urlsFile: File,
            categoryId: Long = 0L,
            addToLibrary: Boolean = true,
            fetchDetails: Boolean = true,
            fetchChapters: Boolean = false,
            excludedHosts: List<String> = emptyList(),
            preferredSourceId: Long? = null,
            preTokenized: Boolean = false,
        ) {
            if (!urlsFile.exists()) return
            val batchId = java.util.UUID.randomUUID().toString()
            val normalizedExcludedHosts = excludedHosts
                .map { it.trim().lowercase().removePrefix("www.") }
                .filter { it.isNotBlank() }

            val appContext = context.applicationContext

            val batch = Batch(
                id = batchId,
                urls = emptyList(),
                sourceUrls = emptyList(),
                categoryId = categoryId,
                addToLibrary = addToLibrary,
                fetchChapters = fetchChapters,
                fetchDetails = fetchDetails,
                total = 0,
                preferredSourceId = preferredSourceId,
                excludedHosts = normalizedExcludedHosts,
            )
            _sharedQueue.update { it + batch }

            // Extract raw picked-file text once. Host-split parts and retries pass records and are
            // copied verbatim. Store persistence finishes before WorkManager can consume them.
            persistScope.launch {
                val recordFile = batchRecordFile(appContext, batchId)
                try {
                    val stagingContext = currentCoroutineContext()
                    val checkActive = { stagingContext.ensureActive() }
                    val format = if (preTokenized) InputFormat.Records else InputFormat.RawText
                    val staged = urlsFile.bufferedReader().useLines { lines ->
                        stageRecordFile(recordFile, lines, format, checkActive)
                    }
                    // The closed Records stage now owns the complete input. Retain that owner,
                    // not an unreferenced picked/retry temp, if the subsequent SAF copy fails.
                    urlsFile.delete()
                    persistRecordFile(appContext, batchId, recordFile, staged, checkActive)

                    val payload = mutableListOf<Pair<String, Any?>>(
                        KEY_CATEGORY_ID to categoryId,
                        KEY_ADD_TO_LIBRARY to addToLibrary,
                        KEY_FETCH_DETAILS to fetchDetails,
                        KEY_FETCH_CHAPTERS to fetchChapters,
                        KEY_BATCH_ID to batchId,
                        KEY_URLS_FILE to recordFile.absolutePath,
                        KEY_TOKEN_RECORDS to true,
                    )
                    if (normalizedExcludedHosts.isNotEmpty()) {
                        payload += KEY_EXCLUDED_HOSTS to normalizedExcludedHosts.joinToString(",")
                    }
                    if (preferredSourceId != null) {
                        payload += KEY_PREFERRED_SOURCE_ID to preferredSourceId
                    }
                    enqueueBatchWorker(appContext, batchId, payload)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "MassImport: failed to stage picked file for $batchId" }
                    markStagingInterrupted(appContext, batchId)
                }
            }
        }

        /**
         * Split [source] into one file per URL host and start a separate batch for each. Streamed
         * with a bounded LRU of open writers (evicted writers reopen in append mode) so a huge
         * multi-host file stays within a fixed file-descriptor and memory budget. Hosts beyond
         * [MAX_DOMAIN_FILES] and host-less lines spill into a single overflow batch. [source] is
         * consumed once split; on any split failure it falls back to a single batch.
         */
        fun startFromFileSplitByHost(
            context: Context,
            source: File,
            categoryId: Long = 0L,
            addToLibrary: Boolean = true,
            fetchDetails: Boolean = true,
            fetchChapters: Boolean = false,
            excludedHosts: List<String> = emptyList(),
            preferredSourceId: Long? = null,
        ) {
            if (!source.exists()) return
            val appContext = context.applicationContext
            persistScope.launch {
                val splitContext = currentCoroutineContext()
                val parts = try {
                    splitFileByHost(appContext.cacheDir, source) { splitContext.ensureActive() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Mass import: host split failed; importing as one batch" }
                    listOf(source)
                }
                parts.forEach { part ->
                    startFromFile(
                        context = appContext,
                        urlsFile = part,
                        categoryId = categoryId,
                        addToLibrary = addToLibrary,
                        fetchDetails = fetchDetails,
                        fetchChapters = fetchChapters,
                        excludedHosts = excludedHosts,
                        preferredSourceId = preferredSourceId,
                        preTokenized = part !== source,
                    )
                }
            }
        }

        private fun splitHostKey(line: String): String? =
            runCatching { URI(line).host?.lowercase()?.removePrefix("www.") }.getOrNull()?.takeIf { it.isNotBlank() }

        /**
         * Group [source]'s lines into per-host cache files. Bounded FD/memory: at most
         * [MAX_OPEN_DOMAIN_WRITERS] writers stay open (access-ordered LRU, reopened in append mode
         * when a host recurs), and at most [MAX_DOMAIN_FILES] host files are created before the
         * remainder (and host-less lines) go to one overflow file. Deletes [source] when done.
         */
        internal fun splitFileByHost(dir: File, source: File, checkActive: () -> Unit = {}): List<File> {
            val stamp = System.nanoTime()
            val hostFiles = LinkedHashMap<String, File>()
            var overflow: File? = null
            var overflowWriter: java.io.BufferedWriter? = null

            val open = LinkedHashMap<String, java.io.BufferedWriter>(16, 0.75f, true)

            fun overflowWriter(): java.io.BufferedWriter {
                overflowWriter?.let { return it }
                val f = File(dir, "mass_import_split_${stamp}_overflow.txt")
                overflow = f
                return f.bufferedWriter().also { overflowWriter = it }
            }

            fun writerFor(host: String): java.io.BufferedWriter {
                open[host]?.let { return it }
                if (open.size >= MAX_OPEN_DOMAIN_WRITERS) {
                    val eldest = open.entries.iterator()
                    val writer = eldest.next().value
                    eldest.remove()
                    writer.close() // A failed flush must not authorize deleting the raw input.
                }
                val existing = hostFiles[host]
                val target: File
                val append: Boolean
                if (existing != null) {
                    target = existing
                    append = true
                } else {
                    if (hostFiles.size >= MAX_DOMAIN_FILES) return overflowWriter()
                    target = File(dir, "mass_import_split_${stamp}_${hostFiles.size}.txt")
                    hostFiles[host] = target
                    append = false
                }
                return java.io.BufferedWriter(java.io.FileWriter(target, append)).also { open[host] = it }
            }

            fun closeWriters() {
                var failure: Exception? = null
                (open.values.toList() + listOfNotNull(overflowWriter)).forEach { writer ->
                    try {
                        writer.close()
                    } catch (e: Exception) {
                        if (failure == null) failure = e else failure?.addSuppressed(e)
                    }
                }
                open.clear()
                overflowWriter = null
                failure?.let { throw it }
            }

            try {
                source.bufferedReader().useLines { lines ->
                    for (raw in lines) {
                        checkActive()
                        // Tokenize first so multi-URL lines route per-host instead of failing URI
                        // parse and spilling to overflow.
                        for (line in MassImport.urlTokens(raw)) {
                            checkActive()
                            val host = splitHostKey(line)
                            val writer = if (host == null) overflowWriter() else writerFor(host)
                            writer.write(line)
                            writer.write("\n")
                        }
                    }
                }
                closeWriters()
                checkActive()
            } catch (e: Exception) {
                runCatching { closeWriters() }.onFailure { e.addSuppressed(it) }
                // Keep the raw input available for fallback/retry; do not leak partial split files.
                (hostFiles.values + listOfNotNull(overflow)).forEach { runCatching { it.delete() } }
                throw e
            }

            runCatching { source.delete() }
            return ArrayList<File>(hostFiles.values).apply { overflow?.let { add(it) } }
        }

        fun stop(context: Context) {
            context.workManager.cancelAllWorkByTag(TAG)
            val affected = _sharedQueue.value
                .filter {
                    it.status == BatchStatus.Pending ||
                        it.status == BatchStatus.Running ||
                        it.status == BatchStatus.Paused
                }
                .map { it.id }
            _sharedQueue.update { list ->
                list.map {
                    if (it.status == BatchStatus.Pending ||
                        it.status == BatchStatus.Running ||
                        it.status == BatchStatus.Paused
                    ) {
                        it.copy(status = BatchStatus.Cancelled)
                    } else {
                        it
                    }
                }
            }
            affected.forEach { persistMeta(context, it, force = true) }
            val appContext = context.applicationContext
            persistScope.launch { affected.forEach { deleteStagedFiles(appContext, it) } }
        }

        fun cancelBatch(context: Context, batchId: String) {
            val appContext = context.applicationContext
            context.workManager.cancelUniqueWork("${TAG}_$batchId")
            // No live worker = no finally-block cleanup; delete the staged file off the main
            // thread. Safe alongside a worker mid-cancel - an open reader survives the unlink.
            _sharedQueue.update { list ->
                list.map {
                    @Suppress("ktlint:standard:max-line-length")
                    if (it.id == batchId &&
                        (
                            it.status == BatchStatus.Pending || it.status == BatchStatus.Running ||
                                it.status == BatchStatus.Paused
                            )
                    ) {
                        it.copy(status = BatchStatus.Cancelled)
                    } else {
                        it
                    }
                }
            }
            persistMeta(context, batchId, force = true)
            persistScope.launch { deleteStagedFiles(appContext, batchId) }
        }

        fun pauseBatch(context: Context, batchId: String) {
            _sharedQueue.update { list ->
                list.map {
                    if (it.id == batchId && (it.status == BatchStatus.Pending || it.status == BatchStatus.Running)) {
                        // User pause: clear interrupted so it is NOT auto-resumed on app start.
                        it.copy(status = BatchStatus.Paused, interrupted = false)
                    } else {
                        it
                    }
                }
            }
            persistMeta(context, batchId, force = true)
            // Stop the worker rather than letting it idle-poll: a parked foreground worker
            // burns the Android 15 dataSync time budget (6h/day). Resume re-enqueues.
            context.workManager.cancelUniqueWork("${TAG}_$batchId")
        }

        fun resumeBatch(context: Context, batchId: String, initialDelayMinutes: Long = 0) {
            var wasPaused = false
            _sharedQueue.update { list ->
                list.map {
                    if (it.id == batchId && it.status == BatchStatus.Paused) {
                        wasPaused = true
                        it.copy(status = BatchStatus.Running, interrupted = false)
                    } else {
                        it
                    }
                }
            }
            // Resume must also recover a batch that already reads Running but has no worker actually
            // executing: a background-resume worker lost to process death, or an abortResume race,
            // leaves the status Running with nothing running. The old "only act on Paused" guard
            // made Resume a silent no-op in that state ("resume sometimes does nothing").
            val status = _sharedQueue.value.find { it.id == batchId }?.status ?: return
            if (status != BatchStatus.Running) return
            if (wasPaused) persistMeta(context, batchId, force = true)
            // wasPaused (Paused -> Running just now): pause cancelled the worker, but WorkManager
            // reports the cancellation asynchronously, so a stale entry can still read RUNNING for a
            // moment; force a fresh worker (REPLACE swaps any zombie). Already-Running recovery:
            // require no active worker so we DON'T cancel a genuinely live worker (REPLACE would make
            // it reschedule itself, looping) - enqueue only when nothing is actually executing.
            reenqueueIfNoWorker(
                context,
                batchId,
                initialDelayMinutes = initialDelayMinutes,
                requireNoActiveWorker = !wasPaused,
            )
        }

        // Enqueue a fresh worker for an existing batch, reconstructing input from the persisted
        // store, unless a worker is already running/enqueued for it. initialDelayMinutes > 0 lets
        // a dying worker schedule its own background resume; requireNoActiveWorker = false skips
        // the active-worker guard (the caller IS the soon-dead worker).
        private fun reenqueueIfNoWorker(
            context: Context,
            batchId: String,
            initialDelayMinutes: Long = 0,
            requireNoActiveWorker: Boolean = true,
        ) {
            if (batchId.isEmpty()) return
            val appContext = context.applicationContext
            persistScope.launch {
                if (requireNoActiveWorker) {
                    val active = runCatching {
                        appContext.workManager.getWorkInfosByTag("batch_$batchId").get()
                    }.getOrDefault(emptyList()).any {
                        it.state == WorkInfo.State.RUNNING ||
                            it.state == WorkInfo.State.ENQUEUED ||
                            it.state == WorkInfo.State.BLOCKED
                    }
                    if (active) return@launch
                }

                // Resume already flipped the status to Running; if we can't actually start a
                // worker, revert so the batch doesn't sit "Running" with nothing executing.
                fun abortResume(reason: String) {
                    logcat(LogPriority.WARN) { "MassImport: cannot resume $batchId: $reason" }
                    _sharedQueue.update { list ->
                        list.map {
                            if (it.id == batchId && it.status == BatchStatus.Running) {
                                it.copy(status = BatchStatus.Paused)
                            } else {
                                it
                            }
                        }
                    }
                    persistMeta(appContext, batchId, force = true)
                }

                val batch = _sharedQueue.value.find { it.id == batchId }
                    ?: MassImportStore.loadMeta(appContext, batchId)
                        ?.toBatch(emptyList())
                    ?: return@launch abortResume("no batch state")
                val cacheFile = batchRecordFile(appContext, batchId)
                // Never open a writer onto the last complete input. It may be the only full copy
                // after a failed SAF write, while the store is missing or exposes a stale prefix.
                val resumeContext = currentCoroutineContext()
                val checkActive = { resumeContext.ensureActive() }
                fun readCompleteRecords() = cacheFile.bufferedReader().useLines { lines ->
                    summarizeRecords(MassImportStore.records(lines.onEach { checkActive() }))
                }
                val staged = runCatching {
                    checkActive()
                    val records = if (cacheFile.isFile) {
                        readCompleteRecords()
                    } else {
                        MassImportStore.withUrlsReader(appContext, batchId) { reader ->
                            checkActive()
                            // Another attempt may have completed while we waited for the Store writer.
                            if (cacheFile.isFile) {
                                readCompleteRecords()
                            } else {
                                reader?.let {
                                    stageRecordFile(cacheFile, it.lineSequence(), InputFormat.Records, checkActive)
                                }
                            }
                        }
                    } ?: return@runCatching false
                    if (records.total == 0) return@runCatching false
                    // Keep the same checked persistence gate as initial staging. A failed retry
                    // parks the batch but does not delete the complete Records recovery owner.
                    persistRecordFile(appContext, batchId, cacheFile, records, checkActive)
                    true
                }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
                if (!staged) {
                    runCatching { partialRecordFile(cacheFile).delete() }
                    return@launch abortResume("no complete input or could not persist records")
                }

                // Restart a bit before the saved progress, not exactly at it: URLs finish out
                // of order and the interleave buffer holds some back, so a few just past the
                // saved count may still be unfinished. Re-doing that overlap is cheap (already
                // imported ones skip instantly); skipping it could drop a URL.
                val resumeOffset = (batch.progress - (MAX_LOOKAHEAD + MAX_CONCURRENCY)).coerceAtLeast(0)
                val payload = mutableListOf<Pair<String, Any?>>(
                    KEY_CATEGORY_ID to batch.categoryId,
                    KEY_ADD_TO_LIBRARY to batch.addToLibrary,
                    KEY_FETCH_DETAILS to batch.fetchDetails,
                    KEY_FETCH_CHAPTERS to batch.fetchChapters,
                    KEY_BATCH_ID to batchId,
                    KEY_URLS_FILE to cacheFile.absolutePath,
                    KEY_RESUME_OFFSET to resumeOffset,
                    KEY_IS_RESUME to true,
                    KEY_TOKEN_RECORDS to true,
                )
                if (batch.excludedHosts.isNotEmpty()) {
                    payload += KEY_EXCLUDED_HOSTS to batch.excludedHosts.joinToString(",")
                }
                batch.preferredSourceId?.let { payload += KEY_PREFERRED_SOURCE_ID to it }

                // REPLACE: any stale/zombie entry for this batch is swapped for a worker that runs now.
                enqueueBatchWorker(appContext, batchId, payload, ExistingWorkPolicy.REPLACE, initialDelayMinutes)
            }
        }

        fun pauseAll(context: Context) {
            val affected = _sharedQueue.value
                .filter { it.status == BatchStatus.Pending || it.status == BatchStatus.Running }
                .map { it.id }
            _sharedQueue.update { list ->
                list.map {
                    if (it.status == BatchStatus.Pending || it.status == BatchStatus.Running) {
                        // User pause: clear interrupted so it is NOT auto-resumed on app start.
                        it.copy(status = BatchStatus.Paused, interrupted = false)
                    } else {
                        it
                    }
                }
            }
            affected.forEach {
                persistMeta(context, it, force = true)
                // See pauseBatch: don't keep workers parked on the foreground time budget.
                context.workManager.cancelUniqueWork("${TAG}_$it")
            }
        }

        fun resumeAll(context: Context) {
            // Paused batches flip to Running and force a fresh worker. Batches already reading
            // Running but with no live worker (lost background-resume / abort race) are recovered
            // too, but only if nothing is actually executing - otherwise we'd cancel a live worker.
            val pausedIds = _sharedQueue.value.filter { it.status == BatchStatus.Paused }.map { it.id }
            val runningIds = _sharedQueue.value.filter { it.status == BatchStatus.Running }.map { it.id }
            _sharedQueue.update { list ->
                list.map {
                    if (it.status == BatchStatus.Paused) {
                        it.copy(status = BatchStatus.Running, interrupted = false)
                    } else {
                        it
                    }
                }
            }
            pausedIds.forEach {
                persistMeta(context, it, force = true)
                // See resumeBatch: pauseAll's worker cancellations report asynchronously, so force
                // a fresh worker instead of skipping on a stale "active" reading.
                reenqueueIfNoWorker(context, it, requireNoActiveWorker = false)
            }
            runningIds.forEach {
                reenqueueIfNoWorker(context, it, requireNoActiveWorker = true)
            }
        }

        fun removeBatch(context: Context, batchId: String) {
            val appContext = context.applicationContext
            context.workManager.cancelUniqueWork("${TAG}_$batchId")
            // Drop from the live queue immediately (in-memory only), then delete the on-disk
            // batch off the main thread: MassImportStore.delete does several SAF round-trips
            // under a global lock, which would ANR if run on the UI thread.
            _sharedQueue.update { list -> list.filter { it.id != batchId } }
            persistScope.launch { deleteBatchFiles(appContext, batchId) }
        }

        fun clearCompleted(context: Context, onlyWithoutErrors: Boolean = false) {
            val appContext = context.applicationContext
            val doneIds = _sharedQueue.value
                .filter { it.status == BatchStatus.Completed || it.status == BatchStatus.Cancelled }
                .filter { !onlyWithoutErrors || it.errored == 0 }
                .map { it.id }
            if (doneIds.isEmpty()) return
            // Keep the flow update pure (it may re-run under CAS contention) and never touch
            // disk on the main thread; the per-batch SAF deletes below would ANR with many
            // completed batches (e.g. after a split-by-domain import).
            val doneSet = doneIds.toHashSet()
            _sharedQueue.update { list -> list.filterNot { it.id in doneSet } }
            persistScope.launch { doneIds.forEach { deleteBatchFiles(appContext, it) } }
        }

        private fun deleteStagedFiles(context: Context, batchId: String) {
            val legacy = File(context.cacheDir, "mass_import_$batchId.txt")
            val inputs = listOf(legacy, File("${legacy.path}.tokens"), batchRecordFile(context, batchId))
            for (file in inputs) {
                runCatching { file.delete() }
            }
            // Explicit batch cleanup also owns abandoned attempts, but never a neighboring batch.
            val prefixes = inputs.map { "${it.name}." }
            context.cacheDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".part") && prefixes.any { file.name.startsWith(it) }) {
                    runCatching { file.delete() }
                }
            }
        }

        private fun deleteBatchFiles(context: Context, batchId: String) {
            deleteStagedFiles(context, batchId)
            // Result file (createFileInCacheDir prefers externalCacheDir) would otherwise leak.
            val resultName = "nekori_mass_import_results_${batchId.ifEmpty { "unknown" }}.txt"
            runCatching { File(context.cacheDir, resultName).delete() }
            context.externalCacheDir?.let { runCatching { File(it, resultName).delete() } }
            MassImportStore.delete(context, batchId)
            lastMetaWrite.remove(batchId)
        }

        // From disk: the live queue only retains a preview.
        fun exportBatchUrls(context: Context, batchId: String): String {
            return MassImportStore.loadUrls(context, batchId).joinToString("\n")
        }

        // Stream store -> output without materializing the list; returns lines written.
        fun exportBatchUrlsTo(context: Context, batchId: String, output: java.io.OutputStream): Int {
            var count = 0
            MassImportStore.openUrlsReader(context, batchId)?.use { reader ->
                output.bufferedWriter().use { writer ->
                    reader.lineSequence().forEach { line ->
                        if (line.isNotBlank()) {
                            writer.write(line)
                            writer.write("\n")
                            count++
                        }
                    }
                }
            }
            return count
        }

        // Full errored-url set: persisted error log merged with the live run's tracked list
        // (the in-memory batch list alone is only a 10-entry preview).
        // limit > 0 caps the returned set (and the dedup memory) for bounded callers like clipboard
        // copy. limit <= 0 dedups the whole uncapped log into memory, so only call it that way for
        // batches known small; streaming callers (export/retry) use forEachError.
        fun getErroredUrls(context: Context, batchId: String, limit: Int = 0): List<String> {
            val merged = LinkedHashSet<String>()
            fun room() = limit <= 0 || merged.size < limit
            MassImportStore.forEachError(context, batchId) { url, _ -> if (room()) merged.add(url) }
            liveErroredUrls[batchId]?.let { live -> synchronized(live) { live.toList() } }
                ?.forEach { if (room()) merged.add(it) }
            _sharedQueue.value.find { it.id == batchId }?.erroredUrls?.forEach { if (room()) merged.add(it) }
            if (merged.isEmpty()) {
                // Batches persisted before the error log existed only have the meta preview.
                MassImportStore.loadMeta(context, batchId)?.erroredUrls?.forEach { if (room()) merged.add(it) }
            }
            return merged.toList()
        }

        fun exportBatchErrorsTo(context: Context, batchId: String, output: java.io.OutputStream): Int {
            var count = 0
            output.bufferedWriter().use { writer ->
                // Streamed from disk so a multi-million-failure log never materializes.
                MassImportStore.forEachError(context, batchId) { url, _ ->
                    writer.write(url)
                    writer.write("\n")
                    count++
                }
                if (count == 0) {
                    // Pre-log / in-memory-only batch: fall back to the bounded preview set.
                    getErroredUrls(context, batchId, limit = META_ERROR_PREVIEW).forEach {
                        writer.write(it)
                        writer.write("\n")
                        count++
                    }
                }
            }
            return count
        }

        // onQueued reports the actual re-queued count (deduped errors + unprocessed tail) so the
        // toast can't over-report by summing sets that overlap.
        fun retryFailed(context: Context, batchId: String, onQueued: ((Int) -> Unit)? = null) {
            val appContext = context.applicationContext
            val inMemory = _sharedQueue.value.find { it.id == batchId }
            persistScope.launch {
                val batch = inMemory
                    ?: MassImportStore.loadMeta(appContext, batchId)?.toBatch(emptyList())
                    ?: return@launch

                // A cancelled batch never reached every URL, so re-queue the errored URLs AND the
                // unprocessed tail - not just the errors. A completed batch walked the whole list,
                // so only its errors are retried.
                val includeRemaining = batch.total > 0 && batch.progress < batch.total

                // Stream errors + tail into a temp file so neither a multi-million-failure error
                // log nor the remainder ever materializes in memory; startFromFile streams it to
                // the store and enqueues.
                val tmp = File(appContext.cacheDir, "mass_import_retry_${java.util.UUID.randomUUID()}.txt")
                var wrote = 0
                val retryContext = currentCoroutineContext()
                val ok = runCatching {
                    tmp.bufferedWriter().use { w ->
                        fun emit(url: String) {
                            retryContext.ensureActive()
                            w.write(url)
                            w.newLine()
                            wrote++
                        }
                        if (includeRemaining) {
                            // Single pass emits each URL once (tail overlaps errored URLs otherwise);
                            // only the errored set is held in memory, the tail streams.
                            val errored = HashSet<String>()
                            MassImportStore.forEachError(appContext, batchId) { url, _ ->
                                retryContext.ensureActive()
                                val t = url
                                if (t.isNotEmpty()) errored.add(t)
                            }
                            // Conservative offset (matches resume): processing is out of order, so
                            // re-do the overlap rather than risk dropping an unfinished URL. URLs
                            // already imported skip instantly on the re-run.
                            val offset = (batch.progress - (MAX_LOOKAHEAD + MAX_CONCURRENCY)).coerceAtLeast(0)
                            val reader = MassImportStore.openUrlsReader(appContext, batchId)
                            if (reader != null) {
                                reader.use {
                                    var idx = 0
                                    it.lineSequence().forEach { line ->
                                        retryContext.ensureActive()
                                        val t = line
                                        if (t.isNotBlank()) {
                                            if (idx >= offset || t in errored) emit(t)
                                            idx++
                                        }
                                    }
                                }
                            } else {
                                errored.forEach { emit(it) }
                            }
                            if (wrote == 0) {
                                getErroredUrls(appContext, batchId, limit = META_ERROR_PREVIEW).forEach { emit(it) }
                            }
                        } else {
                            // Completed batch: only errors, streamed (no tail, so no overlap).
                            MassImportStore.forEachError(appContext, batchId) { url, _ ->
                                if (url.isNotBlank()) emit(url)
                            }
                            if (wrote == 0) {
                                // Pre-log / in-memory-only batch: bounded preview fallback.
                                getErroredUrls(appContext, batchId, limit = META_ERROR_PREVIEW).forEach { emit(it) }
                            }
                        }
                    }
                }.onFailure {
                    if (it is CancellationException) {
                        runCatching { tmp.delete() }
                        throw it
                    }
                }.isSuccess
                if (!ok || wrote == 0) {
                    runCatching { tmp.delete() }
                    return@launch
                }
                startFromFile(
                    context = appContext,
                    urlsFile = tmp,
                    categoryId = batch.categoryId,
                    addToLibrary = batch.addToLibrary,
                    fetchDetails = batch.fetchDetails,
                    fetchChapters = batch.fetchChapters,
                    excludedHosts = batch.excludedHosts,
                    preferredSourceId = batch.preferredSourceId,
                    preTokenized = true,
                )
                onQueued?.invoke(wrote)
            }
        }
    }
}
