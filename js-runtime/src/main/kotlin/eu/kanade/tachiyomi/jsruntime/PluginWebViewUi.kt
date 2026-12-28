package eu.kanade.tachiyomi.jsruntime

import android.app.Activity
import android.app.Application
import android.content.MutableContextWrapper
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import java.lang.ref.WeakReference

/** Registered at Application startup, before the first Activity resumes. */
internal object PluginWebViewActivities : Application.ActivityLifecycleCallbacks {
    private var current: WeakReference<Activity>? = null
    private var installed = false
    fun install(application: Application) {
        if (installed) return
        installed = true
        application.registerActivityLifecycleCallbacks(this)
    }
    internal fun foreground(): Activity? = current?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
    override fun onActivityResumed(activity: Activity) {
        current = WeakReference(activity)
    }
    override fun onActivityPaused(activity: Activity) {
        if (current?.get() === activity) current = null
        PluginWebViewSessions.detachActivity(activity)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (current?.get() === activity) current = null
        PluginWebViewSessions.detachActivity(activity)
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}

/** Presentation never owns the page's run lifetime. All methods run on the main thread. */
internal class PluginWebViewUi(
    private val view: WebView,
    initial: PluginWebViewSession,
    private val failed: (String, String) -> Unit,
) {
    var state = initial
        private set
    private var activity: Activity? = null
    private var pending: CompletableDeferred<Unit>? = null
    private var closed = false

    init {
        park()
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (!closed && state.presentationRequested && activity === PluginWebViewActivities.foreground()) {
                    update(state.copy(visible = true, showRequestToken = null))
                    pending?.complete(Unit)
                    pending = null
                }
            }
            override fun onViewDetachedFromWindow(view: View) {
                if (state.visible) update(state.copy(visible = false))
            }
        })
    }

    suspend fun show() {
        checkNotNull(PluginWebViewActivities.foreground()) { "WEBVIEW_NO_ACTIVITY: App must be in foreground" }
        if (state.visible) return
        val decision = pending ?: CompletableDeferred<Unit>().also {
            pending = it
            update(state.copy(showRequestToken = PluginWebViewSessions.nextRequestToken()))
        }
        decision.await()
    }

    fun attach(host: Activity, requestToken: Long?): WebView? {
        if (closed || host !== PluginWebViewActivities.foreground()) return null
        if (requestToken != null && state.showRequestToken != requestToken) return null
        PluginWebViewSessions.detachOthers(state.id)
        detach()
        activity = host
        (view.context as? MutableContextWrapper)?.baseContext = host
        view.visibility = View.VISIBLE
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        update(state.copy(presentationRequested = true))
        return view
    }

    fun navigation(url: String?, loading: Boolean) = update(state.copy(url = url, loading = loading))

    fun hide() {
        pending?.completeExceptionally(IllegalStateException("WEBVIEW_HIDDEN: WebView was hidden"))
        pending = null
        update(state.copy(showRequestToken = null))
        detach()
    }

    fun detach(host: Activity? = null, container: ViewGroup? = null) {
        if (host != null && activity !== host) return
        if (container != null && view.parent !== container) return
        park()
        (view.parent as? ViewGroup)?.removeView(view)
        (view.context as? MutableContextWrapper)?.let { it.baseContext = it.applicationContext }
        activity = null
        update(state.copy(visible = false, presentationRequested = false))
    }

    private fun park() {
        view.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        view.visibility = View.INVISIBLE
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun userClose() = failed("WEBVIEW_USER_CANCELLED", "WebView was closed by the user")

    fun close() {
        if (closed) return
        closed = true
        pending?.completeExceptionally(IllegalStateException("WEBVIEW_CLOSED: WebView has ended"))
        pending = null
        detach()
        PluginWebViewSessions.remove(state.id)
    }

    private fun update(next: PluginWebViewSession) {
        state = next
        PluginWebViewSessions.changed()
    }
}
