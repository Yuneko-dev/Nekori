package eu.kanade.tachiyomi.ui.reader.loader

import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.ChapterPolicySidecar
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.isHtmlContentFileName
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class HtmlContentPathTest {
    @Test
    fun `archive entry names select HTML chapters by final extension`() {
        checkHtmlExtensions("volume/") { it.isHtmlContentFileName() }
    }

    @Test
    fun `opaque provider ID loads chapter text and policy by display name in one listing`() = runBlocking {
        val policy = ChapterContentPolicy(type = "mixed", noPrefetch = true, origin = "https://source.example")
        val name = "001.XHTML"
        val document = mockk<Uri>() // Opaque document ID; its string does not end in an HTML extension.
        val page = file(name, document, "<p>Offline</p>")
        val wire = ChapterPolicySidecar.encode(listOf(ChapterPolicySidecar.Entry(name, policy)))
        val sidecar = file(ChapterPolicySidecar.FILE_NAME, mockk(), wire)
        val directory = mockk<UniFile> {
            every { isFile } returns false
            every { exists() } returns true
            every { listFiles() } returns arrayOf(page, sidecar)
        }
        val source = mockk<Source> {
            every { id } returns 1L
        }
        val provider = mockk<DownloadProvider> {
            every { findChapterDir("One", null, "path", "Book", source) } returns directory
        }
        val downloads = mockk<DownloadManager> {
            coEvery { buildPageList(source, any(), any(), any()) } returns listOf(Page(0, uri = document))
        }
        val chapter = ReaderChapter(Chapter.create().copy(name = "One", url = "path"))
        val manga = Manga.create().copy(title = "Book")
        val loaded = DownloadPageLoader(chapter, manga, source, downloads, provider).getPages().single()

        assertEquals("<p>Offline</p>", loaded.text)
        assertEquals(policy, loaded.chapterPolicy)
        verify(exactly = 1) { directory.listFiles() }
    }

    @Test
    fun `archive with duplicate policies fails before selecting either one`() {
        val sidecar = ArchiveEntry(ChapterPolicySidecar.FILE_NAME, true)
        val reader = mockk<ArchiveReader> {
            every { useEntries<List<*>>(any()) } answers {
                firstArg<(Sequence<ArchiveEntry>) -> List<*>>()(sequenceOf(sidecar, sidecar))
            }
        }
        assertThrows<IllegalArgumentException> { runBlocking { ArchivePageLoader(reader).getPages() } }
        verify(exactly = 0) { reader.getInputStream(any()) }
    }

    private fun file(displayName: String, document: Uri, html: String): UniFile = mockk {
        every { name } returns displayName
        every { uri } returns document
        every { isFile } returns true
        every { openInputStream() } answers { html.byteInputStream() }
    }

    private fun checkHtmlExtensions(prefix: String, accepts: (String) -> Boolean) {
        for (name in listOf("chapter.html", "chapter.HtM", "chapter.XHTML", "chapter.1.hTmL")) {
            assertEquals(true, accepts(prefix + name), name)
        }
        for (name in listOf("", "html", "chapter.xhtml.bak", "chapter.html/cover.jpg", "chapter.txt")) {
            assertEquals(false, accepts(prefix + name), name)
        }
    }
}
