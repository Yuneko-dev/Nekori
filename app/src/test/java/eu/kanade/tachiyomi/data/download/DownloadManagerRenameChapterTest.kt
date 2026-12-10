package eu.kanade.tachiyomi.data.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.Source
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga

class DownloadManagerRenameChapterTest {
    private val provider = mockk<DownloadProvider>()
    private val cache = mockk<DownloadCache>(relaxUnitFun = true)
    private val source = mockk<Source>()
    private val manga = Manga.create().copy(title = "Novel")
    private val old = Chapter.create().copy(name = "Previous", url = "raw//path#part")
    private val new = old.copy(name = "Revised")
    private val parent = mockk<UniFile>()
    private val download = mockk<UniFile>()
    private val manager = mockk<DownloadManager>()

    init {
        // Avoid starting the unrelated queue and notification jobs in the constructor.
        mapOf("provider" to provider, "cache" to cache).forEach { (field, dependency) ->
            DownloadManager::class.java.getDeclaredField(field).apply { isAccessible = true }.set(manager, dependency)
        }
        coEvery { manager.renameChapter(any(), any(), any(), any()) } coAnswers { callOriginal() }
        val preferences = mockk<LibraryPreferences>()
        every { preferences.disallowNonAsciiFilenames.get() } returns false
        DownloadProvider::class.java.getDeclaredField("libraryPreferences").apply { isAccessible = true }
            .set(provider, preferences)
        every { provider.getMangaDir(manga.title, source) } returns Result.success(parent)
        every { provider.getValidChapterDirNames(old.name, old.scanlator, old.url) } returns listOf("primary", "legacy")
        every { parent.findFile("primary") } returns null
        every { parent.findFile("legacy") } returns download
        every { provider.getChapterDirName(new.name, new.scanlator, new.url, false) } returns "revised"
    }

    @ParameterizedTest
    @CsvSource("previous.cbz,true,revised.cbz", "previous.zip,true,revised.zip", "previous.zip,false,revised")
    fun `legacy download renames preserve only file suffixes and publish the logical cache key`(
        previous: String,
        file: Boolean,
        expected: String,
    ) = runTest {
        every { download.name } returns previous
        every { download.isFile } returns file
        every { download.renameTo(expected) } returns true

        manager.renameChapter(source, manga, old, new)

        coVerifyOrder {
            download.renameTo(expected)
            cache.removeChapter(old, manga)
            cache.addChapter("revised", parent, manga)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["revised", "previous"])
    fun `unchanged and refused renames preserve cached downloads`(name: String) = runTest {
        every { download.name } returns name
        every { download.isFile } returns false
        every { download.renameTo("revised") } returns false

        manager.renameChapter(source, manga, old, new)

        verify(exactly = if (name == "revised") 0 else 1) { download.renameTo("revised") }
        verify { cache wasNot Called }
    }
}
