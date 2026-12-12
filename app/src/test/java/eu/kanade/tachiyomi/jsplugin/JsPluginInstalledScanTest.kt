package eu.kanade.tachiyomi.jsplugin

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPluginAssets
import eu.kanade.tachiyomi.jsplugin.model.JsPluginCatalogCache
import eu.kanade.tachiyomi.jsplugin.model.JsPluginCatalogLocations
import eu.kanade.tachiyomi.jsplugin.model.JsPluginHostFiles
import eu.kanade.tachiyomi.jsplugin.model.JsPluginMetadataCache
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeAssets
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeImageRequestInit
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeMetadata
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.browse.extension.toExtension
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.storage.service.StorageManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.File
import java.io.IOException

/** Real installed-directory scans and sidecar I/O; only Android URI conversion and Hermes are mocked. */
class JsPluginInstalledScanTest {
    @TempDir
    lateinit var root: File

    private lateinit var previousInjekt: InjektScope
    private lateinit var context: Context
    private lateinit var runtime: JsRuntime
    private lateinit var storage: StorageManager
    private lateinit var pluginsDirectory: File
    private val scopes = mutableListOf<CoroutineScope>()
    private val storageChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var runtimeAvailable = false
    private var normalizedCache = ""
    private var loadedMetadata = metadata()

