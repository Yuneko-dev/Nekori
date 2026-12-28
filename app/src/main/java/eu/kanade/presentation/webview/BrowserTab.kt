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
    var pendingUrl by mutableStateOf<String?>(null)
    var desktop by mutableStateOf(false)
        private set
    var storageOrigin: String? = null
    var saveStorage: ((String) -> Unit)? = null

    fun navigate(url: String, title: String?) {
        val target = window ?: BrowserWindow(this, storageOrigin, title).also { windows.add(it) }
        target.load(url)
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

    fun closeWindow(target: BrowserWindow) {
        val index = windows.indexOf(target)
        if (index == -1) return
        while (windows.size > index) windows.removeAt(windows.lastIndex).close()
        window?.applyDesktop()
    }

    fun close() {
        windows.firstOrNull()?.let(::closeWindow)
    }
}
