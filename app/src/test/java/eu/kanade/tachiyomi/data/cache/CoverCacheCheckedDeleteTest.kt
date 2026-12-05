package eu.kanade.tachiyomi.data.cache

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.io.IOException

class CoverCacheCheckedDeleteTest {
    @TempDir
    lateinit var filesDir: File

    private val manga = Manga.create().copy(id = 11L, thumbnailUrl = "https://example.test/shared-cover.jpg")

    @Test
    fun `absent remote and custom files are successful even on a repeated cleanup`() {
        val cache = cache()

        repeat(2) { cache.deleteFromCacheChecked(manga, deleteCustomCover = true) }

        assertFalse(cache.getCoverFile(manga.thumbnailUrl)!!.exists())
        assertFalse(cache.getCustomCoverFile(manga.id).exists())
    }

    @Test
    fun `default cleanup deletes the remote file but preserves the custom file`() {
        val cache = cache()
        val remote = cache.getCoverFile(manga.thumbnailUrl)!!.apply { writeText("remote") }
        val custom = cache.getCustomCoverFile(manga.id).apply { writeText("custom") }

        cache.deleteFromCacheChecked(manga)

        assertFalse(remote.exists())
        assertTrue(custom.exists())
    }

    @Test
    fun `requested custom cleanup removes both files`() {
        val cache = cache()
        val remote = cache.getCoverFile(manga.thumbnailUrl)!!.apply { writeText("remote") }
        val custom = cache.getCustomCoverFile(manga.id).apply { writeText("custom") }

        cache.deleteFromCacheChecked(manga, deleteCustomCover = true)

        assertFalse(remote.exists())
        assertFalse(custom.exists())
    }

    @Test
    fun `missing thumbnail URL does not skip requested custom cleanup`() {
        val cache = cache()
        val noRemote = manga.copy(thumbnailUrl = null)
        val custom = cache.getCustomCoverFile(noRemote.id).apply { writeText("custom") }

        cache.deleteFromCacheChecked(noRemote, deleteCustomCover = true)

        assertFalse(custom.exists())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a remote file still present after delete is a failure regardless of the returned Boolean`(
        deleteReportedSuccess: Boolean,
    ) {
        val cache = spyk(cache())
        val refused = mockk<File> {
            every { exists() } returns true
            every { delete() } returns deleteReportedSuccess
        }
        every { cache.getCoverFile(manga.thumbnailUrl) } returns refused

        assertThrows<IOException> { cache.deleteFromCacheChecked(manga, deleteCustomCover = true) }

        verify(exactly = 1) { refused.delete() }
    }

    @Test
    fun `deleting only the remote half does not report requested cover cleanup as successful`() {
        val cache = spyk(cache())
        val remote = cache.getCoverFile(manga.thumbnailUrl)!!.apply { writeText("remote") }
        val custom = mockk<File> {
            every { exists() } returns true
            every { delete() } returns false
        }
        every { cache.getCustomCoverFile(manga.id) } returns custom

        assertThrows<IOException> { cache.deleteFromCacheChecked(manga, deleteCustomCover = true) }

        assertFalse(remote.exists(), "Checked failure does not imply rollback of the already deleted remote file")
        verify(exactly = 1) { custom.delete() }
    }

    @Test
    fun `delete false is accepted when a shared file became absent during the delete`() {
        val cache = spyk(cache())
        val sharedRemote = mockk<File> {
            every { exists() } returnsMany listOf(true, false)
            every { delete() } returns false
        }
        every { cache.getCoverFile(manga.thumbnailUrl) } returns sharedRemote

        cache.deleteFromCacheChecked(manga)

        verify(exactly = 1) { sharedRemote.delete() }
        verify(exactly = 2) { sharedRemote.exists() }
    }

    @Test
    fun `two rows sharing a remote URL each clear their custom file without a false refusal`() {
        val cache = cache()
        val other = manga.copy(id = 12L, url = "raw//other#path")
        val remote = cache.getCoverFile(manga.thumbnailUrl)!!.apply { writeText("shared") }
        val firstCustom = cache.getCustomCoverFile(manga.id).apply { writeText("first custom") }
        val secondCustom = cache.getCustomCoverFile(other.id).apply { writeText("second custom") }
        assertNotEquals(firstCustom, secondCustom)

        cache.deleteFromCacheChecked(manga, deleteCustomCover = true)
        cache.deleteFromCacheChecked(other, deleteCustomCover = true)

        assertFalse(remote.exists())
        assertFalse(firstCustom.exists())
        assertFalse(secondCustom.exists())
    }

    private fun cache(): CoverCache = CoverCache(
        mockk<Context> {
            every { getExternalFilesDir(any()) } answers {
                File(filesDir, firstArg<String>()).apply { mkdirs() }
            }
            every { filesDir } returns this@CoverCacheCheckedDeleteTest.filesDir
        },
    )
}
