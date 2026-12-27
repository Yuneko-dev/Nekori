package eu.kanade.tachiyomi.jsplugin

import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPluginAssets
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JsPluginManagerTest {

    @Test
    fun `plugin folder is unsigned FNV-1a64 base36 of the exact UTF8 identity`() {
        assertEquals("214ng2xt5fmco", pluginFolderName("foobar"))
        assertEquals("387lm71sy64fv", pluginFolderName("Việt.本"))
        assertEquals("21jo0yqlfwylj", pluginFolderName("Nekori"))
        assertEquals("133feg7wr9lc7", pluginFolderName("nekori"))
        assertNotEquals(pluginFolderName("é"), pluginFolderName("e\u0301"))
    }

    /**
     * The repository listing and the installed code disagreeing is the case this exists for: the
     * listing said v2 while the file on disk is still the v1 that runs. Believing the listing is
     * what made an update look applied when it was not.
     */
    @Test
    fun `loaded code decides what a plugin is, its listing decides where it came from`() {
        val listing = JsPlugin(
            id = "acme",
            name = "Acme Listing Name",
            baseUrl = "https://listing.example",
            lang = "English",
            version = "2.0.0",
            url = "https://repo.example/acme.js",
            assets = JsPluginAssets(iconUrl = "https://repo.example/acme.png"),
            customJSFile = "abc.custom.js",
            repositoryUrl = "https://repo.example",
        )
        val loaded = JsPlugin(
            id = "acme",
            name = "Acme",
            baseUrl = "https://acme.example",
            version = "1.0.0",
        )

        val merged = JsPluginManager.mergePluginMetadata(engine = loaded, stored = listing)

        assertEquals("1.0.0", merged.version)
        assertEquals("Acme", merged.name)
        assertEquals("English", merged.lang)
        assertEquals("https://acme.example", merged.baseUrl)
        // Not the code's to declare, so the listing keeps these.
        assertEquals("https://repo.example/acme.js", merged.url)
        assertEquals("https://repo.example/acme.png", merged.assets.iconUrl)
        assertEquals("abc.custom.js", merged.customJSFile)
        assertEquals("https://repo.example", merged.repositoryUrl)
        // A plugin with no listing at all is still fully described by its code.
        assertEquals(loaded, JsPluginManager.mergePluginMetadata(engine = loaded, stored = null))
    }

    @Test
    fun `canonical asset references retain their content checksums and legacy spelling`() {
        val first = JsPluginManager.customAssetFileName("js", "document.body.dataset.plugin = 'one'")
        val same = JsPluginManager.customAssetFileName("js", "document.body.dataset.plugin = 'one'")
        val changed = JsPluginManager.customAssetFileName("js", "document.body.dataset.plugin = 'two'")
        val css = JsPluginManager.customAssetFileName("css", "document.body.dataset.plugin = 'one'")

        assertEquals(first, same)
        assertNotEquals(first, changed)
        assertNotEquals(first, css)
        assertTrue(first.endsWith(".custom.js"))
        assertTrue(JsPluginManager.isCustomAssetFileName(first))
        assertTrue(
            JsPluginManager.isCustomAssetFileName(
                first.replace(".custom.js", ".custom-js"),
            ),
        )
        assertTrue(JsPluginManager.isSafePluginId("testplugin"))
        assertFalse(JsPluginManager.isSafePluginId("../testplugin"))
    }

    @Test
    fun `repository duplicates keep the newest numeric version`() {
        val plugins = listOf(
            JsPlugin(id = "acme", name = "Acme", baseUrl = "", version = "1.10"),
            JsPlugin(id = "other", name = "Other", baseUrl = "", version = "1.0"),
            JsPlugin(id = "acme", name = "Acme", baseUrl = "", version = "2.9"),
        )

        val deduplicated = JsPluginManager.deduplicatePlugins(plugins)

        assertEquals(2, deduplicated.size)
        assertEquals("2.9", deduplicated.single { it.id == "acme" }.version)
    }

    @Test
    fun `plugin updates require a newer numeric version`() {
        assertTrue(JsPluginManager.isNewerVersion("1.10.0", "1.9.9"))
        assertTrue(JsPluginManager.isNewerVersion("2.0.0-beta", "1.9.9"))
        assertFalse(JsPluginManager.isNewerVersion("1.9.9", "1.10.0"))
        assertFalse(JsPluginManager.isNewerVersion("1.0.0-beta", "1.0.0"))
        assertTrue(JsPluginManager.isNewerVersion("1.0.1", "1"))
        assertFalse(JsPluginManager.isNewerVersion("1.0.0", "1"))
        assertFalse(JsPluginManager.isNewerVersion("1.non-numeric", "1.0"))
        assertFalse(JsPluginManager.isNewerVersion("1.2147483648", "1.0"))
    }

    @Test
    fun `repository URL validation accepts HTTP(S) and rejects unsupported schemes`() {
        assertEquals(
            "https://example.com/plugins.json",
            JsPluginManager.validateRepositoryUrl(" https://example.com/plugins.json/ "),
        )
        assertEquals(
            "http://10.0.2.2/plugins.min.json",
            JsPluginManager.validateRepositoryUrl("http://10.0.2.2/plugins.min.json"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            JsPluginManager.validateRepositoryUrl("example.com/plugins.json")
        }
        assertThrows(IllegalArgumentException::class.java) {
            JsPluginManager.validateRepositoryUrl("ftp://example.com/plugins.json")
        }
        assertThrows(IllegalArgumentException::class.java) {
            JsPluginManager.validateRepositoryUrl("https://user:pass@example.com/plugins.json")
        }
    }

    @Test
    fun `canonical catalog wire retains exact identity and nested download URLs`() {
        val plugin = JsPluginManager.decodeCanonicalCatalog(CATALOG).single()
        assertEquals("https://source.example/", plugin.baseUrl)
        val unresolved = JsPluginManager.decodeCanonicalCatalog(CATALOG.replace("https://source.example/", "")).single()
        assertEquals("", unresolved.baseUrl)
        val cached = JsPluginManager.encodeAvailablePluginCache(listOf(unresolved))
        assertEquals(unresolved, JsPluginManager.decodeAvailablePluginCache(cached).single())
        assertEquals("mixed", plugin.defaultContentType)
        assertEquals("https://repo.example/icon.png", plugin.assets.iconUrl)
        assertEquals("https://repo.example/player.js", plugin.assets.customJSUrl)
        assertEquals("‎العربية", plugin.lang)
        assertEquals(plugin.copy(url = "https://other.example/plugin.js").sourceId(), plugin.sourceId())
        assertEquals("app.tsundoku.jsplugin.v3.source", plugin.pkgName())
        listOf(
            CATALOG.replace("https://source.example/", "domain"),
            CATALOG.replace("https://repo.example/icon.png", ""),
            CATALOG.replace("https://repo.example/player.js", "player.js"),
            CATALOG.replace("v3.source", "../source"),
            CATALOG.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { JsPluginManager.decodeCanonicalCatalog(invalid) }
        }
    }

    @Test
    fun `catalog optional icons survive available cache and invalid explicit icons fail`() {
        listOf(
            CATALOG.replace("\"iconUrl\":\"https://repo.example/icon.png\",", ""),
            CATALOG.replace(
                "\"assets\":{\"iconUrl\":\"https://repo.example/icon.png\",\"customJSUrl\":\"https://repo.example/player.js\"}",
                "\"assets\":{}",
            ),
        ).forEach { catalog ->
            val plugin = JsPluginManager.decodeCanonicalCatalog(catalog).single()
            assertEquals("", plugin.assets.iconUrl)
            assertEquals(
                plugin,
                JsPluginManager.decodeAvailablePluginCache(
                    JsPluginManager.encodeAvailablePluginCache(listOf(plugin)),
                ).single(),
            )
        }
        listOf("\"\"", "null", "42", "{}", "\"file:///icon.png\"").forEach { value ->
            val catalog = CATALOG.replace("\"https://repo.example/icon.png\"", value)
            assertThrows(IllegalArgumentException::class.java) { JsPluginManager.decodeCanonicalCatalog(catalog) }
            val available = """{"catalog":$catalog,"host":{}}"""
            assertThrows(IllegalArgumentException::class.java) { JsPluginManager.decodeAvailablePluginCache(available) }
        }
    }

    @Test
    fun `untrusted catalog is passed unchanged to portable normalizer`() = runBlocking {
        val runtime = mockk<JsRuntime>()
        val raw = Json.parseToJsonElement("""[{"site":"legacy","minApiVersion":2,"unknown":{"nested":true}}]""")
        coEvery { runtime.call("pluginCatalog.normalize", any()) } answers {
            val payload = Json.parseToJsonElement(secondArg<String>()).jsonObject
            assertEquals(raw, payload["entries"])
            assertEquals(JsonPrimitive(false), payload["allowEmpty"])
            CATALOG
        }
        assertEquals("v3.source", JsPluginManager.normalizeCatalog(runtime, raw, allowEmpty = false).single().id)
        coVerify(exactly = 1) { runtime.call("pluginCatalog.normalize", any()) }
    }

    @Test
    fun `old installed cache routes opaque metadata into API before native decoding`() = runBlocking {
        val runtime = mockk<JsRuntime>()
        val raw = Json.parseToJsonElement(
            """{"id":"historical","site":"raw","contentType":"image","isNekoriPlugin":true}""",
        )
        coEvery { runtime.call("pluginCatalog.normalizeMetadata", any()) } answers {
            assertEquals(raw, Json.parseToJsonElement(secondArg<String>()).jsonObject["metadata"])
            CACHE
        }
        val normalized = JsPluginManager.normalizeMetadataCache(runtime, raw)
        assertEquals("Source", normalized.metadata.name)
        assertEquals("https://repo.example/plugin.js", normalized.catalog?.url)
        assertEquals("raw-host-reference", normalized.host.customJSFile)
        assertThrows(IllegalArgumentException::class.java) {
            JsPluginManager.decodeCanonicalMetadataCache(raw.toString())
        }
    }

    @Test
    fun `canonical cache requires versioned V3 metadata and keeps download URLs separate`() {
        val cache = JsPluginManager.decodeCanonicalMetadataCache(CACHE)
        assertEquals(3, cache.metadata.apiVersion)
        assertEquals("https://source.example/", cache.metadata.baseUrl)
        assertEquals("https://repo.example/plugin.js", cache.catalog?.url)
        assertEquals("dist/icon.png", cache.metadata.assets?.icon)
        assertEquals(
            "historical site",
            JsPluginManager.decodeCanonicalMetadataCache(
                CACHE.replace("https://source.example/", "historical site"),
            ).metadata.baseUrl,
        )
        assertThrows(IllegalArgumentException::class.java) {
            JsPluginManager.decodeCanonicalMetadataCache(CACHE.replace("\"schemaVersion\":1", "\"schemaVersion\":2"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            JsPluginManager.decodeCanonicalMetadataCache(CACHE.replace("\"apiVersion\":3", "\"apiVersion\":2"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            JsPluginManager.decodeCanonicalMetadataCache(
                CACHE.replace("\"baseUrl\":", "\"site\":\"legacy\",\"baseUrl\":"),
            )
        }
        listOf(
            CACHE.replace("https://repo.example/plugin.js", "javascript:alert(1)"),
            CACHE.replace("https://repo.example/icon.png", "file:///private/icon.png"),
            CACHE.replace("raw-host-reference", "../foreign.js"),
            CACHE.replace("\"imageRequestInit\":{}", "\"imageRequestInit\":{\"unknown\":true}"),
            CACHE.replace("\"imageRequestInit\":{}", "\"imageRequestInit\":{\"headers\":{\"x\":{\"raw\":true}}}"),
            CACHE.replace("\"icon\":\"dist/icon.png\"", "\"icon\":\"dist/icon.png\",\"iconUrl\":\"legacy\""),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                JsPluginManager.decodeCanonicalMetadataCache(invalid)
            }
        }
    }

    private companion object {
        const val CATALOG = """{"schemaVersion":1,"items":[{
          "apiVersion":3,"id":"v3.source","name":"Source","version":"historical label",
          "baseUrl":"https://source.example/","lang":"‎العربية","defaultContentType":"mixed","contentWarning":1,
          "url":"https://repo.example/plugin.js","assets":{"iconUrl":"https://repo.example/icon.png","customJSUrl":"https://repo.example/player.js"}
        }]}"""
        const val CACHE = """{"schemaVersion":1,"metadata":{
          "apiVersion":3,"id":"v3.source","name":"Source","version":"historical label","lang":"English",
          "baseUrl":"https://source.example/","defaultContentType":"novel","contentWarning":0,
          "imageRequestInit":{},"assets":{"icon":"dist/icon.png"}
        },"catalog":{"url":"https://repo.example/plugin.js","assets":{"iconUrl":"https://repo.example/icon.png"}},
          "host":{"customJSFile":"raw-host-reference"}}"""
    }
}
