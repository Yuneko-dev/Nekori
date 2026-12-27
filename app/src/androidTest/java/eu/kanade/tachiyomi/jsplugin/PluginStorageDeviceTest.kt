package eu.kanade.tachiyomi.jsplugin

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Real manager/Hermes regression. Run only in a fresh upstreamQa installation with no external
 * default storage directory. Fixtures deliberately remain for inspection; this test deletes nothing.
 * The launch environment must satisfy these guards before starting the application, whose startup
 * scan precedes instrumentation. Reruns may retain fixtures created by this class only.
 */
@RunWith(AndroidJUnit4::class)
class PluginStorageDeviceTest {
    @Test
    fun backupInstallAndOverlappingUpdatesPreserveTargetIdentityAndSettings() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yuneko.nekori.dev.upstreamqa") {
            "Requires isolated upstreamQa package; never run against a user installation"
        }
        val graph = context.appGraph
        val storage = graph.storagePreferences.baseStorageDirectory
        check(!storage.isSet()) { "Storage must remain unconfigured" }
        val base = Uri.parse(storage.get())
        check(base.scheme == "file" && base.path != null && !File(base.path!!).exists()) {
            "Default external storage must be absent; refusing access to user storage"
        }
        val root = File(context.filesDir, "plugins")
        val manager = graph.jsPluginManager
        withTimeout(60_000) { manager.isInitialized.first { it } }
        check(manager.installedPlugins.value.all { it.plugin.id.startsWith(FIXTURE_PREFIX) }) {
            "Requires a clean QA installation or fixtures from this class only"
        }
        val runtime = graph.jsRuntime
        val run = UUID.randomUUID().toString().replace("-", "")
        val ids = listOf("${FIXTURE_PREFIX}$run.a", "${FIXTURE_PREFIX}$run.b")
        ids.forEach { check(!File(root, folderName(it)).exists()) { "Fixture path already occupied" } }

        suspend fun install(id: String, version: Int) {
            val result = manager.installPluginFromBackup(
                plugin = plugin(id, version),
                code = code(id, version),
                customJs = customJs(version),
                customCss = customCss(version),
                repositoryUrl = null,
            )
            assertTrue(result.installed)
        }
        suspend fun setting(id: String, key: String, value: Boolean) {
            runtime.call(
                "plugin.settingSet",
                buildJsonObject {
                    put("id", id)
                    put("storageKey", key)
                    put("value", value)
                }.toString(),
            )
        }
        suspend fun values(id: String) = Json.parseToJsonElement(
            runtime.call("plugin.settings", buildJsonObject { put("id", id) }.toString()),
        ).jsonObject.getValue("values").jsonObject

        ids.map { id -> async { install(id, 1) } }.awaitAll()
        val originals = ids.associateWith { checkNotNull(manager.getInstalledPlugin(it)) }
        ids.forEachIndexed { index, id ->
            assertFiles(root, id, 1)
            setting(id, "saved", index == 0)
            setting(id, "temporary", true)
        }
        // Identical-byte backup reimport must not consume until-update settings.
        install(ids.first(), 1)
        assertEquals("true", values(ids.first()).getValue("temporary").jsonPrimitive.content)

        ids.map { id -> async { install(id, 2) } }.awaitAll()
        ids.forEachIndexed { index, id ->
            assertFiles(root, id, 2)
            val installed = checkNotNull(manager.getInstalledPlugin(id))
            assertEquals(id, installed.plugin.id)
            assertEquals(originals.getValue(id).plugin.sourceId(), installed.plugin.sourceId())
            assertNotEquals(originals.getValue(id).artifactId, installed.artifactId)
            assertEquals((index == 0).toString(), values(id).getValue("saved").jsonPrimitive.content)
            assertEquals("false", values(id).getValue("temporary").jsonPrimitive.content)
        }
        assertFalse(storage.isSet())
        assertEquals(base.toString(), storage.get())
        assertFalse(File(base.path!!).exists())
    }

    private fun assertFiles(root: File, id: String, version: Int) {
        val directory = File(root, folderName(id))
        assertEquals(
            setOf("plugin.js", "metadata.json", "custom.js", "custom.css"),
            directory.listFiles()?.map { it.name }?.toSet(),
        )
        assertEquals(code(id, version), File(directory, "plugin.js").readText())
        assertEquals(customJs(version), File(directory, "custom.js").readText())
        assertEquals(customCss(version), File(directory, "custom.css").readText())
        val metadata = Json.parseToJsonElement(File(directory, "metadata.json").readText()).jsonObject
        assertEquals(id, metadata.getValue("metadata").jsonObject.getValue("id").jsonPrimitive.content)
        val host = metadata.getValue("host").jsonObject
        assertEquals("custom.js", host.getValue("customJSFile").jsonPrimitive.content)
        assertEquals("custom.css", host.getValue("customCSSFile").jsonPrimitive.content)
    }

    private fun plugin(id: String, version: Int) = JsPlugin(
        id = id,
        name = "Storage QA $id",
        baseUrl = "https://example.invalid",
        lang = "English",
        version = version.toString(),
    )

    private fun code(id: String, version: Int) = """
        const { definePlugin, NekoriEvents } = require('@nekori/api/plugin');
        exports.default = definePlugin({
          apiVersion: 3, id: '$id', name: 'Storage QA $id', version: '$version',
          lang: 'English', baseUrl: 'https://example.invalid',
          assets: { customJS: 'custom.js', customCSS: 'custom.css' },
          renderHomepage: async () => [{type:'popular'}],
          getSettings: async () => [
            {type:'switch', key:'saved', label:'Saved', defaultValue:false, persistence:'persistent'},
            {type:'switch', key:'temporary', label:'Temporary', defaultValue:false, persistence:'until-update'}
          ],
          details: async ({path}) => ({path, title:'Fixture', chapters:[], layout:'flat'}),
          chapter: async () => ({state:'ready', type:'novel', html:'<p>Fixture</p>'})
        }, events => {
          events.handle(NekoriEvents.HomepageAction, async () => ({items:[], hasNextPage:false}));
        });
    """.trimIndent()

    private fun customJs(version: Int) = "/* storage QA version $version */"
    private fun customCss(version: Int) = "/* storage QA version $version */ body { color: inherit; }"

    // Independent FNV-1a64 UTF-8 vector: verify the actual directory rather than the production helper.
    private fun folderName(id: String): String {
        var hash = -3750763034362895579L
        id.toByteArray(Charsets.UTF_8).forEach { hash = (hash xor (it.toLong() and 255)) * 1099511628211L }
        return java.lang.Long.toUnsignedString(hash, 36)
    }

    private companion object {
        const val FIXTURE_PREFIX = "nekori.storage.deviceqa."
    }
}
