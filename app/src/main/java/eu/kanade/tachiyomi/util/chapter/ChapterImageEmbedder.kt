package eu.kanade.tachiyomi.util.chapter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import coil3.imageLoader
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.jsplugin.source.JsImageRequestInit
import eu.kanade.tachiyomi.jsplugin.source.applyJsImageRequestInit
import eu.kanade.tachiyomi.network.CrossSiteRedirectInterceptor
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.archive.HtmlAssetRewriter
import mihon.core.archive.novelImageUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.parser.Parser
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.NovelDownloadPreferences
import java.io.ByteArrayOutputStream
import java.net.URL

/**
 * Extracts HTML images into chapter-local files.
 */
@SingleIn(AppScope::class)
class ChapterImageEmbedder(
    private val networkHelper: NetworkHelper,
    private val novelDownloadPreferences: NovelDownloadPreferences,
    private val context: Context? = null,
) {
    @Inject
    constructor(
        context: Context,
        networkHelper: NetworkHelper,
        novelDownloadPreferences: NovelDownloadPreferences,
    ) : this(
        networkHelper = networkHelper,
        novelDownloadPreferences = novelDownloadPreferences,
        context = context as Context?,
    )
    private val client: OkHttpClient get() = networkHelper.client

    /**
     * Process HTML content and replace remote images with chapter-local files if enabled.
     *
     * @param html The HTML content to process
     * @param baseUrl The base URL of the chapter for resolving relative URLs
     * @param tmpDir Destination directory for extracted images
     * @param onProgress Called after each remote image is processed
     * @return Processed HTML with embedded images
     */
    suspend fun processHtml(
        html: String,
        baseUrl: String?,
        tmpDir: UniFile,
        imageRequestInit: JsImageRequestInit? = null,
        requestScope: ChapterRequestScope? = null,
        onImageSaved: ((String, Int) -> Unit)? = null,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        if (!novelDownloadPreferences.downloadChapterImages().get()) {
            return@withContext html
        }

        val pageUrl = absoluteBase(baseUrl, null)
        val imageUrls = HtmlAssetRewriter.extractImageUrls(html).filterNot(::isAlreadyLocal)

        logcat { "ChapterImageEmbedder: Found ${imageUrls.size} images to process" }

        var imageCounter = 0
        val replacements = mutableMapOf<String, String>()
        val originals = mutableMapOf<String, String>()
        for ((index, imageUrl) in imageUrls.withIndex()) {
            try {
                val absoluteUrl = resolveUrl(unescapeUrl(imageUrl.trim()), pageUrl ?: baseUrl)
                if (!absoluteUrl.startsWith("http://") && !absoluteUrl.startsWith("https://")) {
                    logcat(LogPriority.WARN) { "ChapterImageEmbedder: Can't resolve image $imageUrl against $pageUrl" }
                } else {
                    requestScope?.authorize(absoluteUrl)
                    // A failed image keeps its absolute address, so the reader can still fetch it online.
                    replacements[imageUrl] = escapeUrlLike(imageUrl, absoluteUrl)
                    val imageResponse = loadImage(absoluteUrl, pageUrl, imageRequestInit, requestScope)

                    if (imageResponse != null) {
                        val (imageBytes, mimeType) = imageResponse
                        val extension = when (mimeType) {
                            "image/png" -> "png"
                            "image/gif" -> "gif"
                            "image/webp" -> "webp"
                            "image/svg+xml" -> "svg"
                            "image/avif" -> "avif"
                            else -> "jpg"
                        }
                        var filename: String
                        do {
                            filename = "image_${imageCounter++}.$extension"
                        } while (tmpDir.findFile(filename) != null)

                        val image = checkNotNull(tmpDir.createFile(filename)) { "Unable to create embedded image" }
                        check(image.name == filename) { "Unable to preserve embedded image filename" }
                        image.openOutputStream().use { it.write(imageBytes) }
                        onImageSaved?.invoke(filename, imageBytes.size)
                        replacements[imageUrl] = novelImageUrl(filename)
                        originals[imageUrl] = absoluteUrl
                        logcat { "ChapterImageEmbedder: Embedded image $imageUrl" }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException || e is ChapterRequestDeniedException) throw e
                logcat(LogPriority.WARN, e) { "ChapterImageEmbedder: Failed to process image $imageUrl" }
            }
            onProgress?.invoke(index + 1, imageUrls.size)
        }

        // Attribute-aware rewrite; a plain string replace would corrupt shared-prefix srcset candidates.
        HtmlAssetRewriter.rewriteImageUrls(html, originalOf = originals::get, toScheme = replacements::get)
    }

    // Urls are read out of raw HTML, where an attribute's & is usually written &amp;.
    internal fun unescapeUrl(url: String): String = Parser.unescapeEntities(url, true)

    internal fun escapeUrlLike(rawUrl: String, url: String): String {
        // Quotes and brackets that were entities would end the attribute.
        val safe = url.replace("\"", "%22").replace("'", "%27").replace("<", "%3C").replace(">", "%3E")
        return if (rawUrl.contains("&amp;")) safe.replace("&", "&amp;") else safe
    }

    /** [baseUrl] made absolute against the source's site when it's a relative chapter path. */
    internal fun absoluteBase(baseUrl: String?, sourceBaseUrl: String?): String? {
        val base = baseUrl?.trim().orEmpty()
        if (base.startsWith("http://") || base.startsWith("https://")) return base
        val root = sourceBaseUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: return base.ifEmpty { null }
        val rootUrl = "${root.trimEnd('/')}/".toHttpUrlOrNull() ?: return root
        if (base.isEmpty()) return rootUrl.toString()
        return rootUrl.resolve(base)?.toString() ?: rootUrl.toString()
    }

    private fun isAlreadyLocal(url: String): Boolean =
        url.startsWith("tsundoku-novel-image://") || url.startsWith("file://") || url.startsWith("data:")

    /**
     * Resolve a potentially relative URL against a base URL.
     */
    internal fun resolveUrl(url: String, baseUrl: String?): String {
        return when {
            url.startsWith("http://") || url.startsWith("https://") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") && baseUrl != null -> {
                try {
                    val base = URL(baseUrl)
                    "${base.protocol}://${base.host}$url"
                } catch (e: Exception) {
                    url
                }
            }
            baseUrl != null -> {
                try {
                    URL(URL(baseUrl), url).toString()
                } catch (e: Exception) {
                    url
                }
            }
            else -> url
        }
    }

    /**
     * Load an image from Coil's cache or the network.
     */
    private suspend fun loadImage(
        url: String,
        pageUrl: String?,
        imageRequestInit: JsImageRequestInit?,
        requestScope: ChapterRequestScope?,
    ): Pair<ByteArray, String>? = withContext(Dispatchers.IO) {
        try {
            requestScope?.authorize(url)
            var imageBytes: ByteArray? = null
            var mimeType = "image/jpeg"

            try {
                val diskCache = context?.imageLoader?.diskCache
                val snapshot = diskCache?.openSnapshot(url)
                if (snapshot != null) {
                    snapshot.use { snap ->
                        val bytes = okio.FileSystem.SYSTEM.read(snap.data) { readByteArray() }
                        // The cache also keeps error pages, so only bytes known to be an image are used.
                        imageTypeOf(bytes)?.let {
                            imageBytes = bytes
                            mimeType = it
                            logcat { "ChapterImageEmbedder: Loaded image from Coil cache: $url" }
                        }
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.DEBUG) {
                    "ChapterImageEmbedder: Not found in Coil cache or error reading, fetching from network..."
                }
            }

            if (imageBytes == null) {
                val hasAccept = imageRequestInit?.headers?.keys?.any { it.equals("Accept", ignoreCase = true) } == true
                val hasReferer =
                    imageRequestInit?.headers?.keys?.any { it.equals("Referer", ignoreCase = true) } == true
                val request = Request.Builder().apply {
                    url(url)
                    if (imageRequestInit == null) {
                        header("User-Agent", networkHelper.defaultUserAgentProvider())
                    } else {
                        applyJsImageRequestInit(imageRequestInit)
                    }
                    if (!hasAccept) {
                        header("Accept", DEFAULT_ACCEPT)
                    }
                    if (!hasReferer) {
                        pageUrl?.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let {
                            header("Referer", it)
                        }
                    }
                }.build()

                val baseClient = if (requestScope != null) networkHelper.pluginMediaClient else client
                val httpClient = baseClient.newBuilder()
                    .addNetworkInterceptor(CrossSiteRedirectInterceptor)
                    .build()

                var retried = false
                while (true) {
                    var retryAfterDelay = false
                    val call = requestScope?.newCall(httpClient, request) ?: httpClient.newCall(request)
                    try {
                        call.await().use { resp ->
                            if (resp.code >= 500 && !retried) {
                                retryAfterDelay = true
                            } else if (!resp.isSuccessful) {
                                logcat(LogPriority.WARN) {
                                    "ChapterImageEmbedder: Failed to download $url - ${resp.code}"
                                }
                                return@withContext null
                            } else {
                                val bytes = resp.body.bytes()
                                if (isHtmlPage(bytes)) {
                                    logcat(LogPriority.WARN) {
                                        "ChapterImageEmbedder: Got a web page instead of an image: $url"
                                    }
                                    return@withContext null
                                }
                                val contentType = resp.header("Content-Type") ?: "image/jpeg"
                                mimeType = imageTypeOf(bytes) ?: when {
                                    contentType.contains("png") -> "image/png"
                                    contentType.contains("gif") -> "image/gif"
                                    contentType.contains("webp") -> "image/webp"
                                    contentType.contains("svg") -> "image/svg+xml"
                                    contentType.contains("avif") -> "image/avif"
                                    else -> "image/jpeg"
                                }
                                imageBytes = bytes
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException || e is ChapterRequestDeniedException || retried) throw e
                        retryAfterDelay = true
                    } finally {
                        requestScope?.release(call)
                    }
                    if (!retryAfterDelay) break
                    retried = true
                    delay(RETRY_DELAY_MS)
                }
            }

            val validImageBytes = imageBytes ?: return@withContext null

            // Check if compression is needed
            val maxSizeKb = novelDownloadPreferences.maxImageSizeKb().get()
            val compressionQuality = novelDownloadPreferences.imageCompressionQuality().get()

            val finalBytes = if (maxSizeKb > 0 && validImageBytes.size > maxSizeKb * 1024 &&
                mimeType != "image/svg+xml"
            ) {
                compressImage(validImageBytes, compressionQuality, maxSizeKb)
            } else {
                validImageBytes
            }

            val finalMimeType = if (finalBytes !== validImageBytes) "image/jpeg" else mimeType

            Pair(finalBytes, finalMimeType)
        } catch (e: Exception) {
            if (e is CancellationException || e is ChapterRequestDeniedException) throw e
            logcat(LogPriority.WARN, e) { "ChapterImageEmbedder: Error downloading image $url" }
            null
        }
    }

    /** The image type [bytes] start with, or null when they aren't a known image. */
    internal fun imageTypeOf(bytes: ByteArray): String? {
        fun ascii(from: Int, to: Int) =
            if (bytes.size >= to) String(bytes, from, to - from, Charsets.ISO_8859_1) else ""
        return when {
            ascii(1, 4) == "PNG" -> "image/png"
            ascii(0, 4) == "GIF8" -> "image/gif"
            ascii(0, 3) == "\u00FF\u00D8\u00FF" -> "image/jpeg"
            ascii(0, 4) == "RIFF" && ascii(8, 12) == "WEBP" -> "image/webp"
            ascii(4, 8) == "ftyp" && ascii(8, 12) in AVIF_BRANDS -> "image/avif"
            !isHtmlPage(bytes) && textStart(bytes).let { it.startsWith("<") && "<svg" in it } -> "image/svg+xml"
            else -> null
        }
    }

    internal fun isHtmlPage(bytes: ByteArray): Boolean =
        textStart(bytes).let { it.startsWith("<!doctype html") || it.startsWith("<html") }

    private fun textStart(bytes: ByteArray): String =
        String(bytes, 0, minOf(bytes.size, TEXT_START_BYTES), Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            .lowercase()

    /**
     * Compress an image to fit within the size limit.
     */
    private fun compressImage(imageBytes: ByteArray, quality: Int, maxSizeKb: Int): ByteArray {
        return try {
            val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                ?: return imageBytes
            try {
                var currentQuality = quality
                var outputBytes: ByteArray

                do {
                    val outputStream = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, currentQuality, outputStream)
                    outputBytes = outputStream.toByteArray()
                    currentQuality -= 10
                } while (outputBytes.size > maxSizeKb * 1024 && currentQuality > 10)

                outputBytes
            } finally {
                bitmap.recycle()
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "ChapterImageEmbedder: Error compressing image" }
            imageBytes
        }
    }

    private companion object {
        const val RETRY_DELAY_MS = 1_000L
        const val TEXT_START_BYTES = 1024
        const val DEFAULT_ACCEPT = "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"
        val AVIF_BRANDS = setOf("avif", "avis")
    }
}
