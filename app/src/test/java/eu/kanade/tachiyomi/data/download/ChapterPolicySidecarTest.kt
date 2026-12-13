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
        assertEquals(true, content.noCache)
        assertNull(content.origin)
        assertNull(content.injectDocumentStartJavaScript)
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
    fun `checkpoint no-cache duplicate and unsafe file policy never persists as a completed chapter`() {
        for (policy in listOf(ChapterContentPolicy(state = "checkpoint"), ChapterContentPolicy(noCache = true))) {
            assertThrows<IllegalArgumentException> {
                ChapterPolicySidecar.encode(listOf(ChapterPolicySidecar.Entry("001.html", policy)))
            }
        }
        val entry = ChapterPolicySidecar.Entry("001.html", ChapterContentPolicy())
        assertThrows<IllegalArgumentException> { ChapterPolicySidecar.encode(listOf(entry, entry)) }
        for (file in listOf("", ".", "..", "x/y.html", "x\\y.html", "x\u0000.html")) {
            assertThrows<IllegalArgumentException> { ChapterPolicySidecar.encode(listOf(entry.copy(file = file))) }
        }
    }
}
