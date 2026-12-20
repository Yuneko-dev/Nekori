package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import eu.kanade.tachiyomi.source.model.Page
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReaderChapterPolicyTest {
    private fun context(epoch: Long = 1, stamp: Long = 2, session: String? = null): JsSource.DocumentContext = mockk {
        every { sourceEpoch } returns epoch
        every { settingsStamp } returns stamp
        every { sessionId } returns session
    }

    @Test
    fun `raw offline and live contexts differ before deliberate reader activation`() {
        val online = context()
        assertFalse(ReaderChapterPolicy.sharesRequestContext(null, online))
        assertFalse(ReaderChapterPolicy.sharesRequestContext(online, null))
        assertTrue(ReaderChapterPolicy.sharesRequestContext(null, null))
        assertTrue(ReaderChapterPolicy.sharesRequestContext(online, context()))
    }

    @Test
    fun `reader context is owned by the current source workflow not by download storage`() {
        val source = mockk<JsSource> {
            every { id } returns 7L
            every { isCurrent(any()) } returns true
        }
        val active = context(session = "reader")
        every { active.source } returns source
        assertTrue(ReaderChapterPolicy.isReaderContext(active, source, 7L))
        assertFalse(ReaderChapterPolicy.isReaderContext(null, source, 7L))
        assertFalse(ReaderChapterPolicy.isReaderContext(active, null, 7L))
        assertFalse(ReaderChapterPolicy.isReaderContext(active, source, 8L))
        assertFalse(ReaderChapterPolicy.isReaderContext(active, mockk(), 7L))
        every { active.sessionId } returns null
        assertFalse(ReaderChapterPolicy.isReaderContext(active, source, 7L))
        every { active.sessionId } returns "reader"
        every { source.isCurrent(active) } returns false
        assertFalse(ReaderChapterPolicy.isReaderContext(active, source, 7L))
    }

    @Test
    fun `only chapters from the same plugin generation settings and session share a live document`() {
        val active = context(session = "reader")
        assertTrue(ReaderChapterPolicy.sharesRequestContext(active, context(session = "reader")))
        assertFalse(ReaderChapterPolicy.sharesRequestContext(active, context(epoch = 3, session = "reader")))
        assertFalse(ReaderChapterPolicy.sharesRequestContext(active, context(stamp = 3, session = "reader")))
        assertFalse(ReaderChapterPolicy.sharesRequestContext(active, context(session = "other")))
        assertFalse(ReaderChapterPolicy.sharesRequestContext(active, context()))
    }

    @Test
    fun `offline reading starts the plugin only for a checked origin or a fresh document script`() {
        val plain = ChapterContentPolicy()
        val scripted = plain.copy(injectDocumentStartJavaScript = "window.early = true;")
        val explicit = scripted.copy(origin = "https://source.example")

        assertFalse(ReaderChapterPolicy.downloadNeedsLivePolicy(plain, localVideo = false, isAppend = false))
        assertTrue(ReaderChapterPolicy.downloadNeedsLivePolicy(scripted, localVideo = false, isAppend = false))
        assertFalse(ReaderChapterPolicy.downloadNeedsLivePolicy(scripted, localVideo = false, isAppend = true))
        assertTrue(ReaderChapterPolicy.downloadNeedsLivePolicy(explicit, localVideo = false, isAppend = true))
        assertFalse(ReaderChapterPolicy.downloadNeedsLivePolicy(explicit, localVideo = true, isAppend = false))
    }

    @Test
    fun `no-cache policy prevents cache labels reads writes and paid ahead work after HTML discard`() {
        val page = Page(0).apply { chapterContent = ChapterContent(html = "private", noCache = true) }
        page.text = null

        assertFalse(ReaderChapterPolicy.translationCacheAllowed(page.chapterPolicy))
        assertFalse(ReaderChapterPolicy.translationAheadAllowed(page.chapterPolicy))
        assertFalse(ReaderChapterPolicy.translationCacheAllowed(null))
    }

    @Test
    fun `cache and prefetch remain distinct and a document-start script does not disable either`() {
        val ready = ChapterContent(html = "text", injectDocumentStartJavaScript = "window.early = true;").policy
        assertTrue(ReaderChapterPolicy.translationCacheAllowed(ready))
        assertTrue(ReaderChapterPolicy.translationAheadAllowed(ready))
        assertTrue(ReaderChapterPolicy.translationCacheAllowed(ready.copy(noPrefetch = true)))
        assertFalse(ReaderChapterPolicy.translationAheadAllowed(ready.copy(noPrefetch = true)))
        assertFalse(ReaderChapterPolicy.translationCacheAllowed(ready.copy(state = "checkpoint")))
        assertFalse(ReaderChapterPolicy.translationAheadAllowed(ready.copy(state = "checkpoint")))
    }

    @Test
    fun `translation cache and ahead policy allow novel and mixed while blocking image and video`() {
        for (type in listOf("novel", "mixed")) {
            val policy = ChapterContentPolicy(type = type)
            assertTrue(ReaderChapterPolicy.translationCacheAllowed(policy), "cache allowed for $type")
            assertTrue(ReaderChapterPolicy.translationAheadAllowed(policy), "ahead allowed for $type")
        }
        for (type in listOf("image", "video")) {
            val policy = ChapterContentPolicy(type = type)
            assertFalse(ReaderChapterPolicy.translationCacheAllowed(policy), "cache blocked for $type")
            assertFalse(ReaderChapterPolicy.translationAheadAllowed(policy), "ahead blocked for $type")
        }
    }
}
