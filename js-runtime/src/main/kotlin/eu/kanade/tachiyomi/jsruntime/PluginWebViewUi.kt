package eu.kanade.tachiyomi.jsruntime

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.MutableContextWrapper
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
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
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (current?.get() === activity) current = null
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}

internal class PluginWebViewUi(
    private val view: WebView,
    private val failed: (String, String) -> Unit,
) {
    private var dialog: Dialog? = null
    private var activity: Activity? = null
    private var lifecycle: Application.ActivityLifecycleCallbacks? = null

    fun show() {
        val host =
            checkNotNull(PluginWebViewActivities.foreground()) { "WEBVIEW_NO_ACTIVITY: App must be in foreground" }
        if (activity !== host) {
            close()
            (view.context as? MutableContextWrapper)?.baseContext = host
            (view.parent as? ViewGroup)?.removeView(view)
            dialog = Dialog(host).apply {
                setContentView(view)
                setOnCancelListener { failed("WEBVIEW_USER_CANCELLED", "WebView was closed by the user") }
                show()
                window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            activity = host
            lifecycle = object : Application.ActivityLifecycleCallbacks by PluginWebViewActivities {
                override fun onActivityDestroyed(activity: Activity) {
                    if (activity === host) failed("WEBVIEW_ACTIVITY_DESTROYED", "WebView Activity was destroyed")
                }
            }.also(host.application::registerActivityLifecycleCallbacks)
        }
        park(false)
    }

    fun hide() {
        park(true)
    }

    private fun park(hidden: Boolean) {
        val window = dialog?.window ?: return
        val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (hidden) {
            window.addFlags(flags)
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        } else {
            window.clearFlags(flags)
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        window.attributes = window.attributes.apply { alpha = if (hidden) 0f else 1f }
        view.importantForAccessibility =
            if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    fun close() {
        lifecycle?.let { activity?.application?.unregisterActivityLifecycleCallbacks(it) }
        lifecycle = null
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = null
        activity = null
        (view.parent as? ViewGroup)?.removeView(view)
        (view.context as? MutableContextWrapper)?.let { it.baseContext = it.applicationContext }
    }
}
