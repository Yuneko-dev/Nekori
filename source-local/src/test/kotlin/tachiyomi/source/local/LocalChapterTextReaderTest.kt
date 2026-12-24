package tachiyomi.source.local

import com.hippo.unifile.UniFile
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import mihon.core.archive.EpubReader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LocalChapterTextReaderTest {

    @Test
    fun `only admitted shared EPUB readers request an index`() = runBlocking<Unit> {
        val shared = (1..3).map { "Book$it.epub" }
        val paths = shared + "Single.epub"
        val urls = shared.flatMap { listOf("$it#one", "$it#two") } + "Single.epub#one"
        val opens = mutableListOf<Pair<String?, Boolean>>()
        LocalChapterTextReader(
            urls,
            paths.associateWith { file(it) }::get,
            { file, index ->
                opens += file.name to index
                epub()
            },
            { error("Not an archive") },
            { "Missing chapter" },
        ).use { reader -> urls.forEach { reader.read(it) } }

        assertEquals(
            listOf(
                "Book1.epub" to true,
                "Book2.epub" to true,
                "Book3.epub" to false,
                "Book3.epub" to false,
                "Single.epub" to false,
            ),
            opens,
        )
    }

    @Test
    fun `shared EPUB reuses one reader across raw hrefs and closes once`() = runBlocking<Unit> {
        val file = file(" Book+100%.epub")
        val epub = epub()
        val path = " Book+100%.epub/ Book+100%.epub"
        val urls = listOf("$path#OEBPS/one.xhtml#part", "$path#OEBPS/two.xhtml")
        val resolved = mutableListOf<String>()
        var opens = 0
        val session = LocalChapterTextReader(
            urls,
            {
                resolved += it
                file
            },
            { _, _ ->
                opens++
                epub
            },
            { error("Not an archive") },
            { "Missing chapter" },
        )

        session.use {
            assertEquals("<p>OEBPS/one.xhtml#part</p>", it.read(urls[0]))
            assertEquals("<p>OEBPS/two.xhtml</p>", it.read(urls[1]))
            assertEquals(1, opens)
            assertEquals(listOf(path), resolved)
            verify(exactly = 0) { epub.close() }
        }
        session.close()
        verify(exactly = 1) { epub.close() }
        assertThrows<IllegalStateException> { session.read(urls[0]) }
    }

    @Test
    fun `many shared books admit only two readers and overflow opens per call without eviction`() = runBlocking<Unit> {
        val paths = (1..8).map { "Series/Book$it.epub" }
        val files = paths.associateWith { file(it.substringAfter('/')) }
        val urls = paths.flatMap { listOf("$it#one.xhtml", "$it#two.xhtml") }
        val opened = mutableMapOf<String, MutableList<EpubReader>>()
        val session = session(urls, files) { file ->
            epub().also { opened.getOrPut(file.name!!) { mutableListOf() } += it }
        }

        session.use {
            // Read every book once before its second chapter: repeated-use counts alone are not a cap.
            paths.forEach { path -> it.read("$path#one.xhtml") }
            paths.forEach { path -> it.read("$path#two.xhtml") }
            val admitted = paths.take(LocalChapterTextReader.MAX_CACHED_EPUB_READERS)
            admitted.forEach { path ->
                val readers = opened.getValue(path.substringAfter('/'))
                assertEquals(1, readers.size)
                verify(exactly = 0) { readers.single().close() }
            }
            paths.drop(LocalChapterTextReader.MAX_CACHED_EPUB_READERS).forEach { path ->
                val readers = opened.getValue(path.substringAfter('/'))
                assertEquals(2, readers.size)
                readers.forEach { reader -> verify(exactly = 1) { reader.close() } }
            }
            it.read("${paths.first()}#one.xhtml")
            assertEquals(1, opened.getValue("Book1.epub").size)
        }
        assertEquals(2, LocalChapterTextReader.MAX_CACHED_EPUB_READERS)
        opened.values.flatten().forEach { reader -> verify(exactly = 1) { reader.close() } }
    }

    @Test
    fun `single use and undeclared EPUB paths use per-call readers and bounded resolver cache`() = runBlocking<Unit> {
        val path = "Series/Single.epub"
        val file = file("Single.epub")
        val resolved = mutableListOf<String>()
        val opened = mutableListOf<EpubReader>()
        LocalChapterTextReader(
            listOf("$path#one.xhtml"),
            {
                resolved += it
                file
            },
            { _, _ -> epub().also(opened::add) },
            { error("Not an archive") },
            { "Missing chapter" },
        ).use { session ->
            repeat(2) {
                session.read("$path#one.xhtml")
                session.read("Unexpected/Single.epub#one.xhtml")
            }
            assertEquals(listOf(path, "Unexpected/Single.epub", "Unexpected/Single.epub"), resolved)
            assertEquals(4, opened.size)
            opened.forEach { verify(exactly = 1) { it.close() } }
        }
    }

    @Test
    fun `whole-book reads without fragments do not retain a reader`() = runBlocking<Unit> {
        val path = "Book.epub/Book.epub"
        val opened = mutableListOf<EpubReader>()
        session(listOf(path, path), mapOf(path to file("Book.epub"))) {
            epub().also(opened::add)
        }.use { reader ->
            repeat(2) { assertEquals("Whole book", reader.read(path)) }
            assertEquals(2, opened.size)
            opened.forEach { verify(exactly = 1) { it.close() } }
        }
    }

    @Test
    fun `supplied missing paths cache only their own miss without normalizing another spelling`() = runBlocking<Unit> {
        val paths = listOf(" Book.epub/Book.epub", "Book.epub/book.epub", "Book.epub/")
        val resolved = mutableListOf<String>()
        val opened = mutableListOf<EpubReader>()
        LocalChapterTextReader(
            paths.map { "$it#chapter.xhtml" },
            {
                resolved += it
                null
            },
            { _, _ -> epub().also(opened::add) },
            { error("Not an archive") },
            { "Missing chapter" },
        ).use { reader ->
            repeat(2) {
                paths.forEach { path ->
                    val failure = assertThrows<Exception> { reader.read("$path#chapter.xhtml") }
                    assertEquals("Missing chapter", failure.message)
                }
            }
        }
        assertEquals(paths, resolved)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `directory and direct text keep ordering separators rewrites and closed streams`() = runBlocking<Unit> {
        val first = trackingStream("<p>First</p><img src=cover.png>")
        val second = trackingStream("Second")
        val direct = trackingStream("![art](images/cover.png)")
        val directory = mockk<UniFile> {
            every { isDirectory } returns true
            every { listFiles() } returns arrayOf(
                file("02.txt", second),
                file("image.jpg"),
                file("01.html", first),
            )
        }
        session(
            listOf("Series/Chapter", "Series/Direct.md"),
            mapOf("Series/Chapter" to directory, "Series/Direct.md" to file("Direct.md", direct)),
        ).use { reader ->
            assertEquals(
                "<p>First</p><img src=tsundoku-novel-image://cover.png>\n\nSecond",
                reader.read("Series/Chapter"),
            )
            assertEquals("![art](tsundoku-novel-image://images%2Fcover.png)", reader.read("Series/Direct.md"))
        }
        assertTrue(first.closed && second.closed && direct.closed)
    }

    @Test
    fun `archive text retains entry order empty slots and asset rewrite and closes its streams`() = runBlocking<Unit> {
        val first = trackingStream("<img src=../images/cover.png>")
        val second = trackingStream("Second")
        val archive = mockk<ArchiveReader> {
            every { useEntries<Any?>(any()) } answers {
                firstArg<(Sequence<ArchiveEntry>) -> Any?>().invoke(
                    sequenceOf(
                        ArchiveEntry("text/03.txt", true),
                        ArchiveEntry("image.jpg", true),
                        ArchiveEntry("text/02.txt", true),
                        ArchiveEntry("text/01.html", true),
                    ),
                )
            }
            every { getInputStream("text/01.html") } returns first
            every { getInputStream("text/02.txt") } returns null
            every { getInputStream("text/03.txt") } returns second
            every { close() } just Runs
        }
        LocalChapterTextReader(
            listOf("Series/Chapter.zip"),
            { file("Chapter.zip") },
            { _, _ -> error("Not an EPUB") },
            { archive },
            { "Missing chapter" },
        ).use {
            assertEquals(
                "<img src=tsundoku-novel-image://images%2Fcover.png>\n\n\n\nSecond",
                it.read("Series/Chapter.zip"),
            )
        }
        assertTrue(first.closed && second.closed)
        verify(exactly = 1) { archive.close() }
        verify(exactly = 0) { archive.getInputStream("image.jpg") }
    }

    @Test
    fun `close during a blocking read defers cleanup rejects new reads and is idempotent`() = runBlocking<Unit> {
        val path = "Book.epub/Book.epub"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val epub = epub()
        every { epub.getChapterContent(any()) } answers {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            "Content"
        }
        val reader = session(listOf("$path#one", "$path#two"), mapOf(path to file("Book.epub"))) { epub }
        val reading = async(Dispatchers.IO) { reader.read("$path#one") }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            reader.close()
            reader.close()
            verify(exactly = 0) { epub.close() }
            assertThrows<IllegalStateException> { reader.read("$path#two") }
            release.countDown()
            assertEquals("Content", reading.await())
        } finally {
            release.countDown()
            reading.join()
            reader.close()
        }
        verify(exactly = 1) { epub.close() }
    }

    @Test
    fun `close tries every cached reader and suppresses later close failures`() = runBlocking<Unit> {
        val first = epub()
        val second = epub()
        val firstFailure = IOException("First close")
        val secondFailure = IOException("Second close")
        every { first.close() } throws firstFailure
        every { second.close() } throws secondFailure
        val reader = twoBooks(first, second)
        reader.read("First.epub#one")
        reader.read("Second.epub#one")

        assertSame(firstFailure, assertThrows<IOException> { reader.close() })
        assertEquals(listOf(secondFailure), firstFailure.suppressed.toList())
        reader.close()
        verify(exactly = 1) { first.close() }
        verify(exactly = 1) { second.close() }
    }

    @Test
    fun `body failure and cancellation remain primary when all cached closes fail`() = runBlocking<Unit> {
        for (primary in listOf(IOException("Read failure"), CancellationException("Cancelled scan"))) {
            val first = epub()
            val second = epub()
            val firstClose = IOException("First close")
            val secondClose = IOException("Second close")
            every { first.close() } throws firstClose
            every { second.close() } throws secondClose
            val reader = twoBooks(first, second)
            val thrown = assertThrows<Throwable> {
                reader.use {
                    it.read("First.epub#one")
                    it.read("Second.epub#one")
                    throw primary
                }
            }
            assertSame(primary, thrown)
            assertEquals(listOf(firstClose), primary.suppressed.toList())
            assertEquals(listOf(secondClose), firstClose.suppressed.toList())
            verify(exactly = 1) { first.close() }
            verify(exactly = 1) { second.close() }
        }
    }

    @Test
    fun `per-call read failure preserves its error and closes its temporary reader`() = runBlocking<Unit> {
        val epub = epub()
        val primary = IOException("Read failure")
        val cleanup = IOException("Close failure")
        every { epub.getChapterContent(any()) } throws primary
        every { epub.close() } throws cleanup
        session(listOf("Book.epub#one"), mapOf("Book.epub" to file("Book.epub"))) { epub }.use {
            val thrown = assertThrows<IOException> { it.read("Book.epub#one") }
            assertReadFailure(primary, thrown, cleanup)
        }
        verify(exactly = 1) { epub.close() }
    }

    @Test
    fun `parallel first reads publish only one shared handle and resolve the supplied path once`() = runBlocking<Unit> {
        val path = "Book.epub/Book.epub"
        val urls = (1..8).map { "$path#chapter$it.xhtml" }
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opens = AtomicInteger()
        val resolutions = AtomicInteger()
        val epub = epub()
        val file = file("Book.epub")
        val reader = LocalChapterTextReader(
            urls,
            {
                resolutions.incrementAndGet()
                file
            },
            { _, _ ->
                opens.incrementAndGet()
                opening.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                epub
            },
            { error("Not an archive") },
            { "Missing chapter" },
        )

        reader.use {
            coroutineScope {
                val workers = urls.map { url -> async(Dispatchers.IO) { reader.read(url) } }
                try {
                    assertTrue(opening.await(10, TimeUnit.SECONDS))
                    assertEquals(1, opens.get())
                    release.countDown()
                    assertEquals(urls.map { url -> "<p>${url.substringAfter('#')}</p>" }, workers.awaitAll())
                } finally {
                    release.countDown()
                    workers.forEach { worker -> worker.join() }
                }
            }
            assertEquals(1, opens.get())
            assertEquals(1, resolutions.get())
            verify(exactly = 0) { epub.close() }
        }
        verify(exactly = 1) { epub.close() }
    }

    @Test
    fun `parallel shared books keep the admission cap and close every temporary handle`() = runBlocking<Unit> {
        val paths = (1..6).map { "Book$it.epub" }
        val urls = paths.flatMap { path -> listOf("$path#one", "$path#two") }
        val opened = Collections.synchronizedList(mutableListOf<Pair<EpubReader, AtomicInteger>>())
        session(urls, paths.associateWith { file(it) }) {
            val closes = AtomicInteger()
            epub().also { epub ->
                every { epub.close() } answers {
                    closes.incrementAndGet()
                    Unit
                }
                opened += epub to closes
            }
        }.use { reader ->
            coroutineScope { urls.map { url -> async(Dispatchers.IO) { reader.read(url) } }.awaitAll() }
            // Two retained handles, plus two temporary opens for every overflow book.
            assertEquals(2 + 2 * (paths.size - 2), opened.size)
            assertEquals(LocalChapterTextReader.MAX_CACHED_EPUB_READERS, opened.count { it.second.get() == 0 })
            assertTrue(opened.all { it.second.get() in 0..1 })
        }
        opened.forEach { (epub, closes) ->
            assertEquals(1, closes.get())
            verify(exactly = 1) { epub.close() }
        }
    }

    @Test
    fun `IO exit cancellation retains lease and suppresses deferred close errors`() = runBlocking<Unit> {
        val path = "Book.epub"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicInteger()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val epub = epub()
        val cleanup = IOException("Close failed")
        every { epub.getChapterContent(any()) } answers {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            assertEquals(0, closed.get())
            events += "read returned"
            "Content after cancellation"
        }
        every { epub.close() } answers {
            closed.incrementAndGet()
            events += "closed"
            throw cleanup
        }
        val reader = session(listOf("$path#one", "$path#two"), mapOf(path to file(path))) { epub }
        val cancellation = CancellationException("Cancelled blocking read")
        val observed = arrayOfNulls<Throwable>(1)
        // Inherit runBlocking's dispatcher so withIOContext must cross its cancellation boundary.
        val reading = async {
            try {
                reader.read("$path#one")
            } catch (error: Throwable) {
                observed[0] = error
                throw error
            }
        }
        try {
            yield()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            reading.cancel(cancellation)
            reader.close()
            assertEquals(0, closed.get())
            release.countDown()
            reading.join()
            assertReadFailure(cancellation, checkNotNull(observed[0]), cleanup)
            assertEquals(listOf("read returned", "closed"), events.toList())
        } finally {
            release.countDown()
            reading.join()
            reader.close()
        }
        assertEquals(1, closed.get())
    }

    @Test
    fun `cancelled per-call native read keeps cancellation primary when temporary close fails`() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val epub = epub()
        val cleanup = IOException("Temporary close failed")
        every { epub.getChapterContent(any()) } answers {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            "Content after cancellation"
        }
        every { epub.close() } throws cleanup
        val reader = session(listOf("Book.epub#one"), mapOf("Book.epub" to file("Book.epub"))) { epub }
        val cancellation = CancellationException("Cancelled temporary read")
        val observed = arrayOfNulls<Throwable>(1)
        val reading = async {
            try {
                reader.read("Book.epub#one")
            } catch (error: Throwable) {
                observed[0] = error
                throw error
            }
        }
        reader.use {
            try {
                yield()
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                reading.cancel(cancellation)
                release.countDown()
                reading.join()
                assertReadFailure(cancellation, checkNotNull(observed[0]), cleanup)
            } finally {
                release.countDown()
                reading.join()
            }
        }
        verify(exactly = 1) { epub.close() }
    }

    private fun assertReadFailure(primary: Throwable, thrown: Throwable, cleanup: IOException) {
        // Coroutine stack-trace recovery can copy the primary exception across the IO boundary.
        val chain = generateSequence(thrown) { it.cause }.toList()
        assertSame(primary, chain.last())
        chain.forEach {
            assertEquals(primary.javaClass, it.javaClass)
            assertEquals(primary.message, it.message)
        }
        assertEquals(listOf(cleanup), chain.flatMap { it.suppressed.toList() }.distinct())
    }

    private fun twoBooks(first: EpubReader, second: EpubReader): LocalChapterTextReader {
        val files = mapOf("First.epub" to file("First.epub"), "Second.epub" to file("Second.epub"))
        return session(files.keys.flatMap { listOf("$it#one", "$it#two") }, files) {
            if (it.name == "First.epub") first else second
        }
    }

    private fun session(
        urls: List<String>,
        files: Map<String, UniFile>,
        openEpub: (UniFile) -> EpubReader = { error("Not an EPUB") },
    ) = LocalChapterTextReader(
        urls,
        files::get,
        { file, _ -> openEpub(file) },
        { error("Not an archive") },
        { "Missing chapter" },
    )

    private fun file(filename: String, input: ByteArrayInputStream? = null): UniFile = mockk {
        every { name } returns filename
        every { isDirectory } returns false
        every { isFile } returns true
        if (input != null) every { openInputStream() } returns input
    }

    private fun epub(): EpubReader = mockk {
        every { getChapterContent(any()) } answers { "<p>${firstArg<String>()}</p>" }
        every { getTextContent() } returns "Whole book"
        every { close() } just Runs
    }

    private fun trackingStream(text: String) = TrackingStream(text)

    private class TrackingStream(text: String) : ByteArrayInputStream(text.encodeToByteArray()) {
        var closed = false
        override fun close() {
            assertFalse(closed)
            closed = true
            super.close()
        }
    }
}
