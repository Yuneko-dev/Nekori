package eu.kanade.tachiyomi.data.download

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.Source
import io.mockk.Called
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.LocalChapterTextReader
import tachiyomi.source.local.LocalNovelSource
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class ChapterContentReaderTest {

    private val context = mockk<Context>()
    private val resolver = mockk<ContentResolver>()
    private val downloads = mockk<DownloadProvider>()
    private val reader = ChapterContentReader(context, downloads)

    init {
        every { context.contentResolver } returns resolver
    }

    @Test
    fun `export reader lists a directory once and reads referenced images`() {
        val contentUri = mockk<Uri>()
        val imageUri = mockk<Uri>()
        val contentFile = file("001.html", contentUri)
        val imageFile = file("cover.jpg", imageUri)
        val directory = directory(contentFile, imageFile)
        every { resolver.openInputStream(contentUri) } returns ByteArrayInputStream(
            "<p>Text</p><img src=\"cover.jpg\">".encodeToByteArray(),
        )
        every { resolver.openInputStream(imageUri) } returns ByteArrayInputStream(byteArrayOf(1, 2, 3))

        val export = reader.readExportContent(directory)

        assertTrue(export!!.content.contains("tsundoku-novel-image://cover.jpg"))
        assertArrayEquals(byteArrayOf(1, 2, 3), export.images.getValue("cover.jpg"))
        verify(exactly = 1) { directory.listFiles() }
        verify(exactly = 1) { resolver.openInputStream(contentUri) }
        verify(exactly = 1) { resolver.openInputStream(imageUri) }
    }

    @Test
    fun `export reader does not open images when content has no image reference`() {
        val contentUri = mockk<Uri>()
        val imageUri = mockk<Uri>()
        val contentFile = file("001.html", contentUri)
        val imageFile = file("cover.jpg", imageUri)
        val directory = directory(contentFile, imageFile)
        every { resolver.openInputStream(contentUri) } returns ByteArrayInputStream("<p>Text</p>".encodeToByteArray())

        val export = reader.readExportContent(directory)

        assertEquals("<p>Text</p>", export!!.content)
        assertTrue(export.images.isEmpty())
        verify(exactly = 1) { directory.listFiles() }
        verify(exactly = 1) { resolver.openInputStream(contentUri) }
        verify(exactly = 0) { resolver.openInputStream(imageUri) }
    }

    @Test
    fun `export reader consumes a chapter archive in one pass`() {
        val archive = mockk<ArchiveReader>()
        every { archive.forEachEntry(any()) } answers {
            val visit = firstArg<(ArchiveEntry, InputStream) -> Unit>()
            visit(ArchiveEntry("002.html", true), stream("<p>Second</p>"))
            visit(ArchiveEntry("images/cover.jpg", true), ByteArrayInputStream(byteArrayOf(1, 2, 3)))
            visit(ArchiveEntry("001.html", true), stream("<p>First</p><img src=\"cover.jpg\">"))
        }

        val export = reader.readExportContentFromArchive(archive)

        assertTrue(export!!.content.startsWith("<p>First</p>"))
        assertTrue(export.content.endsWith("<p>Second</p>"))
        assertTrue(export.content.contains("tsundoku-novel-image://cover.jpg"))
        assertArrayEquals(byteArrayOf(1, 2, 3), export.images.getValue("cover.jpg"))
        verify(exactly = 1) { archive.forEachEntry(any()) }
        verify(exactly = 0) { archive.getInputStream(any()) }
    }

    @Test
    fun `text scan reuses a resolved directory without loading image data or querying every image`() {
        val contentUri = mockk<Uri>()
        val imageUri = mockk<Uri>()
        val directory = directory(file("001.html", contentUri), file("cover.jpg", imageUri))
        every { directory.name } returns "chapter"
        every { resolver.openInputStream(contentUri) } returns stream("<p>Text</p><img src=\"cover.jpg\">")

        assertTrue(reader.readDownloadedContent(directory)!!.contains("tsundoku-novel-image://cover.jpg"))
        verify(exactly = 1) { directory.listFiles() }
        verify(exactly = 0) { directory.findFile(any()) }
        verify(exactly = 0) { resolver.openInputStream(imageUri) }
    }

    @Test
    fun `restart rejects an empty second page or referenced image even with a readable first page`() {
        val uri = mockk<Uri>()
        val first = file("001.html", uri)
        val html = """<img src="tsundoku-novel-image://image_0.png">"""
        every { first.openInputStream() } answers { stream(html) }
        every { resolver.openInputStream(uri) } answers { stream(html) }
        val page = file("002.html", mockk())
        val image = file("image_0.png", mockk())
        every { page.openInputStream() } answers { stream("") }
        every { image.openInputStream() } answers { stream("") }
        assertThrows<IllegalStateException> { reader.requireReadableDownload(directory(first, page, image)) }
        assertThrows<IllegalStateException> { reader.requireReadableDownload(directory(first, image)) }
        every { image.openInputStream() } answers { ByteArrayInputStream(byteArrayOf(1)) }
        reader.requireReadableDownload(directory(first, image))
    }

    @Test
    fun `text scan reads archive text in one pass without consuming images`() {
        val archive = mockk<ArchiveReader>()
        val imageStream = mockk<InputStream>()
        every { archive.forEachEntry(any()) } answers {
            val visit = firstArg<(ArchiveEntry, InputStream) -> Unit>()
            visit(ArchiveEntry("002.html", true), stream("<p>Second</p>"))
            visit(ArchiveEntry("cover.jpg", true), imageStream)
            visit(ArchiveEntry("001.html", true), stream("<p>First</p><img src=\"cover.jpg\">"))
        }

        val result = reader.readExportContentFromArchive(archive, includeImages = false)!!
        assertTrue(result.content.startsWith("<p>First</p>"))
        assertTrue(result.content.endsWith("<p>Second</p>"))
        assertTrue(result.images.isEmpty())
        verify(exactly = 1) { archive.forEachEntry(any()) }
        verify(exactly = 0) { archive.getInputStream(any()) }
        verify { imageStream wasNot Called }
    }

    @Test
    fun `downloaded scan resolves by chapter id once without positional matching or recovery`() = runBlocking<Unit> {
        val manga = Manga.create().copy(id = 7L)
        val source = mockk<Source>()
        val chapters = (1L..3L).map { Chapter.create().copy(id = it, name = "Same name", url = "/$it") }
        val firstUri = mockk<Uri>()
        val thirdUri = mockk<Uri>()
        val first = directory(file("001.html", firstUri))
        val third = directory(file("001.html", thirdUri))
        every { first.name } returns "First"
        every { third.name } returns "Third"
        every { resolver.openInputStream(firstUri) } answers { stream("First chapter") }
        every { resolver.openInputStream(thirdUri) } answers { stream("Third chapter") }
        every { downloads.findChapterDirs(chapters, manga, source) } returns
            (null to linkedMapOf(chapters[2].id to third, chapters[0].id to first))

        reader.openChapterTextReader(manga, chapters, source).use {
            assertEquals("Third chapter", it.read(chapters[2]))
            assertNull(it.read(chapters[1]))
            assertEquals("First chapter", it.read(chapters[0]))
            assertNull(it.read(chapters[1]))
        }
        verify(exactly = 1) { downloads.findChapterDirs(chapters, manga, source) }
        verify(exactly = 0) { downloads.findChapterDir(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { downloads.findMangaDir(any(), any()) }
        coVerify(exactly = 0) { source.fetchPageText(any()) }
    }

    @Test
    fun `unreadable resolved download stays unreadable without retrying chapter lookup`() = runBlocking<Unit> {
        val manga = Manga.create()
        val chapter = Chapter.create().copy(id = 2L)
        val source = mockk<Source>()
        val directory = directory()
        every { directory.name } returns "Missing content"
        every { directory.listFiles() } returns null
        every { downloads.findChapterDirs(listOf(chapter), manga, source) } returns
            (null to mapOf(chapter.id to directory))

        reader.openChapterTextReader(manga, listOf(chapter), source).use { assertNull(it.read(chapter)) }

        verify(exactly = 0) { downloads.findChapterDir(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { downloads.findMangaDir(any(), any()) }
    }

    @Test
    fun `local scan owns its local reader and passes raw supplied urls without download lookup`() = runBlocking<Unit> {
        val chapters = listOf(
            Chapter.create().copy(id = 1L, url = " Book+100%.epub/ Book+100%.epub#OEBPS/one.xhtml#part"),
            Chapter.create().copy(id = 2L, url = " Book+100%.epub/ Book+100%.epub#OEBPS/two.xhtml"),
        )
        val local = mockk<LocalChapterTextReader> {
            coEvery { read(any()) } answers { firstArg<String>() }
            every { close() } just Runs
        }
        val source = mockk<LocalNovelSource> {
            every { openChapterTextReader(chapters.map { it.url }) } returns local
        }
        val scan = reader.openChapterTextReader(Manga.create(), chapters, source)

        scan.use { chapters.forEach { chapter -> assertEquals(chapter.url, it.read(chapter)) } }
        scan.close()

        verify(exactly = 1) { source.openChapterTextReader(chapters.map { it.url }) }
        coVerify(exactly = 1) { local.read(chapters[0].url) }
        coVerify(exactly = 1) { local.read(chapters[1].url) }
        verify(exactly = 1) { local.close() }
        verify { downloads wasNot Called }
        assertThrows<IllegalStateException> { scan.read(chapters[0]) }
    }

    @Test
    fun `close rejects new reads but waits for active read return before invoking cleanup`() = runBlocking<Unit> {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val closes = AtomicInteger()
            val scan = ChapterContentReader.ChapterTextReader(
                readChapter = {
                    entered.complete(Unit)
                    release.await()
                    "Read content"
                },
                onClose = { closes.incrementAndGet() },
            )
            val chapter = Chapter.create()
            val reading = async { scan.read(chapter) }
            entered.await()
            try {
                scan.close()
                scan.close()
                assertEquals(0, closes.get())
                assertThrows<IllegalStateException> { scan.read(chapter) }
                release.complete(Unit)
                assertEquals("Read content", reading.await())
                assertEquals(1, closes.get())
            } finally {
                release.complete(Unit)
                reading.join()
                scan.close()
            }
            assertEquals(1, closes.get())
        }
    }

    @Test
    fun `cancelling a structured scan joins workers before cleanup and retains close failure`() = runBlocking<Unit> {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val finishing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val failed = CompletableDeferred<Throwable>()
            val events = Collections.synchronizedList(mutableListOf<String>())
            val cleanup = IOException("Close failed")
            val cancellation = CancellationException("Cancel scan")
            val scan = ChapterContentReader.ChapterTextReader(
                readChapter = {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            finishing.complete(Unit)
                            release.await()
                            events += "read finished"
                        }
                    }
                },
                onClose = {
                    events += "closed"
                    throw cleanup
                },
            )
            val owner = launch {
                try {
                    scan.use { reader ->
                        coroutineScope { listOf(async { reader.read(Chapter.create()) }).awaitAll() }
                    }
                } catch (error: Throwable) {
                    failed.complete(error)
                    throw error
                }
            }
            entered.await()
            try {
                owner.cancel(cancellation)
                finishing.await()
                assertTrue(events.isEmpty())
                release.complete(Unit)
                owner.join()
                val error = failed.await()
                assertReadFailure(cancellation, error, cleanup)
                assertEquals(listOf("read finished", "closed"), events.toList())
            } finally {
                release.complete(Unit)
                owner.cancel()
                owner.join()
                scan.close()
            }
        }
    }

    @Test
    fun `in-flight read failure remains primary when deferred close also fails`() = runBlocking<Unit> {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val primary = IOException("Read failed")
            val cleanup = IOException("Close failed")
            val scan = ChapterContentReader.ChapterTextReader(
                readChapter = {
                    entered.complete(Unit)
                    release.await()
                    throw primary
                },
                onClose = { throw cleanup },
            )
            val reading = async { runCatching { scan.read(Chapter.create()) }.exceptionOrNull() }
            entered.await()
            try {
                scan.close()
                release.complete(Unit)
                assertReadFailure(primary, requireNotNull(reading.await()), cleanup)
            } finally {
                release.complete(Unit)
                reading.join()
                scan.close()
            }
        }
    }

    @Test
    fun `body failure remains primary and idle close is invoked only once`() = runBlocking<Unit> {
        val primary = IOException("Scan failed")
        val cleanup = IOException("Close failed")
        val closes = AtomicInteger()
        val scan = ChapterContentReader.ChapterTextReader(
            readChapter = { throw primary },
            onClose = {
                closes.incrementAndGet()
                throw cleanup
            },
        )

        val error = assertThrows<IOException> { scan.use { it.read(Chapter.create()) } }
        assertReadFailure(primary, error, cleanup)
        scan.close()
        assertEquals(1, closes.get())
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

    private fun directory(vararg files: UniFile): UniFile = mockk {
        every { isFile } returns false
        every { listFiles() } returns arrayOf(*files)
    }

    private fun file(fileName: String, fileUri: Uri): UniFile = mockk {
        every { name } returns fileName
        every { isFile } returns true
        every { uri } returns fileUri
    }

    private fun stream(content: String) = ByteArrayInputStream(content.encodeToByteArray())
}
