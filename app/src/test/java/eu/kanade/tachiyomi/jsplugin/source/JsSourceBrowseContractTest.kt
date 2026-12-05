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

    @AfterEach
    fun teardown() {
        applicationScope.cancel()
        Injekt = previousInjekt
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
