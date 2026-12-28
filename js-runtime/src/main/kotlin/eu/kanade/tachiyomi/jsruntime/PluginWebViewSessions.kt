package eu.kanade.tachiyomi.jsruntime

import android.app.Activity
import android.view.ViewGroup
import android.webkit.WebView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Runtime-owned source identity, independent of website-controlled titles and HTML base URLs. */
data class PluginWebViewSession(
    val id: String,
    val pluginId: String,
    val pluginName: String,
    val url: String? = null,
    val loading: Boolean = false,
    val visible: Boolean = false,
    val presentationRequested: Boolean = false,
    val showRequestToken: Long? = null,
)

/** Browser presentation access only. Page lifetime remains owned by the plugin runtime.
 *
 * Call controller methods on the main thread. Mount [attach]'s original view inside a Browser-owned
 * container; it resolves pending show calls only after the view attaches to the foreground window.
 * Leaving Browser calls [detach], while explicitly closing a plugin tab calls [close].
 */
object PluginWebViewSessions {
    private val pages = linkedMapOf<String, PluginWebViewUi>()
    private val mutableSessions = MutableStateFlow<List<PluginWebViewSession>>(emptyList())
    val sessions: StateFlow<List<PluginWebViewSession>> = mutableSessions.asStateFlow()
    private var requestSequence = 0L

    /** A non-null token authorizes only that still-pending show request, e.g. a Snackbar action. */
    fun attach(id: String, activity: Activity, requestToken: Long? = null): WebView? =
        pages[id]?.attach(activity, requestToken)

    fun detach(id: String, container: ViewGroup? = null) {
        pages[id]?.detach(container = container)
    }

    fun hide(id: String) {
        pages[id]?.hide()
    }

    /** Reports user cancellation through the runtime's existing onWebViewClosed transport. */
    fun close(id: String) {
        pages[id]?.userClose()
    }

    internal fun register(page: PluginWebViewUi) {
        check(pages.putIfAbsent(page.state.id, page) == null) { "Duplicate plugin WebView id" }
        changed()
    }

    internal fun remove(id: String) {
        pages.remove(id)
        changed()
    }

    internal fun changed() {
        mutableSessions.value = pages.values.map { it.state }
    }

    internal fun nextRequestToken() = ++requestSequence

    internal fun detachOthers(id: String) {
        pages.values.filter { it.state.id != id }.forEach { it.detach() }
    }

    internal fun detachActivity(activity: Activity) {
        pages.values.toList().forEach { it.detach(activity) }
    }
}
