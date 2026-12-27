package eu.kanade.tachiyomi.data.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.util.lang.Hash.md5
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

class DownloadProviderTest {

    private fun provider(
        disallowNonAscii: Boolean,
        storageManager: StorageManager = mockk(relaxed = true),
    ): DownloadProvider {
        val preferences = LibraryPreferences(InMemoryPreferenceStore())
        preferences.disallowNonAsciiFilenames.set(disallowNonAscii)
        return DownloadProvider(mockk(relaxed = true), storageManager, preferences)
    }

    private fun expectedDirName(name: String, scanlator: String?, url: String, disallowNonAscii: Boolean): String {
        val cleanName = name.ifBlank { "Chapter" }
        val dirName = if (scanlator.isNullOrBlank()) cleanName else "${scanlator}_$cleanName"
        return DiskUtil.buildValidFilename(dirName, DiskUtil.MAX_FILE_NAME_BYTES - 11, disallowNonAscii) +
            "_" + md5(url).take(6)
    }

    @ParameterizedTest
    @MethodSource("chapters")
    fun `finds chapters and names new ones consistently`(
        name: String,
        scanlator: String?,
        disallowNonAscii: Boolean,
    ) {
        val provider = provider(disallowNonAscii)
        val expected = expectedDirName(name, scanlator, URL, disallowNonAscii)

        provider.getValidChapterDirNames(name, scanlator, URL) shouldContain expected
        provider.getChapterDirName(name, scanlator, URL) shouldBe expected
    }

    @Test
    fun `single and batch lookups require the right type for each current and legacy name`(@TempDir root: File) {
        val source = mockk<Source> { every { this@mockk.toString() } returns "Source" }
        val manga = Manga.create().copy(title = "Novel")
        val chapters = listOf("Blocked", "Blocked.zip", "Plain", "Video", "Archive", "Old", "Stage_tmp")
            .mapIndexed { index, name -> Chapter.create().copy(id = index.toLong(), name = name, url = URL) }
        val mangaDir = mockk<UniFile> {
            every { listFiles() } answers { UniFile.fromFile(root)!!.listFiles() }
            every { findFile(any()) } answers {
                File(root, firstArg<String>()).takeIf { it.exists() }?.let { UniFile.fromFile(it) }
            }
        }
        val sourceDir = mockk<UniFile> { every { findFile("Novel") } returns mangaDir }
        val downloads = mockk<UniFile> { every { findFile("Source") } returns sourceDir }
        val provider = provider(false, mockk { every { getDownloadsDirectory() } returns downloads })
        fun base(i: Int) = provider.getChapterDirName(chapters[i].name, null, URL)

        File(root, "${base(0)}.zip").mkdir()
        File(root, "${base(0)}.cbz").mkdir()
        File(root, "Blocked.zip").mkdir()
        File(root, base(2)).createNewFile()
        File(root, base(3)).mkdir()
        File(root, "${base(4)}.zip").createNewFile()
        File(root, "Old.cbz").createNewFile()
        File(root, "Stage_tmp").mkdir()

        val expected = mapOf(1L to "Blocked.zip", 3L to base(3), 4L to "${base(4)}.zip", 5L to "Old.cbz")
        chapters.forEach { chapter ->
            provider.findChapterDir(chapter.name, null, chapter.url, manga.title, source)?.name shouldBe
                expected[chapter.id]
        }
        provider.findChapterDirs(chapters, manga, source).second.mapValues { it.value.name } shouldBe expected
        verify(exactly = 1) { mangaDir.listFiles() }
    }

    @Test
    fun `findChapterDirs matches directory names case-insensitively`() {
        val source = mockk<Source> { every { this@mockk.toString() } returns "TestSource" }
        val manga = Manga.create().copy(title = "TestNovel", source = 1L)
        val chapter = Chapter.create().copy(id = 42L, name = "Chapter 1", url = URL)

        val expectedName = provider(false).getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
        val archiveFile = mockk<UniFile> {
            every { name } returns "${expectedName.uppercase()}.ZIP"
            every { isFile } returns true
        }
        val mangaDir = mockk<UniFile> {
            every { listFiles() } returns arrayOf(archiveFile)
        }
        val sourceDir = mockk<UniFile> {
            every { findFile("TestNovel") } returns mangaDir
        }
        val downloadsDir = mockk<UniFile> {
            every { findFile("TestSource") } returns sourceDir
        }
        val storageManager = mockk<StorageManager> {
            every { getDownloadsDirectory() } returns downloadsDir
        }

        val (resolvedMangaDir, chapterDirs) = provider(false, storageManager).findChapterDirs(
            chapters = listOf(chapter),
            manga = manga,
            source = source,
        )

        resolvedMangaDir shouldBe mangaDir
        chapterDirs shouldBe mapOf(42L to archiveFile)
    }

    companion object {
        private const val URL = "/chapter/1"

        @JvmStatic
        fun chapters() = listOf(
            Arguments.of("Chapter 1", "Group", false),
            Arguments.of(" Chapter 1", "Group", false),
            Arguments.of(".Chapter 1", "Group", false),
            Arguments.of("Chapter 1", "Group ", false),
            Arguments.of("Chapter 1", "A/B ", false),
            Arguments.of("Chapter ".repeat(40), "Group", false),
            Arguments.of("Chapter 1", "翻訳グループ", true),
            Arguments.of(" Chapter 1", null, false),
            Arguments.of("   ", null, false),
        )
    }
}
