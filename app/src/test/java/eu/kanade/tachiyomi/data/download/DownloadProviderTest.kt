package eu.kanade.tachiyomi.data.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.util.lang.Hash.md5
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager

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
    fun `findChapterDirs matches directory names case-insensitively`() {
        val source = mockk<Source> { every { this@mockk.toString() } returns "TestSource" }
        val manga = Manga.create().copy(title = "TestNovel", source = 1L)
        val chapter = Chapter.create().copy(id = 42L, name = "Chapter 1", url = URL)

        val expectedName = provider(false).getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
        val archiveFile = mockk<UniFile> {
            every { name } returns "${expectedName.uppercase()}.ZIP"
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
