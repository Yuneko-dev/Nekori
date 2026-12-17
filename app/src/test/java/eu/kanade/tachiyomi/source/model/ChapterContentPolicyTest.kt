package eu.kanade.tachiyomi.source.model

import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.source.model.SourceMetadata

class ChapterContentPolicyTest {

    @Test
    fun `existing constructor order and defaults remain usable`() {
        val content = ChapterContent("ready", "mixed", "<p>Text</p>", true, false, "Message")

        assertEquals("<p>Text</p>", content.html)
        assertTrue(content.noCache)
        assertFalse(content.noPrefetch)
        assertEquals("Message", content.checkpointMessage)
        assertNull(content.origin)
        assertNull(content.injectDocumentStartJavaScript)
        assertEquals(ChapterContent(html = "old"), Json.decodeFromString<ChapterContent>("""{"html":"old"}"""))
    }

    @Test
    fun `discarding no-cache text retains policy but not the HTML payload`() {
        for (page in listOf(Page(0), ReaderPage(0))) {
            val content = protectedContent()
            page.chapterContent = content
            val policy = page.chapterPolicy

            page.text = null
            page.text = null

            assertNull(page.text)
            assertNull(page.chapterContent)
            assertEquals(content.policy, page.chapterPolicy)
            assertEquals(policy, page.chapterPolicy)
            assertFalse(Json.encodeToString(page.chapterPolicy).contains("discarded-html-sentinel"))

            page.text = "<p>Replacement text</p>"
            assertEquals(content.copy(html = "<p>Replacement text</p>"), page.chapterContent)
        }
    }

    @Test
    fun `typed replacement and explicit reset cannot retain a prior document script`() {
        val page = Page(0).apply { chapterContent = protectedContent() }
        page.text = null
        page.chapterContent = ChapterContent(html = "next")
        assertEquals(ChapterContent(html = "next").policy, page.chapterPolicy)
        assertNull(page.chapterPolicy?.injectDocumentStartJavaScript)

        page.chapterContent = null
        assertNull(page.chapterPolicy)
        page.text = "<p>Legacy text</p>"
        assertNull(page.chapterPolicy?.origin)
        assertNull(page.chapterPolicy?.injectDocumentStartJavaScript)
    }

    @Test
    fun `HTML-free policy roundtrip preserves state and exact script bytes`() {
        val content = protectedContent().copy(state = "checkpoint", checkpointMessage = "Interaction needed")
        val wire = Json.encodeToString(content.policy)
        val restored = Json.decodeFromString<ChapterContentPolicy>(wire)

        assertTrue(restored.isCheckpoint)
        assertFalse(wire.contains("html"))
        assertEquals(content.policy, restored)
        assertEquals(content.copy(html = "fresh"), restored.withHtml("fresh"))
    }

    @Test
    fun `legacy adapter does not infer origin or document-start code from HTML`() {
        val content = ChapterContent.fromLegacy(
            """<meta name="origin" content="https://other.example"><script>window.start = true</script>""",
        )

        assertNull(content.origin)
        assertNull(content.injectDocumentStartJavaScript)
    }

    @Test
    fun `page reconstruction retains policy and authoritative empty hints after no-cache discard`() {
        val original = Page(5).apply {
            chapterContent = protectedContent()
            contentHints = SourceMetadata.ContentHints()
            text = null
        }
        val reindexed = Page(0).apply { copyChapterContentFrom(original) }
        val reader = ReaderPage(0).apply { copyChapterContentFrom(reindexed) }

        assertNull(reader.text)
        assertEquals(original.chapterPolicy, reader.chapterPolicy)
        assertEquals(SourceMetadata.ContentHints(), reader.contentHints)
        reader.text = "<p>Fresh</p>"
        assertEquals(protectedContent().copy(html = "<p>Fresh</p>"), reader.chapterContent)
    }

    @Test
    fun `script-only ready content is a live document producer never completed offline text`() {
        val content = ChapterContent(html = "  ", injectDocumentStartJavaScript = "window.produce = true;")

        assertTrue(content.isDocumentProducer)
        assertFalse(content.copy(injectDocumentStartJavaScript = " ").isDocumentProducer)
        assertFalse(content.copy(state = "checkpoint").isDocumentProducer)
        assertThrows<IllegalStateException> { content.requireDownloadable() }
        protectedContent().requireDownloadable()
        assertThrows<IllegalStateException> { protectedContent().copy(state = "checkpoint").requireDownloadable() }
    }

    private fun protectedContent() = ChapterContent(
        html = "<p>discarded-html-sentinel</p>",
        type = "mixed",
        noCache = true,
        noPrefetch = true,
        origin = "https://source.example:8443",
        injectDocumentStartJavaScript = "\r\nwindow.producer = '</script>';\n// exact trailing comment",
    )
}
