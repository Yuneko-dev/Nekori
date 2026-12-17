package eu.kanade.tachiyomi.jsplugin

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPluginAvailableCache
import eu.kanade.tachiyomi.jsplugin.model.JsPluginCatalogCache
import eu.kanade.tachiyomi.jsplugin.model.JsPluginCatalogLocations
import eu.kanade.tachiyomi.jsplugin.model.JsPluginHostFiles
import eu.kanade.tachiyomi.jsplugin.model.JsPluginMetadataCache
import eu.kanade.tachiyomi.jsplugin.model.JsPluginRepository
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeMetadata
import eu.kanade.tachiyomi.jsplugin.model.decodeCanonicalPluginMetadataCache
import eu.kanade.tachiyomi.jsplugin.model.decodeCanonicalRuntimeMetadata
import eu.kanade.tachiyomi.jsplugin.model.validateCanonicalAssetPath
import eu.kanade.tachiyomi.jsplugin.model.validateCanonicalDownloadUrl
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.rateLimitExempt
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import tachiyomi.core.common.storage.createFileWithExactName
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages JavaScript plugins from LNReader-compatible repositories.
 * Handles fetching plugin lists, downloading plugins, caching, and creating JsSource instances.
 */
@SingleIn(AppScope::class)
class JsPluginManager(
    private val context: Context,
    private val networkHelper: NetworkHelper,
    private val sourcePreferences: SourcePreferences,
    private val storageManager: StorageManager,
    private val storagePreferences: StoragePreferences,
    private val hermesRuntime: JsRuntime,
    private val appScope: CoroutineScope,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    @Inject
    constructor(
        context: Context,
        networkHelper: NetworkHelper,
        sourcePreferences: SourcePreferences,
        storageManager: StorageManager,
        storagePreferences: StoragePreferences,
        hermesRuntime: JsRuntime,
        @AppCoroutineScope appScope: CoroutineScope,
    ) : this(
        context = context,
        networkHelper = networkHelper,
        sourcePreferences = sourcePreferences,
        storageManager = storageManager,
        storagePreferences = storagePreferences,
        hermesRuntime = hermesRuntime,
        appScope = appScope,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )
    internal companion object {
        private const val CUSTOM_JS_KIND = "js"
        private const val CUSTOM_CSS_KIND = "css"
        private const val SCAN_CONCURRENCY = 4
        private val CUSTOM_ASSET_FILE = Regex("""^[0-9a-f]{64}\.custom[.-](js|css)$""")

        // A plugin can return a promise that never settles. Only our own deadline is
        // a registration failure; the caller's cancellation must still abort the scan.
        private class RegistrationTimeout : IllegalStateException("Plugin registration timed out")

        private suspend fun <T : Any> registrationCall(
            timeoutMillis: Long = 10_000L,
            block: suspend () -> T,
        ): T = withTimeoutOrNull(timeoutMillis) { block() } ?: throw RegistrationTimeout()

        private val repositoryJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        internal fun normalizeRepositoryUrl(url: String): String = url.trim().trimEnd('/')

        internal fun validateRepositoryUrl(url: String): String {
            val normalized = normalizeRepositoryUrl(url)
            val parsed = normalized.toHttpUrlOrNull()
            require(
                parsed != null && parsed.host.isNotBlank() && parsed.username.isEmpty() && parsed.password.isEmpty(),
            ) {
                "Repository URL must be an absolute HTTP(S) URL without credentials"
            }
            return normalized
        }

        /** Decode only the package-normalized, versioned V3 catalog envelope. */
        internal fun decodeCanonicalCatalog(body: String): List<JsPlugin> =
            validateCanonicalCatalogEnvelope(Json.decodeFromString<JsPluginCatalogCache>(body))

        private fun validateCanonicalCatalogEnvelope(envelope: JsPluginCatalogCache): List<JsPlugin> {
            require(envelope.schemaVersion == 1) { "Unsupported plugin catalog schema" }
            return envelope.items.onEach(::validateCanonicalCatalogPlugin)
        }

        private fun validateCanonicalCatalogPlugin(plugin: JsPlugin) {
            validateCanonicalPlugin(plugin)
            require(plugin.lang.isNotBlank()) { "Missing catalog language" }
            // The API can mark an unresolved site as empty until the installed bundle is inspected.
            plugin.baseUrl.takeIf(String::isNotEmpty)?.let(::validateCanonicalDownloadUrl)
            listOf(plugin.url, plugin.assets.iconUrl).forEach(::validateCanonicalDownloadUrl)
        }

        /** Persist native repository provenance beside, never inside, the canonical catalog. */
        internal fun encodeAvailablePluginCache(plugins: List<JsPlugin>): String {
            val host = buildMap {
                plugins.forEach { plugin ->
                    validateCanonicalCatalogPlugin(plugin)
                    plugin.repositoryUrl?.takeIf(String::isNotBlank)?.let { repository ->
                        validateCanonicalDownloadUrl(repository)
                        put(plugin.id, repository)
                    }
                }
            }
            return Json.encodeToString(JsPluginAvailableCache(JsPluginCatalogCache(1, plugins), host))
        }

        internal fun decodeAvailablePluginCache(body: String): List<JsPlugin> {
            val cached = Json.decodeFromString<JsPluginAvailableCache>(body)
            val plugins = validateCanonicalCatalogEnvelope(cached.catalog)
            val ids = plugins.mapTo(mutableSetOf()) { it.id }
            require(cached.host.keys.all { it in ids }) { "Unknown cached plugin repository association" }
            cached.host.values.forEach(::validateCanonicalDownloadUrl)
            return plugins.map { plugin -> plugin.copy(repositoryUrl = cached.host[plugin.id]) }
        }

        internal fun validateCanonicalPlugin(plugin: JsPlugin) {
            require(plugin.apiVersion == 3) { "Unsupported plugin API version" }
            require(isSafePluginId(plugin.id)) { "Unsafe plugin id" }
            validateCanonicalAssetPath(plugin.id)
            require(plugin.name.isNotBlank() && plugin.version.isNotBlank()) { "Missing plugin identity" }
            require(plugin.defaultContentType in setOf("novel", "image", "mixed", "video")) {
                "Invalid plugin content type"
            }
            require(plugin.contentWarning in 0..3) { "Invalid plugin content warning" }
            listOfNotNull(plugin.url, plugin.assets.iconUrl, plugin.assets.customJSUrl, plugin.assets.customCSSUrl)
                .filter(String::isNotEmpty).forEach(::validateCanonicalDownloadUrl)
        }

        internal fun decodeCanonicalMetadataCache(body: String): JsPluginMetadataCache =
            decodeCanonicalPluginMetadataCache(body)

        internal suspend fun normalizeMetadataCache(runtime: JsRuntime, metadata: JsonElement): JsPluginMetadataCache =
            decodeCanonicalMetadataCache(
                runtime.call(
                    "pluginCatalog.normalizeMetadata",
                    buildJsonObject { put("metadata", metadata) }.toString(),
                ),
            )

        internal suspend fun normalizeCatalog(
            runtime: JsRuntime,
            entries: JsonElement,
            allowEmpty: Boolean,
        ): List<JsPlugin> = decodeCanonicalCatalog(
            runtime.call(
                "pluginCatalog.normalize",
                buildJsonObject {
                    put("entries", entries)
                    put("allowEmpty", allowEmpty)
                }.toString(),
            ),
        )

        internal fun isSafePluginId(pluginId: String): Boolean =
            pluginId.isNotEmpty() &&
                pluginId != "." &&
                pluginId != ".." &&
                pluginId.none { it == '/' || it == '\\' || it == '\u0000' }

        internal fun customAssetFileName(kind: String, content: String): String {
            require(kind == CUSTOM_JS_KIND || kind == CUSTOM_CSS_KIND)
            return "${Hash.sha256(content)}.custom.$kind"
        }

        internal fun isCustomAssetFileName(fileName: String): Boolean = CUSTOM_ASSET_FILE.matches(fileName)

        internal fun deduplicatePlugins(plugins: List<JsPlugin>): List<JsPlugin> {
            return plugins
                .groupBy { it.id }
                .map { (_, duplicates) ->
                    duplicates.reduce { newest, current ->
                        if (compareVersions(current.version, newest.version) > 0) current else newest
                    }
                }
        }

        internal fun isNewerVersion(available: String, installed: String): Boolean =
            compareVersions(available, installed) > 0

        private fun matchesListedVersion(listed: String, actual: String): Boolean {
            if (listed == actual) return true
            // Only plain numeric labels may differ in padding. The update ordering below
            // ignores qualifiers and maps historical text to zero, which is not identity.
            fun numeric(label: String) = label.split('.').all { part ->
                part.toIntOrNull() != null && part.all { it in '0'..'9' }
            }
            return numeric(listed) && numeric(actual) && compareVersions(listed, actual) == 0
        }

        private fun compareVersions(left: String, right: String): Int {
            val leftParts = left.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val rightParts = right.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            repeat(maxOf(leftParts.size, rightParts.size)) { index ->
                val compared = leftParts.getOrElse(index) { 0 }.compareTo(rightParts.getOrElse(index) { 0 })
                if (compared != 0) return compared
            }
            return 0
        }

        /**
         * Combines what the runtime reported about a plugin with the fields only its listing knows.
         *
         * [engine] wins on everything the plugin declares about itself, because that code is what
         * actually runs while a listing is a catalogue entry that can describe a version which was
         * never installed. Where to download the plugin from, its icon, which repository it came
         * from, its language and the local names of its custom assets are not the code's to
         * declare, so those survive from [stored].
         */
        internal fun mergePluginMetadata(engine: JsPlugin, stored: JsPlugin?): JsPlugin {
            stored ?: return engine
            return engine.copy(
                url = stored.url,
                assets = stored.assets,
                lang = stored.lang,
                customCSSFile = stored.customCSSFile,
                customJSFile = stored.customJSFile,
                repositoryUrl = stored.repositoryUrl,
            )
        }
    }

    private val runtimeMetadata = java.util.concurrent.ConcurrentHashMap<String, JsRuntimeMetadata>()
    private val inspectSequence = AtomicLong()

    // Cached predecessor only; the core's protected state verifies it. Never exported/restored.
    private val activationReceipts by lazy {
        context.getSharedPreferences("js_plugin_activation_receipts", Context.MODE_PRIVATE)
    }

    // Plugin repo/list/icon fetches, not a source's own content requests (JsSource routes
    // through JSLibraryProvider's fetch() instead) - not paced by novel-source throttling.
    private val client: OkHttpClient get() = networkHelper.client.rateLimitExempt()
    private val json = repositoryJson

    // Storage directories
    private val pluginsDir: UniFile?
        get() {
            storageManager.getLNReaderPluginsDirectory()?.let { return it }
            // A missing user-selected SAF tree is not an empty installation. Only the
            // unconfigured/default file location may fall back to private storage.
            val base = storagePreferences.baseStorageDirectory.get()
            if (base.startsWith("content:", ignoreCase = true)) return null
            return UniFile.fromFile(File(context.filesDir, "lnreader_plugins").apply { mkdirs() })
        }

    private val cacheDir: File = File(context.cacheDir, "lnreader_plugins_cache")

    // Persistent icon cache — stored in filesDir so Android won't purge it (cacheDir is ephemeral)
    private val iconsCacheDir: File
        get() = File(context.filesDir, "lnreader_icons_cache").apply { mkdirs() }

    // State
    private val _repositories = MutableStateFlow<List<JsPluginRepository>>(emptyList())
    val repositories: StateFlow<List<JsPluginRepository>> = _repositories.asStateFlow()

    // Only a successful live listing can establish that an installed plugin has been orphaned.
    internal data class AvailableCatalog(
        val plugins: List<JsPlugin> = emptyList(),
        val refreshedRepositories: Set<String> = emptySet(),
    ) {
        fun forRepositories(repositories: List<JsPluginRepository>): AvailableCatalog {
            val enabled = repositories.filter { it.enabled }.mapTo(hashSetOf()) { normalizeRepositoryUrl(it.url) }
            val visible = plugins.filter { plugin ->
                val url = plugin.repositoryUrl
                url.isNullOrBlank() || normalizeRepositoryUrl(url) in enabled
            }
            return AvailableCatalog(visible, refreshedRepositories.intersect(enabled))
        }

        fun installCandidate(id: String, repositoryUrl: String, repositories: List<JsPluginRepository>): JsPlugin? {
            val selected = normalizeRepositoryUrl(repositoryUrl)
            if (selected.isBlank() || repositories.none { it.enabled && normalizeRepositoryUrl(it.url) == selected }) {
                return null
            }
            return plugins.find { it.id == id && normalizeRepositoryUrl(it.repositoryUrl.orEmpty()) == selected }
        }
    }

    private val catalogState = MutableStateFlow(AvailableCatalog())
    internal val availableCatalog = catalogState.asStateFlow()
    private val availablePlugins get() = availableCatalog.value.plugins

    private val _installedPlugins = MutableStateFlow<List<InstalledJsPlugin>>(emptyList())
    val installedPlugins: StateFlow<List<InstalledJsPlugin>> = _installedPlugins.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    // True when every installed file has canonical identity; not a Hermes health signal.
    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    // Deliver the list and its completeness together. On retry a partial map must never
    // inherit the previous successful scan's permission to act on missing sources.
    internal data class Registration(val sources: List<CatalogueSource>, val complete: Boolean)
    private val registrationState = MutableStateFlow<Registration?>(null)
    internal val registration = registrationState.asStateFlow()

    private val refreshMutex = Mutex()
    private val repositoryMutex = Mutex()
    private val pluginMutationMutex = Mutex()

    private suspend fun <T> coordinateMutation(action: suspend () -> T): T =
        scope.async(Dispatchers.IO) {
            pluginMutationMutex.withLock { action() }
        }.await()

    private val _jsSources = MutableStateFlow<List<CatalogueSource>>(emptyList())
    val jsSources: StateFlow<List<CatalogueSource>> = _jsSources.asStateFlow()

    init {
        cacheDir.mkdirs()
        loadRepositoriesFromPrefs()
        scope.launch {
            loadInstalledPluginsSuspend()
            loadCachedPluginList()
        }

        storageManager.changes
            .onEach {
                logcat(LogPriority.INFO) { "JsPluginManager: storage changed, reloading plugins" }
                loadInstalledPluginsSuspend()
            }
            .launchIn(scope)
    }

    private fun saveCachedPluginList(plugins: List<JsPlugin>) {
        try {
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            val cacheFile = File(cacheDir, "plugin_list_cache.json")
            cacheFile.parentFile?.mkdirs()
            val jsonString = encodeAvailablePluginCache(plugins)
            cacheFile.writeText(jsonString)
            logcat(LogPriority.DEBUG) { "Saved ${plugins.size} plugins to cache" }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to save plugin list cache" }
        }
    }

    private suspend fun loadCachedPluginList() {
        val startedAt = System.nanoTime()
        try {
            val cacheFile = File(cacheDir, "plugin_list_cache.json")
            if (cacheFile.exists()) {
                val jsonString = cacheFile.readText()
                val plugins = runCatching { decodeAvailablePluginCache(jsonString) }.getOrElse {
                    val cached = json.parseToJsonElement(jsonString)
                    if (cached is JsonObject && "catalog" in cached) {
                        // Native bookkeeping never crosses the package boundary, even if its cache is invalid.
                        decodeAvailablePluginCache(jsonString)
                    } else {
                        runCatching { decodeCanonicalCatalog(jsonString) }.getOrNull()
                            ?: normalizeCatalog(hermesRuntime, cached, allowEmpty = true)
                    }
                }
                // A live refresh can finish while the installed scan or cache decoding is still running.
                catalogState.update { current ->
                    if (current.refreshedRepositories.isEmpty() && current.plugins.isEmpty()) {
                        AvailableCatalog(plugins).forRepositories(_repositories.value)
                    } else {
                        current
                    }
                }
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                logcat(LogPriority.INFO) {
                    "[Startup] JsPluginManager.catalogCache: ${elapsedMs}ms (count=${plugins.size})"
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to load plugin list cache" }
        }
    }

    /**
     * Refresh available plugins from all repositories
     */
    suspend fun refreshAvailablePlugins(forceRefresh: Boolean = false) = refreshMutex.withLock {
        _isLoading.value = true
        try {
            // Load from cache first if not forcing refresh
            if (!forceRefresh && availablePlugins.isNotEmpty()) {
                logcat(LogPriority.DEBUG) { "Using cached plugin list (${availablePlugins.size} plugins)" }
                return@withLock
            }

            val repositories = _repositories.value
            // Like Mihon's store loader, repositories are independent: one slow store must not
            // delay starting every other request. Only successful listings establish orphan status.
            val results = coroutineScope {
                repositories.filter { it.enabled }.map { repo ->
                    async(Dispatchers.IO) {
                        try {
                            val plugins = fetchPluginList(repo.url, allowEmpty = true, forceRefresh = forceRefresh)
                            plugins.forEach { it.repositoryUrl = repo.url }
                            logcat(LogPriority.DEBUG) { "Loaded ${plugins.size} plugins from ${repo.name}" }
                            repo to plugins
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logcat(LogPriority.ERROR, e) { "Failed to fetch plugins from ${repo.name}" }
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            val refreshed = if (forceRefresh) {
                results.mapTo(mutableSetOf()) { normalizeRepositoryUrl(it.first.url) }
            } else {
                emptySet()
            }
            val dedupedPlugins = deduplicatePlugins(results.flatMap { it.second })
            catalogState.update {
                if (repositories != _repositories.value) return@withLock
                AvailableCatalog(dedupedPlugins, refreshed)
            }

            // Save to cache file
            saveCachedPluginList(dedupedPlugins)
        } finally {
            _isLoading.value = false
        }
    }

    /**
     * Fetch plugin list from a repository URL
     */
    private suspend fun fetchPluginList(
        url: String,
        allowEmpty: Boolean,
        forceRefresh: Boolean = false,
    ): List<JsPlugin> = withContext(Dispatchers.IO) {
        val request = if (forceRefresh) GET(url, cache = CacheControl.FORCE_NETWORK) else GET(url)
        val response = client.newCall(request).execute()
        response.use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Repository request failed with HTTP ${resp.code}")
            }
            val body = resp.body.string()
            if (body.isBlank()) {
                throw IllegalStateException("Repository response body is empty")
            }
            normalizeCatalog(hermesRuntime, json.parseToJsonElement(body), allowEmpty)
        }
    }

    /**
     * Install a plugin by downloading and caching its code
     */
    suspend fun installPlugin(
        pluginId: String,
        repositoryUrl: String,
        expected: InstalledJsPlugin?,
        displayedVersion: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        fun selected() = availableCatalog.value.installCandidate(pluginId, repositoryUrl, _repositories.value)
        val plugin = selected() ?: return@withContext false
        if (displayedVersion != null && plugin.version != displayedVersion) return@withContext false
        if (expected != null && !isNewerVersion(plugin.version, expected.installedVersion)) return@withContext false
        // Verification may promote the same live source from the offline cache while downloading.
        val recovering = expected?.takeUnless { it.executionVerified }
            ?.let { getSource(it.plugin.sourceId()) as? JsSource }
            ?.takeIf { it.runtimeKey == pluginId }
        if (getInstalledPlugin(pluginId) !== expected) return@withContext false
        try {
            require(isSafePluginId(plugin.id)) { "Unsafe plugin id: ${plugin.id}" }
            val code = downloadText(plugin.url)
            require(code.isNotBlank()) { "Downloaded plugin code is empty" }
            val engineMetadata = inspectPlugin(code, plugin.id, validateId = true, lang = plugin.lang)
            // Never mix a stale JS response with another release's assets, even on first install.
            if (!matchesListedVersion(plugin.version, engineMetadata.version)) return@withContext false
            val customJS = plugin.assets.customJSUrl?.takeIf(String::isNotBlank)?.let(::downloadText)
            val customCSS = plugin.assets.customCSSUrl?.takeIf(String::isNotBlank)?.let(::downloadText)
            val icon = plugin.assets.iconUrl.takeIf(String::isNotBlank)?.let(::downloadBytes)
            val installed = coordinateMutation {
                check(selected() == plugin) { "Plugin listing changed during download" }
                val current = getInstalledPlugin(pluginId)
                check(
                    current === expected ||
                        (
                            recovering != null && current?.executionVerified == true &&
                                getSource(recovering.id) === recovering
                            ),
                ) { "Plugin installation changed during download" }
                activateCandidate(plugin, code, customJS, customCSS, icon, plugin.repositoryUrl, engineMetadata)
            }
            val langCode = installed.plugin.langCode()
            if (langCode.isNotEmpty()) {
                val currentLangs = sourcePreferences.enabledLanguages.get()
                if (langCode !in currentLangs) {
                    sourcePreferences.enabledLanguages.set(currentLangs + langCode)
                }
            }
            true
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "Failed to install plugin (${e.javaClass.simpleName})" }
            false
        }
    }

    /**
     * Uninstall a plugin
     */
    suspend fun uninstallPlugin(pluginId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            coordinateMutation {
                require(isSafePluginId(pluginId)) { "Unsafe plugin id" }
                val dir = pluginsDir ?: error("Plugin directory unavailable")
                val old = _installedPlugins.value.find { it.plugin.id == pluginId }
                val source = _jsSources.value.filterIsInstance<JsSource>().find { it.runtimeKey == pluginId }
                val remove = suspend {
                    val previousCode = dir.findFile("$pluginId.js")?.readUtf8()
                    val previousMetadata = dir.findFile("$pluginId.json")?.readText()
                    // Core unload owns bounded finalization. Busy/error leaves bytes intact.
                    hermesRuntime.call(
                        "plugin.unload",
                        buildJsonObject {
                            put("id", pluginId)
                            put("key", pluginId)
                        }.toString(),
                    )
                    try {
                        listOf("$pluginId.js", "$pluginId.json").forEach { name ->
                            dir.findFile(name)?.let { check(it.delete()) { "Could not remove plugin artifact" } }
                        }
                    } catch (error: Exception) {
                        val restored = runCatching {
                            restorePluginFileChecked(dir, "$pluginId.js", previousCode)
                            restorePluginFileChecked(dir, "$pluginId.json", previousMetadata)
                        }.isSuccess
                        source?.retire() // terminal core unload already ended its old sessions
                        if (!restored) {
                            _installedPlugins.update { list -> list.filter { it.plugin.id != pluginId } }
                            _isInitialized.value = false
                        }
                        rebuildSources()
                        throw error
                    }
                    source?.retire()
                    _installedPlugins.update { current -> current.filter { it.plugin.id != pluginId } }
                    rebuildSources()
                    runCatching { cleanupCustomAssets(dir, old?.customAssetFiles().orEmpty()) }
                    runCatching { File(iconsCacheDir, "$pluginId.png").takeIf(File::exists)?.delete() }
                }
                if (source != null) source.pauseForActivation(remove) else remove()
            }
            true
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to uninstall plugin $pluginId" }
            false
        }
    }

    /**
     * Check if a plugin has an update available
     */
    fun hasUpdate(installedPlugin: InstalledJsPlugin): Boolean {
        val available = availablePlugins.find { it.id == installedPlugin.plugin.id }
        return available != null && isNewerVersion(available.version, installedPlugin.installedVersion)
    }

    suspend fun findAvailableUpdates(): List<InstalledJsPlugin> {
        registration.first { it != null }
        refreshAvailablePlugins(forceRefresh = true)
        return _installedPlugins.value.filter(::hasUpdate)
    }

    suspend fun installPluginFromBackup(
        plugin: JsPlugin,
        code: String,
        customJs: String?,
        customCss: String?,
        repositoryUrl: String?,
        iconBytes: ByteArray? = null,
    ): BackupPluginInstallResult = withContext(Dispatchers.IO) {
        coordinateMutation {
            require(code.isNotBlank()) { "Plugin code is empty" }
            require(isSafePluginId(plugin.id)) { "Unsafe plugin id: ${plugin.id}" }

            val existing = _installedPlugins.value.find { it.plugin.id == plugin.id }
            if (existing != null && compareVersions(existing.installedVersion, plugin.version) > 0) {
                return@coordinateMutation BackupPluginInstallResult(existing.plugin, installed = false)
            }

            val inspected = inspectPlugin(code, plugin.id, validateId = true, lang = plugin.lang)
            // Archives do not carry icon bytes. Reuse only the verified identical artifact's icon;
            // otherwise fetch the known catalog location or fail before any reset/final write.
            val icon = if (existing?.code == code && existing.plugin.assets.iconUrl == plugin.assets.iconUrl) {
                getCachedIconFile(plugin.id)?.readBytes()?.takeIf { cached ->
                    val oldMetadata = runtimeMetadata[plugin.id]
                    oldMetadata != null && existing.artifactId != null && runCatching {
                        PluginArtifactIdentity.calculate(
                            existing.code,
                            artifactAssets(
                                existing.plugin,
                                oldMetadata,
                                existing.customJS.takeIf { existing.plugin.customJSFile != null },
                                existing.customCSS.takeIf { existing.plugin.customCSSFile != null },
                                cached,
                            ),
                        ) == existing.artifactId && oldMetadata.assets?.icon == inspected.assets?.icon
                    }.getOrDefault(false)
                }
            } else {
                null
            }
            val candidateIcon =
                iconBytes ?: icon ?: plugin.assets.iconUrl.takeIf(String::isNotBlank)?.let(::downloadBytes)
            val installed =
                activateCandidate(plugin, code, customJs, customCss, candidateIcon, repositoryUrl, inspected)
            BackupPluginInstallResult(installed.plugin, installed = true)
        }
    }

    private fun commitBackupPluginFiles(
        dir: UniFile,
        pluginId: String,
        code: String,
        metadata: String,
    ) {
        val suffix = System.nanoTime().toString(16)
        val stagedCode = dir.replaceFile(".$pluginId-$suffix.js.tmp") ?: error("Failed to stage plugin code")
        var stagedMetadata: UniFile? = null
        try {
            val metadataStage =
                dir.replaceFile(".$pluginId-$suffix.json.tmp") ?: error("Failed to stage plugin metadata")
            stagedMetadata = metadataStage
            stagedCode.writeUtf8(code)
            metadataStage.writeText(metadata)
            check(stagedCode.readUtf8() == code && metadataStage.readText() == metadata) {
                "Staged plugin files failed verification"
            }
            dir.replaceFile("$pluginId.js")?.writeUtf8(code) ?: error("Failed to write plugin code")
            dir.replaceFile("$pluginId.json")?.writeText(metadata) ?: error("Failed to write plugin metadata")
        } finally {
            stagedCode.delete()
            stagedMetadata?.delete()
        }
    }

    /** Called only by the host-owned serialized mutation task, never by a screen's cancelled job. */
    private suspend fun activateCandidate(
        catalog: JsPlugin,
        code: String,
        customJs: String?,
        customCss: String?,
        icon: ByteArray?,
        repositoryUrl: String?,
        inspected: JsRuntimeMetadata,
    ): InstalledJsPlugin {
        val artifactId = PluginArtifactIdentity.calculate(
            code,
            artifactAssets(catalog, inspected, customJs, customCss, icon),
        )
        val previous = _installedPlugins.value.find { it.plugin.id == catalog.id }
        val liveSource = _jsSources.value.filterIsInstance<JsSource>().find { it.runtimeKey == catalog.id }
        val apply = suspend {
            activateCandidateFiles(catalog, code, customJs, customCss, icon, repositoryUrl, inspected, artifactId)
        }
        return if (liveSource != null && previous?.artifactId != artifactId) {
            liveSource.pauseForActivation(apply)
        } else {
            apply()
        }
    }

    private suspend fun activateCandidateFiles(
        catalog: JsPlugin,
        code: String,
        customJs: String?,
        customCss: String?,
        icon: ByteArray?,
        repositoryUrl: String?,
        inspected: JsRuntimeMetadata,
        artifactId: String,
    ): InstalledJsPlugin {
        val dir = pluginsDir ?: error("Plugin directory unavailable")
        val previous = _installedPlugins.value.find { it.plugin.id == catalog.id }
        val expected = previous?.artifactId ?: activationReceipts.getString(catalog.id, null)
        val installedMetadata = mergePluginMetadata(inspected.toPlugin(), catalog).copy(
            customJSFile = customJs?.let { customAssetFileName(CUSTOM_JS_KIND, it) },
            customCSSFile = customCss?.let { customAssetFileName(CUSTOM_CSS_KIND, it) },
            repositoryUrl = repositoryUrl,
        )
        val installed = InstalledJsPlugin(
            installedMetadata,
            code,
            inspected.version,
            repositoryUrl.orEmpty(),
            customCss.orEmpty(),
            customJs.orEmpty(),
            artifactId,
        )
        val metadata = json.encodeToString(cacheFor(installedMetadata, inspected))
        val previousCode = dir.findFile("${catalog.id}.js")?.readUtf8()
        val previousMetadata = dir.findFile("${catalog.id}.json")?.readText()
        val iconFile = File(iconsCacheDir, "${catalog.id}.png")
        val previousIcon = iconFile.takeIf(File::isFile)?.readBytes()
        val newAssets = installed.customAssetFiles()
        val previousAssets = previous?.customAssetFiles().orEmpty()
        val stagedIcon = icon?.let { File(iconsCacheDir, ".${catalog.id}-${UUID.randomUUID()}.icon.tmp") }
        var acknowledged = false
        var dispatched = false
        try {
            if (icon != null) {
                checkNotNull(stagedIcon).writeBytes(icon)
                check(stagedIcon.readBytes().contentEquals(icon)) { "Staged icon readback failed" }
            }
            installedMetadata.customJSFile?.let { writeCustomAsset(dir, it, customJs.orEmpty()) }
            installedMetadata.customCSSFile?.let { writeCustomAsset(dir, it, customCss.orEmpty()) }
            commitBackupPluginFiles(dir, catalog.id, code, metadata)
            if (icon == null) {
                if (iconFile.exists()) check(iconFile.delete()) { "Could not remove prior icon" }
            } else {
                iconFile.writeBytes(checkNotNull(stagedIcon).readBytes())
                check(iconFile.readBytes().contentEquals(icon)) { "Icon readback failed" }
            }
            check(dir.findFile("${catalog.id}.js")?.readUtf8() == code) { "Plugin readback failed" }
            check(dir.findFile("${catalog.id}.json")?.readText() == metadata) { "Metadata readback failed" }
            installedMetadata.customJSFile?.let { check(readCustomAsset(dir, it, CUSTOM_JS_KIND) == customJs) }
            installedMetadata.customCSSFile?.let { check(readCustomAsset(dir, it, CUSTOM_CSS_KIND) == customCss) }

            // No timeout/UI-owned cancellation here. The shared core performs bounded retirement,
            // discards a rejected reset delta and publishes synchronously after actual native ack.
            dispatched = true
            val result = hermesRuntime.call(
                "host.activationCommit",
                buildJsonObject {
                    put("id", catalog.id)
                    put("key", catalog.id)
                    put("code", code)
                    put("artifactId", artifactId)
                    put(
                        "expectedArtifactId",
                        expected?.let { kotlinx.serialization.json.JsonPrimitive(it) }
                            ?: kotlinx.serialization.json.JsonNull,
                    )
                    put("transitionId", UUID.randomUUID().toString())
                    installedMetadata.lang.takeIf(String::isNotEmpty)?.let { put("language", it) }
                }.toString(),
            )
            check(result == "null") { "Invalid activation acknowledgement" }
            acknowledged = true
            // This is only a predecessor cache. A future normal verified load also checks the
            // actual bytes against protected core state and can repair this cache without reset.
            if (!activationReceipts.edit().putString(catalog.id, artifactId).commit()) {
                logcat(LogPriority.WARN) { "Could not cache plugin activation receipt" }
            }
            runtimeMetadata[catalog.id] = inspected
            _installedPlugins.update { current -> current.filter { it.plugin.id != catalog.id } + installed }
            rebuildSources()
            runCatching { cleanupCustomAssets(dir, previousAssets - newAssets) }.onFailure {
                logcat(LogPriority.WARN) { "Activated plugin asset cleanup needs retry" }
            }
            return installed
        } catch (error: Exception) {
            if (!acknowledged && (!dispatched || error is JsRuntimeException)) {
                // A core rejection is pre-ack by contract. Never run this from a cancelled UI
                // waiter; coordinateMutation retains the actual transition owner until settlement.
                val restored = runCatching {
                    restorePluginFileChecked(dir, "${catalog.id}.js", previousCode)
                    restorePluginFileChecked(dir, "${catalog.id}.json", previousMetadata)
                    if (previousIcon == null) {
                        if (iconFile.exists()) check(iconFile.delete())
                    } else {
                        iconFile.writeBytes(previousIcon)
                        check(iconFile.readBytes().contentEquals(previousIcon))
                    }
                }.isSuccess
                if (!restored) {
                    _jsSources.value.filterIsInstance<JsSource>().filter {
                        it.runtimeKey == catalog.id
                    }.forEach { it.retire() }
                    _installedPlugins.update { current -> current.filter { it.plugin.id != catalog.id } }
                    _isInitialized.value = false
                    rebuildSources()
                }
                cleanupCustomAssets(dir, newAssets - previousAssets)
            } else if (!acknowledged) {
                // Transport loss/cancellation after dispatch is uncertain, not a pre-ack
                // rejection. Do not overwrite possibly accepted files or reset authority.
                _jsSources.value.filterIsInstance<JsSource>().filter {
                    it.runtimeKey == catalog.id
                }.forEach { it.retire() }
                _installedPlugins.update { current -> current.filter { it.plugin.id != catalog.id } }
                _isInitialized.value = false
                rebuildSources()
            }
            throw error
        } finally {
            stagedIcon?.let { runCatching { it.delete() } }
        }
    }

    private fun requiresIcon(plugin: JsPlugin, metadata: JsRuntimeMetadata): Boolean =
        metadata.assets?.icon != null || plugin.assets.iconUrl.isNotBlank()

    private fun artifactAssets(
        plugin: JsPlugin,
        metadata: JsRuntimeMetadata,
        js: String?,
        css: String?,
        icon: ByteArray?,
    ): List<PluginArtifactIdentity.Asset> {
        require(!requiresIcon(plugin, metadata) || (icon != null && icon.isNotEmpty())) {
            "Declared icon bytes are unavailable"
        }
        require((metadata.assets?.customJS == null && plugin.assets.customJSUrl.isNullOrBlank()) || js != null) {
            "Declared JavaScript asset is unavailable"
        }
        require((metadata.assets?.customCSS == null && plugin.assets.customCSSUrl.isNullOrBlank()) || css != null) {
            "Declared CSS asset is unavailable"
        }
        return listOf(
            PluginArtifactIdentity.Asset("icon", metadata.assets?.icon, icon),
            PluginArtifactIdentity.Asset("customJS", metadata.assets?.customJS, js?.toByteArray(Charsets.UTF_8)),
            PluginArtifactIdentity.Asset("customCSS", metadata.assets?.customCSS, css?.toByteArray(Charsets.UTF_8)),
        )
    }

    /** Recover a single offline-registered source without changing global registration barriers. */
    internal suspend fun verifyInstalledExecution(source: JsSource) =
        coordinateMutation {
            // An update or another waiter may have completed while this recovery was queued.
            check(source.isActive && _jsSources.value.any { it is JsSource && it.sourceEpoch == source.sourceEpoch }) {
                "Plugin source was replaced"
            }
            val installed = checkNotNull(getInstalledPlugin(source.runtimeKey))
            if (installed.executionVerified) return@coordinateMutation
            val dir = pluginsDir ?: error("Plugin directory unavailable")
            val file = dir.findFile("${installed.plugin.id}.js") ?: error("Installed plugin is unavailable")
            check(file.readUtf8() == installed.code) { "Plugin changed; refresh installed sources" }
            val metadata = inspectPlugin(installed.code, installed.plugin.id, true, installed.plugin.lang)
            check(metadata.toPlugin().sourceId() == installed.plugin.sourceId()) {
                "Plugin identity changed; refresh installed sources"
            }
            val js = installed.plugin.customJSFile?.let { readCustomAsset(dir, it, CUSTOM_JS_KIND) }
            val css = installed.plugin.customCSSFile?.let { readCustomAsset(dir, it, CUSTOM_CSS_KIND) }
            check(js.orEmpty() == installed.customJS && css.orEmpty() == installed.customCSS) {
                "Plugin assets changed"
            }
            val cached = readInstalledIcon(installed.plugin.id)
            // Repair only on demand. A catalog icon cannot become accepted bytes until the
            // full artifact has passed exactly the same checks as a normal registration.
            val icon = cached ?: installed.plugin.assets.iconUrl.takeIf(String::isNotBlank)?.let(::downloadBytes)
            val attached = attachVerifiedArtifact(installed.plugin, metadata, installed.code, js, css, icon, file)
            if (cached == null && icon != null) {
                runCatching { File(iconsCacheDir, "${installed.plugin.id}.png").writeBytes(icon) }
                    .onFailure { logcat(LogPriority.WARN) { "Could not cache verified plugin icon" } }
            }
            // Publish both sides before releasing the mutation lock. Otherwise rebuilding an
            // unrelated plugin compares this live session against a stale, unverified record.
            val verified = installed.copy(artifactId = attached.first, executionVerified = true)
            source.confirmExecution(attached.first)
            _installedPlugins.update { plugins -> plugins.map { if (it === installed) verified else it } }
        }

    private suspend fun attachVerifiedArtifact(
        plugin: JsPlugin,
        metadata: JsRuntimeMetadata,
        code: String,
        js: String?,
        css: String?,
        icon: ByteArray?,
        file: UniFile,
    ): Pair<String, JsRuntimeMetadata> {
        val fingerprint = PluginArtifactIdentity.calculate(code, artifactAssets(plugin, metadata, js, css, icon))
        val attached = try {
            loadPluginMetadata(plugin.id, code, plugin.id, lang = plugin.lang, artifactId = fingerprint)
        } catch (error: JsRuntimeException) {
            if (activationReceipts.getString(plugin.id, null) != null) throw error
            // Initial adoption only: expected=null cannot overwrite any protected accepted
            // identity. A changed/mismatched accepted artifact is never reset by registration.
            check(file.readUtf8() == code) { "Plugin changed during registration" }
            val payload = buildJsonObject {
                put("id", plugin.id)
                put("key", plugin.id)
                put("code", code)
                put("artifactId", fingerprint)
                put("expectedArtifactId", kotlinx.serialization.json.JsonNull)
                put("transitionId", UUID.randomUUID().toString())
                plugin.lang.takeIf(String::isNotEmpty)?.let { put("language", it) }
            }.toString()
            val result = registrationCall { hermesRuntime.call("host.activationCommit", payload) }
            check(result == "null") { "Invalid initial artifact acknowledgement" }
            metadata
        }
        if (activationReceipts.getString(plugin.id, null) != fingerprint &&
            !activationReceipts.edit().putString(plugin.id, fingerprint).commit()
        ) {
            logcat(LogPriority.WARN) { "Could not cache verified plugin predecessor" }
        }
        return fingerprint to attached
    }

    private fun restorePluginFileChecked(dir: UniFile, name: String, content: String?) {
        if (content == null) {
            dir.findFile(name)?.let { check(it.delete()) { "Plugin rollback failed" } }
        } else {
            checkNotNull(dir.replaceFile(name)).writeUtf8(content)
            check(dir.findFile(name)?.readUtf8() == content) { "Plugin rollback readback failed" }
        }
    }

    /**
     * Reports what [code] says about itself, without disturbing an already installed copy.
     *
     * Runs under a throwaway runtime key, so inspecting a candidate cannot replace the context a
     * running source is working with, and an install that fails afterwards leaves that context as
     * it was.
     */
    suspend fun inspectBackupPlugin(code: String, fallbackId: String): JsPlugin {
        return inspectPlugin(code, fallbackId, validateId = false).toPlugin()
    }

    private suspend fun inspectPlugin(
        code: String,
        pluginId: String,
        validateId: Boolean,
        lang: String? = null,
    ): JsRuntimeMetadata {
        val runtimeKey = "inspect:$pluginId:${inspectSequence.incrementAndGet()}"
        return try {
            loadPluginMetadata(pluginId, code, runtimeKey, validateId, lang)
        } finally {
            val unloadPayload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
            }
            withContext(NonCancellable) {
                withTimeoutOrNull(2_000L) {
                    runCatching { hermesRuntime.call("plugin.unload", json.encodeToString(unloadPayload)) }
                }
            }
        }
    }

    /** Loads [code] into the runtime under [runtimeKey] and returns what it reports about itself. */
    private suspend fun loadPluginMetadata(
        pluginId: String,
        code: String,
        runtimeKey: String,
        validateId: Boolean = true,
        lang: String? = null,
        artifactId: String? = null,
    ): JsRuntimeMetadata {
        val payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("code", code)
            put("validateId", validateId)
            artifactId?.let { put("artifactId", it) }
            lang?.takeIf(String::isNotEmpty)?.let { put("language", it) }
        }
        val metadata = decodeCanonicalRuntimeMetadata(
            registrationCall { hermesRuntime.call("plugin.load", json.encodeToString(payload)) },
        )
        if (validateId) require(metadata.id == pluginId) { "Plugin id does not match the requested file" }
        validateCanonicalPlugin(metadata.toPlugin())
        if (runtimeKey == pluginId) runtimeMetadata[metadata.id] = metadata
        return metadata
    }

    /**
     * Update a plugin to the latest version
     */
    suspend fun updatePlugin(installedPlugin: InstalledJsPlugin): Boolean {
        return installPlugin(installedPlugin.plugin.id, installedPlugin.repositoryUrl, installedPlugin)
    }

    /**
     * Add a new repository
     */
    suspend fun addRepository(url: String): Result<Unit> {
        return try {
            val normalizedUrl = validateRepositoryUrl(url)
            repositoryMutex.withLock {
                require(_repositories.value.none { it.url == normalizedUrl }) {
                    "Repository already exists"
                }
                fetchPluginList(normalizedUrl, allowEmpty = false)
                val name = JsPluginRepository.nameFromUrl(normalizedUrl)
                logcat(LogPriority.INFO) {
                    "JsPluginManager: adding new repo — name='$name', url='$normalizedUrl'"
                }
                _repositories.update { current ->
                    require(current.none { it.url == normalizedUrl }) {
                        "Repository already exists"
                    }
                    current + JsPluginRepository(name, normalizedUrl)
                }
                saveRepositories()
            }
            scope.launch { refreshAvailablePlugins(forceRefresh = true) }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to add JS plugin repository '$url'" }
            Result.failure(e)
        }
    }

    suspend fun restoreRepositories(repositories: List<JsPluginRepository>) {
        if (repositories.isEmpty()) return
        val restored = repositories
            .map { it.copy(url = normalizeRepositoryUrl(it.url)) }
            .filter { it.url.isNotBlank() }
            .distinctBy { it.url }
        _repositories.update { current ->
            val restoredUrls = restored.mapTo(mutableSetOf()) { it.url }
            current.filterNot { normalizeRepositoryUrl(it.url) in restoredUrls } + restored
        }
        saveRepositories()
        refreshAvailablePlugins(forceRefresh = true)
    }

    /**
     * Remove a repository
     */
    fun removeRepository(url: String) {
        _repositories.update { current ->
            current.filter { it.url != url }
        }
        saveRepositories()
    }

    /**
     * Toggle repository enabled state
     */
    fun setRepositoryEnabled(url: String, enabled: Boolean) {
        _repositories.update { current ->
            current.map {
                if (it.url == url) it.copy(enabled = enabled) else it
            }
        }
        saveRepositories()
    }

    /**
     * Get all JS sources as CatalogueSources
     */
    fun getSources(): List<CatalogueSource> = _jsSources.value

    /**
     * Get a specific source by ID
     */
    fun getSource(sourceId: Long): CatalogueSource? {
        return _jsSources.value.find { it.id == sourceId }
    }

    fun contentWarningForSource(sourceId: Long?): Int? {
        return sourceId?.let { id ->
            _installedPlugins.value.firstOrNull { it.plugin.sourceId() == id }?.plugin?.contentWarning
        }
    }

    fun iconUrlForSource(sourceId: Long): String? {
        return _installedPlugins.value.firstOrNull { it.plugin.sourceId() == sourceId }?.plugin?.assets?.iconUrl
    }

    // Private helpers

    private sealed interface PreloadedPlugin {
        val fileId: String
        val readNs: Long

        data class Ready(
            override val fileId: String,
            val file: UniFile,
            val code: String,
            val rawCache: String?,
            val canonical: JsPluginMetadataCache?,
            val icon: ByteArray?,
            override val readNs: Long,
        ) : PreloadedPlugin

        data class Failed(
            override val fileId: String,
            val error: Exception,
            override val readNs: Long,
        ) : PreloadedPlugin
    }

    private data class PluginScanOutcome(
        val fileId: String,
        val installed: InstalledJsPlugin?,
        val unavailable: Boolean,
        val readNs: Long,
        val inspectNs: Long,
        val attachNs: Long,
        val totalMs: Long,
    )

    private suspend fun loadInstalledPluginsSuspend() {
        pluginMutationMutex.withLock {
            val scanStartNs = System.nanoTime()
            var dirListMs = 0L
            var rnStartMs = 0L
            var preloadAndRnMs = 0L
            var pluginsMs = 0L
            var readIoNs = 0L
            var inspectNs = 0L
            var attachNs = 0L
            var rebuildMs = 0L
            var slowestPluginId = "none"
            var slowestPluginMs = 0L
            var loadedCount = 0
            var verifiedCount = 0
            val unavailable = linkedSetOf<String>()
            var completed = false
            try {
                val dirStartNs = System.nanoTime()
                val dir = pluginsDir ?: run {
                    unavailable += "storage"
                    return@withLock
                }
                val files = dir.listFiles()?.toList() ?: run {
                    unavailable += "storage"
                    return@withLock
                }
                dirListMs = (System.nanoTime() - dirStartNs) / 1_000_000
                val filesByName = files.mapNotNull { file -> file.name?.let { it to file } }.toMap()
                val jsFiles = files.filter {
                    it.name?.endsWith(".js") == true && !isCustomAssetFileName(it.name.orEmpty())
                }
                val previousInstalledById = _installedPlugins.value.associateBy { it.plugin.id }

                val plugins = if (jsFiles.isEmpty()) {
                    emptyList()
                } else {
                    val preloadStartNs = System.nanoTime()
                    val ioSemaphore = Semaphore(SCAN_CONCURRENCY)
                    val (runtimeAvailable, preloaded) = coroutineScope {
                        val runtimeStartJob = async {
                            val rnStartNs = System.nanoTime()
                            val ok = runCatching { registrationCall(20_000L) { hermesRuntime.start() } }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    logcat(LogPriority.ERROR, it) {
                                        "JS runtime unavailable; canonical cache fallback only"
                                    }
                                }
                                .isSuccess
                            rnStartMs = (System.nanoTime() - rnStartNs) / 1_000_000
                            ok
                        }
                        val preloadedJobs = jsFiles.mapNotNull { file ->
                            val fileId = file.name?.substringBeforeLast(".") ?: return@mapNotNull null
                            async {
                                ioSemaphore.withPermit {
                                    currentCoroutineContext().ensureActive()
                                    val readStartNs = System.nanoTime()
                                    try {
                                        require(isSafePluginId(fileId)) { "Unsafe plugin filename" }
                                        val code = file.readUtf8()
                                        require(code.isNotBlank()) { "Plugin code is empty" }
                                        val sidecar = filesByName["$fileId.json"]
                                            ?: filesByName["$fileId.json.previous"]
                                        val rawCache = sidecar?.readText()
                                        // Old bytes are interpreted only by the API and retained until conversion succeeds.
                                        val canonical = rawCache?.let {
                                            runCatching { decodeCanonicalMetadataCache(it) }.getOrNull()
                                        }
                                        val icon = readInstalledIcon(fileId)
                                        PreloadedPlugin.Ready(
                                            fileId = fileId,
                                            file = file,
                                            code = code,
                                            rawCache = rawCache,
                                            canonical = canonical,
                                            icon = icon,
                                            readNs = System.nanoTime() - readStartNs,
                                        )
                                    } catch (error: Exception) {
                                        if (error is CancellationException) throw error
                                        PreloadedPlugin.Failed(
                                            fileId = fileId,
                                            error = error,
                                            readNs = System.nanoTime() - readStartNs,
                                        )
                                    }
                                }
                            }
                        }
                        runtimeStartJob.await() to preloadedJobs.awaitAll()
                    }
                    preloadAndRnMs = (System.nanoTime() - preloadStartNs) / 1_000_000

                    val pluginsStartNs = System.nanoTime()
                    val verifySemaphore = Semaphore(SCAN_CONCURRENCY)
                    val outcomes = coroutineScope {
                        preloaded.map { item ->
                            async {
                                verifySemaphore.withPermit {
                                    currentCoroutineContext().ensureActive()
                                    val pluginStartNs = System.nanoTime()
                                    var pluginInspectNs = 0L
                                    var pluginAttachNs = 0L
                                    var isUnavailable = false
                                    val fileId = item.fileId
                                    val installed = try {
                                        when (item) {
                                            is PreloadedPlugin.Failed -> throw item.error
                                            is PreloadedPlugin.Ready -> {
                                                val cache = item.canonical ?: item.rawCache?.let { raw ->
                                                    if (runtimeAvailable) {
                                                        runCatching { registrationCall { normalizeMetadataCache(raw) } }
                                                            .onFailure {
                                                                if (it is CancellationException) throw it
                                                                logcat(LogPriority.WARN) {
                                                                    "Could not normalize plugin cache '$fileId' " +
                                                                        "(${it.javaClass.simpleName})"
                                                                }
                                                            }
                                                            .getOrNull()
                                                    } else {
                                                        null
                                                    }
                                                }
                                                require(cache == null || cache.metadata.id == fileId) {
                                                    "Plugin cache id does not match file"
                                                }
                                                val stored = cache?.toPlugin()
                                                val inspectStartNs = System.nanoTime()
                                                val engine = if (runtimeAvailable) {
                                                    runCatching {
                                                        inspectPlugin(
                                                            item.code,
                                                            fileId,
                                                            validateId = true,
                                                            lang = stored?.lang,
                                                        )
                                                    }.onFailure {
                                                        if (it is CancellationException) throw it
                                                        logcat(LogPriority.WARN, it) {
                                                            "Runtime could not load '$fileId'"
                                                        }
                                                    }.getOrNull()
                                                } else {
                                                    null
                                                }
                                                pluginInspectNs = System.nanoTime() - inspectStartNs
                                                var plugin = engine?.let { mergePluginMetadata(it.toPlugin(), stored) }
                                                    ?: stored
                                                if (plugin == null) {
                                                    // A filename identifies pending work, never a fabricated source/name/language.
                                                    isUnavailable = true
                                                    previousInstalledById[fileId]
                                                } else {
                                                    val (cssFile, css) = loadCustomAsset(
                                                        dir,
                                                        plugin.customCSSFile,
                                                        CUSTOM_CSS_KIND,
                                                        plugin.assets.customCSSUrl,
                                                        filesByName,
                                                    )
                                                    val (jsFile, js) = loadCustomAsset(
                                                        dir,
                                                        plugin.customJSFile,
                                                        CUSTOM_JS_KIND,
                                                        plugin.assets.customJSUrl,
                                                        filesByName,
                                                    )
                                                    plugin = plugin.copy(customCSSFile = cssFile, customJSFile = jsFile)
                                                    val effectiveMetadata = engine ?: cache?.metadata
                                                        ?: error("Canonical metadata unavailable")
                                                    // The icon is optional for discovery, but part of artifact identity.
                                                    // Never fetch it on the startup path, hash substitute bytes or bypass verification.
                                                    val icon = if (engine != null) item.icon else null
                                                    val attachStartNs = System.nanoTime()
                                                    val attachment = if (engine != null &&
                                                        (icon != null || !requiresIcon(plugin, engine))
                                                    ) {
                                                        try {
                                                            attachVerifiedArtifact(
                                                                plugin,
                                                                effectiveMetadata,
                                                                item.code,
                                                                js.takeIf { jsFile != null },
                                                                css.takeIf { cssFile != null },
                                                                icon,
                                                                item.file,
                                                            )
                                                        } catch (_: RegistrationTimeout) {
                                                            logcat(LogPriority.WARN) {
                                                                "Plugin '$fileId' activation timed out; verify on use"
                                                            }
                                                            null
                                                        }
                                                    } else {
                                                        null
                                                    }
                                                    pluginAttachNs = System.nanoTime() - attachStartNs
                                                    val artifact = attachment?.first
                                                    val canonicalCache = cacheFor(
                                                        plugin,
                                                        attachment?.second ?: effectiveMetadata,
                                                    )
                                                    if (attachment != null && canonicalCache != item.canonical &&
                                                        (item.rawCache == null || cache != null)
                                                    ) {
                                                        try {
                                                            persistScannedMetadata(
                                                                dir,
                                                                "$fileId.json",
                                                                json.encodeToString(canonicalCache),
                                                            )
                                                        } catch (error: Exception) {
                                                            if (error is CancellationException) throw error
                                                            isUnavailable = true
                                                            logcat(LogPriority.WARN, error) {
                                                                "Keeping previous metadata for '$fileId'"
                                                            }
                                                        }
                                                    }
                                                    runtimeMetadata[plugin.id] = canonicalCache.metadata
                                                    val pluginElapsedMs =
                                                        (item.readNs + (System.nanoTime() - pluginStartNs)) / 1_000_000
                                                    if (pluginElapsedMs >= 50L) {
                                                        logcat(LogPriority.DEBUG) {
                                                            "[Startup] JsPluginManager.plugin '$fileId': " +
                                                                "${pluginElapsedMs}ms (verified=${attachment != null})"
                                                        }
                                                    }
                                                    InstalledJsPlugin(
                                                        plugin,
                                                        item.code,
                                                        plugin.version,
                                                        plugin.repositoryUrl.orEmpty(),
                                                        css,
                                                        js,
                                                        artifact,
                                                        executionVerified = attachment != null,
                                                    )
                                                }
                                            }
                                        }
                                    } catch (error: Exception) {
                                        if (error is CancellationException) throw error
                                        isUnavailable = true
                                        logcat(LogPriority.ERROR, error) {
                                            "Plugin '$fileId' temporarily unavailable"
                                        }
                                        if (runtimeAvailable) null else previousInstalledById[fileId]
                                    }
                                    val elapsedMs = (item.readNs + (System.nanoTime() - pluginStartNs)) / 1_000_000
                                    PluginScanOutcome(
                                        fileId = fileId,
                                        installed = installed,
                                        unavailable = isUnavailable,
                                        readNs = item.readNs,
                                        inspectNs = pluginInspectNs,
                                        attachNs = pluginAttachNs,
                                        totalMs = elapsedMs,
                                    )
                                }
                            }
                        }.awaitAll()
                    }
                    pluginsMs = (System.nanoTime() - pluginsStartNs) / 1_000_000
                    outcomes.forEach { outcome ->
                        if (outcome.unavailable) unavailable += outcome.fileId
                        readIoNs += outcome.readNs
                        inspectNs += outcome.inspectNs
                        attachNs += outcome.attachNs
                        if (outcome.totalMs >= slowestPluginMs) {
                            slowestPluginMs = outcome.totalMs
                            slowestPluginId = outcome.fileId
                        }
                    }
                    outcomes.mapNotNull { it.installed }
                }

                loadedCount = plugins.size
                verifiedCount = plugins.count { it.executionVerified }
                currentCoroutineContext().ensureActive()
                _isInitialized.value = false
                _installedPlugins.value = plugins
                val rebuildStartNs = System.nanoTime()
                rebuildSources(unavailable)
                rebuildMs = (System.nanoTime() - rebuildStartNs) / 1_000_000
                completed = true
                if (unavailable.isEmpty() && plugins.all { it.executionVerified }) {
                    cleanupCustomAssets(dir, existingFiles = files)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                unavailable += "storage"
                logcat(LogPriority.ERROR, error) { "Plugin registration scan failed" }
            } finally {
                // Missing canonical identity is an incomplete registration scan, not an uninstall.
                currentCoroutineContext().ensureActive()
                _isInitialized.value = completed && unavailable.isEmpty()
                registrationState.value = Registration(_jsSources.value, _isInitialized.value)
                val totalScanMs = (System.nanoTime() - scanStartNs) / 1_000_000
                logcat(LogPriority.INFO) {
                    "[Startup] JsPluginManager.scan: total=${totalScanMs}ms " +
                        "(dirList=${dirListMs}ms, preload+rn=${preloadAndRnMs}ms [rnStart=${rnStartMs}ms], " +
                        "verify=${pluginsMs}ms [readSum=${readIoNs / 1_000_000}ms, " +
                        "inspectSum=${inspectNs / 1_000_000}ms, attachSum=${attachNs / 1_000_000}ms], " +
                        "rebuild=${rebuildMs}ms, count=$loadedCount, verified=$verifiedCount, " +
                        "unavailable=${unavailable.size}, slowest=$slowestPluginId:${slowestPluginMs}ms)"
                }
                if (unavailable.isNotEmpty()) {
                    logcat(LogPriority.WARN) { "Plugin registration pending: ${unavailable.joinToString()}" }
                }
            }
        }
    }

    private fun readInstalledIcon(id: String): ByteArray? = try {
        getCachedIconFile(id)?.readBytes()?.takeIf { it.isNotEmpty() }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        logcat(LogPriority.WARN) { "Plugin icon unavailable for '$id'" }
        null
    }

    /** Verify a staged sidecar before moving the old one. Retain the backup on provider failure. */
    private fun persistScannedMetadata(dir: UniFile, name: String, contents: String) {
        val previousName = "$name.previous"
        val old = dir.findFile(name)
        val stage = checkNotNull(dir.createExactFile(".${UUID.randomUUID()}.tmp"))
        var published = false
        var movedOld = false
        try {
            stage.writeText(contents)
            check(stage.readText() == contents) { "Plugin metadata staging failed" }
            if (old != null) {
                check(dir.findFile(previousName) == null && old.renameTo(previousName))
                movedOld = true
            }
            check(stage.renameTo(name)) { "Could not publish plugin metadata" }
            published = true
            check(dir.findFile(name)?.readText() == contents) { "Plugin metadata readback failed" }
            dir.findFile(previousName)?.delete()
        } finally {
            if (!published) {
                if (movedOld && dir.findFile(name) == null) dir.findFile(previousName)?.renameTo(name)
                stage.delete()
            }
        }
    }

    private fun JsPluginMetadataCache.toPlugin(): JsPlugin = metadata.toPlugin().copy(
        url = catalog?.url.orEmpty(),
        assets = catalog?.assets ?: eu.kanade.tachiyomi.jsplugin.model.JsPluginAssets(),
        customCSSFile = host.customCSSFile,
        customJSFile = host.customJSFile,
        repositoryUrl = host.repositoryUrl,
    )

    private fun cacheFor(plugin: JsPlugin, current: JsRuntimeMetadata? = null): JsPluginMetadataCache {
        val metadata = current ?: runtimeMetadata[plugin.id]?.takeIf {
            it.version == plugin.version && it.name == plugin.name && it.baseUrl == plugin.baseUrl
        } ?: error("Canonical plugin metadata is unavailable")
        return JsPluginMetadataCache(
            schemaVersion = 1,
            metadata = metadata.copy(lang = plugin.lang),
            catalog = JsPluginCatalogLocations(plugin.url, plugin.assets),
            host = JsPluginHostFiles(plugin.customJSFile, plugin.customCSSFile, plugin.repositoryUrl),
        )
    }

    private suspend fun normalizeMetadataCache(raw: String): JsPluginMetadataCache =
        normalizeMetadataCache(hermesRuntime, json.parseToJsonElement(raw))

    /** Backup catalog bytes use the same portable normalizer as installed sidecars. */
    suspend fun normalizeBackupPlugins(raw: String): List<JsPlugin> {
        val entries = json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonArray
            ?: throw IllegalArgumentException("Plugin backup must be an array")
        return entries.map { normalizeMetadataCache(it.toString()).toPlugin() }
    }

    private fun rebuildSources(unavailable: MutableSet<String>? = null) {
        val oldSources = _jsSources.value.filterIsInstance<JsSource>()
        val oldById = oldSources.associateBy { it.id }
        // Rebuilds fire on every storage change; recreating untouched sources kills their in-flight calls.
        val sources = _installedPlugins.value.mapNotNull { installedPlugin ->
            try {
                val existing = oldById[installedPlugin.plugin.sourceId()]
                if (existing != null && existing.isActive && existing.isSamePlugin(installedPlugin)) {
                    existing
                } else {
                    JsSource(
                        installedPlugin = installedPlugin,
                        hermesRuntime = hermesRuntime,
                        applicationScope = appScope,
                        domainForwarding = networkHelper.domainForwarding,
                        context = context,
                        verifyExecution = { verifyInstalledExecution(it) },
                    )
                }
            } catch (error: Exception) {
                if (error is CancellationException || unavailable == null) throw error
                unavailable += installedPlugin.plugin.id
                logcat(LogPriority.ERROR, error) { "Could not register source '${installedPlugin.plugin.id}'" }
                null
            }
        }
        logcat(LogPriority.INFO) {
            "JsPluginManager: rebuildSources() - emitting ${sources.size} sources to jsSources StateFlow"
        }
        oldSources.filter { old -> sources.none { it === old } }.forEach { it.retire() }
        _jsSources.value = sources
        // Installs and removals outside a scan retain the last completeness verdict.
        if (unavailable == null && registrationState.value != null) {
            registrationState.value = Registration(sources, _isInitialized.value)
        }
        sources.forEach { source ->
            scope.launch {
                runCatching { source.applyPendingPluginSettings() }.onFailure {
                    logcat(LogPriority.WARN) { "Pending plugin settings remain available for explicit retry" }
                }
            }
        }
        logcat(LogPriority.INFO) {
            "JsPluginManager: rebuildSources() - _jsSources.value updated, new count: ${_jsSources.value.size}"
        }

        // Release the contexts of plugins that are gone, not of instances that were merely replaced.
        // A replacement claims the same runtime key, so unloading the instance it replaced would
        // tear down the context the new one has just taken over.
        val liveKeys = sources.mapTo(mutableSetOf()) { it.runtimeKey }
        val removed = oldSources.filterNot { it.runtimeKey in liveKeys }
        if (removed.isNotEmpty()) {
            scope.launch {
                pluginMutationMutex.withLock {
                    removed.forEach { source ->
                        // Recheck inside the coordinator: a new install may have reclaimed the
                        // stable key since this cleanup was enqueued. Never unload its replacement.
                        if (_jsSources.value.filterIsInstance<JsSource>().none { it.runtimeKey == source.runtimeKey }) {
                            withTimeoutOrNull(2_000L) { runCatching { source.releaseRuntime() } }
                        }
                    }
                }
            }
        }
    }

    /**
     * Load repositories from SharedPreferences.
     */
    private fun loadRepositoriesFromPrefs() {
        try {
            val json2 = sourcePreferences.jsRepositoriesBackup.get()
            if (json2.isNotBlank()) {
                val repos = json.decodeFromString<List<JsPluginRepository>>(json2)
                _repositories.value = repos.distinctBy { it.url }
                logcat(LogPriority.INFO) { "Loaded ${repos.size} repositories from SharedPreferences backup" }
            } else {
                logcat(LogPriority.DEBUG) { "No SharedPreferences repos backup found" }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to load repositories from SharedPreferences" }
        }
    }

    private fun saveRepositories() {
        catalogState.update { it.copy(refreshedRepositories = emptySet()).forRepositories(_repositories.value) }
        try {
            val jsonContent = json.encodeToString(_repositories.value)
            sourcePreferences.jsRepositoriesBackup.set(jsonContent)
            logcat(LogPriority.DEBUG) { "Saved ${_repositories.value.size} repositories to SharedPreferences" }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to save repositories to SharedPreferences" }
        }
    }

    /**
     * Group plugins by language
     */
    fun getPluginsByLanguage(): Map<String, List<JsPlugin>> {
        return availablePlugins.groupBy { it.lang }
    }

    /**
     * Filter plugins by search query
     */
    fun searchPlugins(query: String): List<JsPlugin> {
        if (query.isBlank()) return availablePlugins

        val lowerQuery = query.lowercase()
        return availablePlugins.filter { plugin ->
            plugin.name.lowercase().contains(lowerQuery) ||
                plugin.baseUrl.lowercase().contains(lowerQuery) ||
                plugin.id.lowercase().contains(lowerQuery)
        }
    }

    /**
     * Check if a plugin is installed
     */
    fun isInstalled(pluginId: String): Boolean {
        return _installedPlugins.value.any { it.plugin.id == pluginId }
    }

    /**
     * Get installed plugin by ID
     */
    fun getInstalledPlugin(pluginId: String): InstalledJsPlugin? {
        return _installedPlugins.value.find { it.plugin.id == pluginId }
    }

    // Icon caching

    /**
     * Returns the local cached icon file for a plugin, or null if not cached.
     */
    fun getCachedIconFile(pluginId: String): File? {
        if (!isSafePluginId(pluginId)) return null
        val file = File(iconsCacheDir, "$pluginId.png")
        return file.takeIf { it.exists() && it.length() > 0 }
    }

    /**
     * Returns the local icon path if cached, otherwise the original URL.
     * This avoids re-fetching icons on every screen visit.
     */
    fun getIconUrl(plugin: JsPlugin): String {
        val cached = getCachedIconFile(plugin.id) ?: return plugin.assets.iconUrl
        // Installs overwrite the same file. Invalidate the row and Coil key without a stat during composition.
        return "file://${cached.toURI().rawPath}?modified=${cached.lastModified()}"
    }

    private fun downloadText(url: String): String {
        val cacheBustedUrl = url.toHttpUrl()
            .newBuilder()
            .addQueryParameter("t", System.currentTimeMillis().toString())
            .build()
        return client.newCall(GET(cacheBustedUrl, cache = CacheControl.FORCE_NETWORK)).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code} while downloading $url" }
            response.body.string()
        }
    }

    private fun downloadBytes(url: String): ByteArray = client.newCall(GET(url, cache = CacheControl.FORCE_NETWORK))
        .execute().use { response ->
            check(response.isSuccessful) { "Plugin asset download failed" }
            response.body.bytes().also { check(it.isNotEmpty()) { "Plugin asset is empty" } }
        }

    private fun writeCustomAsset(dir: UniFile, fileName: String, content: String) {
        val kind = fileName.substringAfterLast("custom").removePrefix(".").removePrefix("-")
        require(fileName == customAssetFileName(kind, content))

        val existing = dir.findFile(fileName)
        if (existing != null && runCatching { existing.readUtf8() == content }.getOrDefault(false)) return

        val file = dir.replaceFile(fileName) ?: error("Failed to create custom plugin asset")
        file.writeUtf8(content)
    }

    private fun loadCustomAsset(
        dir: UniFile,
        fileName: String?,
        kind: String,
        url: String?,
        filesByName: Map<String, UniFile>? = null,
    ): Pair<String?, String> {
        readCustomAsset(dir, fileName, kind, filesByName)?.let { return fileName to it }
        val remoteUrl = url?.takeIf(String::isNotBlank) ?: return null to ""
        return runCatching {
            val content = downloadText(remoteUrl)
            val downloadedFileName = customAssetFileName(kind, content)
            writeCustomAsset(dir, downloadedFileName, content)
            downloadedFileName to content
        }.getOrElse {
            logcat(LogPriority.WARN, it) { "Failed to restore custom plugin $kind asset from $remoteUrl" }
            null to ""
        }
    }

    private fun readCustomAsset(
        dir: UniFile,
        fileName: String?,
        kind: String,
        filesByName: Map<String, UniFile>? = null,
    ): String? {
        if (fileName == null) return null
        if (!isCustomAssetFileName(fileName) ||
            !(fileName.endsWith(".custom.$kind") || fileName.endsWith(".custom-$kind"))
        ) {
            logcat(LogPriority.WARN) { "Ignoring invalid custom plugin asset name: $fileName" }
            return null
        }

        val content = runCatching { (filesByName?.get(fileName) ?: dir.findFile(fileName))?.readUtf8() }
            .getOrElse {
                logcat(LogPriority.WARN, it) { "Failed to read custom plugin asset: $fileName" }
                null
            }
            ?: return null
        val hash = Hash.sha256(content)
        if (fileName != "$hash.custom.$kind" && fileName != "$hash.custom-$kind") {
            logcat(LogPriority.WARN) { "Ignoring custom plugin asset with mismatched hash: $fileName" }
            return null
        }
        return content
    }

    private fun InstalledJsPlugin.customAssetFiles(): Set<String> {
        return setOfNotNull(plugin.customCSSFile, plugin.customJSFile)
            .filterTo(mutableSetOf(), ::isCustomAssetFileName)
    }

    private fun cleanupCustomAssets(
        dir: UniFile,
        candidates: Set<String>? = null,
        existingFiles: List<UniFile>? = null,
    ) {
        if (candidates != null && (candidates.isEmpty() || !isInitialized.value)) return
        val referenced = _installedPlugins.value.flatMapTo(mutableSetOf()) { it.customAssetFiles() }
        (existingFiles ?: dir.listFiles()?.toList())
            ?.asSequence()
            ?.filter { file ->
                val name = file.name ?: return@filter false
                isCustomAssetFileName(name) &&
                    name !in referenced &&
                    (candidates == null || name in candidates)
            }
            ?.forEach { it.delete() }
    }

    // UniFile helpers

    /**
     * Delete-then-create to guarantee truncation. SAF "w" mode does not truncate on many
     * providers, so a shorter overwrite leaves stale tail bytes (permanent SyntaxError for .js).
     */
    private fun UniFile.replaceFile(name: String): UniFile? {
        findFile(name)?.delete()
        var attempts = 0
        var delayMs = 20L
        while (true) {
            if (findFile(name) == null) {
                createExactFile(name)?.let { return it }
            }
            attempts++
            if (attempts >= 5) {
                logcat(LogPriority.WARN) {
                    "replaceFile: $name still contested after $attempts retries"
                }
                return null
            }
            Thread.sleep(delayMs)
            delayMs *= 2
        }
    }

    private fun UniFile.createExactFile(name: String): UniFile? {
        return runCatching { createFileWithExactName(context, name) }.getOrNull()
    }

    private fun UniFile.readText(): String {
        return this.openInputStream().use { it.reader().readText() }
    }

    private fun UniFile.writeText(text: String) {
        this.openOutputStream().use { output ->
            val writer = output.bufferedWriter(StandardCharsets.UTF_8)
            writer.write(text)
            writer.flush()
        }
        logcat(LogPriority.DEBUG) { "Wrote ${text.length} chars to ${this.name}" }
    }

    private fun UniFile.readUtf8(): String {
        return this.openInputStream().use { input ->
            val bytes = input.readBytes()
            String(bytes, StandardCharsets.UTF_8)
        }
    }

    private fun UniFile.writeUtf8(text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        this.openOutputStream().use { output ->
            output.write(bytes)
        }
    }
}
