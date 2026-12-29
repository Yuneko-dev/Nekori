package eu.kanade.tachiyomi.data.backup.create

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.domain.chapter.interactor.pagedSourceOrder
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.LNReaderBackupImporter
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.ChapterContentReader
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.SManga
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.core.archive.novelImageUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.model.History
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelSection
import tachiyomi.domain.novel.model.NovelStructureSnapshot
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalNovelSource
import tachiyomi.source.model.SourceMetadata
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.time.Instant

class LNReaderBackupExporterTest {
    @TempDir lateinit var directory: File

    private val shared = plugin("shared", "Shared", """const a = require("@libs/fetch"); exports.default = a""")
    private val nekoriOnly = plugin("nekori", "Nekori only", """const a=require("@nekori/api/plugin");""")
    private val uninstalled = plugin("gone", "Gone", "").plugin

    private val novels = mutableListOf<Manga>()
    private val chapters = mutableMapOf<Long, List<Chapter>>()
    private val structures = mutableMapOf<Long, NovelStructureSnapshot>()
    private val history = mutableMapOf<Long, List<History>>()
    private val categories = mutableListOf(Category(0, "", 0, 0))
    private val categoryPairs = mutableListOf<Pair<Long, Long>>()
    private val downloads = mutableMapOf<Long, ChapterContentReader.ExportContent?>()
    private val contentTypes = mutableMapOf<Long, String>()
    private val unreadable = mutableSetOf<Long>()
    private val localSource = mockk<LocalNovelSource> { every { id } returns LocalNovelSource.ID }
    private val coverCache = mockk<CoverCache> { every { getCustomCoverFile(any()) } returns File("/none") }

    @Test
    fun `chapters are numbered from the oldest and keep their progress`() {
        val readAt = LocalDateTime.of(2026, 3, 4, 5, 6, 7).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        novels += novel(7, shared.plugin).copy(
            description = "Text",
            genre = listOf("Action", "", "Drama"),
            status = SManga.ON_HIATUS.toLong(),
            thumbnailUrl = "https://example.org/cover.jpg",
        )
        // Newest first, as sources return them.
        chapters[7] = listOf(
            chapter(72, 7, order = 0).copy(bookmark = true, lastPageRead = 40),
            chapter(71, 7, order = 1).copy(
                read = true,
                lastPageRead = 100,
                dateUpload = Instant.parse("2026-01-02T03:04:05Z"),
                chapterNumber = 1.0,
            ),
        )
        history[7] = listOf(History(1, 71, Instant.fromEpochMilliseconds(readAt), 90_000))

        val backup = export()

        val novel = backup.novel(7)
        assertEquals("shared", novel.text("pluginId"))
        assertEquals("On Hiatus", novel.text("status"))
        assertEquals("Action,Drama", novel.text("genres"))
        assertEquals("https://example.org/cover.jpg", novel.text("cover"))
        assertEquals("0", novel.text("totalPages"))
        val (first, second) = novel.getValue("chapters").jsonArray.map { it.jsonObject }
        assertEquals("/7/71", first.text("path"))
        assertEquals("2026-01-02T03:04:05.000Z", first.text("releaseTime"))
        assertEquals("2026-03-04 05:06:07", first.text("readTime"))
        assertEquals("90000", first.text("timeSpent"))
        assertFalse(first.getValue("unread").jsonPrimitive.boolean)
        assertEquals(0, first.getValue("position").jsonPrimitive.int)
        assertEquals("/7/72", second.text("path"))
        assertEquals("null", second.text("readTime"))
        assertEquals("null", second.text("chapterNumber"))
        assertEquals("40", second.text("progress"))
        assertTrue(second.getValue("bookmark").jsonPrimitive.boolean)
        assertEquals(1, second.getValue("position").jsonPrimitive.int)
        assertTrue(listOf(first, second).all { it.text("page") == "1" && it.text("isDownloaded") == "false" })
    }