    @BeforeEach
    fun setup() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        pluginsDirectory = File(root, "plugins").apply { mkdirs() }
        context = mockk {
            every { filesDir } returns File(root, "files").apply { mkdirs() }
            every { cacheDir } returns File(root, "cache").apply { mkdirs() }
        }
        mockkStatic(Uri::class)
        every { Uri.fromFile(any()) } answers {
            val file = firstArg<File>()
            mockk<Uri> {
                every { scheme } returns "file"
                every { path } returns file.absolutePath
                every { toString() } returns file.toURI().toASCIIString()
            }
        }
        runtime = mockk()
        coEvery { runtime.start() } answers {
            if (!runtimeAvailable) throw IOException("Hermes unavailable")
        }
        coEvery { runtime.call("plugin.load", any()) } answers { Json.encodeToString(loadedMetadata) }
        coEvery { runtime.call("pluginCatalog.normalizeMetadata", any()) } answers { normalizedCache }
        storage = mockk {
            every { getLNReaderPluginsDirectory() } answers { UniFile.fromFile(pluginsDirectory) }
            every { changes } returns storageChanges
        }
        val preferences = mockk<SourcePreferences> {
            every { jsRepositoriesBackup } returns mockk { every { get() } returns "" }
        }
        val network = mockk<NetworkHelper> {
            every { domainForwarding } returns mockk()
        }
        Injekt.addSingleton(runtime)
        Injekt.addSingleton(storage)
        Injekt.addSingleton(preferences)
        Injekt.addSingleton(network)
    }

    @AfterEach
    fun teardown() {
        scopes.forEach { it.cancel() }
        unmockkStatic(Uri::class)
        Injekt = previousInjekt
    }

    @Test
    fun `legacy cache survives runtime outage and refresh recovers canonical identity`() = runTest {
        val raw = """
            {"id":"scan.source","name":"Historical source","site":"old raw value",
              "lang":"‎العربية","version":"old label"}
        """.trimIndent()
        val sidecar = writePlugin(raw)
        val originalBytes = sidecar.readBytes()
        val unclaimedAsset = File(pluginsDirectory, JsPluginManager.customAssetFileName("js", "unresolved asset"))
            .apply { writeText("unresolved asset") }
        val manager = createManager()
        advanceUntilIdle()

        assertFalse(manager.isInitialized.value)
        assertTrue(manager.installedPlugins.value.isEmpty())
        assertTrue(manager.getSources().isEmpty())
        assertTrue(originalBytes.contentEquals(sidecar.readBytes()))
        assertTrue(unclaimedAsset.exists(), "Incomplete scans must not clean assets with unknown owners")
        coVerify(exactly = 0) { runtime.call(any(), any()) }

        normalizedCache = Json.encodeToString(cache(metadata(version = "old label")))
        loadedMetadata = metadata(version = "new label", baseUrl = "custom-protocol://host//")
        runtimeAvailable = true
        assertTrue(storageChanges.tryEmit(Unit))
        advanceUntilIdle()

        assertTrue(manager.isInitialized.value)
        val installed = manager.installedPlugins.value.single()
        assertEquals(loadedMetadata.toPlugin().sourceId(), installed.plugin.sourceId())
        assertEquals("new label", installed.installedVersion)
        assertEquals("custom-protocol://host//", installed.plugin.baseUrl)
        assertNotNull(manager.getSource(installed.plugin.sourceId()))
        assertEquals(loadedMetadata, JsPluginManager.decodeCanonicalMetadataCache(sidecar.readText()).metadata)
        coVerify(exactly = 1) {
            runtime.call(
                "pluginCatalog.normalizeMetadata",
                match {
                    Json.parseToJsonElement(it).jsonObject["metadata"] == Json.parseToJsonElement(raw)
                },
            )
        }
    }

    @Test
    fun `canonical cache registers offline with exact source identity assets and host files`() = runTest {
        val customJs = "window.exactSourceAsset = ' // bytes /# ';"
        val customFile = JsPluginManager.customAssetFileName("js", customJs)
        File(pluginsDirectory, customFile).writeText(customJs)
        val canonical = cache(metadata(baseUrl = "historical non HTTP URL")).copy(
            host = JsPluginHostFiles(customJSFile = customFile, repositoryUrl = REPOSITORY),
        )
        val sidecar = writePlugin(Json.encodeToString(canonical))
        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.isInitialized.value)
        val installed = manager.installedPlugins.value.single()
        assertEquals(canonical.metadata.toPlugin().sourceId(), installed.plugin.sourceId())
        assertEquals("app.tsundoku.jsplugin.scan.source", installed.plugin.pkgName())
        assertEquals("historical non HTTP URL", installed.plugin.baseUrl)
        assertEquals(REPOSITORY, installed.repositoryUrl)
        assertEquals(customJs, installed.customJS)
        assertEquals(customFile, installed.plugin.customJSFile)
        assertEquals(canonical, JsPluginManager.decodeCanonicalMetadataCache(sidecar.readText()))
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `fresh inspection replaces stale cache fields and the next offline scan sees those exact fields`() = runTest {
        val stale = metadata(version = "1.0", baseUrl = "https://old.invalid/")
        val sidecar = writePlugin(Json.encodeToString(cache(stale)))
        runtimeAvailable = true
        loadedMetadata = metadata(version = "2.0", baseUrl = "https://current.invalid///").copy(
            defaultContentType = "mixed",
            contentWarning = 3,
            imageRequestInit = JsRuntimeImageRequestInit("POST", mapOf("Referer" to " exact //#value "), "image=1"),
            assets = JsRuntimeAssets("new/icon.png", customCSS = "new/style.css"),
        )
        val online = createManager()
        advanceUntilIdle()

        val installed = online.installedPlugins.value.single()
        assertEquals("2.0", installed.installedVersion)
        assertEquals(stale.toPlugin().sourceId(), installed.plugin.sourceId())
        assertFalse(JsPluginManager.isNewerVersion("1.9", installed.installedVersion))
        assertTrue(JsPluginManager.isNewerVersion("2.1", installed.installedVersion))
        val persisted = JsPluginManager.decodeCanonicalMetadataCache(sidecar.readText())
        assertEquals(loadedMetadata, persisted.metadata)
        assertEquals("https://repo.invalid/plugin.js", persisted.catalog?.url)
        assertEquals("https://repo.invalid/icon.png", persisted.catalog?.assets?.iconUrl)

        runtimeAvailable = false
        val offline = createManager()
        advanceUntilIdle()
        assertTrue(offline.isInitialized.value)
        assertEquals(installed, offline.installedPlugins.value.single())
        assertEquals(persisted, JsPluginManager.decodeCanonicalMetadataCache(sidecar.readText()))
        coVerify(exactly = 1) { runtime.call("plugin.load", any()) }
        coVerify(exactly = 0) { runtime.call("pluginCatalog.normalizeMetadata", any()) }
    }

    @Test
    fun `unknown or malformed caches never fabricate filename based source identity while runtime is down`() = runTest {
        for (raw in listOf("{invalid", "{\"schemaVersion\":2}", "{}")) {
            val sidecar = writePlugin(raw)
            val manager = createManager()
            advanceUntilIdle()
            assertFalse(manager.isInitialized.value)
            assertTrue(manager.installedPlugins.value.isEmpty())
            assertTrue(manager.getSources().isEmpty())
            assertEquals(raw, sidecar.readText())
        }
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `invalid canonical caches retain original files and incomplete offline readiness`() = runTest {
        for (case in CanonicalCacheFixtures.cases.filterNot { it.valid }) {
            val sidecar = writePlugin(case.body)
            val original = sidecar.readBytes()
            val manager = createManager()
            advanceUntilIdle()
            assertFalse(manager.isInitialized.value, case.name)
            assertTrue(manager.installedPlugins.value.isEmpty(), case.name)
            assertTrue(manager.getSources().isEmpty(), case.name)
            assertTrue(original.contentEquals(sidecar.readBytes()), case.name)
            assertTrue(File(pluginsDirectory, "scan.source.js").exists(), case.name)
        }
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `failed directory enumeration cannot publish completed initialization`() = runTest {
        every { storage.getLNReaderPluginsDirectory() } returns mockk {
            every { listFiles() } throws IOException("Directory unavailable")
        }
        val manager = createManager()
        advanceUntilIdle()
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.getSources().isEmpty())
        coVerify(exactly = 0) { runtime.start() }
    }

    @Test
    fun `cold available cache keeps uninstalled repository through extension install guards`() = runTest {
        val listing = metadata(version = "1.2.3").toPlugin().copy(
            url = "https://independent-cdn.invalid/plugin.js",
            assets = JsPluginAssets(iconUrl = "https://independent-cdn.invalid/icon.png"),
            repositoryUrl = REPOSITORY,
        )
        val encoded = JsPluginManager.encodeAvailablePluginCache(listOf(listing))
        val file = writeAvailableCache(encoded)
        val first = createManager()
        advanceUntilIdle()
        assertEquals(listing, first.availablePlugins.value.single())

        // A second manager must restore from the file, not from the first manager's resident list.
        val reopened = createManager()
        advanceUntilIdle()
        val cached = reopened.availablePlugins.value.single()
        assertFalse(reopened.isInstalled(cached.id))
        val extension = cached.toExtension(installed = null, iconUrl = cached.assets.iconUrl)
        assertFalse(extension.isInstalled)
        assertEquals(REPOSITORY, extension.repoUrl)
        assertEquals(listing.sourceId(), extension.sources.single().id)
        // These are the production installJsPlugin guard's two inputs; neither is missing after cold load.
        val pluginId = extension.pkgName.removePrefix(JsPlugin.PKG_PREFIX)
        assertNotNull(reopened.availablePlugins.value.find { it.id == pluginId })
        assertTrue(extension.repoUrl.isNotBlank())
        reopened.refreshAvailablePlugins(forceRefresh = false)
        assertEquals(REPOSITORY, reopened.availablePlugins.value.single().repositoryUrl)
        assertEquals(encoded, file.readText())
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `bare canonical available catalog is reusable offline without inventing a repository association`() = runTest {
        val listing = metadata(version = "1.2.3").toPlugin().copy(
            url = "https://independent-cdn.invalid/plugin.js",
            assets = JsPluginAssets(iconUrl = "https://independent-cdn.invalid/icon.png"),
        )
        val body = Json.encodeToString(JsPluginCatalogCache(1, listOf(listing)))
        val file = writeAvailableCache(body)
        val manager = createManager()
        advanceUntilIdle()
        val cached = manager.availablePlugins.value.single()
        assertEquals(listing, cached)
        assertEquals("", cached.toExtension(installed = null, iconUrl = "").repoUrl)
        assertEquals(body, file.readText())
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `old available cache delegates opaque entries without fabricating host provenance`() = runTest {
        val raw = """[{"id":"scan.source","name":"Historical source","version":"1.2.3","lang":"‎العربية",
          "site":"https://source.invalid/","url":"https://independent-cdn.invalid/plugin.js",
          "iconUrl":"https://independent-cdn.invalid/icon.png","repositoryUrl":"$REPOSITORY"}]"""
        val normalized = metadata(version = "1.2.3").toPlugin().copy(
            url = "https://independent-cdn.invalid/plugin.js",
            assets = JsPluginAssets(iconUrl = "https://independent-cdn.invalid/icon.png"),
        )
        coEvery { runtime.call("pluginCatalog.normalize", any()) } answers {
            assertEquals(
                Json.parseToJsonElement(raw),
                Json.parseToJsonElement(secondArg<String>()).jsonObject["entries"],
            )
            Json.encodeToString(JsPluginCatalogCache(1, listOf(normalized)))
        }
        runtimeAvailable = true
        writeAvailableCache(raw)
        val manager = createManager()
        advanceUntilIdle()
        assertEquals(normalized, manager.availablePlugins.value.single())
        assertEquals("", manager.availablePlugins.value.single().toExtension(installed = null, iconUrl = "").repoUrl)
        coVerify(exactly = 1) { runtime.call("pluginCatalog.normalize", any()) }
    }

    @Test
    fun `invalid native available host data is retained and never forwarded to package normalization`() = runTest {
        val listing = metadata(version = "1.2.3").toPlugin().copy(
            url = "https://independent-cdn.invalid/plugin.js",
            assets = JsPluginAssets(iconUrl = "https://independent-cdn.invalid/icon.png"),
            repositoryUrl = REPOSITORY,
        )
        val encoded = Json.parseToJsonElement(JsPluginManager.encodeAvailablePluginCache(listOf(listing))).jsonObject
        for (url in listOf(
            "file:///private/catalog.json",
            "https://user:pass@repo.invalid/catalog.json",
            "catalog.json",
        )) {
            val body = JsonObject(
                encoded.toMutableMap().apply {
                    put("host", JsonObject(mapOf(listing.id to JsonPrimitive(url))))
                },
            ).toString()
            val file = writeAvailableCache(body)
            val manager = createManager()
            advanceUntilIdle()
            assertTrue(manager.availablePlugins.value.isEmpty())
            assertEquals(body, file.readText())
        }
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    private fun TestScope.createManager(): JsPluginManager {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).also(scopes::add)
        Injekt.addSingleton<CoroutineScope>(scope)
        return JsPluginManager(context, scope)
    }

    private fun writePlugin(sidecar: String): File {
        // No metadata can be derived from these bytes; the runtime transport owns inspection.
        File(pluginsDirectory, "scan.source.js").writeText("opaque installed source bytes")
        return File(pluginsDirectory, "scan.source.json").apply { writeText(sidecar) }
    }

    private fun writeAvailableCache(body: String): File =
        File(context.cacheDir, "lnreader_plugins_cache/plugin_list_cache.json").apply {
            parentFile.mkdirs()
            writeText(body)
        }

    private fun cache(metadata: JsRuntimeMetadata) = JsPluginMetadataCache(
        schemaVersion = 1,
        metadata = metadata,
        catalog = JsPluginCatalogLocations(
            url = "https://repo.invalid/plugin.js",
            assets = JsPluginAssets(iconUrl = "https://repo.invalid/icon.png"),
        ),
        host = JsPluginHostFiles(repositoryUrl = REPOSITORY),
    )

    private companion object {
        const val REPOSITORY = "https://repo.invalid/plugins.json"

        fun metadata(
            version: String = "historical label",
            baseUrl: String = "https://source.invalid/",
        ) = JsRuntimeMetadata(
            apiVersion = 3,
            id = "scan.source",
            name = "Historical source",
            version = version,
            lang = "‎العربية",
            baseUrl = baseUrl,
            defaultContentType = "novel",
            contentWarning = 0,
            imageRequestInit = JsRuntimeImageRequestInit(),
            assets = JsRuntimeAssets("dist/icon.png", customJS = "dist/script.js"),
        )
    }
}
