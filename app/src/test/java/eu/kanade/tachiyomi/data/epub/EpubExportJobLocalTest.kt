package eu.kanade.tachiyomi.data.epub

import android.app.Notification
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.text.TextUtils
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.app.di.AppGraph
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import mihon.core.archive.EpubReader
import mihon.core.archive.NOVEL_IMAGE_SCHEME
import mihon.core.archive.archiveReader
import mihon.core.metro.GraphProvider
import nl.adaptivity.xmlutil.serialization.XML
import org.jsoup.Jsoup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.source.local.LocalNovelSource
import tachiyomi.source.local.image.LocalNovelCoverManager
import tachiyomi.source.local.io.LocalNovelSourceFileSystem
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

/** Real local lookup, chapter builder, text/image reads and worker/Session output; only platform I/O is substituted. */
class EpubExportJobLocalTest {

    @TempDir
    lateinit var root: File

    private var previousRun: Any? = null
    private lateinit var localDirectory: File
    private lateinit var graph: AppGraph
    private lateinit var context: Context
    private lateinit var resolver: ContentResolver
    private lateinit var fileSystem: LocalNovelSourceFileSystem
    private lateinit var source: LocalNovelSource
    private val mangaRepository = mockk<MangaRepository>()
    private val chapterRepository = mockk<ChapterRepository>()
    private val uris = mutableMapOf<String, Uri>()
    private val frontImage = png(0xFFFF0000.toInt())
    private val mainImage = png(0xFF0000FF.toInt())
    private val manga = Manga.create().copy(id = 7L, source = LocalNovelSource.ID, title = "Local book")

