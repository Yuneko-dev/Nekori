package mihon.data.source

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.runBlocking
import mihon.source.model.PluginHomepageAction
import mihon.source.model.PluginInputValue
import mihon.source.model.SubmittedPluginListing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class PluginSourcePagingSourceTest {
    @Test
    fun `custom direct page keeps action values workflow and raw paths without probing`() = runBlocking {
        val previous = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        Injekt.addSingleton(mockk<NetworkToLocalManga>())
        try {
            val source = mockk<JsSource>()
            val request = SubmittedPluginListing.Homepage(
                PluginHomepageAction.Custom(" raw /# token "),
                persistentMapOf("raw.key/#" to PluginInputValue.StringValue("exact")),
            )
            val rows = MangasPage(
                listOf(
                    SManga.create().apply {
                        url = " //raw//path/# "
                        title = "Title"
                    },
                ),
                false,
            )
            coEvery { source.readBrowse(request, 8, "workflow") } returns rows
            val page = PluginSourcePagingSource(source, request, "workflow").requestNextPage(8)
            assertEquals(" //raw//path/# ", page.mangas.single().url)
            assertFalse(page.hasNextPage)
            coVerify(exactly = 1) { source.readBrowse(request, 8, "workflow") }
        } finally {
            Injekt = previous
        }
    }
}
