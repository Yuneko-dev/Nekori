package eu.kanade.tachiyomi.jsplugin.source

import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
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
import kotlinx.serialization.json.booleanOrNull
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
import org.junit.jupiter.params.provider.ValueSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.Collections
import java.util.concurrent.TimeoutException

/** Public JsSource operations with only the typed Hermes transport mocked; no alternate fetch owner. */
class JsSourceBrowseContractTest {

    private lateinit var previousInjekt: InjektScope
    private lateinit var runtime: JsRuntime
    private lateinit var applicationScope: CoroutineScope
    private lateinit var source: JsSource
    private val calls = Collections.synchronizedList(mutableListOf<RpcCall>())
    private var respond: suspend (RpcCall) -> String = { error("Unexpected RPC ${it.method}") }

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
            if (call.method == "plugin.load") "{}" else respond(call)
        }
        source = JsSource(
            InstalledJsPlugin(
                plugin = JsPlugin(
                    id = PLUGIN_ID,
                    name = "Browse contract test",
                    site = "https://example.invalid",
                    lang = "English",
                    version = "1",
                ),
                code = "exports.default = {};",
                installedVersion = "1",
                repositoryUrl = "https://example.invalid/plugins.json",
            ),
        )
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `suggestions retain order and fall back to values for missing labels`(wrapped: Boolean) = runBlocking {
        val rows = """
            [
              null, 0, [], {}, {"value":null}, {"value":" "},
              {"label":"Display","value":" id "}, {"value":"two"},
              {"label":null,"value":"three"}, {"label":" ","value":"four"}
            ]
        """.trimIndent()
        respond = { if (wrapped) """{"suggestions":$rows}""" else rows }

        val suggestions = source.getFilterSuggestions("author", "ad")

        assertEquals(
            listOf("Display" to " id ", "two" to "two", "three" to "three", "four" to "four"),
            suggestions.map { it.label to it.value },
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["{", "null", "42", "{}", """{"suggestions":{}}""", "[]"])
    fun `malformed or empty suggestion responses yield no choices`(response: String) = runBlocking {
        respond = { response }
        assertTrue(source.getFilterSuggestions("author", "ad").isEmpty())
    }

    @AfterEach
    fun teardown() {
        applicationScope.cancel()
        Injekt = previousInjekt
    }

    @Test
    fun `named filter definitions preserve plugin keys chip values and autocomplete`() = runBlocking {
        respond = {
            """
            {
              "author.id":{"type":"Text","label":"Author","value":"Ada","autocomplete":true},
              "unsupported":{"type":"Date"},
              "tags":{"type":"MultiText","value":["a,b","",null,{}, "two words"]},
              "finished":{"type":"Switch","value":true}
            }
            """.trimIndent()
        }

        val filters = source.getFilterListAsync()
        assertEquals(listOf("Author", "tags", "finished"), filters.map { it.name })
        val author = filters[0] as JsSource.JsTextFilter
        assertEquals("author.id", author.key)
        assertEquals("Ada", author.state)
        assertTrue(author.autocomplete)
        val tags = filters[1] as JsSource.JsMultiTextFilter
        assertEquals(listOf("a,b", "two words"), tags.state)
        assertFalse(tags.autocomplete)
        assertTrue((filters[2] as JsSource.JsSwitchFilter).state)
    }

    @Test
    fun `optional filter fields have usable empty defaults`() = runBlocking {
        respond = {
            """
            {
              "untyped":{},
              "text":{"type":"Text","autocomplete":false},
              "chips":{"type":"MultiText","autocomplete":true},
              "picker":{"type":"Picker"},
              "checks":{"type":"Checkbox"},
              "switch":{"type":"Switch"},
              "invalidSwitch":{"type":"Switch","value":"TRUE"},
              "tri":{"type":"XCheckbox","options":["one"]},
              "emptyTri":{"type":"XCheckbox","value":{}},
              "invalidAutocomplete":{"type":"MultiText","autocomplete":"yes"},
              "plainText":{"type":"Text"}
            }
            """.trimIndent()
        }

        val filters = source.getFilterListAsync().associateBy { it.name }
        assertFalse("untyped" in filters)
        val text = filters.getValue("text") as JsSource.JsTextFilter
        assertEquals("", text.state)
        assertFalse(text.autocomplete)
        assertFalse((filters.getValue("plainText") as JsSource.JsTextFilter).autocomplete)
        val chips = filters.getValue("chips") as JsSource.JsMultiTextFilter
        assertTrue(chips.state.isEmpty())
        assertTrue(chips.autocomplete)
        assertFalse((filters.getValue("invalidAutocomplete") as JsSource.JsMultiTextFilter).autocomplete)
        assertEquals("", (filters.getValue("picker") as JsSource.JsSelectFilter).selectedValue())
        assertTrue((filters.getValue("checks") as JsSource.JsCheckboxGroup).state.isEmpty())
        assertFalse((filters.getValue("switch") as JsSource.JsSwitchFilter).state)
        assertFalse((filters.getValue("invalidSwitch") as JsSource.JsSwitchFilter).state)
        val tri = filters.getValue("tri") as JsSource.JsTriStateGroup
        assertEquals(listOf("one"), tri.state.map { it.name })
        assertTrue(tri.includedValues().isEmpty())
        assertTrue(tri.excludedValues().isEmpty())
        assertTrue((filters.getValue("emptyTri") as JsSource.JsTriStateGroup).state.isEmpty())
    }

    @Test
    fun `unknown type names sharing a hash with supported types are ignored`() = runBlocking {
        val types = listOf("Text", "MultiText", "Picker", "Checkbox", "Switch", "XCheckbox")
        respond = {
            buildJsonObject {
                types.forEach { type ->
                    val collision = "${type[0] + 1}${type[1] - 31}${type.drop(2)}"
                    assertEquals(type.hashCode(), collision.hashCode())
                    put(type, buildJsonObject { put("type", collision) })
                }
                put("valid", buildJsonObject { put("type", "Text") })
            }.toString()
        }

        assertEquals(listOf("valid"), source.getFilterListAsync().map { it.name })
    }

    @Test
    fun `array filters retain original positions and select options by wire value`() = runBlocking {
        respond = {
            val options = """["Any",{"label":"Fiction","value":"fic"},{"label":"Drama"},{"value":"hidden"},[]]"""
            """
            [
              null,
              {"type":"Picker","options":$options,"value":"fic"},
              {"type":"Checkbox","options":$options,"value":["Drama","fic"]},
              {"type":"XCheckbox","options":$options,"value":{"include":["fic"],"exclude":["Drama"]}},
              {"type":"Picker","options":$options,"value":"removed"}
            ]
            """.trimIndent()
        }

        val filters = source.getFilterListAsync()
        assertEquals(listOf("filter_1", "filter_2", "filter_3", "filter_4"), filters.map { it.name })
        val picker = filters[0] as JsSource.JsSelectFilter
        assertEquals("filter_1", picker.key)
        assertEquals(listOf("Any", "Fiction", "Drama"), picker.values.toList())
        assertEquals("fic", picker.selectedValue())
        val checks = filters[1] as JsSource.JsCheckboxGroup
        assertEquals(listOf("Any", "Fiction", "Drama"), checks.state.map { it.name })
        assertEquals(listOf("fic", "Drama"), checks.selectedValues())
        val tri = filters[2] as JsSource.JsTriStateGroup
        assertEquals(listOf("Any", "Fiction", "Drama"), tri.state.map { it.name })
        assertEquals(listOf("fic"), tri.includedValues())
        assertEquals(listOf("Drama"), tri.excludedValues())
        assertEquals("Any", (filters[3] as JsSource.JsSelectFilter).selectedValue())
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

    @ParameterizedTest
    @ValueSource(strings = ["malformed", "all-invalid", "throw", "timeout"])
    fun `failed probes keep current rows and next open without poisoning requested-page retry`(failure: String) =
        runBlocking {
            var pageTwoCalls = 0
            respond = { call ->
                if (call.page == 1) {
                    rows("Current", RAW_PATH, hasNextPage = false)
                } else {
                    assertEquals(2, call.page)
                    if (++pageTwoCalls <= 2) {
                        when (failure) {
                            "malformed" -> "{\"novels\":null}"
                            "all-invalid" -> "{\"novels\":[{}]}"
                            "timeout" -> throw TimeoutException("private-timeout")
                            else -> error("private-probe-error")
                        }
                    } else {
                        rows("Recovered", "//page-two/#tail/")
                    }
                }
            }

            val current = source.getPopularManga(1)
            assertEquals(listOf(RAW_PATH), current.mangas.map { it.url })
            assertTrue(current.hasNextPage)
            assertEquals(1, pageTwoCalls)

            assertThrows<JsSourceListingException> { source.getPopularManga(2) }
            assertEquals(2, pageTwoCalls)
            assertEquals(listOf("//page-two/#tail/"), source.getPopularManga(2).mangas.map { it.url })
            assertEquals(3, pageTwoCalls)
        }

    @Test
    fun `valid nonempty probes are consumed once with exact handler and runtime payload`() = runBlocking {
        respond = { call ->
            when {
                call.page == 1 -> rows("Current", RAW_PATH, hasNextPage = false)
                call.method == "plugin.searchNovels" -> rows("Search", "/search")
                call.payload["showLatestNovels"]?.jsonPrimitive?.booleanOrNull == true -> rows("Latest", "/latest")
                else -> rows("Popular", "//popular/${call.page}/#tail/")
            }
        }

        assertTrue(source.getPopularManga(1).hasNextPage)
        assertEquals(listOf("/latest"), source.getLatestUpdates(2).mangas.map { it.url })
        assertEquals(listOf("/search"), source.getSearchManga(2, "O'Brien", FilterList()).mangas.map { it.url })
        assertEquals(listOf("//popular/3/#tail/"), source.getPopularManga(3).mangas.map { it.url })
        val before = calls.size

        assertEquals(listOf("//popular/2/#tail/"), source.getPopularManga(2).mangas.map { it.url })
        assertEquals(before, calls.size)
        source.getPopularManga(2)
        assertEquals(before + 1, calls.size)
        assertTrue(calls.all { it.payload["id"] == JsonPrimitive(PLUGIN_ID) })
        assertTrue(calls.all { it.payload["key"] == JsonPrimitive(PLUGIN_ID) })
        assertEquals(
            setOf("plugin.load", "plugin.popularNovels", "plugin.searchNovels"),
            calls.map { it.method }.toSet(),
        )
        assertTrue(calls.filter { it.method == "plugin.popularNovels" }.all { "filters" !in it.payload })
    }

    @Test
    fun `search probes cannot satisfy a different raw query`() = runBlocking {
        val query = " O'Brien \\ //raw/#query "
        respond = { call ->
            rows(call.payload.getValue("query").jsonPrimitive.content, RAW_PATH, hasNextPage = call.page != 1)
        }

        source.getSearchManga(1, query, FilterList())
        val before = calls.size
        assertEquals("Other", source.getSearchManga(2, "Other", FilterList()).mangas.single().title)
        assertEquals(before + 1, calls.size)
        assertEquals(query, source.getSearchManga(2, query, FilterList()).mangas.single().title)
        assertEquals(before + 1, calls.size)
        val firstSearch = calls.single { it.method == "plugin.searchNovels" && it.page == 1 }
        assertEquals(query, firstSearch.payload.getValue("query").jsonPrimitive.content)
    }

    @Test
    fun `filter probes are not shared with different filter values or omitted defaults`() = runBlocking {
        respond = { call ->
            val value = (call.payload["filters"] as? JsonObject)?.get("category")
                ?.jsonObject?.getValue("value")?.jsonPrimitive?.content ?: "omitted"
            rows(value, RAW_PATH, hasNextPage = call.page != 1)
        }

        source.getSearchManga(1, "", filters("one"))
        val before = calls.size
        assertEquals("two", source.getSearchManga(2, "", filters("two")).mangas.single().title)
        assertEquals("omitted", source.getPopularManga(2).mangas.single().title)
        assertEquals(before + 2, calls.size)
        assertEquals("one", source.getSearchManga(2, "", filters("one")).mangas.single().title)
        assertEquals(before + 2, calls.size)

        val filterPayload = calls.first { it.payload["filters"] != null }.payload.getValue("filters").jsonObject
        assertEquals(
            buildJsonObject {
                put("type", "Text")
                put("value", "one")
            },
            filterPayload["category"],
        )
    }

    @Test
    fun `a valid empty probe closes paging and is consumed once`() = runBlocking {
        respond = { call -> if (call.page == 1) rows("Current", RAW_PATH, hasNextPage = false) else "[]" }

        val current = source.getPopularManga(1)
        assertEquals(listOf(RAW_PATH), current.mangas.map { it.url })
        assertFalse(current.hasNextPage)
        val before = calls.size
        val empty = source.getPopularManga(2)
        assertTrue(empty.mangas.isEmpty())
        assertFalse(empty.hasNextPage)
        assertEquals(before, calls.size)
        source.getPopularManga(2)
        assertEquals(before + 1, calls.size)
    }

    @Test
    fun `an expired probe refetches the requested page`() = runBlocking {
        var pageTwoCalls = 0
        respond = { call ->
            if (call.page == 1) {
                rows("Current", RAW_PATH, hasNextPage = false)
            } else {
                rows("Attempt ${++pageTwoCalls}", RAW_PATH)
            }
        }
        source.getPopularManga(1)
        val cache = browseProbeCache()
        val entry = cache.entries.single()
        cache[entry.key] = entry.value.first to 0L

        assertEquals("Attempt 2", source.getPopularManga(2).mangas.single().title)
        assertEquals(2, pageTwoCalls)
    }

    @ParameterizedTest
    @ValueSource(strings = ["request", "probe"])
    fun `listing and probe cancellation propagate without a listing wrapper`(phase: String) = runBlocking {
        val cancellation = CancellationException("private-cancellation")
        respond = { call ->
            if (phase == "probe" && call.page == 1) {
                rows("Current", RAW_PATH, hasNextPage = false)
            } else {
                throw cancellation
            }
        }

        assertEquals(cancellation.message, assertThrows<CancellationException> { source.getPopularManga(1) }.message)
        assertTrue(browseProbeCache().isEmpty())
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

    @Test
    fun `a late probe answer after caller cancellation cannot populate the cache`() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var pageTwoCalls = 0
            respond = { call ->
                if (call.page == 1) {
                    rows("Current", RAW_PATH, hasNextPage = false)
                } else {
                    if (++pageTwoCalls == 1) {
                        started.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                    }
                    rows("Next", RAW_PATH)
                }
            }

            val listing = async { source.getPopularManga(1) }
            try {
                started.await()
                listing.cancel()
            } finally {
                release.complete(Unit)
            }
            assertThrows<CancellationException> { listing.await() }
            assertTrue(browseProbeCache().isEmpty())
            source.getPopularManga(2)
            assertEquals(2, pageTwoCalls)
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
    fun `chapter release times use the plugin relative units`() = runBlocking {
        val ages = mapOf(
            "2 seconds ago" to 2_000L,
            "1 minute ago" to 60_000L,
            "2 Hours Ago" to 7_200_000L,
            "1 day ago" to 86_400_000L,
            "2 months ago" to 60L * 86_400_000L,
            "1 year ago" to 365L * 86_400_000L,
        )
        respond = {
            val rows = ages.keys.joinToString { """{"path":"$it","page":"","releaseTime":"$it"}""" }
            """{"chapters":[$rows]}"""
        }
        val before = System.currentTimeMillis()
        val dates = source.getPage("/novel", "1", false).associate { it.url to it.date_upload }
        val after = System.currentTimeMillis()
        ages.forEach { (input, age) ->
            assertTrue(dates.getValue(input) in (before - age)..(after - age), input)
        }
    }

    @Test
    fun `chapter release times accept English calendar dates and default malformed values to zero`() = runBlocking {
        respond = {
            """{"chapters":[
                {"path":"calendar","page":"","releaseTime":" January 5, 2025 "},
                {"path":"iso","page":"","releaseTime":"2025-01-05Tbad"},
                {"path":"blank","page":"","releaseTime":"  "},
                {"path":"overflow","page":"","releaseTime":"99999999999999999999 days ago"}
            ]}"""
        }
        val dates = source.getPage("/novel", "1", false).associate { it.url to it.date_upload }
        val midnight = java.time.LocalDate.of(2025, 1, 5).atStartOfDay(java.time.ZoneId.systemDefault())
        assertEquals(
            mapOf(
                "calendar" to midnight.toInstant().toEpochMilli(),
                "iso" to 0L,
                "blank" to 0L,
                "overflow" to 0L,
            ),
            dates,
        )
    }

    @Test
    fun `chapter scanlators clean scalar names and omit empty or unsupported metadata`() = runBlocking {
        respond = {
            """{"chapters":[
                {"path":"scalar","page":"","scanlator":"  Team\u0001 A  "},
                {"path":"blank","page":"","scanlator":" \u0001 "},
                {"path":"object","page":"","scanlator":{"name":"ignored"}},
                {"path":"null","page":"","scanlator":null}
            ]}"""
        }
        val names = source.getPage("/novel", "1", false).associate { it.url to it.scanlator }
        assertEquals(mapOf("scalar" to "Team A", "blank" to null, "object" to null, "null" to null), names)
    }

    @Test
    fun `chapter release times preserve offsets and reject invalid dates`() = runBlocking {
        respond = {
            """{"__tsundokuLayout":"FLAT","totalPages":1,"chapters":[{"path":"iso","name":"A","page":"","releaseTime":"1970-01-01T02:00:01+02:00"},
                {"path":"bad","name":"B","page":"","releaseTime":"not a date"},
                {"path":"relative","name":"C","page":"","releaseTime":"2 weeks ago"}]}"""
        }
        val before = System.currentTimeMillis()
        val dates = source.getChapterList(existingNovel()).associate { it.url to it.date_upload }
        assertEquals(1000L, dates["iso"])
        assertEquals(0L, dates["bad"])
        val age = 14L * 86_400_000L
        assertTrue(dates.getValue("relative") in (before - age)..(System.currentTimeMillis() - age))
    }

    @Test
    fun `failed details keep the shared raw parseNovel result until TTL without a second fetch owner`() = runBlocking {
        val chapterPath = "//chapter//raw/#tail/"
        respond = {
            """
                {"name":"Fresh","genres":[],"__tsundokuLayout":"FLAT","totalPages":1,
                "chapters":[{"name":"Chapter","path":"$chapterPath","page":""}]}
            """.trimIndent()
        }
        val existing = existingNovel()

        repeat(2) { assertThrows<IllegalArgumentException> { source.getMangaDetails(existing) } }
        assertEquals(listOf(chapterPath), source.getChapterList(existing).map { it.url })
        val parseCall = calls.single { it.method == "plugin.parseNovel" }
        assertEquals(RAW_PATH, parseCall.payload.getValue("path").jsonPrimitive.content)
        assertEquals(PLUGIN_ID, parseCall.payload.getValue("key").jsonPrimitive.content)
        assertEquals(PLUGIN_ID, parseCall.payload.getValue("id").jsonPrimitive.content)
    }

    @Test
    fun `details prefer canonical fields and keep the listed novel identity`() = runBlocking {
        respond = {
            """
            {
              "path":"/other","name":"A &amp; B","author":"C &amp; D","artist":"E &amp; F",
              "summary":"<p>Hello &amp; welcome</p>","desc":"ignored","description":"ignored",
              "genres":"Arts &amp; Crafts","tags":"ignored","genre":"ignored",
              "alternativeNames":" A &amp; B, First ; Second / Third | ; Fourth &amp; Fifth ",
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

    @Test
    fun `legacy detail fields are accepted and missing listing metadata is retained`() = runBlocking {
        val existing = existingNovel().apply {
            author = "Listed author"
            thumbnail_url = "https://example.invalid/listed.jpg"
        }
        respond = { """{"desc":"Short","description":"Long","tags":"Tag","genre":"Genre","altNames":"Alias"}""" }
        val details = source.getMangaDetails(existing)
        assertEquals(existing.title, details.title)
        assertEquals(existing.author, details.author)
        assertEquals(existing.thumbnail_url, details.thumbnail_url)
        assertEquals("Short", details.description)
        assertEquals("Tag", details.genre)
        assertEquals(listOf("Alias"), details.altTitles)
        assertEquals(SManga.UNKNOWN, details.status)

        respond = { """{"description":"Long","genre":"Genre","altNames":" "}""" }
        val legacy = source.getMangaDetails(existingNovel().apply { url = "/legacy" })
        assertEquals("Long", legacy.description)
        assertEquals("Genre", legacy.genre)
        assertTrue(legacy.altTitles.isEmpty())
    }

    @Test
    fun `details map plugin publication statuses including both hiatus spellings`() = runBlocking {
        for ((label, expected) in mapOf(
            "Ongoing" to SManga.ONGOING,
            "On Hiatus" to SManga.ON_HIATUS,
            "OnHiatus" to SManga.ON_HIATUS,
            "Cancelled" to SManga.CANCELLED,
            "Licensed" to SManga.LICENSED,
            "Unrecognized" to SManga.UNKNOWN,
        )) {
            respond = { buildJsonObject { put("status", label) }.toString() }
            val details = source.getMangaDetails(existingNovel().apply { url = "/status/$label" })
            assertEquals(expected, details.status, label)
        }
    }

    @Test
    fun `chapter rows retain raw paths and first page assignments`() = runBlocking {
        val path = " //chapter//#tail/ "
        respond = {
            """
            {"__tsundokuLayout":"VOLUME","totalPages":1,"chapters":[
              {"path":"$path","page":"First","name":"A &amp; B","chapterNumber":0.5,"scanlator":["A","B"]},
              {"path":"$path","page":"Second","chapterNumber":"extra"},
              {"path":"end","page":"Second"}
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
    @ValueSource(strings = ["""{"page":"First"}""", """{"path":"missing-page"}""", "[]"])
    fun `invalid chapter rejects the list and identifies the offending index`(invalid: String) = runBlocking {
        respond = {
            """{"__tsundokuLayout":"FLAT","totalPages":1,"chapters":[{"path":"ok","page":""},$invalid]}"""
        }

        val error = assertThrows<IllegalArgumentException> { source.getChapterList(existingNovel()) }
        assertEquals("[$PLUGIN_ID] returned an invalid chapter at index 1", error.message)
        assertTrue(source.getNovelStructure(RAW_PATH) == null)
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

    private fun rows(name: String, path: String, hasNextPage: Boolean = true): String = buildJsonObject {
        put(
            "novels",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("name", name)
                        put("path", path)
                    },
                ),
            ),
        )
        put("hasNextPage", hasNextPage)
    }.toString()

    @Suppress("UNCHECKED_CAST")
    private fun browseProbeCache(): MutableMap<String, Pair<String, Long>> =
        JsSource::class.java.getDeclaredField("browseProbeCache").apply { isAccessible = true }
            .get(source) as MutableMap<String, Pair<String, Long>>

    private data class RpcCall(val method: String, val payload: JsonObject) {
        val page: Int get() = payload.getValue("page").jsonPrimitive.int
    }

    private companion object {
        const val PLUGIN_ID = "browse.contract.test"
        const val RAW_PATH = " //novel//raw/#tail/ "
        const val RATE_LIMITED_ERROR = "Too many requests (429). Please try again later."
    }
}
