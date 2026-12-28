package eu.kanade.presentation.webview

import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.util.UUID

/** Per-window suggestions. Native onCreateWindow must still reject every popup while Strict is on. */
internal class PopupBlocker(
    private val webView: WebView,
    private val isCurrentWindow: () -> Boolean,
    private val onProposal: (Proposal?) -> Unit,
) {
    private var enabled = false
    private var closed = false
    private var loading = false
    private var generation = 0L
    private var session: String? = null
    private var script: ScriptHandler? = null
    private var listenerInstalled = false
    private var verifying = false
    private var pending: Proposal? = null

    inner class Proposal internal constructor(val url: String, private val page: String, private val revision: Long) {
        /** Returns exactly the displayed destination once, while its originating document is current. */
        fun consume(): String? {
            if (pending !== this) return null
            val valid = canSuggest() && generation == revision && BrowserUrl.parse(webView.url.orEmpty()) == page
            invalidate()
            return url.takeIf { valid }
        }
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value || closed) return
        enabled = value
        invalidate()
        if (!value) {
            removeHooks()
            return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            return
        }
        val identity = UUID.randomUUID().toString()
        session = identity
        // Unsupported or failed injection only removes suggestions; the native gate stays closed.
        runCatching {
            WebViewCompat.addWebMessageListener(
                webView,
                PopupBlockerScript.TRANSPORT,
                setOf("*"),
            ) { view, message, origin, mainFrame, _ ->
                if (view === webView && mainFrame && session == identity &&
                    message.type == WebMessageCompat.TYPE_STRING &&
                    BrowserUrl.origin(origin.toString()) == BrowserUrl.origin(webView.url.orEmpty())
                ) {
                    receive(message.data.orEmpty(), identity)
                }
            }
            listenerInstalled = true
            val source = PopupBlockerScript.install(identity)
            script = WebViewCompat.addDocumentStartJavaScript(webView, source, setOf("*"))
            // Registration affects future loads; switching Strict on also covers the live document.
            webView.evaluateJavascript(source, null)
        }.onFailure { removeHooks() }
    }

    fun onPageStarted() {
        loading = true
        invalidate()
    }

    fun onPageFinished() {
        loading = false
    }

    fun onHistoryChanged() = invalidate()

    /** Also called when the owning tab loses focus or the user denies a suggestion. */
    fun invalidate() {
        generation++
        verifying = false
        if (pending != null) {
            pending = null
            onProposal(null)
        }
    }

    fun close() {
        if (closed) return
        setEnabled(false)
        invalidate()
        closed = true
    }

    private fun canSuggest() = enabled && !closed && !loading && isCurrentWindow()

    private fun receive(wire: String, identity: String) {
        if (!canSuggest() || pending != null || verifying || wire.length > 32_768) return
        val data = runCatching { JSONObject(wire) }.getOrNull() ?: return
        if (data.optString("session") != identity) return
        val documentId = data.optString("documentId").takeIf { it.isNotBlank() && it.length <= 128 } ?: return
        val destination = BrowserUrl.parse(data.optString("url")) ?: return
        val rawPage = data.optString("page")
        val page = BrowserUrl.parse(rawPage) ?: return
        if (page != BrowserUrl.parse(webView.url.orEmpty())) return
        val revision = generation
        verifying = true
        // A late message from a previous document (even at the same URL/origin) is only a suggestion.
        // Verify it against the live document before exposing any native action.
        val check = """
            (() => {
              const state = window.${PopupBlockerScript.STATE};
              return state?.session === ${JSONObject.quote(identity)} &&
                state.documentId === ${JSONObject.quote(documentId)} && location.href === ${JSONObject.quote(rawPage)};
            })()
        """.trimIndent()
        webView.evaluateJavascript(check) { result ->
            if (generation != revision || session != identity) return@evaluateJavascript
            verifying = false
            if (result != "true" || !canSuggest() || pending != null ||
                page != BrowserUrl.parse(webView.url.orEmpty())
            ) {
                return@evaluateJavascript
            }
            pending = Proposal(destination, page, revision)
            onProposal(pending)
        }
    }

    private fun removeHooks() {
        val previous = session
        session = null
        script?.remove()
        script = null
        if (listenerInstalled) {
            WebViewCompat.removeWebMessageListener(webView, PopupBlockerScript.TRANSPORT)
            listenerInstalled = false
        }
        // ScriptHandler.remove only affects future documents. Restore this document's exact original.
        if (previous != null) webView.evaluateJavascript(PopupBlockerScript.cleanup(previous), null)
    }
}
