package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class NovelReaderDocumentPolicyTest {

    @Test
    fun `omitted origin preserves the complete resolved base without inventing a grant`() {
        val base = "https://SOURCE.example:443/book//directory/chapter?token=opaque#part"
        val policy = NovelReaderDocumentPolicy.prepare(base, ChapterContentPolicy(), { error("No explicit origin") })

        assertEquals(base, policy.baseUrl)
        assertEquals("https://source.example", policy.origin)
        assertNull(policy.injectDocumentStartJavaScript)
    }

    @Test
    fun `same allowed origin preserves the resolved resource directory and checks authorization`() {
        val base = "https://source.example:443/book//directory/chapter?opaque=value"
        val checked = mutableListOf<String>()
        val policy = NovelReaderDocumentPolicy.prepare(
            base,
            ChapterContentPolicy(origin = "https://source.example"),
            { checked.add(it) },
        )

        assertEquals(base, policy.baseUrl)
        assertEquals(listOf("https://source.example"), checked)
    }

    @Test
    fun `different allowed origin uses its root never an old directory or an opaque source path`() {
        val policy = NovelReaderDocumentPolicy.prepare(
            "https://source.example/book//raw#chapter",
            ChapterContentPolicy(origin = "https://media.example:8443"),
            { it == "https://media.example:8443" },
        )

        assertEquals("https://media.example:8443/", policy.baseUrl)
        assertEquals("https://media.example:8443", policy.origin)
    }

    @Test
    fun `denied supplied origin cannot fall back even when it matches the resolved base`() {
        for (origin in listOf("https://source.example", "https://denied.example")) {
            val failure = assertThrows<IllegalArgumentException> {
                NovelReaderDocumentPolicy.prepare(
                    "https://source.example/directory/chapter",
                    ChapterContentPolicy(origin = origin, injectDocumentStartJavaScript = "private-script-sentinel"),
                    { false },
                )
            }
            assertFalse(failure.message.orEmpty().contains(origin))
            assertFalse(failure.message.orEmpty().contains("private-script-sentinel"))
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "null", "https://source.example/", "https://source.example/path",
            "https://source.example?query", "https://source.example#fragment",
            "https://user:password@source.example", "https://@source.example",
            "HTTPS://source.example", "https://SOURCE.example", "https://source.example:443",
            "https://source.example:08443", "https://source.example:65536", "https://source.example:",
            "https://bücher.example", "https://[0:0:0:0:0:0:0:1]", "https://*.example",
            "https://127.1", "https://127.0.0.1.", "https://0177.0.0.1", "https://0x7f000001",
            "https://[::ffff:192.0.2.1]",
            " https://source.example", "https://source.example\n", "file:///book.html", "ftp://source.example",
        ],
    )
    fun `noncanonical or unsafe explicit origins reject before policy evaluation`(origin: String) {
        var checked = false
        assertThrows<IllegalArgumentException> {
            NovelReaderDocumentPolicy.prepare(
                "https://source.example/book/",
                ChapterContentPolicy(origin = origin),
                {
                    checked = true
                    true
                },
            )
        }
        assertFalse(checked)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "https://source.example", "http://source.example", "https://source.example:8443",
            "http://127.0.0.1:8080", "https://source.example:0", "https://[::1]:8443",
            "https://xn--bcher-kva.example", "https://source.example.",
            "https://[::ffff:c000:201]",
        ],
    )
    fun `canonical origins retain exact scheme host and effective port`(origin: String) {
        val policy = NovelReaderDocumentPolicy.prepare(
            "https://different.example/book/",
            ChapterContentPolicy(origin = origin),
            { true },
        )
        assertEquals(origin, policy.origin)
        assertEquals("$origin/", policy.baseUrl)
    }

    @Test
    fun `script presence never forces append navigation but incompatible explicit origin does`() {
        val initial = NovelReaderDocumentPolicy.prepare(
            "https://source.example/book/one",
            ChapterContentPolicy(injectDocumentStartJavaScript = "window.initial = true;"),
            { true },
        )
        val next = ChapterContentPolicy(injectDocumentStartJavaScript = "window.append = true;")

        fun prepare(origin: String? = null) = NovelReaderDocumentPolicy.prepare(
            "https://source.example/book/two",
            next.copy(origin = origin),
            { it != "https://denied.example" },
        )

        val other = prepare("https://other.example")
        assertFalse(initial.requiresDocumentNavigation(prepare()))
        assertFalse(initial.requiresDocumentNavigation(prepare(initial.origin)))
        assertTrue(initial.requiresDocumentNavigation(other))
        assertTrue(other.requiresDocumentNavigation(prepare()))
        assertFalse(other.requiresDocumentNavigation(prepare(other.origin)))
        assertThrows<IllegalArgumentException> { prepare("https://denied.example") }
    }

    @Test
    fun `local video suppresses the source producer without changing the resolved document base`() {
        val chapter = ChapterContentPolicy(injectDocumentStartJavaScript = "\r\nwindow.source = true;\n")
        val ordinary = NovelReaderDocumentPolicy.prepare("https://source.example/book/", chapter, { true })
        val local = NovelReaderDocumentPolicy.prepare(
            "https://source.example/book/",
            chapter,
            { true },
            localVideo = true,
        )

        assertEquals(chapter.injectDocumentStartJavaScript, ordinary.injectDocumentStartJavaScript)
        assertNull(local.injectDocumentStartJavaScript)
        assertEquals(ordinary.baseUrl, local.baseUrl)
        assertEquals(ordinary.origin, local.origin)
    }
}
