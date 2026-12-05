package eu.kanade.tachiyomi.jsplugin.source

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.data.coil.isUnavailableCover
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.resolveJsPluginSite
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
import eu.kanade.tachiyomi.util.lang.normalizeHtmlDescription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelStructure
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeoutException

/**
 * A CatalogueSource implementation backed by a JavaScript plugin.
 * Executes LNReader-compatible plugins through the headless Hermes runtime.
 */
class JsSource(
    private val installedPlugin: InstalledJsPlugin,
) : CatalogueSource, ConfigurableSource, PagedNovelSource {

    private val plugin: JsPlugin = installedPlugin.plugin
    private val jsCode: String = installedPlugin.code
    private val hermesRuntime: JsRuntime = Injekt.get()
    private val applicationScope: CoroutineScope = Injekt.get()
    private val domainForwarding = Injekt.get<NetworkHelper>().domainForwarding

    private val json = Json { ignoreUnknownKeys = true }
    private val hermesLoadMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Identifies this plugin's context inside the runtime, which holds one per key.
     *
     * The plugin id, not something per-instance: loading the same plugin twice then has to mean
     * replacing its context rather than opening a second one, so an update is idempotent and an
     * uninstall has exactly one thing to release. Keying per instance also let a new source inherit
     * a dead one's context, since `identityHashCode` is reused once its object is collected.
     */
    internal val runtimeKey: String = plugin.id

    @Volatile private var isLoadedInHermes = false

    @Volatile private var imageRequestInit = JsImageRequestInit()

    @Volatile private var webStorageUtilized = false

    val allowsInfiniteScroll: Boolean
        get() = plugin.allowsInfiniteScroll()

    val allowsPagedReading: Boolean
        get() = plugin.allowsPagedReading()

    // parseNovel details and chapter list share one response.
    private val chaptersCache = java.util.concurrent.ConcurrentHashMap<String, Pair<List<SChapter>, Long>>()
    private val novelStructures = java.util.concurrent.ConcurrentHashMap<String, NovelStructure>()

    // Short so a manual details/chapter-list refresh actually refetches.
    private val cacheTimeout = 60_000L

    // getMangaDetails and getChapterList both map to one plugin.parseNovel; parseChapter serves
    // reader, translation and download paths. Mutex makes concurrent callers share one fetch.
    private val parseNovelCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
    private val parseNovelMutex = kotlinx.coroutines.sync.Mutex()
    private val pageCache = java.util.concurrent.ConcurrentHashMap<String, Pair<List<SChapter>, Long>>()
    private val parsePageMutex = kotlinx.coroutines.sync.Mutex()
    private val chapterTextCache = java.util.concurrent.ConcurrentHashMap<String, Pair<ChapterContent, Long>>()
    private val chapterTextMutex = kotlinx.coroutines.sync.Mutex()

    // inferHasNextPage probe result, reused when the user pages forward.
    private val browseProbeCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    private data class BrowseCall(
        val method: String,
        val payload: JsonObject,
    ) {
        val cacheKey: String = "$method\u0000$payload"
    }

    // Raw JSON of plugin.filters / plugin.pluginSettings. Static per plugin version.
    @Volatile private var filtersJsonCache: String? = null

    @Volatile private var pluginSettingsJsonCache: String? = null

    companion object {
        private const val BROWSE_PROBE_TTL_MS = 60_000L
        private const val PLUGIN_CALL_TIMEOUT_MS = 90_000L
        private const val FILTER_SUGGESTION_TIMEOUT_MS = 5_000L

        /** Parse the LNReader array or the compatible host envelope without treating malformed data as empty. */
        internal fun parseBrowseResponse(jsonResult: String): ParsedBrowseResponse {
            require(jsonResult.isNotBlank() && jsonResult != "null") { "Browse response is empty" }

            val parsed = Json.parseToJsonElement(jsonResult)
            val (novels, hasNextPage) = when (parsed) {
                is JsonArray -> parsed to null
                is JsonObject -> {
                    val rows = (parsed["novels"] ?: parsed["results"]) as? JsonArray
                        ?: throw IllegalArgumentException("Browse response has no novel list")
                    val hasNext = when (val value = parsed["hasNextPage"]) {
                        null, JsonNull -> null
                        is JsonPrimitive ->
                            value.booleanOrNull
                                ?: value.contentOrNull?.toBooleanStrictOrNull()
                                ?: throw IllegalArgumentException("Browse response has invalid pagination")
                        else -> throw IllegalArgumentException("Browse response has invalid pagination")
                    }
                    rows to hasNext
                }
                else -> throw IllegalArgumentException("Browse response is not a novel list")
            }

            val rows = novels.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.asStringOrNull()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val path = obj["path"]?.asStringOrNull()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                ParsedBrowseNovel(
                    name = name,
                    path = path,
                    cover = obj["cover"]?.asStringOrNull(),
                    author = obj["author"]?.asStringOrNull(),
                )
            }

            require(novels.isEmpty() || rows.isNotEmpty()) {
                "Browse response contains no valid novel entries"
            }
            return ParsedBrowseResponse(rows, hasNextPage)
        }

        private fun JsonElement.asStringOrNull(): String? =
            (this as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** Only this operation's own deadline becomes a retryable failure, never its caller's cancellation. */
        internal suspend fun callBrowseWithTimeout(
            timeoutMillis: Long = PLUGIN_CALL_TIMEOUT_MS,
            action: suspend () -> String,
        ): String = withTimeoutOrNull(timeoutMillis) { action() } ?: run {
            currentCoroutineContext().ensureActive()
            throw TimeoutException("Plugin listing call timed out")
        }

        private val HTML_TAG_REGEX = Regex(
            "<(?:p|div|br|span|h[1-6]|ul|ol|li|a|img|table|blockquote|strong|em|b|i|code)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val DOUBLE_ENCODED_ENTITY_REGEX = Regex(
            "&amp;([a-zA-Z][a-zA-Z0-9]{1,30}|#[0-9]{1,7}|#x[0-9a-fA-F]{1,6});",
        )

        /** True when [text] contains structural or inline HTML tags. */
        internal fun looksLikeHtml(text: String): Boolean =
            HTML_TAG_REGEX.containsMatchIn(text)

        /**
         * Normalize raw chapter text extracted from a JS plugin response.
         *
         * - Plain text: fully unescape all HTML entities so `&lt;D&gt;` → `<D>`.
         *   The viewer's `escapeHtml` re-encodes them correctly for display.
         * - HTML: fix only double-encoded entities (`&amp;lt;` → `&lt;`) without
         *   destroying HTML structure (full unescape would turn `&lt;tag&gt;` into a
         *   real `<tag>` element).
         */
        internal fun normalizePluginContent(raw: String): String =
            if (!looksLikeHtml(raw)) {
                org.jsoup.parser.Parser.unescapeEntities(raw, false)
            } else {
                fixDoubleEncodedEntities(raw)
            }

        /** Keep LNReader Markdown intact while converting summaries that are actually HTML. */
        internal fun normalizePluginDescription(raw: String?): String? = raw
            ?.let { if (looksLikeHtml(it)) normalizeHtmlDescription(it) else it }
            ?.let(::stripInvalidChars)
            ?.trim()
            ?.ifBlank { null }

        /** Fixes `&amp;lt;` → `&lt;`, `&amp;nbsp;` → `&nbsp;`, etc. for HTML content. */
        internal fun fixDoubleEncodedEntities(html: String): String {
            if (!html.contains("&amp;")) return html
            return html.replace(DOUBLE_ENCODED_ENTITY_REGEX) { "&${it.groupValues[1]};" }
        }

        private val INVALID_CHARS = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")

        /** Remove control chars that break XML serialization and SAF file/folder names. */
        internal fun stripInvalidChars(text: String): String =
            if (text.isEmpty()) text else INVALID_CHARS.replace(text, "")
    }

    internal data class ParsedBrowseResponse(
        val novels: List<ParsedBrowseNovel>,
        val hasNextPage: Boolean?,
    )

    internal data class ParsedBrowseNovel(
        val name: String,
        val path: String,
        val cover: String?,
        val author: String?,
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
        if (fetchChapters && chapters.isEmpty() && novelStructures[manga.url]?.layout == NovelLayout.PAGED) {
            chaptersCache.remove(manga.url)
            parseNovelCache.remove(manga.url)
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

    override fun getNovelStructure(mangaUrl: String): NovelStructure? = novelStructures[mangaUrl]

    override suspend fun getPage(
        mangaUrl: String,
        page: String,
        forceRefresh: Boolean,
    ): List<SChapter> = withContext(Dispatchers.IO) {
        val path = mangaUrl
        val cacheKey = "$path\u0000$page"
        val requestedAt = System.currentTimeMillis()
        parsePageMutex.withLock {
            val now = System.currentTimeMillis()
            pageCache[cacheKey]?.takeIf { cached ->
                if (forceRefresh) cached.second >= requestedAt else now - cached.second < cacheTimeout
            }?.let { return@withLock it.first }

            ensureLoadedInHermes()
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("path", path)
                put("page", page)
            }.toString()
            val result = withTimeout(PLUGIN_CALL_TIMEOUT_MS) {
                hermesRuntime.call("plugin.parsePage", payload)
            }
            val chapters = prepareSourceChapters(parsePageChapters(result, page))
            pageCache[cacheKey] = chapters to System.currentTimeMillis()
            trimPageCache()
            chapters
        }
    }

    // Visible name of the source with language and JS marker
    override fun toString(): String = "$name (${lang.uppercase()}) (JS)"

    @Volatile
    var baseUrl: String = resolveJsPluginSite(metadataSite = plugin.site, code = jsCode)
        private set

    val iconUrl: String = plugin.iconUrl
    val version: String = plugin.version
    val customCSS: String get() = installedPlugin.customCSS
    val customJS: String get() = installedPlugin.customJS

    suspend fun getCurrentBaseUrl(): String {
        ensureLoadedInHermes()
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
            runCatching { hermesRuntime.call("plugin.unload", payload) }
            isLoadedInHermes = false
        }
    }

    /** True when this source was built from the same plugin version and code. */
    fun isSamePlugin(other: InstalledJsPlugin): Boolean =
        installedPlugin.installedVersion == other.installedVersion &&
            installedPlugin.code == other.code &&
            installedPlugin.customCSS == other.customCSS &&
            installedPlugin.customJS == other.customJS

    /** Execute one typed plugin RPC and return its JSON result. */
    private suspend fun callPlugin(method: String, payload: JsonObject): String {
        ensureLoadedInHermes()
        return withTimeout(PLUGIN_CALL_TIMEOUT_MS) {
            hermesRuntime.call(method, payload.toString())
        }
    }

    private suspend fun callBrowsePlugin(call: BrowseCall): String {
        ensureLoadedInHermes()
        return callBrowseWithTimeout {
            hermesRuntime.call(call.method, call.payload.toString())
        }
    }

    private suspend fun ensureLoadedInHermes() {
        if (isLoadedInHermes) return
        hermesLoadMutex.withLock {
            if (isLoadedInHermes) return
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("code", jsCode)
            }.toString()
            val loadedPlugin = hermesRuntime.call("plugin.load", payload)
            applyRuntimeMetadata(json.parseToJsonElement(loadedPlugin).jsonObject)
            isLoadedInHermes = true
        }
    }

    suspend fun getImageRequestInit(): JsImageRequestInit {
        ensureLoadedInHermes()
        return imageRequestInit
    }

    fun currentImageRequestInit(): JsImageRequestInit = imageRequestInit

    suspend fun usesWebStorage(): Boolean {
        ensureLoadedInHermes()
        return webStorageUtilized
    }

    fun saveWebStorageSnapshot(snapshotJson: String) {
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                ensureLoadedInHermes()
                val snapshot = json.parseToJsonElement(decodeJsonStringIfQuoted(snapshotJson)).jsonObject
                val payload = buildJsonObject {
                    put("id", pluginId)
                    put("key", runtimeKey)
                    put("localStorage", snapshot["localStorage"] as? JsonObject ?: JsonObject(emptyMap()))
                    put("sessionStorage", snapshot["sessionStorage"] as? JsonObject ?: JsonObject(emptyMap()))
                }.toString()
                hermesRuntime.call("plugin.webStorageSet", payload)
            }.onFailure {
                logcat(LogPriority.ERROR, it) { "[$pluginId] Could not save WebView storage" }
            }
        }
    }

    private fun applyRuntimeMetadata(metadata: JsonObject) {
        metadata["site"]
            ?.jsonPrimitive
            ?.content
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.isNotBlank() }
            ?.let { baseUrl = it }

        webStorageUtilized = metadata["webStorageUtilized"]?.jsonPrimitive?.booleanOrNull == true
        val requestInit = metadata["imageRequestInit"] as? JsonObject
        val headers = (requestInit?.get("headers") as? JsonObject)
            ?.mapValues { (_, value) -> value.jsonPrimitive.content }
            .orEmpty()
        imageRequestInit = JsImageRequestInit(
            method = requestInit?.get("method")?.jsonPrimitive?.content,
            headers = headers,
            body = requestInit?.get("body")?.jsonPrimitive?.content,
        )
    }

    private suspend fun refreshRuntimeMetadata() {
        val metadata = callPlugin(
            "plugin.metadata",
            buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
            },
        )
        applyRuntimeMetadata(json.parseToJsonElement(metadata).jsonObject)
    }

    suspend fun resolveUrl(path: String, isNovel: Boolean = false): String {
        ensureLoadedInHermes()
        val payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("path", path)
            put("isNovel", isNovel)
        }.toString()
        val result = withTimeout(PLUGIN_CALL_TIMEOUT_MS) {
            hermesRuntime.call("plugin.resolveUrl", payload)
        }
        val resolvedUrl = json.parseToJsonElement(result)
            .jsonObject["url"]
            ?.jsonPrimitive
            ?.content
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Plugin \"$pluginId\" returned an empty URL")
        return domainForwarding.rewrite(resolvedUrl, fromJsPlugin = true)
    }

    private suspend fun getPluginSetting(key: String): JsonElement? {
        ensureLoadedInHermes()
        val payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("storageKey", key)
        }.toString()
        return hermesRuntime.call("plugin.storageGet", payload)
            .takeUnless { it == "null" }
            ?.let(json::parseToJsonElement)
    }

    private suspend fun setPluginSetting(key: String, value: JsonElement) {
        ensureLoadedInHermes()
        val payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("storageKey", key)
            put("value", value)
        }.toString()
        hermesRuntime.call("plugin.storageSet", payload)
        refreshRuntimeMetadata()
    }

    /**
     * Execute a browse method call, consuming a matching inferHasNextPage probe result if one
     * is pending so paging forward doesn't refetch the page the probe already pulled.
     */
    private fun popularBrowseCall(
        page: Int,
        showLatestNovels: Boolean,
        filters: JsonObject? = null,
    ) = BrowseCall(
        method = "plugin.popularNovels",
        payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("page", page)
            put("showLatestNovels", showLatestNovels)
            filters?.let { put("filters", it) }
        },
    )

    private fun searchBrowseCall(query: String, page: Int) = BrowseCall(
        method = "plugin.searchNovels",
        payload = buildJsonObject {
            put("id", pluginId)
            put("key", runtimeKey)
            put("query", query)
            put("page", page)
        },
    )

    private suspend fun executeBrowseMethod(call: BrowseCall): String {
        browseProbeCache.remove(call.cacheKey)?.let { (cached, ts) ->
            if (System.currentTimeMillis() - ts < BROWSE_PROBE_TTL_MS) {
                return cached
            }
        }
        return callBrowsePlugin(call)
    }

    // CatalogueSource implementation

    override suspend fun getPopularManga(page: Int): MangasPage = withContext(Dispatchers.IO) {
        executeListing("popular novels") {
            val currentResult = executeBrowseMethod(popularBrowseCall(page, showLatestNovels = false))
            val parsed = parseMangasPage(currentResult)
            inferHasNextPage(
                currentPage = page,
                current = parsed,
                callForPage = { probePage -> popularBrowseCall(probePage, showLatestNovels = false) },
            )
        }
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = withContext(Dispatchers.IO) {
        executeListing("latest novels") {
            val currentResult = executeBrowseMethod(popularBrowseCall(page, showLatestNovels = true))
            val parsed = parseMangasPage(currentResult)
            inferHasNextPage(
                currentPage = page,
                current = parsed,
                callForPage = { probePage -> popularBrowseCall(probePage, showLatestNovels = true) },
            )
        }
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage = withContext(
        Dispatchers.IO,
    ) {
        executeListing("search novels") {
            // Determine if non-default filters are present
            val hasActiveFilters = filters.isNotEmpty() && filters.any { filter ->
                when (filter) {
                    is JsSelectFilter -> filter.state != 0
                    is JsCheckboxGroup -> filter.selectedValues().isNotEmpty()
                    is JsTriStateGroup -> filter.includedValues().isNotEmpty() || filter.excludedValues().isNotEmpty()
                    is JsSwitchFilter -> filter.state
                    is JsTextFilter -> filter.state.isNotBlank()
                    is Filter.MultiText -> filter.state.isNotEmpty()
                    is Filter.CheckBox -> filter.state
                    is Filter.Text -> filter.state.isNotBlank()
                    else -> false
                }
            }

            if (query.isNotBlank()) {
                // Use searchNovels for text search
                val currentResult = executeBrowseMethod(searchBrowseCall(query, page))
                val parsed = parseMangasPage(currentResult)
                inferHasNextPage(
                    currentPage = page,
                    current = parsed,
                    callForPage = { probePage -> searchBrowseCall(query, probePage) },
                )
            } else if (hasActiveFilters) {
                // Use popularNovels with user-modified filters
                val filterValues = convertFiltersToJson(filters)
                val currentResult = executeBrowseMethod(
                    popularBrowseCall(page, showLatestNovels = false, filters = filterValues),
                )
                val parsed = parseMangasPage(currentResult)
                inferHasNextPage(
                    currentPage = page,
                    current = parsed,
                    callForPage = { probePage ->
                        popularBrowseCall(probePage, showLatestNovels = false, filters = filterValues)
                    },
                )
            } else {
                // Default to popular with plugin's original filters
                val currentResult = executeBrowseMethod(popularBrowseCall(page, showLatestNovels = false))
                val parsed = parseMangasPage(currentResult)
                inferHasNextPage(
                    currentPage = page,
                    current = parsed,
                    callForPage = { probePage -> popularBrowseCall(probePage, showLatestNovels = false) },
                )
            }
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
     * Convert Tsundoku FilterList back to JS filter object format for plugin.
     * Uses JsonObject builder to avoid kotlinx.serialization issues with Map<String, Any>.
     */
    private fun convertFiltersToJson(filters: FilterList): JsonObject {
        val filterEntries = mutableMapOf<String, JsonElement>()

        filters.forEach { filter ->
            when (filter) {
                is JsSelectFilter -> {
                    filterEntries[filter.key] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("Picker"),
                            "value" to JsonPrimitive(filter.selectedValue()),
                        ),
                    )
                }
                is JsCheckboxGroup -> {
                    filterEntries[filter.key] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("Checkbox"),
                            "value" to JsonArray(filter.selectedValues().map { JsonPrimitive(it) }),
                        ),
                    )
                }
                is JsTriStateGroup -> {
                    filterEntries[filter.key] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("XCheckbox"),
                            "value" to JsonObject(
                                mapOf(
                                    "include" to JsonArray(filter.includedValues().map { JsonPrimitive(it) }),
                                    "exclude" to JsonArray(filter.excludedValues().map { JsonPrimitive(it) }),
                                ),
                            ),
                        ),
                    )
                }
                is JsSwitchFilter -> {
                    filterEntries[filter.key] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("Switch"),
                            "value" to JsonPrimitive(filter.state),
                        ),
                    )
                }
                is Filter.CheckBox -> {
                    filterEntries[filter.name] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("Switch"),
                            "value" to JsonPrimitive(filter.state),
                        ),
                    )
                }
                is JsTextFilter -> {
                    filterEntries[filter.key] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("Text"),
                            "value" to JsonPrimitive(filter.state),
                        ),
                    )
                }
                is Filter.MultiText -> {
                    filterEntries[filter.key ?: filter.name] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("MultiText"),
                            "value" to JsonArray(filter.state.map { JsonPrimitive(it) }),
                        ),
                    )
                }
                is Filter.Text -> {
                    filterEntries[filter.name] = JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("Text"),
                            "value" to JsonPrimitive(filter.state),
                        ),
                    )
                }
                else -> {
                    // Ignore other filter types (headers, separators)
                }
            }
        }

        return JsonObject(filterEntries)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            // parseNovelCached dedupes the fetch with getChapterList; parsing the raw JSON is cheap.
            parseNovelDetails(parseNovelCached(manga.url), manga)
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
            // Check cache first
            val cached = chaptersCache[manga.url]
            val now = System.currentTimeMillis()
            if (cached != null && (now - cached.second) < cacheTimeout) {
                return@withContext cached.first
            }

            val result = parseNovelCached(manga.url)
            val parsed = parseChapterList(result)
            val chapters = prepareSourceChapters(parsed.chapters)
            novelStructures[manga.url] = parsed.structure

            // Cache the result
            chaptersCache[manga.url] = chapters to now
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
        val result = filtersJsonCache ?: return FilterList()
        return parseFiltersFromJson(result)
    }

    suspend fun getFilterListAsync(): FilterList {
        return try {
            val result = filtersJsonCache
                ?: callPlugin(
                    "plugin.filters",
                    buildJsonObject {
                        put("id", pluginId)
                        put("key", runtimeKey)
                    },
                )
                    .also { filtersJsonCache = it }
            parseFiltersFromJson(result)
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
    suspend fun getFilterSuggestions(filterKey: String, query: String): List<FilterSuggestion> {
        if (filterKey.isBlank() || query.isBlank()) return emptyList()
        return try {
            ensureLoadedInHermes()
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("filterKey", filterKey)
                put("query", query)
            }.toString()
            val result = withTimeout(FILTER_SUGGESTION_TIMEOUT_MS) {
                hermesRuntime.call("plugin.filterSuggestions", payload)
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

    suspend fun setupPreferenceScreenAsync(screen: PreferenceScreen) {
        try {
            val settings = withContext(Dispatchers.IO) {
                val result = pluginSettingsJsonCache
                    ?: callPlugin(
                        "plugin.settings",
                        buildJsonObject {
                            put("id", pluginId)
                            put("key", runtimeKey)
                        },
                    )
                        .also { pluginSettingsJsonCache = it }
                val settingsJson = decodeJsonStringIfQuoted(result)
                if (settingsJson.isBlank() || settingsJson == "{}" || settingsJson == "null") {
                    return@withContext emptyList()
                }

                json.parseToJsonElement(settingsJson).jsonObject.mapNotNull { (key, value) ->
                    val setting = value as? JsonObject ?: return@mapNotNull null
                    Triple(key, setting, getPluginSetting(key))
                }
            }

            withContext(Dispatchers.Main.immediate) {
                settings.forEach { (key, settingObj, storedValue) ->
                    val label = settingObj["label"]?.jsonPrimitive?.content ?: key
                    val type = settingObj["type"]?.jsonPrimitive?.content ?: "Text"

                    when (type) {
                        "Switch" -> {
                            val defaultValue = settingObj["value"]?.jsonPrimitive?.let {
                                it.booleanOrNull ?: it.content.toBooleanStrictOrNull()
                            } ?: false
                            val checked = storedValue?.jsonPrimitive?.let {
                                it.booleanOrNull ?: it.content.toBooleanStrictOrNull()
                            } ?: defaultValue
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
                            pref.isChecked = checked
                        }
                        "Text" -> {
                            val defaultValue = settingObj["value"]?.jsonPrimitive?.content ?: ""
                            val storedText = storedValue?.jsonPrimitive?.content ?: defaultValue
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
                            pref.text = storedText
                            pref.summary = storedText
                        }
                        "Select" -> {
                            val options = settingObj["options"]?.jsonArray
                                ?.mapNotNull { it as? JsonObject }
                                ?.mapNotNull { option ->
                                    val value = option["value"]?.jsonPrimitive?.content ?: return@mapNotNull null
                                    val optionLabel = option["label"]?.jsonPrimitive?.content ?: value
                                    optionLabel to value
                                }
                                .orEmpty()
                            if (options.isEmpty()) return@forEach

                            val allowedValues = options.map { it.second }.toSet()
                            val defaultValue = settingObj["value"]?.jsonPrimitive?.content
                                ?.takeIf(allowedValues::contains)
                                ?: options.first().second
                            val selectedValue = storedValue?.jsonPrimitive?.content
                                ?.takeIf(allowedValues::contains)
                                ?: defaultValue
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
                            pref.value = selectedValue
                        }
                        "CheckboxGroup" -> {
                            val options = settingObj["options"]?.jsonArray
                                ?.mapNotNull { it as? JsonObject }
                                ?.mapNotNull { option ->
                                    val value = option["value"]?.jsonPrimitive?.content ?: return@mapNotNull null
                                    val optionLabel = option["label"]?.jsonPrimitive?.content ?: value
                                    optionLabel to value
                                }
                                .orEmpty()
                            if (options.isEmpty()) return@forEach

                            val allowedValues = options.map { it.second }.toSet()
                            val defaultValues = (settingObj["value"] as? JsonArray)
                                ?.mapNotNull { it.jsonPrimitive.content.takeIf(allowedValues::contains) }
                                ?.toSet()
                                .orEmpty()
                            val selectedValues = (storedValue as? JsonArray)
                                ?.mapNotNull { it.jsonPrimitive.content.takeIf(allowedValues::contains) }
                                ?.toSet()
                                ?: defaultValues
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
                            pref.values = selectedValues
                        }
                    }
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error setting up preference screen for ${plugin.name}" }
        }
    }

    private fun anyToJsonElement(any: Any?): JsonElement {
        return when (any) {
            null -> kotlinx.serialization.json.JsonNull
            is Boolean -> JsonPrimitive(any)
            is Number -> JsonPrimitive(any)
            is String -> JsonPrimitive(any)
            is List<*> -> JsonArray(any.map { anyToJsonElement(it) })
            is Map<*, *> -> JsonObject(any.entries.associate { (k, v) -> (k.toString()) to anyToJsonElement(v) })
            else -> JsonPrimitive(any.toString())
        }
    }

    private fun decodeJsonStringIfQuoted(jsonValue: String): String {
        if (jsonValue.isBlank() || jsonValue == "null") return ""
        return try {
            val el = json.parseToJsonElement(jsonValue)
            if (el is JsonPrimitive && el.isString) el.content else jsonValue
        } catch (_: Exception) {
            jsonValue
        }
    }

    /** plugin.parseNovel with raw-result caching and in-flight dedup. */
    private suspend fun parseNovelCached(mangaUrl: String): String {
        val path = mangaUrl
        return parseNovelMutex.withLock {
            val now = System.currentTimeMillis()
            parseNovelCache[path]?.takeIf { (now - it.second) < cacheTimeout }?.let { return@withLock it.first }
            ensureLoadedInHermes()
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("path", path)
            }.toString()
            val result = withTimeout(PLUGIN_CALL_TIMEOUT_MS) {
                hermesRuntime.call("plugin.parseNovel", payload)
            }
            parseNovelCache[path] = result to now
            trimRawCache(parseNovelCache)
            result
        }
    }

    /**
     * Drops the cached chapter HTML for [chapterUrl] so the next [fetchPageText] hits the plugin.
     * Takes the same lock as the parse so an in-flight fetch can't repopulate a stale entry after
     * the eviction.
     */
    suspend fun invalidateChapterText(chapterUrl: String) {
        chapterTextMutex.withLock { chapterTextCache.remove(chapterUrl) }
    }

    /** plugin.parseChapter with raw-result caching and in-flight dedup. */
    private suspend fun parseChapterCached(chapterUrl: String): ChapterContent {
        val path = chapterUrl
        return chapterTextMutex.withLock {
            val now = System.currentTimeMillis()
            chapterTextCache[path]?.takeIf { (now - it.second) < cacheTimeout }?.let { return@withLock it.first }
            ensureLoadedInHermes()
            val payload = buildJsonObject {
                put("id", pluginId)
                put("key", runtimeKey)
                put("path", path)
            }.toString()
            val result = withTimeout(PLUGIN_CALL_TIMEOUT_MS) {
                hermesRuntime.call("plugin.parseChapter", payload)
            }
            val content = json.decodeFromString<ChapterContent>(result)
            if (!content.noCache && !content.isCheckpoint) {
                chapterTextCache[path] = content to now
            }
            trimRawCache(chapterTextCache)
            content
        }
    }

    /** Keep raw caches small; chapter HTML payloads can be large. */
    private fun <T> trimRawCache(cache: java.util.concurrent.ConcurrentHashMap<String, Pair<T, Long>>) {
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

    // Parsing helpers

    private fun String.decodeEntities(): String {
        return stripInvalidChars(org.jsoup.parser.Parser.unescapeEntities(this, true))
    }

    private fun normalizeCoverUrl(raw: String?): String? {
        val trimmed = raw?.trim()
        if (trimmed.isNullOrEmpty() || trimmed == "null") return null
        val resolved = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("/") -> baseUrl + trimmed // baseUrl has no trailing slash
            else -> "$baseUrl/$trimmed"
        }
        return resolved.takeUnless(::isUnavailableCover)
    }

    private fun parseMangasPage(jsonResult: String): MangasPage {
        val parsed = parseBrowseResponse(jsonResult)
        val mangas = parsed.novels.map { novel ->
            SManga.create().apply {
                title = novel.name.decodeEntities()
                url = novel.path
                thumbnail_url = normalizeCoverUrl(novel.cover)
                author = novel.author?.decodeEntities()
            }
        }

        // Use explicit hasNextPage if provided by plugin; otherwise use heuristic
        val hasNext = parsed.hasNextPage
            ?: (mangas.size >= 20)
        return MangasPage(mangas, hasNext)
    }

    private suspend fun inferHasNextPage(
        currentPage: Int,
        current: MangasPage,
        callForPage: (Int) -> BrowseCall,
    ): MangasPage {
        if (current.hasNextPage || current.mangas.isEmpty()) {
            return current
        }

        val probePage = currentPage + 1
        return try {
            val probeCall = callForPage(probePage)
            val nextResult = callBrowsePlugin(probeCall)
            val nextParsed = parseMangasPage(nextResult)
            currentCoroutineContext().ensureActive()
            // Save so paging to probePage serves this result instead of refetching it.
            // Evict oldest under lock so a concurrent probe's fresh entry isn't wiped.
            synchronized(browseProbeCache) {
                while (browseProbeCache.size > 4) {
                    val oldest = browseProbeCache.minByOrNull { it.value.second }?.key ?: break
                    browseProbeCache.remove(oldest)
                }
                browseProbeCache[probeCall.cacheKey] = nextResult to System.currentTimeMillis()
            }
            MangasPage(current.mangas, nextParsed.mangas.isNotEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.WARN) { "Next-page probe failed for JS source $id; paging stays open" }
            MangasPage(current.mangas, true)
        }
    }

    private fun parseNovelDetails(jsonResult: String, existing: SManga): SManga {
        require(jsonResult != "null" && jsonResult.isNotBlank()) { "Plugin returned no novel details" }

        try {
            val obj = json.parseToJsonElement(jsonResult).jsonObject
            return SManga.create().apply {
                url = existing.url
                title = obj["name"]?.jsonPrimitive?.content?.decodeEntities() ?: existing.title
                author = obj["author"]?.jsonPrimitive?.content?.decodeEntities() ?: existing.author
                artist = obj["artist"]?.jsonPrimitive?.content?.decodeEntities()
                description = normalizePluginDescription(
                    obj["summary"]?.jsonPrimitive?.content
                        ?: obj["desc"]?.jsonPrimitive?.content
                        ?: obj["description"]?.jsonPrimitive?.content,
                )
                genre = obj["genres"]?.jsonPrimitive?.content?.decodeEntities()
                    ?: obj["tags"]?.jsonPrimitive?.content?.decodeEntities()
                    ?: obj["genre"]?.jsonPrimitive?.content?.decodeEntities()
                // Parse alternative names if available
                val altNames = obj["alternativeNames"]?.jsonPrimitive?.content?.decodeEntities()
                    ?: obj["altNames"]?.jsonPrimitive?.content?.decodeEntities()
                if (!altNames.isNullOrBlank()) {
                    altTitles = altNames.split(",", ";", "/", "|")
                        .map { it.trim() }
                        .filter { it.isNotBlank() && it != title }
                }
                thumbnail_url = normalizeCoverUrl(obj["cover"]?.jsonPrimitive?.contentOrNull)
                    ?: existing.thumbnail_url
                status = when (obj["status"]?.jsonPrimitive?.content) {
                    "Ongoing" -> SManga.ONGOING
                    "Completed" -> SManga.COMPLETED
                    "On Hiatus", "OnHiatus" -> SManga.ON_HIATUS
                    "Cancelled" -> SManga.CANCELLED
                    "Licensed" -> SManga.LICENSED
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
            throw IllegalArgumentException("[$pluginId] parseNovel returned no data")
        }

        try {
            val obj = json.parseToJsonElement(jsonResult).jsonObject
            val layout = obj["__tsundokuLayout"]?.jsonPrimitive?.content
                ?.let(NovelLayout::valueOf)
                ?: throw IllegalArgumentException("[$pluginId] parseNovel returned no layout")
            val totalPages = obj["totalPages"]?.jsonPrimitive?.content?.toLongOrNull()
                ?: throw IllegalArgumentException("[$pluginId] parseNovel returned no totalPages")
            val chaptersArray = obj["chapters"]?.jsonArray
                ?: throw IllegalArgumentException("[$pluginId] parseNovel returned no chapters")
            val parsed = parseChapters(chaptersArray)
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

    private fun parsePageChapters(jsonResult: String, page: String): List<SChapter> {
        if (jsonResult == "null" || jsonResult.isBlank()) {
            throw IllegalArgumentException("[$pluginId] parsePage returned no data")
        }
        val chapters = json.parseToJsonElement(jsonResult).jsonObject["chapters"]?.jsonArray
            ?: throw IllegalArgumentException("[$pluginId] parsePage returned no chapters")
        if (chapters.isEmpty()) {
            throw IllegalArgumentException("[$pluginId] parsePage($page) returned no chapters")
        }
        return parseChapters(chapters).chapters
    }

    private fun parseChapters(chapters: JsonArray): ParsedChapters {
        val chapterPages = linkedMapOf<String, String>()
        val parsed = chapters.mapIndexed { index, item ->
            try {
                val chapter = item.jsonObject
                val path = chapter["path"]?.jsonPrimitive?.content
                    ?: throw IllegalArgumentException("chapter path is missing")
                val page = chapter["page"]?.jsonPrimitive?.content
                    ?.let(::stripInvalidChars)
                    ?: throw IllegalArgumentException("chapter page is missing")
                chapterPages.putIfAbsent(path, page)
                SChapter.create().apply {
                    name = chapter["name"]?.jsonPrimitive?.content?.decodeEntities() ?: "Chapter ${index + 1}"
                    url = path
                    chapter["chapterNumber"]?.jsonPrimitive?.content?.toFloatOrNull()?.let {
                        chapter_number = it
                    }
                    date_upload = chapter["releaseTime"]?.jsonPrimitive?.content
                        ?.let(::parseReleaseTime)
                        ?: 0L
                    scanlator = parseScanlator(chapter["scanlator"])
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

    private fun parseScanlator(value: JsonElement?): String? =
        when (value) {
            null, JsonNull -> null
            is JsonPrimitive -> value.content
            is JsonArray -> value.joinToString(", ") { it.jsonPrimitive.content }
            else -> null
        }?.let(::stripInvalidChars)?.trim()?.ifBlank { null }

    private data class ParsedChapterList(
        val chapters: List<SChapter>,
        val structure: NovelStructure,
    )

    private data class ParsedChapters(
        val chapters: List<SChapter>,
        val chapterPages: Map<String, String>,
    )

    /**
     * Parse release time string from JS plugins.
     * Handles ISO format, "YYYY-MM-DD", locale-specific formats like "January 5, 2025",
     * and relative dates like "3 days ago".
     */
    private fun parseReleaseTime(dateStr: String): Long {
        val trimmed = dateStr.trim()
        if (trimmed.isEmpty()) return 0L

        // ISO format (contains "T")
        if (trimmed.contains("T")) {
            return try {
                java.time.Instant.parse(trimmed).toEpochMilli()
            } catch (_: Exception) {
                0L
            }
        }

        // Relative dates: "X hours/days/weeks/months/years ago"
        val relativeMatch = Regex(
            """(\d+)\s+(second|minute|hour|day|week|month|year)s?\s+ago""",
            RegexOption.IGNORE_CASE,
        )
            .find(trimmed)
        if (relativeMatch != null) {
            val amount = relativeMatch.groupValues[1].toLongOrNull() ?: return 0L
            val unit = relativeMatch.groupValues[2].lowercase()
            val millis = when (unit) {
                "second" -> amount * 1000L
                "minute" -> amount * 60_000L
                "hour" -> amount * 3_600_000L
                "day" -> amount * 86_400_000L
                "week" -> amount * 604_800_000L
                "month" -> amount * 2_592_000_000L // ~30 days
                "year" -> amount * 31_536_000_000L // ~365 days
                else -> return 0L
            }
            return System.currentTimeMillis() - millis
        }

        // Try common date formats
        val formats = listOf(
            "yyyy-MM-dd",
            "MMMM dd, yyyy",
            "MMMM d, yyyy",
            "MMM dd, yyyy",
            "MMM d, yyyy",
            "dd MMMM yyyy",
            "dd MMM yyyy",
            "dd/MM/yyyy",
            "MM/dd/yyyy",
        )
        for (format in formats) {
            try {
                return SimpleDateFormat(format, Locale.US).parse(trimmed)?.time ?: continue
            } catch (_: Exception) {
                // Try next format
            }
        }

        return 0L
    }

    private fun parseFilterSuggestions(jsonResult: String): List<FilterSuggestion> {
        val element = runCatching { json.parseToJsonElement(jsonResult) }.getOrNull() ?: return emptyList()
        val suggestions = when (element) {
            is JsonObject -> element["suggestions"] as? JsonArray
            is JsonArray -> element
            else -> null
        } ?: return emptyList()

        return suggestions.mapNotNull { suggestion ->
            val obj = suggestion as? JsonObject ?: return@mapNotNull null
            val value = obj["value"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val label = obj["label"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: value
            FilterSuggestion(label = label, value = value)
        }
    }

    private fun parseFiltersFromJson(jsonResult: String): FilterList {
        if (jsonResult == "null" || jsonResult.isBlank() || jsonResult == "{}" || jsonResult == "[]") {
            return FilterList()
        }

        try {
            val element = json.parseToJsonElement(jsonResult)
            val filters = mutableListOf<Filter<*>>()

            when (element) {
                is JsonObject -> {
                    // Object format: { "filterKey": { type: ..., label: ..., options: ... } }
                    element.forEach { (key, value) ->
                        val filterObj = value as? JsonObject ?: return@forEach
                        parseFilterObject(key, filterObj, filters)
                    }
                }
                is JsonArray -> {
                    // Array format: [ { type: ..., label: ..., options: ... }, ... ]
                    element.forEachIndexed { index, value ->
                        val filterObj = value as? JsonObject ?: return@forEachIndexed
                        parseFilterObject("filter_$index", filterObj, filters)
                    }
                }
                else -> {
                    // Invalid format
                    return FilterList()
                }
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
        val type = filterObj["type"]?.jsonPrimitive?.content
        val label = filterObj["label"]?.jsonPrimitive?.content ?: key

        when (type) {
            "Text" -> {
                val defaultValue = filterObj["value"]?.jsonPrimitive?.content ?: ""
                val autocomplete = filterObj["autocomplete"]?.jsonPrimitive?.booleanOrNull == true
                filters.add(JsTextFilter(label, key, defaultValue, autocomplete))
            }

            "MultiText" -> {
                val defaultValues = filterObj["value"]?.jsonArray?.mapNotNull { value ->
                    (value as? JsonPrimitive)?.contentOrNull
                }?.filter { it.isNotBlank() } ?: emptyList()
                val autocomplete = filterObj["autocomplete"]?.jsonPrimitive?.booleanOrNull == true
                filters.add(JsMultiTextFilter(label, key, defaultValues, autocomplete))
            }

            "Picker" -> {
                // Parse options as label-value pairs
                val options = filterObj["options"]?.jsonArray?.mapNotNull { optionEl ->
                    when (optionEl) {
                        is JsonPrimitive -> Pair(optionEl.content, optionEl.content)
                        is JsonObject -> {
                            val optLabel = optionEl["label"]?.jsonPrimitive?.content ?: ""
                            val optValue = optionEl["value"]?.jsonPrimitive?.content ?: optLabel
                            if (optLabel.isNotEmpty()) Pair(optLabel, optValue) else null
                        }
                        else -> null
                    }
                } ?: emptyList()

                // Get default value and find its index
                val defaultValue = filterObj["value"]?.jsonPrimitive?.content
                val defaultIndex = if (defaultValue != null) {
                    options.indexOfFirst { it.second == defaultValue }.takeIf { it >= 0 } ?: 0
                } else {
                    0
                }

                filters.add(JsSelectFilter(label, key, options, defaultIndex))
            }

            "Checkbox" -> {
                // CheckboxGroup: array of checkboxes
                val options = filterObj["options"]?.jsonArray?.mapNotNull { optionEl ->
                    when (optionEl) {
                        is JsonPrimitive -> JsCheckbox(optionEl.content, optionEl.content)
                        is JsonObject -> {
                            val optLabel = optionEl["label"]?.jsonPrimitive?.content ?: ""
                            val optValue = optionEl["value"]?.jsonPrimitive?.content ?: optLabel
                            if (optLabel.isNotEmpty()) JsCheckbox(optLabel, optValue) else null
                        }
                        else -> null
                    }
                } ?: emptyList()

                // Get default selected values
                val defaultValues = filterObj["value"]?.jsonArray?.mapNotNull {
                    it.jsonPrimitive.content
                }?.toSet() ?: emptySet()

                // Set initial state for checkboxes
                options.forEach { checkbox ->
                    checkbox.state = checkbox.value in defaultValues
                }

                filters.add(JsCheckboxGroup(label, key, options))
            }

            "Switch" -> {
                val defaultValue = filterObj["value"]?.jsonPrimitive?.let {
                    it.content.toBooleanStrictOrNull() ?: (it.content == "true")
                } ?: false
                filters.add(JsSwitchFilter(label, key, defaultValue))
            }

            "XCheckbox" -> {
                // ExcludableCheckboxGroup: TriState checkboxes for include/exclude
                val options = filterObj["options"]?.jsonArray?.mapNotNull { optionEl ->
                    when (optionEl) {
                        is JsonPrimitive -> JsTriState(optionEl.content, optionEl.content)
                        is JsonObject -> {
                            val optLabel = optionEl["label"]?.jsonPrimitive?.content ?: ""
                            val optValue = optionEl["value"]?.jsonPrimitive?.content ?: optLabel
                            if (optLabel.isNotEmpty()) JsTriState(optLabel, optValue) else null
                        }
                        else -> null
                    }
                } ?: emptyList()

                // Get default include/exclude values
                val defaultValueObj = filterObj["value"]?.jsonObject
                val includeValues = defaultValueObj?.get("include")?.jsonArray?.mapNotNull {
                    it.jsonPrimitive.content
                }?.toSet() ?: emptySet()
                val excludeValues = defaultValueObj?.get("exclude")?.jsonArray?.mapNotNull {
                    it.jsonPrimitive.content
                }?.toSet() ?: emptySet()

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
            parseChapterCached(page.url).let {
                if (plugin.isNekoriPlugin) it else it.copy(html = normalizePluginContent(it.html))
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error fetching page text for ${plugin.name}" }
            throw e
        }
    }
}

class JsSourceListingException(pluginName: String, cause: Exception) :
    Exception("Could not load the listing from $pluginName", cause)