    @Test
    fun `Nekori imports an exported library with the same order, pages and categories`() {
        novels += novel(1, shared.plugin)
        novels += novel(2, shared.plugin)
        chapters[1] = listOf(chapter(13, 1, order = 0), chapter(12, 1, order = 1), chapter(11, 1, order = 2))
        structures[1] = NovelStructureSnapshot(
            NovelLayout.VOLUME,
            0,
            listOf(section("Volume 1", null, 12, 11), section("Volume 2", null, 13)),
        )
        // The order of paged novels, see pagedSourceOrder.
        chapters[2] = listOf(
            chapter(21, 2, order = 0),
            chapter(22, 2, order = 1),
            chapter(23, 2, order = -1_000_000),
        )
        structures[2] = NovelStructureSnapshot(
            NovelLayout.PAGED,
            3,
            listOf(section("1", 1, 21, 22), section("2", 2, 23)),
        )
        categories += Category(5, "Second", 2, 0, Category.CONTENT_TYPE_NOVEL)
        categories += Category(9, "First", 1, 0)
        categories += Category(6, "Manga", 3, 0, Category.CONTENT_TYPE_MANGA)
        categoryPairs += listOf(1L to 5L, 1L to 9L, 2L to 0L)

        val backup = export()
        val exported = backup.json("Category.json").jsonArray.map { it.jsonObject }
        assertEquals(listOf("Default", "First", "Second"), exported.map { it.text("name") })
        assertEquals(listOf("[2]", "[1]", "[1]"), exported.map { it.getValue("novelIds").toString() })
        assertEquals(listOf("1", "3", "4"), exported.map { it.text("id") })

        val imported = import(backup)
        val volumes = imported.getValue("/1")
        assertEquals(listOf("/1/11", "/1/12", "/1/13"), volumes.chapters.sortedByDescending { it.sourceOrder }.urls())
        assertEquals(2, volumes.categories.size)
        val paged = imported.getValue("/2")
        assertEquals(3L, paged.novelStructure!!.totalPages)
        assertEquals(
            chapters.getValue(2).associate { it.url to it.sourceOrder },
            paged.chapters.associate { it.url to it.sourceOrder },
        )
    }

    @Test
    fun `chapters of a paged novel are exported in reading order`() {
        novels += novel(3, shared.plugin)
        // Pages 3 to 9 and 11 are not loaded yet. The repository returns the chapters in no useful order.
        val pages = mapOf(1L to listOf(31L, 32, 33), 2L to listOf(38L, 34), 10L to listOf(35L, 39), 12L to listOf(30L))
        chapters[3] = pages
            .flatMap { (page, ids) ->
                ids.mapIndexed { index, id -> chapter(id, 3, pagedSourceOrder(totalPages = 12, page, index)) }
            }
            .sortedBy { it.id }
        structures[3] = NovelStructureSnapshot(
            NovelLayout.PAGED,
            12,
            pages.map { (page, ids) -> section("$page", page, *ids.toLongArray()) },
        )

        val novel = export().novel(3)

        assertEquals("12", novel.text("totalPages"))
        assertEquals(
            pages.flatMap { (page, ids) -> ids.mapIndexed { index, id -> "page $page, $index: /3/$id" } },
            novel.getValue("chapters").jsonArray.map { it.jsonObject }
                .map { "page ${it.text("page")}, ${it.text("position")}: ${it.text("path")}" },
        )
    }

    @Test
    fun `the chapters of all volumes are one page in reading order`() {
        novels += novel(4, shared.plugin)
        // Names that are no numbers, one that is, and a chapter outside of all volumes.
        chapters[4] =
            listOf(41L, 42, 43, 44, 45).mapIndexed { index, id -> chapter(id, 4, order = 4L - index) }.shuffled()
        structures[4] = NovelStructureSnapshot(
            NovelLayout.VOLUME,
            0,
            listOf(section("Prologue", null, 41), section("2", null, 44, 43), section("", null, 45)),
        )

        val novel = export().novel(4)

        assertEquals("0", novel.text("totalPages"))
        assertEquals(
            listOf("1, 0: /4/41", "1, 1: /4/42", "1, 2: /4/43", "1, 3: /4/44", "1, 4: /4/45"),
            novel.getValue("chapters").jsonArray.map { it.jsonObject }
                .map { "${it.text("page")}, ${it.text("position")}: ${it.text("path")}" },
        )
    }

