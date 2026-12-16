package mihon.data.source

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.MangasPage
import mihon.source.model.SubmittedPluginListing
import tachiyomi.data.source.BaseSourcePagingSource
import tachiyomi.domain.manga.interactor.NetworkToLocalManga

internal class PluginSourcePagingSource(
    private val plugin: JsSource,
    private val request: SubmittedPluginListing,
    private val sessionId: String?,
    networkToLocalManga: NetworkToLocalManga,
) : BaseSourcePagingSource(plugin, networkToLocalManga) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage =
        plugin.readBrowse(request, currentPage.toLong(), sessionId)
}
