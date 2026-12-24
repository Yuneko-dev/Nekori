package tachiyomi.source.local

import android.content.Context
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.source.model.Page
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import mihon.core.archive.NOVEL_EPUB_CHAPTER_SCHEME
import mihon.core.archive.NOVEL_IMAGE_SCHEME
import mihon.core.archive.archiveReader
import nl.adaptivity.xmlutil.serialization.XML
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
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.io.LocalNovelSourceFileSystem
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.Collections

/** Real source/resolver/EPUB parser; only platform file and archive streams are substituted. */
class LocalNovelChapterTextReaderTest {

    private lateinit var context: Context
    private lateinit var source: LocalNovelSource
    private val novels = mutableMapOf<String, UniFile>()
    private val archives = Collections.synchronizedList(mutableListOf<ArchiveReader>())
    private val streams = Collections.synchronizedList(mutableListOf<TrackingStream>())

    @BeforeEach
    fun setUp() {
        context = mockk()
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt", "mihon.core.archive.UniFileExtensionsKt")
        every { context.stringResource(any<StringResource>()) } returns "Local chapter not found"
        every { any<UniFile>().archiveReader(context, any()) } answers { archive(bookEntries) }
        val base = mockk<UniFile> {
            every { findFile(any()) } answers { novels[firstArg<String>()] }
            every { listFiles() } answers { novels.values.toTypedArray() }
        }
        val fileSystem = LocalNovelSourceFileSystem(
            mockk<StorageManager> { every { getLocalNovelSourceDirectory() } returns base },
        )
        source = LocalNovelSource(
            context = context,
            fileSystem = fileSystem,
            coverManager = mockk(relaxed = true),
            json = Json,
            xml = XML.v1 {},
        )
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt", "mihon.core.archive.UniFileExtensionsKt")
    }

    @ParameterizedTest
    @ValueSource(strings = ["Book.epub", " Book.epub", "小説 + 100%.epub", "Book%20literal.epub"])
    fun `fetch and session have identical EPUB output with raw root identity`(name: String) = runBlocking<Unit> {
        novels[name] = file(name)
        val firstUrl = "$name/$name#OEBPS/Text/one.xhtml"
        val secondUrl = "$name/$name#OEBPS/Text/two.xhtml"
        val first = source.fetchPageText(Page(0, firstUrl))
        val second = source.fetchPageText(Page(0, secondUrl))
        assertEquals(2, archives.size)
        archives.forEach { verify(exactly = 1) { it.close() } }

        source.openChapterTextReader(listOf(firstUrl, secondUrl)).use {
            assertEquals(first, it.read(firstUrl))
            assertEquals(second, it.read(secondUrl))
            assertEquals(3, archives.size)
            verify(exactly = 0) { archives.last().close() }
        }

        assertTrue(first.contains("First chapter"))
        assertFalse(first.contains("Second chapter"))
        assertTrue(first.contains("${NOVEL_IMAGE_SCHEME}OEBPS%2Fimages%2Fcover.png"))
        val chapterLink = NOVEL_EPUB_CHAPTER_SCHEME + URLEncoder.encode("OEBPS/Text/two.xhtml#part", "UTF-8")
        assertTrue(first.contains("href=\"$chapterLink\""))
        assertTrue(first.contains("id=\"svg-target\""))
        assertTrue(first.contains("id=\"group-target\""))
        assertTrue(first.contains("id=\"image-target\""))
        assertTrue(first.contains("id=\"root-target\""))
        archives.forEach { verify(exactly = 1) { it.close() } }
        assertTrue(streams.isNotEmpty())
        assertTrue(streams.all { it.closed }, "Probe/package/chapter streams must all close")
        verify(exactly = 2) { any<UniFile>().archiveReader(context, false) }
        verify(exactly = 1) { any<UniFile>().archiveReader(context, true) }
    }

