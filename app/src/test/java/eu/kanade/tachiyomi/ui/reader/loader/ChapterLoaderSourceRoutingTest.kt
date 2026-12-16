package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager

class ChapterLoaderSourceRoutingTest {
    private val path = "chapter//1/#part"
    private val chapter = ReaderChapter(Chapter.create().copy(name = "One", url = path))
    private val source = mockk<CatalogueSource> { every { isNovelSource } returns true }
    private val downloads = mockk<DownloadManager>()
    private val context = mockk<Context>(moreInterfaces = arrayOf(GraphProvider::class), relaxed = true) {
        val graph = mockk<AppGraph>(relaxed = true)
        every { applicationContext } returns this@mockk
        every { (this@mockk as GraphProvider<*>).graph } returns graph
    }
    private val loader = ChapterLoader(
        context,
        downloads,
        mockk(),
        Manga.create().copy(title = "Book", source = 42L),
        source,
        mockk(),
        mockk(),
    )

    @Test
    fun `download opens before registration and forced reload uses the leased source`() = runBlocking {
        val stub = StubSource(42L, "en", "Book", isNovelSource = true, isJsSource = true)
        val registered = mockk<JsSource>()
        val leased = mockk<JsSource> { every { isNovelSource } returns true }
        val registry = mockk<SourceManager>()
        every { registry.get(42L) } returnsMany listOf(null, registered)
        val provider = mockk<DownloadProvider>()
        every { provider.findChapterDir("One", null, path, "Book", stub) } returns null
        every { downloads.isChapterDownloaded("One", null, path, "Book", 42L, skipCache = true) } returns true
        coEvery { downloads.buildPageList(stub, any(), any(), any()) } returns listOf(Page(0, path))
        val online = ChapterContent(type = "image", html = "<img src='page.jpg'>", noPrefetch = true)
        coEvery { leased.getPageList(match { it.url == path && it.name == "One" }) } returns
            listOf(Page(0, path).apply { chapterContent = online })
        var binds = 0
        val reader = ChapterLoader(
            context,
            downloads,
            provider,
            Manga.create().copy(title = "Book", source = 42L),
            stub,
            mockk(),
            registry,
        ) {
            assertSame(registered, it)
            binds++
            leased
        }
        reader.loadChapter(chapter)
        assertTrue(chapter.pageLoader is DownloadPageLoader)
        assertEquals(0, binds)
        reader.loadChapter(chapter, forceFromSource = true)
        assertEquals(1, binds)
        val page = chapter.pages!!.single()
        assertSame(online, page.chapterContent)
        assertEquals(Page.State.Ready, page.status)
        coVerify(exactly = 0) { leased.fetchChapterContent(any()) }
        coVerify(exactly = 0) { registered.getPageList(any()) }
    }

    @Test
    fun `failed session never falls back to unscoped online fetch and retry can recover`() = runBlocking {
        val plugin = mockk<JsSource>()
        val leased = mockk<JsSource> { every { isNovelSource } returns true }
        every { downloads.isChapterDownloaded("One", null, path, "Book", 42L, skipCache = true) } returns false
        coEvery { leased.getPageList(match { it.url == path && it.name == "One" }) } returns
            listOf(Page(0, path).apply { text = "Retry" })
        var unavailable = true
        val reader = ChapterLoader(
            context,
            downloads,
            mockk(),
            Manga.create().copy(title = "Book", source = 42L),
            plugin,
            mockk(),
            mockk(),
        ) {
            check(!unavailable) { "Runtime down" }
            leased
        }
        assertThrows<IllegalStateException> { reader.loadChapter(chapter) }
        assertTrue(chapter.state is ReaderChapter.State.Error)
        unavailable = false
        reader.loadChapter(chapter)
        assertEquals("Retry", chapter.pages!!.single().text)
        coVerify(exactly = 0) { plugin.getPageList(any()) }
    }

    @Test
    fun `reopen reuses the page and checks the exact chapter identity once`() = runBlocking {
        every { downloads.isChapterDownloaded("One", null, path, "Book", 42L, skipCache = true) } returns false
        coEvery { source.getPageList(match { it.url == path && it.name == "One" }) } returns
            listOf(Page(0, path).apply { text = "Original" })

        loader.loadChapter(chapter)
        val page = chapter.pages!!.single()
        loader.loadChapter(chapter)

        assertSame(page, chapter.pages!!.single())
        assertSame(chapter, page.chapter)
        assertEquals("Original", page.text)
        verify(exactly = 1) { downloads.isChapterDownloaded("One", null, path, "Book", 42L, skipCache = true) }
        coVerify(exactly = 1) { source.getPageList(match { it.url == path && it.name == "One" }) }
    }

    @Test
    fun `forced reload bypasses download lookup and replaces the already loaded source page`() = runBlocking {
        coEvery { source.getPageList(match { it.url == path && it.name == "One" }) } returnsMany listOf(
            listOf(Page(0, path).apply { text = "Old" }),
            listOf(Page(0, path).apply { text = "Updated" }),
        )

        loader.loadChapter(chapter, forceFromSource = true)
        val old = chapter.pages!!.single()
        loader.loadChapter(chapter, forceFromSource = true)

        val fresh = chapter.pages!!.single()
        assertNotSame(old, fresh)
        assertEquals("Updated", fresh.text)
        assertEquals(path, fresh.url)
        verify { downloads wasNot Called }
    }
}
