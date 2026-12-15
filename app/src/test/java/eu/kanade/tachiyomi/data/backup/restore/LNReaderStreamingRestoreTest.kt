package eu.kanade.tachiyomi.data.backup.restore

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.jsplugin.BackupPluginInstallResult
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.novel.model.NovelLayout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LNReaderStreamingRestoreTest {
    @TempDir lateinit var directory: File
    private val context = mockk<Context>()
    private val resolver = mockk<ContentResolver>()
    private val uri = mockk<Uri>()
    private val plugins = mockk<JsPluginManager>(relaxed = true)
    private val categories = mockk<CategoriesRestorer>(relaxed = true)
    private val manga = mockk<MangaRestorer>()
    private val notifier = mockk<BackupNotifier>()
    private val plugin = JsPlugin("test", "Test", "https://example.org", version = "1")
    private var opens = 0
    private var restoreBytesRead = 0L

    @Test
    fun `v1 and v2 write categories plugins and chapters before reading the whole library`() = runBlocking {
        for (format in listOf(1, 2)) {
            opens = 0
            restoreBytesRead = 0
            val file = backup(format)
            val importer = importer(file)
            var restored = 0
            coEvery { manga.restore(any<BackupManga>(), any()) } coAnswers {
                if (restored == 0) {
                    assertEquals(2, opens)
                    assertTrue(
                        restoreBytesRead < file.length() / 2,
                        "First novel must be saved before later novels are decoded",
                    )
                }
                val value = firstArg<BackupManga>()
                assertTrue(value.favorite)
                assertEquals(200, value.chapters.size)
                assertEquals(1, value.categories.size)
                restored++
                restored.toLong()
            }
            val result = importer.import(uri, LNReaderBackupImporter.ImportOptions(restoreLocalNovels = false))
            assertEquals(100, restored, result.logFile.readText())
            assertEquals(100, result.novelCount)
            assertEquals(1, result.categoryCount)
            assertEquals(1, result.installedPluginCount)
            assertEquals(0, result.errorCount)
            coVerify { categories.invoke(match { it.single().name == "Saved" }) }
            coVerify { plugins.installPluginFromBackup(any(), "plugin code", null, null, null) }
            assertTrue(
                directory.listFiles().orEmpty().none {
                    it.name.startsWith("lnreader-plugins-") ||
                        it.name.startsWith("lnreader-download-")
                },
            )
        }
    }

    @Test
    fun `cancellation while saving a novel stops restore`() {
        val importer = importer(backup(2))
        coEvery { manga.restore(any<BackupManga>(), any()) } throws CancellationException("stop")
        assertThrows(CancellationException::class.java) { runBlocking { importer.import(uri) } }
        coVerify(exactly = 1) { manga.restore(any<BackupManga>(), any()) }
        assertTrue(directory.listFiles().orEmpty().none { it.name.startsWith("lnreader-plugins-") })
    }

    @Test
    fun `invalid manifest prevents writes and cleans extracted archives`() {
        val importer = importer(backup(3))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { importer.import(uri) } }
        coVerify(exactly = 0) { categories.invoke(any()) }
        coVerify(exactly = 0) { manga.restore(any<BackupManga>(), any()) }
        assertTrue(directory.listFiles().orEmpty().none { it.name.startsWith("lnreader-plugins-") })
    }

    @Test
    fun failedWritesAreReportedRatherThanCountedAsRestored() = runBlocking {
        val importer = importer(backup(2))
        coEvery { manga.restore(any<BackupManga>(), any()) } coAnswers {
            if (firstArg<BackupManga>().url == "/0") error("Database write failed")
            1L
        }
        val result = importer.import(uri)
        assertEquals(99, result.novelCount)
        assertEquals(1, result.errorCount)
        assertTrue(result.logFile.readText().contains("Database write failed"))
    }

    @Test
    fun `restore normalizes chapter sections and reports unusable pages and positions`() = runBlocking {
        fun chapter(path: String, page: String, position: Int? = null) =
            LNReaderBackupImporter.LNChapter(path = path, name = path, page = page, position = position)

        fun novel(name: String, pages: Int, vararg chapters: LNReaderBackupImporter.LNChapter) =
            LNReaderBackupImporter.LNNovel(
                name = name,
                path = name,
                pluginId = "test",
                inLibrary = true,
                totalPages = pages,
                chapters = chapters.toList(),
            )

        val novels = listOf(
            novel("flat", 0, chapter("a", "dEfAuLt"), chapter("b", " ")),
            novel(
                "volumes", 0, chapter("late", " Two ", 5), chapter("unfiled", ""),
                chapter("early", "Two", 1), chapter("first", "One", 3), chapter("second", "One", 3),
                chapter("mixed-a", "Mixed", 4), chapter("mixed-b", "Mixed"), chapter("neg", "Negative", -1),
            ),
            novel(
                "paged", 10, chapter("tail", "10"), chapter("two", "2"), chapter("raw//#", " "),
                chapter("zero", "0"), chapter("padded", "01"), chapter("outside", "11"), chapter("text", "X"),
            ),
            novel("negative", -1),
        )
        val importer = importer(backup(2, novels), novels.size)
        val restored = mutableMapOf<String, BackupManga>()
        coEvery { manga.restore(any<BackupManga>(), any()) } coAnswers {
            val value = firstArg<BackupManga>()
            restored[value.url] = value
            restored.size.toLong()
        }

        val result = importer.import(uri)
        val log = result.logFile.readText()
        assertEquals(setOf("flat", "volumes", "paged"), restored.keys, log)
        fun verify(name: String, layout: NovelLayout, pages: Long, vararg groups: Pair<String, List<String>>) {
            val manga = restored.getValue(name)
            val structure = requireNotNull(manga.novelStructure)
            assertEquals(layout, structure.novelLayout())
            assertEquals(pages, structure.totalPages)
            assertEquals(groups.toList(), structure.sections.map { it.name to it.chapterUrls })
            assertEquals(groups.flatMap { it.second }, manga.chapters.map { it.url })
            assertEquals(
                groups.map { if (layout == NovelLayout.PAGED) it.first.toLong() else null },
                structure.sections.map { it.pageNumber },
            )
        }

        verify("flat", NovelLayout.FLAT, 0, "Default" to listOf("a", "b"))
        verify(
            "volumes",
            NovelLayout.VOLUME,
            0,
            "Two" to listOf("early", "late"),
            "Default" to listOf("unfiled"),
            "One" to listOf("first", "second"),
            "Mixed" to listOf("mixed-a", "mixed-b"),
            "Negative" to listOf("neg"),
        )
        verify("paged", NovelLayout.PAGED, 10, "1" to listOf("raw//#"), "2" to listOf("two"), "10" to listOf("tail"))
        for (page in listOf("0", "01", "11", "X")) assertTrue("invalid page '$page'" in log, log)
        assertTrue("invalid chapter positions in 'One'" in log, log)
        assertTrue("invalid chapter positions in 'Mixed'" in log, log)
        assertTrue("invalid chapter positions in 'Negative'" in log, log)
        assertTrue("Invalid totalPages" in log, log)
    }

    @Test
    fun `chapter release dates restore epoch milliseconds and supported timestamp formats`() = runBlocking {
        val zone = ZoneId.systemDefault()
        val day = LocalDate.of(2024, 2, 13)
        val localTime = day.atTime(14, 25, 36).atZone(zone).toInstant().toEpochMilli()
        val dates = listOf(
            null to 0L,
            "" to 0L,
            "  " to 0L,
            "not a date" to 0L,
            "-123456789" to -123456789L,
            "2024-02-13 14:25:36" to localTime,
            "2024-02-13T14:25:36.789+05:30" to Instant.parse("2024-02-13T08:55:36.789Z").toEpochMilli(),
            "2024-02-13T14:25:36" to localTime,
            "2024-02-13" to day.atStartOfDay(zone).toInstant().toEpochMilli(),
        )
        val novel = LNReaderBackupImporter.LNNovel(
            name = "Dates",
            path = "/dates",
            pluginId = "test",
            inLibrary = true,
            chapters = dates.mapIndexed { index, (date, _) ->
                LNReaderBackupImporter.LNChapter(name = "Chapter $index", path = "/$index", releaseTime = date)
            },
        )
        val importer = importer(backup(2, listOf(novel)), 1)
        val restored = slot<BackupManga>()
        coEvery { manga.restore(capture(restored), any()) } returns 1L

        val result = importer.import(uri)

        assertEquals(0, result.errorCount, result.logFile.readText())
        assertEquals(
            dates.mapIndexed { index, (_, millis) -> "/$index" to millis }.toMap(),
            restored.captured.chapters.associate { it.url to it.dateUpload },
        )
    }

    @Test
    fun `import preserves publication states and treats unfamiliar labels as unknown`() = runBlocking {
        val labels = listOf(
            null,
            "ONGOING",
            "Completed",
            "Licensed",
            "Publishing Finished",
            "Cancelled",
            "On Hiatus",
            "Draft",
        )
        val novels = labels.mapIndexed { index, label ->
            LNReaderBackupImporter.LNNovel(
                name = "Novel $index",
                path = "/$index",
                pluginId = "test",
                inLibrary = true,
                status = label,
            )
        }
        val importer = importer(backup(2, novels), novels.size)
        val restored = mutableMapOf<String, Int>()
        coEvery { manga.restore(any<BackupManga>(), any()) } coAnswers {
            val novel = firstArg<BackupManga>()
            restored[novel.url] = novel.status
            restored.size.toLong()
        }

        val result = importer.import(uri)

        assertEquals(0, result.errorCount, result.logFile.readText())
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 0), novels.map { restored.getValue(it.path) })
    }

    private fun importer(file: File, novelCount: Int = 100): LNReaderBackupImporter {
        every { notifier.showRestoreProgress(any(), any(), any(), any(), any()) } answers {
            val title = firstArg<String>()
            if (title.startsWith("Reading backup metadata")) assertTrue(arg<Boolean>(4))
            if (title.startsWith("Restoring novels")) {
                assertEquals(novelCount, arg<Int>(2))
                assertTrue(arg<Int>(1) in 0..novelCount)
            }
            mockk(relaxed = true)
        }
        every { context.contentResolver } returns resolver
        every { context.cacheDir } returns directory
        every { resolver.openFileDescriptor(uri, "r") } throws FileNotFoundException("Stream provider")
        every { resolver.openInputStream(uri) } answers {
            opens++
            if (opens == 1) {
                file.inputStream()
            } else {
                object : FilterInputStream(file.inputStream()) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                        super.read(buffer, offset, length).also { if (it > 0) restoreBytesRead += it }
                }
            }
        }
        every { plugins.availableCatalog } returns MutableStateFlow(JsPluginManager.AvailableCatalog())
        every { plugins.installedPlugins } returns MutableStateFlow(emptyList())
        coEvery { plugins.normalizeBackupPlugins(any()) } returns listOf(plugin)
        coEvery { plugins.installPluginFromBackup(any(), any(), any(), any(), any()) } returns
            BackupPluginInstallResult(plugin, installed = true)
        return LNReaderBackupImporter(
            context = context, notifier = notifier, jsPluginManager = plugins, categoriesRestorer = categories,
            mangaRestorer = manga, getMangaByUrlAndSourceId = mockk(relaxed = true),
            stubSourceRepository = mockk(relaxed = true), sourceManager = mockk(relaxed = true),
            downloadProvider = mockk(relaxed = true), coverCache = mockk(relaxed = true),
            downloadCache = mockk(relaxed = true), getLibraryManga = mockk(relaxed = true),
            libraryPreferences = LibraryPreferences(
                InMemoryPreferenceStore(),
            ),
            localNovelFileSystem = mockk(relaxed = true),
            settingsRestorer = mockk(relaxed = true),
        )
    }

    private fun backup(format: Int, novels: List<LNReaderBackupImporter.LNNovel>? = null): File {
        val nested = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry(if (format == 1) "Plugins/test/index.js" else "test/index.js"))
                zip.write("plugin code".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        val file = File(directory, "backup-$format.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            fun entry(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
            novels?.forEachIndexed { id, novel ->
                entry(
                    "NovelAndChapters/$id.json",
                    Json.encodeToString(LNReaderBackupImporter.LNNovel.serializer(), novel.copy(id = id)),
                )
            }
            repeat(if (novels == null) 100 else 0) { id ->
                val chapters = (1..200).joinToString(",") { chapter ->
                    """{"id":$chapter,"name":"Chapter $chapter","path":"/$id/$chapter","unread":true}"""
                }
                entry(
                    "NovelAndChapters/$id.json",
                    """{"id":$id,"name":"Novel $id","path":"/$id","pluginId":"test","inLibrary":true,"chapters":[$chapters]}""",
                )
            }
            entry("Category.json", """[{"name":"Saved","novelIds":[${(0..99).joinToString(",")}]}]""")
            entry("Plugins.json", """[{"id":"test","name":"Test","site":"https://example.org","version":"1"}]""")
            zip.putNextEntry(ZipEntry(if (format == 1) "download.zip" else "plugins.zip"))
            zip.write(nested)
            zip.closeEntry()
            entry(
                "Version.json",
                """{"appVersion":"2.1.3","formatVersion":$format,"sections":{"downloadedFiles":false}}""",
            )
        }
        return file
    }
}
