package eu.kanade.presentation.webview

import android.graphics.Bitmap
import android.os.Handler
import android.os.Message
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView

internal class BrowserChrome(private val window: BrowserWindow) : WebChromeClient() {
    override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
        window.favicon = icon
    }

    override fun onProgressChanged(view: WebView, newProgress: Int) {
        window.progress = newProgress
    }

    override fun onReceivedTitle(view: WebView, title: String?) {
        window.title = title
    }

    override fun onCreateWindow(
        view: WebView,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message,
    ): Boolean {
        if (window.tab.browser.strict || !isUserGesture || !window.active) return false
        window.tab.openPopup(window, resultMsg)
        return true
    }

    override fun onCloseWindow(view: WebView) {
        if (window.tab.windows.firstOrNull() !== window) window.tab.closeWindow(window, closeChildren = false)
    }

    override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        if (!window.active) result.confirm()
        return !window.active
    }

    override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        if (!window.active) result.cancel()
        return !window.active
    }

    override fun onJsPrompt(
        view: WebView,
        url: String?,
        message: String?,
        defaultValue: String?,
        result: JsPromptResult,
    ): Boolean {
        if (!window.active) result.cancel()
        return !window.active
    }
}

internal fun BrowserWindow.installLinkMenu() {
    view.setOnLongClickListener {
        val hit = view.hitTestResult
        when (hit.type) {
            WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                link = hit.extra?.let(BrowserUrl::parse)
                link != null
            }
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                // The hit result contains the image URL. Ask WebView for its enclosing link.
                val page = this.url
                val handler = Handler(view.handler.looper) {
                    if (active && page == url) link = it.data.getString("url")?.let(BrowserUrl::parse)
                    true
                }
                view.requestFocusNodeHref(handler.obtainMessage())
                true
            }
            else -> false
        }
    }
}
