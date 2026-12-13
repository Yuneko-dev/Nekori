package eu.kanade.tachiyomi.jsruntime

import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PluginStorageHostStateTest {
    private val preferences = MemoryPreferences()
    private val storage = PluginStorage(preferences)
    private fun snapshot(id: String = "plugin") = Json.parseToJsonElement(storage.load(id)).jsonObject

    @Test
    fun `legacy snapshot strings and mutations stay compatible without inventing host state`() {
        preferences.values["plugin_DB_old"] = "plain legacy value"
        preferences.values["plugin_LocalStorage"] = "{\"visits\":2}"
        val loaded = snapshot()
        assertEquals(JsonPrimitive("plain legacy value"), loaded.getValue("database").jsonObject["old"])
        assertEquals(JsonPrimitive("{\"visits\":2}"), loaded["localStorage"])
        assertFalse(loaded.containsKey("hostState"))
        storage.apply("plugin", """[{"type":"set","key":"key","value":"raw bytes"}]""")
        assertEquals(JsonPrimitive("raw bytes"), snapshot().getValue("database").jsonObject["key"])
        assertEquals(1, preferences.commits)
    }

    @Test
    fun `uncaptured web storage remains distinct from an empty capture and is per plugin`() {
        assertFalse(snapshot().containsKey("localStorage"))
        assertFalse(snapshot().containsKey("sessionStorage"))
        preferences.values["other_LocalStorage"] = """{"token":"other"}"""
        preferences.values["plugin_SessionStorage"] = "{}"
        assertFalse(snapshot().containsKey("localStorage"))
        assertEquals(JsonPrimitive("{}"), snapshot()["sessionStorage"])
        storage.apply("plugin", """[{"type":"webStorage","localStorage":"{}","sessionStorage":"{}"}]""")
        assertEquals(JsonPrimitive("{}"), snapshot()["localStorage"])
        assertEquals(JsonPrimitive("""{"token":"other"}"""), snapshot("other")["localStorage"])
    }

    @Test
    fun `hostState and ordinary values share exactly one editor commit`() {
        storage.apply(
            "plugin",
            """[
            {"type":"set","key":"key","value":"ordinary"},
            {"type":"hostState","value":{"schemaVersion":1,"until":false}},
            {"type":"webStorage","localStorage":"{}","sessionStorage":"{}"}
        ]""",
        )
        assertEquals(1, preferences.edits)
        assertEquals(1, preferences.commits)
        assertEquals(JsonPrimitive("ordinary"), snapshot().getValue("database").jsonObject["key"])
        assertEquals(Json.parseToJsonElement("""{"schemaVersion":1,"until":false}"""), snapshot()["hostState"])
        assertTrue(preferences.values.keys.any { it.startsWith("hostState:") })
    }

    @Test
    fun `absence is retained and JSON null false zero string array remain actual JSON`() {
        for (json in listOf("null", "false", "0", "\"\"", "[]", "{}")) {
            storage.apply("plugin", """[{"type":"hostState","value":$json}]""")
            assertTrue(snapshot().containsKey("hostState"))
            assertEquals(Json.parseToJsonElement(json), snapshot()["hostState"])
            storage.apply("plugin", """[{"type":"clear"}]""")
            assertEquals(Json.parseToJsonElement(json), snapshot()["hostState"])
        }
        storage.apply("plugin", """[{"type":"hostState","value":null}]""")
        assertEquals(JsonNull, snapshot()["hostState"])
    }

    @Test
    fun `ordinary clear delete and host-like user keys cannot modify protected state`() {
        storage.apply("plugin", """[{"type":"hostState","value":{"active":"A"}}]""")
        val before = snapshot()["hostState"]
        val backingKey = preferences.values.keys.single { it.startsWith("hostState:") }
        storage.apply(
            "plugin",
            """[
            {"type":"set","key":"$backingKey","value":"forged"},
            {"type":"delete","key":"$backingKey"},
            {"type":"set","key":"staged","value":"must clear"},
            {"type":"clear"}
        ]""",
        )
        assertTrue(snapshot().getValue("database").jsonObject.isEmpty())
        assertEquals(before, snapshot()["hostState"])
        assertFalse(backingKey.contains('_'))
    }

    @Test
    fun `host namespaces remain disjoint even when plugin IDs contain database separators`() {
        storage.apply("plugin_DB_child", """[{"type":"hostState","value":{"active":"child"}}]""")
        storage.apply("plugin", """[{"type":"hostState","value":{"active":"parent"}},{"type":"clear"}]""")
        assertEquals(Json.parseToJsonElement("""{"active":"child"}"""), snapshot("plugin_DB_child")["hostState"])
        assertEquals(Json.parseToJsonElement("""{"active":"parent"}"""), snapshot()["hostState"])
        assertTrue(snapshot().getValue("database").jsonObject.isEmpty())
    }

    @Test
    fun `invalid late mutation or missing state value never commits an earlier prefix`() {
        for (bad in listOf(
            """{"type":"hostState"}""",
            """{"type":"unknown"}""",
            """{"type":"hostState","value":NaN}""",
        )) {
            assertThrows(Exception::class.java) {
                storage.apply("plugin", """[{"type":"set","key":"x","value":"not committed"},$bad]""")
            }
        }
        assertEquals(0, preferences.edits)
        assertEquals(0, preferences.commits)
        assertTrue(preferences.values.isEmpty())
    }

    @Test
    fun `failed native commit has no success and the same batch can be retried`() {
        val batch = """[{"type":"set","key":"x","value":"one"},{"type":"hostState","value":{"active":"A"}}]"""
        preferences.acceptCommit = false
        assertThrows(IllegalStateException::class.java) { storage.apply("plugin", batch) }
        preferences.acceptCommit = true
        storage.apply("plugin", batch)
        assertEquals(3, preferences.commits) // Failed batch + protected recovery + explicit retry.
        assertEquals(JsonPrimitive("one"), snapshot().getValue("database").jsonObject["x"])
        assertEquals(Json.parseToJsonElement("""{"active":"A"}"""), snapshot()["hostState"])
    }

    @Test
    fun `corrupt protected bytes fail without being repaired into absence`() {
        storage.apply("plugin", """[{"type":"hostState","value":{}}]""")
        val key = preferences.values.keys.single()
        preferences.values[key] = "{"
        assertThrows(Exception::class.java) { storage.load("plugin") }
        assertEquals("{", preferences.values[key])
        assertEquals(1, preferences.commits)
    }

    @Test
    fun `failed activation state cannot survive into a later ordinary successful commit`() {
        storage.apply("plugin", """[{"type":"hostState","value":{"active":"A"}}]""")
        preferences.acceptCommit = false
        assertThrows(IllegalStateException::class.java) {
            storage.apply("plugin", """[{"type":"hostState","value":{"active":"B"}}]""")
        }
        // Even failed commits update the fake's memory, matching Android's relevant behavior.
        preferences.acceptCommit = true
        storage.apply("plugin", """[{"type":"set","key":"ordinary","value":"later"}]""")
        assertEquals(Json.parseToJsonElement("""{"active":"A"}"""), snapshot()["hostState"])
    }

    @Test
    fun `backing key encoding does not normalize Unicode or collapse malformed surrogate IDs`() {
        for ((id, state) in listOf("é" to 1, "e\u0301" to 2, "?" to 3, "\ud800" to 4)) {
            storage.apply(id, """[{"type":"hostState","value":$state}]""")
        }
        assertEquals(4, preferences.values.keys.count { it.startsWith("hostState:") })
    }

    /** Deterministic test double, not a production backend; real failed-commit memory effects vary. */
    private class MemoryPreferences : SharedPreferences {
        val values = linkedMapOf<String, Any?>()
        var edits = 0
        var commits = 0
        var acceptCommit = true
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun contains(key: String?) = values.containsKey(key)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = error("Unused")
        override fun getInt(key: String?, defValue: Int): Int = error("Unused")
        override fun getLong(key: String?, defValue: Long): Long = error("Unused")
        override fun getFloat(key: String?, defValue: Float): Float = error("Unused")
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = error("Unused")
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun edit(): SharedPreferences.Editor {
            edits++
            return object : SharedPreferences.Editor {
                private val staged = linkedMapOf<String, Any?>()
                override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                    staged[requireNotNull(key)] = value
                }
                override fun remove(
                    key: String?,
                ): SharedPreferences.Editor = apply { staged[requireNotNull(key)] = null }
                override fun clear(): SharedPreferences.Editor = error("Global native clear is forbidden")
                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ): SharedPreferences.Editor = error("Unused")
                override fun putInt(key: String?, value: Int): SharedPreferences.Editor = error("Unused")
                override fun putLong(key: String?, value: Long): SharedPreferences.Editor = error("Unused")
                override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = error("Unused")
                override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = error("Unused")
                override fun apply() {
                    error("Asynchronous apply cannot acknowledge persistence")
                }
                override fun commit(): Boolean {
                    commits++
                    staged.forEach { (key, value) ->
                        if (value == null) values.remove(key) else values[key] = value
                    }
                    return acceptCommit
                }
            }
        }
    }
}
