package eu.kanade.presentation.webview

import android.content.Context
import android.os.Message
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import eu.kanade.tachiyomi.ui.webview.WebViewViewModel
import java.util.UUID

/** A user tab owns its child windows. Plugin WebViews never enter this stack. */
internal class BrowserTab(
    val context: Context,
    val userAgent: String,
    val browser: WebViewViewModel,
) {
    val id = UUID.randomUUID().toString()
    val windows = mutableStateListOf<BrowserWindow>()
    val window get() = windows.lastOrNull()
    private class Navigation(val target: BrowserWindow?, val url: String, val title: String?)
    private var pending by mutableStateOf<Navigation?>(null)
    val pendingUrl get() = pending?.url
    var desktop by mutableStateOf(false)
        private set
    var storageOrigin: String? = null
    var saveStorage: ((String) -> Unit)? = null

    fun requestNavigation(url: String, title: String?) {
        pending = Navigation(window, url, title)
    }

    fun navigatePending() {
        val request = pending ?: return
        pending = null
        if (request.target !== window) return
        val target = request.target ?: BrowserWindow(this, storageOrigin, request.title).also { windows.add(it) }
        target.load(request.url)
    }

    fun changeDesktop(enabled: Boolean) {
        if (desktop == enabled) return
        desktop = enabled
        window?.applyDesktop()
    }

    fun openPopup(parent: BrowserWindow, transport: Message) {
        val child = BrowserWindow(this, parent.allowedOrigin)
        windows.add(child)
        (transport.obj as WebView.WebViewTransport).webView = child.view
        transport.sendToTarget()
    }

    fun openApproved(url: String) {
        // An approved URL is independent of the source, even if it happens to have the same host.
        val child = BrowserWindow(this, null)
        windows.add(child)
        child.load(url)
    }

    fun closeWindow(target: BrowserWindow, closeChildren: Boolean = true) {
        val index = windows.indexOf(target)
        if (index == -1) return
        val last = if (closeChildren) windows.lastIndex else index
        for (i in last downTo index) windows.removeAt(i).close()
        window?.applyDesktop()
    }

    fun close() {
        pending = null
        windows.firstOrNull()?.let(::closeWindow)
    }
}