    @Test
    fun `whole-book fetch and session preserve baseline spine concatenation`() = runBlocking<Unit> {
        novels["Book.epub"] = file("Book.epub")
        val url = "Book.epub/Book.epub"
        val expected = source.fetchPageText(Page(0, url))

        source.openChapterTextReader(listOf(url)).use { assertEquals(expected, it.read(url)) }

        assertTrue(expected.indexOf("First chapter") < expected.indexOf("Second chapter"))
        assertTrue(expected.contains("href=\"two.xhtml#part\""), "Whole-book output keeps baseline link semantics")
        assertEquals(2, archives.size)
        archives.forEach { verify(exactly = 1) { it.close() } }
        assertTrue(streams.all { it.closed })
        verify(exactly = 2) { any<UniFile>().archiveReader(context, false) }
        verify(exactly = 0) { any<UniFile>().archiveReader(context, true) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["book/Book.epub", "Series/Volume.epub"])
    fun `fetch and session keep the legacy stem and exact directory resolver`(path: String) = runBlocking<Unit> {
        val root = file("Book.epub")
        val volume = file("Volume.epub")
        novels["Book.epub"] = root
        novels["Series"] = mockk {
            every { isDirectory } returns true
            every { findFile("Volume.epub") } returns volume
        }
        val url = "$path#OEBPS/Text/one.xhtml"
        val expected = source.fetchPageText(Page(0, url))

        source.openChapterTextReader(listOf(url, "$path#OEBPS/Text/two.xhtml")).use {
            assertEquals(expected, it.read(url))
        }
        assertTrue(expected.contains("First chapter"))
        verify(exactly = 0) { root.findFile(any()) }
        verify(exactly = 1) { any<UniFile>().archiveReader(context, false) }
        verify(exactly = 1) { any<UniFile>().archiveReader(context, true) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["Book.epub/Other.epub", "Book.epub/book.epub", "Book.epub/", "Missing/Book.epub"])
    fun `fetch and session reject a mismatched root filename before opening EPUB`(path: String) = runBlocking<Unit> {
        novels["Book.epub"] = file("Book.epub")
        val url = "$path#OEBPS/Text/one.xhtml"

        assertThrows<Exception> { source.fetchPageText(Page(0, url)) }
        source.openChapterTextReader(listOf(url, "$path#OEBPS/Text/two.xhtml")).use {
            assertThrows<Exception> { it.read(url) }
        }

        assertTrue(archives.isEmpty())
    }

    @Test
    fun `exact directory wins over a same-stem EPUB in the shared source session`() = runBlocking<Unit> {
        novels["Book.epub"] = file("Book.epub")
        novels["Book"] = mockk {
            every { isDirectory } returns true
            every { findFile("Book.epub") } returns null
        }
        val url = "Book/Book.epub#OEBPS/Text/one.xhtml"

        source.openChapterTextReader(listOf(url)).use { assertThrows<Exception> { it.read(url) } }

        assertTrue(archives.isEmpty())
    }

    @Test
    fun `directory and direct text source fetch and session share rewrites and stream closure`() = runBlocking<Unit> {
        val direct = file("Direct.html", "<p>Direct</p><img src=cover.png>")
        val chapter = mockk<UniFile> {
            every { isDirectory } returns true
            every { listFiles() } returns arrayOf(file("02.txt", "Second"), file("01.html", "<p>First</p>"))
        }
        novels["Direct.html"] = direct
        novels["Series"] = mockk {
            every { isDirectory } returns true
            every { findFile("Chapter") } returns chapter
        }
        val paths = listOf("Direct.html/Direct.html", "Series/Chapter")
        val expected = paths.map { source.fetchPageText(Page(0, it)) }

        source.openChapterTextReader(paths).use { reader ->
            paths.forEachIndexed { index, path -> assertEquals(expected[index], reader.read(path)) }
        }

        assertEquals("<p>Direct</p><img src=tsundoku-novel-image://cover.png>", expected[0])
        assertEquals("<p>First</p>\n\nSecond", expected[1])
        assertEquals(6, streams.size)
        assertTrue(streams.all { it.closed })
        assertTrue(archives.isEmpty())
    }

    @Test
    fun `parallel source reads use separate streams and close after worker join`() = runBlocking<Unit> {
        novels["Book.epub"] = file("Book.epub")
        val urls = (1..8).map { index ->
            "Book.epub/Book.epub#OEBPS/Text/${if (index % 2 == 0) "one" else "two"}.xhtml"
        }

        source.openChapterTextReader(urls).use { reader ->
            val output = coroutineScope {
                urls.map { url -> async(Dispatchers.IO) { reader.read(url) } }.awaitAll()
            }
            assertEquals(1, archives.size)
            verify(exactly = 0) { archives.single().close() }
            output.forEachIndexed { index, html ->
                assertTrue(html.contains(if (index % 2 == 0) "Second chapter" else "First chapter"))
            }
            // Every getInputStream creates a new stream; no mutable archive stream is shared by reads.
            assertEquals(streams.size, streams.distinct().size)
            assertTrue(streams.all { it.closed })
        }
        verify(exactly = 1) { archives.single().close() }
        verify(exactly = 1) { any<UniFile>().archiveReader(context, true) }
        verify(exactly = 0) { any<UniFile>().archiveReader(context, false) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed EPUB construction closes its archive and leaves retry unpoisoned`(shared: Boolean) = runBlocking<Unit> {
        novels["Book.epub"] = file("Book.epub")
        val firstUrl = "Book.epub/Book.epub#OEBPS/Text/one.xhtml"
        val secondUrl = "Book.epub/Book.epub#OEBPS/Text/two.xhtml"
        val urls = if (shared) listOf(firstUrl, secondUrl) else listOf(firstUrl)
        val primary = IOException("Constructor separator probe failed")
        val failed = archive(bookEntries)
        every { failed.getInputStream("META-INF\\container.xml") } throws primary
        var attempts = 0
        every { any<UniFile>().archiveReader(context, shared) } answers {
            if (attempts++ == 0) failed else archive(bookEntries)
        }

        source.openChapterTextReader(urls).use { reader ->
            assertPrimaryFailure(primary, assertThrows<IOException> { reader.read(firstUrl) })
            verify(exactly = 1) { failed.getInputStream("META-INF\\container.xml") }
            verify(exactly = 0) { failed.getInputStream("META-INF/container.xml") }
            verify(exactly = 1) { failed.close() }
            assertTrue(primary.suppressed.isEmpty())

            assertTrue(reader.read(firstUrl).contains("First chapter"))
            val recovered = archives.last()
            verify(exactly = if (shared) 0 else 1) { recovered.close() }
            val next = reader.read(if (shared) secondUrl else firstUrl)
            assertTrue(next.contains(if (shared) "Second chapter" else "First chapter"))
            assertEquals(if (shared) 2 else 3, attempts)
            if (shared) verify(exactly = 0) { recovered.close() }
        }

        verify(exactly = 1) { failed.close() }
        archives.forEach { verify(exactly = 1) { it.close() } }
        verify(exactly = attempts) { any<UniFile>().archiveReader(context, shared) }
        verify(exactly = 0) { any<UniFile>().archiveReader(context, !shared) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `constructor failure stays primary when archive close also fails`(shared: Boolean) = runBlocking<Unit> {
        novels["Book.epub"] = file("Book.epub")
        val firstUrl = "Book.epub/Book.epub#OEBPS/Text/one.xhtml"
        val urls = if (shared) listOf(firstUrl, "Book.epub/Book.epub#OEBPS/Text/two.xhtml") else listOf(firstUrl)
        val failures = listOf(
            IOException("Constructor separator probe failed"),
            CancellationException("Constructor cancelled"),
            AssertionError("Constructor failed before ownership transfer"),
        )
        for (primary in failures) {
            val cleanup = IOException("Archive cleanup failed")
            val failed = archive(bookEntries)
            every { failed.getInputStream("META-INF\\container.xml") } throws primary
            every { failed.close() } throws cleanup
            every { any<UniFile>().archiveReader(context, shared) } returns failed
            val reader = source.openChapterTextReader(urls)

            reader.use {
                assertPrimaryFailure(primary, assertThrows<Throwable> { it.read(firstUrl) })
                assertEquals(listOf(cleanup), primary.suppressed.toList())
                verify(exactly = 1) { failed.close() }

                // Even a failed close must not publish the failed constructor as a cached EPUB.
                every { any<UniFile>().archiveReader(context, shared) } answers { archive(bookEntries) }
                assertTrue(it.read(firstUrl).contains("First chapter"))
                verify(exactly = if (shared) 0 else 1) { archives.last().close() }
            }
            reader.close()

            assertEquals(listOf(cleanup), primary.suppressed.toList())
            verify(exactly = 1) { failed.close() }
            verify(exactly = 1) { archives.last().close() }
            verify(exactly = 1) { failed.getInputStream("META-INF\\container.xml") }
            verify(exactly = 0) { failed.getInputStream("META-INF/container.xml") }
        }
        verify(exactly = 2 * failures.size) { any<UniFile>().archiveReader(context, shared) }
        verify(exactly = 0) { any<UniFile>().archiveReader(context, !shared) }
    }

    private fun assertPrimaryFailure(primary: Throwable, thrown: Throwable) {
        assertEquals(primary.javaClass, thrown.javaClass)
        assertEquals(primary.message, thrown.message)
        // Coroutine stack-trace recovery may deliver a copy with the original as its cause.
        assertSame(primary, if (thrown === primary) thrown else thrown.cause)
    }

    private fun file(filename: String, text: String? = null): UniFile = mockk {
        every { name } returns filename
        every { isDirectory } returns false
        every { isFile } returns true
        if (text != null) every { openInputStream() } answers { trackingStream(text) }
    }

    private fun archive(entries: Map<String, String>): ArchiveReader = mockk<ArchiveReader> {
        every { getInputStream(any()) } answers { entries[firstArg<String>()]?.let(::trackingStream) }
        every { useEntries<Any?>(any()) } answers {
            val archiveEntries = entries.keys.asSequence().map { ArchiveEntry(it, true) }
            firstArg<(Sequence<ArchiveEntry>) -> Any?>().invoke(archiveEntries)
        }
        every { close() } just Runs
    }.also(archives::add)

    private fun trackingStream(text: String) = TrackingStream(text).also(streams::add)

    private class TrackingStream(text: String) : ByteArrayInputStream(text.encodeToByteArray()) {
        var closed = false
        override fun close() {
            closed = true
            super.close()
        }
    }

    companion object {
        private val bookEntries = mapOf(
            "META-INF/container.xml" to """
                <container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>
            """.trimIndent(),
            "OEBPS/content.opf" to """
                <package><manifest>
                <item id="one" href="Text/one.xhtml" media-type="application/xhtml+xml"/>
                <item id="two" href="Text/two.xhtml" media-type="application/xhtml+xml"/>
                </manifest><spine><itemref idref="one"/><itemref idref="two"/></spine></package>
            """.trimIndent(),
            "OEBPS/Text/one.xhtml" to """
                <html id="root-target"><head><title>One</title></head><body><p>First chapter</p>
                <svg id="svg-target"><g id="group-target">
                <image id="image-target" href="../images/cover.png"/></g></svg>
                <a href="two.xhtml#part">Next</a></body></html>
            """.trimIndent(),
            "OEBPS/Text/two.xhtml" to """
                <html><head><title>Two</title></head><body><p id="part">Second chapter</p></body></html>
            """.trimIndent(),
        )
    }
}
