@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Language-neutral fixtures can also be checked against the API's canonical normalizer. */
internal object CanonicalCacheFixtures {
    data class Case(val name: String, val valid: Boolean, val body: String)

    val cases: List<Case> by lazy {
        val resource = requireNotNull(javaClass.getResourceAsStream("/jsplugin/canonical-cache-validity-cases.json"))
        val fixture = resource.bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
        val base = fixture.getValue("base").jsonObject
        fixture.getValue("cases").jsonArray.map { entry ->
            val row = entry.jsonObject
            val body = row.getValue("patches").jsonArray.fold(base) { document, patch ->
                val operation = patch.jsonObject
                replace(
                    document,
                    operation.getValue("path").jsonArray.map { it.jsonPrimitive.content },
                    operation["remove"]?.jsonPrimitive?.boolean == true,
                    operation["value"],
                )
            }
            Case(
                row.getValue("name").jsonPrimitive.content,
                row.getValue("valid").jsonPrimitive.boolean,
                body.toString(),
            )
        }
    }

    private fun replace(
        document: JsonObject,
        path: List<String>,
        removeValue: Boolean,
        value: JsonElement?,
    ): JsonObject = JsonObject(
        document.toMutableMap().apply {
            val key = path.first()
            when {
                path.size > 1 -> put(key, replace(getValue(key).jsonObject, path.drop(1), removeValue, value))
                removeValue -> remove(key)
                else -> put(key, requireNotNull(value))
            }
        },
    )
}
