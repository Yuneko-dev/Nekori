package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.NovelReadingLayout
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ChapterQueue
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ProcessedContent
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.proxy.NovelReaderProxyServer
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.core.common.i18n.stringResource

class NovelReaderConfigTest {
    @Test
    fun `reader layout and plugin execution are enabled only for reader documents`() {
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        val activity = mockk<ReaderActivity>(relaxed = true)
        val type = NovelWebViewViewer::class.java
        fun field(name: String, value: Any?) {
            type.getDeclaredField(name).apply { isAccessible = true }.set(viewer, value)
        }
        field("activity", activity)
        every { activity.viewModel.getMangaUrl() } returns null
        every { activity.viewModel.manga } returns null
        every { activity.viewModel.getSource() } returns null
        val queue = ChapterQueue<ReaderChapter> { it.chapter.id }
        field("chapterQueue", queue)
        val prefs = mockk<ReaderPreferences>(relaxed = true)
        every { prefs.novelAutoLoadNextChapterAt.get() } returns 0
        every { prefs.novelReadingLayout.get() } returns NovelReadingLayout.VERTICAL
        every { prefs.novelTtsEnabled.get() } returns false
        every { prefs.novelBionicReading.get() } returns true
        every { prefs.novelTextSelectable.get() } returns true
        every { prefs.novelForceTextLowercase.get() } returns false
        every { prefs.novelMarkShortChapterAsRead.get() } returns false
        field("preferences\$delegate", lazyOf(prefs))
        field(
            "styler",
            mockk<NovelWebViewStyler> {
                every { buildPayload() } returns NovelWebViewStyler.CustomStylePayload("", "", 0)
                every { buildPayload(any(), any()) } returns NovelWebViewStyler.CustomStylePayload("", "", 0)
                every { initialPluginJavaScript() } returns "plugin();"
            },
        )
        field("currentDocumentDirection", NovelContentDirection.LTR)
        field("pagedController", mockk<NovelWebViewPagedController> { every { isDoubleSpread() } returns false })
        every { viewer.isInfiniteScrollEnabled() } returns true
        every { viewer["isPagedLayoutEnabled"]() } returns true
        every { viewer["currentTtsState"]() } returns NovelWebViewViewer.TtsPlaybackState.STOPPED
        val method = type.getDeclaredMethod(
            "buildReaderConfig",
            String::class.java,
            String::class.java,
            ReaderChapter::class.java,
            ProcessedContent::class.java,
        ).apply { isAccessible = true }
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt") {
            every { activity.stringResource(any()) } returns "label"
            every { activity.stringResource(any(), *anyVararg()) } returns "label"
            fun config(mode: String, content: ProcessedContent?) =
                method.invoke(viewer, "doc", mode, null, content) as JsonObject
            val reader = config("reader", ProcessedContent("hello", true, null))
            val strings = reader.getValue("strings").jsonObject
            assertEquals("label", strings.getValue("ttsImageLabel").jsonPrimitive.content)
            assertEquals("label", strings.getValue("imageFailed").jsonPrimitive.content)
            assertEquals("label", strings.getValue("imageRetry").jsonPrimitive.content)
            assertEquals("label", strings.getValue("imageCopyLink").jsonPrimitive.content)
            assertEquals("hello", reader.getValue("initialContent").jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals("0.0", reader.getValue("layout").jsonObject.getValue("threshold").toString())
            assertEquals("true", reader.getValue("layout").jsonObject.getValue("vertical").toString())
            assertEquals("plugin();", reader.getValue("pluginJavaScript").jsonPrimitive.content)
            every { viewer.isInfiniteScrollEnabled() } returns false
            every { prefs.novelReadingLayout.get() } returns NovelReadingLayout.PAGED
            every { prefs.novelBionicReading.get() } returns false
            every { prefs.novelTextSelectable.get() } returns false
            every { prefs.novelAutoLoadNextChapterAt.get() } returns 120
            field("pagedController", mockk<NovelWebViewPagedController> { every { isDoubleSpread() } returns true })
            val paged = config("reader", ProcessedContent("<p>html</p>", false, null))
            val layout = paged.getValue("layout").jsonObject
            assertEquals("double", layout.getValue("spread").jsonPrimitive.content)
            assertEquals("false", layout.getValue("vertical").toString())
            assertEquals("false", layout.getValue("infinite").toString())
            assertEquals("1.0", layout.getValue("threshold").toString())
            assertEquals(false, "initialContent" in paged)
            fun chapter(id: Long, path: String) = mockk<ReaderChapter>(relaxed = true) {
                every { chapter.id } returns id
                every { chapter.url } returns path
                every { chapter.name } returns path
            }
            val current = chapter(11L, "/current")
            val next = chapter(12L, "/next")
            field("currentChapters", ViewerChapters(current, null, next))
            field("currentDocumentIsVideo", true)
            field(
                "currentPage",
                mockk<ReaderPage> {
                    every { chapterContent } returns null
                    every {
                        text
                    } returns """
                    <meta name="lnreader-chapter-type" content="video">
                    <meta name="lnreader-video-mode" content="direct">
                    <meta name="lnreader-video-type" content="video-file">
                    <meta name="lnreader-video-url" content="https://example.org/video.mp4">
                    """.trimIndent()
                },
            )
            every { activity.viewModel.manga } returns mockk(relaxed = true) {
                every { id } returns 42L
                every { url } returns "/novel"
                every { title } returns "Novel"
            }
            val video = method.invoke(viewer, "doc", "reader", current, null) as JsonObject
            assertEquals("11", video.getValue("layout").jsonObject.getValue("chapterId").jsonPrimitive.content)
            assertEquals("12", video.getValue("nextChapter").jsonObject.getValue("id").jsonPrimitive.content)
            assertEquals("42", video.getValue("context").jsonObject.getValue("novelId").jsonPrimitive.content)
            assertEquals(true, "player" in video)
            every { activity.isReaderChromeVisible() } returns true
            every { prefs.novelTtsEnabled.get() } returns true
            field("isEditingMode", true)
            field("docState", type.getDeclaredField("docState").type.enumConstants.single { it.toString() == "READY" })
            field("reachedNovelEnd", true)
            queue.append(next)
            queue.isLoadingNext = true
            every { activity.viewModel.getSource() } returns mockk<eu.kanade.tachiyomi.jsplugin.source.JsSource> {
                every { baseUrl } returns "https://plugin.test"
                every { id } returns 27L
            }
            val loaded = config("reader", null)
            val runtime = loaded.getValue("runtime").jsonObject
            assertEquals("true", runtime.getValue("editing").toString())
            assertEquals("false", runtime.getValue("immersive").toString())
            assertEquals("false", runtime.getValue("loadingChapter").toString())
            assertEquals("true", runtime.getValue("loadingNext").toString())
            assertEquals("true", runtime.getValue("noMoreChapters").toString())
            assertEquals("true", loaded.getValue("ui").jsonObject.getValue("ttsEnabled").toString())
            val context = loaded.getValue("context").jsonObject
            assertEquals("https://plugin.test", context.getValue("sourceBaseUrl").jsonPrimitive.content)
            assertEquals("12", loaded.getValue("layout").jsonObject.getValue("chapterId").jsonPrimitive.content)
            every { activity.viewModel.getSource() } returns mockk<eu.kanade.tachiyomi.jsplugin.source.JsSource> {
                every { baseUrl } returns "https://http.test"
                every { id } returns 28L
            }
            field(
                "styler",
                mockk<NovelWebViewStyler> {
                    every { buildPayload() } returns NovelWebViewStyler.CustomStylePayload("", "", 0, "{")
                    every { buildPayload(any(), any()) } returns NovelWebViewStyler.CustomStylePayload("", "", 0, "{")
                    every { initialPluginJavaScript() } returns ""
                },
            )
            val placeholder = config("skeleton", null)
            val placeholderContext = placeholder.getValue("context").jsonObject
            assertEquals("https://http.test", placeholderContext.getValue("sourceBaseUrl").jsonPrimitive.content)
            assertEquals("null", placeholder.getValue("nextChapter").toString())
            assertEquals("{}", placeholder.getValue("style").jsonObject.getValue("background").toString())
            queue.clear()
            field("currentChapters", null)
            field("currentPage", null)
            assertEquals(false, "player" in config("reader", null))
            val page = mockk<ReaderPage>()
            field("currentPage", page)
            every { page.chapterContent } returns null
            every { page.text } returns null
            assertEquals(false, "player" in config("reader", null))
            every { page.chapterContent } returns ChapterContent(type = "video", html = "")
            field("proxyServer", mockk<NovelReaderProxyServer> { every { endpoint } returns "http://localhost/proxy" })
            val player = config("reader", null).getValue("player").jsonObject
            val payload = player.getValue("video").jsonObject
            assertEquals("http://localhost/proxy", player.getValue("proxyEndpoint").jsonPrimitive.content)
            assertEquals("", payload.getValue("path").jsonPrimitive.content)
            assertEquals("0", payload.getValue("progress").jsonPrimitive.content)
            assertEquals(false, "nextChapter" in payload)
            val skeleton = config("skeleton", null)
            assertEquals(false, "player" in skeleton)
            assertEquals("null", skeleton.getValue("nextChapter").toString())
            assertEquals("", skeleton.getValue("pluginJavaScript").jsonPrimitive.content)
            assertEquals(false, "scrollTracking" in skeleton)
            assertEquals(false, "layout" in skeleton)
            assertEquals(false, "initialContent" in skeleton)
            assertEquals("false", skeleton.getValue("ui").jsonObject.getValue("bionicEnabled").toString())
        }
    }
}
