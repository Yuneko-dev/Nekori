package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.jsplugin.source.JsImageRequestInit
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import eu.kanade.tachiyomi.ui.reader.ChapterEditTarget
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ChapterQueue
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ContentPipeline
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ProcessedContent
import eu.kanade.tachiyomi.util.chapter.ChapterRequestDeniedException
import eu.kanade.tachiyomi.util.chapter.ChapterRequestScope
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.lang.reflect.InvocationTargetException
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.jvm.isAccessible

/** Exercises the viewer's ownership/activation paths without a WebView or network connection. */
class NovelWebViewMixedChapterContextTest {
    private val source = mockk<JsSource> {
        every { id } returns 7L
        every { isCurrent(any()) } returns true
    }
    private val context = JsSource.DocumentContext(
        source, 1, 2, "reader", mockk(), JsImageRequestInit(), "", "", JsonObject(emptyMap()),
    )
    private val policy = documentPolicy("https://source.example/one")
    private val next = ReaderChapter(Chapter.create().copy(id = 2, mangaId = 10, url = "/two"))

    @Test
    fun `online then downloaded uses the same reader context without opening another workflow`() {
        val fixture = fixture()
        fixture.viewer.setField("currentSourceContext", context)
        assertSame(context, fixture.viewer.downloadedContext(next))
        assertNull(fixture.viewer.downloadedContext(next.copy(chapter = next.chapter.copy(mangaId = 99))))
        every { source.isCurrent(context) } returns false
        assertNull(fixture.viewer.downloadedContext(next))
        coVerify(exactly = 0) { fixture.viewModel.requirePluginSource() }
    }

    @Test
    fun `cold offline reader stays passive and same work can activate after an online chapter loads`() {
        val fixture = fixture()
        assertNull(fixture.viewer.downloadedContext(next))
        assertTrue(fixture.viewer.canActivate(next, context, policy))
        assertEquals(listOf(1L), fixture.queue.loadedIds.toList())
        coVerify(exactly = 0) { fixture.viewModel.requirePluginSource() }
    }

    @Test
    fun `activation rejects unrelated work source origin and stale workflow`() {
        val fixture = fixture()
        assertFalse(fixture.viewer.canActivate(next.copy(chapter = next.chapter.copy(mangaId = 99)), context, policy))
        assertFalse(fixture.viewer.canActivate(next, context, documentPolicy("https://other.example/two")))
        assertFalse(fixture.viewer.canActivate(next, context.copy(source = mockk()), policy))
        assertFalse(fixture.viewer.canActivate(next, context.copy(sessionId = null), policy))
        every { source.isCurrent(context) } returns false
        assertFalse(fixture.viewer.canActivate(next, context, policy))
    }

    @Test
    fun `activation cannot replace a live context or absorb local books and restricted documents`() {
        val fixture = fixture()
        fixture.viewer.setField("currentSourceContext", context)
        assertFalse(fixture.viewer.canActivate(next, context, policy))
        fixture.viewer.setField("currentSourceContext", null)
        for (field in listOf("currentDocumentIsCheckpoint", "currentDocumentIsVideo", "currentDocumentNoPrefetch")) {
            fixture.viewer.setField(field, true)
            assertFalse(fixture.viewer.canActivate(next, context, policy), field)
            fixture.viewer.setField(field, false)
        }
        fixture.queue.all.first().pageLoader = mockk<PageLoader>(relaxed = true)
        assertFalse(fixture.viewer.canActivate(next, context, policy))
    }

    @Test
    fun `request activation preserves document identity loaded chapters and scroll position`() {
        val fixture = fixture()
        val previous = ChapterRequestScope(authorizeRemote = {})
        fixture.viewer.setField("documentRequestScope", previous)
        fixture.viewer.setField("lastSavedProgress", 0.37f)
        fixture.viewer.bindRequests(context)
        val replacement = fixture.viewer.field("documentRequestScope") as ChapterRequestScope
        try {
            assertSame(context, fixture.viewer.field("currentSourceContext"))
            assertSame(policy, fixture.viewer.field("currentDocumentPolicy"))
            assertEquals(0.37f, fixture.viewer.field("lastSavedProgress"))
            assertEquals(setOf(1L), fixture.queue.loadedIds)
            assertThrows<ChapterRequestDeniedException> { previous.authorize("https://source.example/image.png") }
            replacement.authorize("https://source.example/image.png")
        } finally {
            previous.close()
            replacement.close()
        }
    }

