@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class JsPluginV3ContractTest {

    @Test
    fun `nested schema uses canonical values and preserves authored keys and options`() {
        val inputs = nativePluginInputs(
            Json.parseToJsonElement(
                """{"definitions":[{"type":"group","label":"Nested","children":[
                  {"type":"separator"},
                  {"key":"raw.key/#","label":"Mirror","type":"picker","defaultValue":"one",
                   "options":[{"label":"One","value":"one"},{"label":"Empty","value":""}]},
                  {"key":"tags","label":"Tags","type":"multitext","defaultValue":[]}
                ]}],"values":{"raw.key/#":"","tags":["a,b","two words"]}}""",
            ).jsonObject,
        )
        assertEquals(listOf("raw.key/#", "tags"), inputs.keys.toList())
        assertEquals("Picker", inputs.getValue("raw.key/#").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(JsonPrimitive(""), inputs.getValue("raw.key/#").jsonObject["value"])
        assertEquals(
            Json.parseToJsonElement("""["a,b","two words"]"""),
            inputs.getValue("tags").jsonObject["value"],
        )
    }

    @Test
    fun `settings persistence and unsupported input types retain explicit native explanations`() {
        val inputs = nativePluginInputs(
            Json.parseToJsonElement(
                """{"definitions":[
                  {"key":"session","label":"Session","type":"text","persistence":"session","defaultValue":""},
                  {"key":"rating","label":"Rating","type":"range","defaultValue":3}
                ],"values":{"session":"draft","rating":4}}""",
            ).jsonObject,
            settings = true,
        )
        val session = inputs.getValue("session").jsonObject
        assertEquals(JsonPrimitive("Unsupported"), session["type"])
        assertEquals(JsonPrimitive("draft"), session["value"])
        assertTrue(session.getValue("reason").jsonPrimitive.content.contains("session persistence"))
        assertTrue(inputs.getValue("rating").jsonObject.getValue("reason").jsonPrimitive.content.contains("range"))
    }

    @Test
    fun `incomplete and duplicate schemas fail instead of fabricating native defaults`() {
        listOf(
            """{"definitions":[]}""",
            """{"definitions":[{"type":"text","key":"a"}],"values":{}}""",
            """{"definitions":[{"type":"group"}],"values":{}}""",
            """{"definitions":[{"type":"text","key":"a"},{"type":"text","key":"a"}],"values":{"a":"x"}}""",
        ).forEach { input ->
            assertThrows<IllegalArgumentException> { nativePluginInputs(Json.parseToJsonElement(input).jsonObject) }
        }
    }

    @Test
    fun `native options require labeled string pairs without primitive or label fallback`() {
        assertEquals(
            listOf("" to "", "Exact / Label" to " value /# "),
            canonicalInputOptions(
                Json.parseToJsonElement(
                    """[{"label":"","value":""},{"label":"Exact / Label","value":" value /# "}]""",
                ),
            ),
        )
        listOf("""["legacy"]""", """[{"value":"missing label"}]""", """[{"label":"Numeric","value":1}]""")
            .forEach { input ->
                assertThrows<IllegalArgumentException> { canonicalInputOptions(Json.parseToJsonElement(input)) }
            }
        assertThrows<IllegalArgumentException> { JsonPrimitive("false").canonicalBoolean() }
        assertEquals(false, JsonPrimitive(false).canonicalBoolean())
    }

    @Test
    fun `canonical checkpoint message and policy map independently of HTML markers`() {
        val chapter = parseV3ChapterContent(
            Json.parseToJsonElement(
                """{"state":"checkpoint","contentType":"video","html":"<p>Continue</p>","message":"Continue"}""",
            ).jsonObject,
        )
        assertEquals("video", chapter.type)
        assertEquals("Continue", chapter.checkpointMessage)
        assertTrue(chapter.noCache && chapter.noPrefetch)
        assertThrows<IllegalStateException> { chapter.requireDownloadable() }
    }

    @Test
    fun `legacy chapter field names cannot silently become canonical defaults`() {
        listOf(
            """{"html":"text"}""",
            """{"state":"ready","type":"video","html":"text"}""",
            """{"state":"unknown","contentType":"novel","html":"text"}""",
            """{"state":"ready","contentType":"novel"}""",
            """{"state":"ready","contentType":"novel","html":7}""",
            """{"state":"ready","contentType":"novel","html":"text","noCache":"true"}""",
            """{"state":"checkpoint","contentType":"novel","html":"text"}""",
        ).forEach { input ->
            assertThrows<IllegalArgumentException> { parseV3ChapterContent(Json.parseToJsonElement(input).jsonObject) }
        }
    }
}
