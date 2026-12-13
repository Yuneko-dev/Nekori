package eu.kanade.tachiyomi.jsplugin.source

import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SManga
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.Collections

/** Public JsSource operations with only the typed Hermes transport mocked; no alternate fetch owner. */
class JsSourceBrowseContractTest {

    private lateinit var previousInjekt: InjektScope
    private lateinit var runtime: JsRuntime
    private lateinit var applicationScope: CoroutineScope
    private lateinit var source: JsSource
    private val calls = Collections.synchronizedList(mutableListOf<RpcCall>())
    private var respond: suspend (RpcCall) -> String = { error("Unexpected RPC ${it.method}") }
    private var loadMetadata = canonicalMetadata()

    @BeforeEach
    fun setup() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        runtime = mockk()
        applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val network = mockk<NetworkHelper>()
        every { network.domainForwarding } returns mockk()
        Injekt.addSingleton(runtime)
        Injekt.addSingleton(applicationScope)
        Injekt.addSingleton(network)

        coEvery { runtime.call(any(), any()) } coAnswers {
            val call = RpcCall(firstArg(), Json.parseToJsonElement(secondArg<String>()).jsonObject)
            calls += call
            if (call.method == "plugin.load") loadMetadata else respond(call)
        }
        source = createSource()
    }

    @Test
    fun `canonical suggestions retain order and exact labels and values including empty strings`() = runBlocking {
        val rows = """
            [
              {"label":"Display","value":" id "}, {"label":"","value":""},
              {"label":" ","value":"four"}
            ]
        """.trimIndent()
        respond = { """{"suggestions":$rows}""" }

        val suggestions = source.getFilterSuggestions("author", "ad")

        assertEquals(
            listOf("Display" to " id ", "" to "", " " to "four"),
            suggestions.map { it.label to it.value },
        )
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{", "null", "42", "{}", """{"suggestions":{}}""", "[]", """[{"value":"old array"}]""",
            """{"suggestions":["primitive"]}""", """{"suggestions":[{"value":"missing label"}]}""",
            """{"suggestions":[{"label":"Number","value":42}]}""",
        ],
    )
    fun `malformed or empty suggestion responses yield no choices`(response: String) = runBlocking {
        respond = { response }
        assertTrue(source.getFilterSuggestions("author", "ad").isEmpty())
    }

    @AfterEach
    fun teardown() {
        applicationScope.cancel()
        Injekt = previousInjekt
    }

    @ParameterizedTest
    @ValueSource(strings = ["popular", "latest", "search", "filters", "default-search"])
    fun `explicit last page stops without a probe`(kind: String) = runBlocking {
        respond = { rows("Last", RAW_PATH, hasNextPage = false) }

        val result = request(kind, 1)

        assertFalse(result.hasNextPage)
        assertEquals(listOf(RAW_PATH), result.mangas.map { it.url })
        assertEquals(1, calls.count { it.method != "plugin.load" })
    }

    @Test
    fun `chapter calls retain raw work identity and cache separately for each work`() = runBlocking {
        loadMetadata = canonicalMetadata()
        respond = { """{"state":"ready","contentType":"novel","html":"<p>Structured &amp;lt; content</p>"}""" }
        val chapterPath = " //chapter//#tail/ "
        val first = Page(0, chapterPath).apply { workPath = RAW_PATH }
        val second = Page(0, chapterPath).apply { workPath = "$RAW_PATH/" }

        val original = source.fetchChapterContent(first)
        assertEquals(original, source.fetchChapterContent(first))
        source.fetchChapterContent(second)
        assertEquals(2, calls.count { it.method == "plugin.chapter" })
        assertEquals("<p>Structured &amp;lt; content</p>", original.html)
        val chapterCalls = calls.filter { it.method == "plugin.chapter" }
        assertEquals(listOf(RAW_PATH, "$RAW_PATH/"), chapterCalls.map { it.payload["work"]?.jsonPrimitive?.content })
        assertTrue(chapterCalls.all { it.payload["path"]?.jsonPrimitive?.content == chapterPath })

        source.invalidateChapterText(chapterPath)
        source.fetchChapterContent(first)
        source.fetchChapterContent(second)
        assertEquals(4, calls.count { it.method == "plugin.chapter" })
    }

    @Test
    fun `chapter calls reject missing owning work before sending an RPC`() = runBlocking {
        assertThrows<IllegalArgumentException> { source.fetchChapterContent(Page(0, RAW_PATH)) }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `v3 alternative title arrays keep embedded separators`() = runBlocking {
        loadMetadata = canonicalMetadata()
        respond = { """{"title":"Title","alternativeNames":["One, Two","Three / Four","A &amp; B"]}""" }
        assertEquals(listOf("One, Two", "Three / Four", "A & B"), source.getMangaDetails(existingNovel()).altTitles)
    }

    @ParameterizedTest
    @ValueSource(strings = ["popular", "latest", "search", "filters", "default-search"])
    fun `requested listing errors have a short message and retain structured plugin error cause`(kind: String) =
        runBlocking {
            val failure = JsRuntimeException(
                message = "private-query-body",
                jsStack = "private-JavaScript-stack",
                pluginErrorCode = RATE_LIMITED_ERROR,
                httpStatus = 429,
                errorUrl = "https://example.invalid/?token=private-token",
            )
            respond = { throw failure }

            val error = assertThrows<JsSourceListingException> { request(kind, 1) }

            assertEquals("Could not load the listing from Browse contract test", error.message)
            assertFalse(error.toString().contains("private-"))
            assertSame(failure, error.cause)
            val cause = error.cause as JsRuntimeException
            assertEquals(RATE_LIMITED_ERROR, cause.pluginErrorCode)
            assertEquals(429, cause.httpStatus)
            assertEquals("https://example.invalid/?token=private-token", cause.errorUrl)
            assertEquals("private-JavaScript-stack", cause.jsStack)
        }

    @ParameterizedTest
    @ValueSource(strings = ["popular", "latest", "search", "filters", "default-search"])
    fun `invalid requested listings fail and retry fetches instead of reusing a failed result`(kind: String) =
        runBlocking {
            var attempts = 0
            respond = {
                if (++attempts == 1) "{\"novels\":[\"private-json\"" else rows("Recovered", RAW_PATH)
            }

            val error = assertThrows<JsSourceListingException> { request(kind, 1) }
            assertFalse(error.message.orEmpty().contains("private-json"))
            assertTrue(error.cause is IllegalArgumentException)
            assertEquals(listOf(RAW_PATH), request(kind, 1).mangas.map { it.url })
            assertEquals(2, attempts)
        }

    @Test
    fun `cancellation during plugin load is not wrapped as a listing failure`() = runBlocking {
        val cancellation = CancellationException("private-load-cancellation")
        coEvery { runtime.call("plugin.load", any()) } throws cancellation

        assertEquals(cancellation.message, assertThrows<CancellationException> { source.getPopularManga(1) }.message)
    }

    @Test
    fun `a startup failure after parent cancellation is not remapped to a listing failure`() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { runtime.call("plugin.load", any()) } coAnswers {
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                // The runtime ready-handshake can wrap a timeout; the caller's cancelled state still wins.
                throw IllegalStateException("private-startup-error", CancellationException("private-deadline"))
            }

            val listing = async { source.getPopularManga(1) }
            try {
                started.await()
                listing.cancel()
            } finally {
                release.complete(Unit)
            }
            assertThrows<CancellationException> { listing.await() }
            assertTrue(listing.isCancelled)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", " ", "[]", "{\"name\":\"Novel\",\"genres\":[]}"])
    fun `detail parser failures do not silently return the existing metadata`(response: String) = runBlocking {
        respond = { response }
        val existing = existingNovel()

        assertThrows<IllegalArgumentException> { source.getMangaDetails(existing) }
        assertEquals("Existing", existing.title)
        assertFalse(existing.initialized)
    }

    @Test
    fun `details prefer canonical fields and keep the listed novel identity`() = runBlocking {
        respond = {
            """
            {
              "path":"/other","title":"A &amp; B","authors":["C &amp; D"],"artists":["E &amp; F"],
              "summary":"<p>Hello &amp; welcome</p>","desc":"ignored","description":"ignored",
              "genres":["Arts &amp; Crafts"],
              "alternativeNames":["A &amp; B","First","Second","Third","Fourth &amp; Fifth"],
              "altNames":"ignored","cover":" /covers/new.jpg ","status":"Completed"
            }
            """.trimIndent()
        }
        val details = source.getMangaDetails(existingNovel())

        assertEquals(RAW_PATH, details.url)
        assertEquals("A & B", details.title)
        assertEquals("C & D", details.author)
        assertEquals("E & F", details.artist)
        assertEquals("Hello & welcome", details.description)
        assertEquals("Arts & Crafts", details.genre)
        assertEquals(listOf("First", "Second", "Third", "Fourth & Fifth"), details.altTitles)
        assertEquals("https://example.invalid/covers/new.jpg", details.thumbnail_url)
        assertEquals(SManga.COMPLETED, details.status)
        assertTrue(details.initialized)
    }

    @ParameterizedTest
    @CsvSource(
        "https://source.example/base//section,/covers/book.jpg",
        "https://source.example/base//section,covers/book.jpg",
        "https://source.example/base//section/,/covers/book.jpg",
        "https://source.example/base//section/,covers/book.jpg",
        "https://source.example/base//section///,/covers/book.jpg",
        "https://source.example/base//section///,covers/book.jpg",
    )
    fun `relative browse and details covers join locally without changing raw identities`(
        rawBaseUrl: String,
        cover: String,
    ) = runBlocking {
        source = createSource(baseUrl = rawBaseUrl)
        loadMetadata = canonicalMetadata(rawBaseUrl)
        val chapterPath = " //chapter//cover/#tail/ "
        respond = { call ->
            when (call.method) {
                "plugin.homepageAction" -> rows("Cover", RAW_PATH, hasNextPage = false, cover = cover)
                "plugin.details" -> buildJsonObject {
                    put("path", RAW_PATH)
                    put("title", "Cover details")
                    put("layout", "flat")
                    put("cover", cover)
                    put(
                        "chapters",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("path", chapterPath)
                                    put("title", "Chapter")
                                },
                            ),
                        ),
                    )
                }.toString()
                "plugin.chapter" -> """{"state":"ready","contentType":"novel","html":"<p>Chapter</p>"}"""
                else -> error("Unexpected RPC ${call.method}")
            }
        }

        assertEquals(rawBaseUrl, source.baseUrl)
        val browse = source.getPopularManga(1).mangas.single()
        val details = source.getMangaDetails(browse)
        val chapter = source.getChapterList(details).single()
        val page = Page(0, chapter.url).apply { workPath = details.url }
        source.fetchChapterContent(page)

        val expectedCover = "https://source.example/base//section/covers/book.jpg"
        assertEquals(expectedCover, browse.thumbnail_url)
        assertEquals(expectedCover, details.thumbnail_url)
        assertEquals(rawBaseUrl, source.baseUrl)
        assertEquals(rawBaseUrl, source.getCurrentBaseUrl())
        assertEquals(RAW_PATH, browse.url)
        assertEquals(RAW_PATH, details.url)
        assertEquals(chapterPath, chapter.url)
        assertEquals(RAW_PATH, page.workPath)
        assertEquals(chapterPath, page.url)
        val detailsCall = calls.single { it.method == "plugin.details" }
        assertEquals(JsonPrimitive(RAW_PATH), detailsCall.payload["path"])
        val chapterCall = calls.single { it.method == "plugin.chapter" }
        assertEquals(JsonPrimitive(RAW_PATH), chapterCall.payload["work"])
        assertEquals(JsonPrimitive(chapterPath), chapterCall.payload["path"])
    }

    @Test
    fun `details map canonical publication statuses without a legacy hiatus alias`() = runBlocking {
        for ((label, expected) in mapOf(
            "Ongoing" to SManga.ONGOING,
            "On Hiatus" to SManga.ON_HIATUS,
            "OnHiatus" to SManga.UNKNOWN,
            "Cancelled" to SManga.CANCELLED,
            "Licensed" to SManga.LICENSED,
            "Publishing Finished" to SManga.PUBLISHING_FINISHED,
            "STUB" to SManga.UNKNOWN,
            "Inactive" to SManga.UNKNOWN,
            "Unrecognized" to SManga.UNKNOWN,
        )) {
            respond = {
                buildJsonObject {
                    put("title", "Title")
                    put("status", label)
                }.toString()
            }
            val details = source.getMangaDetails(existingNovel().apply { url = "/status/$label" })
            assertEquals(expected, details.status, label)
        }
    }

    @Test
    fun `chapter rows retain raw paths and first page assignments`() = runBlocking {
        val path = " //chapter//#tail/ "
        respond = {
            """
            {"layout":"volume","chapters":[
              {"path":"$path","page":"First","title":"A &amp; B","number":0.5,"scanlators":["A","B"]},
              {"path":"$path","page":"Second","title":"Chapter 2"},
              {"path":"end","page":"Second","title":"Chapter 3"}
            ]}
            """.trimIndent()
        }

        val chapters = source.getChapterList(existingNovel())
        assertEquals(listOf("end", path, path), chapters.map { it.url })
        assertEquals(listOf("Chapter 3", "Chapter 2", "A & B"), chapters.map { it.name })
        assertEquals(listOf(3f, 2f, 0.5f), chapters.map { it.chapter_number })
        assertEquals(listOf(null, null, "A, B"), chapters.map { it.scanlator })
        assertEquals(listOf(0L, 0L, 0L), chapters.map { it.date_upload })
        assertEquals(mapOf(path to "First", "end" to "Second"), source.getNovelStructure(RAW_PATH)?.chapterPages)
    }

    @ParameterizedTest
    @ValueSource(strings = ["""{"page":"First","title":"No path"}""", """{"path":"missing-title"}""", "[]"])
    fun `invalid chapter rejects the list and identifies the offending index`(invalid: String) = runBlocking {
        respond = {
            """{"layout":"flat","chapters":[{"path":"ok","title":"Okay"},$invalid]}"""
        }

        val error = assertThrows<IllegalArgumentException> { source.getChapterList(existingNovel()) }
        assertEquals("[$PLUGIN_ID] returned an invalid chapter at index 1", error.message)
        assertTrue(source.getNovelStructure(RAW_PATH) == null)
    }

    @Test
    fun `schemas flatten groups preserve effective values and refresh`() = runBlocking {
        var count = 0
        respond = { call ->
            when (call.method) {
                "plugin.filters" ->
                    """{"definitions":[{"type":"group","label":"Group","children":[
                  {"key":"category","label":"Label ${++count}","type":"text","defaultValue":"","autocomplete":true},
                  {"type":"separator"},{"key":"rating","label":"Rating","type":"range","defaultValue":3}
                ]}],"values":{"category":"Ada","rating":3}}"""
                "plugin.filterSuggestions" -> """{"suggestions":[]}"""
                else -> rows("Last", RAW_PATH, false)
            }
        }
        val first = source.getFilterListAsync()
        assertEquals("Label 1", first.first().name)
        assertEquals("Ada", (first.first() as JsSource.JsTextFilter).state)
        assertTrue((first.first() as JsSource.JsTextFilter).autocomplete)
        assertTrue(first.last() is Filter.Header)
        assertTrue(first.last().name.contains("range"))
        assertEquals("Label 2", source.getFilterListAsync().first().name)
        source.getSearchManga(8, "query", filters("raw / value"))
        source.getFilterSuggestions("category", "q", filters("pending"))
        val search = calls.single { it.method == "plugin.search" }
        assertEquals(8, search.page)
        assertEquals(JsonPrimitive("raw / value"), search.payload["filters"]?.jsonObject?.get("category"))
        val suggestions = calls.single { it.method == "plugin.filterSuggestions" }
        assertEquals(JsonPrimitive("pending"), suggestions.payload["values"]?.jsonObject?.get("category"))
        assertEquals("English", calls.first().payload["language"]?.jsonPrimitive?.content)
    }

    @Test
    fun `native filter controls preserve canonical empty values rather than inventing defaults`() = runBlocking {
        respond = {
            """{"definitions":[
              {"key":"pick","label":"Picker","type":"picker","defaultValue":"", "options":[{"label":"","value":""}]},
              {"key":"multi","label":"Multi","type":"multitext","defaultValue":[]},
              {"key":"switch","label":"Switch","type":"switch","defaultValue":true},
              {"key":"check","label":"Check","type":"checkbox","defaultValue":[],"options":[{"label":"Empty","value":""}]}
            ],"values":{"pick":"","multi":[""," value,word "],"switch":false,"check":[""]}}"""
        }
        val filters = source.getFilterListAsync()
        val picker = filters.filterIsInstance<JsSource.JsSelectFilter>().single()
        assertEquals(listOf("" to ""), picker.options)
        assertEquals("", picker.selectedValue())
        assertEquals(listOf("", " value,word "), filters.filterIsInstance<JsSource.JsMultiTextFilter>().single().state)
        assertFalse(filters.filterIsInstance<JsSource.JsSwitchFilter>().single().state)
        assertEquals(listOf(""), filters.filterIsInstance<JsSource.JsCheckboxGroup>().single().selectedValues())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"definitions":[{"key":"a","label":"A","type":"picker","defaultValue":"old","options":["old"]}],"values":{"a":"old"}}""",
            """{"definitions":[{"key":"a","label":"A","type":"switch","defaultValue":false}],"values":{"a":"false"}}""",
            """{"definitions":[{"key":"a","label":"A","type":"text","defaultValue":""}],"values":{"a":7}}""",
        ],
    )
    fun `legacy primitive options and coerced filter values do not become native controls`(
        response: String,
    ) = runBlocking {
        respond = { response }
        assertTrue(source.getFilterListAsync().isEmpty())
    }

    @Test
    fun `settings use canonical effective values without raw storage reads`() = runBlocking {
        var count = 0
        respond = { call ->
            assertEquals("plugin.settings", call.method)
            count++
            """{"definitions":[{"key":"mirror","label":"Mirror","type":"switch","defaultValue":true},
              {"key":"session","label":"Session","type":"text","defaultValue":"","persistence":"session"}],
              "values":{"mirror":false,"session":"current"}}"""
        }
        val settings = source.getPluginSettingRows()
        assertEquals(listOf("mirror", "session"), settings.map { it.key })
        assertEquals(JsonPrimitive(false), settings.first().definition["value"])
        assertTrue(settings.last().definition["reason"]!!.jsonPrimitive.content.contains("session"))
        source.getPluginSettingRows()
        assertEquals(2, count)
    }

    @Test
    fun `base URL metadata keeps exact trailing slashes without source inspection`() = runBlocking {
        source = createSource(baseUrl = "https://initial.invalid//")
        assertEquals("https://initial.invalid//", source.baseUrl)
        loadMetadata = canonicalMetadata("https://loaded.invalid///")
        assertEquals("https://loaded.invalid///", source.getCurrentBaseUrl())
    }

    @Test
    fun `runtime metadata preserves non HTTP base URL and normalized image request fields`() = runBlocking {
        loadMetadata = canonicalMetadata("legacy-protocol://host//").replace(
            "\"imageRequestInit\":{}",
            """"imageRequestInit":{"method":"POST","headers":{"Referer":"opaque // value"},"body":"image=1"}""",
        )
        assertEquals("legacy-protocol://host//", source.getCurrentBaseUrl())
        assertEquals(
            JsImageRequestInit("POST", mapOf("Referer" to "opaque // value"), "image=1"),
            source.getImageRequestInit(),
        )
    }

    @Test
    fun `old or incomplete runtime metadata is not accepted as canonical load success`() = runBlocking {
        for (metadata in listOf(
            "{}",
            """{"apiVersion":3,"site":"https://old.invalid"}""",
            canonicalMetadata().replace("\"apiVersion\":3", "\"apiVersion\":2"),
        )) {
            source = createSource()
            loadMetadata = metadata
            assertThrows<IllegalArgumentException> { source.getCurrentBaseUrl() }
        }
    }

    @Test
    fun `document storage uses generic host capability and snapshot operations`() = runBlocking {
        respond = { call ->
            when (call.method) {
                "host.capabilities" -> """{"documentStorage":true}"""
                "host.documentStorageSet" -> "null"
                else -> error("Unexpected RPC ${call.method}")
            }
        }
        assertTrue(source.usesWebStorage())
        source.saveWebStorageSnapshot("""{"localStorage":{"token":"local"},"sessionStorage":{"nonce":"session"}}""")
        withTimeout(5_000) {
            while (calls.none { it.method == "host.documentStorageSet" }) kotlinx.coroutines.yield()
        }
        val snapshot = calls.single { it.method == "host.documentStorageSet" }
        assertEquals(Json.parseToJsonElement("""{"token":"local"}"""), snapshot.payload["localStorage"])
        assertEquals(Json.parseToJsonElement("""{"nonce":"session"}"""), snapshot.payload["sessionStorage"])
        assertTrue(calls.none { it.method.startsWith("plugin.webStorage") })
    }

    @Test
    fun `document storage capability requires a Boolean instead of a legacy truthy scalar`() = runBlocking<Unit> {
        respond = { """{"documentStorage":"true"}""" }
        assertThrows<IllegalArgumentException> { source.usesWebStorage() }
    }

    @Test
    fun `quoted snapshots are not decoded as a second JSON document`() = runBlocking {
        val quoted = JsonPrimitive("""{"localStorage":{"token":"local"},"sessionStorage":{}}""").toString()
        source.saveWebStorageSnapshot(quoted)
        withTimeout(5_000) {
            applicationScope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
        }
        assertTrue(calls.none { it.method == "host.documentStorageSet" })
    }

    @Test
    fun `quoted chapter JSON is not treated as canonical chapter data`() = runBlocking<Unit> {
        respond = { JsonPrimitive("""{"state":"ready","contentType":"novel","html":"text"}""").toString() }
        assertThrows<IllegalArgumentException> {
            source.fetchChapterContent(Page(0, RAW_PATH).apply { workPath = "/work" })
        }
    }

    @Test
    fun `URL resolution sends canonical work and chapter kinds with untouched paths`() = runBlocking {
        val forwarding = Injekt.get<NetworkHelper>().domainForwarding
        every { forwarding.rewrite(any(), fromJsPlugin = true) } answers { firstArg() }
        respond = { """{"url":"https://resolved.invalid//"}""" }
        source.resolveUrl(RAW_PATH, isNovel = true)
        source.resolveUrl(RAW_PATH, isNovel = false)
        val resolutions = calls.filter { it.method == "plugin.resolveUrl" }
        assertEquals(listOf("work", "chapter"), resolutions.map { it.payload["kind"]?.jsonPrimitive?.content })
        assertTrue(resolutions.all { it.payload["path"] == JsonPrimitive(RAW_PATH) && "isNovel" !in it.payload })
    }

    @Test
    fun `filter only uses search with an empty query and bare browse still uses popular`() = runBlocking {
        respond = { rows("Page", RAW_PATH, false) }
        source.getSearchManga(2, "", filters("author"))
        source.getSearchManga(1, "", FilterList())
        val filtered = calls.single { it.method == "plugin.search" }
        assertEquals(2, filtered.page)
        assertEquals(JsonPrimitive(""), filtered.payload["query"])
        assertEquals(JsonPrimitive("author"), filtered.payload["filters"]?.jsonObject?.get("category"))
        assertFalse("action" in filtered.payload)
        val home = calls.single { it.method == "plugin.homepageAction" }
        assertEquals(JsonPrimitive("popular"), home.payload["action"]?.jsonObject?.get("type"))
        assertFalse("filters" in home.payload)
    }

    @Test
    fun `homepage and search use canonical actions and never probe`() = runBlocking {
        respond = { rows("Page", RAW_PATH, false) }
        source.getPopularManga(1)
        source.getLatestUpdates(2)
        source.getSearchManga(3, " O'Brien /#query ", FilterList())
        val homepage = calls.filter { it.method == "plugin.homepageAction" }
        assertEquals(
            listOf("popular", "latest"),
            homepage.map {
                it.payload.getValue("action").jsonObject.getValue("type").jsonPrimitive.content
            },
        )
        assertTrue(homepage.all { "filters" !in it.payload })
        assertEquals(
            " O'Brien /#query ",
            calls.single {
                it.method == "plugin.search"
            }.payload.getValue("query").jsonPrimitive.content,
        )
        assertEquals(4, calls.size)
        assertTrue(
            calls.all {
                it.payload["id"] == JsonPrimitive(PLUGIN_ID) &&
                    it.payload["key"] == JsonPrimitive(PLUGIN_ID)
            },
        )
    }

    @Test
    fun `checkpoint policy maps canonical message and never caches interactive content`() = runBlocking {
        respond = { """{"state":"checkpoint","contentType":"mixed","html":"<p>Sign in</p>","message":"Sign in"}""" }
        val page = Page(0, RAW_PATH).apply { workPath = "/owning-work" }
        val content = source.fetchChapterContent(page)
        assertTrue(content.isCheckpoint)
        assertTrue(content.noCache && content.noPrefetch)
        assertEquals("Sign in", content.checkpointMessage)
        assertEquals("mixed", content.type)
        source.fetchChapterContent(page)
        assertEquals(2, calls.count { it.method == "plugin.chapter" })
        assertThrows<IllegalStateException> { source.fetchPageText(page) }
        Unit
    }

    @Test
    fun `canonical chapter HTML is passed through unchanged`() = runBlocking {
        loadMetadata = canonicalMetadata()
        source = createSource(apiVersion = 3)
        respond = { """{"state":"ready","contentType":"novel","html":"<p>&amp;lt;escaped&amp;gt;</p>"}""" }
        val html = source.fetchChapterContent(Page(0, RAW_PATH).apply { workPath = "/owning-work" }).html
        assertEquals("<p>&amp;lt;escaped&amp;gt;</p>", html)
    }

    @Test
    fun `paged details contain first-page chapters while requested page payload is numeric`() = runBlocking {
        respond = { call ->
            if (call.method == "plugin.details") {
                """{"title":"Paged","layout":"paged","totalPages":3,"chapters":[
              {"path":"raw/1/","title":"First"}]}"""
            } else {
                """{"chapters":[{"path":"raw/3/","title":"Third","releasedAt":"1970-01-01T02:00:01.000+02:00","scanlators":["A","B"]}]}"""
            }
        }
        source.getChapterList(existingNovel())
        assertEquals(mapOf("raw/1/" to "1"), source.getNovelStructure(RAW_PATH)!!.chapterPages)
        val chapters = source.getPage(RAW_PATH, "3", false)
        assertEquals(1000L, chapters.single().date_upload)
        assertEquals("A, B", chapters.single().scanlator)
        val page = calls.single { it.method == "plugin.getChapterPage" }
        assertEquals(JsonPrimitive(3), page.payload["page"])
        assertEquals(RAW_PATH, page.payload["path"]!!.jsonPrimitive.content)
    }

    @Test
    fun `canonical release timestamps convert normalized ISO dates to native epoch values`() = runBlocking {
        respond = {
            """{"chapters":[
              {"path":"normalized","title":"Normalized","releasedAt":"2025-01-05T00:00:00.000Z"},
              {"path":"invalid","title":"Invalid","releasedAt":"not a date"},
              {"path":"offset","title":"Offset","releasedAt":"1970-01-01T02:00:01.000+02:00"},
              {"path":"missing","title":"Missing"}]}"""
        }
        val dates = source.getPage(RAW_PATH, "1", false).associate { it.url to it.date_upload }
        assertEquals(java.time.Instant.parse("2025-01-05T00:00:00.000Z").toEpochMilli(), dates["normalized"])
        assertEquals(0L, dates["invalid"])
        assertEquals(0L, dates["missing"])
        assertEquals(1000L, dates["offset"])
    }

    @Test
    fun `runtime listing cancellation propagates without a listing wrapper`() = runBlocking {
        val cancellation = CancellationException("caller cancelled")
        respond = { throw cancellation }
        assertEquals(cancellation.message, assertThrows<CancellationException> { source.getPopularManga(1) }.message)
    }

    @Test
    fun `chapter pages retain the canonical safe integer range`() = runBlocking {
        respond = { """{"chapters":[{"path":"chapter","title":"Chapter"}]}""" }
        source.getPage(RAW_PATH, "2147483648", false)
        val page = calls.single { it.method == "plugin.getChapterPage" }
        assertEquals(JsonPrimitive(2_147_483_648L), page.payload["page"])
        listOf("0", "-1", "1.5", "9007199254740992").forEach { invalid ->
            assertThrows<IllegalArgumentException> { source.getPage(RAW_PATH, invalid, false) }
        }
    }

    private suspend fun request(kind: String, page: Int): MangasPage = when (kind) {
        "popular" -> source.getPopularManga(page)
        "latest" -> source.getLatestUpdates(page)
        "search" -> source.getSearchManga(page, "private-query", FilterList())
        "filters" -> source.getSearchManga(page, "", filters("one"))
        "default-search" -> source.getSearchManga(page, "", FilterList())
        else -> error("Unknown request kind")
    }

    private fun filters(value: String) = FilterList(JsSource.JsTextFilter("Category", "category", value))

    private fun existingNovel() = SManga.create().apply {
        title = "Existing"
        url = RAW_PATH
    }

    private fun canonicalMetadata(baseUrl: String = "https://example.invalid") = buildJsonObject {
        put("apiVersion", 3)
        put("id", PLUGIN_ID)
        put("name", "Browse contract test")
        put("version", "1")
        put("lang", "English")
        put("baseUrl", baseUrl)
        put("defaultContentType", "novel")
        put("contentWarning", 0)
        put("imageRequestInit", JsonObject(emptyMap()))
    }.toString()

    private fun createSource(apiVersion: Int = 3, baseUrl: String = "https://example.invalid") = JsSource(
        InstalledJsPlugin(
            plugin = JsPlugin(
                id = PLUGIN_ID,
                name = "Browse contract test",
                baseUrl = baseUrl,
                lang = "English",
                version = "1",
                apiVersion = apiVersion,
            ),
            code = "exports.default = {};",
            installedVersion = "1",
            repositoryUrl = "https://example.invalid/plugins.json",
        ),
    )

    private fun rows(
        name: String,
        path: String,
        hasNextPage: Boolean = true,
        cover: String? = null,
    ): String = buildJsonObject {
        put(
            "items",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("title", name)
                        put("path", path)
                        cover?.let { put("cover", it) }
                    },
                ),
            ),
        )
        put("hasNextPage", hasNextPage)
    }.toString()

    private data class RpcCall(val method: String, val payload: JsonObject) {
        val page: Int get() = payload.getValue("page").jsonPrimitive.int
    }

    private companion object {
        const val PLUGIN_ID = "browse.contract.test"
        const val RAW_PATH = " //novel//raw/#tail/ "
        const val RATE_LIMITED_ERROR = "Too many requests (429). Please try again later."
    }
}
