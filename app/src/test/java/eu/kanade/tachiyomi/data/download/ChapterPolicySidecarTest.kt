package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ChapterPolicySidecarTest {

    @Test
    fun `typed sidecar roundtrip leaves exact HTML and script bytes unchanged without granting execution`() {
        val policy = ChapterContentPolicy(
            type = "mixed",
            noPrefetch = true,
            origin = "https://source.example:8443",
            injectDocumentStartJavaScript = "\r\nwindow.early = '</script>';\n// comment",
        )
        val html = "<p> Exact &amp; unchanged\r\n</p>"
        val wire = ChapterPolicySidecar.encode(listOf(ChapterPolicySidecar.Entry("001.html", policy)))
        val content = ChapterPolicySidecar.content("001.html", html, ChapterPolicySidecar.decode(wire))

        assertEquals(html, content.html)
        assertEquals(policy, content.policy)
        assertFalse(wire.contains(html))
    }

    @Test
    fun `legacy download adapts only in memory with no origin or script inference`() {
        val html = """<meta id="no-cache-marker"><script>window.early = true</script>"""
        val content = ChapterPolicySidecar.content("001.html", html, null)

        assertEquals(html, content.html)
        assertEquals("novel", content.type)
        assertEquals(true, content.noCache)
        assertNull(content.origin)
        assertNull(content.injectDocumentStartJavaScript)

        assertEquals("image", ChapterPolicySidecar.content("001.html", "<img src='a.jpg'>", null, "image").type)
        assertEquals("video", ChapterPolicySidecar.content("001.html", "<p>vid</p>", null, "video").type)
        assertEquals("mixed", ChapterPolicySidecar.content("001.html", "<p>mix</p>", null, "mixed").type)
        assertEquals(
            "video",
            ChapterPolicySidecar.content(
                "001.html",
                """<meta name="nekori-chapter-type" content="video">""",
                null,
                "mixed",
            ).type,
        )
    }

    @Test
    fun `malformed recognized envelopes cannot become trusted legacy content`() {
        for (wire in listOf(
            "{}",
            "null",
            """{"schemaVersion":2,"pages":[]}""",
            """{"schemaVersion":1,"pages":[],"unknown":true}""",
            """{"schemaVersion":1,"pages":[{"file":"../001.html","policy":{}}]}""",
            """{"schemaVersion":1,"pages":[{"file":"001.html","policy":{"origin":false}}]}""",
        )) {
            assertThrows<IllegalArgumentException> { ChapterPolicySidecar.decode(wire) }
        }
        val policies = ChapterPolicySidecar.decode(
            ChapterPolicySidecar.encode(listOf(ChapterPolicySidecar.Entry("001.html", ChapterContentPolicy()))),
        )
        assertThrows<IllegalArgumentException> { ChapterPolicySidecar.content("002.html", "text", policies) }
    }

    @Test
    fun `checkpoint duplicate and unsafe file policy never persists as a completed chapter`() {
        assertThrows<IllegalArgumentException> {
            ChapterPolicySidecar.encode(
                listOf(ChapterPolicySidecar.Entry("001.html", ChapterContentPolicy(state = "checkpoint"))),
            )
        }
        val noCacheEntry = ChapterPolicySidecar.Entry("001.html", ChapterContentPolicy(noCache = true))
        assertEquals(
            mapOf("001.html" to ChapterContentPolicy(noCache = true)),
            ChapterPolicySidecar.decode(ChapterPolicySidecar.encode(listOf(noCacheEntry))),
        )
        val entry = ChapterPolicySidecar.Entry("001.html", ChapterContentPolicy())
        assertThrows<IllegalArgumentException> { ChapterPolicySidecar.encode(listOf(entry, entry)) }
        for (file in listOf("", ".", "..", "x/y.html", "x\\y.html", "x\u0000.html")) {
            assertThrows<IllegalArgumentException> { ChapterPolicySidecar.encode(listOf(entry.copy(file = file))) }
        }
    }
}