    @BeforeEach
    fun setUp() {
        previousRun = activeRunField.get(null)
        activeRunField.set(null, null)
        localDirectory = File(root, "local").apply { mkdirs() }
        val cache = File(root, "cache").apply { mkdirs() }
        resolver = mockk()
        graph = mockk(relaxed = true)
        context = mockk(moreInterfaces = arrayOf(GraphProvider::class)) {
            every { applicationContext } returns this@mockk
            every { (this@mockk as GraphProvider<*>).graph } returns graph
            every { cacheDir } returns cache
            every { contentResolver } returns resolver
        }
        mockkStatic(Uri::class, SystemClock::class)
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers {
            firstArg<CharSequence?>()?.isEmpty() ?: true
        }
        every { Uri.fromFile(any()) } answers { fileUri(firstArg()) }
        every { Uri.parse(any()) } answers { uri(firstArg()) }
        every { SystemClock.elapsedRealtime() } returns 1_000L
        mockkStatic(
            "mihon.core.archive.UniFileExtensionsKt",
            "tachiyomi.core.common.i18n.LocalizeKt",
            "eu.kanade.tachiyomi.util.system.NotificationExtensionsKt",
            "eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt",
        )
        every { context.stringResource(any<StringResource>()) } returns "Local"
        every { context.stringResource(any<StringResource>(), *anyVararg()) } returns "Complete"
        every { context.cancelNotification(any()) } just Runs
        every { context.notify(any(), any<Notification>()) } just Runs
        coEvery { any<CoroutineWorker>().setForegroundSafely() } just Runs
        val builder = mockk<NotificationCompat.Builder>()
        every { builder.setContentTitle(any()) } returns builder
        every { builder.setContentText(any()) } returns builder
        every { builder.setProgress(any(), any(), any()) } returns builder
        every { builder.build() } returns mockk()
        every { context.notificationBuilder(any(), any()) } returns builder

        // Read real ZIP fixture bytes through the existing ArchiveReader seam, not native mmap on the JVM.
        every { any<UniFile>().archiveReader(context) } answers {
            zipReader(File(requireNotNull(firstArg<UniFile>().filePath)))
        }
        fileSystem = LocalNovelSourceFileSystem(
            mockk<StorageManager> {
                every { getLocalNovelSourceDirectory() } returns UniFile.fromFile(localDirectory)
            },
        )
        val preferences = InMemoryPreferenceStore()
        val cover = mockk<UniFile>()
        every { cover.uri } returns uri("content://covers/local")
        val localCoverManager = mockk<LocalNovelCoverManager> { every { find(any()) } returns cover }
        source = LocalNovelSource(
            context = context,
            fileSystem = fileSystem,
            coverManager = localCoverManager,
            json = Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            },
            xml = XML.v1 {
                policy {
                    ignoreUnknownChildren()
                    autoPolymorphic = true
                }
            },
        )
        val chaptersByManga = GetChaptersByMangaId(chapterRepository)
        val downloadPrefs = NovelDownloadPreferences(preferences)
        val readerPrefs = ReaderPreferences(preferences)
        val srcManager = mockk<SourceManager> { every { get(LocalNovelSource.ID) } returns source }
        every { graph.context } returns context
        every { graph.localNovelSourceFileSystem } returns fileSystem
        every { graph.localNovelCoverManager } returns localCoverManager
        every { graph.mangaRepository } returns mangaRepository
        every { graph.getChaptersByMangaId } returns chaptersByManga
        every { graph.downloadProvider } returns mockk()
        every { graph.networkHelper } returns mockk()
        every { graph.translatedChapterRepository } returns mockk()
        every { graph.novelDownloadPreferences } returns downloadPrefs
        every { graph.readerPreferences } returns readerPrefs
        every { graph.sourceManager } returns srcManager
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(
            "mihon.core.archive.UniFileExtensionsKt",
            "tachiyomi.core.common.i18n.LocalizeKt",
            "eu.kanade.tachiyomi.util.system.NotificationExtensionsKt",
            "eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt",
        )
        unmockkStatic(TextUtils::class)
        unmockkStatic(Uri::class, SystemClock::class)
        activeRunField.set(null, previousRun)
    }

    @ParameterizedTest
    @ValueSource(strings = ["Book.epub", "小説.epub", "Book with spaces.epub", "Book+plus.epub", "Book%20literal.epub"])
    fun `root EPUB preserves spine-only and TOC chapters through read image and export`(filename: String) = runTest {
        writeBook(File(localDirectory, filename))
        val chapters = sourceChapters(filename)

        assertEquals(
            listOf("$filename/$filename#OEBPS/front.xhtml", "$filename/$filename#OEBPS/ch1.xhtml"),
            chapters.map { it.url },
        )
        assertSourceChapters(chapters)
        val entries = export(chapters)

        assertExportedChapter(entries, 0, "front", "Front matter only", "Main chapter only", frontImage)
        assertExportedChapter(entries, 1, "Indexed chapter", "Main chapter only", "Front matter only", mainImage)
        val nav = Jsoup.parse(entries.getValue("OEBPS/nav.xhtml").decodeToString())
        assertEquals(listOf("front", "Indexed chapter"), nav.select("nav a").map { it.text() })
        assertEquals(2, entries.keys.count { it.matches(Regex("OEBPS/chapter\\d+\\.xhtml")) })
    }

    @ParameterizedTest
    @ValueSource(strings = [" Book.epub", "Book.epub"])
    fun `source created root EPUB export keeps raw identity with a trimmed sibling`(filename: String) = runTest {
        writeBook(File(localDirectory, " Book.epub"), "Spaced chapter", "Spaced book prose only", frontImage)
        writeBook(File(localDirectory, "Book.epub"), "Ordinary chapter", "Ordinary book prose only", mainImage)
        val novels = source.getSearchManga(1, "", FilterList()).mangas
        assertEquals(setOf(" Book.epub", "Book.epub"), novels.map { it.url }.toSet())
        val novel = novels.single { it.url == filename }
        val chapter = source.getChapterList(novel).single { it.url.endsWith("#OEBPS/ch1.xhtml") }
        val storedNovel = manga.copy(url = novel.url, title = novel.title)
        val spaced = filename.startsWith(' ')
        val title = if (spaced) "Spaced chapter" else "Ordinary chapter"
        val text = if (spaced) "Spaced book prose only" else "Ordinary book prose only"
        val excludedText = if (spaced) "Ordinary book prose only" else "Spaced book prose only"
        val image = if (spaced) frontImage else mainImage
        assertEquals(filename, storedNovel.url)
        assertEquals("$filename/$filename#OEBPS/ch1.xhtml", chapter.url)
        assertEquals(title, chapter.name)

        val entries = export(listOf(chapter), storedNovel)

        assertExportedChapter(entries, 0, title, text, excludedText, image)
        val nav = Jsoup.parse(entries.getValue("OEBPS/nav.xhtml").decodeToString())
        assertEquals(listOf(title), nav.select("nav a").map { it.text() })
        assertEquals(filename, storedNovel.url)
        assertEquals("$filename/$filename#OEBPS/ch1.xhtml", chapter.url)
    }

    @Test
    fun `source created spaced root EPUB exports its image without a trimmed sibling`() = runTest {
        val filename = " Book.epub"
        writeBook(File(localDirectory, filename), "Spaced chapter", "Spaced book prose only", frontImage)
        assertFalse(File(localDirectory, "Book.epub").exists())
        val novel = source.getSearchManga(1, "", FilterList()).mangas.single()
        val chapter = source.getChapterList(novel).single { it.url.endsWith("#OEBPS/ch1.xhtml") }
        val storedNovel = manga.copy(url = novel.url, title = novel.title)
        assertEquals(filename, novel.url)
        assertEquals("$filename/$filename#OEBPS/ch1.xhtml", chapter.url)
        assertEquals("Spaced chapter", chapter.name)

        val entries = export(listOf(chapter), storedNovel)

        assertExportedChapter(
            entries,
            0,
            "Spaced chapter",
            "Spaced book prose only",
            "Ordinary book prose only",
            frontImage,
        )
        val nav = Jsoup.parse(entries.getValue("OEBPS/nav.xhtml").decodeToString())
        assertEquals(listOf("Spaced chapter"), nav.select("nav a").map { it.text() })
        assertEquals(filename, storedNovel.url)
        assertEquals("$filename/$filename#OEBPS/ch1.xhtml", chapter.url)
    }

    @Test
    fun `volume label retains whitespace before extension in a display filename copy`() {
        writeBook(File(localDirectory, "Book .epub"))
        val worker = worker(emptyList(), ByteArrayOutputStream())
        val parse = EpubExportJob::class.java.getDeclaredMethod("parseLocalEpubReference", String::class.java)
            .apply { isAccessible = true }
        val reference = requireNotNull(parse.invoke(worker, "Book .epub/Book .epub#OEBPS/ch1.xhtml"))
        val create = EpubExportJob::class.java.getDeclaredMethod(
            "getOrCreateLocalEpubContext",
            reference.javaClass,
            Map::class.java,
        ).apply { isAccessible = true }
        val context = requireNotNull(create.invoke(worker, reference, mutableMapOf<String, Any>()))
        try {
            val label = context.javaClass.getDeclaredField("volumeLabel").apply { isAccessible = true }
            assertEquals("Book ", label.get(context), "Trim the display filename before taking its stem, not after")
        } finally {
            val reader = context.javaClass.getDeclaredField("reader").apply { isAccessible = true }
            (reader.get(context) as EpubReader).close()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["directory", "legacy-stem"])
    fun `directory and legacy stem EPUB paths retain read image and export behavior`(layout: String) = runTest {
        val novelPath: String
        val file: File
        if (layout == "directory") {
            novelPath = "Series"
            file = File(localDirectory, "Series/Book.epub")
        } else {
            novelPath = "book"
            file = File(localDirectory, "Book.epub")
        }
        writeBook(file)
        val chapters = sourceChapters(novelPath)

        assertTrue(chapters.all { it.url.startsWith("$novelPath/Book.epub#") })
        assertSourceChapters(chapters)
        val entries = export(chapters)
        assertExportedChapter(entries, 0, "front", "Front matter only", "Main chapter only", frontImage)
        assertExportedChapter(entries, 1, "Indexed chapter", "Main chapter only", "Front matter only", mainImage)
    }

    @Test
    fun `legacy chapter without href still uses positional TOC content title and image`() = runTest {
        writeBook(File(localDirectory, "Book.epub"))
        val legacy = SChapter.create().apply {
            url = "Book.epub/Book.epub"
            name = "Old chapter name"
        }

        val entries = export(listOf(legacy))

        assertExportedChapter(entries, 0, "Indexed chapter", "Main chapter only", "Front matter only", mainImage)
    }

    @ParameterizedTest
    @ValueSource(strings = ["Book.epub/Other.epub", "Missing.epub/Book.epub", "Book.epub/"])
    fun `mismatched or missing outer filename cannot read images or export another root file`(url: String) = runTest {
        writeBook(File(localDirectory, "Book.epub"))
        val chapter = SChapter.create().apply {
            this.url = "$url#OEBPS/ch1.xhtml"
            name = "Missing"
        }

        assertThrows<Exception> { source.fetchPageText(Page(0, chapter.url)) }
        assertNull(source.getChapterImage(chapter, "OEBPS/main.png"))
        val output = ByteArrayOutputStream()
        assertEquals(ListenableWorker.Result.failure(), worker(listOf(chapter), output).doWork())
        assertEquals(0, output.size())
        verify(exactly = 0) { any<UniFile>().archiveReader(context) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["txt", "html", "zip"])
    fun `root TXT HTML and ZIP source chapters still read their text and images`(extension: String) = runTest {
        val filename = "小説 + 100%.$extension"
        val file = File(localDirectory, filename)
        val text = "<p>Generic local chapter.</p><img src=\"image.png\" />"
        if (extension == "zip") {
            writeZip(file, mapOf("chapter.html" to text.toByteArray(), "image.png" to mainImage))
        } else {
            file.writeText(text)
            File(localDirectory, "image.png").writeBytes(mainImage)
        }
        val chapter = sourceChapters(filename).single()

        assertEquals("$filename/$filename", chapter.url)
        val html = source.fetchPageText(Page(0, chapter.url))
        assertTrue(html.contains("Generic local chapter."))
        if (extension != "txt") assertTrue(html.contains(NOVEL_IMAGE_SCHEME))
        assertArrayEquals(mainImage, source.getChapterImage(chapter, "image.png")?.use { it.readBytes() })
    }

    @Test
    fun `directory chapters continue reading sibling text files and local images`() = runTest {
        val directory = File(localDirectory, "Series/Chapter").apply { mkdirs() }
        val firstText = File(directory, "01.html").apply {
            writeText("<p>First local text.</p><img src=\"image.png\" />")
        }
        val secondText = File(directory, "02.txt").apply { writeText("Second local text.") }
        File(directory, "image.png").writeBytes(mainImage)
        val chapter = sourceChapters("Series").single()

        val html = source.fetchPageText(Page(0, chapter.url))

        assertTrue(firstText.isFile)
        assertTrue(secondText.isFile)
        assertTrue(html.contains("First local text."))
        assertTrue(html.contains("Second local text."))
        assertEquals("Series/Chapter", chapter.url)
        assertTrue(html.indexOf("First local text.") < html.indexOf("Second local text."))
        assertTrue(html.contains(NOVEL_IMAGE_SCHEME))
        assertArrayEquals(mainImage, source.getChapterImage(chapter, "image.png")?.use { it.readBytes() })
    }

    @Test
    fun `explicit href guard retains existing path fragment case and decoding matches`() {
        val worker = worker(emptyList(), ByteArrayOutputStream())
        val entries = listOf(
            EpubReader.EpubChapter("Matched", "OEBPS/Text/Chapter One.xhtml#top", 0),
            EpubReader.EpubChapter("Other", "OEBPS/other.xhtml", 1),
        )
        val matcher = EpubExportJob::class.java.getDeclaredMethod(
            "findBestTocEntry",
            List::class.java,
            String::class.java,
            Int::class.javaObjectType,
        ).apply { isAccessible = true }

        assertSame(entries[0], matcher.invoke(worker, entries, "./oebps\\text\\CHAPTER%20ONE.XHTML#TOP", 1))
        assertSame(entries[0], matcher.invoke(worker, entries, "OEBPS/Text/Chapter One.xhtml#different", 1))
        assertNull(matcher.invoke(worker, entries, "OEBPS/missing.xhtml", 0))
        assertSame(entries[1], matcher.invoke(worker, entries, null, 1))
        assertSame(entries[1], matcher.invoke(worker, entries, "  ", 1))
    }

    @Test
    fun `export context rejects a resolved non EPUB file or directory`() {
        val file = mockk<UniFile> {
            every { isFile } returns true
            every { name } returns "Book.txt"
        }
        val directory = mockk<UniFile> { every { isFile } returns false }
        val lookup = mockk<LocalNovelSourceFileSystem> {
            every { getChapterFile("Book.epub/Book.epub") } returnsMany listOf(file, directory)
        }
        every { graph.localNovelSourceFileSystem } returns lookup
        val worker = worker(emptyList(), ByteArrayOutputStream())
        val parse = EpubExportJob::class.java.getDeclaredMethod("parseLocalEpubReference", String::class.java)
            .apply { isAccessible = true }
        val reference = requireNotNull(parse.invoke(worker, "Book.epub/Book.epub#OEBPS/ch1.xhtml"))
        val create = EpubExportJob::class.java.getDeclaredMethod(
            "getOrCreateLocalEpubContext",
            reference.javaClass,
            Map::class.java,
        ).apply { isAccessible = true }

        repeat(2) { assertNull(create.invoke(worker, reference, mutableMapOf<String, Any>())) }
        verify(exactly = 0) { any<UniFile>().archiveReader(context) }
    }

    private suspend fun sourceChapters(novelPath: String): List<SChapter> = source.getChapterList(
        SManga.create().apply {
            url = novelPath
            title = "Local book"
        },
    ).sortedBy { it.chapter_number }

    private suspend fun assertSourceChapters(chapters: List<SChapter>) {
        assertEquals(listOf("front", "Indexed chapter"), chapters.map { it.name })
        val front = source.fetchPageText(Page(0, chapters[0].url))
        val main = source.fetchPageText(Page(0, chapters[1].url))
        assertTrue(front.contains("Front matter only"))
        assertFalse(front.contains("Main chapter only"))
        assertTrue(main.contains("Main chapter only"))
        assertFalse(main.contains("Front matter only"))
        assertTrue(front.contains("${NOVEL_IMAGE_SCHEME}OEBPS%2Ffront.png"))
        assertTrue(main.contains("${NOVEL_IMAGE_SCHEME}OEBPS%2Fmain.png"))
        assertArrayEquals(frontImage, source.getChapterImage(chapters[0], "OEBPS/front.png")?.use { it.readBytes() })
        assertArrayEquals(mainImage, source.getChapterImage(chapters[1], "OEBPS/main.png")?.use { it.readBytes() })
    }

    private suspend fun export(chapters: List<SChapter>, novel: Manga = manga): Map<String, ByteArray> {
        val output = ByteArrayOutputStream()
        assertEquals(ListenableWorker.Result.success(), worker(chapters, output, novel).doWork())
        assertTrue(output.size() > 0)
        return readZip(output.toByteArray())
    }

    private fun worker(chapters: List<SChapter>, output: ByteArrayOutputStream, novel: Manga = manga): EpubExportJob {
        val storedChapters = chapters.mapIndexed { index, chapter ->
            Chapter.create().copy(
                id = index.toLong() + 1,
                mangaId = novel.id,
                url = chapter.url,
                name = chapter.name,
                sourceOrder = (chapters.size - index).toLong(),
            )
        }.reversed()
        coEvery { mangaRepository.getMangasByIds(listOf(novel.id)) } returns listOf(novel)
        coEvery { chapterRepository.getChapterByMangaId(novel.id, false) } returns storedChapters
        val outputUri = uri("content://exports/book.epub")
        every { resolver.openOutputStream(outputUri, "wt") } returns output
        every { resolver.delete(outputUri, null, null) } returns 1
        val parameters = mockk<WorkerParameters>(relaxed = true) {
            every { id } returns UUID.randomUUID()
            every { inputData } returns workDataOf(
                "manga_ids" to longArrayOf(novel.id),
                "output_uri" to outputUri.toString(),
            )
        }
        return EpubExportJob(context, parameters)
    }

    private fun assertExportedChapter(
        entries: Map<String, ByteArray>,
        index: Int,
        title: String,
        text: String,
        excludedText: String,
        image: ByteArray,
    ) {
        val chapterName = "chapter${index.toString().padStart(4, '0')}"
        val html = entries.getValue("OEBPS/$chapterName.xhtml").decodeToString()
        val document = Jsoup.parse(html)
        assertEquals(title, document.selectFirst("h1")?.text())
        assertTrue(html.contains(text))
        assertFalse(html.contains(excludedText))
        assertFalse(html.contains(NOVEL_IMAGE_SCHEME))
        val src = document.selectFirst("img")?.attr("src")
        assertNotNull(src, "The actual exported XHTML must retain its image")
        assertTrue(src!!.startsWith("images/${chapterName}_"))
        assertArrayEquals(image, entries["OEBPS/$src"])
        val manifest = Jsoup.parse(entries.getValue("OEBPS/content.opf").decodeToString())
        val item = manifest.select("manifest item").single { it.attr("href") == src }
        assertEquals("image/png", item.attr("media-type"))
    }

    private fun writeBook(
        file: File,
        chapterTitle: String = "Indexed chapter",
        chapterText: String = "Main chapter only",
        chapterImage: ByteArray = mainImage,
    ) = writeZip(
        file,
        mapOf(
            "mimetype" to "application/epub+zip".toByteArray(),
            "META-INF/container.xml" to """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent().toByteArray(),
            "OEBPS/content.opf" to """
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book-id">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="book-id">test-book</dc:identifier>
                    <dc:title>Local book</dc:title><dc:language>en</dc:language>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="front" href="front.xhtml" media-type="application/xhtml+xml"/>
                    <item id="main" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="front-image" href="front.png" media-type="image/png"/>
                    <item id="main-image" href="main.png" media-type="image/png"/>
                  </manifest>
                  <spine><itemref idref="front"/><itemref idref="main"/></spine>
                </package>
            """.trimIndent().toByteArray(),
            "OEBPS/nav.xhtml" to """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head><title>Contents</title></head><body><nav id="toc" epub:type="toc"><ol>
                  <li><a href="ch1.xhtml">$chapterTitle</a></li>
                </ol></nav></body></html>
            """.trimIndent().toByteArray(),
            "OEBPS/front.xhtml" to """
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Front</title></head>
                <body><p>Front matter only</p><img src="front.png"/></body></html>
            """.trimIndent().toByteArray(),
            "OEBPS/ch1.xhtml" to """
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>$chapterTitle</title></head>
                <body><h1>$chapterTitle</h1><p>$chapterText</p><img src="main.png"/></body></html>
            """.trimIndent().toByteArray(),
            "OEBPS/front.png" to frontImage,
            "OEBPS/main.png" to chapterImage,
        ),
    )

    private fun writeZip(file: File, entries: Map<String, ByteArray>) {
        file.parentFile!!.mkdirs()
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(
                    ZipEntry(name).apply {
                        if (name == "mimetype") {
                            method = ZipEntry.STORED
                            size = bytes.size.toLong()
                            crc = CRC32().apply { update(bytes) }.value
                        }
                    },
                )
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun zipReader(file: File): ArchiveReader {
        val entries = ZipFile(file).use { zip ->
            zip.entries().asSequence().associate { entry ->
                entry.name to zip.getInputStream(entry).use { it.readBytes() }
            }
        }
        return mockk {
            every { getInputStream(any()) } answers { entries[firstArg<String>()]?.inputStream() }
            every { useEntries<Any?>(any()) } answers {
                val archiveEntries = entries.keys.asSequence().map { ArchiveEntry(it, true) }
                firstArg<(Sequence<ArchiveEntry>) -> Any?>().invoke(archiveEntries)
            }
            every { close() } just Runs
        }
    }

    private fun readZip(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                put(entry.name, zip.readBytes())
                entry = zip.nextEntry
            }
        }
    }

    private fun fileUri(file: File): Uri = uri(file.toURI().toASCIIString())

    private fun uri(text: String): Uri = uris.getOrPut(text) {
        val parsed = URI(text)
        val result = mockk<Uri>()
        every { result.toString() } returns text
        every { result.scheme } returns parsed.scheme
        every { result.path } returns parsed.path
        every { result.pathSegments } returns parsed.path.split('/').filter(String::isNotEmpty)
        result
    }

    companion object {
        private val activeRunField = EpubExportJob::class.java.getDeclaredField("activeRun")
            .apply { isAccessible = true }

        private fun png(color: Int): ByteArray = ByteArrayOutputStream().also { output ->
            val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
            image.setRGB(0, 0, color)
            check(ImageIO.write(image, "png", output))
        }.toByteArray()
    }
}
