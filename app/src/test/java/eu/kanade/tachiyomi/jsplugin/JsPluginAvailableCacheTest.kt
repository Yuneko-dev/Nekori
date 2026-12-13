package eu.kanade.tachiyomi.jsplugin

import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPluginAssets
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionUiModel
import eu.kanade.tachiyomi.ui.browse.extension.toExtension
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

class JsPluginAvailableCacheTest {
    @Test
    fun extensionRowKeyFollowsPluginAndRepositoryNotInstallProgress() {
        val extension = plugin("source.id", "https://repo.invalid/One/catalog.json").toExtension(null, "")
        val item = ExtensionUiModel.Item(extension, InstallStep.Idle, "1.2.3")
        assertEquals(item.key, item.copy(installStep = InstallStep.Downloading).key)
        val other = extension.copy(repoUrl = "https://repo.invalid/Two/catalog.json")
        assertFalse(item.key == item.copy(extension = other).key)
    }

    @Test
    fun `available cache keeps exact host associations outside the canonical catalog`() {
        val upper = plugin("Source.Mixed-Case_01", "https://repo.invalid/One/catalog.json")
        val lower = plugin("source.mixed-case_01", "https://repo.invalid/Two/catalog.json")
        val unknown = plugin("unassociated", null)
        val encoded = JsPluginManager.encodeAvailablePluginCache(listOf(upper, lower, unknown))
        val envelope = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(setOf("catalog", "host"), envelope.keys)
        assertEquals(setOf(upper.id, lower.id), envelope.getValue("host").jsonObject.keys)
        envelope.getValue("catalog").jsonObject.getValue("items").jsonArray.forEach { item ->
            assertFalse("repositoryUrl" in item.jsonObject)
            assertFalse("customJSFile" in item.jsonObject)
            assertFalse("customCSSFile" in item.jsonObject)
        }

        val restored = JsPluginManager.decodeAvailablePluginCache(encoded)
        assertEquals(listOf(upper, lower, unknown), restored)
        assertEquals(upper.sourceId(), restored.first().sourceId())
        assertEquals("https://repo.invalid/One/catalog.json", restored[0].repositoryUrl)
        assertEquals("https://repo.invalid/Two/catalog.json", restored[1].repositoryUrl)
        assertNull(restored[2].repositoryUrl)
        assertTrue(restored[0].toExtension(installed = null, iconUrl = "").repoUrl.isNotBlank())
        assertEquals("", restored[2].toExtension(installed = null, iconUrl = "").repoUrl)

        // A bare canonical catalog has no host provenance; never infer it from the code URL.
        val bare = JsPluginManager.decodeCanonicalCatalog(envelope.getValue("catalog").toString())
        assertTrue(bare.all { it.repositoryUrl == null })
    }

    @Test
    fun `available cache rejects unsafe known repository URLs and unrelated host ids`() {
        val entry = plugin("exact.id", "https://repo.invalid/catalog.json")
        val original = Json.parseToJsonElement(JsPluginManager.encodeAvailablePluginCache(listOf(entry))).jsonObject
        for (url in listOf(
            "file:///private/catalog.json",
            "https://user:pass@repo.invalid/catalog.json",
            "catalog.json",
        )) {
            assertThrows<IllegalArgumentException> {
                JsPluginManager.encodeAvailablePluginCache(listOf(entry.copy(repositoryUrl = url)))
            }
            val invalid = JsonObject(
                original.toMutableMap().apply {
                    put("host", JsonObject(mapOf(entry.id to JsonPrimitive(url))))
                },
            )
            assertThrows<IllegalArgumentException> { JsPluginManager.decodeAvailablePluginCache(invalid.toString()) }
        }
        val unrelated = JsonObject(
            original.toMutableMap().apply {
                put("host", JsonObject(mapOf("Exact.Id" to JsonPrimitive("https://repo.invalid/catalog.json"))))
            },
        )
        assertThrows<IllegalArgumentException> { JsPluginManager.decodeAvailablePluginCache(unrelated.toString()) }
    }

    private fun plugin(id: String, repository: String?) = JsPlugin(
        id = id,
        name = "Available $id",
        baseUrl = "https://source.invalid//",
        lang = "English",
        version = "1.2.3",
        url = "https://independent-cdn.invalid/plugins/$id.js",
        assets = JsPluginAssets(iconUrl = "https://independent-cdn.invalid/icons/$id.png"),
        repositoryUrl = repository,
    )
}
