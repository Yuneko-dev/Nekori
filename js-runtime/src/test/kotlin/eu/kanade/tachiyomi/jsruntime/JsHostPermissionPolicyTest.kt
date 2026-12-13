package eu.kanade.tachiyomi.jsruntime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JsHostPermissionPolicyTest {
    @Test
    fun `consumes exact shared compiled rule and target vectors without a declaration parser`() {
        val json = requireNotNull(javaClass.getResourceAsStream("/host-permissions.json"))
            .bufferedReader().use { it.readText() }
        val fixtures = Json.parseToJsonElement(json).jsonObject
        for (group in listOf("valid", "fallback")) {
            for (item in fixtures.getValue(group).jsonArray) {
                val record = item.jsonObject
                val rules = record["rules"] ?: JsonArray(listOf(record.getValue("rule")))
                val policy = JsHostPermissionPolicy.decode(
                    buildJsonObject {
                        put("version", 1)
                        put("rules", rules)
                    },
                )
                for (url in record.getValue("allow").jsonArray) {
                    assertTrue(policy.allows(url.jsonPrimitive.content), "${record["id"]}: $url")
                    policy.requireAllowed(url.jsonPrimitive.content)
                }
                for (url in record.getValue("deny").jsonArray) {
                    assertFalse(policy.allows(url.jsonPrimitive.content), "${record["id"]}: $url")
                    assertThrows(IllegalArgumentException::class.java) {
                        policy.requireAllowed(url.jsonPrimitive.content)
                    }
                }
            }
        }
    }

    @Test
    fun `rejects malformed wrappers rules and noncanonical compiled fields`() {
        val rule = """{"scheme":"https","host":"example.org","subdomains":false,"port":null}"""
        val bad = listOf(
            "{}", "[]", "null", """{"version":2,"rules":[]}""", """{"version":"1","rules":[]}""",
            """{"version":1,"rules":null}""", """{"version":1,"rules":[],"extra":true}""",
            """{"version":1,"rules":[null]}""",
            """{"version":1,"rules":[${rule.replace("\"https\"", "\"file\"")}]}""",
            """{"version":1,"rules":[${rule.replace("example.org", "Example.org")}]}""",
            """{"version":1,"rules":[${rule.replace("example.org", "example.org.")}]}""",
            """{"version":1,"rules":[${rule.replace("example.org", "*.example.org")}]}""",
            """{"version":1,"rules":[${rule.replace("null", "443")}]}""",
            """{"version":1,"rules":[${rule.replace("null", "\"65536\"")}]}""",
            """{"version":1,"rules":[${rule.replace("\"https\"", "\"*\"").replace("null", "\"443\"")}]}""",
            """{"version":1,"rules":[${rule.replace("example.org", "127.0.0.1").replace("false", "true")}]}""",
            """{"version":1,"rules":[${rule.dropLast(1)},"path":"/*"}]}""",
        )
        bad.forEach { json ->
            assertThrows(IllegalArgumentException::class.java) { JsHostPermissionPolicy.decode(json) }
        }
    }

    @Test
    fun `denies unsafe URLs without secrets in rejection text`() {
        val policy = JsHostPermissionPolicy.decode(
            """{"version":1,"rules":[{"scheme":"*","host":"*","subdomains":false,"port":null}]}""",
        )
        for (url in listOf(
            "https://user:secret@example.org/", "https://@example.org/", " https://example.org/",
            "https://example.org\n", "https://example.org\\evil", "https:///example.org", "file:///secret",
            "https://.../", "https://sub..example.org../", "https://127.0.0.1../", "https://[::1]../",
        )) {
            assertFalse(policy.allows(url), url)
            val error = assertThrows(IllegalArgumentException::class.java) { policy.requireAllowed(url) }
            assertFalse(error.message.orEmpty().contains("secret"))
        }
    }

    @Test
    fun `decode detaches input and an explicit empty list never grants fallback`() {
        val rules = mutableListOf<kotlinx.serialization.json.JsonElement>()
        val raw = JsonObject(mapOf("version" to JsonPrimitive(1), "rules" to JsonArray(rules)))
        val policy = JsHostPermissionPolicy.decode(raw)
        rules.add(Json.parseToJsonElement("""{"scheme":"*","host":"*","subdomains":false,"port":null}"""))
        assertFalse(policy.allows("https://example.org/"))
    }
}
