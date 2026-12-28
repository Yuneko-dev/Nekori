package eu.kanade.tachiyomi.jsruntime

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import eu.kanade.tachiyomi.util.system.setUserAgent
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

@SuppressLint("SetJavaScriptEnabled")
internal class PluginWebViewPage(
    context: Context,
    bootstrap: String,
    userAgent: String,
    navigationOrigin: String? = null,
    session: PluginWebViewSession,
    private val failed: (String, String) -> Unit,
) {
    private val origin = navigationOrigin?.toHttpUrl()?.also { require('*' !in it.host) }
    private val originRules = setOf(navigationOrigin ?: "*")
    private val view = WebView(MutableContextWrapper(context.applicationContext))
    val ui = PluginWebViewUi(view, session, failed)
    private val scripts = mutableListOf<ScriptHandler>()
    private val evaluations = mutableMapOf<String, Pair<String, CompletableDeferred<String?>>>()
    private var document: String? = null
    private val retiredDocuments = ArrayDeque<String>()

    @Volatile
    private var load: CompletableDeferred<String?>? = null
    private var waitUntil = "domcontentloaded"
    private var dead = false
    private var httpStatus = 0
    private var htmlBaseUrl: String? = null

    init {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
        }
        view.setUserAgent(userAgent)
        val metrics = context.resources.displayMetrics
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, android.view.View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
        WebViewCompat.addWebMessageListener(view, TRANSPORT, originRules) { _, message, source, mainFrame, _ ->
            // A website can only report page results, never invoke plugin/native operations.
            if (!mainFrame || dead || source.scheme !in setOf("http", "https")) return@addWebMessageListener
            if (origin != null && !matchesOrigin(source.toString())) return@addWebMessageListener
            val wire = message.data ?: return@addWebMessageListener
            val event = runCatching { JSONObject(wire) }.getOrNull() ?: return@addWebMessageListener
            val generation = event.optString("documentId")
            when (event.optString("kind")) {
                "boot" -> if (document == null && generation.isNotBlank() &&
                    generation !in retiredDocuments
                ) {
                    document = generation
                }
                "domcontentloaded", "load" -> if (generation == document &&
                    (event.optString("kind") == waitUntil || event.optString("kind") == "load")
                ) {
                    load?.complete(JSONObject().put("status", httpStatus).toString())
                }
                "result" -> if (generation == document) {
                    val pending = evaluations.remove(event.optString("requestId"))
                    if (pending?.first == generation) pending.second.complete(wire)
                }
            }
        }
        scripts += WebViewCompat.addDocumentStartJavaScript(view, bootstrap, originRules)
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR &&
                    message.sourceId().contains("nekori-webview-evaluate-")
                ) {
                    val id = message.sourceId().substringAfter("nekori-webview-evaluate-").substringBefore(".js")
                    evaluations.remove(id)?.second?.completeExceptionally(
                        IllegalStateException("WEBVIEW_SCRIPT: " + message.message()),
                    )
                }
                return true
            }
        }
        view.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                retireDocument()
                val target = url.toHttpUrlOrNull()
                if (target != null && target != htmlBaseUrl?.toHttpUrlOrNull()) htmlBaseUrl = null
                ui.navigation(url.takeIf { htmlBaseUrl == null && target != null }, true)
                // Some redirects are only visible here, after the initial request.
                if (origin != null && blockNavigation(url)) view.stopLoading()
            }
            override fun onPageFinished(view: WebView, url: String) {
                ui.navigation(ui.state.url, false)
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (origin != null && request.isForMainFrame) return blockNavigation(request.url.toString())
                return request.url.scheme !in setOf("http", "https")
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // POST skips shouldOverrideUrlLoading. Leave ordinary pages (including loadHtml's data URL) alone.
                if (origin == null || !request.isForMainFrame || !blockNavigation(request.url.toString())) return null
                return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), null)
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    ui.navigation(ui.state.url, false)
                    load?.completeExceptionally(
                        IllegalStateException("WEBVIEW_NETWORK: Page failed to load"),
                    )
                }
            }
            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                response: WebResourceResponse,
            ) {
                if (request.isForMainFrame) httpStatus = response.statusCode
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                failed("WEBVIEW_RENDERER_GONE", "Plugin WebView renderer stopped")
                return true
            }
        }
    }

    suspend fun command(input: JSONObject): String? {
        check(!dead) { "WEBVIEW_CLOSED: WebView has ended" }
        when (input.getString("kind")) {
            "load", "loadHtml" -> {
                check(load?.isCompleted != false) { "WEBVIEW_BUSY: Navigation is in progress" }
                retireDocument()
                waitUntil = input.getString("waitUntil")
                val pending = CompletableDeferred<String?>().also { load = it }
                try {
                    if (input.getString("kind") == "load") {
                        htmlBaseUrl = null
                        ui.navigation(input.getString("url"), true)
                        val headers = input.getJSONObject("headers")
                        view.loadUrl(
                            input.getString("url"),
                            headers.keys().asSequence().associateWith {
                                headers.getString(it)
                            },
                        )
                    } else {
                        htmlBaseUrl = input.getString("baseURL")
                        ui.navigation(null, true)
                        view.loadDataWithBaseURL(
                            input.getString("baseURL"),
                            input.getString("html"),
                            "text/html",
                            "UTF-8",
                            null,
                        )
                    }
                    return pending.await()
                } finally {
                    if (load === pending) load = null
                }
            }
            "evaluate" -> {
                val generation = checkNotNull(document) { "WEBVIEW_NAVIGATION_CHANGED: Document is not ready" }
                val id = input.getString("requestId")
                val pending = CompletableDeferred<String?>()
                check(!evaluations.containsKey(id))
                evaluations[id] = generation to pending
                try {
                    view.evaluateJavascript(
                        input.getString("script") + "\n//# sourceURL=nekori-webview-evaluate-$id.js",
                        null,
                    )
                    return pending.await()
                } finally {
                    evaluations.remove(id)
                }
            }
            "addInitScript" -> scripts.add(
                WebViewCompat.addDocumentStartJavaScript(view, input.getString("script"), originRules),
            )
            "show" -> ui.show()
            "hide" -> ui.hide()
            else -> error("Unsupported WebView command")
        }
        return null
    }

    private fun matchesOrigin(url: String): Boolean {
        val expected = origin ?: return false
        val target = url.toHttpUrlOrNull() ?: return false
        return target.scheme == expected.scheme && target.host == expected.host && target.port == expected.port
    }

    private fun blockNavigation(url: String): Boolean {
        if (url == "about:blank" || matchesOrigin(url)) return false
        // Interception runs on WebView's IO thread. Only a one-shot hidden fetch has an origin.
        val pending = load
        if (pending?.completeExceptionally(IllegalStateException("$BLOCKED: $REASON")) != true) {
            Handler(Looper.getMainLooper()).post {
                if (!dead && load == null) failed(BLOCKED, REASON)
            }
        }
        return true
    }

    private fun retireDocument() {
        document?.let {
            retiredDocuments.addLast(it)
            if (retiredDocuments.size > 8) retiredDocuments.removeFirst()
        }
        document = null
        httpStatus = 0
        failEvaluations("WEBVIEW_NAVIGATION_CHANGED: Document navigated")
    }
    private fun failEvaluations(message: String) {
        evaluations.values.toList().forEach { it.second.completeExceptionally(IllegalStateException(message)) }
        evaluations.clear()
    }
    fun close() {
        if (dead) return
        dead = true
        retireDocument()
        load?.completeExceptionally(IllegalStateException("WEBVIEW_CLOSED: WebView has ended"))
        ui.close()
        scripts.forEach(ScriptHandler::remove)
        WebViewCompat.removeWebMessageListener(view, TRANSPORT)
        view.stopLoading()
        view.destroy()
    }
    companion object {
        private const val BLOCKED = "WEBVIEW_NAVIGATION_BLOCKED"
        private const val REASON = "Blocked cross-origin navigation"
        const val TRANSPORT = "__nekoriWebViewTransport"
    }
}
