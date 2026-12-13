package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NovelDocumentProducerReadinessTest {
    @Test
    fun `fresh reader explicitly accepts ready producer but ordinary text tool does not`() = runBlocking {
        val page = ReaderPage(0).apply {
            chapterContent = ChapterContent(html = "", injectDocumentStartJavaScript = "window.produce = true;")
            status = Page.State.Ready
        }
        val loader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages() = listOf(page)
            override suspend fun loadPage(page: ReaderPage) {
                page.status = Page.State.Ready
            }
        }

        assertTrue(NovelPageLoader.awaitPageText("reader", page, loader, 1_000, this, allowDocumentProducer = true))
        assertFalse(NovelPageLoader.awaitPageText("text-tool", page, loader, 1_000, this))
    }

    @Test
    fun `plain blank response never becomes successful even in reader producer mode`() = runBlocking {
        val page = ReaderPage(0).apply {
            chapterContent = ChapterContent(html = " ")
            status = Page.State.Ready
        }
        val loader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages() = listOf(page)
            override suspend fun loadPage(page: ReaderPage) {
                page.status = Page.State.Ready
            }
        }

        assertFalse(NovelPageLoader.awaitPageText("reader", page, loader, 1_000, this, allowDocumentProducer = true))
    }
}
