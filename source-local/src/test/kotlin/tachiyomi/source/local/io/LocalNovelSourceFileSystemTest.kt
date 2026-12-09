package tachiyomi.source.local.io

import com.hippo.unifile.UniFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullAndEmptySource
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.LocalNovelEntryRef

class LocalNovelSourceFileSystemTest {

    @ParameterizedTest
    @ValueSource(strings = ["book.epub", "book.txt", "book.html", "book.zip", "小説 + 100% 本.epub"])
    fun `root chapter resolves the actual filename without decoding or restricting its format`(name: String) {
        val novel = file(name)
        val fileSystem = fileSystem(mapOf(name to novel))

        assertSame(novel, fileSystem.getChapterFile("$name/$name"))
        assertSame(novel, fileSystem.getChapterFile(name))
        verify(exactly = 0) { novel.findFile(any()) }
    }

    @Test
    fun `legacy stem lookup remains case insensitive but chapter filename must match exactly`() {
        val novel = file("Book.epub")
        val fileSystem = fileSystem(mapOf("Book.epub" to novel))

        assertSame(novel, fileSystem.getChapterFile("book/Book.epub"))
        assertNull(fileSystem.getChapterFile("book/book.epub"))
        assertNull(fileSystem.getChapterFile("book/Other.epub"))
        assertNull(fileSystem.getChapterFile("Missing/Book.epub"))
    }

    @Test
    fun `exact directory wins over a root file with the same legacy stem`() {
        val rootNovel = file("Book.epub")
        val chapter = file("Volume.epub")
        val directory = mockk<UniFile> {
            every { isDirectory } returns true
            every { findFile("Volume.epub") } returns chapter
            every { findFile("Book.epub") } returns null
        }
        val fileSystem = fileSystem(mapOf("Book.epub" to rootNovel, "Book" to directory))

        assertSame(chapter, fileSystem.getChapterFile("Book/Volume.epub"))
        assertNull(fileSystem.getChapterFile("Book/Book.epub"))
        assertSame(rootNovel, fileSystem.getChapterFile("Book.epub/Book.epub"))
    }

    @ParameterizedTest
    @NullAndEmptySource
    fun `root file refuses a missing actual name rather than accepting any chapter name`(name: String?) {
        val novel = file(name)
        val fileSystem = fileSystem(mapOf("Book.epub" to novel))

        assertNull(fileSystem.getChapterFile("Book.epub/Book.epub"))
        assertNull(fileSystem.getChapterFile("Book.epub/"))
    }

    @Test
    fun `delete novel accepts a single file entry`() {
        val novel = file("book.epub")
        every { novel.delete() } returns true
        val fileSystem = fileSystem(mapOf("book.epub" to novel))

        assertTrue(fileSystem.deleteNovel("book.epub"))
        verify(exactly = 1) { novel.delete() }
    }

    @Test
    fun `legacy deletion API never uses the reading stem fallback`() {
        val novel = file("Book.epub")
        val fileSystem = fileSystem(mapOf("Book.epub" to novel))

        assertSame(novel, fileSystem.getNovelEntry("Book"))
        assertFalse(fileSystem.deleteNovel("Book"))
        verify(exactly = 0) { novel.delete() }
    }

    @Test
    fun `exact delete refuses a changed kind without touching a same-stem file`() {
        val replacement = file("Book")
        val sameStem = file("Book.epub")
        val fileSystem = fileSystem(mapOf("Book" to replacement, "Book.epub" to sameStem))

        assertFalse(fileSystem.deleteNovelEntry(LocalNovelEntryRef("Book", isDirectory = true)))
        verify(exactly = 0) { replacement.delete() }
        verify(exactly = 0) { sameStem.delete() }
    }

    private fun file(filename: String?): UniFile = mockk {
        every { name } returns filename
        every { isDirectory } returns false
        every { isFile } returns true
    }

    private fun fileSystem(entries: Map<String, UniFile>): LocalNovelSourceFileSystem {
        val base = mockk<UniFile> {
            every { findFile(any()) } answers { entries[firstArg<String>()] }
            every { listFiles() } returns entries.values.toTypedArray()
        }
        return LocalNovelSourceFileSystem(
            mockk<StorageManager> {
                every { getLocalNovelSourceDirectory() } returns base
            },
        )
    }
}
