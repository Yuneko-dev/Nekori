package eu.kanade.tachiyomi.jsplugin.source

import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsplugin.ScreenPluginWorkflow
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.network.interceptor.DomainForwarding
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.reader.ReaderViewModelTestFixture
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.source.model.PluginHomepageAction
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.SubmittedPluginListing
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.source.model.StubSource
import tachiyomi.source.model.SourceMetadata
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Native control/cache integration only: not a claim of RN/Hermes or physical network execution. */
class JsSourceWorkflowContractTest {
    private lateinit var runtime: JsRuntime
    private lateinit var scope: CoroutineScope
    private lateinit var source: JsSource
    private val calls = java.util.Collections.synchronizedList(mutableListOf<Call>())
    private val ended = Channel<String>(Channel.UNLIMITED)
    private var serial = 0
    private var value = "before"
    private var defaultContentType = "novel"
    private var chapter: suspend (Call) -> String = { call ->
        """{"state":"ready","contentType":"novel","html":"${call.session ?: "background"}:$value"}"""
    }

    private data class Call(val method: String, val args: JsonObject, val session: String?)

    @BeforeEach
    fun setup() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        runtime = mockk()
        val domainForwarding = mockk<DomainForwarding>(relaxed = true)
        every { domainForwarding.rewrite(any(), fromJsPlugin = true) } answers { firstArg() }
        coEvery { runtime.call(any(), any(), any()) } coAnswers {
            val call = Call(firstArg(), Json.parseToJsonElement(secondArg<String>()).jsonObject, thirdArg())
            calls += call
            when (call.method) {
                "plugin.load", "plugin.metadata" -> metadata(call.session)
                "host.sessionBegin" -> """{"sessionId":"session-${++serial}"}"""
                "host.sessionEnd" -> {
                    ended.send(call.args.getValue("sessionId").jsonPrimitive.content)
                    "null"
                }
                "plugin.unload", "host.settingsRestore" -> "null"
                "plugin.chapter" -> chapter(call)
                "plugin.resolveUrl" -> {
                    val path = call.args.getValue("path").jsonPrimitive.content
                    """{"url":"https://resolved.invalid$path"}"""
                }
                "plugin.settingSet" -> {
                    this@JsSourceWorkflowContractTest.value = "after"
                    "null"
                }
                "plugin.homepage" -> """[{"type":"custom","title":"Exact","value":"raw//action"}]"""
                "plugin.homepageAction", "plugin.search" ->
                    """{"items":[{"title":"Title","path":" //raw//# "}],"hasNextPage":false}"""
                "plugin.filters", "plugin.settings" -> """{"definitions":[],"values":{}}"""
                "plugin.filterSuggestions" -> """{"suggestions":[{"label":"shown","value":" raw "}]}"""
                "host.settingsExport" -> """{"schemaVersion":1,"pluginId":"workflow","persistent":{"flag":false}}"""
                else -> error("Unexpected test transport")
            }
        }
        source = JsSource(
            installedPlugin = InstalledJsPlugin(
                JsPlugin("workflow", "Workflow", "https://default.invalid/", version = "1"),
                "code",
                "1",
                "",
            ),
            hermesRuntime = runtime,
            applicationScope = scope,
            domainForwarding = domainForwarding,
        )
    }

    @AfterEach
    fun teardown() {
        scope.cancel()
    }

    @Test
    fun `V3 loading and workflow RPC deadlines allow retry on the same source`() = runTest {
        var stalled = "plugin.load"
        coEvery { runtime.call(any(), any(), any()) } coAnswers {
            val method = firstArg<String>()
            if (method == stalled) awaitCancellation()
            when (method) {
                "plugin.load" -> metadata(null)
                "plugin.homepage" -> "[]"
                "plugin.settings" -> """{"definitions":[],"values":{}}"""
                "plugin.search" -> """{"items":[],"hasNextPage":false}"""
                else -> error("Unexpected test transport")
            }
        }
        assertThrows<TimeoutException> { source.readHomepage() }
        stalled = "plugin.homepage"
        assertThrows<TimeoutException> { source.readHomepage() }
        stalled = "plugin.search"
        assertThrows<TimeoutException> { source.readBrowse(SubmittedPluginListing.Search("book"), 1) }
        stalled = "plugin.settings"
        assertThrows<TimeoutException> { source.readInputs(PluginInputSchemaKind.SETTING) }
        stalled = ""
        assertTrue(source.readHomepage().entries.isEmpty())
        assertTrue(source.readInputs(PluginInputSchemaKind.SETTING).definitions.isEmpty())
    }

    @Test
    fun `downloaded chapter link resolves on tap without starting the plugin for passive readers`() = runTest {
        ReaderViewModelTestFixture(
            scheduler = testScheduler,
            sourceId = source.id,
            pluginWorkflowSessions = PluginWorkflowSessions(scope),
        ).use { fixture ->
            every { fixture.sourceManager.getOrStub(source.id) } returns source
            val first = fixture.domainChapter.copy(url = "/raw//one?part=1#read")
            val second = first.copy(id = 2, name = "Two", url = "/raw//two?part=2#read")
            fixture.chapter.chapter = first
            fixture.chapter.pageLoader = DownloadPageLoader(
                fixture.chapter,
                fixture.manga,
                source,
                fixture.downloads,
                fixture.downloadProvider,
            )
            fixture.installChapter(withLoader = false)
            val model = fixture.model

            assertEquals(null, model.getChapterUrl(first))
            assertEquals(null, model.pluginSessionId)
            assertTrue(calls.isEmpty())
            assertEquals(
                "https://resolved.invalid/raw//one?part=1#read",
                model.resolveChapterLink(checkNotNull(model.state.value.visibleChapter)),
            )

            model.setNovelVisibleChapter(second)
            assertEquals(first.id, model.state.value.currentChapter?.chapter?.id)
            assertEquals(
                "https://resolved.invalid/raw//two?part=2#read",
                model.resolveChapterLink(checkNotNull(model.state.value.visibleChapter)),
            )
            assertEquals(1, calls.count { it.method == "host.sessionBegin" })
            val resolutions = calls.filter { it.method == "plugin.resolveUrl" }
            assertEquals(
                listOf(first.url, second.url),
                resolutions.map { it.args.getValue("path").jsonPrimitive.content },
            )
            assertTrue(resolutions.all { it.args.getValue("kind").jsonPrimitive.content == "chapter" })
            assertTrue(resolutions.all { it.session == checkNotNull(model.pluginSessionId) })
        }
    }

    @Test
    fun `reader offers chapter link actions after late source registration without starting the plugin`() = runTest {
        ReaderViewModelTestFixture(
            scheduler = testScheduler,
            sourceId = source.id,
            pluginWorkflowSessions = PluginWorkflowSessions(scope),
        ).use { fixture ->
            val registered = MutableStateFlow<List<Source>>(emptyList())
            val id = fixture.manga.source
            every { fixture.sourceManager.sources } returns registered
            every { fixture.sourceManager.getOrStub(id) } returns StubSource(id, "en", "Workflow", isJsSource = true)
            fixture.installChapter(withLoader = false)
            val availability = fixture.model.observeChapterLinkSupport(id)
            assertFalse(availability.first())

            every { fixture.sourceManager.get(id) } returns source
            registered.value = listOf(source)
            assertTrue(availability.first())
            assertTrue(calls.isEmpty())
            assertEquals("https://resolved.invalid/one", fixture.model.resolveChapterLink(fixture.domainChapter))
        }
    }

    @Test
    fun `reader rejects a non-web URL returned by the chapter link resolver`() = runTest {
        ReaderViewModelTestFixture(
            scheduler = testScheduler,
            sourceId = source.id,
            pluginWorkflowSessions = PluginWorkflowSessions(scope),
        ).use { fixture ->
            every { fixture.sourceManager.getOrStub(source.id) } returns source
            val nonWeb = """{"url":"mailto:demo@example.invalid"}"""
            coEvery { runtime.call("plugin.resolveUrl", any(), any()) } returns nonWeb
            fixture.installChapter(withLoader = false)
            assertEquals(null, fixture.model.resolveChapterLink(fixture.domainChapter))
        }
    }

    @Test
    fun `screen starts lazily shares a lease across overlapping reads and closes once`() = runBlocking {
        val sessions = PluginWorkflowSessions(scope)
        val screen = ScreenPluginWorkflow { sessions.acquire(it) }
        assertEquals(null, screen.sessionId)
        assertTrue(calls.isEmpty())
        val first = async { screen.bind(source) }
        val second = async { screen.bind(source) }
        assertTrue(first.await() === second.await())
        assertEquals(1, calls.count { it.method == "host.sessionBegin" })
        val token = screen.sessionId
        screen.close()
        screen.close()
        assertEquals(token, withTimeout(5_000) { ended.receive() })
        assertThrows<kotlinx.coroutines.CancellationException> { screen.bind(source) }
        assertEquals(1, calls.count { it.method == "host.sessionEnd" })
    }

    @Test
    fun `closing while a plugin starts releases the late lease`() = runBlocking {
        val sessions = PluginWorkflowSessions(scope)
        val started = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        val screen = ScreenPluginWorkflow {
            val lease = sessions.acquire(it)
            started.complete(lease.sessionId)
            release.await()
            lease
        }
        val pending = async { screen.bind(source) }
        val token = withTimeout(5_000) { started.await() }
        screen.close()
        release.complete(Unit)
        assertThrows<kotlinx.coroutines.CancellationException> { pending.await() }
        assertEquals(token, withTimeout(5_000) { ended.receive() })
        assertEquals(null, screen.source)
    }

    @Test
    fun `navigation leases retain one session and background cache never borrows its values`() = runBlocking {
        val sessions = PluginWorkflowSessions(scope)
        val browse = sessions.acquire(source)
        val details = sessions.acquire(source, browse.sessionId)
        val independent = sessions.acquire(source)
        assertEquals(browse.sessionId, details.sessionId)
        assertNotEquals(details.sessionId, independent.sessionId)
        fun page() = Page(0, " /chapter//# ").apply { workPath = " /work// " }
        assertEquals("${browse.sessionId}:before", browse.source.fetchChapterContent(page()).html)
        assertEquals("background:before", source.fetchChapterContent(page()).html)
        assertEquals("${independent.sessionId}:before", independent.source.fetchChapterContent(page()).html)
        browse.close()
        assertFalse(calls.any { it.method == "host.sessionEnd" })
        details.close()
        assertEquals(details.sessionId, withTimeout(5_000) { ended.receive() })
        assertEquals(1, calls.count { it.method == "host.sessionEnd" })
        assertThrows<IllegalStateException> { browse.source.fetchChapterContent(page()) }
        assertThrows<IllegalStateException> { source.contextStamp(browse.sessionId) }
        assertEquals("${independent.sessionId}:before", independent.source.fetchChapterContent(page()).html)
        independent.close()
        assertEquals(independent.sessionId, withTimeout(5_000) { ended.receive() })
        assertEquals(2, calls.count { it.method == "host.sessionEnd" })
        assertTrue(calls.filter { it.method.startsWith("plugin.") }.all { "sessionId" !in it.args })
    }

    @Test
    fun `acknowledged settings invalidate cached content without requiring refresh success`() = runBlocking {
        val lease = PluginWorkflowSessions(scope).acquire(source)
        val page = Page(0, "/chapter").apply { workPath = "/work" }
        assertTrue(lease.source.fetchChapterContent(page).html.endsWith(":before"))
        val stamp = source.contextStamp(lease.sessionId)
        lease.source.setSetting("flag", PluginInputValue.BooleanValue(false), lease.sessionId)
        assertNotEquals(stamp, source.contextStamp(lease.sessionId))
        assertTrue(lease.source.fetchChapterContent(page).html.endsWith(":after"))
        assertEquals(2, calls.count { it.method == "plugin.chapter" })
        val write = calls.single { it.method == "plugin.settingSet" }
        assertEquals("flag", write.args["storageKey"]?.jsonPrimitive?.content)
        assertEquals("false", write.args["value"]?.jsonPrimitive?.content)
        lease.close()
    }

    @Test
    fun `reset uses identity and workflow options and invalidates only after null acknowledgement`() = runBlocking {
        val lease = PluginWorkflowSessions(scope).acquire(source)
        val page = Page(0, "/chapter").apply { workPath = "/work" }
        assertTrue(lease.source.fetchChapterContent(page).html.endsWith(":before"))
        val stamp = source.contextStamp(lease.sessionId)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { runtime.call("host.settingsReset", any(), any()) } coAnswers {
            calls += Call(firstArg(), Json.parseToJsonElement(secondArg<String>()).jsonObject, thirdArg())
            entered.complete(Unit)
            release.await()
            this@JsSourceWorkflowContractTest.value = "after"
            "null"
        }
        val reset = async { source.resetSettings(lease.sessionId) }
        withTimeout(5_000) { entered.await() }
        assertEquals(stamp, source.contextStamp(lease.sessionId))
        assertTrue(lease.source.fetchChapterContent(page).html.endsWith(":before"))
        release.complete(Unit)
        reset.await()
        assertNotEquals(stamp, source.contextStamp(lease.sessionId))
        assertTrue(lease.source.fetchChapterContent(page).html.endsWith(":after"))
        assertEquals(2, calls.count { it.method == "plugin.chapter" })
        val call = calls.single { it.method == "host.settingsReset" }
        assertEquals(Json.parseToJsonElement("""{"id":"workflow","key":"workflow"}"""), call.args)
        assertEquals(lease.sessionId, call.session)
        assertFalse(calls.any { it.method == "plugin.settingSet" || it.method == "plugin.settings" })
        lease.close()
    }

    @Test
    fun `session metadata never becomes a last session global and unknown process token starts fresh`() = runBlocking {
        val sessions = PluginWorkflowSessions(scope)
        val first = sessions.acquire(source)
        val second = sessions.acquire(source, "unknown-process-token")
        assertNotEquals("unknown-process-token", second.sessionId)
        assertEquals("https://${first.sessionId}.invalid/", first.source.getCurrentBaseUrl())
        assertEquals("https://${second.sessionId}.invalid/", second.source.getCurrentBaseUrl())
        assertEquals("https://${first.sessionId}.invalid/", first.source.baseUrl)
        assertEquals("https://default.invalid/", source.baseUrl)
        val retained = first.retain()
        first.close()
        first.close()
        assertFalse(
            calls.any {
                it.method == "host.sessionEnd" && it.args["sessionId"]?.jsonPrimitive?.content == retained.sessionId
            },
        )
        retained.close()
        second.close()
    }

    @Test
    fun `backup values use background host transport not session or activation arguments`() = runBlocking {
        val lease = PluginWorkflowSessions(scope).acquire(source)
        val snapshot = lease.source.exportPluginSettings(false)
        lease.source.restorePluginSettings(snapshot)
        val export = calls.single { it.method == "host.settingsExport" }
        val restore = calls.single { it.method == "host.settingsRestore" }
        assertEquals(null, export.session)
        assertEquals(null, restore.session)
        assertEquals("false", export.args["includePrivatePreferences"]?.jsonPrimitive?.content)
        assertEquals(Json.parseToJsonElement(snapshot), restore.args["snapshot"])
        assertFalse(calls.any { it.method == "host.activationCommit" })
        lease.close()
    }

    @Test
    fun `typed browse suggestions and hints stay source payload with session only in options`() = runBlocking {
        val mixedSource = JsSource(
            installedPlugin = InstalledJsPlugin(
                JsPlugin(
                    "workflow",
                    "Workflow",
                    "https://default.invalid/",
                    version = "1",
                    defaultContentType = "mixed",
                ),
                "code",
                "1",
                "",
            ),
            hermesRuntime = runtime,
            applicationScope = scope,
            domainForwarding = mockk(relaxed = true),
        )
        defaultContentType = "mixed"
        val lease = PluginWorkflowSessions(scope).acquire(mixedSource)
        lease.source.readBrowse(SubmittedPluginListing.Homepage(PluginHomepageAction.Custom("raw//action")), 8)
        lease.source.readSuggestions(PluginInputSchemaKind.SETTING, "key", "query", persistentMapOf())
        val page = Page(0, "raw//chapter").apply {
            workPath = "raw//work"
            contentHints = SourceMetadata.ContentHints("mixed", "image")
        }
        lease.source.fetchChapterContent(page)
        page.contentHints = SourceMetadata.ContentHints()
        lease.source.fetchChapterContent(page)
        val browse = calls.single { it.method == "plugin.homepageAction" }
        assertEquals(lease.sessionId, browse.session)
        assertEquals("8", browse.args["page"]?.jsonPrimitive?.content)
        assertFalse("filters" in browse.args)
        assertEquals(
            "setting",
            calls.single { it.method == "plugin.filterSuggestions" }.args["kind"]?.jsonPrimitive?.content,
        )
        val chapters = calls.filter { it.method == "plugin.chapter" }
        assertEquals(2, chapters.size)
        assertEquals(
            "image",
            chapters.first().args["contentHints"]?.jsonObject?.get("chapterContentType")?.jsonPrimitive?.content,
        )
        assertFalse("contentHints" in chapters.last().args)
        assertTrue(chapters.all { it.args["work"]?.jsonPrimitive?.content == "raw//work" })
        lease.close()
    }

    @Test
    fun `non-mixed plugin omits stale contentHints when fetching chapter`() = runBlocking {
        val page = Page(0, "raw//chapter").apply {
            workPath = "raw//work"
            contentHints = SourceMetadata.ContentHints("mixed", "image")
        }
        source.fetchChapterContent(page)
        val call = calls.single { it.method == "plugin.chapter" }
        assertFalse("contentHints" in call.args)
    }

    @Test
    fun `retired source cannot reload production key or publish a late cached result`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        chapter = {
            entered.complete(Unit)
            release.await()
            """{"state":"ready","contentType":"novel","html":"late"}"""
        }
        val task = async { source.fetchChapterContent(Page(0, "/c").apply { workPath = "/w" }) }
        entered.await()
        source.retire()
        release.complete(Unit)
        assertThrows<kotlinx.coroutines.CancellationException> { task.await() }
        val loads = calls.count { it.method == "plugin.load" }
        assertThrows<IllegalStateException> { source.fetchChapterContent(Page(0, "/c").apply { workPath = "/w" }) }
        assertEquals(loads, calls.count { it.method == "plugin.load" })
    }

    @Test
    fun `closing a session evicts its native snapshot before JS acknowledges or rejects`() = runBlocking {
        val closedToken = source.beginSession()
        val closed = source.forSession(closedToken)
        val keptToken = source.beginSession()
        val kept = source.forSession(keptToken)
        val otherToken = source.beginSession()
        closed.refreshContextMetadata()
        kept.refreshContextMetadata()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { runtime.call("host.sessionEnd", any(), any()) } coAnswers {
            if (Json.parseToJsonElement(secondArg<String>()).jsonObject.getValue("sessionId").jsonPrimitive.content ==
                closedToken
            ) {
                entered.complete(Unit)
                release.await()
                error("Injected session close failure")
            }
            "null"
        }
        val close = async { runCatching { source.endSession(closedToken) } }
        try {
            withTimeout(5_000) { entered.await() }
            assertEquals("https://default.invalid/", closed.baseUrl)
            assertEquals("https://$keptToken.invalid/", kept.baseUrl)
            assertThrows<IllegalStateException> { closed.contextStamp(closedToken) }
            withTimeout(5_000) { source.endSession(otherToken) }
        } finally {
            release.complete(Unit)
        }
        assertEquals("Injected session close failure", close.await().exceptionOrNull()?.message)
        source.endSession(closedToken) // Idempotent: do not call the failed host a second time.
        source.retire()
        source.endSession(keptToken) // Even a replaced source releases its local snapshot.
        assertEquals("https://default.invalid/", kept.baseUrl)
    }

    @Test
    fun `unanswered JS close has a deadline and cannot resurrect a session`() = runTest {
        val token = source.beginSession()
        val bound = source.forSession(token)
        bound.refreshContextMetadata()
        coEvery { runtime.call("host.sessionEnd", any(), any()) } coAnswers { awaitCancellation() }
        assertThrows<TimeoutException> { source.endSession(token) }
        assertEquals("https://default.invalid/", bound.baseUrl)
        assertThrows<IllegalStateException> { bound.contextStamp(token) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["plugin.chapter", "plugin.details", "plugin.getChapterPage"])
    fun `hot cache hits do not wait for unrelated misses in the same RPC family`(method: String) = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val rpcCount = AtomicInteger()
        coEvery { runtime.call(method, any(), any()) } coAnswers {
            rpcCount.incrementAndGet()
            val path = Json.parseToJsonElement(secondArg<String>()).jsonObject.getValue("path").jsonPrimitive.content
            if (path == "/slow") {
                entered.complete(Unit)
                release.await()
            }
            when (method) {
                "plugin.chapter" -> """{"state":"ready","contentType":"novel","html":"$path"}"""
                "plugin.details" -> """{"title":"$path","chapters":[],"layout":"flat"}"""
                else -> """{"chapters":[]}"""
            }
        }
        suspend fun read(view: JsSource, path: String) = when (method) {
            "plugin.chapter" -> view.fetchChapterContent(Page(0, path).apply { workPath = "/book" }).html
            "plugin.details" -> view.getMangaDetails(SManga.create().apply { url = path }).title
            else -> view.getPage(path, "1", forceRefresh = false).size.toString()
        }

        val hot = read(source, "/hot")
        val token = source.beginSession()
        val slow = async { read(source.forSession(token), "/slow") }
        try {
            withTimeout(5_000) {
                entered.await()
                assertEquals(hot, read(source, "/hot"))
                assertFalse(slow.isCompleted)
            }
        } finally {
            release.complete(Unit)
        }
        slow.await()
        assertEquals(2, rpcCount.get())
        source.endSession(token)
    }

    @Test
    fun failedActivationReattachesPreviousPluginOnlyOnceBeforeReuse() = runBlocking {
        source.readHomepage()
        assertEquals(1, calls.count { it.method == "plugin.load" })
        assertThrows<IllegalStateException> {
            source.pauseForActivation { error("Rejected candidate") }
        }
        assertTrue(source.isActive)
        source.readHomepage()
        source.readHomepage()
        assertEquals(2, calls.count { it.method == "plugin.load" })
        assertEquals("code", calls.last { it.method == "plugin.load" }.args.getValue("code").jsonPrimitive.content)
    }

    private fun metadata(session: String?) =
        """{"apiVersion":3,"id":"workflow","name":"Workflow","version":"1",""" +
            """"baseUrl":"https://${session ?: "default"}.invalid/","defaultContentType":"$defaultContentType",""" +
            """"contentWarning":0,"imageRequestInit":{}}"""
}