    @Test
    fun `only novels are exported, whatever their plugin offers`() {
        fun type(
            name: String?,
        ) = SourceMetadata.mergeWork(JsonObject(emptyMap()), SourceMetadata.Work(contentType = name))
        contentTypes += mapOf(shared.plugin.sourceId() to "mixed", nekoriOnly.plugin.sourceId() to "video")
        novels += novel(1, shared.plugin).copy(memo = type("novel"))
        novels += novel(2, shared.plugin).copy(memo = type("image"))
        novels += novel(3, shared.plugin) // Mixed, and nothing says what it is
        novels += novel(4, nekoriOnly.plugin)
        novels += novel(5, uninstalled).copy(memo = type("video"))
        novels += novel(6, uninstalled)

        val backup = export()

        assertEquals(
            setOf("NovelAndChapters/1.json", "NovelAndChapters/6.json"),
            backup.files.keys.filterTo(HashSet()) { it.startsWith("NovelAndChapters/") },
        )
        assertEquals(listOf("Novel 2", "Novel 3", "Novel 4", "Novel 5"), backup.result.skippedNovels)
    }

    @Test
    fun `an export without a single novel fails, and one with some succeeds`() {
        novels += novel(1, shared.plugin)
        novels += novel(2, shared.plugin)
        unreadable += listOf(1L, 2L)
        assertThrows(IOException::class.java) { export() }

        unreadable -= 2L
        val backup = export()
        assertEquals(1, backup.result.novelCount)
        assertEquals(listOf("Novel 1: broken row"), backup.result.errors)

        contentTypes += shared.plugin.sourceId() to "image"
        unreadable.clear()
        assertThrows(IOException::class.java) { export() }
    }

    @Test
    fun `the runtime decides which plugins run in LNReader, and the imports only if it has not said so`() {
        novels += novel(1, shared.plugin)
        val plugins = listOf(
            shared.copy(isLNReader = false),
            nekoriOnly.copy(isLNReader = true),
            plugin("old", "Old", """require("@libs/fetch")"""),
            plugin("oldNekori", "Old Nekori", """require("@nekori/api/plugin")"""),
        )
        val backup = export(plugins = plugins)
        assertEquals(listOf("nekori", "old"), backup.json("Plugins.json").jsonArray.map { it.jsonObject.text("id") })
        assertEquals(listOf("Shared"), backup.result.missingPlugins)
    }

    @Test
    fun `only plugins without Nekori modules are exported, and the others are reported`() {
        novels += novel(1, shared.plugin)
        novels += novel(2, nekoriOnly.plugin)
        novels += novel(3, uninstalled)
        novels += novel(4, uninstalled).copy(source = 99, title = "Orphan")

        val backup = export()

        assertEquals(listOf("shared"), backup.json("Plugins.json").jsonArray.map { it.jsonObject.text("id") })
        assertEquals("https://example.org", backup.json("Plugins.json").jsonArray[0].jsonObject.text("site"))
        assertEquals(setOf("shared/index.js", "shared/custom.css"), backup.archive("plugins.zip").keys)
        assertEquals("nekori", backup.novel(2).text("pluginId"))
        assertEquals("gone", backup.novel(3).text("pluginId"))
        assertEquals(3, backup.result.novelCount)
        assertEquals(listOf("Nekori only"), backup.result.missingPlugins)
        assertEquals(listOf("Orphan (Source 99)"), backup.result.skippedNovels)
    }