    @Test
    fun `failed activation leaves the original offline scope and document usable`() {
        val fixture = fixture()
        val previous = ChapterRequestScope(authorizeRemote = {})
        fixture.viewer.setField("documentRequestScope", previous)
        every { fixture.viewer["updateReaderDocumentConfig"]() } throws IllegalStateException("configure failed")
        try {
            assertThrows<IllegalStateException> { fixture.viewer.bindRequests(context) }
            assertSame(previous, fixture.viewer.field("documentRequestScope"))
            assertNull(fixture.viewer.field("currentSourceContext"))
            assertSame(policy, fixture.viewer.field("currentDocumentPolicy"))
            assertEquals(setOf(1L), fixture.queue.loadedIds)
            previous.authorize("https://source.example/image.png")
        } finally {
            previous.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `append preserves one reader through downloaded online and downloaded chapters`() = runTest {
        val fixture = fixture()
        val viewer = fixture.viewer
        val previous = ChapterRequestScope(authorizeRemote = {})
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val bridge = mockk<NovelReaderBridge>(relaxed = true)
            val pipeline = mockk<ContentPipeline>()
            coEvery { pipeline.process(any(), any(), null) } coAnswers {
                ProcessedContent(firstArg(), false, null)
            }
            every { fixture.viewModel.manga } returns Manga.create().copy(id = 10, source = 7, url = "/work")
            every { context.metadata.baseUrl } returns "https://source.example/"
            every { source.lang } returns "en"
            coEvery { source.resolveUrl(any(), any()) } coAnswers { "https://source.example${firstArg<String>()}" }
            every { viewer getProperty "contentPipeline" } returns pipeline
            every { viewer["currentWorkContentType"]() } returns ContentTypeCapabilities.CONTENT_TYPE_NOVEL
            every { viewer.isInfiniteScrollEnabled() } returns true
            coEvery { viewer["appendContentImmediate"](any<ReaderChapter>(), any<ReaderPage>()) } coAnswers {
                callOriginal()
            }
            coEvery {
                viewer["prepareChapterContent"](any<ReaderChapter>(), any<ReaderPage>(), any<String>(), true)
            } coAnswers { callOriginal() }
            coEvery { viewer["resolveWebViewBaseUrl"](any<String>(), any<JsSource.DocumentContext>()) } coAnswers {
                callOriginal()
            }
            val appendedIds = mutableListOf<Long>()
            every {
                viewer["appendHtmlContent"](
                    any<ProcessedContent>(),
                    any<Long>(),
                    any<String>(),
                    any<Float>(),
                    any<String>(),
                    any<NovelContentDirection>(),
                    any<String>(),
                )
            } answers {
                appendedIds += secondArg<Long>()
                Unit
            }
            every { viewer["markNextDocumentNavigationBoundary"](any<ReaderChapter>()) } returns Unit
            viewer.setField("editTargets", mutableMapOf<Long, ChapterEditTarget>())
            viewer.setField("readerBridge", bridge)
            viewer.setField("imageCache", mockk<NovelWebViewImageCache>(relaxed = true))
            viewer.setField("documentRequestScope", previous)
            viewer.setField("lastSavedProgress", 0.37f)

            val online = ReaderPage(0, text = "<p>Chapter two</p>").apply {
                chapter = next
                sourceDocumentContext = context
            }
            assertTrue(viewer.append(online))
            val active = viewer.field("documentRequestScope") as ChapterRequestScope
            assertThrows<ChapterRequestDeniedException> { previous.authorize("https://source.example/image.png") }

            val downloadedChapter = ReaderChapter(Chapter.create().copy(id = 3, mangaId = 10, url = "/three")).apply {
                pageLoader = mockk<DownloadPageLoader>(relaxed = true)
            }
            val downloaded = ReaderPage(0, text = "<p>Chapter three</p>").apply {
                chapter = downloadedChapter
            }
            assertTrue(viewer.append(downloaded))

            val last = ReaderPage(0).apply {
                chapter = ReaderChapter(Chapter.create().copy(id = 4, mangaId = 10, url = "/four"))
                sourceDocumentContext = context
                chapterContent = ChapterContent(html = "<p>Chapter four</p>", noCache = true)
            }
            assertTrue(viewer.append(last))

            assertEquals(listOf(1L, 2L, 3L, 4L), fixture.queue.loadedIds.toList())
            assertEquals(listOf(2L, 3L, 4L), appendedIds)
            assertEquals(0.37f, viewer.field("lastSavedProgress"))
            assertSame(policy, viewer.field("currentDocumentPolicy"))
            assertSame(context, viewer.field("currentSourceContext"))
            assertSame(active, viewer.field("documentRequestScope"))
            active.authorize("https://source.example/image.png")
            assertNull(last.text)
            assertTrue(last.chapterPolicy?.noCache == true)
            verify(exactly = 1) { viewer["updateReaderDocumentConfig"]() }
            verify(exactly = 0) { viewer["markNextDocumentNavigationBoundary"](any<ReaderChapter>()) }
            verify(exactly = 0) { bridge.beginDocument(any(), any()) }
            coVerify(exactly = 0) { fixture.viewModel.requirePluginSource() }
        } finally {
            (viewer.field("documentRequestScope") as? ChapterRequestScope)?.close()
            previous.close()
            Dispatchers.resetMain()
        }
    }

    private suspend fun NovelWebViewViewer.append(page: ReaderPage): Boolean =
        NovelWebViewViewer::class.declaredMemberFunctions.single { it.name == "appendContentImmediate" }
            .apply { isAccessible = true }.callSuspend(this, page.chapter, page) as Boolean

    private data class Fixture(
        val viewer: NovelWebViewViewer,
        val viewModel: ReaderViewModel,
        val queue: ChapterQueue<ReaderChapter>,
    )

    private fun fixture(): Fixture {
        val viewModel = mockk<ReaderViewModel>(relaxed = true) {
            every { manga } returns Manga.create().copy(id = 10, source = 7)
            every { getSource() } returns source
        }
        val activity = mockk<ReaderActivity>()
        every { activity.viewModel } returns viewModel
        every { activity.isTranslationEnabled() } returns false
        val preferences = mockk<ReaderPreferences>(relaxed = true) {
            every { novelWebViewLocalProxyEnabled.get() } returns false
            every { novelHideChapterTitle.get() } returns false
            every { novelForceTextLowercase.get() } returns false
            every { novelBlockMedia.get() } returns false
            every { enableEpubStyles.get() } returns true
            every { enableEpubJs.get() } returns false
        }
        val network = mockk<NetworkHelper>(relaxed = true) {
            every { domainForwarding.rewrite(any(), fromJsPlugin = true) } answers { firstArg() }
        }
        val chapter = ReaderChapter(Chapter.create().copy(id = 1, mangaId = 10, url = "/one")).apply {
            pageLoader = mockk<DownloadPageLoader>(relaxed = true)
        }
        val queue = ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(chapter) }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.activity } returns activity
        every { viewer getProperty "preferences" } returns preferences
        every { viewer getProperty "networkHelper" } returns network
        every { viewer["downloadedAppendContext"](any<ReaderChapter>()) } answers { callOriginal() }
        every {
            viewer["canActivateDownloadedDocument"](
                any<ReaderChapter>(),
                any<JsSource.DocumentContext>(),
                any<NovelReaderDocumentPolicy>(),
            )
        } answers { callOriginal() }
        every { viewer["bindDocumentRequests"](any<JsSource.DocumentContext>(), any<String>(), any<Boolean>()) } answers
            {
                callOriginal()
            }
        every { viewer["updateReaderDocumentConfig"]() } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("chapterQueue", queue)
        viewer.setField("currentDocumentPolicy", policy)
        return Fixture(viewer, viewModel, queue)
    }

    private fun NovelWebViewViewer.downloadedContext(chapter: ReaderChapter): JsSource.DocumentContext? =
        NovelWebViewViewer::class.java.getDeclaredMethod("downloadedAppendContext", ReaderChapter::class.java)
            .apply { isAccessible = true }.invoke(this, chapter) as? JsSource.DocumentContext

    private fun NovelWebViewViewer.canActivate(
        chapter: ReaderChapter,
        context: JsSource.DocumentContext,
        policy: NovelReaderDocumentPolicy,
    ): Boolean = NovelWebViewViewer::class.java.getDeclaredMethod(
        "canActivateDownloadedDocument",
        ReaderChapter::class.java,
        JsSource.DocumentContext::class.java,
        NovelReaderDocumentPolicy::class.java,
    ).apply { isAccessible = true }.invoke(this, chapter, context, policy) as Boolean

    private fun NovelWebViewViewer.bindRequests(context: JsSource.DocumentContext) {
        try {
            NovelWebViewViewer::class.java.getDeclaredMethod(
                "bindDocumentRequests",
                JsSource.DocumentContext::class.java,
                String::class.java,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }.invoke(this, context, policy.origin, true)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    private fun NovelWebViewViewer.setField(name: String, value: Any?) {
        NovelWebViewViewer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun NovelWebViewViewer.field(name: String): Any? =
        NovelWebViewViewer::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun documentPolicy(url: String) = NovelReaderDocumentPolicy.prepare(url, ChapterContentPolicy(), { false })
}
