package eu.kanade.presentation.webview

import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import eu.kanade.tachiyomi.ui.webview.withDefaultUserAgent
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.i18n.MR

/** Owns both clients for one live document stack, including while another tab is selected. */
internal class BrowserWindow(val tab: BrowserTab, val allowedOrigin: String?, initialTitle: String? = null) {
    private val context = MutableContextWrapper(tab.context)
    val view = WebView(context).apply {
        setDefaultSettings()
        settings.allowFileAccess = false
        settings.allowContentAccess = false
    }
    private val storage = BrowserStorage(view, allowedOrigin) { tab.saveStorage?.invoke(it) }
    private val userAgent = BrowserUserAgent(view, tab.userAgent)
    private var desktop = tab.desktop
    private var headers = emptyMap<String, String>().withDefaultUserAgent(userAgent.apply(desktop))
    private var closed = false
    private var rendererGone = false
    private var destroyed = false
    val active get() = !closed && tab.browser.current?.window === this && view.isAttachedToWindow

    var url by mutableStateOf<String?>(null)
        private set
    var title by mutableStateOf(initialTitle)
    var favicon by mutableStateOf<Bitmap?>(null)
    var link by mutableStateOf<String?>(null)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var progress by mutableIntStateOf(0)
    var cloudflare by mutableStateOf(false)
    var proposal by mutableStateOf<PopupBlocker.Proposal?>(null)
    val blocker = PopupBlocker(view, { active }) { proposal = it }

    @Volatile private var documentUrl: String? = null

    @Volatile var filter = tab.browser.adBlock

    init {
        view.webViewClient = Client()
        view.webChromeClient = BrowserChrome(this)
        installLinkMenu()
        blocker.setEnabled(tab.browser.strict)
    }

    fun attach(container: ViewGroup) {
        if (closed) return
        context.baseContext = container.context
        container.addView(view)
    }

    fun detach(container: ViewGroup) {
        if (view.parent !== container) return
        link = null
        blocker.invalidate()
        captureStorage()
        view.clearFocus()
        container.removeView(view)
        context.baseContext = tab.context
    }

    fun captureStorage() {
        if (!closed && tab.saveStorage != null) storage.capture()
    }

    fun load(target: String) {
        storage.invalidate()
        blocker.invalidate()
        url = target
        documentUrl = target
        view.loadUrl(target, headers)
    }

    fun applyDesktop() {
        if (desktop == tab.desktop) return
        desktop = tab.desktop
        view.stopLoading()
        headers = headers.withDefaultUserAgent(userAgent.apply(desktop))
        url?.let(BrowserUrl::parse)?.let(::load)
    }

    fun close() {
        if (closed) return
        closed = true
        (view.parent as? ViewGroup)?.removeView(view)
        context.baseContext = tab.context
        storage.invalidate()
        if (rendererGone) {
            destroy()
        } else {
            blocker.close()
            userAgent.close()
            if (tab.saveStorage != null) storage.capture(::destroy) else destroy()
        }
    }

    private fun destroy() {
        if (destroyed) return
        destroyed = true
        view.destroy()
    }

    private fun updateNavigation(location: String?) {
        if (closed) return
        if (location != null) {
            url = location
            documentUrl = location
        }
        canGoBack = view.canGoBack()
        canGoForward = view.canGoForward()
    }

    private inner class Client : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            this@BrowserWindow.favicon = favicon
            link = null
            blocker.onPageStarted()
            storage.invalidate()
            updateNavigation(url)
            cloudflare = false
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            blocker.onHistoryChanged()
            updateNavigation(url)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (closed || view.url != url) return
            updateNavigation(url)
            blocker.onPageFinished()
            captureStorage()
            view.evaluateJavascript(
                """!!window._cf_chl_opt || document.documentElement.outerHTML.includes("Ray ID is")""",
            ) { if (!closed && this@BrowserWindow.url == url) cloudflare = it == "true" }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (closed) return true
            return request.isForMainFrame && request.url.scheme !in setOf("http", "https", "about")
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
            if (filter) BrowserAdBlock.intercept(request, documentUrl) else null

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            rendererGone = true
            if (closed) {
                destroy()
            } else {
                tab.context.toast(MR.strings.information_webview_crashed, Toast.LENGTH_LONG)
                tab.closeWindow(this@BrowserWindow)
            }
            return true
        }
    }
}
