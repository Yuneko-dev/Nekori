package eu.kanade.presentation.webview

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.annotation.Keep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/** Network filtering for user Browser windows only. Never install a ServiceWorkerClient. */
@Keep
object BrowserAdBlock {
    private val preparation = Mutex()

    @Volatile
    private var ready = false

    /** Only a first visit without cached rules needs to wait for the network. */
    suspend fun prepare(context: Context, client: OkHttpClient, appScope: CoroutineScope) {
        if (ready) return
        preparation.withLock {
            if (ready) return
            withContext(Dispatchers.IO) {
                System.loadLibrary("nekori_adblock")
                val dir = File(context.noBackupFilesDir, "browser-adblock")
                val lists = listOf(
                    BrowserFilterList(File(dir, "easylist.txt"), "https://easylist.to/easylist/easylist.txt", 4.days),
                    BrowserFilterList(
                        File(dir, "abpvn.txt"),
                        "https://raw.githubusercontent.com/abpvn/abpvn/master/filter/abpvn.txt",
                        1.days,
                    ),
                )
                val cached = lists.any { it.file.isFile }
                if (!cached) update(lists, client)
                install(lists)
                if (cached && lists.any { it.expired }) {
                    appScope.launch(Dispatchers.IO) { refresh(lists, client) }
                }
            }
        }
    }

    private suspend fun refresh(lists: List<BrowserFilterList>, client: OkHttpClient) {
        try {
            if (update(lists, client)) install(lists)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Keeping active browser filters" }
        }
    }

    private suspend fun update(lists: List<BrowserFilterList>, client: OkHttpClient): Boolean = coroutineScope {
        val downloader = client.newBuilder()
            .cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
            .followSslRedirects(false)
            .callTimeout(12.seconds)
            .build()
        lists.map { list ->
            async {
                try {
                    list.update(downloader)
                } catch (e: IOException) {
                    logcat(LogPriority.WARN, e) { "Could not update ${list.file.name}" }
                    false
                }
            }
        }.awaitAll().any { it }
    }

    private suspend fun install(lists: List<BrowserFilterList>) {
        val (easylist, abpvn) = lists.map { if (it.file.isFile) it.file.readText() else "" }
        check(easylist.isNotEmpty() || abpvn.isNotEmpty()) { "No browser filters available" }
        withContext(Dispatchers.Default) {
            check(nativePrepare(easylist, abpvn)) { "Browser adblock initialization failed" }
            ready = true
        }
    }

    /** documentUrl is the calling window's volatile navigation snapshot, never WebView.url here. */
    fun intercept(request: WebResourceRequest, documentUrl: String?): WebResourceResponse? {
        val url = request.url.toString()
        if (!ready || !eligible(request.isForMainFrame, url, documentUrl)) return null
        if (!nativeShouldBlock(
                url,
                requireNotNull(documentUrl),
                resourceType(url, request.requestHeaders),
                request.method,
            )
        ) {
            return null
        }
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            204,
            "No Content",
            emptyMap(),
            ByteArrayInputStream(byteArrayOf()),
        )
    }

    internal fun eligible(mainFrame: Boolean, url: String, documentUrl: String?): Boolean =
        !mainFrame && isHttp(url) && documentUrl != null && isHttp(documentUrl)

    private fun isHttp(url: String): Boolean = runCatching {
        val uri = URI(url)
        (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && !uri.host.isNullOrBlank()
    }.getOrDefault(false)

    internal fun resourceType(url: String, headers: Map<String, String>): String {
        fun header(
            name: String,
        ) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.lowercase(Locale.ROOT)
        when (header("Sec-Fetch-Dest")) {
            "script", "worker", "sharedworker", "serviceworker", "audioworklet", "paintworklet" -> return "script"
            "style" -> return "stylesheet"
            "image" -> return "image"
            "font" -> return "font"
            "audio", "video", "track" -> return "media"
            "iframe", "frame", "document" -> return "subdocument"
            "object", "embed" -> return "object"
        }
        if (header("X-Requested-With") == "xmlhttprequest") return "xmlhttprequest"
        val accept = header("Accept").orEmpty()
        if (accept.startsWith("image/")) return "image"
        if (accept.startsWith("text/css")) return "stylesheet"
        // WebView does not expose Chromium's resource type. Suffixes are only a fallback;
        // extensionless fetch/XHR, nested-frame initiators and redirect hops remain unknown.
        return when (url.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase(Locale.ROOT)) {
            "js", "mjs" -> "script"
            "css" -> "stylesheet"
            "png", "jpg", "jpeg", "gif", "webp", "avif", "svg", "ico" -> "image"
            "woff", "woff2", "ttf", "otf" -> "font"
            "mp4", "webm", "mp3", "m4a", "ogg", "wav" -> "media"
            else -> "other"
        }
    }

    @JvmStatic
    private external fun nativePrepare(easylist: String, abpvn: String): Boolean

    @JvmStatic
    private external fun nativeShouldBlock(
        url: String,
        documentUrl: String,
        resourceType: String,
        method: String,
    ): Boolean
}
