@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import java.util.concurrent.atomic.AtomicInteger

class LocalNovelPageLoaderConcurrencyTest {
    private val chapter = ReaderChapter(Chapter.create().copy(id = 1, name = "c", url = "/c"))

    @Test
    fun `reader pages keep the owning work path without requiring a chapter list refresh`() = runBlocking {
        val path = " //novel//raw/#tail/ "
        val source = mockk<CatalogueSource> {
            coEvery { getPageList(any()) } returns listOf(Page(0, "/c"))
        }
        val pages = LocalNovelPageLoader(chapter, source, workPath = path).getPages()
        assertEquals(path, pages.single().workPath)
        assertEquals("/c", pages.single().url)
    }

    @Test
    fun `preloaded reader pages retain the complete chapter policy without refetching`() = runBlocking {
        val content = ChapterContent(
            state = "checkpoint",
            type = "video",
            html = "<p>Sign in</p>",
            noCache = true,
            noPrefetch = true,
            checkpointMessage = "Sign in",
        )
        val source = mockk<CatalogueSource> {
            coEvery { getPageList(any()) } returns listOf(Page(0, "/c").apply { chapterContent = content })
        }
        val loader = LocalNovelPageLoader(chapter, source, workPath = " //work//# ")
        val page = loader.getPages().single()
        loader.loadPage(page)
        assertSame(content, page.chapterContent)
        assertEquals(" //work//# ", page.workPath)
        assertEquals(Page.State.Ready, page.status)
        coVerify(exactly = 0) { source.fetchChapterContent(any()) }
    }

    @Test
    fun `concurrent force refresh callers share one invalidation and structured payload`() = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val observed = CompletableDeferred<Unit>()
            val payload = ChapterContent(
                state = "checkpoint",
                type = "mixed",
                html = "<p>Continue in browser</p>",
                noCache = true,
                noPrefetch = true,
                checkpointMessage = "Sign in",
            )
            val source = mockk<JsSource> {
                every { isNovelSource } returns true
                coEvery { invalidateChapterText("/c") } returns Unit
                coEvery { fetchChapterContent(any()) } coAnswers {
                    entered.complete(Unit)
                    release.await()
                    payload
                }
            }
            val documentContext = mockk<JsSource.DocumentContext>()
            every { documentContext.source } returns source
            coEvery { source.captureDocumentContext() } returns documentContext
            every { source.isCurrent(documentContext) } returns true
            val loader = LocalNovelPageLoader(chapter, source, forceRefresh = true)
            val page = spyk(ReaderPage(0, "/c"))
            every { page.status } answers {
                callOriginal().also { if (it == Page.State.LoadPage) observed.complete(Unit) }
            }
            val first = async { loader.loadPage(page) }
            entered.await()
            val second = async { loader.loadPage(page) }
            observed.await()
            release.complete(Unit)
            first.await()
            second.await()

            coVerify(exactly = 1) { source.invalidateChapterText("/c") }
            coVerify(exactly = 1) { source.fetchChapterContent(page) }
            assertSame(payload, page.chapterContent)
            assertEquals(Page.State.Ready, page.status)
        }
    }

    @Test
    fun `surviving direct waiter takes over a cancelled owner`() = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val observed = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            lateinit var owner: Job
            val source = mockk<Source> {
                every { isNovelSource } returns true
                coEvery { fetchChapterContent(any()) } coAnswers {
                    if (calls.incrementAndGet() == 1) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    assertTrue(owner.isCancelled, "A secondary caller must wait until the owner releases the claim")
                    ChapterContent(html = "next")
                }
            }
            val loader = LocalNovelPageLoader(chapter, source)
            val page = spyk(ReaderPage(0, "/c"))
            every { page.status } answers {
                callOriginal().also { if (it == Page.State.LoadPage) observed.complete(Unit) }
            }
            owner = launch { loader.loadPage(page) }
            entered.await()
            val waiter = async { loader.loadPage(page) }
            observed.await()
            owner.cancelAndJoin()
            waiter.await()

            assertEquals(2, calls.get())
            assertEquals(Page.State.Ready, page.status)
            assertEquals("next", page.text)
        }
    }

    @Test
    fun `cancelling a secondary direct waiter leaves the owner running`() = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val observed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val source = mockk<Source> {
                every { isNovelSource } returns true
                coEvery { fetchChapterContent(any()) } coAnswers {
                    entered.complete(Unit)
                    release.await()
                    ChapterContent(html = "kept")
                }
            }
            val loader = LocalNovelPageLoader(chapter, source)
            val page = spyk(ReaderPage(0, "/c"))
            every { page.status } answers {
                callOriginal().also { if (it == Page.State.LoadPage) observed.complete(Unit) }
            }
            val owner = async { loader.loadPage(page) }
            entered.await()
            val waiter = launch { loader.loadPage(page) }
            observed.await()
            waiter.cancelAndJoin()
            assertEquals(Page.State.LoadPage, page.status)
            release.complete(Unit)
            owner.await()

            assertEquals(Page.State.Ready, page.status)
            coVerify(exactly = 1) { source.fetchChapterContent(page) }
        }
    }
}
