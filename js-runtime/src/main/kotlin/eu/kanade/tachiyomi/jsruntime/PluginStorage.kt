package eu.kanade.tachiyomi.jsruntime

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

internal class PluginStorage(private val preferences: SharedPreferences) {

    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))

    fun load(pluginId: String): String {
        requireSafePluginId(pluginId)
        val prefix = databasePrefix(pluginId)
        val all = preferences.all
        return buildJsonObject {
            put(
                "database",
                buildJsonObject {
                    all.forEach { (key, value) ->
                        if (key.startsWith(prefix) && value is String) {
                            put(key.removePrefix(prefix), value)
                        }
                    }
                },
            )
            (all["${pluginId}_LocalStorage"] as? String)?.let { put("localStorage", it) }
            (all["${pluginId}_SessionStorage"] as? String)?.let { put("sessionStorage", it) }
            val hostKey = hostStateKey(pluginId)
            if (all.containsKey(hostKey)) {
                val raw = checkNotNull(all[hostKey] as? String) { "Invalid protected host state" }
                val state = Json.parseToJsonElement(raw)
                validateJsonValue(state)
                put("hostState", state) // A present JSON null must not become absence or a string.
            }
        }.toString()
    }

    fun apply(pluginId: String, mutationJson: String) {
        requireSafePluginId(pluginId)
        val prefix = databasePrefix(pluginId)
        val mutations = Json.parseToJsonElement(mutationJson) as? JsonArray
            ?: error("Invalid plugin storage mutation batch")
        // Validate the whole batch before even creating an editor; never commit a partial prefix.
        val batch = mutations.map { value ->
            val mutation = value as? JsonObject ?: error("Invalid plugin storage mutation")
            when (mutation.string("type")) {
                "set" -> {
                    requireSafeKey(mutation.string("key"))
                    mutation.string("value")
                }
                "delete" -> requireSafeKey(mutation.string("key"))
                "clear" -> Unit
                "webStorage" -> {
                    mutation.string("localStorage")
                    mutation.string("sessionStorage")
                }
                "hostState" -> validateJsonValue(
                    mutation["value"] ?: error("Missing protected host state value"),
                )
                else -> error("Unknown plugin storage mutation")
            }
            mutation
        }
        val protectedKey = hostStateKey(pluginId)
        val changesHostState = batch.any { it.string("type") == "hostState" }
        val previousHostState = preferences.all[protectedKey]
        require(!changesHostState || previousHostState == null || previousHostState is String) {
            "Invalid protected host state"
        }
        val editor = preferences.edit()
        val databaseKeys = preferences.all.keys.filterTo(mutableSetOf()) { it.startsWith(prefix) }
        for (mutation in batch) {
            when (mutation.string("type")) {
                "set" -> {
                    val key = prefix + mutation.string("key")
                    editor.putString(key, mutation.string("value"))
                    databaseKeys.add(key)
                }
                "delete" -> {
                    val key = prefix + mutation.string("key")
                    editor.remove(key)
                    databaseKeys.remove(key)
                }
                "clear" -> {
                    databaseKeys.forEach { editor.remove(it) }
                    databaseKeys.clear()
                }
                "webStorage" -> {
                    editor.putString("${pluginId}_LocalStorage", mutation.string("localStorage"))
                    editor.putString("${pluginId}_SessionStorage", mutation.string("sessionStorage"))
                }
                "hostState" -> editor.putString(protectedKey, mutation.getValue("value").toString())
            }
        }
        val committed = try {
            editor.commit()
        } catch (_: Exception) {
            false
        }
        if (!committed) {
            // Android commit(false) can still update its in-memory map. Without this narrow recovery,
            // a later ordinary commit could persist an abandoned activation/reset after file rollback.
            // Keep ordinary retained mutations; restore only the unacknowledged protected envelope.
            if (changesHostState) {
                val recovery = preferences.edit()
                if (previousHostState is String) {
                    recovery.putString(protectedKey, previousHostState)
                } else {
                    recovery.remove(protectedKey)
                }
                check(recovery.commit()) { "Could not recover protected plugin storage" }
            }
            error("Could not persist plugin storage")
        }
    }

    private fun requireSafePluginId(pluginId: String) {
        require(pluginId.isNotBlank() && ".." !in pluginId && '/' !in pluginId && '\\' !in pluginId) {
            "Unsafe plugin id"
        }
    }

    private fun requireSafeKey(key: String): String {
        require(key.isNotBlank()) { "Plugin storage key must not be blank" }
        return key
    }

    private fun databasePrefix(pluginId: String) = "${pluginId}_DB_"

    // No underscore occurs in this namespace, so no plugin's *_DB_ / *_LocalStorage key can collide.
    private fun hostStateKey(pluginId: String) = "hostState:" + pluginId
        .map { it.code.toString(16).padStart(4, '0') }.joinToString("")

    private fun JsonObject.string(key: String): String {
        val value = this[key] as? JsonPrimitive
        require(value != null && value.isString) { "Invalid plugin storage mutation field" }
        return value.content
    }

    private fun validateJsonValue(value: JsonElement) {
        when (value) {
            JsonNull -> Unit
            is JsonObject -> value.values.forEach(::validateJsonValue)
            is JsonArray -> value.forEach(::validateJsonValue)
            is JsonPrimitive -> require(
                value.isString || value.booleanOrNull != null || value.doubleOrNull?.isFinite() == true,
            ) { "Invalid protected host state JSON" }
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "js_plugin_storage"
    }
}