    @Test
    fun `downloaded and local chapters carry their images`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2)
        novels += novel(1, shared.plugin)
        novels += novel(2, shared.plugin).copy(source = LocalNovelSource.ID, url = "Book")
        chapters[1] = listOf(chapter(11, 1, 2), chapter(12, 1, 1), chapter(13, 1, 0))
        chapters[2] = listOf(chapter(21, 2, 0))
        downloads[11] = ChapterContentReader.ExportContent(
            """<p>Hi</p><img src="${novelImageUrl("a b.png")}">""",
            mapOf("a b.png" to png),
        )
        downloads[12] = null
        coEvery { localSource.fetchChapterContent(match { it.url == "/2/21" }) } returns
            ChapterContent.fromLegacy("""<img src="${novelImageUrl("img/x.png")}">""")
        coEvery { localSource.getChapterImage(any(), "img/x.png") } answers { ByteArrayInputStream(png) }

        val backup = export(LNReaderExportOptions(downloadedChapters = true))

        val files = backup.archive("novel-files.zip")
        assertEquals(setOf("shared/1/11/index.html", "local/2/21/index.html"), files.keys)
        val image = """<img src="data:image/png;base64,iVBORwEC">"""
        assertEquals("<p>Hi</p>$image", files.getValue("shared/1/11/index.html").decodeToString())
        assertEquals(image, files.getValue("local/2/21/index.html").decodeToString())
        assertEquals(
            mapOf("/1/11" to "true", "/1/12" to "false", "/1/13" to "false"),
            backup.novel(1).getValue("chapters").jsonArray
                .associate { it.jsonObject.text("path") to it.jsonObject.text("isDownloaded") },
        )
        assertEquals("true", backup.novel(2).text("isLocal"))
        assertEquals(2, backup.result.downloadedChapterCount)
        assertEquals(1, backup.result.errors.size)
    }

    @Test
    fun `sections left out are declared as missing`() {
        novels += novel(1, shared.plugin)
        val backup = export(LNReaderExportOptions(plugins = false))
        assertEquals(setOf("Version.json", "NovelAndChapters/1.json", "Category.json"), backup.files.keys)
        val version = backup.json("Version.json").jsonObject
        assertEquals("2", version.text("formatVersion"))
        assertEquals(
            """{"library":true,"settings":false,"plugins":false,"downloadedFiles":false}""",
            version.getValue("sections").toString(),
        )
    }

    @Test
    fun `an empty section holds the marker LNReader expects`() {
        novels += novel(1, nekoriOnly.plugin)
        val backup = export(plugins = listOf(nekoriOnly), options = LNReaderExportOptions(downloadedChapters = true))
        assertEquals(setOf(".lnreader-empty-section"), backup.archive("plugins.zip").keys)
        assertEquals(setOf(".lnreader-empty-section"), backup.archive("novel-files.zip").keys)
    }

    @Test
    fun `a picked cover is stored in the backup`() {
        novels += novel(1, shared.plugin).copy(thumbnailUrl = "https://example.org/cover.jpg")
        every { coverCache.getCustomCoverFile(1) } returns File(directory, "cover").apply { writeText("image") }
        val backup = export()
        assertEquals("/Novels/shared/1/cover.png", backup.novel(1).text("cover"))
        assertEquals("image", backup.files.getValue("Covers/1").decodeToString())
    }

    @Test
    fun `an empty library is an error`() {
        assertThrows(IOException::class.java) { export() }
    }

    private class Backup(val files: Map<String, ByteArray>, val result: LNReaderBackupExporter.Result) {
        fun json(name: String) = Json.parseToJsonElement(files.getValue(name).decodeToString())
        fun novel(id: Long) = json("NovelAndChapters/$id.json").jsonObject
        fun archive(name: String) = unzip(files.getValue(name))
    }

    private fun export(
        options: LNReaderExportOptions = LNReaderExportOptions(),
        plugins: List<InstalledJsPlugin> = listOf(shared, nekoriOnly),
    ): Backup = runBlocking {
        val output = ByteArrayOutputStream()
        val result = ZipOutputStream(output).use { exporter(plugins).writeBackup(it, options) }
        File(directory, BACKUP_NAME).writeBytes(output.toByteArray())
        Backup(unzip(output.toByteArray()), result)
    }

    private fun exporter(plugins: List<InstalledJsPlugin>): LNReaderBackupExporter {
        val context = mockk<Context>(relaxed = true)
        val mangaRepository = mockk<MangaRepository> {
            // Like the real query, which does not read the memo.
            coEvery { getFavoritesEntryPaged(any(), any()) } answers {
                novels.filter { it.id > firstArg<Long>() }.map { it.copy(memo = JsonObject(emptyMap())) }
            }
            coEvery { getMangaById(any()) } answers {
                val id = firstArg<Long>()
                if (id in unreadable) error("broken row")
                novels.first { it.id == id }
            }
        }
        val sources = mockk<SourceManager> {
            every { getOrStub(any()) } answers {
                val sourceId = firstArg<Long>()
                val type = contentTypes[sourceId]
                when {
                    sourceId == LocalNovelSource.ID -> localSource
                    type != null -> mockk<JsSource> {
                        every { id } returns sourceId
                        every { defaultContentType } returns type
                    }
                    else -> mockk {
                        every { id } returns sourceId
                        every { name } returns "Source $sourceId"
                    }
                }
            }
        }
        val pluginManager = mockk<JsPluginManager> {
            every { installedPlugins } returns MutableStateFlow(plugins)
            every { availableCatalog } returns
                MutableStateFlow(JsPluginManager.AvailableCatalog(plugins = listOf(uninstalled)))
        }
        val reader = mockk<ChapterContentReader> {
            val files = downloads.keys.associateWith { mockk<UniFile>() }
            every { findChapterFiles(any(), any(), any()) } returns files
            files.forEach { (id, file) -> every { readExportContent(file, any()) } returns downloads[id] }
        }
        return LNReaderBackupExporter(
            context = context,
            mangaRepository = mangaRepository,
            chapterRepository = mockk<ChapterRepository> {
                coEvery { getChapterByMangaId(any(), any()) } answers { chapters[firstArg()].orEmpty() }
            },
            categoryRepository = mockk<CategoryRepository> {
                coEvery { getAllMangaCategoryPairs() } returns categoryPairs
            },
            getCategories = mockk<GetCategories> { coEvery { await() } returns categories },
            getHistory = mockk<GetHistory> {
                coEvery { await(any<Long>()) } answers { history[firstArg()].orEmpty() }
            },
            novelStructureRepository = mockk<NovelStructureRepository>().also { repository ->
                coEvery { repository.get(any()) } answers { structures[firstArg()] }
            },
            sourceManager = sources,
            jsPluginManager = pluginManager,
            chapterContentReader = reader,
            coverCache = coverCache,
        )
    }

    private fun import(backup: Backup): Map<String, BackupManga> = runBlocking {
        val uri = mockk<Uri>()
        val file = File(directory, BACKUP_NAME)
        val resolver = mockk<ContentResolver> {
            every { openFileDescriptor(uri, "r") } throws FileNotFoundException()
            every { openInputStream(uri) } answers { file.inputStream() }
        }
        val context = mockk<Context> {
            every { contentResolver } returns resolver
            every { cacheDir } returns directory
        }
        val restored = mutableMapOf<String, BackupManga>()
        val mangaRestorer = mockk<MangaRestorer> {
            coEvery { restore(any<BackupManga>(), any<List<BackupCategory>>()) } answers {
                firstArg<BackupManga>().let { restored[it.url] = it }
                1L
            }
        }
        val result = LNReaderBackupImporter(
            context = context,
            notifier = null,
            jsPluginManager = mockk(relaxed = true) {
                every { availableCatalog } returns MutableStateFlow(JsPluginManager.AvailableCatalog())
                every { installedPlugins } returns MutableStateFlow(listOf(shared))
                coEvery { normalizeBackupPlugins(any()) } returns listOf(shared.plugin)
            },
            categoriesRestorer = mockk<CategoriesRestorer>(relaxed = true),
            mangaRestorer = mangaRestorer,
            getMangaByUrlAndSourceId = mockk(relaxed = true),
            stubSourceRepository = mockk(relaxed = true),
            sourceManager = mockk(relaxed = true),
            downloadProvider = mockk(relaxed = true),
            coverCache = mockk(relaxed = true),
            downloadCache = mockk(relaxed = true),
            getLibraryManga = mockk(relaxed = true),
            libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
            localNovelFileSystem = mockk(relaxed = true),
            settingsRestorer = mockk(relaxed = true),
        ).import(uri, LNReaderBackupImporter.ImportOptions(restorePlugins = false))
        assertEquals(backup.result.novelCount, result.novelCount, result.logFile.readText())
        assertEquals(0, result.errorCount, result.logFile.readText())
        restored
    }

    private fun novel(id: Long, plugin: JsPlugin) = Manga.create().copy(
        id = id,
        url = "/$id",
        title = "Novel $id",
        source = plugin.sourceId(),
        isNovel = true,
    )

    private fun chapter(id: Long, novelId: Long, order: Long) = Chapter.create().copy(
        id = id,
        mangaId = novelId,
        url = "/$novelId/$id",
        name = "Chapter $id",
        sourceOrder = order,
    )

    private fun section(name: String, page: Long?, vararg ids: Long) = NovelSection(
        name,
        page,
        null,
        null,
        ids.toList(),
    )

    private fun plugin(id: String, name: String, code: String) = InstalledJsPlugin(
        plugin = JsPlugin(id, name, "https://example.org", "English", "1.0.0"),
        code = code,
        installedVersion = "1.0.0",
        repositoryUrl = "",
        customCSS = "p{}".takeIf { id == "shared" }.orEmpty(),
    )

    private companion object {
        const val BACKUP_NAME = "backup.zip"

        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

        fun List<eu.kanade.tachiyomi.data.backup.models.BackupChapter>.urls() = map { it.url }

        fun unzip(bytes: ByteArray): Map<String, ByteArray> = buildMap {
            ZipInputStream(bytes.inputStream()).use { zip ->
                generateSequence(zip::getNextEntry).forEach { put(it.name, zip.readBytes()) }
            }
        }
    }
}
