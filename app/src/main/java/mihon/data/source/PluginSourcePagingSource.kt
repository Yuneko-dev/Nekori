package mihon.data.source

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.MangasPage
import mihon.source.model.SubmittedPluginListing
import tachiyomi.data.source.BaseSourcePagingSource

/** Reuses native row/database conversion and pagination; no query sentinels or second fetch owner. */
internal class PluginSourcePagingSource(
    private val plugin: JsSource,
    private val request: SubmittedPluginListing,
    private val sessionId: String?,
) : BaseSourcePagingSource(plugin) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage =
        plugin.readBrowse(request, currentPage.toLong(), sessionId)
}
