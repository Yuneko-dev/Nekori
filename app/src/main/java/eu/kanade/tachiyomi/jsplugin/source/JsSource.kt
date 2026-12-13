package eu.kanade.tachiyomi.jsplugin.source

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.data.coil.isUnavailableCover
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeMetadata
import eu.kanade.tachiyomi.jsplugin.model.decodeCanonicalRuntimeMetadata
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.FilterSuggestion
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.novel.PagedNovelSource
import eu.kanade.tachiyomi.source.sourcePreferences
import eu.kanade.tachiyomi.util.lang.normalizeHtmlDescription
import kotlinx.collections.immutable.PersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import logcat.LogPriority
import mihon.source.model.CanonicalPluginInputs
import mihon.source.model.CanonicalPluginMapper
import mihon.source.model.PluginHomepage
import mihon.source.model.PluginInputOption
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.PluginInputValues
import mihon.source.model.SubmittedPluginListing
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelStructure
import tachiyomi.source.model.SourceMetadata
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * A CatalogueSource implementation backed by a JavaScript plugin.
 * Executes LNReader-compatible plugins through the headless Hermes runtime.
 */
class JsSource private constructor(
    private val installedPlugin: InstalledJsPlugin,
    private val sessionId: String?,
    private val shared: SharedState,
) : CatalogueSource, ConfigurableSource, PagedNovelSource {

    constructor(installedPlugin: InstalledJsPlugin) : this(
        installedPlugin,
        null,
        SharedState(installedPlugin.artifactId, installedPlugin.executionVerified),
    )

    private data class Partition(val sessionId: String?, val stamp: Long)
    private data class CacheKey(val partition: Partition, val path: String, val extra: String? = null)
    private class SharedState(@Volatile var artifactId: String?, @Volatile var executionVerified: Boolean) {
        val epoch = NEXT_EPOCH.incrementAndGet()
        val stamp = AtomicLong()

        @Volatile var active = true

        @Volatile var admitting = true

        @Volatile var loaded = false
        val loadMutex = kotlinx.coroutines.sync.Mutex()
        val calls = ConcurrentHashMap.newKeySet<Job>()
        val sessions = ConcurrentHashMap.newKeySet<String>()
        val metadata = ConcurrentHashMap<Partition, JsRuntimeMetadata>()
        val chapters = ConcurrentHashMap<CacheKey, Pair<List<SChapter>, Long>>()
        val structures = ConcurrentHashMap<CacheKey, NovelStructure>()
        val details = ConcurrentHashMap<CacheKey, Pair<String, Long>>()
        val pages = ConcurrentHashMap<CacheKey, Pair<List<SChapter>, Long>>()
        val content = ConcurrentHashMap<CacheKey, Pair<ChapterContent, Long>>()
        val filters = ConcurrentHashMap<Partition, String>()
        val detailsMutex = kotlinx.coroutines.sync.Mutex()
        val pageMutex = kotlinx.coroutines.sync.Mutex()
        val contentMutex = kotlinx.coroutines.sync.Mutex()
    }

    val sourceEpoch: Long get() = shared.epoch
    val isActive: Boolean get() = shared.active && shared.admitting

    /** A value-bound view, never a new runtime entry or mutable current-session variable. */
    fun forSession(sessionId: String?): JsSource =
        if (this.sessionId == sessionId) this else JsSource(installedPlugin, sessionId, shared)

    private fun partition(sessionId: String? = this.sessionId) = Partition(sessionId, shared.stamp.get())

    internal fun contextStamp(sessionId: String?): Long = partition(sessionId).also(::checkCurrent).stamp

    private fun cacheKey(path: String, extra: String? = null): CacheKey {
        val context = partition()
        checkCurrent(context)
        return CacheKey(context, path, extra)
    }
    private fun checkCurrent(context: Partition) {
        check(shared.active) { "Plugin source was replaced" }
        check(shared.admitting) { "Plugin activation is in progress" }
        check(context.sessionId == null || context.sessionId in shared.sessions) { "Plugin workflow closed" }
        check(context.stamp == shared.stamp.get()) { "Plugin settings changed during request" }
    }

    internal fun retire() {
        shared.active = false
        shared.admitting = false
        shared.calls.toList().forEach { it.cancel() }
    }

    /** Serialize old lazy-load admission with the installer's single production-key cutover. */
    internal suspend fun <T> pauseForActivation(action: suspend () -> T): T = hermesLoadMutex.withLock {
        check(shared.active) { "Plugin source was replaced" }
        shared.admitting = false
        shared.calls.toList().forEach { it.cancel() }
        try {
            action()
        } catch (error: Exception) {
            // The runtime may have retired the old generation before rejecting the replacement.
            // A rolled-back source must reattach its verified bytes before admitting new calls.
            if (shared.active) {
                isLoadedInHermes = false
                invalidateSettings()
            }
            throw error
        } finally {
            if (shared.active) shared.admitting = true
        }
    }

    internal suspend fun beginSession(): String {
        val result = forSession(null).callPlugin("host.sessionBegin", identityPayload(), acknowledgedWrite = true)
        return json.parseToJsonElement(result).jsonObject["sessionId"].canonicalString().also {
            require(it.isNotBlank()) { "Invalid plugin workflow token" }
            shared.sessions += it
        }
    }

    internal suspend fun endSession(token: String) {
        // Session retirement must not reload an obsolete source to reclaim its production key.
        if (!shared.active) return
        shared.sessions -= token
        hermesRuntime.call(
            "host.sessionEnd",
            buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("sessionId", token)
            }.toString(),
        )
        shared.metadata.keys.removeAll { it.sessionId == token }
        shared.filters.keys.removeAll { it.sessionId == token }
        shared.chapters.keys.removeAll { it.partition.sessionId == token }
        shared.structures.keys.removeAll { it.partition.sessionId == token }
        shared.details.keys.removeAll { it.partition.sessionId == token }
        shared.pages.keys.removeAll { it.partition.sessionId == token }
        shared.content.keys.removeAll { it.partition.sessionId == token }
    }

    private fun identityPayload() = buildJsonObject {
        put("id", pluginId)
        put("key", runtimeKey)
    }

    private val plugin: JsPlugin = installedPlugin.plugin
    private val jsCode: String = installedPlugin.code
    private val hermesRuntime: JsRuntime = Injekt.get()
    private val applicationScope: CoroutineScope = Injekt.get()
    private val domainForwarding = Injekt.get<NetworkHelper>().domainForwarding

    private val json = Json
    private val hermesLoadMutex get() = shared.loadMutex

    /**
     * Identifies this plugin's context inside the runtime, which holds one per key.
     *
     * The plugin id, not something per-instance: loading the same plugin twice then has to mean
     * replacing its context rather than opening a second one, so an update is idempotent and an
     * uninstall has exactly one thing to release. Keying per instance also let a new source inherit
     * a dead one's context, since `identityHashCode` is reused once its object is collected.
     */
    internal val runtimeKey: String = plugin.id

    private var isLoadedInHermes: Boolean
        get() = shared.loaded
        set(value) {
            shared.loaded = value
        }

    private val imageRequestInit: JsImageRequestInit
        get() = shared.metadata[partition()]?.imageRequestInit?.let {
            JsImageRequestInit(it.method, it.headers, it.body)
        } ?: JsImageRequestInit()

    val allowsInfiniteScroll: Boolean
        get() = plugin.allowsInfiniteScroll()

    val allowsPagedReading: Boolean
        get() = plugin.allowsPagedReading()

    // Details and chapter list share one canonical response.
    private val chaptersCache get() = shared.chapters
    private val novelStructures get() = shared.structures

    // Short so a manual details/chapter-list refresh actually refetches.
    private val cacheTimeout = 60_000L

    // getMangaDetails and getChapterList both map to one plugin.details; plugin.chapter serves
    // reader, translation and download paths. Mutex makes concurrent callers share one fetch.
    private val detailsCache get() = shared.details
    private val detailsMutex get() = shared.detailsMutex
    private val pageCache get() = shared.pages
    private val chapterPageMutex get() = shared.pageMutex
    private val chapterTextCache get() = shared.content
    private val chapterTextMutex get() = shared.contentMutex

    private data class BrowseCall(val method: String, val payload: JsonObject)

    // Most recently fetched canonical schema, for the synchronous native filter accessor.
    private var filtersJsonCache: String?
        get() = shared.filters[partition()]
        set(value) {
            if (value == null) {
                shared.filters.clear()
            } else {
                shared.filters[partition()] = value
                trimSnapshots()
            }
        }

    companion object {
        private val NEXT_EPOCH = AtomicLong()
        private const val PLUGIN_CALL_TIMEOUT_MS = 90_000L
        private const val FILTER_SUGGESTION_TIMEOUT_MS = 5_000L

        /** All source formats enter the host through the canonical V3 page contract. */
        internal fun parseBrowseResponse(jsonResult: String): ParsedBrowseResponse {
            val parsed = Json.parseToJsonElement(jsonResult) as? JsonObject
                ?: throw IllegalArgumentException("Browse response is not a page")
            val items = parsed["items"] as? JsonArray
                ?: throw IllegalArgumentException("Browse response has no items")
            val next = (parsed["hasNextPage"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: throw IllegalArgumentException("Browse response has invalid pagination")
            val rows = items.map { item ->
                val obj = item as? JsonObject ?: throw IllegalArgumentException("Invalid browse item")
                val title = obj["title"]?.asStringOrNull()?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("Browse title is missing")
                val path = obj["path"]?.asStringOrNull()?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("Browse path is missing")
                ParsedBrowseNovel(title, path, obj["cover"]?.asStringOrNull(), canonicalWorkMetadata(obj))
            }
            return ParsedBrowseResponse(rows, next)
        }

        private fun JsonElement.asStringOrNull(): String? =
            (this as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** Only this operation's own deadline becomes a retryable failure, never its caller's cancellation. */
        internal suspend fun callPluginWithTimeout(
            timeoutMillis: Long = PLUGIN_CALL_TIMEOUT_MS,
            action: suspend () -> String,
        ): String = withTimeoutOrNull(timeoutMillis) { action() } ?: run {
            currentCoroutineContext().ensureActive()
            throw TimeoutException("Plugin call timed out")
        }

        private val HTML_TAG_REGEX = Regex(
            "<(?:p|div|br|span|h[1-6]|ul|ol|li|a|img|table|blockquote|strong|em|b|i|code)\\b",
            RegexOption.IGNORE_CASE,
        )

        /** True when [text] contains structural or inline HTML tags. */
        internal fun looksLikeHtml(text: String): Boolean =
            HTML_TAG_REGEX.containsMatchIn(text)

        /** Keep LNReader Markdown intact while converting summaries that are actually HTML. */
        internal fun normalizePluginDescription(raw: String?): String? = raw
            ?.let { if (looksLikeHtml(it)) normalizeHtmlDescription(it) else it }
            ?.let(::stripInvalidChars)
            ?.trim()
            ?.ifBlank { null }

        private val INVALID_CHARS = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")

        /** Remove control chars that break XML serialization and SAF file/folder names. */
        internal fun stripInvalidChars(text: String): String =
            if (text.isEmpty()) text else INVALID_CHARS.replace(text, "")
    }

    internal data class ParsedBrowseResponse(
        val novels: List<ParsedBrowseNovel>,
        val hasNextPage: Boolean,
    )

    internal data class ParsedBrowseNovel(
        val name: String,
        val path: String,
        val cover: String?,
        val metadata: SourceMetadata.Work? = null,
    )

    private val pluginId: String = plugin.id

    override val id: Long = plugin.sourceId()
    override val name: String = plugin.name
    override val lang: String = plugin.langCode()
    override val supportsLatest: Boolean = true
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (fetchChapters && chapters.isEmpty() && novelStructures[cacheKey(manga.url)]?.layout == NovelLayout.PAGED) {
            chaptersCache.remove(cacheKey(manga.url))
            detailsCache.remove(cacheKey(manga.url))
        }
        return super<CatalogueSource>.getMangaUpdate(
            manga = manga,
            chapters = chapters,
            fetchDetails = fetchDetails,
            fetchChapters = fetchChapters,
        )
    }

    // Novel source marker
    override val isNovelSource: Boolean = true

    override fun getNovelStructure(mangaUrl: String): NovelStructure? = novelStructures[cacheKey(mangaUrl)]

    override suspend fun getPage(
        mangaUrl: String,
        page: String,
        forceRefresh: Boolean,
    ): List<SChapter> = withContext(Dispatchers.IO) {
        ensureLoadedInHermes()
        val path = mangaUrl
        val cacheKey = cacheKey(path, page)
        val requestedAt = System.currentTimeMillis()
        chapterPageMutex.withLock {
            val now = System.currentTimeMillis()
            pageCache[cacheKey]?.takeIf { cached ->
                if (forceRefresh) cached.second >= requestedAt else now - cached.second < cacheTimeout
            }?.let {
                checkCurrent(cacheKey.partition)
                return@withLock it.first
            }

            ensureLoadedInHermes()
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("path", path)
                put(
                    "page",
                    page.toLongOrNull()?.takeIf { it in 1..9_007_199_254_740_991L }
                        ?: throw IllegalArgumentException("Chapter page must be a positive safe integer"),
                )
            }.toString()
            val result = callPlugin("plugin.getChapterPage", json.parseToJsonElement(payload).jsonObject)
            val chapters = prepareSourceChapters(readChapterPage(result, page))
            checkCurrent(cacheKey.partition)
            pageCache[cacheKey] = chapters to System.currentTimeMillis()
            trimPageCache()
            chapters
        }
    }

    // Visible name of the source with language and JS marker
    override fun toString(): String = "$name (${lang.uppercase()}) (JS)"

    val baseUrl: String get() = shared.metadata[partition()]?.baseUrl ?: plugin.baseUrl

    val iconUrl: String = plugin.assets.iconUrl
    val version: String = plugin.version
    val customCSS: String get() = installedPlugin.customCSS
    val customJS: String get() = installedPlugin.customJS

    suspend fun getCurrentBaseUrl(): String {
        ensureLoadedInHermes()
        if (shared.metadata[partition()] == null) refreshRuntimeMetadata()
        return baseUrl
    }

    /** Unload this plugin's Hermes context while keeping the process-wide runtime alive. */
    suspend fun releaseRuntime() {
        hermesLoadMutex.withLock {
            if (!isLoadedInHermes) return@withLock
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
            }.toString()
            hermesRuntime.call("plugin.unload", payload)
            isLoadedInHermes = false
        }
    }

    data class DocumentContext(
        val source: JsSource,
        val sourceEpoch: Long,
        val settingsStamp: Long,
        val sessionId: String?,
        val metadata: JsRuntimeMetadata,
        val imageRequestInit: JsImageRequestInit,
        val customJS: String,
        val customCSS: String,
        val requestPolicy: JsonObject,
    )

    suspend fun captureDocumentContext(): DocumentContext {
        ensureLoadedInHermes()
        val context = partition()
        val metadata = decodeCanonicalRuntimeMetadata(callPlugin("plugin.metadata", identityPayload()))
        val capabilities = json.parseToJsonElement(callPlugin("host.capabilities", identityPayload())).jsonObject
        val policy = capabilities["requestPolicy"] as? JsonObject
            ?: throw IllegalStateException("Plugin request policy is unavailable")
        checkCurrent(context)
        applyRuntimeMetadata(metadata, context)
        return DocumentContext(
            this, sourceEpoch, context.stamp, sessionId, metadata, imageRequestInit,
            customJS, customCSS, policy,
        )
    }

    /** Canonical metadata defaults belong to this source context, never the previous UI session. */
    suspend fun refreshContextMetadata() = refreshRuntimeMetadata()

    fun isCurrent(context: DocumentContext): Boolean = shared.active &&
        context.sourceEpoch == sourceEpoch && context.settingsStamp == shared.stamp.get() &&
        context.sessionId == sessionId

    suspend fun exportPluginSettings(includePrivatePreferences: Boolean): String =
        forSession(null).callPlugin(
            "host.settingsExport",
            buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("includePrivatePreferences", includePrivatePreferences)
            },
        )

    suspend fun restorePluginSettings(snapshot: String) {
        val store = pendingSettingsStore()
        val pending = store?.let(JsPluginSettingsBackup::pending)
        check(pending == null || pending == snapshot) { "Another plugin settings packet is pending" }
        val source = forSession(null)
        val payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("snapshot", CanonicalPluginMapper.parseJson(snapshot))
        }
        currentCoroutineContext().ensureActive()
        applicationScope.async(Dispatchers.IO) {
            check(source.callPlugin("host.settingsRestore", payload, acknowledgedWrite = true) == "null") {
                "Invalid settings restore acknowledgement"
            }
            invalidateSettings()
            clearAcknowledgedPendingSettings(snapshot)
        }.await()
    }

    private fun clearAcknowledgedPendingSettings(snapshot: String) {
        runCatching { pendingSettingsStore()?.let { JsPluginSettingsBackup.clearAcknowledged(it, snapshot) } }
            .onFailure { logcat(LogPriority.WARN) { "Acknowledged plugin settings packet cleanup needs retry" } }
    }

    private fun pendingSettingsStore(): AndroidPreferenceStore? {
        // Pure source transport fixtures have no Application; real preference I/O failures must
        // not be confused with an empty pending slot and bypass conflict protection.
        val app = runCatching { Injekt.get<android.app.Application>() }.getOrNull() ?: return null
        return AndroidPreferenceStore(app, sourcePreferences())
    }

    internal suspend fun applyPendingPluginSettings() {
        if (pendingSettingsStore()?.let(JsPluginSettingsBackup::pending) != null) ensureLoadedInHermes()
    }

    private fun invalidateSettings() {
        shared.stamp.incrementAndGet()
        shared.metadata.clear()
        shared.filters.clear()
        shared.details.clear()
        shared.chapters.clear()
        shared.structures.clear()
        shared.pages.clear()
        shared.content.clear()
    }

    internal suspend fun readHomepage(sessionId: String? = this.sessionId): PluginHomepage = forSession(
        sessionId,
    ).let { source ->
        CanonicalPluginMapper.decodeHomepage(source.callPlugin("plugin.homepage", source.identityPayload()))
    }

    internal suspend fun readInputs(
        kind: PluginInputSchemaKind,
        sessionId: String? = this.sessionId,
    ): CanonicalPluginInputs = forSession(sessionId).let { source ->
        val method = if (kind == PluginInputSchemaKind.SETTING) "plugin.settings" else "plugin.filters"
        CanonicalPluginMapper.decodeInputs(source.callPlugin(method, source.identityPayload()), kind)
    }

    internal suspend fun readBrowse(
        request: SubmittedPluginListing,
        page: Long,
        sessionId: String? = this.sessionId,
    ): MangasPage {
        require(page in 1..9_007_199_254_740_991L) { "Invalid plugin page" }
        val source = forSession(sessionId)
        val payload = JsonObject(source.identityPayload() + CanonicalPluginMapper.encodeListing(request, page))
        val method = if (request is SubmittedPluginListing.Search) "plugin.search" else "plugin.homepageAction"
        return source.parseMangasPage(parseBrowseResponse(source.callPlugin(method, payload)))
    }

    internal suspend fun setSetting(key: String, value: PluginInputValue, sessionId: String? = this.sessionId) {
        forSession(sessionId).setPluginSetting(key, CanonicalPluginMapper.encodeValue(value))
    }

    internal suspend fun readSuggestions(
        kind: PluginInputSchemaKind,
        key: String,
        query: String,
        values: PluginInputValues,
        sessionId: String? = this.sessionId,
    ): PersistentList<PluginInputOption> {
        val source = forSession(sessionId)
        val result = withTimeout(FILTER_SUGGESTION_TIMEOUT_MS) {
            source.callPlugin(
                "plugin.filterSuggestions",
                buildJsonObject {
                    source.identityPayload().forEach { (name, value) -> put(name, value) }
                    put("kind", kind.wireName)
                    put("filterKey", key)
                    put("query", query)
                    put("values", CanonicalPluginMapper.encodeValues(values))
                },
            )
        }
        return CanonicalPluginMapper.decodeSuggestions(result)
    }

    /** True when this source was built from the same plugin version and code. */
    fun isSamePlugin(other: InstalledJsPlugin): Boolean =
        (
            (shared.artifactId != null && shared.artifactId == other.artifactId) ||
                (installedPlugin.plugin == other.plugin && installedPlugin.installedVersion == other.installedVersion)
            ) &&
            installedPlugin.code == other.code &&
            installedPlugin.customCSS == other.customCSS &&
            installedPlugin.customJS == other.customJS &&
            shared.artifactId == other.artifactId &&
            shared.executionVerified == other.executionVerified

    /** Execute one typed plugin RPC and return its JSON result. */
    private suspend fun callPlugin(method: String, payload: JsonObject, acknowledgedWrite: Boolean = false): String {
        return coroutineScope {
            check(shared.active) { "Plugin source was replaced" }
            check(shared.admitting) { "Plugin activation is in progress" }
            val job = currentCoroutineContext()[Job]!!
            shared.calls += job
            try {
                ensureLoadedInHermes(applyPending = method != "host.settingsRestore")
                callPluginWithTimeout {
                    val context = partition()
                    checkCurrent(context)
                    if (method != "plugin.metadata" && !method.startsWith("host.") &&
                        shared.metadata[context] == null
                    ) {
                        val metadata = hermesRuntime.call("plugin.metadata", identityPayload().toString(), sessionId)
                        checkCurrent(context)
                        shared.metadata[context] = decodeCanonicalRuntimeMetadata(metadata)
                        trimSnapshots()
                    }
                    hermesRuntime.call(method, payload.toString(), sessionId).also {
                        // A successful write acknowledgement cannot be turned into a failed Save
                        // by another writer's stamp. Reads still require an exact snapshot.
                        if (!acknowledgedWrite) checkCurrent(context)
                    }
                }
            } finally {
                shared.calls -= job
            }
        }
    }

    private suspend fun callBrowsePlugin(call: BrowseCall): String = callPlugin(call.method, call.payload)

    /** Only called after the manager has verified this generation under its mutation lock. */
    internal fun confirmExecution(artifactId: String) {
        shared.artifactId = artifactId
        shared.executionVerified = true
    }

    private suspend fun ensureLoadedInHermes(applyPending: Boolean = true) {
        check(shared.active) { "Plugin source was replaced" }
        check(shared.admitting) { "Plugin activation is in progress" }
        if (!shared.executionVerified) {
            // Targeted recovery of this canonical-cache source, not a new whole-source scan or
            // readiness wait. Acquire no load mutex while entering the manager coordinator.
            Injekt.get<eu.kanade.tachiyomi.jsplugin.JsPluginManager>().verifyInstalledExecution(this)
            check(shared.active && shared.admitting) { "Plugin source was replaced" }
        }
        if (isLoadedInHermes) return
        hermesLoadMutex.withLock {
            if (isLoadedInHermes) return
            check(shared.active) { "Plugin source was replaced" }
            check(shared.admitting) { "Plugin activation is in progress" }
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("code", jsCode)
                shared.artifactId?.let { put("artifactId", it) }
                plugin.lang.takeIf(String::isNotEmpty)?.let { put("language", it) }
            }.toString()
            val loadedPlugin = callPluginWithTimeout { hermesRuntime.call("plugin.load", payload) }
            check(shared.active) { "Plugin source was replaced" }
            shared.metadata[Partition(null, shared.stamp.get())] = decodeCanonicalRuntimeMetadata(loadedPlugin)
            // Pending backup values are opaque, never an activation receipt. A malformed/foreign
            // packet is retained for explicit retry without poisoning healthy source registration.
            val pending = runCatching {
                if (applyPending) pendingSettingsStore()?.let(JsPluginSettingsBackup::pending) else null
            }
                .onFailure { logcat(LogPriority.WARN) { "Invalid pending plugin settings retained" } }.getOrNull()
            if (pending != null) {
                try {
                    val restore = buildJsonObject {
                        put("id", pluginId)
                        put("key", runtimeKey)
                        put("snapshot", CanonicalPluginMapper.parseJson(pending))
                    }.toString()
                    val result = callPluginWithTimeout { hermesRuntime.call("host.settingsRestore", restore) }
                    check(result == "null") { "Invalid settings restore acknowledgement" }
                    invalidateSettings()
                    clearAcknowledgedPendingSettings(pending)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    logcat(LogPriority.WARN) { "Plugin settings packet could not be restored; retained for retry" }
                }
            }
            isLoadedInHermes = true
        }
    }

    suspend fun getImageRequestInit(): JsImageRequestInit {
        ensureLoadedInHermes()
        if (shared.metadata[partition()] == null) refreshRuntimeMetadata()
        return imageRequestInit
    }

    fun currentImageRequestInit(): JsImageRequestInit = imageRequestInit

    suspend fun usesWebStorage(): Boolean {
        ensureLoadedInHermes()
        val capabilities = callPlugin(
            "host.capabilities",
            buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
            },
        )
        return json.parseToJsonElement(capabilities).jsonObject["documentStorage"].canonicalBoolean()
    }

    fun saveWebStorageSnapshot(snapshotJson: String) {
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                ensureLoadedInHermes()
                val snapshot = json.parseToJsonElement(snapshotJson).jsonObject
                val payload = buildJsonObject {
                    put("id", pluginId)
                    put("key", runtimeKey)
                    for (name in listOf("localStorage", "sessionStorage")) {
                        val values = snapshot[name] as? JsonObject
                            ?: throw IllegalArgumentException("Missing document storage snapshot")
                        values.values.forEach { it.canonicalString() }
                        put(name, values)
                    }
                }.toString()
                callPlugin("host.documentStorageSet", json.parseToJsonElement(payload).jsonObject)
            }.onFailure {
                logcat(LogPriority.ERROR) {
                    "[$pluginId] Could not save WebView storage (${it.javaClass.simpleName})"
                }
            }
        }
    }

    private fun applyRuntimeMetadata(metadata: JsRuntimeMetadata, context: Partition) {
        require(metadata.apiVersion == 3) { "Unsupported plugin API version" }
        require(metadata.id == pluginId) { "Plugin metadata identity changed" }
        checkCurrent(context)
        shared.metadata[context] = metadata
        trimSnapshots()
    }

    private suspend fun refreshRuntimeMetadata() {
        ensureLoadedInHermes()
        val context = partition()
        val metadata = callPlugin(
            "plugin.metadata",
            buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
            },
        )
        checkCurrent(context)
        applyRuntimeMetadata(decodeCanonicalRuntimeMetadata(metadata), context)
    }

    suspend fun resolveUrl(path: String, isNovel: Boolean = false): String {
        ensureLoadedInHermes()
        val payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("path", path)
            put("kind", if (isNovel) "work" else "chapter")
        }.toString()
        val result = callPlugin("plugin.resolveUrl", json.parseToJsonElement(payload).jsonObject)
        val resolvedUrl = json.parseToJsonElement(result)
            .jsonObject["url"]
            ?.jsonPrimitive
            ?.content
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Plugin \"$pluginId\" returned an empty URL")
        return domainForwarding.rewrite(resolvedUrl, fromJsPlugin = true)
    }

    private suspend fun setPluginSetting(key: String, value: JsonElement) {
        ensureLoadedInHermes()
        val payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("storageKey", key)
            put("value", value)
        }.toString()
        currentCoroutineContext().ensureActive()
        applicationScope.async(Dispatchers.IO) {
            val result =
                callPlugin("plugin.settingSet", json.parseToJsonElement(payload).jsonObject, acknowledgedWrite = true)
            check(result == "null") { "Invalid setting acknowledgement" }
            invalidateSettings()
        }.await()
        // Follow-up metadata/schema refresh is a separate read; an acknowledged Save stays saved.
    }

    /** Build a canonical homepage action; legacy pagination belongs to the API adapter. */
    private fun popularBrowseCall(
        page: Int,
        showLatestNovels: Boolean,
    ) = BrowseCall(
        method = "plugin.homepageAction",
        payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("page", page)
            put("action", buildJsonObject { put("type", if (showLatestNovels) "latest" else "popular") })
        },
    )

    private fun searchBrowseCall(query: String, page: Int, filters: JsonObject? = null) = BrowseCall(
        method = "plugin.search",
        payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("query", query)
            put("page", page)
            filters?.let { put("filters", it) }
        },
    )

    // CatalogueSource implementation

    override suspend fun getPopularManga(page: Int): MangasPage = withContext(Dispatchers.IO) {
        executeListing("popular novels") {
            parseMangasPage(parseBrowseResponse(callBrowsePlugin(popularBrowseCall(page, false))))
        }
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = withContext(Dispatchers.IO) {
        executeListing("latest novels") {
            parseMangasPage(parseBrowseResponse(callBrowsePlugin(popularBrowseCall(page, true))))
        }
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        withContext(Dispatchers.IO) {
            executeListing("search novels") {
                val values = filters.takeIf { it.isNotEmpty() }?.let(::convertFiltersToJson)
                val call = if (query.isNotBlank() || !values.isNullOrEmpty()) {
                    searchBrowseCall(query.ifBlank { "" }, page, values)
                } else {
                    popularBrowseCall(page, false)
                }
                parseMangasPage(parseBrowseResponse(callBrowsePlugin(call)))
            }
        }

    private suspend fun <T> executeListing(operation: String, action: suspend () -> T): T {
        return try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.ERROR) {
                "Failed to load $operation for JS source $id (${e::class.simpleName})"
            }
            throw JsSourceListingException(plugin.name, e)
        }
    }

    /**
     * Convert native widget state into the canonical flat Values object.
     * Uses JsonObject builder to avoid kotlinx.serialization issues with Map<String, Any>.
     */
    private fun convertFiltersToJson(filters: FilterList): JsonObject = JsonObject(
        buildMap {
            filters.forEach { filter ->
                when (filter) {
                    is JsSelectFilter -> put(filter.key, JsonPrimitive(filter.selectedValue()))
                    is JsCheckboxGroup -> put(filter.key, JsonArray(filter.selectedValues().map(::JsonPrimitive)))
                    is JsTriStateGroup -> put(
                        filter.key,
                        buildJsonObject {
                            put("include", JsonArray(filter.includedValues().map(::JsonPrimitive)))
                            put("exclude", JsonArray(filter.excludedValues().map(::JsonPrimitive)))
                        },
                    )
                    is JsSwitchFilter -> put(filter.key, JsonPrimitive(filter.state))
                    is JsTextFilter -> put(filter.key, JsonPrimitive(filter.state))
                    is Filter.MultiText -> put(filter.key ?: filter.name, JsonArray(filter.state.map(::JsonPrimitive)))
                    is Filter.CheckBox -> put(filter.name, JsonPrimitive(filter.state))
                    is Filter.Text -> put(filter.name, JsonPrimitive(filter.state))
                    else -> Unit
                }
            }
        },
    )

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            // detailsCached dedupes the fetch with getChapterList; parsing the raw JSON is cheap.
            readDetails(detailsCached(manga.url), manga)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.ERROR) {
                "Error in getMangaDetails for JS source $id (${e::class.simpleName})"
            }
            throw e
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            ensureLoadedInHermes()
            // Check cache first
            val key = cacheKey(manga.url)
            val cached = chaptersCache[key]
            val now = System.currentTimeMillis()
            if (cached != null && (now - cached.second) < cacheTimeout) {
                checkCurrent(key.partition)
                return@withContext cached.first
            }

            val result = detailsCached(manga.url)
            val parsed = parseChapterList(result)
            val chapters = prepareSourceChapters(parsed.chapters)
            checkCurrent(key.partition)
            novelStructures[key] = parsed.structure

            // Cache the result
            chaptersCache[key] = chapters to now
            trimRawCache(chaptersCache)
            while (novelStructures.size > 8) novelStructures.keys.firstOrNull()?.let(novelStructures::remove)
            chapters
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "Error in getChapterList for JS source $id (${e::class.simpleName})" }
            throw e
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        // Validate chapter URL is not empty/blank to avoid fetching base URL
        if (chapter.url.isBlank()) {
            logcat(LogPriority.ERROR) { "[$id] getPageList: chapter.url is blank, cannot parse chapter" }
            return emptyList()
        }
        // A novel chapter is always one page; the single fetch happens in fetchPageText.
        return listOf(Page(0, chapter.url, ""))
    }

    override fun getFilterList(): FilterList {
        checkCurrent(partition())
        val result = filtersJsonCache ?: return FilterList()
        return parseFiltersFromJson(result)
    }

    suspend fun getFilterListAsync(): FilterList {
        return try {
            ensureLoadedInHermes()
            val context = partition()
            val result = callPlugin(
                "plugin.filters",
                buildJsonObject {
                    put("id", pluginId)
                    put("key", runtimeKey)
                },
            ).also {
                checkCurrent(context)
                shared.filters[context] = it
                trimSnapshots()
            }
            parseFiltersFromJson(result)
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "Error getting filters for JS source $id (${e::class.simpleName})" }
            FilterList()
        }
    }

    /**
     * Asks the plugin for autocomplete entries for one filter input.
     *
     * Plugins opt in by flagging a text-like filter with `autocomplete: true` and implementing
     * `getFilterSuggestions(filterKey, query)`. A plugin without the method returns an empty list, so
     * the input stays plain free text.
     */
    suspend fun getFilterSuggestions(
        filterKey: String,
        query: String,
        filters: FilterList = FilterList(),
    ): List<FilterSuggestion> {
        if (filterKey.isBlank() || query.isBlank()) return emptyList()
        return try {
            ensureLoadedInHermes()
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("filterKey", filterKey)
                put("query", query)
                put("values", convertFiltersToJson(filters))
            }.toString()
            val result = withTimeout(FILTER_SUGGESTION_TIMEOUT_MS) {
                callPlugin("plugin.filterSuggestions", json.parseToJsonElement(payload).jsonObject)
            }
            parseFilterSuggestions(result)
        } catch (e: TimeoutCancellationException) {
            logcat(LogPriority.WARN, e) { "[$pluginId] Filter suggestions timed out" }
            emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "[$pluginId] Could not load filter suggestions" }
            emptyList()
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        applicationScope.launch {
            setupPreferenceScreenAsync(screen)
        }
    }

    internal data class PluginSettingRow(
        val key: String,
        val definition: JsonObject,
    )

    /** The API resolves persisted values and dynamic schemas for every source format. */
    internal suspend fun getPluginSettingRows(): List<PluginSettingRow> {
        val result = callPlugin(
            "plugin.settings",
            buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
            },
        )
        return nativePluginInputs(json.parseToJsonElement(result).jsonObject, settings = true)
            .map { (key, definition) -> PluginSettingRow(key, definition.jsonObject) }
    }

    suspend fun setupPreferenceScreenAsync(screen: PreferenceScreen) {
        try {
            val settings = withContext(Dispatchers.IO) { getPluginSettingRows() }

            withContext(Dispatchers.Main.immediate) {
                settings.forEach { (key, settingObj) ->
                    val label = settingObj["label"].canonicalString()
                    val type = settingObj["type"].canonicalString()

                    when (type) {
                        "Unsupported" -> {
                            val pref = androidx.preference.Preference(screen.context).apply {
                                isPersistent = false
                                this.key = key
                                title = label
                                summary = settingObj["reason"]?.jsonPrimitive?.content ?: "TODO: Unsupported setting"
                                isEnabled = false
                                isSelectable = false
                            }
                            screen.addPreference(pref)
                        }
                        "Switch" -> {
                            val defaultValue = settingObj["value"].canonicalBoolean()
                            val pref = androidx.preference.SwitchPreferenceCompat(screen.context).apply {
                                // Set isPersistent=false BEFORE key to prevent framework auto-load
                                this.isPersistent = false
                                this.key = key
                                this.title = label
                                this.setDefaultValue(defaultValue)
                                setOnPreferenceChangeListener { _, newValue ->
                                    val boolVal = newValue as? Boolean ?: false
                                    applicationScope.launch(Dispatchers.IO) {
                                        runCatching { setPluginSetting(key, JsonPrimitive(boolVal)) }
                                            .onFailure {
                                                logcat(LogPriority.ERROR, it) {
                                                    "[$pluginId] Could not save setting '$key'"
                                                }
                                            }
                                    }
                                    true
                                }
                            }
                            screen.addPreference(pref)
                            // Set isChecked AFTER addPreference so onSetInitialValue doesn't override it
                            pref.isChecked = defaultValue
                        }
                        "Text" -> {
                            val defaultValue = settingObj["value"].canonicalString()
                            val pref = androidx.preference.EditTextPreference(screen.context).apply {
                                // Set isPersistent=false BEFORE key to prevent framework auto-load
                                this.isPersistent = false
                                this.key = key
                                this.title = label
                                this.setDefaultValue(defaultValue)
                                setOnPreferenceChangeListener { p, newValue ->
                                    val strVal = newValue.toString()
                                    (p as? androidx.preference.EditTextPreference)?.summary = strVal
                                    applicationScope.launch(Dispatchers.IO) {
                                        runCatching { setPluginSetting(key, JsonPrimitive(strVal)) }
                                            .onFailure {
                                                logcat(LogPriority.ERROR, it) {
                                                    "[$pluginId] Could not save setting '$key'"
                                                }
                                            }
                                    }
                                    true
                                }
                            }
                            screen.addPreference(pref)
                            // Set text/summary AFTER addPreference so onSetInitialValue doesn't override
                            pref.text = defaultValue
                            pref.summary = defaultValue
                        }
                        "Select" -> {
                            val options = canonicalInputOptions(settingObj["options"])
                            if (options.isEmpty()) return@forEach

                            val allowedValues = options.map { it.second }.toSet()
                            val defaultValue = settingObj["value"].canonicalString()
                            require(defaultValue in allowedValues) { "Invalid effective picker value" }
                            val pref = androidx.preference.ListPreference(screen.context).apply {
                                isPersistent = false
                                this.key = key
                                title = label
                                entries = options.map { it.first }.toTypedArray()
                                entryValues = options.map { it.second }.toTypedArray()
                                setDefaultValue(defaultValue)
                                summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                                setOnPreferenceChangeListener { _, newValue ->
                                    val value = newValue.toString()
                                    applicationScope.launch(Dispatchers.IO) {
                                        runCatching { setPluginSetting(key, JsonPrimitive(value)) }
                                            .onFailure {
                                                logcat(LogPriority.ERROR, it) {
                                                    "[$pluginId] Could not save setting '$key'"
                                                }
                                            }
                                    }
                                    true
                                }
                            }
                            screen.addPreference(pref)
                            pref.value = defaultValue
                        }
                        "CheckboxGroup" -> {
                            val options = canonicalInputOptions(settingObj["options"])
                            if (options.isEmpty()) return@forEach

                            val allowedValues = options.map { it.second }.toSet()
                            val defaultValues = settingObj["value"].canonicalStringList().toSet()
                            require(defaultValues.all(allowedValues::contains)) { "Invalid effective checkbox values" }
                            val pref = androidx.preference.MultiSelectListPreference(screen.context).apply {
                                isPersistent = false
                                this.key = key
                                title = label
                                entries = options.map { it.first }.toTypedArray()
                                entryValues = options.map { it.second }.toTypedArray()
                                setDefaultValue(defaultValues)
                                setOnPreferenceChangeListener { _, newValue ->
                                    @Suppress("UNCHECKED_CAST")
                                    val values = (newValue as? Set<String>).orEmpty()
                                    applicationScope.launch(Dispatchers.IO) {
                                        runCatching {
                                            setPluginSetting(key, JsonArray(values.map(::JsonPrimitive)))
                                        }.onFailure {
                                            logcat(LogPriority.ERROR, it) {
                                                "[$pluginId] Could not save setting '$key'"
                                            }
                                        }
                                    }
                                    true
                                }
                            }
                            screen.addPreference(pref)
                            pref.values = defaultValues
                        }
                    }
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error setting up preference screen for ${plugin.name}" }
        }
    }

    /** plugin.details with raw-result caching and in-flight dedup. */
    private suspend fun detailsCached(mangaUrl: String): String {
        ensureLoadedInHermes()
        val path = mangaUrl
        val key = cacheKey(path)
        return detailsMutex.withLock {
            val now = System.currentTimeMillis()
            detailsCache[key]?.takeIf { (now - it.second) < cacheTimeout }?.let {
                checkCurrent(key.partition)
                return@withLock it.first
            }
            ensureLoadedInHermes()
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("path", path)
            }.toString()
            val result = callPlugin("plugin.details", json.parseToJsonElement(payload).jsonObject)
            checkCurrent(key.partition)
            detailsCache[key] = result to now
            trimRawCache(detailsCache)
            result
        }
    }

    /**
     * Drops the cached chapter HTML for [chapterUrl] so the next [fetchPageText] hits the plugin.
     * Takes the same lock as the parse so an in-flight fetch can't repopulate a stale entry after
     * the eviction.
     */
    suspend fun invalidateChapterText(chapterUrl: String) {
        chapterTextMutex.withLock {
            chapterTextCache.keys.removeAll { it.path == chapterUrl }
        }
    }

    /** plugin.chapter with raw-result caching and in-flight dedup. */
    private suspend fun fetchChapterCached(
        chapterUrl: String,
        workPath: String?,
        contentHints: SourceMetadata.ContentHints?,
    ): ChapterContent {
        val path = chapterUrl
        val work = requireNotNull(workPath) { "Chapter content requires its owning work path" }
        ensureLoadedInHermes()
        val hints = contentHints?.let { hint ->
            buildJsonObject {
                hint.workContentType?.let { put("workContentType", it) }
                hint.chapterContentType?.let { put("chapterContentType", it) }
            }
        }
        val cacheKey = cacheKey(
            path,
            buildJsonObject {
                put("work", work)
                hints?.let { put("contentHints", it) }
            }.toString(),
        )
        return chapterTextMutex.withLock {
            val now = System.currentTimeMillis()
            chapterTextCache[cacheKey]?.takeIf { (now - it.second) < cacheTimeout }?.let {
                checkCurrent(cacheKey.partition)
                return@withLock it.first
            }
            ensureLoadedInHermes()
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("path", path)
                put("work", work)
                hints?.let { put("contentHints", it) }
            }.toString()
            val result = callPlugin("plugin.chapter", json.parseToJsonElement(payload).jsonObject)
            val content = parseV3ChapterContent(json.parseToJsonElement(result).jsonObject)
            checkCurrent(cacheKey.partition)
            if (!content.noCache && !content.isCheckpoint) {
                chapterTextCache[cacheKey] = content to now
            }
            trimRawCache(chapterTextCache)
            content
        }
    }

    /** Keep raw caches small; chapter HTML payloads can be large. */
    private fun <K, T> trimRawCache(cache: java.util.concurrent.ConcurrentHashMap<K, Pair<T, Long>>) {
        val maxEntries = 8
        if (cache.size <= maxEntries) return
        cache.entries.sortedBy { it.value.second }
            .take(cache.size - maxEntries)
            .forEach { cache.remove(it.key) }
    }

    private fun trimPageCache() {
        if (pageCache.size <= 8) return
        pageCache.entries.sortedBy { it.value.second }
            .take(pageCache.size - 8)
            .forEach { pageCache.remove(it.key) }
    }

    private fun trimSnapshots() {
        while (shared.metadata.size > 8) shared.metadata.keys.firstOrNull()?.let(shared.metadata::remove)
        while (shared.filters.size > 8) shared.filters.keys.firstOrNull()?.let(shared.filters::remove)
    }

    // Parsing helpers

    private fun String.decodeEntities(): String {
        return stripInvalidChars(org.jsoup.parser.Parser.unescapeEntities(this, true))
    }

    private fun normalizeCoverUrl(raw: String?): String? {
        val trimmed = raw?.trim()
        if (trimmed.isNullOrEmpty() || trimmed == "null") return null
        // Cover requests may join a relative URL; canonical metadata and source identities stay untouched.
        val requestBaseUrl = baseUrl.trimEnd('/')
        val resolved = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("/") -> requestBaseUrl + trimmed
            else -> "$requestBaseUrl/$trimmed"
        }
        return resolved.takeUnless(::isUnavailableCover)
    }

    private fun parseMangasPage(parsed: ParsedBrowseResponse): MangasPage {
        val mangas = parsed.novels.map { novel ->
            SManga.create().apply {
                title = novel.name.decodeEntities()
                url = novel.path
                thumbnail_url = normalizeCoverUrl(novel.cover)
                novel.metadata?.let { memo = SourceMetadata.mergeWork(memo, it) }
            }
        }

        return MangasPage(mangas, parsed.hasNextPage)
    }

    private fun readDetails(jsonResult: String, existing: SManga): SManga {
        require(jsonResult != "null" && jsonResult.isNotBlank()) { "Plugin returned no novel details" }

        try {
            val obj = json.parseToJsonElement(jsonResult).jsonObject
            return SManga.create().apply {
                url = existing.url
                memo = SourceMetadata.mergeWork(existing.memo, canonicalWorkMetadata(obj))
                title = obj["title"].canonicalString().decodeEntities()
                author = parseStringList(obj["authors"]) ?: existing.author
                artist = parseStringList(obj["artists"])
                description = normalizePluginDescription(obj["summary"]?.canonicalString())
                genre = parseStringList(obj["genres"])
                altTitles = obj["alternativeNames"]?.canonicalStringList().orEmpty()
                    .map { it.decodeEntities().trim() }
                    .filter { it.isNotBlank() && it != title }
                thumbnail_url = normalizeCoverUrl(obj["cover"]?.canonicalString())
                    ?: existing.thumbnail_url
                status = when (obj["status"]?.canonicalString()) {
                    "Ongoing" -> SManga.ONGOING
                    "Completed" -> SManga.COMPLETED
                    "On Hiatus" -> SManga.ON_HIATUS
                    "Cancelled" -> SManga.CANCELLED
                    "Licensed" -> SManga.LICENSED
                    "Publishing Finished" -> SManga.PUBLISHING_FINISHED
                    "Unknown", "STUB", "Inactive" -> SManga.UNKNOWN
                    else -> SManga.UNKNOWN
                }
                initialized = true
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "Failed to parse novel details (${e::class.simpleName})" }
            throw e
        }
    }

    private fun parseChapterList(jsonResult: String): ParsedChapterList {
        if (jsonResult == "null" || jsonResult.isBlank()) {
            throw IllegalArgumentException("[$pluginId] details returned no data")
        }

        try {
            val obj = json.parseToJsonElement(jsonResult).jsonObject
            val layout = when (obj["layout"].canonicalString()) {
                "flat" -> NovelLayout.FLAT
                "volume" -> NovelLayout.VOLUME
                "paged" -> NovelLayout.PAGED
                else -> throw IllegalArgumentException("[$pluginId] details returned invalid layout")
            }
            val totalPages = if (layout == NovelLayout.PAGED) {
                (obj["totalPages"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                    ?.takeIf { it in 1..9_007_199_254_740_991L }
                    ?: throw IllegalArgumentException("[$pluginId] details returned invalid totalPages")
            } else {
                0L
            }
            val chaptersArray = obj["chapters"]?.jsonArray
                ?: throw IllegalArgumentException("[$pluginId] details returned no chapters")
            val parsed = parseChapters(chaptersArray, paged = layout == NovelLayout.PAGED)
            return ParsedChapterList(
                chapters = parsed.chapters,
                structure = NovelStructure(
                    layout = layout,
                    totalPages = totalPages,
                    chapterPages = parsed.chapterPages,
                ),
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "Failed to parse chapters (${e::class.simpleName})" }
            throw e
        }
    }

    private fun readChapterPage(jsonResult: String, page: String): List<SChapter> {
        if (jsonResult == "null" || jsonResult.isBlank()) {
            throw IllegalArgumentException("[$pluginId] getChapterPage returned no data")
        }
        val chapters = json.parseToJsonElement(jsonResult).jsonObject["chapters"]?.jsonArray
            ?: throw IllegalArgumentException("[$pluginId] getChapterPage returned no chapters")
        return parseChapters(chapters, requestedPage = page).chapters
    }

    private fun parseChapters(
        chapters: JsonArray,
        paged: Boolean = false,
        requestedPage: String? = null,
    ): ParsedChapters {
        val chapterPages = linkedMapOf<String, String>()
        val parsed = chapters.mapIndexed { index, item ->
            try {
                val chapter = item.jsonObject
                val path = chapter["path"].canonicalString()
                val page = (requestedPage ?: if (paged) "1" else chapter["page"]?.canonicalString().orEmpty())
                    .let(::stripInvalidChars)
                chapterPages.putIfAbsent(path, page)
                SChapter.create().apply {
                    memo = SourceMetadata.mergeChapter(memo, canonicalChapterMetadata(chapter))
                    name = chapter["title"].canonicalString().decodeEntities()
                    url = path
                    thumbnail = normalizeCoverUrl(chapter["cover"]?.canonicalString())?.let {
                        val ratio = (chapter["coverAspectRatio"] as? JsonPrimitive)?.doubleOrNull ?: 1.0
                        SChapter.Thumbnail(it, ratio)
                    }
                    (chapter["number"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toFloatOrNull()?.let {
                        chapter_number = it
                    }
                    date_upload = chapter["releasedAt"]?.canonicalString()
                        ?.let(::parseReleaseTime)
                        ?: 0L
                    scanlator = parseStringList(chapter["scanlators"])
                }
            } catch (e: Exception) {
                throw IllegalArgumentException(
                    "[$pluginId] returned an invalid chapter at index $index",
                    e,
                )
            }
        }
        return ParsedChapters(parsed, chapterPages)
    }

    private fun prepareSourceChapters(chapters: List<SChapter>): List<SChapter> {
        chapters.forEachIndexed { index, chapter ->
            if (chapter.chapter_number < 0) {
                chapter.chapter_number = (index + 1).toFloat()
            }
        }
        // LNReader returns oldest-first; Mihon sources and sourceOrder expect newest-first.
        return chapters.reversed()
    }

    private fun parseStringList(value: JsonElement?): String? = value?.canonicalStringList()
        ?.joinToString(", ") { it.decodeEntities() }
        ?.let(::stripInvalidChars)?.trim()?.ifBlank { null }

    private data class ParsedChapterList(
        val chapters: List<SChapter>,
        val structure: NovelStructure,
    )

    private data class ParsedChapters(
        val chapters: List<SChapter>,
        val chapterPages: Map<String, String>,
    )

    /** Source adapters normalize release dates before crossing the canonical V3 boundary. */
    private fun parseReleaseTime(value: String): Long = runCatching {
        java.time.Instant.parse(value).toEpochMilli()
    }.getOrDefault(0L)

    private fun parseFilterSuggestions(jsonResult: String): List<FilterSuggestion> {
        val element = runCatching { json.parseToJsonElement(jsonResult) }.getOrNull() ?: return emptyList()
        val envelope = element as? JsonObject ?: return emptyList()
        return canonicalInputOptions(envelope["suggestions"]).map { (label, value) ->
            FilterSuggestion(label = label, value = value)
        }
    }

    private fun parseFiltersFromJson(jsonResult: String): FilterList {
        try {
            val element = nativePluginInputs(json.parseToJsonElement(jsonResult).jsonObject)
            val filters = mutableListOf<Filter<*>>()

            element.forEach { (key, value) ->
                parseFilterObject(key, value.jsonObject, filters)
            }

            return FilterList(filters)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "Failed to parse filters (${e::class.simpleName})" }
            return FilterList()
        }
    }

    // Custom filter classes that store both label and value

    /** Picker filter that stores label-value pairs */
    class JsSelectFilter(
        name: String,
        val key: String,
        val options: List<Pair<String, String>>, // Pair of (label, value)
        defaultIndex: Int = 0,
    ) : Filter.Select<String>(name, options.map { it.first }.toTypedArray(), defaultIndex) {
        /** Get the selected option's value (not label) */
        fun selectedValue(): String = options.getOrNull(state)?.second ?: ""
    }

    /** Checkbox group filter where each checkbox has a label and value */
    class JsCheckboxGroup(
        name: String,
        val key: String,
        val checkboxes: List<JsCheckbox>,
    ) : Filter.Group<JsCheckbox>(name, checkboxes) {
        /** Get list of selected values */
        fun selectedValues(): List<String> = state.filter { it.state }.map { it.value }
    }

    /** Single checkbox with associated value */
    class JsCheckbox(
        val label: String,
        val value: String,
    ) : Filter.CheckBox(label)

    /** TriState checkbox group for include/exclude functionality */
    class JsTriStateGroup(
        name: String,
        val key: String,
        val triStates: List<JsTriState>,
    ) : Filter.Group<JsTriState>(name, triStates) {
        /** Get included values */
        fun includedValues(): List<String> = state.filter { it.isIncluded() }.map { it.value }

        /** Get excluded values */
        fun excludedValues(): List<String> = state.filter { it.isExcluded() }.map { it.value }
    }

    /** Single TriState checkbox with associated value */
    class JsTriState(
        val label: String,
        val value: String,
    ) : Filter.TriState(label)

    /** Text input filter that stores the original JSON key */
    class JsTextFilter(
        name: String,
        override val key: String,
        defaultValue: String = "",
        autocomplete: Boolean = false,
    ) : Filter.Text(name, defaultValue, key, autocomplete)

    /** Multi-value free-text filter; each chip is one value the plugin receives unchanged. */
    class JsMultiTextFilter(
        name: String,
        override val key: String,
        defaultValues: List<String> = emptyList(),
        autocomplete: Boolean = false,
    ) : Filter.MultiText(name, defaultValues, key, autocomplete)

    /** Switch filter that stores the original JSON key */
    class JsSwitchFilter(
        name: String,
        val key: String,
        defaultValue: Boolean = false,
    ) : Filter.CheckBox(name, defaultValue)

    private fun parseFilterObject(key: String, filterObj: JsonObject, filters: MutableList<Filter<*>>) {
        val type = filterObj["type"].canonicalString()
        val label = filterObj["label"].canonicalString()

        when (type) {
            "Unsupported" -> {
                val reason = filterObj["reason"]?.jsonPrimitive?.content ?: "TODO: Unsupported filter"
                filters.add(Filter.Header("$label\n$reason"))
            }
            "Text" -> {
                val defaultValue = filterObj["value"].canonicalString()
                val autocomplete = filterObj["autocomplete"]?.canonicalBoolean() ?: false
                filters.add(JsTextFilter(label, key, defaultValue, autocomplete))
            }

            "MultiText" -> {
                val defaultValues = filterObj["value"].canonicalStringList()
                val autocomplete = filterObj["autocomplete"]?.canonicalBoolean() ?: false
                filters.add(JsMultiTextFilter(label, key, defaultValues, autocomplete))
            }

            "Picker" -> {
                val options = canonicalInputOptions(filterObj["options"])
                val defaultValue = filterObj["value"].canonicalString()
                val defaultIndex = options.indexOfFirst { it.second == defaultValue }
                require(defaultIndex >= 0) { "Invalid effective picker value" }

                filters.add(JsSelectFilter(label, key, options, defaultIndex))
            }

            "Checkbox" -> {
                val options = canonicalInputOptions(filterObj["options"]).map { (label, value) ->
                    JsCheckbox(label, value)
                }
                val defaultValues = filterObj["value"].canonicalStringList().toSet()

                // Set initial state for checkboxes
                options.forEach { checkbox ->
                    checkbox.state = checkbox.value in defaultValues
                }

                filters.add(JsCheckboxGroup(label, key, options))
            }

            "Switch" -> {
                val defaultValue = filterObj["value"].canonicalBoolean()
                filters.add(JsSwitchFilter(label, key, defaultValue))
            }

            "XCheckbox" -> {
                val options = canonicalInputOptions(filterObj["options"]).map { (label, value) ->
                    JsTriState(label, value)
                }
                val defaultValueObj = filterObj["value"]?.jsonObject
                    ?: throw IllegalArgumentException("Invalid effective exclusion values")
                val includeValues = defaultValueObj["include"].canonicalStringList().toSet()
                val excludeValues = defaultValueObj["exclude"].canonicalStringList().toSet()

                // Set initial state using Filter.TriState constants
                options.forEach { triState ->
                    triState.state = when (triState.value) {
                        in includeValues -> Filter.TriState.STATE_INCLUDE
                        in excludeValues -> Filter.TriState.STATE_EXCLUDE
                        else -> Filter.TriState.STATE_IGNORE
                    }
                }

                filters.add(JsTriStateGroup(label, key, options))
            }
        }
    }

    /** Text-only consumers (export/translation) cannot consume a checkpoint. */
    override suspend fun fetchPageText(page: Page): String = fetchChapterContent(page).also {
        it.requireDownloadable()
    }.html

    override suspend fun fetchChapterContent(page: Page): ChapterContent = withContext(Dispatchers.IO) {
        checkCurrent(partition())
        // If the page already has text content (set by getPageList), return it directly
        if (!page.text.isNullOrBlank()) {
            return@withContext page.chapterContent!!
        }

        // Validate URL before calling plugin - avoid fetching base URL with empty path
        if (page.url.isBlank()) {
            logcat(LogPriority.WARN) { "[$id] fetchPageText: page.url is blank, cannot parse chapter" }
            throw IllegalStateException("Chapter content unavailable (empty URL)")
        }

        try {
            fetchChapterCached(page.url, page.workPath, page.contentHints)
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "Error fetching plugin chapter (${e.javaClass.simpleName})" }
            throw e
        }
    }
}

class JsSourceListingException(pluginName: String, cause: Exception) :
    Exception("Could not load the listing from $pluginName", cause)
