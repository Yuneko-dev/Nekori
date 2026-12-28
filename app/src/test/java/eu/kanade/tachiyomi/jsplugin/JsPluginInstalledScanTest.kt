package eu.kanade.tachiyomi.jsplugin

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.text.TextUtils
import com.hippo.unifile.UniFile
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.JsPluginManager.MigrationState
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPluginAssets
import eu.kanade.tachiyomi.jsplugin.model.JsPluginCatalogCache
import eu.kanade.tachiyomi.jsplugin.model.JsPluginCatalogLocations
import eu.kanade.tachiyomi.jsplugin.model.JsPluginHostFiles
import eu.kanade.tachiyomi.jsplugin.model.JsPluginMetadataCache
import eu.kanade.tachiyomi.jsplugin.model.JsPluginRepository
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeAssets
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeImageRequestInit
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeMetadata
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.browse.extension.prepareJsPluginInstall
import eu.kanade.tachiyomi.ui.browse.extension.toExtension
import eu.kanade.tachiyomi.util.lang.Hash
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real installed-directory scans and sidecar I/O; mock Android URI/text helpers used by UniFile and the Hermes boundary. */
class JsPluginInstalledScanTest {
    @TempDir
    lateinit var root: File

    private lateinit var context: Context
    private lateinit var runtime: JsRuntime
    private lateinit var storage: StorageManager
    private lateinit var sourcePreferences: SourcePreferences
    private lateinit var network: NetworkHelper
    private lateinit var pluginsDirectory: File
    private lateinit var legacyDirectory: File
    private val scopes = mutableListOf<CoroutineScope>()
    private val storageChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var runtimeAvailable = false
    private var normalizedCache = ""
    private var repositoryPreferences = ""
    private var loadedMetadata = metadata()
    private val acceptedReceipts = mutableMapOf<String, String>()

    @BeforeEach
    fun setup() {
        pluginsDirectory = File(root, "plugins").apply { mkdirs() }
        legacyDirectory = File(root, "lnreader_plugins")
        context = mockk {
            every { filesDir } returns File(root, "files").apply { mkdirs() }
            every { cacheDir } returns File(root, "cache").apply { mkdirs() }
        }
        val receiptEditor = mockk<SharedPreferences.Editor>(relaxed = true)
        val receiptPreferences = mockk<SharedPreferences>(relaxed = true)
        every { context.getSharedPreferences("js_plugin_activation_receipts", Context.MODE_PRIVATE) } returns
            receiptPreferences
        every { receiptPreferences.getString(any(), any()) } answers { acceptedReceipts[firstArg()] ?: secondArg() }
        every { receiptPreferences.edit() } returns receiptEditor
        every { receiptEditor.putString(any(), any()) } answers {
            acceptedReceipts[firstArg()] = secondArg()
            receiptEditor
        }
        every { receiptEditor.commit() } returns true
        mockkStatic(::reportPluginMigrationErrors)
        every { reportPluginMigrationErrors(any(), any()) } returns Unit
        mockkStatic(Uri::class, TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers { firstArg<CharSequence?>().isNullOrEmpty() }
        // UniFile only needs to distinguish a file URI from a SAF content URI.
        // Never open another MockK recording block inside the URI callback.
        val fileUri = mockk<Uri> { every { scheme } returns "file" }
        every { Uri.fromFile(any()) } returns fileUri
        runtime = mockk()
        coEvery { runtime.start() } answers {
            if (!runtimeAvailable) throw IOException("Hermes unavailable")
        }
        coEvery { runtime.call("plugin.load", any()) } answers { Json.encodeToString(loadedMetadata) }
        coEvery { runtime.call("plugin.unload", any()) } returns "null"
        coEvery { runtime.call("host.activationCommit", any()) } returns "null"
        coEvery { runtime.call("pluginCatalog.normalizeMetadata", any()) } answers { normalizedCache }
        storage = mockk {
            every { getPluginsDirectory() } answers { UniFile.fromFile(pluginsDirectory) }
            every { getLegacyPluginsDirectory() } answers {
                legacyDirectory.takeIf { it.exists() }?.let { UniFile.fromFile(it) }
            }
            every { changes } returns storageChanges
        }
        sourcePreferences = mockk {
            every { enabledLanguages } returns mockk {
                every { get() } answers { setOf(loadedMetadata.toPlugin().langCode()) }
            }
            every { jsRepositoriesBackup } returns mockk {
                every { get() } answers { repositoryPreferences }
                every { set(any()) } answers { repositoryPreferences = firstArg() }
            }
        }
        network = mockk {
            every { domainForwarding } returns mockk()
        }
    }

    @AfterEach
    fun teardown() {
        scopes.forEach { it.cancel() }
        unmockkStatic(::reportPluginMigrationErrors)
        unmockkStatic(Uri::class, TextUtils::class)
    }

    @Test
    fun `failed legacy inspection archives original bytes and restart never imports the archive`() = runTest {
        val raw = """
            {"id":"scan.source","name":"Historical source","site":"old raw value",
              "lang":"‎العربية","version":"old label"}
        """.trimIndent()
        val sidecar = writeLegacyPlugin(raw)
        val originalBytes = sidecar.readBytes()
        val unclaimedAsset = File(legacyDirectory, legacyAssetName("js", "unresolved asset"))
            .apply { writeText("unresolved asset") }
        val manager = createManager()
        assertEquals(MigrationState.Detecting, manager.migrationState.value)
        advanceUntilIdle()

        assertEquals(MigrationState.Idle, manager.migrationState.value)
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.installedPlugins.value.isEmpty())
        assertTrue(manager.getSources().isEmpty())
        assertFalse(legacyDirectory.exists())
        assertTrue(originalBytes.contentEquals(archived(sidecar).readBytes()))
        assertEquals("unresolved asset", archived(unclaimedAsset).readText())
        coVerify(exactly = 0) { runtime.call(any(), any()) }

        scopes.last().cancel()
        runtimeAvailable = true
        val restarted = createManager()
        advanceUntilIdle()

        assertTrue(restarted.isInitialized.value)
        assertTrue(restarted.installedPlugins.value.isEmpty())
        assertTrue(restarted.getSources().isEmpty())
        assertTrue(originalBytes.contentEquals(archived(sidecar).readBytes()))
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `canonical legacy bundle activates before publication and archives every original file`() = runTest {
        runtimeAvailable = true
        repositoryPreferences = Json.encodeToString(listOf(JsPluginRepository("Configured", REPOSITORY)))
        val originalPreferences = repositoryPreferences
        val js = "legacy script bytes"
        val css = "legacy style bytes"
        val jsHash = legacyAssetName("js", js)
        val cssHash = legacyAssetName("css", css).replace(".custom.", ".custom-")
        val canonical = cache(metadata()).copy(host = JsPluginHostFiles(jsHash, cssHash, REPOSITORY))
        writeLegacyPlugin(Json.encodeToString(canonical))
        File(legacyDirectory, jsHash).writeText(js)
        File(legacyDirectory, cssHash).writeText(css)
        File(legacyDirectory, ".nomedia").writeText("")
        File(legacyDirectory, "repositories.json").writeText(
            """[{"name":"Obsolete","url":"https://obsolete.invalid/plugins.json"}]""",
        )
        val originals = legacyContents()
        coEvery { runtime.call("plugin.load", any()) } answers {
            if ("artifactId" in Json.parseToJsonElement(secondArg<String>()).jsonObject) {
                assertFalse(File(pluginsDirectory, pluginFolderName(loadedMetadata.id)).exists())
            }
            Json.encodeToString(loadedMetadata)
        }
        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.isInitialized.value)
        val installed = manager.installedPlugins.value.single()
        assertEquals(canonical.metadata.id, installed.plugin.id)
        assertEquals(canonical.metadata.toPlugin().sourceId(), installed.plugin.sourceId())
        assertEquals(js, installed.customJS)
        assertEquals(css, installed.customCSS)
        assertEquals("opaque installed source bytes", pluginFile("plugin.js").readText())
        val migrated = JsPluginManager.decodeCanonicalMetadataCache(pluginFile("metadata.json").readText())
        assertEquals(canonical.copy(host = JsPluginHostFiles("custom.js", "custom.css", REPOSITORY)), migrated)
        assertEquals(js, pluginFile("custom.js").readText())
        assertEquals(css, pluginFile("custom.css").readText())
        assertFalse(legacyDirectory.exists())
        assertEquals(originals, legacyContents(File(root, "old.lnreader_plugins")))
        assertEquals(originalPreferences, repositoryPreferences)
        verify(exactly = 0) { reportPluginMigrationErrors(any(), any()) }
        coVerify(exactly = 1) {
            runtime.call("plugin.load", match { "artifactId" in Json.parseToJsonElement(it).jsonObject })
        }
    }

