package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.webkit.WebResourceResponse
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import logcat.logcat
import mihon.core.archive.NOVEL_IMAGE_SCHEME
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class NovelWebViewImageCache(
    cacheDir: File,
    private val scope: CoroutineScope,
    private val responseFactory: (
        String,
        String?,
        Int,
        String,
        Map<String, String>,
        InputStream,
    ) -> WebResourceResponse =
        { mimeType, encoding, statusCode, reasonPhrase, headers, data ->
            WebResourceResponse(mimeType, encoding, statusCode, reasonPhrase, headers, data)
        },
) {

    private val lock = Any()
    private val files = NovelImageCacheFiles(cacheDir, lock)
    private val prefetchJobs = ConcurrentHashMap<String, Job>()
    private val foregroundLocks = ConcurrentHashMap<String, ReentrantLock>()

    // Prefetch slots go to the most recently scheduled chapter first (preserving image order within
    // a chapter), so chapters already scrolled past don't hold up the one being read.
    private val chapterPriority = ConcurrentHashMap<Long, Long>()
    private var nextPriority = 0L
    private var nextWaiterOrder = 0L
    private val slotWaiters = mutableListOf<SlotWaiter>()
    private var runningPrefetches = 0

    private class SlotWaiter(
        val chapterId: Long,
        val order: Long,
        val gate: CompletableDeferred<Unit>,
    )

    private class AssetSource(val loader: PageLoader, val chapter: ReaderChapter?) {
        suspend fun useStream(path: String, block: (InputStream) -> Unit) {
            if (chapter == null) {
                loader.getPageDataStream(path)?.use(block)
            } else {
                chapter.withPageDataStream(loader, path, block)
            }
        }
    }
    private val chapterLoaderMap = ConcurrentHashMap<Long, AssetSource>()

    init {
        if (scope.isActive) {
            scope.launch(Dispatchers.IO) { files.sweepStaleFiles() }
        }
    }

    fun intercept(
        url: String,
        fallbackChapterId: Long?,
        fallbackLoader: PageLoader?,
        fallbackChapter: ReaderChapter? = null,
    ): WebResourceResponse? {
        if (url.startsWith(ASSET_URL_PREFIX)) {
            val (chapterId, imagePath) = parseAssetUrl(url) ?: return null
            return serve(chapterId ?: fallbackChapterId, imagePath, fallbackLoader, fallbackChapter)
        }
        if (!url.startsWith(URL_SCHEME_NOVEL_IMAGE)) return null
        val encodedSuffix = url.removePrefix(URL_SCHEME_NOVEL_IMAGE)

        // The infinite-scroll append path is the only producer of a literal "/" here: it prefixes the
        // scheme with "<chapterId>/". Real asset paths are URL-encoded whole, so their own slashes are
        // "%2F" and never appear as a literal slash. A leading numeric segment before a literal slash is
        // therefore always that append prefix, not an all-digits relative folder like "2020/cover.jpg".
        val slashIdx = encodedSuffix.indexOf('/')
        val (chapterId, encodedImagePath) = if (slashIdx > 0) {
            val possibleId = encodedSuffix.substring(0, slashIdx).toLongOrNull()
            if (possibleId != null) {
                possibleId to encodedSuffix.substring(slashIdx + 1)
            } else {
                fallbackChapterId to encodedSuffix
            }
        } else {
            fallbackChapterId to encodedSuffix
        }
        val imagePath = runCatching { URLDecoder.decode(encodedImagePath, "UTF-8") }.getOrNull() ?: return null
        return serve(chapterId, imagePath, fallbackLoader, fallbackChapter)
    }

    private fun serve(
        chapterId: Long?,
        imagePath: String,
        fallbackLoader: PageLoader?,
        fallbackChapter: ReaderChapter?,
    ): WebResourceResponse? {
        if (hasParentTraversal(imagePath)) return null

        val source = chapterId?.let { chapterLoaderMap[it] } ?: fallbackLoader?.let { AssetSource(it, fallbackChapter) }
        val cacheKey = buildCacheKey(chapterId, imagePath)
        return foregroundLocks.computeIfAbsent(cacheKey) { ReentrantLock() }.withLock {
            files.open(cacheKey)?.let { return@withLock response(imagePath, it) }
            if (source == null) return@withLock null
            val owner = Any()
            synchronized(lock) {
                prefetchJobs.remove(cacheKey)?.cancel()
                files.claim(cacheKey, owner)
            }
            try {
                runBlocking {
                    source.useStream(imagePath) { input ->
                        files.write(cacheKey, owner, imagePath, input) { true }
                    }
                }
                files.open(cacheKey)?.let { response(imagePath, it) }
            } catch (e: Exception) {
                logcat(LogPriority.DEBUG) { "NovelWebViewImageCache: sync load $imagePath failed: ${e.message}" }
                null
            } finally {
                files.release(cacheKey, owner)
            }
        }
    }

    // Stylesheets and fonts on img.nekori.reader are fetched with CORS because the page origin is nekori.reader or the source host.
    private fun response(imagePath: String, stream: InputStream): WebResourceResponse =
        responseFactory(
            guessMimeType(imagePath),
            null,
            200,
            "OK",
            RESPONSE_HEADERS,
            stream,
        )

    fun schedulePrefetch(content: String, chapterId: Long?, loader: PageLoader?, chapter: ReaderChapter? = null) {
        if (chapterId == null || loader == null || !scope.isActive) return
        val source = AssetSource(loader, chapter)
        synchronized(lock) {
            chapterPriority[chapterId] = ++nextPriority
        }
        chapterLoaderMap[chapterId] = source
        val paths = linkedSetOf<String>()
        if (content.contains(URL_SCHEME_NOVEL_IMAGE)) {
            IMAGE_URL_PATTERN.findAll(content)
                .map { it.groupValues[1] }
                .forEach { encodedRef ->
                    val slashIdx = encodedRef.indexOf('/')
                    val encodedImagePath =
                        if (slashIdx > 0 && encodedRef.substring(0, slashIdx).toLongOrNull() == chapterId) {
                            encodedRef.substring(slashIdx + 1)
                        } else {
                            encodedRef
                        }
                    val imagePath = runCatching { URLDecoder.decode(encodedImagePath, "UTF-8") }.getOrNull()
                        ?: return@forEach
                    if (!hasParentTraversal(imagePath)) {
                        paths += imagePath
                    }
                }
        }
        if (content.contains(ASSET_URL_PREFIX)) {
            ASSET_REF.findAll(content).forEach { match ->
                val (parsedChapterId, imagePath) = parseAssetUrl(match.value) ?: return@forEach
                if ((parsedChapterId == null || parsedChapterId == chapterId) && !hasParentTraversal(imagePath)) {
                    paths += imagePath
                }
            }
        }
        paths.forEach { imagePath ->
            val order = synchronized(lock) { ++nextWaiterOrder }
            prefetch(chapterId, imagePath, source, order)
        }
    }

    internal fun queuedPrefetchCount(): Int = synchronized(lock) { slotWaiters.size }

    fun clear() = synchronized(lock) {
        prefetchJobs.values.forEach { it.cancel() }
        prefetchJobs.clear()
        slotWaiters.forEach { it.gate.cancel() }
        slotWaiters.clear()
        chapterPriority.clear()
        files.clear()
        chapterLoaderMap.clear()
    }

    private fun prefetch(chapterId: Long, imagePath: String, source: AssetSource, order: Long) {
        val cacheKey = buildCacheKey(chapterId, imagePath)
        val owner = Any()
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY, context = Dispatchers.IO) {
            try {
                withPrefetchSlot(chapterId, order) {
                    if (!isActive || files.contains(cacheKey)) return@withPrefetchSlot
                    source.useStream(imagePath) { input ->
                        files.write(cacheKey, owner, imagePath, input) { isActive }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.DEBUG) { "NovelWebViewImageCache: prefetch $imagePath failed: ${e.message}" }
            }
        }
        synchronized(lock) {
            if (!scope.isActive || job.isCancelled || files.contains(cacheKey) || files.isClaimed(cacheKey) ||
                prefetchJobs.putIfAbsent(cacheKey, job) != null
            ) {
                job.cancel()
                return
            }
            files.claim(cacheKey, owner)
            job.invokeOnCompletion {
                synchronized(lock) {
                    prefetchJobs.remove(cacheKey, job)
                    files.release(cacheKey, owner)
                }
            }
        }
        job.start()
    }

    private suspend fun <T> withPrefetchSlot(chapterId: Long, order: Long, block: suspend () -> T): T {
        val waiter = synchronized(lock) {
            if (runningPrefetches < MAX_CONCURRENT_PREFETCHES) {
                runningPrefetches++
                null
            } else {
                SlotWaiter(chapterId, order, CompletableDeferred()).also(slotWaiters::add)
            }
        }
        if (waiter != null) {
            try {
                waiter.gate.await()
            } catch (e: Throwable) {
                synchronized(lock) {
                    if (!slotWaiters.remove(waiter) && waiter.gate.isCompleted && !waiter.gate.isCancelled) {
                        releasePrefetchSlotLocked()
                    }
                }
                throw e
            }
        }
        return try {
            block()
        } finally {
            synchronized(lock) { releasePrefetchSlotLocked() }
        }
    }

    private fun releasePrefetchSlotLocked() {
        while (slotWaiters.isNotEmpty()) {
            val bestIdx = slotWaiters.indices.maxWith(
                compareBy<Int> { chapterPriority[slotWaiters[it].chapterId] ?: 0L }
                    .thenByDescending { slotWaiters[it].order },
            )
            val next = slotWaiters.removeAt(bestIdx)
            if (next.gate.complete(Unit)) return
        }
        runningPrefetches--
    }

    private fun buildCacheKey(chapterId: Long?, imagePath: String): String =
        "${chapterId ?: -1L}:$imagePath"

    private fun guessMimeType(imagePath: String): String =
        when (imagePath.substringBefore('?').substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            "ico" -> "image/x-icon"
            "css" -> "text/css"
            "js", "mjs" -> "text/javascript"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "ogg", "ogv" -> "video/ogg"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "vtt" -> "text/vtt"
            else -> "image/jpeg"
        }

    companion object {
        private fun hasParentTraversal(imagePath: String): Boolean =
            imagePath.split('/', '\\').any { it == ".." }

        // On an https page a custom scheme is mixed content (CSS and fonts blocked); https also resolves url().
        // Keep chapter assets on a dedicated host so EPUB paths cannot collide with nekori.reader/assets/ or /fonts/.
        const val ASSET_HOST = "img.nekori.reader"
        const val ASSET_URL_PREFIX = "https://$ASSET_HOST/"
        private const val NO_CHAPTER = "x"
        private val RESPONSE_HEADERS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-store",
        )

        // "&" and "," are always encoded in a path, so they end it: "a.png&quot;)" or the next srcset entry.
        private const val SCHEME_PATH_CHARS = "[^\"'<>\\s)&,]+"
        private val SCHEME_REF = Regex("${Regex.escape(NOVEL_IMAGE_SCHEME)}(?:(\\d+)/)?($SCHEME_PATH_CHARS)")

        /** Rewrites tsundoku-novel-image:// references to [ASSET_URL_PREFIX] urls tagged with [chapterId]. */
        fun toWebUrls(html: String, chapterId: Long?): String {
            if (!html.contains(NOVEL_IMAGE_SCHEME)) return html
            return SCHEME_REF.replace(html) { m ->
                val id = m.groupValues[1].toLongOrNull() ?: chapterId
                val encoded = m.groupValues[2]
                // "+" is an encoded space here; a literal plus is always written %2B.
                val path = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
                    ?: return@replace m.value
                assetUrl(id, path)
            }
        }

        fun assetUrl(chapterId: Long?, path: String): String {
            val segments = path.split('/').joinToString("/") {
                java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
            }
            return "$ASSET_URL_PREFIX${chapterId?.takeIf { it >= 0 }?.let { "c$it" } ?: NO_CHAPTER}/$segments"
        }

        private val ASSET_REF = Regex("${Regex.escape(ASSET_URL_PREFIX)}(?:c\\d+|$NO_CHAPTER)/[^\"'<>\\s)&,\\\\]+")

        /** Reverses [toWebUrls], for chapter HTML saved back from the page (content editing). */
        fun fromWebUrls(html: String): String {
            if (!html.contains(ASSET_URL_PREFIX)) return html
            return ASSET_REF.replace(html) { m ->
                val path = parseAssetUrl(m.value)?.second ?: return@replace m.value
                mihon.core.archive.novelImageUrl(path)
            }
        }

        /** Chapter id (null when untagged) and archive path of an [ASSET_URL_PREFIX] url. */
        fun parseAssetUrl(url: String): Pair<Long?, String>? {
            if (!url.startsWith(ASSET_URL_PREFIX)) return null
            val rest = url.removePrefix(ASSET_URL_PREFIX).substringBefore('#').substringBefore('?')
            val tag = rest.substringBefore('/', "")
            if (tag.isEmpty()) return null
            val chapterId = when {
                tag == NO_CHAPTER -> null
                tag.startsWith("c") -> tag.removePrefix("c").toLongOrNull()?.takeIf { it >= 0 } ?: return null
                else -> return null
            }
            val path = decodePath(rest.substringAfter('/'))
            if (path.isBlank()) return null
            return chapterId to path
        }

        private fun decodePath(path: String): String = path.split('/').joinToString("/") {
            runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it)
        }

        private const val MAX_CONCURRENT_PREFETCHES = 3
        const val URL_SCHEME_NOVEL_IMAGE = NOVEL_IMAGE_SCHEME
        private val IMAGE_URL_PATTERN = Regex("${Regex.escape(URL_SCHEME_NOVEL_IMAGE)}($SCHEME_PATH_CHARS)")
    }
}
