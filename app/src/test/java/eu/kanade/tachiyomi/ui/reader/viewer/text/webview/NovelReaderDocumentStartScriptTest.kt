package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import androidx.webkit.ScriptHandler
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Registration ownership only. These fakes cannot establish real AndroidX execution/frame ordering. */
class NovelReaderDocumentStartScriptTest {

    @Test
    fun `registration uses only the exact document origin and a main-frame guard`() {
        val source = "\r\nwindow.early = '</script>';\n// trailing comment"
        val registrations = mutableListOf<Registration>()
        val owner = owner(registrations)

        owner.replaceForDocument(policy(source))

        val registration = registrations.single()
        assertEquals(setOf("https://source.example:8443"), registration.origins)
        assertEquals("if (window === window.top) {\n$source\n}\n", registration.script)
        assertFalse(registration.script.contains("window.nekori"))
        assertFalse(registration.script.contains("eval("))
        assertEquals(0, registration.removals)
    }

    @Test
    fun `replacement and explicit retirement remove only the owned registration`() {
        val registrations = mutableListOf<Registration>()
        val owner = owner(registrations)
        owner.replaceForDocument(policy("window.first = true;"))
        owner.replaceForDocument(policy("window.second = true;"))

        assertEquals(1, registrations[0].removals)
        assertEquals(0, registrations[1].removals)
        owner.clear()
        owner.clear()
        assertEquals(1, registrations[0].removals)
        assertEquals(1, registrations[1].removals)
    }

    @Test
    fun `document without a script removes the prior handler without demanding feature support`() {
        val registrations = mutableListOf<Registration>()
        var supported = true
        val owner = owner(registrations) { supported }
        owner.replaceForDocument(policy("window.first = true;"))
        supported = false

        owner.replaceForDocument(policy(null))

        assertEquals(1, registrations.size)
        assertEquals(1, registrations[0].removals)
    }

    @Test
    fun `unsupported requested injection retires the old handler and fails without a late substitute`() {
        val registrations = mutableListOf<Registration>()
        var supported = true
        val owner = owner(registrations) { supported }
        owner.replaceForDocument(policy("window.first = true;"))
        supported = false

        val failure = assertThrows<IllegalStateException> {
            owner.replaceForDocument(policy("private-author-script-sentinel"))
        }

        assertEquals(1, registrations.size)
        assertEquals(1, registrations[0].removals)
        assertTrue(failure.message.orEmpty().contains("update WebView"))
        assertFalse(failure.message.orEmpty().contains("private-author-script-sentinel"))
        owner.clear()
        assertEquals(1, registrations[0].removals)
    }

    @Test
    fun `platform registration failure is explicit after removing the prior handler`() {
        val prior = Registration("previous", setOf("https://source.example:8443"))
        var calls = 0
        val owner = NovelReaderDocumentStartScript(
            isSupported = { true },
            addScript = { _, _ ->
                if (++calls == 1) prior else error("Platform registration failed")
            },
        )
        owner.replaceForDocument(policy("first"))
        assertThrows<IllegalStateException> { owner.replaceForDocument(policy("second")) }
        owner.clear()

        assertEquals(2, calls)
        assertEquals(1, prior.removals)
    }

    @Test
    fun `local video never registers live source document-start code`() {
        val registrations = mutableListOf<Registration>()
        val owner = owner(registrations) { error("No source script may be installed") }
        val local = NovelReaderDocumentPolicy.prepare(
            "https://source.example:8443/book/",
            ChapterContentPolicy(injectDocumentStartJavaScript = "window.source = true;"),
            { true },
            localVideo = true,
        )

        assertNull(local.injectDocumentStartJavaScript)
        owner.replaceForDocument(local)
        assertTrue(registrations.isEmpty())
    }

    private fun policy(script: String?) = NovelReaderDocumentPolicy.prepare(
        "https://source.example:8443/book/chapter",
        ChapterContentPolicy(injectDocumentStartJavaScript = script),
        { true },
    )

    private fun owner(registrations: MutableList<Registration>, supported: () -> Boolean = { true }) =
        NovelReaderDocumentStartScript(
            isSupported = supported,
            addScript = { script, origins ->
                Registration(script, origins.toSet()).also { registrations.add(it) }
            },
        )

    private class Registration(val script: String, val origins: Set<String>) : ScriptHandler {
        var removals = 0

        override fun remove() {
            removals++
        }
    }
}
