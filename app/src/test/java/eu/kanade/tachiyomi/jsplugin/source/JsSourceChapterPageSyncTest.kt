package eu.kanade.tachiyomi.jsplugin.source

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.DomainForwarding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.AlternativeTitlesColumnAdapter
import tachiyomi.data.ChapterThumbnailColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.History
import tachiyomi.data.InstantColumnAdapter
import tachiyomi.data.IntColumnAdapter
import tachiyomi.data.Manga_track
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.novel.NovelStructureRepositoryImpl
import tachiyomi.data.novel.SourceMetadataSqlFixture
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelSection
import tachiyomi.domain.novel.model.NovelStructure
import tachiyomi.domain.novel.model.NovelStructureSnapshot
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.source.model.SourceMetadata
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Instant
import tachiyomi.data.Chapter as SqlChapter
import tachiyomi.data.Manga as SqlManga

/** Real canonical page parsing and native consumption; the isolation case also uses the real SQL repository. */
class JsSourceChapterPageSyncTest {

    private lateinit var runtime: JsRuntime
    private lateinit var applicationScope: CoroutineScope
    private lateinit var source: JsSource
    private lateinit var manga: Manga
    private lateinit var preferences: LibraryPreferences
    private lateinit var structureRepository: NovelStructureRepository
    private val calls = Collections.synchronizedList(mutableListOf<RpcCall>())
    private val reconciliations = mutableListOf<Reconciliation>()
    private var respond: suspend (RpcCall) -> String = { error("Unexpected RPC ${it.method}") }

    @BeforeEach
    fun setup() {
        runtime = mockk()
        applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val domainForwarding = mockk<DomainForwarding>()
        coEvery { runtime.call(any(), any()) } coAnswers {
            val call = RpcCall(firstArg(), Json.parseToJsonElement(secondArg<String>()).jsonObject)
            calls += call
            if (call.method == "plugin.load") canonicalMetadata() else respond(call)
        }
        source = JsSource(
            installedPlugin = InstalledJsPlugin(
                plugin = JsPlugin(
                    id = PLUGIN_ID,
                    name = "Chapter page sync test",
                    baseUrl = "https://source.example/base//",
                    lang = "English",
                    version = "1",
                    apiVersion = 3,
                ),
                code = "exports.default = {};",
                installedVersion = "1",
                repositoryUrl = "https://source.example/plugins.json",
            ),
            hermesRuntime = runtime,
            applicationScope = applicationScope,
            domainForwarding = domainForwarding,
        )
        manga = Manga.create().copy(
            id = 1L,
            source = source.id,
            url = RAW_WORK,
            title = "Paged novel",
            isNovel = true,
        )
        preferences = LibraryPreferences(InMemoryPreferenceStore())
        structureRepository = mockk()
        coEvery { structureRepository.get(manga.id) } returns pagedSnapshot()
        recordReconciliations()
    }

    @AfterEach
    fun teardown() {
        applicationScope.cancel()
    }

    @Test
    fun `canonical thumbnail URL and aspect ratio are mapped without changing the chapter path`() = runBlocking {
        respond = {
            """{"chapters":[{"path":"$RAW_CHAPTER","title":"Chapter","cover":"/thumb.webp","coverAspectRatio":1.8}]}"""
        }
        val chapter = source.getPage(RAW_WORK, "2", forceRefresh = false).single()
        assertEquals(RAW_CHAPTER, chapter.url)
        assertEquals("https://source.example/base/thumb.webp", chapter.thumbnail?.url)
        assertEquals(1.8, chapter.thumbnail?.aspectRatio)
    }

    @Test
    fun `empty page succeeds is cached and reconciles only the requested page`() = runBlocking {
        respond = { EMPTY_PAGE }
        val consumer = consumer()

        repeat(2) {
            val chapters = source.getPage(RAW_WORK, "2", forceRefresh = false)
            assertTrue(chapters.isEmpty())
            consumer.awaitPage(chapters, manga, source, "2")
        }

        assertEquals(listOf(Reconciliation(manga.id, "2", emptyList())), reconciliations.distinct())
        assertEquals(2, reconciliations.size)
        assertPageRequest(pageCalls().single(), RAW_WORK, 2L)
        coVerify(exactly = 2) { structureRepository.reconcilePage(manga.id, "2", emptyList()) }
        coVerify(exactly = 0) { structureRepository.replace(any(), any(), any()) }
        coVerify(exactly = 0) { structureRepository.replaceSnapshot(any(), any()) }
    }

