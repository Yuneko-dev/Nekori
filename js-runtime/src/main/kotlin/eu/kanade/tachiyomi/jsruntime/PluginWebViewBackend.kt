package eu.kanade.tachiyomi.jsruntime

import android.content.Context
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Main-thread native resource owner. No source-format or compatibility logic lives here. */
internal class PluginWebViewBackend(
    private val context: Context,
    private val defaultUserAgent: () -> String,
    private val maxPages: () -> Int,
    private val closed: (String, String, String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pages = mutableMapOf<String, PluginWebViewPage>()

    fun dispatch(action: suspend () -> String?, success: (String?) -> Unit, failure: (Throwable) -> Unit) {
        scope.launch {
            runCatching { action() }.onSuccess(success).onFailure(failure)
        }
    }

    fun open(id: String, options: JSONObject) {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            "WEBVIEW_UNSUPPORTED: Document-start is required"
        }
        check(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            "WEBVIEW_UNSUPPORTED: Web messaging is required"
        }
        require(id.isNotBlank() && !pages.containsKey(id)) { "Invalid or duplicate WebView id" }
        check(pages.size < maxPages().coerceAtLeast(1)) { "WEBVIEW_LIMIT: Too many plugin WebViews" }
        val page = PluginWebViewPage(
            context,
            options.getString("bootstrap"),
            options.optString("userAgent").ifBlank(defaultUserAgent),
            if (options.isNull("navigationOrigin")) null else options.getString("navigationOrigin"),
            PluginWebViewSession(id, options.getString("pluginId"), options.getString("pluginName")),
        ) { code, message ->
            pages.remove(id)?.let {
                try {
                    closed(id, code, message)
                } finally {
                    it.close()
                }
            }
        }
        pages[id] = page
        if (options.getBoolean("interactive")) PluginWebViewSessions.register(page.ui)
    }

    suspend fun command(id: String, command: JSONObject): String? =
        checkNotNull(pages[id]) { "WEBVIEW_CLOSED: WebView has ended" }.command(command)

    fun close(id: String) {
        pages.remove(id)?.close()
    }

    fun closeAll() {
        scope.launch {
            pages.keys.toList().forEach(::close)
        }
    }
}
