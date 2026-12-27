package eu.kanade.tachiyomi.jsplugin

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Real Hermes and filesystem migration in a fresh, retained QA-only subdirectory. */
@RunWith(AndroidJUnit4::class)
class PluginMigrationDeviceTest {
    @Test
    fun onlyActivatedPluginsArePublishedAndOriginalErrorsAreReported() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "app.yuneko.nekori.dev.upstreamqa")
        val graph = app.appGraph
        val storage = graph.storagePreferences.baseStorageDirectory
        check(!storage.isSet())
        val base = Uri.parse(storage.get())
        check(base.scheme == "file" && base.path != null && !File(base.path!!).exists())
        withTimeout(60_000) { graph.jsPluginManager.isInitialized.first { it } }
        check(graph.jsPluginManager.installedPlugins.value.all { it.plugin.id.startsWith(PREFIX) })

        val run = UUID.randomUUID().toString().replace("-", "")
        val files = File(app.filesDir, "migration-$run").apply { check(mkdir()) }
        val cache = File(app.cacheDir, "migration-$run").apply { check(mkdir()) }
        val context = object : ContextWrapper(app) {
            override fun getFilesDir() = files
            override fun getCacheDir() = cache
            override fun getExternalCacheDir() = cache
        }
        val good = "$PREFIX$run.good"
        val rejected = "$PREFIX$run.rejected"
        val broken = "$PREFIX$run.broken"
        val acceptedCode = code(rejected)
        val accepted = PluginArtifactIdentity.calculate(
            acceptedCode,
            listOf("icon", "customJS", "customCSS").map { PluginArtifactIdentity.Asset(it, null, null) },
        )
        graph.jsRuntime.call(
            "host.activationCommit",
            buildJsonObject {
                put("id", rejected)
                put("key", rejected)
                put("code", acceptedCode)
                put("artifactId", accepted)
                put("expectedArtifactId", JsonNull)
                put("transitionId", UUID.randomUUID().toString())
            }.toString(),
        )
        val receipts = app.getSharedPreferences("js_plugin_activation_receipts", Context.MODE_PRIVATE)
        check(receipts.edit().putString(rejected, accepted).commit())
        val originals = mapOf(
            "$good.js" to code(good),
            "$rejected.js" to "$acceptedCode\n// Copied bundle differs from the accepted artifact.",
            "$broken.js" to "throw new Error('Device QA constructor failed');",
            "repositories.json" to "obsolete fixture bookkeeping",
        )
        val legacy = File(files, "lnreader_plugins").apply { check(mkdir()) }
        originals.forEach { (name, value) -> File(legacy, name).writeText(value) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val manager = JsPluginManager(
                context = context,
                networkHelper = graph.networkHelper,
                sourcePreferences = graph.sourcePreferences,
                storageManager = graph.storageManager,
                storagePreferences = graph.storagePreferences,
                hermesRuntime = graph.jsRuntime,
                appScope = scope,
                scope = scope,
            )
            withTimeout(60_000) { manager.registration.first { it != null } }
            withTimeout(60_000) { manager.migrationState.first { it == JsPluginManager.MigrationState.Idle } }
            val installed = manager.installedPlugins.value.single()
            assertEquals(good, installed.plugin.id)
            assertTrue(installed.executionVerified)
            assertEquals(code(good), File(files, "plugins/${pluginFolderName(good)}/plugin.js").readText())
            for (id in listOf(rejected, broken)) {
                assertFalse(File(files, "plugins/${pluginFolderName(id)}").exists())
            }
            assertFalse(legacy.exists())
            originals.forEach { (name, value) ->
                assertEquals(value, File(files, "old.lnreader_plugins/$name").readText())
            }
            val report = File(cache, "nekori_plugin_update_errors.txt")
            withTimeout(10_000) {
                while (!report.exists() || !report.readText().let {
                        it.contains("Device QA constructor failed") &&
                            it.contains("Artifact does not match accepted settings state")
                    }
                ) {
                    kotlinx.coroutines.delay(20)
                }
            }
            assertTrue(report.readText().contains(rejected))
            assertTrue(report.readText().contains("Artifact does not match accepted settings state"))
            assertEquals(accepted, receipts.getString(rejected, null))
        } finally {
            scope.cancel()
        }
    }

    private fun code(id: String) = """
        const { definePlugin, NekoriEvents } = require('@nekori/api/plugin');
        exports.default = definePlugin({
          apiVersion: 3, id: '$id', name: 'Migration QA', version: '1',
          lang: 'English', baseUrl: 'https://example.invalid',
          renderHomepage: async () => [],
          details: async ({path}) => ({path, title:'Fixture', chapters:[], layout:'flat'}),
          chapter: async () => ({state:'ready', type:'novel', html:'<p>Fixture</p>'})
        }, events => {
          events.handle(NekoriEvents.HomepageAction, async () => ({items:[], hasNextPage:false}));
        });
    """.trimIndent()

    private companion object {
        const val PREFIX = "nekori.storage.deviceqa."
    }
}
