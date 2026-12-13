package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Owns source-document liveness and request lifetime; optional host-permission checks are disabled. */
internal class PluginChapterRequestPolicy(
    val context: JsSource.DocumentContext,
    private val network: NetworkHelper,
) {
    fun requireActive() {
        check(context.source.isCurrent(context)) { "Plugin chapter context expired" }
    }

    @Suppress("UNUSED_PARAMETER")
    fun allowsOrigin(origin: String): Boolean {
        requireActive()
        // TODO(hostPermissions): restore compiled-policy checks for origin and forwarded origin
        // only after Advanced exposes a writable opt-in. This is not a complete network sandbox.
        return true
    }

    fun newRequestScope(): ChapterRequestScope {
        requireActive()
        return ChapterRequestScope(
            authorizeRemote = { url ->
                requireActive()
                // Media may come from a CDN; these URL validity checks do not enforce hostPermissions.
                val target = url.toHttpUrl()
                require(target.username.isEmpty() && target.password.isEmpty())
            },
            effectiveUrl = ::forwarded,
            isOriginAllowed = ::allowsOrigin,
        )
    }

    private fun forwarded(url: String): String = network.domainForwarding.rewrite(url, fromJsPlugin = true)
}
