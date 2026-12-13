package eu.kanade.tachiyomi.jsplugin.source

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class JsPluginV3ChapterContractTest {

    @Test
    fun `origin omission and explicit null both retain default behavior`() {
        assertNull(parseV3ChapterContent(chapter()).origin)
        assertNull(parseV3ChapterContent(chapter("origin" to JsonNull)).origin)
        assertNull(parseV3ChapterContent(chapter()).injectDocumentStartJavaScript)
    }

    @Test
    fun `canonical origin and script are detached typed fields with exact bytes`() {
        val script = " \r\n'use strict';\nwindow.value = '</script>\\n';\n// trailing comment"
        val content = parseV3ChapterContent(
            chapter(
                "origin" to JsonPrimitive("https://source.example:8443"),
                "injectDocumentStartJavaScript" to JsonPrimitive(script),
            ),
        )

        assertEquals("https://source.example:8443", content.origin)
        assertEquals(script, content.injectDocumentStartJavaScript)
        assertEquals(script, content.policy.injectDocumentStartJavaScript)
        assertEquals("<p>Canonical</p>", content.html)
    }

    @Test
    fun `only origin permits explicit null and non-string optional fields reject`() {
        val wrongShapes = listOf(
            JsonPrimitive(false),
            JsonPrimitive(17),
            JsonArray(emptyList()),
            JsonObject(emptyMap()),
        )
        for (value in wrongShapes) {
            assertThrows<IllegalArgumentException> { parseV3ChapterContent(chapter("origin" to value)) }
        }
        for (value in wrongShapes + JsonNull) {
            assertThrows<IllegalArgumentException> {
                parseV3ChapterContent(chapter("injectDocumentStartJavaScript" to value))
            }
        }
        assertEquals(
            "",
            parseV3ChapterContent(chapter("injectDocumentStartJavaScript" to JsonPrimitive("")))
                .injectDocumentStartJavaScript,
        )
    }

    @Test
    fun `canonical policy never comes from HTML markers or script tags`() {
        val html = """<meta id="no-cache-marker"><meta name="origin" content="https://other.example">""" +
            "<script>window.start = true</script>"
        val content = parseV3ChapterContent(chapter("html" to JsonPrimitive(html)))

        assertEquals(html, content.html)
        assertFalse(content.noCache)
        assertFalse(content.noPrefetch)
        assertNull(content.origin)
        assertNull(content.injectDocumentStartJavaScript)
    }

    @Test
    fun `checkpoint restrictions survive alongside typed document policy`() {
        val content = parseV3ChapterContent(
            chapter(
                "state" to JsonPrimitive("checkpoint"),
                "message" to JsonPrimitive("Interaction needed"),
                "noCache" to JsonPrimitive(false),
                "noPrefetch" to JsonPrimitive(false),
                "origin" to JsonPrimitive("https://source.example"),
                "injectDocumentStartJavaScript" to JsonPrimitive("window.checkpoint = true;"),
            ),
        )

        assertTrue(content.isCheckpoint)
        assertTrue(content.noCache)
        assertTrue(content.noPrefetch)
        assertEquals("Interaction needed", content.policy.checkpointMessage)
        assertEquals("https://source.example", content.policy.origin)
        assertThrows<IllegalStateException> { content.requireDownloadable() }
    }

    private fun chapter(vararg overrides: Pair<String, JsonElement>): JsonObject = buildJsonObject {
        put("state", "ready")
        put("contentType", "novel")
        put("html", "<p>Canonical</p>")
        overrides.forEach { (key, value) -> put(key, value) }
    }
}
