package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.jsruntime.JsHostPermissionPolicy
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Consumes the API-compiled policy; never interprets manifest match patterns or derives grants. */
internal class PluginChapterRequestPolicy(
    val context: JsSource.DocumentContext,
    private val network: NetworkHelper,
) {
    private val policy = JsHostPermissionPolicy.decode(context.requestPolicy)

    fun requireActive() {
        check(context.source.isCurrent(context)) { "Plugin chapter context expired" }
    }

    fun allowsOrigin(origin: String): Boolean {
        requireActive()
        val url = "$origin/"
        return policy.allows(url) && policy.allows(forwarded(url))
    }

    fun newRequestScope(): ChapterRequestScope {
        requireActive()
        return ChapterRequestScope(
            authorizeRemote = { url ->
                requireActive()
                // Media may come from a CDN. Host grants guard document origins, not resource fetches.
                val target = url.toHttpUrl()
                require(target.username.isEmpty() && target.password.isEmpty())
            },
            effectiveUrl = ::forwarded,
            isOriginAllowed = ::allowsOrigin,
        )
    }

    private fun forwarded(url: String): String = network.domainForwarding.rewrite(url, fromJsPlugin = true)
}