    @Test
    fun `legacy runtime errors retain exact details and never publish cached fallback bundles`() = runTest {
        runtimeAvailable = true
        writeLegacyPlugin(Json.encodeToString(cache(metadata())))
        val failure = "Plugin requires API version 4, host supports 3"
        coEvery { runtime.call("plugin.load", any()) } throws JsRuntimeException(failure, "")

        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.installedPlugins.value.isEmpty())
        assertFalse(File(pluginsDirectory, pluginFolderName(loadedMetadata.id)).exists())
        assertTrue(File(root, "old.lnreader_plugins/scan.source.js").exists())
        verify { reportPluginMigrationErrors(context, mapOf("scan.source" to failure)) }
    }

    @Test
    fun `legacy migration with unavailable runtime does not publish an unactivated bundle`() = runTest {
        writeLegacyPlugin(Json.encodeToString(cache(metadata())))
        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.installedPlugins.value.isEmpty())
        assertFalse(File(pluginsDirectory, pluginFolderName(loadedMetadata.id)).exists())
        verify { reportPluginMigrationErrors(context, mapOf("scan.source" to "Hermes unavailable")) }
    }

    @Test
    fun `legacy missing icon is reported without publication or changing acceptance`() = runTest {
        runtimeAvailable = true
        writeLegacyPlugin(Json.encodeToString(cache(metadata())))
        assertTrue(File(context.filesDir, "lnreader_icons_cache/scan.source.png").delete())
        acceptedReceipts[loadedMetadata.id] = "accepted"
        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.installedPlugins.value.isEmpty())
        assertFalse(File(pluginsDirectory, pluginFolderName(loadedMetadata.id)).exists())
        assertEquals("accepted", acceptedReceipts[loadedMetadata.id])
        verify {
            reportPluginMigrationErrors(
                context,
                mapOf("scan.source" to "Declared icon bytes are unavailable in the app icon cache"),
            )
        }
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `legacy activation timeout is reported without publishing a plugin`() = runTest {
        runtimeAvailable = true
        writeLegacyPlugin(Json.encodeToString(cache(metadata())))
        coEvery { runtime.call("plugin.load", any()) } coAnswers {
            if ("artifactId" in Json.parseToJsonElement(secondArg<String>()).jsonObject) awaitCancellation()
            Json.encodeToString(loadedMetadata)
        }
        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.installedPlugins.value.isEmpty())
        assertFalse(File(pluginsDirectory, pluginFolderName(loadedMetadata.id)).exists())
        verify { reportPluginMigrationErrors(context, mapOf("scan.source" to "Plugin registration timed out")) }
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `initial legacy adoption rechecks original code before publishing files`() = runTest {
        runtimeAvailable = true
        writeLegacyPlugin(Json.encodeToString(cache(metadata())))
        coEvery { runtime.call("plugin.load", any()) } answers {
            if ("artifactId" in Json.parseToJsonElement(secondArg<String>()).jsonObject) {
                throw JsRuntimeException("Artifact does not match accepted settings state", "")
            }
            Json.encodeToString(loadedMetadata)
        }
        coEvery { runtime.call("host.activationCommit", any()) } answers {
            assertFalse(File(pluginsDirectory, pluginFolderName(loadedMetadata.id)).exists())
            "null"
        }
        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.installedPlugins.value.single().executionVerified)
        assertEquals("opaque installed source bytes", pluginFile(CODE).readText())
        coVerify(exactly = 1) { runtime.call("host.activationCommit", any()) }
        verify(exactly = 0) { reportPluginMigrationErrors(any(), any()) }
    }

    @Test
    fun `rejected legacy activation archives original files without publishing or resetting acceptance`() = runTest {
        runtimeAvailable = true
        repositoryPreferences = Json.encodeToString(listOf(JsPluginRepository("Configured", REPOSITORY)))
        val originalPreferences = repositoryPreferences
        loadedMetadata = metadata().copy(
            assets = JsRuntimeAssets("dist/icon.png", customJS = "dist/script.js", customCSS = "dist/style.css"),
        )
        val js = "protected legacy script"
        val css = "protected legacy style"
        val canonical = cache(loadedMetadata).copy(
            host = JsPluginHostFiles(legacyAssetName("js", js), legacyAssetName("css", css), REPOSITORY),
        )
        writeLegacyPlugin(Json.encodeToString(canonical))
        File(legacyDirectory, checkNotNull(canonical.host.customJSFile)).writeText(js)
        File(legacyDirectory, checkNotNull(canonical.host.customCSSFile)).writeText(css)
        File(legacyDirectory, ".nomedia").writeText("")
        File(legacyDirectory, "repositories.json").writeText(
            """[{"name":"Obsolete","url":"https://obsolete.invalid/plugins.json"}]""",
        )
        val originals = legacyContents()
        acceptedReceipts[loadedMetadata.id] = "previous-accepted-artifact"
        coEvery { runtime.call("plugin.load", any()) } answers {
            val args = Json.parseToJsonElement(secondArg<String>()).jsonObject
            if ("artifactId" in args) throw JsRuntimeException("Artifact attachment mismatch", "")
            Json.encodeToString(loadedMetadata)
        }

        val manager = createManager()
        advanceUntilIdle()

        assertFalse(manager.isInitialized.value)
        assertTrue(manager.registration.value?.complete == false)
        assertTrue(manager.getSources().isEmpty())
        assertFalse(File(pluginsDirectory, pluginFolderName(loadedMetadata.id)).exists())
        assertFalse(legacyDirectory.exists())
        assertEquals(originals, legacyContents(File(root, "old.lnreader_plugins")))
        assertEquals(MigrationState.Idle, manager.migrationState.value)
        assertEquals(originalPreferences, repositoryPreferences)
        assertEquals("previous-accepted-artifact", acceptedReceipts[loadedMetadata.id])
        verify(exactly = 1) {
            reportPluginMigrationErrors(context, mapOf(loadedMetadata.id to "Artifact attachment mismatch"))
        }
        coVerify(exactly = 1) {
            runtime.call("plugin.load", match { "artifactId" in Json.parseToJsonElement(it).jsonObject })
        }
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `existing archive is never overwritten and original legacy files remain for recovery`() = runTest {
        runtimeAvailable = true
        val canonical = cache(metadata())
        writeLegacyPlugin(Json.encodeToString(canonical))
        val originals = legacyContents()
        val archive = File(root, "old.lnreader_plugins").apply { mkdirs() }
        File(archive, "user-note.txt").writeText("previous archive must survive")

        val manager = createManager()
        advanceUntilIdle()

        assertEquals(canonical.metadata.id, manager.installedPlugins.value.single().plugin.id)
        assertEquals("opaque installed source bytes", pluginFile("plugin.js").readText())
        assertEquals(originals, legacyContents())
        assertEquals(mapOf("user-note.txt" to "previous archive must survive"), legacyContents(archive))
        verify(exactly = 1) {
            reportPluginMigrationErrors(context, mapOf("lnreader_plugins" to "Legacy plugin archive already exists"))
        }
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `legacy asset checksum mismatch archives authoritative bytes without publishing a plugin`() = runTest {
        runtimeAvailable = true
        val hash = legacyAssetName("js", "expected script")
        val canonical = cache(metadata()).copy(
            host = JsPluginHostFiles(customJSFile = hash, repositoryUrl = REPOSITORY),
        )
        val sidecar = writeLegacyPlugin(Json.encodeToString(canonical))
        val asset = File(legacyDirectory, hash).apply { writeText("truncated") }
        val original = sidecar.readText()
        val manager = createManager()
        advanceUntilIdle()

        assertFalse(manager.isInitialized.value)
        assertTrue(manager.installedPlugins.value.isEmpty())
        assertFalse(legacyDirectory.exists())
        assertEquals(original, archived(sidecar).readText())
        assertEquals("truncated", archived(asset).readText())
        assertEquals("opaque installed source bytes", archived(File(legacyDirectory, "scan.source.js")).readText())
        verify(exactly = 1) {
            reportPluginMigrationErrors(context, mapOf("scan.source" to "Checksum mismatch: $hash"))
        }
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `partial migration archives failed plugins and user files without importing them on restart`() = runTest {
        runtimeAvailable = true
        val sharedJs = "shared legacy script"
        val reference = legacyAssetName("js", sharedJs)
        val first = cache(metadata()).copy(host = JsPluginHostFiles(customJSFile = reference))
        writeLegacyPlugin(Json.encodeToString(first))
        val secondSidecar = writeLegacyPlugin("{interrupted", "second")
        File(legacyDirectory, reference).writeText(sharedJs)
        val unknown = File(legacyDirectory, "user-note.txt").apply { writeText("keep me") }
        val malformedRepositories = File(legacyDirectory, "repositories.json").apply { writeText("{incomplete") }
        val originals = legacyContents()
        val interrupted = createManager()
        advanceUntilIdle()
        assertFalse(interrupted.isInitialized.value)
        assertEquals("scan.source", interrupted.installedPlugins.value.single().plugin.id)
        assertFalse(legacyDirectory.exists())
        assertEquals(originals, legacyContents(File(root, "old.lnreader_plugins")))
        assertEquals("{interrupted", archived(secondSidecar).readText())
        scopes.last().cancel()

        // A newer valid destination already published before interruption is authoritative.
        runtimeAvailable = false
        pluginFile("plugin.js").writeText("new destination code")
        val restarted = createManager()
        advanceUntilIdle()
        assertTrue(restarted.isInitialized.value)
        assertEquals(listOf("scan.source"), restarted.installedPlugins.value.map { it.plugin.id })
        assertEquals("new destination code", restarted.getInstalledPlugin("scan.source")?.code)
        assertEquals(sharedJs, pluginFile("custom.js").readText())
        assertFalse(File(pluginsDirectory, pluginFolderName("second")).exists())
        assertEquals("keep me", archived(unknown).readText())
        assertEquals("{incomplete", archived(malformedRepositories).readText())
        assertFalse(File(legacyDirectory, "scan.source.js").exists())
        assertFalse(File(legacyDirectory, "second.js").exists())
    }

    @Test
    fun `uninstall during partial migration cannot resurrect the retired legacy plugin on restart`() = runTest {
        runtimeAvailable = true
        writeLegacyPlugin(Json.encodeToString(cache(metadata())))
        writeLegacyPlugin("{unresolved", "second")
        File(root, "old.lnreader_plugins").mkdirs()
        val manager = createManager()
        advanceUntilIdle()
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.uninstallPlugin("scan.source"))
        assertFalse(File(legacyDirectory, "scan.source.js").exists())
        scopes.last().cancel()

        val restarted = createManager()
        advanceUntilIdle()
        assertEquals(null, restarted.getInstalledPlugin("scan.source"))
        assertFalse(File(pluginsDirectory, pluginFolderName("scan.source")).exists())
        assertTrue(File(legacyDirectory, "second.js").exists())
    }

    @Test
    fun `mismatched folder occupant prevents backup overwrite and uninstall`() = runTest {
        runtimeAvailable = true
        loadedMetadata = metadata().copy(assets = JsRuntimeAssets())
        val occupant = metadata().copy(id = "actual.owner", name = "Actual owner", assets = JsRuntimeAssets())
        pluginFile("plugin.js").writeText("occupant bytes")
        val sidecar = pluginFile("metadata.json").apply { writeText(Json.encodeToString(cache(occupant))) }
        val original = sidecar.readText()
        val manager = createManager()
        advanceUntilIdle()
        assertFalse(manager.isInitialized.value)
        assertThrows<IllegalStateException> {
            manager.installPluginFromBackup(loadedMetadata.toPlugin(), "replacement bytes", null, null, REPOSITORY)
        }
        assertFalse(manager.uninstallPlugin("scan.source"))
        assertEquals("occupant bytes", pluginFile("plugin.js").readText())
        assertEquals(original, sidecar.readText())
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
        coVerify(exactly = 0) { runtime.call("plugin.unload", match { !it.contains("inspect:") }) }
    }

    @Test
    fun `backup restore skips an older version without inspecting or replacing installed bytes`() = runTest {
        val sidecar = writePlugin(Json.encodeToString(cache(metadata(version = "3.0"))))
        val original = sidecar.readText()
        val manager = createManager()
        advanceUntilIdle()
        val result = manager.installPluginFromBackup(
            metadata(version = "2.0").toPlugin(),
            "older backup code",
            null,
            null,
            REPOSITORY,
        )
        assertFalse(result.installed)
        assertEquals("3.0", result.plugin.version)
        assertEquals("opaque installed source bytes", pluginFile("plugin.js").readText())
        assertEquals(original, sidecar.readText())
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `canonical cache registers offline with exact source identity assets and host files`() = runTest {
        val customJs = "window.exactSourceAsset = ' // bytes /# ';"
        val customFile = legacyAssetName("js", customJs)
        pluginFile("custom.js").writeText(customJs)
        val canonical = cache(metadata(baseUrl = "historical non HTTP URL")).copy(
            host = JsPluginHostFiles(customJSFile = customFile, repositoryUrl = REPOSITORY),
        )
        val sidecar = writePlugin(Json.encodeToString(canonical))
        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.isInitialized.value)
        val installed = manager.installedPlugins.value.single()
        assertEquals(canonical.metadata.toPlugin().sourceId(), installed.plugin.sourceId())
        assertEquals(null, installed.isLNReader)
        assertEquals("app.tsundoku.jsplugin.scan.source", installed.plugin.pkgName())
        assertEquals("historical non HTTP URL", installed.plugin.baseUrl)
        assertEquals(REPOSITORY, installed.repositoryUrl)
        assertEquals(customJs, installed.customJS)
        assertEquals("custom.js", installed.plugin.customJSFile)
        assertEquals(canonical, JsPluginManager.decodeCanonicalMetadataCache(sidecar.readText()))
        verify(exactly = 0) { reportPluginMigrationErrors(any(), any()) }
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
            isLNReader = true,
        )
        val css = "exact source CSS"
        val cssName = legacyAssetName("css", css)
        pluginFile("custom.css").writeText(css)
        val before = cache(stale).copy(host = JsPluginHostFiles(customCSSFile = cssName, repositoryUrl = REPOSITORY))
        sidecar.writeText(Json.encodeToString(before))
        val online = createManager()
        advanceUntilIdle()

        val installed = online.installedPlugins.value.single()
        assertEquals("2.0", installed.installedVersion)
        assertEquals(true, installed.isLNReader)
        assertEquals(stale.toPlugin().sourceId(), installed.plugin.sourceId())
        assertFalse(JsPluginManager.isNewerVersion("1.9", installed.installedVersion))
        assertTrue(JsPluginManager.isNewerVersion("2.1", installed.installedVersion))
        val persisted = JsPluginManager.decodeCanonicalMetadataCache(sidecar.readText())
        assertEquals("custom.css", persisted.host.customCSSFile)
        assertEquals(loadedMetadata, persisted.metadata)
        assertEquals("https://repo.invalid/plugin.js", persisted.catalog?.url)
        assertEquals("https://repo.invalid/icon.png", persisted.catalog?.assets?.iconUrl)

        runtimeAvailable = false
        val offline = createManager()
        advanceUntilIdle()
        assertTrue(offline.isInitialized.value)
        val reopened = offline.installedPlugins.value.single()
        assertEquals(installed.plugin, reopened.plugin)
        assertEquals(installed.code, reopened.code)
        assertEquals(true, reopened.isLNReader)
        assertFalse(reopened.executionVerified)
        assertEquals(persisted, JsPluginManager.decodeCanonicalMetadataCache(sidecar.readText()))
        coVerify(exactly = 2) { runtime.call("plugin.load", any()) }
        coVerify(exactly = 0) { runtime.call("pluginCatalog.normalizeMetadata", any()) }
    }

    @Test
    fun `unknown or malformed caches never fabricate filename based source identity while runtime is down`() = runTest {
        val sidecars = listOf("{invalid", "{\"schemaVersion\":2}", "{}").mapIndexed { index, raw ->
            writeLegacyPlugin(raw, "invalid.$index") to raw
        }
        val manager = createManager()
        advanceUntilIdle()
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.installedPlugins.value.isEmpty())
        assertTrue(manager.getSources().isEmpty())
        assertFalse(legacyDirectory.exists())
        for ((sidecar, raw) in sidecars) {
            assertEquals(raw, archived(sidecar).readText())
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
            assertTrue(pluginFile("plugin.js").exists(), case.name)
        }
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `a stuck source does not block a healthy one and its original files are archived`() = runTest {
        runtimeAvailable = true
        val original = "  " + Json.encodeToString(cache(metadata()))
        val sidecar = writePlugin(original)
        legacyDirectory.mkdirs()
        val broken = File(legacyDirectory, "broken.js").apply { writeText("never resolves") }
        val orphan = File(legacyDirectory, legacyAssetName("js", "pending"))
            .apply { writeText("pending") }
        coEvery { runtime.call("plugin.load", any()) } coAnswers {
            val payload = Json.parseToJsonElement(secondArg<String>()).jsonObject
            if (payload["id"] == JsonPrimitive("broken")) awaitCancellation()
            Json.encodeToString(loadedMetadata)
        }

        val manager = createManager()
        advanceUntilIdle()

        val partial = checkNotNull(manager.registration.value)
        assertFalse(partial.complete)
        assertEquals(loadedMetadata.toPlugin().sourceId(), partial.sources.single().id)
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.installedPlugins.value.single().executionVerified)
        assertNotNull(manager.getSource(loadedMetadata.toPlugin().sourceId()))
        assertEquals(original, sidecar.readText(), "Unchanged metadata must not be rewritten")
        assertFalse(legacyDirectory.exists())
        assertEquals("never resolves", archived(broken).readText())
        assertEquals("pending", archived(orphan).readText())
        coVerify(exactly = 2) { runtime.call("plugin.unload", any()) }
    }

    @Test
    fun `an absent icon preserves registration without inventing accepted artifact bytes`() = runTest {
        runtimeAvailable = true
        val original = Json.encodeToString(cache(metadata()))
        val sidecar = writePlugin(original)
        val icon = File(context.filesDir, "lnreader_icons_cache/scan.source.png")
        assertTrue(icon.delete())
        acceptedReceipts["scan.source"] = "accepted"
        val manager = createManager()
        advanceUntilIdle()

        assertTrue(manager.registration.value?.complete == true)
        assertTrue(manager.isInitialized.value)
        assertNotNull(manager.getSource(loadedMetadata.toPlugin().sourceId()))
        val installed = manager.installedPlugins.value.single()
        assertFalse(installed.executionVerified)
        assertEquals(null, installed.artifactId)
        assertEquals("accepted", acceptedReceipts["scan.source"])
        assertEquals(original, sidecar.readText())
        assertFalse(icon.exists())
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
        coVerify(exactly = 1) { runtime.call("plugin.load", any()) }
    }

    @Test
    fun `lazy verified source keeps its session when an unrelated plugin is removed`() = runTest {
        writePlugin(Json.encodeToString(cache(metadata())))
        val other = metadata().copy(id = "other", name = "Other")
        pluginFile("plugin.js", "other").writeText("another installed plugin")
        pluginFile("metadata.json", "other").writeText(Json.encodeToString(cache(other)))
        val manager = createManager()
        advanceUntilIdle()
        val source = manager.getSource(
            loadedMetadata.toPlugin().sourceId(),
        ) as JsSource
        assertFalse(checkNotNull(manager.getInstalledPlugin(source.runtimeKey)).executionVerified)

        runtimeAvailable = true
        loadedMetadata = loadedMetadata.copy(isLNReader = true)
        coEvery { runtime.call("host.sessionBegin", any(), any()) } returns """{"sessionId":"active"}"""
        val token = source.beginSession()
        val stamp = source.contextStamp(token)
        assertTrue(manager.uninstallPlugin(other.id))

        assertTrue(manager.getSource(source.id) === source)
        assertEquals(stamp, source.contextStamp(token))
        val verified = checkNotNull(manager.getInstalledPlugin(source.runtimeKey))
        assertTrue(verified.executionVerified)
        assertEquals(true, verified.isLNReader)
        assertNotNull(verified.artifactId)
        assertEquals(acceptedReceipts[source.runtimeKey], verified.artifactId)
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `runtime startup timeout falls back to exact canonical identity`() = runTest {
        val original = Json.encodeToString(cache(metadata()))
        val sidecar = writePlugin(original)
        coEvery { runtime.start() } coAnswers { awaitCancellation() }
        val manager = createManager()
        testScheduler.runCurrent()
        assertEquals(MigrationState.Idle, manager.migrationState.value)
        assertEquals(null, manager.registration.value)
        advanceUntilIdle()

        assertTrue(manager.registration.value?.complete == true)
        assertTrue(manager.isInitialized.value)
        assertFalse(manager.installedPlugins.value.single().executionVerified)
        assertNotNull(manager.getSource(loadedMetadata.toPlugin().sourceId()))
        assertEquals(original, sidecar.readText())
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `cancelled migration releases UI without publishing a finished scan`() = runTest {
        writeLegacyPlugin(Json.encodeToString(cache(metadata())))
        coEvery { runtime.start() } coAnswers { awaitCancellation() }
        val manager = createManager()
        testScheduler.runCurrent()
        assertEquals(MigrationState.Migrating, manager.migrationState.value)
        scopes.single().cancel()
        advanceUntilIdle()

        assertEquals(MigrationState.Idle, manager.migrationState.value)
        assertEquals(null, manager.registration.value)
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.installedPlugins.value.isEmpty())
    }

    @Test
    fun `a timed out verified load does not acknowledge an activation or erase previous metadata`() = runTest {
        runtimeAvailable = true
        val original = Json.encodeToString(cache(metadata(version = "prior")))
        val sidecar = writePlugin(original)
        coEvery { runtime.call("plugin.load", any()) } coAnswers {
            if ("artifactId" in Json.parseToJsonElement(secondArg<String>()).jsonObject) awaitCancellation()
            Json.encodeToString(loadedMetadata)
        }
        val manager = createManager()
        advanceUntilIdle()

        assertNotNull(manager.registration.value)
        assertFalse(manager.installedPlugins.value.single().executionVerified)
        assertEquals(original, sidecar.readText())
        assertTrue(acceptedReceipts.isEmpty())
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `retry cannot pair partial registration with the old successful verdict`() = runTest {
        runtimeAvailable = true
        writePlugin(Json.encodeToString(cache(metadata())))
        val manager = createManager()
        advanceUntilIdle()
        val first = checkNotNull(manager.registration.value)
        assertTrue(first.complete)
        val bad = pluginFile("plugin.js", "broken").apply { writeText("") }
        val broken = metadata().copy(id = "broken", name = "Broken")
        pluginFile("metadata.json", "broken").writeText(Json.encodeToString(cache(broken)))
        assertTrue(storageChanges.tryEmit(Unit))
        advanceUntilIdle()
        val retry = checkNotNull(manager.registration.value)
        assertFalse(retry.complete)
        assertEquals(first.sources, retry.sources)
        assertTrue(bad.exists())

        every { storage.getPluginsDirectory() } returns mockk {
            every { listFiles() } throws IOException("Directory unavailable")
        }
        assertTrue(storageChanges.tryEmit(Unit))
        advanceUntilIdle()
        assertEquals(retry, manager.registration.value)
        assertEquals(first.sources, manager.getSources())
    }

    @Test
    fun `unavailable SAF tree cannot substitute an empty private directory on rescan`() = runTest {
        val preferences = mockk<StoragePreferences> {
            every { baseStorageDirectory } returns mockk { every { get() } returns "content://provider/tree/selected" }
        }
        writePlugin(Json.encodeToString(cache(metadata())))
        val manager = createManager(preferences)
        advanceUntilIdle()
        val source = manager.getSources().single()
        assertTrue(manager.isInitialized.value)

        every { storage.getPluginsDirectory() } returns null
        assertTrue(storageChanges.tryEmit(Unit))
        advanceUntilIdle()

        assertFalse(manager.isInitialized.value)
        assertFalse(checkNotNull(manager.registration.value).complete)
        assertTrue(manager.getSources().single() === source)
        assertFalse(File(context.filesDir, "plugins").exists())
    }

    @Test
    fun `unconfigured file storage retains the private plugin directory fallback`() = runTest {
        val preferences = mockk<StoragePreferences> {
            every { baseStorageDirectory } returns mockk { every { get() } returns "file:///default" }
        }
        every { storage.getPluginsDirectory() } returns null
        val manager = createManager(preferences)
        advanceUntilIdle()

        assertTrue(manager.isInitialized.value)
        assertTrue(File(context.filesDir, "plugins").isDirectory)
    }

    private fun TestScope.createUpdateManager(listedVersion: String = "2.0"): JsPluginManager {
        loadedMetadata = metadata(version = "1.0")
        writePlugin(Json.encodeToString(cache(loadedMetadata)))
        return createInstallManager(listedVersion, JsPluginAssets(iconUrl = "https://repo.invalid/icon.png"))
    }

    private fun TestScope.createInstallManager(listedVersion: String, assets: JsPluginAssets): JsPluginManager {
        runtimeAvailable = true
        repositoryPreferences = Json.encodeToString(listOf(JsPluginRepository("Configured", REPOSITORY)))
        val listing = metadata(version = listedVersion).toPlugin().copy(
            url = "https://repo.invalid/plugin.js",
            assets = assets,
            repositoryUrl = REPOSITORY,
        )
        writeAvailableCache(JsPluginManager.encodeAvailablePluginCache(listOf(listing)))
        return createManager().also { advanceUntilIdle() }
    }

    @Test
    fun `queued UI update cannot become a fresh install after removal`() = runTest {
        val manager = createUpdateManager()
        val original = manager.installedPlugins.value.single()
        val row = manager.availableCatalog.value.plugins.single().toExtension(original, "")
        val queued = checkNotNull(manager.prepareJsPluginInstall(row))
        assertTrue(manager.uninstallPlugin(original.plugin.id))

        assertFalse(queued())
        assertEquals(null, manager.prepareJsPluginInstall(row))
        verify(exactly = 0) { network.client }
        assertTrue(manager.installedPlugins.value.isEmpty())
    }

    @Test
    fun `stale UI version and non-upgrade listings do not start a download`() = runTest {
        for (version in listOf("1.0.0", "0.9")) {
            val manager = createUpdateManager(version)
            val original = manager.installedPlugins.value.single()
            assertFalse(manager.updatePlugin(original))
        }
        val manager = createUpdateManager()
        val row = manager.availableCatalog.value.plugins.single()
            .toExtension(manager.installedPlugins.value.single(), "").copy(versionName = "1.5")
        assertFalse(checkNotNull(manager.prepareJsPluginInstall(row))())
        verify(exactly = 0) { network.client }
    }

    private fun serveCandidate() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("candidate bytes".toResponseBody()).build()
        }.build()
        every { network.client } returns client
    }

    @Test
    fun `listing cannot mix its assets with an older intermediate or prerelease bundle`() = runTest {
        val manager = createUpdateManager("3.0")
        val original = manager.installedPlugins.value.single()
        serveCandidate()
        for (version in listOf("1.0.0", "0.9", "2.0", "3.0-beta", "3.invalid")) {
            loadedMetadata = metadata(version = version)
            assertFalse(manager.updatePlugin(original))
        }
        verify(exactly = 5) { network.client } // code only; never the listing's icon
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
        assertEquals(original.code, pluginFile("plugin.js").readText())
    }

    @Test
    fun `fresh install rejects a different release before downloading assets`() = runTest {
        val manager = createUpdateManager("3.0")
        val listing = manager.availableCatalog.value.plugins.single()
        assertTrue(manager.uninstallPlugin(listing.id))
        val install = checkNotNull(manager.prepareJsPluginInstall(listing.toExtension(null, "")))
        serveCandidate()
        loadedMetadata = metadata(version = "2.0")
        assertFalse(install())
        verify(exactly = 1) { network.client }
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
        assertTrue(manager.installedPlugins.value.isEmpty())
        assertFalse(pluginFile("plugin.js").exists())
    }

    @Test
    fun `equivalent numeric version padding preserves the inspected version`() = runTest {
        val manager = createUpdateManager("3.0")
        serveCandidate()
        loadedMetadata = metadata(version = "3.0.0")
        assertTrue(manager.updatePlugin(manager.installedPlugins.value.single()))
        assertEquals("3.0.0", manager.installedPlugins.value.single().installedVersion)
        coVerify(exactly = 1) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `fresh iconless install without assets needs only plugin code`() = runTest {
        loadedMetadata = metadata(version = "1.0").copy(assets = null, isLNReader = false)
        val manager = createInstallManager("1.0", JsPluginAssets())
        val listing = manager.availableCatalog.value.plugins.single()
        serveCandidate()

        assertTrue(checkNotNull(manager.prepareJsPluginInstall(listing.toExtension(null, "")))())
        val installed = manager.installedPlugins.value.single()
        assertEquals(false, installed.isLNReader)
        assertEquals("", manager.getIconUrl(installed.plugin))
        assertEquals("", installed.customJS)
        assertEquals("", installed.customCSS)
        verify(exactly = 1) { network.client }

        runtimeAvailable = false
        val restarted = createManager()
        advanceUntilIdle()
        assertTrue(restarted.isInitialized.value)
        assertEquals(installed.plugin, restarted.installedPlugins.value.single().plugin)
    }

    @Test
    fun `iconless update retains script and style assets through backup and offline restart`() = runTest {
        loadedMetadata = metadata(version = "1.0")
        writePlugin(Json.encodeToString(cache(loadedMetadata)))
        val manager = createInstallManager(
            "2.0",
            JsPluginAssets(
                customJSUrl = "https://repo.invalid/script.js",
                customCSSUrl = "https://repo.invalid/style.css",
            ),
        )
        val iconFile = File(context.filesDir, "lnreader_icons_cache/scan.source.png")
        assertTrue(iconFile.isFile)
        loadedMetadata = metadata(version = "2.0").copy(
            assets = JsRuntimeAssets(customJS = "dist/script.js", customCSS = "dist/style.css"),
        )
        serveCandidate()

        assertTrue(manager.updatePlugin(manager.installedPlugins.value.single()))
        val updated = manager.installedPlugins.value.single()
        assertEquals("candidate bytes", updated.customJS)
        assertEquals("candidate bytes", updated.customCSS)
        assertFalse(iconFile.exists())
        assertEquals("", manager.getIconUrl(updated.plugin))

        // Restoring the same iconless artifact must not reuse an unrelated cache file.
        iconFile.writeText("stale icon")
        manager.installPluginFromBackup(
            updated.plugin,
            updated.code,
            updated.customJS,
            updated.customCSS,
            REPOSITORY,
        )
        assertFalse(iconFile.exists())

        runtimeAvailable = false
        val restarted = createManager()
        advanceUntilIdle()
        val restored = restarted.installedPlugins.value.single()
        assertTrue(restarted.isInitialized.value)
        assertEquals(updated.customJS, restored.customJS)
        assertEquals(updated.customCSS, restored.customCSS)
        assertEquals("", restarted.getIconUrl(restored.plugin))
        val source = restarted.getSources().single() as JsSource
        assertFalse(restored.executionVerified)
        assertEquals(updated.customJS, source.customJS)
        assertEquals(updated.customCSS, source.customCSS)

        pluginFile("custom.js").writeText("changed after activation")
        val changed = createManager()
        advanceUntilIdle()
        val offline = changed.getSources().single() as JsSource
        assertEquals("", offline.customJS)
        assertEquals("", offline.customCSS)
        assertEquals(updated.artifactId, acceptedReceipts[updated.plugin.id])
    }

    @Test
    fun `an update still downloading cannot reinstall an explicitly removed plugin`() = runTest {
        val manager = createUpdateManager()
        val original = manager.installedPlugins.value.single()
        loadedMetadata = metadata(version = "2.0")
        val downloading = CompletableDeferred<Boolean>()
        val resume = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            downloading.complete(true)
            check(resume.await(10, TimeUnit.SECONDS))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("candidate bytes".toResponseBody()).build()
        }.build()
        every { network.client } returns client
        val update = async { manager.updatePlugin(original).also { downloading.complete(false) } }
        try {
            assertTrue(downloading.await())
            assertTrue(manager.uninstallPlugin(original.plugin.id))
        } finally {
            resume.countDown()
        }

        assertFalse(update.await())
        assertFalse(manager.updatePlugin(original))
        assertTrue(manager.installedPlugins.value.isEmpty())
        assertFalse(pluginFile("plugin.js").exists())
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `failed directory enumeration cannot publish completed initialization`() = runTest {
        every { storage.getPluginsDirectory() } returns mockk {
            every { listFiles() } throws IOException("Directory unavailable")
        }
        val manager = createManager()
        advanceUntilIdle()
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.getSources().isEmpty())
        coVerify(exactly = 0) { runtime.start() }
    }

    @Test
    fun `known activation rejection restores prior code metadata assets and icon without implicit retry`() = runTest {
        runtimeAvailable = true
        val oldJs = "old script bytes"
        val oldCss = "old style bytes"
        val sidecar = writePlugin(
            Json.encodeToString(
                cache(metadata()).copy(
                    host = JsPluginHostFiles(
                        customJSFile = legacyAssetName("js", oldJs),
                        customCSSFile = legacyAssetName("css", oldCss),
                        repositoryUrl = REPOSITORY,
                    ),
                ),
            ),
        )
        pluginFile("custom.js").writeText(oldJs)
        pluginFile("custom.css").writeText(oldCss)
        val manager = createManager()
        advanceUntilIdle()
        val before = manager.installedPlugins.value.single()
        val oldCode = pluginFile("plugin.js").readText()
        val oldMetadata = sidecar.readText()
        val iconFile = File(context.filesDir, "lnreader_icons_cache/scan.source.png")
        val oldIcon = iconFile.readBytes()
        coEvery { runtime.call("host.activationCommit", any()) } throws
            JsRuntimeException("Activation apply failed", "")

        assertThrows<JsRuntimeException> {
            manager.installPluginFromBackup(
                before.plugin,
                "changed candidate code",
                "new script bytes",
                "new style bytes",
                REPOSITORY,
                "new icon".toByteArray(),
            )
        }
        assertEquals(oldCode, pluginFile("plugin.js").readText())
        assertEquals(oldMetadata, sidecar.readText())
        assertEquals(oldJs, pluginFile("custom.js").readText())
        assertEquals(oldCss, pluginFile("custom.css").readText())
        assertTrue(oldIcon.contentEquals(iconFile.readBytes()))
        assertEquals(before, manager.installedPlugins.value.single())
        // An unrelated later source operation must not secretly resubmit the rejected activation.
        coEvery { runtime.call("plugin.metadata", any(), any()) } returns Json.encodeToString(loadedMetadata)
        (manager.getSources().single() as JsSource).getCurrentBaseUrl()
        coVerify(exactly = 1) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `interrupted replacement recovers previous code and optional asset presence before registration`() = runTest {
        val js = "original asset"
        val canonical = cache(metadata()).copy(
            host = JsPluginHostFiles(customJSFile = legacyAssetName("js", js)),
        )
        val oldMetadata = Json.encodeToString(canonical)
        val sidecar = writePlugin(oldMetadata)
        pluginFile("custom.js").writeText(js)
        val dir = PluginDirectory(context, checkNotNull(UniFile.fromFile(sidecar.parentFile)))
        val icon = File(context.filesDir, "lnreader_icons_cache/scan.source.png")
        val oldIcon = icon.readBytes()
        dir.stagePrevious(dir.snapshot(), oldIcon)
        icon.writeText("partial icon")
        dir.write(CODE, "new candidate")
        dir.remove(CUSTOM_JS)
        dir.write(CUSTOM_CSS, "new style")
        dir.remove(METADATA)

        val manager = createManager()
        advanceUntilIdle()
        assertTrue(manager.isInitialized.value)
        val installed = manager.installedPlugins.value.single()
        assertEquals("opaque installed source bytes", installed.code)
        assertEquals(js, installed.customJS)
        assertEquals(oldMetadata, sidecar.readText())
        assertTrue(oldIcon.contentEquals(icon.readBytes()))
        assertEquals(setOf(CODE, METADATA, CUSTOM_JS), checkNotNull(sidecar.parentFile).list().orEmpty().toSet())
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    @Test
    fun `a suspended activation does not block another target and excludes same target removal`() = runTest {
        runtimeAvailable = true
        val manager = createManager()
        advanceUntilIdle()
        val firstMetadata = metadata().copy(id = "first", name = "First", assets = JsRuntimeAssets())
        val secondMetadata = metadata().copy(id = "second", name = "Second", assets = JsRuntimeAssets())
        coEvery { runtime.call("plugin.load", any()) } answers {
            val payload = Json.parseToJsonElement(secondArg<String>()).jsonObject
            Json.encodeToString(if (payload["id"] == JsonPrimitive("first")) firstMetadata else secondMetadata)
        }
        manager.installPluginFromBackup(firstMetadata.toPlugin(), "old first", null, null, REPOSITORY)
        val paused = checkNotNull(manager.getSource(firstMetadata.toPlugin().sourceId()))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { runtime.call("host.activationCommit", any()) } coAnswers {
            val payload = Json.parseToJsonElement(secondArg<String>()).jsonObject
            if (payload["id"] == JsonPrimitive("first")) {
                entered.complete(Unit)
                release.await()
            }
            "null"
        }
        val first = async {
            manager.installPluginFromBackup(firstMetadata.toPlugin(), "first code", null, null, REPOSITORY, null)
        }
        entered.await()
        val removalStarted = CompletableDeferred<Unit>()
        val removal = async {
            removalStarted.complete(Unit)
            manager.uninstallPlugin("first")
        }
        removalStarted.await()
        try {
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    manager.installPluginFromBackup(
                        secondMetadata.toPlugin(),
                        "second code",
                        null,
                        null,
                        REPOSITORY,
                        null,
                    )
                }
            }
            assertFalse(first.isCompleted)
            assertFalse(removal.isCompleted, "Same-target removal must wait for activation settlement")
            assertTrue(manager.getSource(paused.id) === paused)
            assertEquals("second code", manager.getInstalledPlugin("second")?.code)
            assertEquals("second code", pluginFile("plugin.js", "second").readText())
        } finally {
            release.complete(Unit)
        }
        first.await()
        assertTrue(removal.await())
        assertEquals(null, manager.getInstalledPlugin("first"))
        assertEquals("second code", manager.getInstalledPlugin("second")?.code)
    }

    @Test
    fun `uncertain activation after dispatch retains candidate files and retires only its source`() = runTest {
        runtimeAvailable = true
        writePlugin(Json.encodeToString(cache(metadata())))
        val manager = createManager()
        advanceUntilIdle()
        val before = manager.installedPlugins.value.single()
        coEvery { runtime.call("host.activationCommit", any()) } throws IOException("acknowledgement lost")
        assertThrows<IOException> {
            manager.installPluginFromBackup(
                before.plugin,
                "possibly accepted",
                "script",
                null,
                REPOSITORY,
                "candidate icon".toByteArray(),
            )
        }
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.getSources().isEmpty())
        assertEquals("possibly accepted", pluginFile(CODE).readText())
        assertEquals("script", pluginFile(CUSTOM_JS).readText())
        assertFalse(pluginFile(".metadata.json.previous").exists())
        assertEquals("candidate icon", File(context.filesDir, "lnreader_icons_cache/scan.source.png").readText())
    }

    @Test
    fun `UI cancellation after cutover dispatch does not roll back acknowledged artifact`() = runTest {
        runtimeAvailable = true
        writePlugin(Json.encodeToString(cache(metadata())))
        val manager = createManager()
        advanceUntilIdle()
        val before = manager.installedPlugins.value.single()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { runtime.call("host.activationCommit", any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            "null"
        }
        val waiter = async {
            manager.installPluginFromBackup(
                before.plugin,
                "acknowledged new code",
                null,
                null,
                REPOSITORY,
                "changed icon".toByteArray(),
            )
        }
        entered.await()
        waiter.cancel()
        release.complete(Unit)
        // coordinateMutation executes on Dispatchers.IO; use wall-clock timeout inside runTest.
        withContext(Dispatchers.Default) {
            withTimeout(5_000) {
                manager.installedPlugins.first { list ->
                    list.singleOrNull()?.code ==
                        "acknowledged new code"
                }
            }
        }
        assertThrows<CancellationException> { waiter.await() }
        assertEquals("acknowledged new code", pluginFile("plugin.js").readText())
        assertEquals("changed icon", File(context.filesDir, "lnreader_icons_cache/scan.source.png").readText())
        assertTrue(manager.installedPlugins.value.single().artifactId != before.artifactId)
    }

    @Test
    fun `cached icon refresh changes the Coil model without changing the file path`() = runTest {
        val manager = createManager()
        advanceUntilIdle()
        val plugin = metadata().toPlugin()
        assertEquals(plugin.assets.iconUrl, manager.getIconUrl(plugin))
        val file = File(context.filesDir, "lnreader_icons_cache/scan.source.png")
        file.writeText("first")
        val first = manager.getIconUrl(plugin)
        file.writeText("second")
        assertTrue(file.setLastModified(file.lastModified() + 10_000))
        val second = manager.getIconUrl(plugin)
        assertTrue(first != second)
        assertEquals(file.toURI().path, java.net.URI(second).path)
        assertEquals(second, manager.getIconUrl(plugin))
    }

    @Test
    fun `same artifact carries identity but icon only change is a distinct accepted transition`() = runTest {
        runtimeAvailable = true
        writePlugin(Json.encodeToString(cache(metadata())))
        val manager = createManager()
        advanceUntilIdle()
        val original = manager.installedPlugins.value.single()
        val transitions = mutableListOf<JsonObject>()
        coEvery { runtime.call("host.activationCommit", any()) } answers {
            transitions += Json.parseToJsonElement(secondArg<String>()).jsonObject
            "null"
        }
        val oldIcon = File(context.filesDir, "lnreader_icons_cache/scan.source.png").readBytes()
        manager.installPluginFromBackup(original.plugin, original.code, null, null, REPOSITORY, oldIcon)
        val same = manager.installedPlugins.value.single()
        assertEquals(original.artifactId, same.artifactId)
        assertEquals(original.artifactId, transitions.last()["artifactId"]?.let { (it as JsonPrimitive).content })
        manager.installPluginFromBackup(
            original.plugin,
            original.code,
            null,
            null,
            REPOSITORY,
            "icon-only-update".toByteArray(),
        )
        val changed = manager.installedPlugins.value.single()
        assertEquals(original.installedVersion, changed.installedVersion)
        assertTrue(changed.artifactId != original.artifactId)
        assertEquals(
            original.artifactId,
            transitions.last()["expectedArtifactId"]?.let {
                (it as JsonPrimitive).content
            },
        )
        assertTrue(transitions.all { "sessionId" !in it && "hostState" !in it })
    }

    @Test
    fun `verified normal attachment mismatch never silently resets an accepted artifact`() = runTest {
        runtimeAvailable = true
        val sidecar = writePlugin(Json.encodeToString(cache(metadata())))
        acceptedReceipts["scan.source"] = "previous-accepted-artifact"
        val originalBytes = sidecar.readBytes()
        coEvery { runtime.call("plugin.load", any()) } answers {
            val args = Json.parseToJsonElement(secondArg<String>()).jsonObject
            if ("artifactId" in args) throw JsRuntimeException("Artifact attachment mismatch", "")
            Json.encodeToString(loadedMetadata)
        }
        val manager = createManager()
        advanceUntilIdle()
        assertFalse(manager.isInitialized.value)
        assertTrue(manager.installedPlugins.value.isEmpty())
        assertTrue(originalBytes.contentEquals(sidecar.readBytes()))
        coVerify(exactly = 0) { runtime.call("host.activationCommit", any()) }
    }

    @Test
    fun `cold available cache keeps uninstalled repository through extension install guards`() = runTest {
        repositoryPreferences = Json.encodeToString(listOf(JsPluginRepository("Configured", REPOSITORY)))
        val listing = metadata(version = "1.2.3").toPlugin().copy(
            url = "https://independent-cdn.invalid/plugin.js",
            assets = JsPluginAssets(iconUrl = "https://independent-cdn.invalid/icon.png"),
            repositoryUrl = REPOSITORY,
        )
        val encoded = JsPluginManager.encodeAvailablePluginCache(listOf(listing))
        val file = writeAvailableCache(encoded)
        val first = createManager()
        advanceUntilIdle()
        assertEquals(listing, first.availableCatalog.value.plugins.single())
        assertTrue(first.availableCatalog.value.refreshedRepositories.isEmpty())

        // A second manager must restore from the file, not from the first manager's resident list.
        val reopened = createManager()
        advanceUntilIdle()
        val cached = reopened.availableCatalog.value.plugins.single()
        assertFalse(reopened.isInstalled(cached.id))
        val extension = cached.toExtension(installed = null, iconUrl = cached.assets.iconUrl)
        assertFalse(extension.isInstalled)
        assertEquals(REPOSITORY, extension.repoUrl)
        assertEquals(listing.sourceId(), extension.sources.single().id)
        // These are the production installJsPlugin guard's two inputs; neither is missing after cold load.
        val pluginId = extension.pkgName.removePrefix(JsPlugin.PKG_PREFIX)
        assertNotNull(reopened.availableCatalog.value.plugins.find { it.id == pluginId })
        assertTrue(extension.repoUrl.isNotBlank())
        reopened.refreshAvailablePlugins(forceRefresh = false)
        assertEquals(REPOSITORY, reopened.availableCatalog.value.plugins.single().repositoryUrl)
        assertEquals(encoded, file.readText())
        coVerify(exactly = 0) { runtime.call(any(), any()) }

        // A cached row must disappear immediately and stay gone even if the old disk cache survives.
        reopened.setRepositoryEnabled(REPOSITORY, false)
        assertTrue(reopened.availableCatalog.value.plugins.isEmpty())
        val disabled = createManager()
        advanceUntilIdle()
        assertTrue(disabled.availableCatalog.value.plugins.isEmpty())
        disabled.removeRepository(REPOSITORY)
        val removed = createManager()
        advanceUntilIdle()
        assertTrue(removed.availableCatalog.value.plugins.isEmpty())
        assertEquals(encoded, file.readText())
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
        val cached = manager.availableCatalog.value.plugins.single()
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
        assertEquals(normalized, manager.availableCatalog.value.plugins.single())
        assertEquals(
            "",
            manager.availableCatalog.value.plugins.single().toExtension(installed = null, iconUrl = "").repoUrl,
        )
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
            assertTrue(manager.availableCatalog.value.plugins.isEmpty())
            assertEquals(body, file.readText())
        }
        coVerify(exactly = 0) { runtime.call(any(), any()) }
    }

    private fun TestScope.createManager(
        storagePreferences: StoragePreferences = mockk {
            every { baseStorageDirectory } returns mockk { every { get() } returns "file:///default" }
        },
    ): JsPluginManager {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).also(scopes::add)
        return JsPluginManager(
            context = context,
            networkHelper = network,
            sourcePreferences = sourcePreferences,
            storageManager = storage,
            storagePreferences = storagePreferences,
            hermesRuntime = runtime,
            appScope = scope,
            scope = scope,
        )
    }

    @Test
    fun `repository requests start together and only successful stores establish orphan status`() = runTest {
        val otherRepository = "https://other.invalid/plugins.json"
        repositoryPreferences = Json.encodeToString(
            listOf(JsPluginRepository("Configured", REPOSITORY), JsPluginRepository("Other", otherRepository)),
        )
        val started = CountDownLatch(2)
        every { network.client } returns OkHttpClient.Builder().addInterceptor { chain ->
            started.countDown()
            check(started.await(5, TimeUnit.SECONDS)) { "Repository requests were serialized" }
            val status = if (chain.request().url.host == "repo.invalid") 200 else 503
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(status).message("Test response").body("[]".toResponseBody()).build()
        }.build()
        val listing = metadata(version = "1.2.3").toPlugin().copy(
            url = "https://repo.invalid/plugin.js",
            assets = JsPluginAssets(iconUrl = "https://repo.invalid/icon.png"),
        )
        coEvery { runtime.call("pluginCatalog.normalize", any()) } returns
            Json.encodeToString(JsPluginCatalogCache(1, listOf(listing)))
        val manager = createManager()
        advanceUntilIdle()

        manager.refreshAvailablePlugins(forceRefresh = true)

        assertEquals(listOf(listing.copy(repositoryUrl = REPOSITORY)), manager.availableCatalog.value.plugins)
        assertEquals(setOf(REPOSITORY), manager.availableCatalog.value.refreshedRepositories)
        assertFalse(manager.isLoading.value)
    }

    private fun legacyAssetName(kind: String, content: String) = "${Hash.sha256(content)}.custom.$kind"

    private fun archived(file: File) = File(root, "old.lnreader_plugins/${file.name}")

    private fun legacyContents(directory: File = legacyDirectory): Map<String, String> =
        directory.walkTopDown().filter { it.isFile }.associate { it.relativeTo(directory).path to it.readText() }

    private fun writePlugin(sidecar: String): File {
        // No metadata can be derived from these bytes; the runtime transport owns inspection.
        pluginFile("plugin.js").writeText("opaque installed source bytes")
        File(context.filesDir, "lnreader_icons_cache").apply { mkdirs() }
            .resolve("scan.source.png").writeText("verified icon bytes")
        return pluginFile("metadata.json").apply { writeText(sidecar) }
    }

    private fun pluginFile(name: String, id: String = "scan.source"): File =
        File(pluginsDirectory, pluginFolderName(id)).apply { mkdirs() }.resolve(name)

    private fun writeLegacyPlugin(sidecar: String, id: String = "scan.source"): File {
        legacyDirectory.mkdirs()
        File(legacyDirectory, "$id.js").writeText("opaque installed source bytes")
        File(context.filesDir, "lnreader_icons_cache").apply { mkdirs() }
            .resolve("$id.png").writeText("verified icon bytes")
        return File(legacyDirectory, "$id.json").apply { writeText(sidecar) }
    }

    private fun writeAvailableCache(body: String): File =
        File(context.cacheDir, "lnreader_plugins_cache/plugin_list_cache.json").apply {
            checkNotNull(parentFile).mkdirs()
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
            assets = JsRuntimeAssets("dist/icon.png"),
        )
    }
}
