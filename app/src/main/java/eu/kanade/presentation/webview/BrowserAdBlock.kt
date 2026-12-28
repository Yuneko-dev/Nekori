package eu.kanade.presentation.webview

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.annotation.Keep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale

/** Offline network filtering for user Browser windows only. Never install a ServiceWorkerClient. */
@Keep
object BrowserAdBlock {
    private val preparation = Mutex()

    @Volatile
    private var ready = false

    /** Call before a window's first load/transport handoff; parsing never runs on a request thread. */
    suspend fun prepare(context: Context) = withContext(Dispatchers.Default) {
        preparation.withLock {
            if (ready) return@withLock
            System.loadLibrary("nekori_adblock")
            val lists = context.applicationContext.assets
            val easylist = lists.open("browser-adblock/easylist.txt").bufferedReader().use { it.readText() }
            val abpvn = lists.open("browser-adblock/abpvn.txt").bufferedReader().use { it.readText() }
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
