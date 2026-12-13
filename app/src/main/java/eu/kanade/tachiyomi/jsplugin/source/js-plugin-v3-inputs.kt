@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin.source

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal fun JsonElement?.canonicalString(): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("Expected a canonical string")

internal fun JsonElement?.canonicalBoolean(): Boolean =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        ?: throw IllegalArgumentException("Expected a canonical boolean")

internal fun JsonElement?.canonicalStringList(): List<String> =
    (this as? JsonArray)?.map { it.canonicalString() }
        ?: throw IllegalArgumentException("Expected a canonical string array")

/** Options already have labels and string values; legacy primitives normalize inside the API. */
internal fun canonicalInputOptions(value: JsonElement?): List<Pair<String, String>> =
    (value as? JsonArray)?.map { element ->
        val option = element as? JsonObject ?: throw IllegalArgumentException("Expected a canonical option")
        option["label"].canonicalString() to option["value"].canonicalString()
    } ?: throw IllegalArgumentException("Expected canonical options")

/** Flatten the canonical input tree only where native preference/filter widgets need flat rows. */
internal fun nativePluginInputs(schema: JsonObject, settings: Boolean = false): JsonObject {
    val definitions = schema["definitions"] as? JsonArray
        ?: throw IllegalArgumentException("Plugin inputs have no definitions")
    val values = schema["values"] as? JsonObject
        ?: throw IllegalArgumentException("Plugin inputs have no effective values")
    val result = linkedMapOf<String, JsonElement>()
    fun visit(nodes: JsonArray) {
        nodes.forEach { element ->
            val node = element as? JsonObject ?: throw IllegalArgumentException("Invalid input node")
            val type = node["type"].canonicalString()
            when (type) {
                "group" -> visit(
                    node["children"] as? JsonArray
                        ?: throw IllegalArgumentException("Input group has no children"),
                )
                "separator" -> Unit
                else -> {
                    val key = node["key"].canonicalString()
                    require(key !in result) { "Duplicate input key: $key" }
                    val nativeType = when (type) {
                        "text" -> "Text"
                        "picker" -> if (settings) "Select" else "Picker"
                        "checkbox" -> if (settings) "CheckboxGroup" else "Checkbox"
                        "switch" -> "Switch"
                        "multitext" -> if (settings) null else "MultiText"
                        "xcheckbox" -> if (settings) null else "XCheckbox"
                        else -> null
                    }
                    val persistence = node["persistence"]?.canonicalString()
                    val reason = when {
                        settings && persistence != null && persistence != "persistent" ->
                            "TODO: native settings UI does not support $persistence persistence"
                        nativeType == null ->
                            "TODO: native ${if (settings) "settings" else "filters"} UI does not support input type $type"
                        else -> null
                    }
                    result[key] = JsonObject(
                        node.toMutableMap().apply {
                            put("type", JsonPrimitive(if (reason == null) nativeType!! else "Unsupported"))
                            put(
                                "value",
                                values[key] ?: throw IllegalArgumentException("Input has no effective value: $key"),
                            )
                            reason?.let { put("reason", JsonPrimitive(it)) }
                        },
                    )
                }
            }
        }
    }
    visit(definitions)
    return JsonObject(result)
}