    @Test
    fun `empty page removes only its stale SQL rows and preserves neighboring pages`() = runBlocking {
        SqlFixture.create().use { fixture ->
            fixture.seedNovel(manga)
            val other = manga.copy(id = 2L, url = "$RAW_WORK/other")
            fixture.seedNovel(other)
            val beforeRows = fixture.rows(manga.id)
            val beforeStructure = fixture.structure.get(manga.id)!!
            val beforeOtherRows = fixture.rows(other.id)
            val beforeOtherStructure = fixture.structure.get(other.id)
            val staleIds = beforeStructure.chapterIds("2")
            assertEquals(1, staleIds.size)
            respond = { EMPTY_PAGE }
            val consumer = consumer(fixture.structure)

            repeat(2) {
                consumer.awaitPage(source.getPage(RAW_WORK, "2", false), manga, source, "2")

                val after = fixture.structure.get(manga.id)!!
                assertEquals(beforeRows.filterNot { it.id in staleIds }, fixture.rows(manga.id))
                assertEquals(
                    beforeStructure.copy(
                        sections = beforeStructure.sections.map { section ->
                            if (section.name == "2") section.copy(chapterIds = emptyList()) else section
                        },
                    ),
                    after,
                )
                assertTrue(after.chapterIds("2").isEmpty())
                // Success does not add a durable loaded-empty marker or change the conservative revisit policy.
                assertFalse(after.isSectionLoaded("2"))
                assertEquals(beforeOtherRows, fixture.rows(other.id))
                assertEquals(beforeOtherStructure, fixture.structure.get(other.id))
            }
            assertPageRequest(pageCalls().single(), RAW_WORK, 2L)
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", " ", "{", "null", "[]", "42", "{}",
            "\"{\\\"chapters\\\":[]}\"",
            """{"chapters":null}""",
            """{"chapters":{}}""",
            """{"chapters":false}""",
            """{"chapters":"[]"}""",
            """{"chapters":[null]}""",
            """{"chapters":["chapter"]}""",
            """{"chapters":[[]]}""",
            """{"chapters":[{}]}""",
            """{"chapters":[{"path":"no-title"}]}""",
            """{"chapters":[{"title":"No path"}]}""",
            """{"chapters":[{"path":7,"title":"Bad path"}]}""",
            """{"chapters":[{"path":"bad-title","title":false}]}""",
            """{"chapters":[{"path":"valid","title":"Valid"},{"path":"invalid"}]}""",
        ],
    )
    fun `malformed page is not reconciled or cached and retry succeeds`(response: String) = runBlocking {
        var attempts = 0
        respond = { if (++attempts == 1) response else chapterPage() }
        val consumer = consumer()

        assertThrows<IllegalArgumentException> {
            consumer.awaitPage(source.getPage(RAW_WORK, "2", false), manga, source, "2")
        }
        assertNoReconciliation()
        assertEquals(1, pageCalls().size)

        val recovered = source.getPage(RAW_WORK, "2", false)
        consumer.awaitPage(recovered, manga, source, "2")
        assertEquals(listOf(RAW_CHAPTER), recovered.map { it.url })
        assertEquals(recovered, source.getPage(RAW_WORK, "2", false))
        assertEquals(2, attempts)
        assertEquals(2, pageCalls().size)
        assertEquals("2", reconciliations.single().page)
        assertEquals(listOf(RAW_CHAPTER), reconciliations.single().chapters.map { it.url })
    }

    @Test
    fun `thrown page failure propagates without caching and retry succeeds`() = runBlocking {
        val failure = JsRuntimeException(
            message = "Page request failed",
            jsStack = "page stack",
            pluginErrorCode = "HTTP_ERROR",
            httpStatus = 503,
            errorUrl = "https://source.example/page/2",
        )
        var attempts = 0
        respond = { if (++attempts == 1) throw failure else EMPTY_PAGE }
        val consumer = consumer()

        val actual = assertThrows<JsRuntimeException> {
            consumer.awaitPage(source.getPage(RAW_WORK, "2", false), manga, source, "2")
        }
        assertEquals(failure.message, actual.message)
        assertEquals(failure.jsStack, actual.jsStack)
        assertEquals(failure.pluginErrorCode, actual.pluginErrorCode)
        assertEquals(failure.httpStatus, actual.httpStatus)
        assertEquals(failure.errorUrl, actual.errorUrl)
        assertNoReconciliation()

        val recovered = source.getPage(RAW_WORK, "2", false)
        consumer.awaitPage(recovered, manga, source, "2")
        assertTrue(recovered.isEmpty())
        assertTrue(source.getPage(RAW_WORK, "2", false).isEmpty())
        assertEquals(2, attempts)
        assertEquals(2, pageCalls().size)
        assertEquals(Reconciliation(manga.id, "2", emptyList()), reconciliations.single())
    }

    @Test
    fun `page cancellation propagates without caching or reconciliation and retry succeeds`() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            respond = {
                started.complete(Unit)
                awaitCancellation()
            }
            val consumer = consumer()
            val request = async {
                consumer.awaitPage(source.getPage(RAW_WORK, "2", false), manga, source, "2")
            }
            started.await()
            request.cancel()
            assertThrows<CancellationException> { request.await() }
            assertTrue(request.isCancelled)
            assertNoReconciliation()

            respond = { EMPTY_PAGE }
            consumer.awaitPage(source.getPage(RAW_WORK, "2", false), manga, source, "2")
            assertTrue(source.getPage(RAW_WORK, "2", false).isEmpty())
            assertEquals(2, pageCalls().size)
            assertEquals(Reconciliation(manga.id, "2", emptyList()), reconciliations.single())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["get", "reconcile"])
    fun `empty page consumer propagates repository cancellation`(phase: String) = runBlocking {
        respond = { EMPTY_PAGE }
        val cancellation = CancellationException("cancel page $phase")
        if (phase == "get") {
            coEvery { structureRepository.get(manga.id) } throws cancellation
        } else {
            coEvery { structureRepository.reconcilePage(any(), any(), any()) } throws cancellation
        }
        val chapters = source.getPage(RAW_WORK, "2", false)
        val consumer = consumer()

        val actual = assertThrows<CancellationException> { consumer.awaitPage(chapters, manga, source, "2") }
        assertEquals(cancellation.message, actual.message)
        assertTrue(reconciliations.isEmpty())
        coEvery { structureRepository.get(manga.id) } returns pagedSnapshot()
        recordReconciliations()

        consumer.awaitPage(source.getPage(RAW_WORK, "2", false), manga, source, "2")
        assertEquals(Reconciliation(manga.id, "2", emptyList()), reconciliations.single())
        // The RPC succeeded: repository cancellation does not turn its valid cached result into an RPC failure.
        assertEquals(1, pageCalls().size)
    }

