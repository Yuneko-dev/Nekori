package eu.kanade.tachiyomi.data.download

import android.content.Context
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.awaitInitialized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Cache where we dump the downloads directory from the filesystem. This class is needed because
 * directory checking is expensive and it slows down the app. The cache is invalidated by the time
 * defined in [renewInterval] as we don't have any control over the filesystem and the user can
 * delete the folders at any time without the app noticing.
 */
@SingleIn(AppScope::class)
class DownloadCache(
    private val context: Context,
    private val provider: DownloadProvider,
    private val sourceManager: SourceManager,
    private val storageManager: StorageManager,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val monotonicTimeMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    @Inject
    constructor(
        context: Context,
        provider: DownloadProvider,
        sourceManager: SourceManager,
        storageManager: StorageManager,
        @AppCoroutineScope scope: CoroutineScope,
    ) : this(
        context = context,
        provider = provider,
        sourceManager = sourceManager,
        storageManager = storageManager,
        scope = scope,
        monotonicTimeMillis = { System.nanoTime() / 1_000_000L },
    )

    private val protoBuf = ProtoBuf {
        serializersModule = SerializersModule {
            @Suppress("UNCHECKED_CAST")
            contextual(UniFile::class, UniFileAsStringSerializer(context) as KSerializer<UniFile>)
        }
    }

    private val _changes: Channel<Unit> = Channel(Channel.UNLIMITED)
    val changes = _changes.receiveAsFlow()
        .onStart { emit(Unit) }
        .shareIn(scope, SharingStarted.Lazily, 1)

    /**
     * The interval after which this cache should be invalidated. 1 hour shouldn't cause major
     * issues, as the cache is only used for UI feedback.
     */
    private val renewInterval = 1.hours.inWholeMilliseconds

    /**
     * The last time the cache was refreshed.
     */
    @Volatile
    private var lastRenew = 0L
    private var renewalJob: Job? = null
    private var invalidationJob: Job? = null

    // Guarded by this cache's monitor, independently of successful-scan freshness. Getter feedback
    // must not immediately retry failed work; explicit readiness requests can still retry it.
    // Expiry only admits another getter-driven attempt; it does not schedule a polling timer.
    private var lastFailureAtMillis: Long? = null

    /**
     * Generation of the current cache topology. A scan or disk write from an older generation
     * must never publish after storage invalidation has moved us on.
     */
    @Volatile
    private var generation = 0
    private var rootGeneration = 0

    @Volatile
    private var fullScanRequired = true

    @Volatile
    private var rootRevision = 0L

    @Volatile
    private var scanSuccessGeneration = -1

    private val _isInitializing = MutableStateFlow(false)
    val isInitializing = _isInitializing
        .debounce(1.seconds) // Don't notify if it finishes quickly enough
        .stateIn(scope, SharingStarted.WhileSubscribed(), false)

    private val diskCacheFile: File
        get() = File(context.cacheDir, "dl_index_cache_v3")

    /**
     * A tiny durable invalidation record. The full index remains available as a retry snapshot,
     * but a process restart must not mistake it for a completed scan before the debounced writer
     * has stored the incomplete state.
     */
    private val diskCacheInvalidationFile: File
        get() = File(context.cacheDir, DOWNLOAD_CACHE_INVALIDATION_FILE_NAME)

    private val rootDownloadsDirMutex = Mutex()

    @Volatile
    private var rootDownloadsDir = RootDirectory(storageManager.getDownloadsDirectory(), scanComplete = false)

    /**
     * Reads the persisted index. Anything that resets or rebuilds the cache has to wait for this
     * first: it writes both [rootDownloadsDir] and [lastRenew], so letting it land afterwards would
     * resurrect the state that was just cleared.
     */
    private val diskLoadJob: Job

    init {
        // Attempt to read cache file
        val startGeneration = generation
        diskLoadJob = scope.launch {
            rootDownloadsDirMutex.withLock {
                try {
                    if (diskCacheFile.exists()) {
                        val stored = diskCacheFile.inputStream().use {
                            protoBuf.decodeFromByteArray<RootDirectory>(it.readBytes())
                        }
                        synchronized(this@DownloadCache) {
                            val currentGeneration = generation
                            // Preserve the old snapshot on invalidation/scan failure, but never
                            // let an index read across a generation change become authoritative.
                            val currentRoot = rootDownloadsDir.dir?.uri
                            val sameRoot = currentRoot != null && stored.dir?.uri == currentRoot
                            // A missing field is a legacy index. Older versions could persist
                            // addChapter()'s partial in-memory tree before any full scan, so
                            // absence of the marker cannot prove that this index is complete.
                            stored.scanComplete = stored.scanComplete == true &&
                                sameRoot &&
                                currentGeneration == startGeneration &&
                                !diskCacheInvalidationFile.exists()
                            rootDownloadsDir = stored
                            rootGeneration = currentGeneration
                            rootRevision++
                            fullScanRequired = stored.scanComplete != true
                            if (stored.scanComplete == true) {
                                lastRenew = System.currentTimeMillis()
                                scanSuccessGeneration = currentGeneration
                            }
                        }
                    }
                } catch (e: Throwable) {
                    logcat(LogPriority.ERROR, e) { "Failed to initialize from disk cache" }
                    diskCacheFile.delete()
                }
            }
        }

        storageManager.changes
            .onEach { invalidateCache() }
            .launchIn(scope)

        // Deliberately no listener on the source list. Sources settling during startup is not a
        // change worth re-indexing for: [renewCache] already waits for them before it builds a
        // source map, and a source that is uninstalled later still maps to its download directory
        // through its StubSource. Invalidating on every emission is what made each cold start
        // delete the index and rescan the whole downloads tree.
    }

    /**
     * Returns the ids of the downloaded chapters among the given chapters of one manga.
     *
     * @param chapters the chapters to query, all of the same manga.
     * @param mangaTitle the title of the manga to query.
     * @param sourceId the id of the source of the chapters.
     */
    fun getDownloadedChapterIds(chapters: List<Chapter>, mangaTitle: String, sourceId: Long): Set<Long> {
        renewCache()

        val mangaDir = rootDownloadsDir.sourceDirs[sourceId]?.mangaDirs?.get(provider.getMangaDirName(mangaTitle))
        if (mangaDir == null || mangaDir.chapterDirs.isEmpty()) return emptySet()

        return chapters
            .filter { chapter ->
                provider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
                    .any { it in mangaDir.chapterDirs }
            }
            .mapTo(HashSet()) { it.id }
    }

    /**
     * Returns true if the chapter is downloaded.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param chapterUrl the url of the chapter to query
     * @param mangaTitle the title of the manga to query.
     * @param sourceId the id of the source of the chapter.
     * @param skipCache whether to skip the directory cache and check in the filesystem.
     */
    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        sourceId: Long,
        skipCache: Boolean,
    ): Boolean {
        if (skipCache) {
            val source = sourceManager.getOrStub(sourceId)
            return provider.findChapterDir(chapterName, chapterScanlator, chapterUrl, mangaTitle, source) != null
        }

        renewCache()

        val sourceDir = rootDownloadsDir.sourceDirs[sourceId]
        if (sourceDir != null) {
            val mangaDir = sourceDir.mangaDirs[provider.getMangaDirName(mangaTitle)]
            if (mangaDir != null) {
                return provider.getValidChapterDirNames(
                    chapterName,
                    chapterScanlator,
                    chapterUrl,
                ).any { it in mangaDir.chapterDirs }
            }
        }
        return false
    }

    /**
     * Returns the amount of downloaded chapters.
     */
    fun getTotalDownloadCount(): Int {
        renewCache()

        // The disk index stores a folder shared by several ids once per id
        return rootDownloadsDir.sourceDirs.values.distinctBy { it.dir?.uri }.sumOf { sourceDir ->
            sourceDir.mangaDirs.values.sumOf { mangaDir ->
                mangaDir.chapterDirs.size
            }
        }
    }

    /**
     * Returns the amount of downloaded chapters for a manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCount(manga: Manga): Int {
        renewCache()

        val sourceDir = rootDownloadsDir.sourceDirs[manga.source]
        if (sourceDir != null) {
            val mangaDir = sourceDir.mangaDirs[provider.getMangaDirName(manga.title)]
            if (mangaDir != null) {
                return mangaDir.chapterDirs.size
            }
        }
        return 0
    }

    /**
     * Populates the cache if needed and suspends until that scan ends. [renewCache] only schedules
     * it, so a caller that reads a zero count as "nothing downloaded" has to wait. Returns false if
     * the scan was cancelled or failed, i.e. the counts cannot be trusted.
     * Explicit requests bypass the automatic failure cooldown, but join an already active scan.
     */
    suspend fun awaitReady(): Boolean {
        // Even a persisted index is not ready until the JS/local source registry is available.
        // Otherwise an empty source map can be mistaken for a valid empty downloads tree.
        if (!sourceManager.awaitInitialized()) return false
        val (launched, job, startGeneration) = synchronized(this) {
            Triple(launchRenewal(explicitRetry = true), renewalJob, generation)
        }
        if (launched) notifyObservers()
        job?.join()
        return synchronized(this) {
            job?.isCancelled != true &&
                isDownloadCacheReady(
                    generation = generation,
                    scanSuccessGeneration = scanSuccessGeneration,
                    fullScanRequired = fullScanRequired,
                    lastRenew = lastRenew,
                    expectedGeneration = startGeneration,
                )
        }
    }

    /**
     * Returns downloaded chapter counts for multiple manga with a single cache refresh.
     */
    fun getDownloadCounts(mangaList: List<Manga>): Map<Long, Int> {
        renewCache()

        val sourceDirs = rootDownloadsDir.sourceDirs
        return mangaList.associate { manga ->
            val mangaDirs = sourceDirs[manga.source]?.mangaDirs
            // Building the directory name is the costly part, so it's skipped for sources without downloads
            val mangaDir = if (mangaDirs.isNullOrEmpty()) {
                null
            } else {
                mangaDirs[provider.getMangaDirName(manga.title)]
            }
            manga.id to (mangaDir?.chapterDirs?.size ?: 0)
        }
    }

    private fun matchingSourceDirs(sourceId: Long): List<SourceDirectory> {
        val primary = rootDownloadsDir.sourceDirs[sourceId] ?: return emptyList()
        val uri = primary.dir?.uri ?: return listOf(primary)
        return rootDownloadsDir.sourceDirs.values.filter { it === primary || it.dir?.uri == uri }.distinct()
    }

    /**
     * Adds a chapter that has just been download to this cache.
     *
     * @param chapterDirName the downloaded chapter's directory name.
     * @param mangaUniFile the directory of the manga.
     * @param manga the manga of the chapter.
     */
    suspend fun addChapter(chapterDirName: String, mangaUniFile: UniFile, manga: Manga) {
        diskLoadJob.join()
        rootDownloadsDirMutex.withLock {
            // Retrieve the cached source directory or cache a new one
            if (rootDownloadsDir.sourceDirs[manga.source] == null) {
                val source = sourceManager.get(manga.source) ?: return
                val sourceUniFile = provider.findSourceDir(source) ?: return
                val existing = rootDownloadsDir.sourceDirs.values.firstOrNull { it.dir?.uri == sourceUniFile.uri }
                val sourceDir = existing ?: SourceDirectory(sourceUniFile)
                rootDownloadsDir.sourceDirs += manga.source to sourceDir
                if (existing == null) {
                    rootDownloadsDir.scanComplete = false
                    fullScanRequired = true
                }
            }

            val mangaDirName = provider.getMangaDirName(manga.title)
            val seenMangaDirs = java.util.Collections.newSetFromMap(
                java.util.IdentityHashMap<MangaDirectory, Boolean>(),
            )
            matchingSourceDirs(manga.source).forEach { sourceDir ->
                var mangaDir = sourceDir.mangaDirs[mangaDirName]
                if (mangaDir == null) {
                    mangaDir = MangaDirectory(mangaUniFile)
                    sourceDir.mangaDirs += mangaDirName to mangaDir
                }
                if (seenMangaDirs.add(mangaDir)) {
                    mangaDir.chapterDirs += chapterDirName
                }
            }
            synchronized(this@DownloadCache) { rootRevision++ }
        }

        notifyChanges()
    }

    /**
     * Removes a chapter that has been deleted from this cache.
     *
     * @param chapter the chapter to remove.
     * @param manga the manga of the chapter.
     */
    suspend fun removeChapter(chapter: Chapter, manga: Manga) {
        diskLoadJob.join()
        rootDownloadsDirMutex.withLock {
            val sourceDirs = matchingSourceDirs(manga.source)
            if (sourceDirs.isEmpty()) return
            val mangaDirName = provider.getMangaDirName(manga.title)
            val namesToRemove = provider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url).toSet()
            val seenMangaDirs = java.util.Collections.newSetFromMap(
                java.util.IdentityHashMap<MangaDirectory, Boolean>(),
            )
            sourceDirs.forEach { sourceDir ->
                val mangaDir = sourceDir.mangaDirs[mangaDirName] ?: return@forEach
                if (seenMangaDirs.add(mangaDir)) {
                    mangaDir.chapterDirs -= namesToRemove
                }
            }
            synchronized(this@DownloadCache) { rootRevision++ }
        }

        notifyChanges()
    }

    /**
     * Removes a list of chapters that have been deleted from this cache.
     *
     * @param chapters the list of chapter to remove.
     * @param manga the manga of the chapter.
     */
    suspend fun removeChapters(chapters: List<Chapter>, manga: Manga) {
        diskLoadJob.join()
        rootDownloadsDirMutex.withLock {
            val sourceDirs = matchingSourceDirs(manga.source)
            if (sourceDirs.isEmpty()) return
            val mangaDirName = provider.getMangaDirName(manga.title)
            val namesToRemove = chapters
                .flatMap { provider.getValidChapterDirNames(it.name, it.scanlator, it.url) }
                .toSet()
            val seenMangaDirs = java.util.Collections.newSetFromMap(
                java.util.IdentityHashMap<MangaDirectory, Boolean>(),
            )
            sourceDirs.forEach { sourceDir ->
                val mangaDir = sourceDir.mangaDirs[mangaDirName] ?: return@forEach
                if (seenMangaDirs.add(mangaDir)) {
                    mangaDir.chapterDirs -= namesToRemove
                }
            }
            synchronized(this@DownloadCache) { rootRevision++ }
        }

        notifyChanges()
    }

    /**
     * Removes a manga that has been deleted from this cache.
     *
     * @param manga the manga to remove.
     */
    suspend fun removeManga(manga: Manga) {
        removeMangas(listOf(manga))
    }

    /**
     * Removes several deleted manga from this cache, notifying observers once for the batch
     */
    suspend fun removeMangas(mangas: List<Manga>) {
        if (mangas.isEmpty()) return
        diskLoadJob.join()
        rootDownloadsDirMutex.withLock {
            mangas.forEach { manga ->
                val mangaDirName = provider.getMangaDirName(manga.title)
                matchingSourceDirs(manga.source).forEach { sourceDir ->
                    if (sourceDir.mangaDirs.containsKey(mangaDirName)) {
                        sourceDir.mangaDirs -= mangaDirName
                    }
                }
            }
            synchronized(this@DownloadCache) { rootRevision++ }
        }

        notifyChanges()
    }

    /**
     * Renames a manga in this cache.
     *
     * @param manga the manga being renamed.
     * @param mangaUniFile the manga's new directory.
     * @param newTitle the manga's new title.
     */
    suspend fun renameManga(manga: Manga, mangaUniFile: UniFile, newTitle: String) {
        diskLoadJob.join()
        rootDownloadsDirMutex.withLock {
            val sourceDirs = matchingSourceDirs(manga.source)
            if (sourceDirs.isEmpty()) return
            val oldMangaDirName = provider.getMangaDirName(manga.title)
            val newMangaDirName = provider.getMangaDirName(newTitle)
            sourceDirs.forEach { sourceDir ->
                var oldChapterDirs: Set<String>? = null
                if (sourceDir.mangaDirs.containsKey(oldMangaDirName)) {
                    oldChapterDirs = sourceDir.mangaDirs[oldMangaDirName]?.chapterDirs
                    sourceDir.mangaDirs -= oldMangaDirName
                }
                var mangaDir = sourceDir.mangaDirs[newMangaDirName]
                if (mangaDir == null) {
                    mangaDir = MangaDirectory(mangaUniFile)
                    sourceDir.mangaDirs += newMangaDirName to mangaDir
                }
                if (!oldChapterDirs.isNullOrEmpty()) {
                    mangaDir.chapterDirs += oldChapterDirs
                }
            }
            synchronized(this@DownloadCache) { rootRevision++ }
        }

        notifyChanges()
    }

    suspend fun removeSource(source: Source) {
        diskLoadJob.join()
        rootDownloadsDirMutex.withLock {
            rootDownloadsDir.sourceDirs -= source.id
            synchronized(this@DownloadCache) { rootRevision++ }
        }

        notifyChanges()
    }

    fun invalidateCache() {
        synchronized(this) {
            generation++
            val invalidationGeneration = generation
            lastRenew = 0L
            fullScanRequired = true
            rootRevision++
            scanSuccessGeneration = -1
            lastFailureAtMillis = null
            _isInitializing.value = false
            // Persist invalidation before the debounced writer can run. Keep the old index as a
            // retry snapshot, but make it impossible to trust after a same-root process restart.
            persistDiskCacheInvalidation()
            val previousInvalidation = invalidationJob
            val previousRenewal = renewalJob.also { renewalJob = null }
            val previousWriter = updateDiskCacheJob.also { updateDiskCacheJob = null }
            previousRenewal?.cancel()
            previousWriter?.cancel()
            invalidationJob = scope.launch {
                previousInvalidation?.join()
                diskLoadJob.join()
                previousRenewal?.cancelAndJoin()
                previousWriter?.cancelAndJoin()
                rootDownloadsDirMutex.withLock {
                    synchronized(this@DownloadCache) {
                        if (generation == invalidationGeneration) {
                            rootDownloadsDir.scanComplete = false
                            rootGeneration = invalidationGeneration
                            rootRevision++
                        }
                    }
                }
                if (synchronized(this@DownloadCache) { generation == invalidationGeneration }) {
                    // Persist the old snapshot as explicitly incomplete. If a scan fails or the
                    // process dies, the next start can retry rather than trust or lose the index.
                    notifyChanges()
                    renewCache()
                }
            }
        }
    }

    /**
     * Renews the downloads cache.
     */
    private fun renewCache() {
        if (!synchronized(this) { launchRenewal() }) return

        // Mainly to notify the indexing notifier UI
        notifyObservers()
    }

    // Called under this cache's monitor so admission and job assignment remain one operation.
    private fun launchRenewal(explicitRetry: Boolean = false): Boolean {
        // Avoid renewing cache if in the process nor too often. An incomplete index bypasses the
        // age check, but still uses the same full source-barrier scan as an ordinary renewal.
        if (renewalJob?.isActive == true) return false
        if (!fullScanRequired && lastRenew + renewInterval >= System.currentTimeMillis()) return false
        val failedAt = lastFailureAtMillis
        if (!explicitRetry && failedAt != null &&
            monotonicTimeMillis() - failedAt < DOWNLOAD_CACHE_FAILURE_RETRY_MILLIS
        ) {
            return false
        }

        val launchGeneration = generation
        scanSuccessGeneration = -1
        var published = false
        val pendingInvalidation = invalidationJob
        renewalJob = scope.launch {
            try {
                // The persisted index also sets lastRenew, so scanning before it lands would re-index a
                // tree that is already indexed.
                diskLoadJob.join()
                pendingInvalidation?.join()
                ensureActive()
                if (!fullScanRequired && lastRenew + renewInterval >= System.currentTimeMillis()) {
                    synchronized(this@DownloadCache) {
                        if (generation == launchGeneration) {
                            scanSuccessGeneration = launchGeneration
                            lastFailureAtMillis = null
                        }
                    }
                    return@launch
                }

                // Wait until the JS/local novel source topology has loaded.
                val sources = if (sourceManager.awaitInitialized()) getSources() else null

                // An empty source map matches no download directory, so publishing it would index
                // nothing, mark that nothing fresh for renewInterval and persist it - every chapter
                // reads as not downloaded until the cache expires, across cold starts. The local novel
                // source is always registered, so an empty list only ever means "sources not loaded".
                // Keep the previous index and let the next caller retry instead.
                if (sources.isNullOrEmpty()) {
                    ensureActive()
                    recordRenewalFailure(launchGeneration)
                    logcat(LogPriority.WARN) { "DownloadCache: sources unavailable, keeping previous index" }
                    return@launch
                }

                if (lastRenew == 0L) {
                    _isInitializing.emit(true)
                }

                // A stored stub can share its name with an installed source, so a folder can belong to several ids
                val sourceIdsByDirName = sources.groupBy({ provider.getSourceDirName(it).lowercase() }, { it.id })

                rootDownloadsDirMutex.withLock {
                    val downloadsDir = storageManager.getDownloadsDirectory()
                        ?: throw IOException("Downloads directory is unavailable")
                    val updatedRootDir = RootDirectory(downloadsDir, scanComplete = false)

                    updatedRootDir.sourceDirs = downloadsDir.listFilesOrThrow()
                        .filter { it.isDirectory && !it.name.isNullOrBlank() }
                        .flatMap { dir ->
                            val sourceIds = sourceIdsByDirName[dir.name!!.lowercase()].orEmpty()
                            if (sourceIds.isEmpty()) {
                                emptyList()
                            } else {
                                val sourceDir = SourceDirectory(dir)
                                sourceIds.map { it to sourceDir }
                            }
                        }
                        .toMap()

                    // A child failure must fail this operation, not poison the renewal launch
                    // before its outer catch can preserve the previous snapshot.
                    coroutineScope {
                        updatedRootDir.sourceDirs.values.distinct().map { sourceDir ->
                            async {
                                sourceDir.mangaDirs = sourceDir.dir.listFilesOrThrow()
                                    .filter { it.isDirectory && !it.name.isNullOrBlank() }
                                    .associate { it.name!! to MangaDirectory(it) }

                                sourceDir.mangaDirs.values.forEach { mangaDir ->
                                    val chapterDirs = mangaDir.dir.listFilesOrThrow()
                                        .mapNotNull {
                                            when {
                                                // Ignore incomplete downloads
                                                it.name?.endsWith(Downloader.TMP_DIR_SUFFIX) == true -> null
                                                // Folder of images
                                                it.isDirectory -> it.name
                                                // CBZ files
                                                it.isFile && (it.extension == "cbz" || it.extension == "zip") ->
                                                    it.nameWithoutExtension
                                                // Anything else is irrelevant
                                                else -> null
                                            }
                                        }
                                        .toSet()

                                    mangaDir.chapterDirs = chapterDirs
                                }
                            }
                        }
                            .awaitAll()
                    }
                    ensureActive()

                    synchronized(this@DownloadCache) {
                        if (generation == launchGeneration) {
                            updatedRootDir.scanComplete = true
                            rootDownloadsDir = updatedRootDir
                            rootGeneration = launchGeneration
                            rootRevision++
                            fullScanRequired = false
                            lastRenew = System.currentTimeMillis()
                            scanSuccessGeneration = launchGeneration
                            lastFailureAtMillis = null
                            published = true
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A blocking provider may throw an ordinary error after cancellation. It must
                // neither publish nor throttle a replacement generation (or a cancelled attempt).
                ensureActive()
                recordRenewalFailure(launchGeneration)
                logcat(LogPriority.ERROR, e) { "DownloadCache: failed to create cache" }
            }
        }.also {
            it.invokeOnCompletion(onCancelling = true) { exception ->
                // Covers cancellation too, which would otherwise leave the banner up for good.
                val current = synchronized(this@DownloadCache) {
                    (generation == launchGeneration).also { current ->
                        if (current) _isInitializing.value = false
                    }
                }
                if (published && current && exception == null) {
                    notifyChanges()
                } else {
                    // Cancelled, timed out, or the sources never loaded. Nothing new was published,
                    // so the index must not be marked fresh and must not be written to disk.
                    notifyObservers()
                }
            }
        }
        return true
    }

    private fun recordRenewalFailure(failedGeneration: Int) = synchronized(this) {
        if (generation == failedGeneration) {
            lastFailureAtMillis = monotonicTimeMillis()
        }
    }

    private fun getSources(): List<Source> {
        val catalogueSources = sourceManager.getAll().filterIsInstance<CatalogueSource>()
        val catalogueSourceIds = catalogueSources.mapTo(mutableSetOf()) { it.id }
        val offlineStubSources = sourceManager.getStubSources().filterNot { it.id in catalogueSourceIds }
        return catalogueSources + offlineStubSources
    }

    /**
     * Publishes an index change: wakes observers and persists the result.
     *
     * Only call this once the in-memory index actually holds a new state. Persisting on a merely
     * scheduled or cancelled scan writes the pre-scan index back out - and a write scheduled that
     * way lands a second later, recreating the file an invalidation had just deleted.
     */
    private fun notifyChanges() {
        notifyObservers()
        updateDiskCache()
    }

    /** Wakes observers without touching the persisted index. */
    private fun notifyObservers() {
        scope.launch {
            _changes.send(Unit)
        }
    }

    /**
     * Writes a one-byte marker synchronously because [invalidateCache] is not suspending and the
     * old complete index must not survive a process death before the next debounced write. This is
     * intentionally much smaller than rewriting the complete cache from a possible UI callback.
     */
    private fun persistDiskCacheInvalidation() {
        try {
            FileOutputStream(diskCacheInvalidationFile, false).use { stream ->
                stream.write(1)
                stream.fd.sync()
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to persist download cache invalidation marker" }
            // If the marker cannot be written, deleting the old snapshot is the fail-closed
            // fallback. The in-memory index remains available until the replacement scan succeeds.
            if (diskCacheFile.exists() && !diskCacheFile.delete()) {
                logcat(LogPriority.ERROR) { "Failed to remove stale download cache after marker failure" }
            }
        }
    }

    private var updateDiskCacheJob: Job? = null
    private val diskWriteMutex = Mutex()
    private fun updateDiskCache() = synchronized(this) {
        updateDiskCacheJob?.cancel()
        val writeGeneration = generation
        updateDiskCacheJob = scope.launch {
            delay(1.seconds)
            ensureActive()
            val snapshot = rootDownloadsDirMutex.withLock {
                DiskCacheSnapshot(
                    bytes = protoBuf.encodeToByteArray(rootDownloadsDir),
                    generation = rootGeneration,
                    revision = rootRevision,
                    complete = rootDownloadsDir.scanComplete == true,
                )
            }
            diskWriteMutex.withLock {
                ensureActive()
                val temporaryFile = File(diskCacheFile.path + ".tmp")
                try {
                    temporaryFile.writeBytes(snapshot.bytes)
                    ensureActive()
                    synchronized(this@DownloadCache) {
                        if (
                            writeGeneration == generation &&
                            snapshot.generation == generation &&
                            snapshot.revision == rootRevision
                        ) {
                            try {
                                Files.move(
                                    temporaryFile.toPath(),
                                    diskCacheFile.toPath(),
                                    StandardCopyOption.ATOMIC_MOVE,
                                    StandardCopyOption.REPLACE_EXISTING,
                                )
                            } catch (_: AtomicMoveNotSupportedException) {
                                Files.move(
                                    temporaryFile.toPath(),
                                    diskCacheFile.toPath(),
                                    StandardCopyOption.REPLACE_EXISTING,
                                )
                            }
                            if (snapshot.complete && diskCacheInvalidationFile.exists() &&
                                !diskCacheInvalidationFile.delete()
                            ) {
                                logcat(LogPriority.ERROR) {
                                    "Failed to remove download cache invalidation marker after full scan"
                                }
                            }
                        } else {
                            temporaryFile.delete()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(
                        priority = LogPriority.ERROR,
                        throwable = e,
                        message = { "Failed to write disk cache file" },
                    )
                } finally {
                    temporaryFile.delete()
                }
            }
        }
    }
}

private data class DiskCacheSnapshot(
    val bytes: ByteArray,
    val generation: Int,
    val revision: Long,
    val complete: Boolean,
)

internal const val DOWNLOAD_CACHE_INVALIDATION_FILE_NAME = "dl_index_cache_v3.invalidated"
internal const val DOWNLOAD_CACHE_FAILURE_RETRY_MILLIS = 5_000L

private fun UniFile?.listFilesOrThrow(): Array<UniFile> =
    this?.listFiles() ?: throw IOException("Could not list download directory")

internal fun isDownloadCacheReady(
    generation: Int,
    scanSuccessGeneration: Int,
    fullScanRequired: Boolean,
    lastRenew: Long,
    expectedGeneration: Int,
): Boolean = generation == expectedGeneration &&
    scanSuccessGeneration == expectedGeneration &&
    !fullScanRequired &&
    lastRenew != 0L

/**
 * Class to store the files under the root downloads directory.
 */
@Serializable
internal class RootDirectory(
    @ProtoNumber(1)
    @Contextual
    val dir: UniFile?,
    @Volatile
    @ProtoNumber(2)
    var sourceDirs: Map<Long, SourceDirectory> = mapOf(),
    // Null in caches written before completeness tracking was introduced.
    // Field 3 is reserved for upstream's deferred incremental source-index metadata.
    @ProtoNumber(4)
    var scanComplete: Boolean? = null,
)

/**
 * Class to store the files under a source directory.
 */
@Serializable
internal class SourceDirectory(
    @Contextual
    val dir: UniFile?,
    @Volatile
    var mangaDirs: Map<String, MangaDirectory> = mapOf(),
)

/**
 * Class to store the files under a manga directory.
 */
@Serializable
internal class MangaDirectory(
    @Contextual
    val dir: UniFile?,
    // Replaced rather than changed in place, so the lock-free lookups always read a consistent set
    @Volatile
    var chapterDirs: Set<String> = emptySet(),
)

internal class UniFileAsStringSerializer(
    private val context: Context,
) : KSerializer<UniFile?> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("UniFile", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: UniFile?) {
        return if (value == null) {
            encoder.encodeNull()
        } else {
            encoder.encodeString(value.uri.toString())
        }
    }

    override fun deserialize(decoder: Decoder): UniFile? {
        return if (decoder.decodeNotNullMark()) {
            UniFile.fromUri(context, decoder.decodeString().toUri())
        } else {
            decoder.decodeNull()
        }
    }
}
