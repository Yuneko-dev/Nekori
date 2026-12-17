package eu.kanade.tachiyomi.jsruntime

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.Uri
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
import okhttp3.HttpUrl
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

@SuppressLint("SetJavaScriptEnabled")
internal class PluginWebViewPage(
    context: Context,
    bootstrap: String,
    userAgent: String,
    allowedOrigin: String? = null,
    failed: (String, String) -> Unit,
) {
    private val originRule: String? = allowedOrigin?.let {
        requireNotNull(normalizeOrigin(it)) { "Invalid allowedOrigin" }
    }
    private val originRules: Set<String> = if (originRule != null) setOf(originRule) else setOf("*")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val navigationEpoch = AtomicLong(0)
    private val blockedEpoch = AtomicLong(-1)
    private val view = WebView(MutableContextWrapper(context.applicationContext))
    private val ui = PluginWebViewUi(view, failed)
    private val scripts = mutableListOf<ScriptHandler>()
    private val evaluations = mutableMapOf<String, Pair<String, CompletableDeferred<String?>>>()
    private var document: String? = null
    private val retiredDocuments = ArrayDeque<String>()
    private var load: CompletableDeferred<String?>? = null
    private var waitUntil = "domcontentloaded"
    private var dead = false
    private var httpStatus = 0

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
        WebViewCompat.addWebMessageListener(view, TRANSPORT, originRules) { _, message, origin, mainFrame, _ ->
            // A website can only report page results, never invoke plugin/native operations.
            if (!mainFrame || dead) return@addWebMessageListener
            val normalizedOrigin = normalizeOrigin(origin) ?: return@addWebMessageListener
            if (originRule != null && normalizedOrigin != originRule) return@addWebMessageListener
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
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase(Locale.US)
                val disallowedScheme = scheme !in setOf("http", "https")
                if (!request.isForMainFrame) {
                    return disallowedScheme
                }
                if (disallowedScheme || (originRule != null && !matchesAllowedOrigin(request.url))) {
                    if (load?.isCompleted == false) {
                        failBlockedNavigation(navigationEpoch.get())
                    }
                    return true
                }
                return false
            }
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                if (request.isForMainFrame && originRule != null && !matchesAllowedOrigin(request.url)) {
                    postBlockedNavigation(navigationEpoch.get())
                    return WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        403,
                        "Blocked",
                        emptyMap(),
                        ByteArray(0).inputStream(),
                    )
                }
                return null
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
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
        when (val kind = input.getString("kind")) {
            "load", "loadHtml" -> {
                check(load?.isCompleted != false) { "WEBVIEW_BUSY: Navigation is in progress" }
                val targetUrl = if (kind == "load") input.getString("url") else input.getString("baseURL")
                val parsedTarget = Uri.parse(targetUrl)
                if (kind == "load") {
                    check(normalizeOrigin(parsedTarget) != null) { BLOCKED_NAVIGATION_MESSAGE }
                }
                check(originRule == null || matchesAllowedOrigin(parsedTarget)) {
                    BLOCKED_NAVIGATION_MESSAGE
                }
                navigationEpoch.incrementAndGet()
                retireDocument()
                waitUntil = input.getString("waitUntil")
                val pending = CompletableDeferred<String?>().also { load = it }
                try {
                    if (kind == "load") {
                        val headers = input.getJSONObject("headers")
                        view.loadUrl(
                            targetUrl,
                            headers.keys().asSequence().associateWith {
                                headers.getString(it)
                            },
                        )
                    } else {
                        view.loadDataWithBaseURL(
                            targetUrl,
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
                if (isNavigationBlocked()) error(BLOCKED_NAVIGATION_MESSAGE)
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

    private fun matchesAllowedOrigin(uri: Uri?): Boolean =
        originRule != null && normalizeOrigin(uri) == originRule

    private fun isNavigationBlocked(): Boolean = blockedEpoch.get() == navigationEpoch.get()

    private fun markBlockedNavigation(epoch: Long) {
        blockedEpoch.updateAndGet { current -> maxOf(current, epoch) }
    }

    private fun postBlockedNavigation(epoch: Long) {
        markBlockedNavigation(epoch)
        // shouldInterceptRequest runs on a WebView IO thread; fail pending state on the main thread.
        if (Looper.myLooper() == mainHandler.looper) {
            failBlockedNavigation(epoch)
        } else {
            mainHandler.post { failBlockedNavigation(epoch) }
        }
    }

    private fun failBlockedNavigation(expectedEpoch: Long) {
        if (dead || navigationEpoch.get() != expectedEpoch) return
        markBlockedNavigation(expectedEpoch)
        val error = IllegalStateException(BLOCKED_NAVIGATION_MESSAGE)
        load?.completeExceptionally(error)
        failEvaluations(BLOCKED_NAVIGATION_MESSAGE)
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
        const val TRANSPORT = "__nekoriWebViewTransport"
        internal const val BLOCKED_NAVIGATION_MESSAGE =
            "WEBVIEW_NAVIGATION_BLOCKED: Navigation to disallowed origin blocked"

        internal fun normalizeOrigin(url: String): String? {
            if (url.isEmpty() || url.trim() != url || url.any { it < ' ' || it == '\u007f' }) return null
            val schemeEnd = url.indexOf("://")
            if (schemeEnd <= 0) return null
            val scheme = url.substring(0, schemeEnd).lowercase(Locale.US)
            if (scheme != "http" && scheme != "https") return null
            val authority = url.substring(schemeEnd + 3).substringBefore('/').substringBefore('?').substringBefore('#')
            if (authority.isEmpty() || authority.any { it <= ' ' || it == '@' || it == '\\' }) return null
            val (rawHost, rawPort) = splitAuthority(authority) ?: return null
            if (rawHost.isEmpty() || rawHost.any { it <= ' ' || it in "*/\\?#@" }) return null
            val port = rawPort?.let { token ->
                if (token.isEmpty() || !token.all { it in '0'..'9' }) return null
                token.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            }
            val canonicalHost = try {
                HttpUrl.Builder().scheme(scheme).host(rawHost).build().host
            } catch (_: IllegalArgumentException) {
                return null
            }
            val serializedHost = formatOriginHost(rawHost, canonicalHost) ?: return null
            val defaultPort = if (scheme == "https") 443 else 80
            val explicitPort = port?.takeUnless { it == defaultPort }
            return "$scheme://$serializedHost${explicitPort?.let { ":$it" }.orEmpty()}"
        }

        internal fun normalizeOrigin(uri: Uri?): String? {
            val scheme = uri?.scheme?.lowercase(Locale.US) ?: return null
            if (scheme != "http" && scheme != "https") return null
            val authority = uri.encodedAuthority ?: return null
            return normalizeOrigin("$scheme://$authority")
        }

        private fun splitAuthority(authority: String): Pair<String, String?>? {
            if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                if (close <= 1) return null
                val host = authority.substring(0, close + 1)
                val suffix = authority.substring(close + 1)
                return when {
                    suffix.isEmpty() -> host to null
                    suffix.startsWith(':') -> host to suffix.substring(1)
                    else -> null
                }
            }
            if (']' in authority) return null
            val colon = authority.indexOf(':')
            if (colon < 0) return authority to null
            if (authority.indexOf(':', colon + 1) >= 0) return null
            return authority.substring(0, colon) to authority.substring(colon + 1)
        }

        private fun formatOriginHost(rawHost: String, canonicalHost: String): String? = when {
            ':' in canonicalHost -> "[$canonicalHost]"
            ':' in rawHost -> {
                // OkHttp may unmap IPv4-mapped IPv6 into dotted IPv4; keep IPv6 origin syntax.
                val parts = canonicalHost.split('.').map { it.toIntOrNull() ?: return null }
                if (parts.size != 4) return null
                val high = ((parts[0] shl 8) or parts[1]).toString(16)
                val low = ((parts[2] shl 8) or parts[3]).toString(16)
                "[::ffff:$high:$low]"
            }
            else -> canonicalHost
        }
    }
}
