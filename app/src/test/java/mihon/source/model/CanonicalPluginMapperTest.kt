package mihon.source.model

import kotlinx.collections.immutable.persistentMapOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CanonicalPluginMapperTest {
    @Test
    fun `all twelve leaves round trip recursive layout and exact effective values`() {
        val inputs = CanonicalPluginMapper.decodeInputs(ALL_INPUTS, PluginInputSchemaKind.SETTING)
        val group = inputs.definitions.first() as PluginInputNode.Group
        assertEquals("Outer", group.label)
        assertEquals(PluginInputNode.Separator, group.children.first())
        assertEquals(PluginInputKind.entries.toSet(), inputs.definitions.inputFields().map { it.type }.toSet())
        assertEquals(PluginInputValue.StringValue(""), inputs.values["raw.key /#"])
        assertEquals(PluginInputValue.NumberValue(0.0), inputs.values["number"])
        assertEquals(PluginInputValue.BooleanValue(false), inputs.values["switch"])
        assertEquals(PluginInputValue.StringValue(""), inputs.values["picker"])
        assertEquals("2026-12-12T01:02:03.004+07:00", (inputs.values["datetime"] as PluginInputValue.StringValue).value)
        val field = inputs.definitions.inputFields().first()
        assertEquals(PluginSettingPersistence.SESSION, field.persistence)
        assertEquals(true, field.autocomplete)
        val encoded = CanonicalPluginMapper.encodeInputs(inputs, PluginInputSchemaKind.SETTING)
        assertEquals(inputs, CanonicalPluginMapper.decodeInputs(encoded, PluginInputSchemaKind.SETTING))
        assertEquals(setOf("definitions", "values"), encoded.keys)
        assertEquals(12, encoded.getValue("values").jsonObject.size)
    }

    @Test
    fun `mapping is structural and does not reproduce authoritative field validation`() {
        val input = """{"definitions":[
          {"type":"number","key":"n","label":"N","defaultValue":-5,"min":10,"max":0,"step":-1},
          {"type":"datetime","key":"d","label":"D","defaultValue":"API owns date validation"},
          {"type":"color","key":"c","label":"C","defaultValue":"API owns color validation"},
          {"type":"picker","key":"p","label":"P","defaultValue":"unknown","options":[]}
        ],"values":{"n":-20,"d":"not a date","c":"not a color","p":"not an option"}}"""
        val inputs = CanonicalPluginMapper.decodeInputs(input, PluginInputSchemaKind.FILTER)
        assertEquals(PluginInputValue.NumberValue(-20.0), inputs.values["n"])
        assertEquals(PluginInputValue.StringValue("not a date"), inputs.values["d"])
        assertEquals(
            inputs,
            CanonicalPluginMapper.decodeInputs(
                CanonicalPluginMapper.encodeInputs(inputs, PluginInputSchemaKind.FILTER),
                PluginInputSchemaKind.FILTER,
            ),
        )
    }

    @Test
    fun `restart guidance round trips only on setting fields`() {
        for (flag in listOf(true, false)) {
            val json = """{"definitions":[
              {"type":"switch","key":"limit","label":"Limit","defaultValue":false,"requiresRestart":$flag}
            ],"values":{"limit":false}}"""
            val inputs = CanonicalPluginMapper.decodeInputs(json, PluginInputSchemaKind.SETTING)
            assertEquals(flag, inputs.definitions.inputFields().single().requiresRestart)
            val encoded = CanonicalPluginMapper.encodeInputs(inputs, PluginInputSchemaKind.SETTING)
            assertEquals(inputs, CanonicalPluginMapper.decodeInputs(encoded, PluginInputSchemaKind.SETTING))
            assertThrows<IllegalArgumentException> {
                CanonicalPluginMapper.decodeInputs(json, PluginInputSchemaKind.FILTER)
            }
            assertThrows<IllegalArgumentException> {
                CanonicalPluginMapper.decodeInputs(
                    json.replace("\"requiresRestart\":$flag", "\"requiresRestart\":\"$flag\""),
                    PluginInputSchemaKind.SETTING,
                )
            }
        }
    }

    @Test
    fun `absent metadata stays absent and persistence is only accepted for settings`() {
        val json = """{"definitions":[{"type":"text","key":"k","label":"","defaultValue":""}],"values":{"k":""}}"""
        val inputs = CanonicalPluginMapper.decodeInputs(json, PluginInputSchemaKind.FILTER)
        val field = inputs.definitions.inputFields().single()
        assertNull(field.autocomplete)
        assertNull(field.persistence)
        assertNull(field.requiresRestart)
        val encoded = CanonicalPluginMapper.encodeInputs(inputs, PluginInputSchemaKind.FILTER)
        assertEquals(
            setOf("type", "key", "label", "defaultValue"),
            encoded["definitions"]!!.jsonArray.single().jsonObject.keys,
        )
        assertThrows<IllegalArgumentException> {
            CanonicalPluginMapper.decodeInputs(
                json.replace("\"defaultValue\"", "\"persistence\":\"session\",\"defaultValue\""),
                PluginInputSchemaKind.FILTER,
            )
        }
    }

    @Test
    fun `malformed shapes old aliases missing values and duplicate keys never fabricate defaults`() {
        val invalid = listOf(
            "{}",
            """{"definitions":[],"values":null}""",
            """{"definitions":[],"values":{"extra":0}}""",
            """{"definitions":[{"type":"separator","key":"fake"}],"values":{}}""",
            """{"definitions":[{"type":"group","label":"G"}],"values":{}}""",
            """{"definitions":[{"type":"Text","key":"a","label":"A","value":"old"}],"values":{"a":"x"}}""",
            """{"definitions":[{"type":"text","key":"a","label":"A","defaultValue":""}],"values":{}}""",
            """{"definitions":[{"type":"switch","key":"a","label":"A","defaultValue":false}],"values":{"a":"false"}}""",
            """{"definitions":[{"type":"number","key":"a","label":"A","defaultValue":0}],"values":{"a":"0"}}""",
            """{"definitions":[{"type":"number","key":"a","label":"A","defaultValue":0}],"values":{"a":1e999}}""",
            """{"definitions":[{"type":"picker","key":"a","label":"A","defaultValue":"","options":["old"]}],"values":{"a":""}}""",
            """{"definitions":[{"type":"text","key":"a","label":"A","defaultValue":""},
              {"type":"group","label":"G","children":[{"type":"text","key":"a","label":"B","defaultValue":""}]}],"values":{"a":""}}""",
        )
        invalid.forEach { json ->
            assertThrows<IllegalArgumentException> {
                CanonicalPluginMapper.decodeInputs(json, PluginInputSchemaKind.FILTER)
            }
        }
    }

    @Test
    fun `parser failures have no authored input or retained parser cause`() {
        val error = assertThrows<IllegalArgumentException> {
            CanonicalPluginMapper.decodeInputs("{\"password\":\"private-secret", PluginInputSchemaKind.SETTING)
        }
        assertFalse(error.message.orEmpty().contains("private-secret"))
        assertNull(error.cause)
    }

    @Test
    fun `homepage may be empty or custom only and identity ignores title`() {
        assertNull(CanonicalPluginMapper.decodeHomepage("[]").initialAction())
        val homepage = CanonicalPluginMapper.decodeHomepage(
            """[
          {"type":"custom","title":"Same","value":" raw /# token "},
          {"type":"latest"},{"type":"custom","title":"Same","value":"other"}
        ]""",
        )
        assertEquals(
            PluginHomepageAction.Custom(" raw /# token "),
            homepage.initialAction(PluginHomepageAction.Popular),
        )
        assertEquals(PluginHomepageAction.Latest, homepage.initialAction(PluginHomepageAction.Latest))
        assertEquals(homepage, CanonicalPluginMapper.decodeHomepage(CanonicalPluginMapper.encodeHomepage(homepage)))
        assertThrows<IllegalArgumentException> {
            CanonicalPluginMapper.decodeHomepage(
                """[{"type":"custom","title":"A","value":"same"},{"type":"custom","title":"B","value":"same"}]""",
            )
        }
    }

    @Test
    fun `filter and setting kinds use the same strict suggestion envelope preserving values`() {
        assertEquals("filter", PluginInputSchemaKind.FILTER.wireName)
        assertEquals("setting", PluginInputSchemaKind.SETTING.wireName)
        val suggestions = CanonicalPluginMapper.decodeSuggestions(
            """{"suggestions":[{"label":"Display","value":" id \nvalue "},{"label":"Empty","value":""}]}""",
        )
        assertEquals(listOf("Display" to " id \nvalue ", "Empty" to ""), suggestions.map { it.label to it.value })
        listOf("[]", "{}", """{"suggestions":["raw"]}""").forEach { json ->
            assertThrows<IllegalArgumentException> { CanonicalPluginMapper.decodeSuggestions(json) }
        }
    }

    @Test
    fun `submitted action and search keep omission exact keys and independent long page`() {
        val action = SubmittedPluginListing.Homepage(PluginHomepageAction.Custom(" raw /# "))
        val payload = CanonicalPluginMapper.encodeListing(action, 2_147_483_648L)
        assertEquals(JsonPrimitive(2_147_483_648L), payload["page"])
        assertEquals(setOf("page", "action"), payload.keys)
        assertEquals(Json.parseToJsonElement("""{"type":"custom","value":" raw /# "}"""), payload["action"])
        assertTrue("filters" !in payload && "query" !in payload && "sessionId" !in payload)
        val explicitEmpty = CanonicalPluginMapper.encodeListing(action.copy(filters = persistentMapOf()), 8)
        assertEquals(JsonObject(emptyMap()), explicitEmpty["filters"])
        val search = CanonicalPluginMapper.encodeListing(SubmittedPluginListing.Search(" O'Brien /# "), 8)
        assertEquals(JsonPrimitive(" O'Brien /# "), search["query"])
        assertTrue("action" !in search)
    }

    companion object {
        private val ALL_INPUTS = """{"definitions":[{"type":"group","label":"Outer","children":[
          {"type":"separator"},
          {"type":"text","key":"raw.key /#","label":"Text","defaultValue":"default","autocomplete":true,"persistence":"session"},
          {"type":"password","key":"password","label":"Password","defaultValue":""},
          {"type":"multitext","key":"multitext","label":"Multi","defaultValue":[]},
          {"type":"number","key":"number","label":"Number","defaultValue":1,"min":0,"max":10,"step":0.1},
          {"type":"range","key":"range","label":"Range","defaultValue":0},
          {"type":"group","label":"Inner","children":[
            {"type":"datetime","key":"datetime","label":"Date","defaultValue":"2026-12-12T01:02:03.004+07:00"},
            {"type":"switch","key":"switch","label":"Switch","defaultValue":true},
            {"type":"picker","key":"picker","label":"Picker","defaultValue":"x","options":[{"label":"X label","value":"x"},{"label":"Empty","value":""}]},
            {"type":"radio","key":"radio","label":"Radio","defaultValue":"id","options":[{"label":"Display","value":"id"}]},
            {"type":"checkbox","key":"checkbox","label":"Checks","defaultValue":[],"options":[{"label":"Display","value":"id"}]},
            {"type":"xcheckbox","key":"xcheckbox","label":"Exclude","defaultValue":{"include":[],"exclude":[]},"options":[{"label":"Display","value":"id"}]},
            {"type":"color","key":"color","label":"Color","defaultValue":"#abcdef","persistence":"until-update"}
          ]}
        ]}],"values":{"raw.key /#":"","password":"","multitext":[""," value,word "],"number":0,"range":0.1234567890123456,
          "datetime":"2026-12-12T01:02:03.004+07:00","switch":false,"picker":"","radio":"id","checkbox":[],
          "xcheckbox":{"include":[],"exclude":["id"]},"color":"#aBcDeF"}}"""
    }
}
