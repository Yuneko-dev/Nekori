package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.webkit.WebView
import androidx.annotation.UiThread
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * A single WebView's document-start registration. The lifecycle caller must replace this before each
 * fresh document and clear it before skeleton/error/unexpected navigation/destruction, never on append.
 * Shared by the live reader and the independent headless media document.
 */
internal class NovelReaderDocumentStartScript(
    private val isSupported: () -> Boolean,
    private val addScript: (String, Set<String>) -> ScriptHandler,
) {
    constructor(webView: WebView) : this(
        isSupported = { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) },
        addScript = { script, origins -> WebViewCompat.addDocumentStartJavaScript(webView, script, origins) },
    )

    private var handler: ScriptHandler? = null

    /** Must finish successfully before issuing the owning document's load/navigation. */
    @UiThread
    fun replaceForDocument(policy: NovelReaderDocumentPolicy) {
        clear()
        val source = policy.injectDocumentStartJavaScript ?: return
        check(isSupported()) {
            "This chapter requires Android System WebView document-start script support; update WebView"
        }
        // AndroidX matches child frames too. Guard author code without eval, a DOM command, or a late hook.
        // The newline before the closing guard also prevents a trailing source line-comment swallowing it.
        handler = addScript("if (window === window.top) {\n$source\n}\n", setOf(policy.origin))
    }

    /** Stops registration for future documents; it does not undo already-executed author code. */
    @UiThread
    fun clear() {
        val previous = handler ?: return
        previous.remove()
        handler = null
    }
}
