package eu.kanade.tachiyomi.jsruntime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume

/**
 * Reads a page the way a browser shows it, for plugins whose site builds its text with JavaScript
 * or sits behind a Cloudflare check that passes on its own.
 *
 * One WebView serves the whole process and handles one page at a time. It is made on first use,
 * is not attached to any screen (so it keeps working while the app is in the background, during
 * downloads and library updates), and is destroyed after [WebViewFetchPolicy.IDLE_TEARDOWN_MS]
 * unused. It shares the app's cookie store, so a Cloudflare clearance it earns also serves the
 * plugin's ordinary requests. Trackers, images, media, fonts and style sheets are not loaded, and
 * the top frame may not leave the plugin site's origin.
 */
internal class HiddenWebViewFetcher private constructor(
    private val context: Context,
    private val defaultUserAgent: () -> String,
) {

    data class Result(val ok: Boolean, val url: String, val title: String, val html: String)

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var webView: WebView? = null
    private var teardown: Job? = null

    /** The origin the current page must stay on; read on the main thread by the client. */
    @Volatile
    private var allowedOrigin: String? = null

    /**
     * Loads [url] and returns its HTML once it is ready: loaded, past any Cloudflare check, and,
     * when [waitForSelector] is given, with text in an element it matches. At [timeoutMs] the page
     * is returned as it stands with `ok = false`. [url] must be http(s); the caller checks it
     * against the plugin's site.
     */
    suspend fun fetch(
        url: String,
        waitForSelector: String?,
        timeoutMs: Long,
        settleMs: Long,
        userAgent: String?,
    ): Result = mutex.withLock {
        val origin = requireNotNull(WebViewFetchPolicy.originOf(url)) { "fetchViaWebview: unsupported URL" }
        withContext(Dispatchers.Main.immediate) {
            teardown?.cancel()
            try {
                val view = webView ?: createWebView().also { webView = it }
                allowedOrigin = origin
                view.settings.userAgentString = userAgent?.takeIf { it.isNotBlank() } ?: defaultUserAgent()
                view.onResume()
                // Awaited, so the mark lands on the page being left and not on the one requested.
                view.evaluate(WebViewFetchPolicy.MARK_LEFT_SCRIPT)
                view.loadUrl(url)

                val probe = WebViewFetchPolicy.probeScript(waitForSelector)
                val waitsForSelector = !waitForSelector.isNullOrBlank()
                val ready = withTimeoutOrNull(timeoutMs) {
                    while (!view.isReady(probe, waitsForSelector)) delay(WebViewFetchPolicy.POLL_INTERVAL_MS)
                    true
                } ?: false
                if (ready && settleMs > 0) delay(settleMs)

                val page = view.evaluate(WebViewFetchPolicy.EXTRACT_SCRIPT)?.let(WebViewFetchPolicy::decodeObject)
                Result(
                    ok = ready,
                    url = page.string("url").ifEmpty { url },
                    title = page.string("title"),
                    html = page.string("html"),
                )
            } finally {
                allowedOrigin = null
                webView?.run {
                    stopLoading()
                    loadUrl("about:blank")
                    onPause()
                }
                scheduleTeardown()
            }
        }
    }

    private fun scheduleTeardown() {
        teardown?.cancel()
        teardown = scope.launch {
            delay(WebViewFetchPolicy.IDLE_TEARDOWN_MS)
            if (mutex.tryLock()) {
                try {
                    webView?.destroy()
                    webView = null
                } finally {
                    mutex.unlock()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = WebView(context).apply {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadsImagesAutomatically = false
            blockNetworkImage = true
            mediaPlaybackRequiresUserGesture = true
            cacheMode = WebSettings.LOAD_DEFAULT
            setGeolocationEnabled(false)
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        val view = this
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val origin = allowedOrigin ?: return true
                // Returning true cancels the navigation.
                return !WebViewFetchPolicy.isSameOrigin(request.url.toString(), origin)
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                if (request.isForMainFrame) return null
                return if (WebViewFetchPolicy.isBlockedResource(request.url.toString())) EMPTY_RESPONSE() else null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                val origin = allowedOrigin ?: return
                if (url != null && url != "about:blank" && !WebViewFetchPolicy.isSameOrigin(url, origin)) {
                    // A redirect the main-frame check did not see (a server-side 30x).
                    logcat { "fetchViaWebview left $origin for $url; stopping" }
                    view.stopLoading()
                }
            }
        }
    }

    private suspend fun WebView.isReady(probe: String, waitsForSelector: Boolean): Boolean =
        WebViewFetchPolicy.isReady(evaluate(probe)?.let(WebViewFetchPolicy::decodeObject), waitsForSelector)

    private suspend fun WebView.evaluate(script: String): String? = suspendCancellableCoroutine { cont ->
        evaluateJavascript(script) { value -> if (cont.isActive) cont.resume(value) }
    }

    companion object {
        @Volatile
        private var instance: HiddenWebViewFetcher? = null

        fun get(context: Context, defaultUserAgent: () -> String): HiddenWebViewFetcher =
            instance ?: synchronized(this) {
                instance ?: HiddenWebViewFetcher(context.applicationContext, defaultUserAgent).also { instance = it }
            }

        @Suppress("FunctionName")
        private fun EMPTY_RESPONSE() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

        private fun JsonObject?.string(key: String): String =
            (this?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    }
}