    @Test
    fun `force refresh refetches an older cached empty success`() = runBlocking {
        respond = { EMPTY_PAGE }
        assertTrue(source.getPage(RAW_WORK, "2", false).isEmpty())
        ageCachedPageTimestamp()
        assertTrue(source.getPage(RAW_WORK, "2", false).isEmpty())
        assertEquals(1, pageCalls().size)
        respond = { chapterPage() }

        val refreshed = source.getPage(RAW_WORK, "2", forceRefresh = true)
        consumer().awaitPage(refreshed, manga, source, "2")

        assertEquals(listOf(RAW_CHAPTER), refreshed.map { it.url })
        assertEquals(refreshed, source.getPage(RAW_WORK, "2", false))
        assertEquals(2, pageCalls().size)
        assertEquals(listOf(RAW_CHAPTER), reconciliations.single().chapters.map { it.url })
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "0", "-1", "1.5", "9007199254740992", "9223372036854775808"])
    fun `empty response cannot bypass source safe integer validation`(page: String) = runBlocking {
        respond = { EMPTY_PAGE }

        assertThrows<IllegalArgumentException> { source.getPage(RAW_WORK, page, false) }

        assertTrue(pageCalls().isEmpty())
        assertNoReconciliation()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "0", "-1", "1.5", "01", "+1", " 1", "1 ", "9223372036854775808"])
    fun `empty page consumer rejects invalid or noncanonical page numbers`(page: String) = runBlocking {
        assertThrows<IllegalArgumentException> { consumer().awaitPage(emptyList(), manga, source, page) }
        assertNoReconciliation()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `page above total is rejected before reconciliation for empty and nonempty input`(nonempty: Boolean) =
        runBlocking {
            val chapters = if (nonempty) {
                listOf(
                    SChapter.create().apply {
                        url = RAW_CHAPTER
                        name = "Chapter"
                    },
                )
            } else {
                emptyList()
            }

            assertThrows<IllegalArgumentException> { consumer().awaitPage(chapters, manga, source, "4") }

            assertNoReconciliation()
        }

    @ParameterizedTest
    @ValueSource(longs = [0L, -1L])
    fun `empty page consumer rejects nonpositive totals`(totalPages: Long) = runBlocking {
        coEvery { structureRepository.get(manga.id) } returns pagedSnapshot(totalPages)

        assertThrows<IllegalArgumentException> { consumer().awaitPage(emptyList(), manga, source, "1") }

        assertNoReconciliation()
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing", "flat", "volume"])
    fun `empty page consumer requires an existing paged structure`(kind: String) = runBlocking {
        coEvery { structureRepository.get(manga.id) } returns when (kind) {
            "missing" -> null
            "flat" -> NovelStructureSnapshot(NovelLayout.FLAT, 0L, emptyList())
            else -> NovelStructureSnapshot(NovelLayout.VOLUME, 0L, emptyList())
        }

        assertThrows<IllegalArgumentException> { consumer().awaitPage(emptyList(), manga, source, "1") }

        assertNoReconciliation()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `nonempty page preserves raw paths ordering and configured reversal`(reversed: Boolean) = runBlocking {
        val paths = listOf(RAW_CHAPTER, "$RAW_CHAPTER/")
        respond = { chapterPage(paths) }
        if (reversed) preferences.reversedChapterSources.set(setOf(source.id.toString()))
        val chapters = source.getPage(RAW_WORK, "3", false)
        assertEquals(paths.reversed(), chapters.map { it.url })

        consumer().awaitPage(chapters, manga, source, "3")

        val mapped = reconciliations.single()
        assertEquals(manga.id, mapped.mangaId)
        assertEquals("3", mapped.page)
        assertEquals(if (reversed) paths else paths.reversed(), mapped.chapters.map { it.url })
        assertEquals(listOf(-2_000_000L, -1_999_999L), mapped.chapters.map { it.sourceOrder })
        assertEquals(if (reversed) listOf(10.0, 11.0) else listOf(11.0, 10.0), mapped.chapters.map { it.chapterNumber })
        assertTrue(
            mapped.chapters.all {
                it.mangaId == manga.id &&
                    it.dateUpload == Instant.fromEpochMilliseconds(1_000L) &&
                    it.scanlator == "Group"
            },
        )
        assertPageRequest(pageCalls().single(), RAW_WORK, 3L)
    }

    @ParameterizedTest
    @ValueSource(strings = ["flat", "volume"])
    fun `remote nonpaged empty chapter lists still fail`(kind: String) = runBlocking {
        val layout = if (kind == "flat") NovelLayout.FLAT else NovelLayout.VOLUME

        assertThrows<NoChaptersException> {
            consumer().await(
                emptyList(),
                manga,
                source,
                novelStructureOverride = NovelStructure(layout, 0L, emptyMap()),
            )
        }

        assertNoReconciliation()
        coVerify(exactly = 0) { structureRepository.replace(any(), any(), any()) }
    }

    @Test
    fun `cache lifetimes start after the plugin responds`() = runBlocking {
        var responseAt = 0L
        respond = { call ->
            delay(20)
            responseAt = System.currentTimeMillis()
            when (call.method) {
                "plugin.details" -> chapterDetails("flat", listOf(RAW_CHAPTER to null), pages = 1)
                "plugin.chapter" -> """{"state":"ready","contentType":"novel","html":"Text"}"""
                else -> error("Unexpected RPC ${call.method}")
            }
        }

        fun assertFresh(getter: String) {
            val method = JsSource::class.java.getDeclaredMethod(getter).apply { isAccessible = true }
            val entry = (method.invoke(source) as Map<*, *>).values.single() as Pair<*, *>
            assertTrue((entry.second as Long) >= responseAt, getter)
        }

        source.getChapterList(manga.toSManga())
        assertFresh("getDetailsCache")
        assertFresh("getChaptersCache")
        source.fetchChapterContent(Page(0, RAW_CHAPTER).apply { workPath = RAW_WORK })
        assertFresh("getChapterTextCache")
    }

    @ParameterizedTest
    @ValueSource(strings = ["flat", "volume", "paged"])
    fun `details layout survives the real schema on first open and cached retry`(layout: String) = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work(path = RAW_WORK, source = source.id)
            // A previously failed sync can already have inserted chapters without writing a layout.
            val saved = db.chapter(work, RAW_CHAPTER)
            val secondPath = "$RAW_CHAPTER/new"
            val volume = "Volume 1".takeIf { layout == "volume" }
            respond = {
                chapterDetails(
                    layout,
                    listOf(saved.url to volume, secondPath to volume),
                    pages = 3,
                    releaseLabel = "Last winter",
                )
            }
            val sync = db.sync()

            repeat(2) {
                sync.await(source.getChapterList(work.toSManga()), work, source)

                val rows = db.chapters.getChapterByMangaId(work.id, false)
                assertEquals(setOf(saved.url, secondPath), rows.map { it.url }.toSet())
                val existing = rows.single { it.url == saved.url }
                assertEquals(saved.id, existing.id)
                assertTrue(existing.read && existing.bookmark)
                assertEquals(saved.lastPageRead, existing.lastPageRead)
                val inserted = rows.single { it.url == secondPath }
                assertNull(inserted.dateUpload)
                assertEquals("Last winter", SourceMetadata.chapter(inserted.memo)?.releaseLabel)

                val stored = requireNotNull(db.structure.get(work.id))
                assertEquals(NovelLayout.valueOf(layout.uppercase()), stored.layout)
                assertEquals(if (layout == "paged") 3L else 0L, stored.totalPages)
                val section = stored.sections.single()
                assertEquals(volume ?: if (layout == "paged") "1" else "Default", section.name)
                assertEquals(if (layout == "paged") 1L else null, section.pageNumber)
                assertEquals(rows.map { it.id }.toSet(), section.chapterIds.toSet())
            }
            assertEquals(1, calls.count { it.method == "plugin.details" })
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `volume named 1 is not an existing page on refresh`(layoutAlreadyPaged: Boolean) = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work(path = RAW_WORK, source = source.id)
            val first = db.chapter(work, "/first")
            val saved = db.chapter(work, "/not-on-page-one")
            val other = db.chapter(work, "/other-volume")
            db.structure.replaceSnapshot(
                work.id,
                NovelStructureSnapshot(
                    NovelLayout.VOLUME,
                    0L,
                    listOf(
                        NovelSection("1", null, null, null, listOf(first.id, saved.id)),
                        NovelSection("Other", null, null, null, listOf(other.id)),
                    ),
                ),
            )
            if (layoutAlreadyPaged) {
                // Older builds could update the layout but leave its old volume sections in place.
                db.database.novel_structureQueries.upsertLayout(work.id, NovelLayout.PAGED.value, 3L)
            }
            respond = { chapterDetails("paged", listOf(first.url to null), pages = 3) }

            db.sync().await(source.getChapterList(work.toSManga()), work, source)

            val stored = requireNotNull(db.structure.get(work.id))
            assertEquals(NovelLayout.PAGED, stored.layout)
            assertEquals(3L, stored.totalPages)
            assertEquals(listOf(section("1", first.id)), stored.sections)
            assertEquals(saved, db.chapters.getChapterById(saved.id))
            assertEquals(other, db.chapters.getChapterById(other.id))
        }
    }

    @Test
    fun `shrinking page count only removes out of range section links`() = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work(path = RAW_WORK, source = source.id)
            val first = db.chapter(work, "/first")
            val second = db.chapter(work, "/second")
            val third = db.chapter(work, "/third")
            val removedFromPageOne = db.chapter(work, "/removed-from-page-one")
            db.structure.replaceSnapshot(
                work.id,
                NovelStructureSnapshot(
                    NovelLayout.PAGED,
                    3L,
                    listOf(
                        section("1", first.id, removedFromPageOne.id),
                        section("2", second.id),
                        section("3", third.id),
                    ),
                ),
            )
            respond = { chapterDetails("paged", listOf(first.url to null), pages = 2) }

            db.sync().await(source.getChapterList(work.toSManga()), work, source)

            val stored = requireNotNull(db.structure.get(work.id))
            assertEquals(2L, stored.totalPages)
            assertEquals(listOf(section("1", first.id), section("2", second.id)), stored.sections)
            assertNull(db.chapters.getChapterById(removedFromPageOne.id))
            assertEquals(second, db.chapters.getChapterById(second.id))
            assertEquals(third, db.chapters.getChapterById(third.id))
        }
    }

    @Test
    fun `structured refresh retains the 54th chapter membership after unrelated cache eviction`() = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work(path = RAW_WORK, source = source.id)
            val saved = (1..53).map { db.chapter(work, "/chapter/$it") }
            val section = "Volume 46-54"
            db.structure.replace(
                work.id,
                NovelStructure(NovelLayout.VOLUME, 0, saved.associate { it.url to section }),
                saved,
            )
            respond = {
                chapterDetails("volume", (1..54).map { "/chapter/$it" to section }, pages = 0)
            }
            val fetched = source.getStructuredMangaUpdate(
                work.toSManga(),
                saved.map(Chapter::toSChapter),
                fetchDetails = false,
                fetchChapters = true,
            )
            // More than eight other works used to evict structure independently of the chapter list.
            repeat(16) { index ->
                source.getChapterList(work.toSManga().apply { url = "/other-work/$index" })
            }
            db.sync().await(
                fetched.update.chapters,
                work,
                source,
                novelStructureOverride = fetched.structure,
            )

            val rows = db.chapters.getChapterByMangaId(work.id)
            assertEquals(54, rows.size)
            assertEquals(rows.map { it.id }.toSet(), db.structure.get(work.id)!!.chapterIds(section))
            saved.forEach { before ->
                val after = rows.single { it.url == before.url }
                assertEquals(before.id, after.id)
                assertEquals(before.read, after.read)
                assertEquals(before.bookmark, after.bookmark)
                assertEquals(before.lastPageRead, after.lastPageRead)
            }
        }
    }

    @Test
    fun `structured source without matching structure fails before inserting a chapter`() = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work(path = RAW_WORK, source = source.id)
            val saved = db.chapter(work, "/49")
            val structure = NovelStructure(NovelLayout.VOLUME, 0, mapOf(saved.url to "Volume"))
            db.structure.replace(work.id, structure, listOf(saved))
            val incoming = listOf(saved.toSChapter(), saved.toSChapter().apply { url = "/50" })

            assertThrows<IllegalStateException> { db.sync().await(incoming, work, source) }
            assertThrows<IllegalArgumentException> {
                db.sync().await(incoming, work, source, novelStructureOverride = structure)
            }
            assertEquals(listOf(saved), db.chapters.getChapterByMangaId(work.id))
            assertEquals(setOf(saved.id), db.structure.get(work.id)!!.chapterIds("Volume"))
        }
    }

    private fun chapterDetails(
        layout: String,
        paths: List<Pair<String, String?>>,
        pages: Int,
        releaseLabel: String? = null,
    ) = buildJsonObject {
        put("layout", layout)
        if (layout == "paged") put("totalPages", pages)
        put(
            "chapters",
            JsonArray(
                paths.mapIndexed { index, (path, volume) ->
                    buildJsonObject {
                        put("path", path)
                        put("title", "Chapter ${index + 1}")
                        put("number", index + 1)
                        if (volume != null) put("page", volume)
                        if (releaseLabel != null) put("releaseLabel", releaseLabel)
                    }
                },
            ),
        )
    }.toString()

    private fun consumer(repository: NovelStructureRepository = structureRepository) = SyncChaptersWithSource(
        downloadManager = mockk(),
        downloadProvider = mockk(),
        chapterRepository = mockk(),
        shouldUpdateDbChapter = mockk(),
        updateManga = mockk(),
        updateChapter = mockk(),
        getChaptersByMangaId = mockk(),
        getExcludedScanlators = mockk(),
        libraryPreferences = preferences,
        translatedChapterRepository = mockk(),
        novelStructureRepository = repository,
    )

    private fun recordReconciliations() {
        coEvery { structureRepository.reconcilePage(any(), any(), any()) } coAnswers {
            reconciliations += Reconciliation(firstArg(), secondArg(), thirdArg<List<Chapter>>().toList())
        }
    }

    private fun assertNoReconciliation() {
        assertTrue(reconciliations.isEmpty())
        coVerify(exactly = 0) { structureRepository.reconcilePage(any(), any(), any()) }
    }

    private fun pageCalls(): List<RpcCall> = calls.filter { it.method == "plugin.getChapterPage" }

    private fun assertPageRequest(call: RpcCall, work: String, page: Long) {
        assertEquals(setOf("id", "key", "path", "page"), call.payload.keys)
        assertEquals(JsonPrimitive(PLUGIN_ID), call.payload["id"])
        assertEquals(JsonPrimitive(PLUGIN_ID), call.payload["key"])
        assertEquals(JsonPrimitive(work), call.payload["path"])
        assertEquals(JsonPrimitive(page), call.payload["page"])
    }

    private fun ageCachedPageTimestamp() {
        // This fixture fetched exactly one page. Keep its real session key and change only its timestamp.
        val getter = JsSource::class.java.getDeclaredMethod("getPageCache").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val cache = getter.invoke(source) as ConcurrentHashMap<*, Pair<List<SChapter>, Long>>
        val entry = cache.entries.single()
        entry.setValue(entry.value.first to (System.currentTimeMillis() - 1_000L))
    }

    private fun canonicalMetadata() = buildJsonObject {
        put("apiVersion", 3)
        put("id", PLUGIN_ID)
        put("name", "Chapter page sync test")
        put("version", "1")
        put("lang", "English")
        put("baseUrl", "https://source.example/base//")
        put("defaultContentType", "novel")
        put("contentWarning", 0)
        put("imageRequestInit", JsonObject(emptyMap()))
    }.toString()

    private fun chapterPage(paths: List<String> = listOf(RAW_CHAPTER)) = buildJsonObject {
        put(
            "chapters",
            JsonArray(
                paths.mapIndexed { index, path ->
                    buildJsonObject {
                        put("path", path)
                        put("title", "Chapter ${10 + index}")
                        put("number", 10 + index)
                        put("releasedAt", "1970-01-01T00:00:01.000Z")
                        put("scanlators", JsonArray(listOf(JsonPrimitive("Group"))))
                    }
                },
            ),
        )
    }.toString()

    private fun pagedSnapshot(totalPages: Long = 3L) = NovelStructureSnapshot(
        NovelLayout.PAGED,
        totalPages,
        listOf(section("1", 11L), section("2", 22L), section("3", 33L)),
    )

    private fun section(name: String, vararg ids: Long) = NovelSection(
        name = name,
        pageNumber = name.toLong(),
        path = null,
        cover = null,
        chapterIds = ids.toList(),
    )

    private data class RpcCall(val method: String, val payload: JsonObject)

    private data class Reconciliation(val mangaId: Long, val page: String, val chapters: List<Chapter>)

    private class SqlFixture private constructor(
        private val driver: JdbcSqliteDriver,
        database: Database,
    ) : AutoCloseable {
        private val chapters = ChapterRepositoryImpl(database)
        val structure = NovelStructureRepositoryImpl(database)

        suspend fun seedNovel(manga: Manga) {
            driver.execute(
                null,
                """
                INSERT INTO manga (
                    id, source_id, remote_url, remote_title, remote_status, remote_update_strategy,
                    remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags,
                    state_chapter_fetch_interval, state_cover_last_modified, state_initialized, state_is_novel
                ) VALUES (?, ?, ?, ?, 0, 0, X'7b7d', 1, '', 0, 0, 0, 0, 1, 1)
                """.trimIndent(),
                4,
            ) {
                bindLong(0, manga.id)
                bindLong(1, manga.source)
                bindString(2, manga.url)
                bindString(3, manga.title)
            }.await()
            val inserted = chapters.addAll(
                (1L..3L).map { page ->
                    Chapter.create().copy(
                        mangaId = manga.id,
                        url = " //stored/${manga.id}//$page#tail/ ",
                        name = "Stored chapter $page",
                        sourceOrder = page,
                        read = page != 2L,
                        bookmark = page == 1L,
                        lastPageRead = (page * 7).toInt(),
                        dateFetch = Instant.fromEpochMilliseconds(page * 100),
                        dateUpload = Instant.fromEpochMilliseconds(page * 50),
                        chapterNumber = page.toDouble(),
                        memo = buildJsonObject { put("identity", "raw // $page") },
                    )
                },
            )
            assertEquals(3, inserted.size)
            structure.replaceSnapshot(
                manga.id,
                NovelStructureSnapshot(
                    NovelLayout.PAGED,
                    3L,
                    inserted.mapIndexed { index, chapter ->
                        NovelSection((index + 1).toString(), index + 1L, null, null, listOf(chapter.id))
                    },
                ),
            )
        }

        suspend fun rows(mangaId: Long) = chapters.getChapterByMangaId(mangaId, false).sortedBy { it.id }

        override fun close() = driver.close()

        companion object {
            suspend fun create(): SqlFixture {
                val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    Database.Schema.create(driver).await()
                    driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
                    return SqlFixture(
                        driver,
                        Database(
                            driver,
                            historyAdapter = History.Adapter(read_atAdapter = InstantColumnAdapter),
                            mangaAdapter = SqlManga.Adapter(
                                remote_genreAdapter = StringListColumnAdapter,
                                remote_update_strategyAdapter = UpdateStrategyColumnAdapter,
                                remote_memoAdapter = MemoColumnAdapter,
                                remote_alternative_titlesAdapter = AlternativeTitlesColumnAdapter,
                                user_favorite_atAdapter = InstantColumnAdapter,
                                state_chapter_last_updateAdapter = InstantColumnAdapter,
                                state_chapter_next_updateAdapter = InstantColumnAdapter,
                                state_cover_last_modifiedAdapter = InstantColumnAdapter,
                            ),
                            chapterAdapter = SqlChapter.Adapter(
                                remote_date_uploadAdapter = InstantColumnAdapter,
                                remote_memoAdapter = MemoColumnAdapter,
                                user_last_page_readAdapter = IntColumnAdapter,
                                state_date_fetchAdapter = InstantColumnAdapter,
                                remote_thumbnailAdapter = ChapterThumbnailColumnAdapter,
                            ),
                            manga_trackAdapter = Manga_track.Adapter(
                                start_dateAdapter = InstantColumnAdapter,
                                finish_dateAdapter = InstantColumnAdapter,
                            ),
                        ),
                    )
                } catch (error: Throwable) {
                    driver.close()
                    throw error
                }
            }
        }
    }

    private companion object {
        const val PLUGIN_ID = "chapter.page.sync.test"
        const val RAW_WORK = " //novel//raw/#tail/ "
        const val RAW_CHAPTER = " //chapter//raw/#tail/ "
        const val EMPTY_PAGE = """{"chapters":[]}"""
    }
}
